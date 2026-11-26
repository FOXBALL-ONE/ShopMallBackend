# ShopMall 订单生命周期调用图

从顾客结账、渠道确认收款、运营发货到顾客结单，图中标出每次请求进入的服务、写入的表和事务边界。实线表示当前步骤发出的调用，虚线表示响应或后续触发，具体含义以箭头文字为准。

## 1. 整单状态总览

```mermaid
flowchart TD
    Checkout["顾客结账页"] -->|提交订单| Pending["PENDING_PAYMENT · 待支付"]
    Pending -->|渠道确认收款| Paid["PAID · 已收款"]
    Paid -->|首个运单发出| Shipped["SHIPPED · 已发货"]
    Shipped -->|全部订单行有有效分配 且关联运单均签收| Delivered["DELIVERED · 整单已送达"]
    Delivered -->|顾客确认订单完成| Completed["COMPLETED · 已完成"]
    Pending -->|取消或到期且确认可释放库存| Cancelled["CANCELLED · 已取消"]
    Paid -->|符合条件的退款申请| Refunding["REFUNDING · 退款处理中"]
    Refunding -->|渠道确认全额退款| Refunded["REFUNDED · 已退款"]
```

图中是 `orders.status`。资金状态 `orders.payment_status` 独立记录，例如渠道处理中时，整单仍是 `PENDING_PAYMENT`，支付状态可为 `PROCESSING`。运单状态保存在 `shipments.status`。管理员退款、部分退款及取消后晚到的收款见[异常分支](#7-异常分支)。

## 2. 下单

```mermaid
sequenceDiagram
    participant UI as 顾客结账页
    participant API as OrderController
    participant S as OrderServiceImpl
    participant R as Redis
    participant DB as PostgreSQL

    UI->>API: POST /api/orders/quote
    API->>S: quoteOrder(customerId, command)
    S->>DB: 查询顾客、地址、商品与 SKU
    S->>R: CheckoutQuoteService 保存报价指纹，有效期 5 分钟
    API-->>UI: quote_id、价格、币种与截止时间
    UI->>API: POST /api/orders/idempotency-keys
    API->>R: OrderIdempotencyKeyService 发放顾客下单键
    API-->>UI: idempotency_key

    UI->>API: POST /api/orders，携带 Idempotency-Key
    API->>S: placeOrder(customerId, command, key)
    S->>R: 取得同键请求的处理权，检查重复提交
    S->>DB: 查 order_idempotency，识别已经提交的请求
    alt 同键同请求已成功
        S->>DB: 读取并返回原订单及明细
    else 新下单
        S->>DB: 锁顾客，再按 ID 锁商品和 SKU
        S->>R: 校验已发放的下单键与提交的报价
        Note over S,DB: 以下写入由一个下单事务提交
        S->>DB: INSERT orders，状态 PENDING_PAYMENT
        S->>DB: INSERT order_items，写入价格和商品快照
        S->>DB: INSERT domain_outbox 和 order_idempotency
        S->>DB: UPDATE product_variants，库存足够才扣减
        S->>DB: COMMIT
        S->>R: afterCommit 回写幂等结果并消费下单键
    end
    API-->>UI: 201，返回 order_no 和当前状态
```

顾客 API 经过 JWT 过滤器，控制器从认证上下文取得 `customerId`。报价和下单键的 Redis 写入发生在正式订单之前。正式下单事务写入收货地址、订单金额和商品快照。任一 SKU 扣减失败，订单、明细、库存扣减、数据库幂等记录和 `CREATED` 事件一起回滚。提交成功后，顾客可以按同一订单号继续发起支付。

源码 [顾客结账页](../frontend/app/pages/checkout/index.vue)、[顾客 API](../frontend/app/composables/useCustomerAccountApi.ts)、[OrderController](../src/main/kotlin/top/foxball/shopmall/controller/OrderController.kt)、[OrderServiceImpl](../src/main/kotlin/top/foxball/shopmall/service/impl/OrderServiceImpl.kt)、[CheckoutQuoteService](../src/main/kotlin/top/foxball/shopmall/service/impl/CheckoutQuoteService.kt)。

## 3. 支付

顾客端在结账页确认付款，或在待付款订单详情页继续付款。点击时立即在新标签页打开 `/checkout/redirecting`，并清空新标签页的 `window.opener`。如果新标签页被浏览器拦截，原页显示提示，付款流程在发起请求前停止。

新订单先按已确认的报价创建。拿到订单号后，前端先读 `GET /api/orders/{orderNo}/payment`，确认订单仍可支付，再调用 `POST /api/orders/{orderNo}/checkout`，传入移动端标记 `mobile`。接口返回 `checkout_url` 后，前端核对订单号、渠道、币种、有效期以及链接，随后只替换新标签页的地址。未能打开收银台时，等待页关闭，原页按订单状态显示错误或进入支付结果页。

浏览器进入结果页后轮询 `GET /api/orders/{orderNo}/payment`。该读接口返回本地订单和资金状态，收款由以下渠道路径确认。

### Stripe · USD

```mermaid
sequenceDiagram
    participant UI as 商城原标签页
    participant Tab as 支付新标签页
    participant API as OrderController
    participant C as OrderCheckoutServiceImpl
    participant Stripe
    participant W as StripeWebhookController
    participant P as OrderPaymentServiceImpl
    participant A as 外盒任务消费者
    participant DB as PostgreSQL

    UI->>Tab: 顾客点击付款，打开 /checkout/redirecting
    UI->>API: GET /api/orders/{orderNo}/payment
    UI->>API: POST /api/orders/{orderNo}/checkout
    API->>C: openCheckout(customerId, orderNo, mobile)
    C->>DB: 读归属、支付状态、截止时间和 Session ID
    alt 已有可继续使用的 Session
        C->>Stripe: 查询已有 Checkout Session
        C->>DB: 锁订单并复检，必要时绑定 PaymentIntent ID
    else 创建 Session
        C->>Stripe: 事务外创建 Checkout Session，使用渠道幂等键
        Stripe-->>C: Session ID、跳转地址和可用的 PaymentIntent ID
        C->>DB: 加锁并绑定渠道引用，提交
    end
    API-->>UI: checkout_url
    UI->>Tab: 校验链接并替换新标签页地址
    Tab->>Stripe: 打开收银台

    Stripe->>W: POST /webhook
    W->>P: 原始报文验签后调用 handleWebhookEvent
    P->>DB: 同事务保存 stripe_webhook_events 和 STRIPE_WEBHOOK 外盒任务
    DB-->>P: 提交
    W-->>Stripe: 200，事件已接收

    A->>P: processWebhookEvent(eventId)
    P->>Stripe: 复查 Checkout Session 与 PaymentIntent
    P->>DB: 锁通知和订单，复检支付快照、实收金额及币种
    P->>DB: recordOrderCollection，保存收款结果并标记通知已处理
    DB-->>P: 入账事务提交
```

#### 沙箱联调记录

2026 年 11 月 26 日，在独立的本机 PostgreSQL、Redis 和商城后端创建了 USD 测试订单。两次打开收银台复用同一个 Stripe Checkout Session。在 Magpie Edge 的独立标签页完成 42.00 USD 测试支付。官方 API 返回 `livemode=false`，PaymentIntent 为 `succeeded`，实收 4,200 美分，与订单金额及币种一致。本地订单和支付状态均为 `PAID`。同轮使用独立 Stripe 测试数据验证了退款重试复用同一笔退款，以及争议关闭后查得 `lost`。

从 Stripe 官方 API 取回该订单的 `checkout.session.completed` 原始事件，由隔离应用的测试签名密钥在本地签名。错误签名返回 `400`，合法签名及同一事件的重复投递均返回 `200`。订单在回放前已入账，回放后仍为 `PAID`。Stripe 托管的通知投递未验证。

首次回放后，通知的 `processed_at` 为空，外盒任务停在 `SENT`。隔离 Redis 的 `order-consumer-group` 已存在，投递位置仍为 `0-0`。`BUSYGROUP` 从 775 增至 901，`XREADGROUP` 调用数保持 47。项目的 Lettuce 异常转换器把 Redis 错误包装在 `RedisSystemException` 中，外层消息为 `Error in execution`，原始 `BUSYGROUP` 位于内层异常。原有消费者只检查外层消息，每次建组后便提前退出。

部署修复后的隔离 JAR 时保留了同一 PostgreSQL、Redis 消费组和测试签名密钥。消费者读取原有任务，通知写入 `processed_at`，外盒任务进入 `ACKNOWLEDGED` 并写入 `acknowledged_at`，失败尝试计数为 `0`。同一真实事件在该 JAR 上再次通过本地验签和重复投递检查。数据库仍只有一条通知、一条 `PAYMENT/STRIPE_WEBHOOK` 任务和一条 `ORDER/PAID` 事件。此次验证覆盖已入账订单上的通知处理与去重。管理员的 `POST /admin/api/orders/{order_no}/reconcile-payment` 可独立查 Stripe 并同步订单。

### 支付宝 · CNY

顾客选择「支付宝（CNY）」后，前端请求人民币报价，并显示带应付金额的「使用支付宝支付」按钮。后端只有在 `ALIPAY_ENABLED=true`、`ALIPAY_CHECKOUT_ENABLED=true` 且 `CHECKOUT_USD_TO_CNY_RATE` 有效时才提供人民币报价。移动端还要求 `ALIPAY_WAP_ENABLED=true`。已创建订单按其保存的渠道和币种继续付款。

```mermaid
sequenceDiagram
    participant UI as 商城原标签页
    participant Tab as 支付新标签页
    participant API as OrderController
    participant C as OrderCheckoutServiceImpl
    participant P as AlipayOrderPaymentService
    participant Ali as 支付宝
    participant N as HTTP 通知或 SDK 长连接
    participant A as 定时查单或对账任务
    participant DB as PostgreSQL

    opt 新订单
        UI->>API: 选择支付宝后请求 CNY 报价，传入 mobile
        API-->>UI: 返回人民币报价和应付金额
    end
    UI->>Tab: 顾客点击支付，打开 /checkout/redirecting
    opt 新订单
        UI->>API: 用已确认的 CNY 报价创建订单
        API-->>UI: 返回待付款订单号
    end
    UI->>API: GET /api/orders/{orderNo}/payment
    UI->>API: POST /api/orders/{orderNo}/checkout，传入 mobile
    API->>C: openCheckout(customerId, orderNo, mobile)
    C->>P: 按订单支付渠道分派
    P->>DB: 首次打开时保存发起时间、截止时间和商户信息
    alt mobile=true
        Note over P: AlipayGateway 生成签名的 alipay.trade.wap.pay 链接
    else 桌面端
        Note over P: AlipayGateway 生成签名的 alipay.trade.page.pay 链接
    end
    P->>DB: 返回链接前复检订单状态和支付版本
    P-->>C: 返回收银台信息
    C-->>API: 返回收银台信息
    API-->>UI: checkout_url
    UI->>Tab: 校验支付宝链接并替换新标签页地址
    Tab->>Ali: 打开支付宝收银台

    opt 已启用通知入口
        Ali->>N: POST /api/payments/alipay/webhook 或长连接交易消息
        N->>P: acceptWebhook 或 acceptTradeMessage
        Note over N,P: HTTP 通知由服务验签，长连接由 SDK 验证
        P->>DB: 核对订单渠道、商户、交易号和金额
        P->>DB: 锁订单，按通知标识去重，写 alipay_webhook_events
        alt 通知满足直接入账条件
            P->>DB: 同事务执行 recordOrderCollection
        else 需要复核
            P->>DB: 保存待核验状态和 PAYMENT_RECONCILE 事件
        end
        DB-->>P: 提交
        P-->>N: 返回通知处理结果
    end

    opt 需要查单确认时
        A->>P: reconcile(orderId)
        P->>Ali: 按商户订单号查询交易
        Ali-->>P: 交易状态、金额、币种与交易号
        P->>DB: 加锁复检支付版本，按核验结果更新订单
    end
```

#### 沙箱联调记录

2026 年 11 月 26 日，本地 `.env` 启用移动端开关后，使用 iPhone 13 模拟环境、商城真实后端和支付宝沙箱验证。移动端人民币报价返回 `200`，下单返回 `201`，收银台接口以 `mobile=true` 返回 `200` 和签名的 `alipay.trade.wap.pay` 链接。支付新标签页经沙箱网关 `302` 跳至 `/cashier/mobilepay.htm`，返回 `200`，页面显示「支付宝付款」和 ¥734.40。用同一张待付款订单复测时，商城订单页保留在原标签页。

联调范围到收银台打开。测试单（内部 ID `71`）未提交付款，联调结束时已发起取消，等待支付宝关单核验及后续库存释放。

2026 年 11 月 26 日，使用独立的本机 PostgreSQL、Redis 和商城后端创建了新的人民币订单 `261126070353000003NQXQ2N1K`。在 Magpie Edge 的独立标签页中，WAP 收银台从官方沙箱网关 `openapi-sandbox.dl.alipaydev.com` 跳转到 `mobileclientgw-sandbox.dl.alipaydev.com`。登录、余额确认和支付密码提交前均核对了页面来源和表单目标。沙箱收银台显示 ¥345.60 付款成功，管理端查单返回 `ALIPAY_TRADE`、`TRADE_SUCCESS`、`SUCCEEDED`，金额为 `345.60 CNY` 且与订单一致。隔离后端读回的订单状态和支付状态均为 `PAID`。

此轮隔离应用关闭了支付宝异步通知和消息订阅，入账由服务端查单确认。本地另用临时 RSA2 密钥测试了表单回调和验签。篡改字段与同通知 ID 的冲突载荷均被拒绝，两次并发投递均返回 `success`，只记一次收款、一次销量和一个 `PAID` 事件。当前源码的 38 项支付宝专项测试通过，其中包括到期复核保留实收证据、查单失败清除旧的无交易依据，以及已关闭且存在实收证据时阻止迟到通知误触发补偿退款。真实付款由当时运行的隔离 jar 完成。

隔离后端重启后，再次核验同一笔 `345.60 CNY` 支付宝沙箱实付订单，渠道状态为 `TRADE_SUCCESS`，商城订单和支付状态均为 `PAID`。履约直接使用该实付记录，未向数据库注入支付状态。管理员使用 `MANUAL` 承运商创建运单 `S261126072424B3U60MM4KGU7K9CA321`，接口返回 `201`，运单进入 `LABEL_CREATED`，订单仍为 `PAID`。发货返回 `200`，运单进入 `IN_TRANSIT`，订单进入 `SHIPPED`。顾客确认签收返回 `200`，运单和订单均进入 `DELIVERED`，并写入一条 `CUSTOMER_DELIVERED` 轨迹。顾客确认结单返回 `200`，订单进入 `COMPLETED`。管理端和顾客端最终读回均返回 `200`，订单状态为 `COMPLETED`，支付状态为 `PAID`。

仍需在真实沙箱验证旧收银台链接失效及到期临界付款。`ALIPAY_GATEWAY_EXPIRY_VERIFIED` 保持 `false`。

### 共用入账

两个渠道确认收款后共用 `recordOrderCollection()`。入账事务写 `orders.status = PAID`、`orders.payment_status = PAID` 和 `paid_at`，按订单行增加 `product_variants.sales_volume`，并插入 `ORDER/PAID` 外盒事件。可售库存已在下单时扣减。渠道通知重投、定时查单和管理员对账可汇入同一个入账点，以行锁和状态检查防止重复记销量。

源码 [支付标签页与链接校验](../frontend/app/utils/customer-payment.ts)、[收银台服务](../src/main/kotlin/top/foxball/shopmall/service/impl/OrderCheckoutServiceImpl.kt)、[Stripe 支付处理](../src/main/kotlin/top/foxball/shopmall/service/impl/OrderPaymentServiceImpl.kt)、[支付宝支付处理](../src/main/kotlin/top/foxball/shopmall/service/impl/AlipayOrderPaymentService.kt)、[支付宝链接生成](../src/main/kotlin/top/foxball/shopmall/service/payMent/alipay/AlipayGateway.kt)、[支付宝开关配置](../src/main/resources/application.yaml#L245)、[共用入账](../src/main/kotlin/top/foxball/shopmall/service/impl/OrderCollection.kt)、[顾客支付结果页](../frontend/app/pages/orders/%5BorderNo%5D/payment/result.vue)。

## 4. 物流

下图画的是当前仓库已有 `MANUAL` 承运商适配器支持的路径。运营录入追踪号建单，发货和签收由后台或顾客请求推进。远程面单、Webhook 与轮询有处理入口，接入支持对应能力的承运商适配器后可用。

```mermaid
sequenceDiagram
    participant Ops as 运营后台
    participant UI as 顾客端
    participant Admin as AdminShipmentController
    participant Customer as ShipmentController
    participant S as ShipmentServiceImpl
    participant DB as PostgreSQL

    Ops->>Admin: POST /admin/api/orders/{order_no}/shipments
    Admin->>S: createShipment，携带 Idempotency-Key
    S->>DB: 锁订单，检查付款、争议和订单行分配
    S->>DB: 写 shipments、shipment_items、logistics_idempotency
    S->>DB: 提交，运单状态 LABEL_CREATED
    Admin-->>Ops: 返回运单

    Ops->>Admin: POST /admin/api/shipments/{shipment_no}/dispatch
    Admin->>S: dispatchShipment
    S->>DB: 先锁订单，再锁运单
    S->>DB: 运单改为 IN_TRANSIT，首包发出时整单改为 SHIPPED
    S->>DB: 写业务事件与物流幂等记录，提交

    alt 运营登记签收
        Ops->>Admin: POST /admin/api/shipments/{shipment_no}/delivered
        Admin->>S: markManualDelivered
    else 顾客对在途包裹确认签收
        UI->>Customer: POST /api/orders/{order_no}/shipments/{shipment_no}/delivered
        Customer->>S: markCustomerDelivered
    end

    Note over S,DB: 签收、轨迹和整单聚合在同一事务内
    S->>DB: 锁订单和运单，按 carrier_event_id 去重写 shipment_tracks
    S->>DB: 更新最新轨迹摘要，标记运单 DELIVERED
    S->>DB: FulfillmentQueryRepository.summarize(orderId)
    alt 所有订单行都有有效分配，且关联运单均已签收
        S->>DB: 整单改为 DELIVERED，写最晚签收时间与外盒事件
    else 仍有订单行未分配或包裹未签收
        Note over S,DB: 整单保持 SHIPPED
    end
    S->>DB: 记录物流幂等结果并提交
```

每个运单可包含多条订单行，每条订单行当前按整行数量分配。若 A 包裹签收而 B 对应的订单行还没分配，整单仍为 `SHIPPED`。聚合以 `order_items` 为起点，只计 `ALLOCATED` 分配，并由定时任务对已发货订单补核。

源码 [后台运单 API](../src/main/kotlin/top/foxball/shopmall/controller/admin/AdminShipmentController.kt)、[顾客运单 API](../src/main/kotlin/top/foxball/shopmall/controller/ShipmentController.kt)、[运单服务](../src/main/kotlin/top/foxball/shopmall/service/impl/ShipmentServiceImpl.kt)、[整单签收聚合 SQL](../src/main/kotlin/top/foxball/shopmall/repository/FulfillmentQueryRepository.kt)、[运单补核调度](../src/main/kotlin/top/foxball/shopmall/service/impl/OrderDeliveryReconciliationScheduler.kt)。

## 5. 结单

```mermaid
sequenceDiagram
    participant UI as 顾客订单详情页
    participant API as OrderController
    participant S as OrderServiceImpl
    participant Repo as OrderRepository
    participant DB as PostgreSQL

    UI->>API: POST /api/orders/{order_no}/complete
    API->>S: complete(customerId, orderNo)
    S->>Repo: lockByOrderNo 并检查订单归属
    Repo->>DB: 查询并锁定订单行
    alt 已 COMPLETED
        S-->>API: 返回当前结果
    else 当前为 DELIVERED
        S->>Repo: transitionStatus(id, DELIVERED, COMPLETED)
        Repo->>DB: UPDATE orders，限定原状态 DELIVERED
        S->>DB: INSERT domain_outbox，事件 ORDER/COMPLETED
        S->>DB: 提交
        S-->>API: 返回已完成订单
    else 其他状态
        S-->>API: 拒绝状态变更
    end
    API-->>UI: 返回完成状态或业务错误
```

签收更新将整单推进到 `DELIVERED`，顾客确认完成将它推进到 `COMPLETED`。结单事务只更新订单状态并追加外盒事件。`COMPLETED` 当前没有专属的外部任务。

源码 [顾客订单详情页](../frontend/app/pages/orders/%5BorderNo%5D/index.vue)、[OrderServiceImpl.complete](../src/main/kotlin/top/foxball/shopmall/service/impl/OrderServiceImpl.kt#L577)、[OrderRepository.transitionStatus](../src/main/kotlin/top/foxball/shopmall/repository/OrderRepository.kt#L186)。

## 6. 从事务提交到落盘与异步消费

```mermaid
flowchart TD
    Request["HTTP 请求或后台任务"] --> Controller["Controller 或后台任务入口"]
    Controller --> Service["Service 开启业务事务"]
    Service --> SQL["JPA Repository 或 JdbcTemplate"]
    SQL --> PG["通过 JDBC 执行 SQL"]
    PG --> Tables["PostgreSQL 事务内变更业务表和 domain_outbox"]
    Tables --> Commit["请求 COMMIT"]
    Commit --> WAL["按 PostgreSQL 设置同步 WAL"]
    WAL -.-> Pages["表和索引的数据页随后可写回"]
    WAL --> Ack["数据库确认提交"]
    Ack -.-> Relay["OutboxRelayScheduler 读取已提交的事件"]
    Relay --> Stream["Redis Stream · order:events"]
    Stream --> Consumer["OrderEventConsumer"]
    Consumer --> Handler["OutboxMessageHandler 按 ID 回库读取事件"]
    Handler --> Work["处理渠道回调、查单、邮件或面单"]
    Handler --> Result["更新 domain_outbox 的确认或重试状态"]
```

`saveAndFlush()` 是把待执行 SQL 提前发送给数据库，事务仍可整体回滚。`COMMIT` 是业务写入同时生效的边界。若数据库开启 `fsync` 和同步提交，本地 WAL 在确认提交前持久化，表和索引页可以随后写回，崩溃后由 WAL 重放恢复。实际物理持久性取决于 `DB_URL` 所指实例的设置。部署 Compose 中的后端 `storage`、`logs` 挂载属于应用容器。

外盒记录随业务事务提交后才进入异步投递。Stripe 的 Webhook 接收事务和确认收款事务之间经过这一链路。Redis Stream 可能重投，处理结果回写到 `domain_outbox`。顾客查询直接读取已提交的业务表。

源码 [数据库连接配置](../src/main/resources/application.yaml#L12)、[后台部署配置](../docker/compose.backend.yml)、[外盒写入](../src/main/kotlin/top/foxball/shopmall/service/DomainEventPublisher.kt)、[外盒投递](../src/main/kotlin/top/foxball/shopmall/service/impl/OutboxRelayScheduler.kt)、[外盒任务处理](../src/main/kotlin/top/foxball/shopmall/service/impl/OutboxMessageHandler.kt)。

## 7. 异常分支

| 触发点 | 调用与写入 |
| --- | --- |
| 顾客取消待支付订单或支付超时 | `OrderServiceImpl.cancel()` 或 `OrderTimeoutProcessor.cancelExpired()` → 核验渠道支付状态 → 确认可释放后，在事务内写 `CANCELLED`、恢复 SKU 库存并追加外盒事件。发起过支付宝支付时，走支付宝查单与关单确认。 |
| 本地取消之后才确认收款 | 渠道核验锁定订单 → 保留订单取消状态 → 设置退款补偿状态并写相应外盒任务。 |
| 已收款订单申请退款 | `OrderServiceImpl.requestRefund()` → 同事务写退款尝试和 `REFUNDING` → 外盒驱动渠道退款 → 核验退款结果。全额退款处理未发货运单及可回库库存，已记销量按规则冲减。Stripe 部分退款记录累计退款额和 `PARTIALLY_REFUNDED` 资金状态。 |

源码 [支付超时](../src/main/kotlin/top/foxball/shopmall/service/impl/OrderTimeoutProcessor.kt)、[支付库存处理](../src/main/kotlin/top/foxball/shopmall/service/impl/PaymentInventoryService.kt)、[支付恢复调度](../src/main/kotlin/top/foxball/shopmall/service/impl/PaymentRecoveryScheduler.kt)。

## 8. 用订单号追表

| 查什么 | 从哪里定位 |
| --- | --- |
| 订单主状态与资金状态 | 用 `orders.order_no` 找 `orders.id`，查看 `status`、`payment_status` 和支付、发货、签收时间。 |
| 购买的 SKU、当时价格和数量 | 用 `orders.id` 对照 `order_items.order_id`，查看商品快照、单价和数量。 |
| Stripe 或支付宝通知 | Stripe 用订单上的 Checkout Session ID 或 PaymentIntent ID 对照 `stripe_webhook_events`。支付宝用订单号、渠道交易号对照 `alipay_webhook_events`。 |
| 哪些商品随着哪个包裹发出 | 用 `shipments.order_id` 找运单，再用 `shipment_items.shipment_id` 和 `shipment_items.order_item_id` 对照订单行。 |
| 某包裹何时签收 | 用 `shipments.id` 查 `shipment_tracks.shipment_id`，按事件发生时间查看轨迹。 |
| 异步处理进度 | 用 `domain_outbox.aggregate_type` 和 `aggregate_id` 配对查询 `ORDER` 或 `SHIPMENT` 事件。Stripe 原始通知的处理任务是 `PAYMENT/STRIPE_WEBHOOK`，用负载里的事件 ID 关联。 |

表定义见 [PostgreSQL 基线 SQL](../src/main/resources/db/migration/V1__baseline.sql)。
