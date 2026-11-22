# 支付宝支付与 USD/CNY 切换实施方案

> 设计稿 · 2026-11-22

## 1. 交付目标

客户在下单前可切换 `USD` 和 `CNY`，并看到对应的付款金额。默认币种为 `USD`，使用现有 Stripe Checkout。选择支付宝时切换为 `CNY`，客户确认人民币报价后生成 `CNY` 订单。订单创建时固化币种、金额和渠道。支付成功由验签通过的支付宝异步通知或服务端查单确认。

首期按自营商户直连支付宝设计，接入电脑网站支付及已签约的手机网站支付。桌面与移动端的入口可按产品签约情况分别开放。

| 结账币种 | 首期渠道 | 订单、渠道交易、退款币种 |
| --- | --- | --- |
| `USD`（默认） | `stripe` | `USD` |
| `CNY` | `alipay`，由后端按配置和签约能力开放 | `CNY` |

## 2. 当前实现与改造入口

| 当前链路 | 实施切入点 |
| --- | --- |
| `OrderServiceImpl.placeOrder` 按 SKU 价格生成订单和明细，币种固定为 `USD`，当前运费、税费和优惠为零。 | 在原有报价和下单计算中引入 `currency`，同一套服务端规则生成预览与成交快照。 |
| `PaymentInterface` 定义统一渠道契约，`OrderCheckoutServiceImpl` 直接创建并挂载 Stripe Checkout Session。 | 以订单持久化的渠道分派，保留 Stripe 会话的现有语义，为支付宝生成独立的收银台跳转。 |
| `OrderPaymentServiceImpl` 处理 Stripe 收款、退款和对账，`PaymentRecoveryScheduler` 使用 Stripe 会话或支付状态筛选候选。 | 渠道各自验证交易证据，共用订单入账规则。把已发起支付宝支付的订单纳入现有恢复任务。 |
| `CheckoutCancellationGuard`、`OrderTimeoutProcessor` 依赖 Stripe 核验控制关单与库存释放。 | 按渠道执行远端核验，使用现有订单行锁、支付版本、库存及 Outbox 机制。 |
| `frontend/` 收银台、继续支付及结果页使用 Stripe 跳转和 `session_id`。`AdminPanelUI/` 订单支付与退款视图使用 Stripe 专用字段。 | 客户侧加入币种与渠道选择，管理侧显示渠道、通用交易号和实际结算币种。Stripe 保留专有字段。 |

## 3. 币种、报价与下单

1. 商品目录继续以 `USD` 标价。结账页默认 `USD`。点击支付宝或选择 `CNY` 时，刷新人民币报价并显示 `CNY` 单价、小计及应付总额，供客户重新确认。回切 `USD` 时重新获取美元报价。
2. 建议首期采用运营维护的 `CHECKOUT_USD_TO_CNY_RATE`，方向固定为 `1 USD = N CNY`，各实例部署相同配置。后端使用 `BigDecimal` 换算，每个 SKU 单价以 `HALF_UP` 保留两位，再乘数量并汇总。运费、税费和优惠采用同一币种。总额、单价和各项金额按本地存储及支付宝产品限额校验。`USD` 沿用当前计算规则。
3. 报价关联登录用户、SKU 与数量、配送地址、币种、渠道、价格组成、换算率和到期时间。客户端提交 `quote_id`，后端在现有锁定商品和 SKU 的下单事务中复核报价。价格、汇率或适用条件变化时返回 `409`，刷新报价并请客户确认。汇率缺失、非法或支付宝入口关闭时，后端停供新 `CNY` 报价。
4. `orders.currency`、订单金额、商品快照 `currency`、单价及行小计使用同一成交币种。人民币订单额外持久化成交换算率供审计。回调、对账、退款及邮件读取订单快照。金额以十进制计算，服务端校验收到的人民币交易总额与订单 `total_amount` 精确相等。
5. `currency`、渠道和报价标识进入下单请求指纹，Redis 快速回放和数据库回放都校验同一指纹。原请求重试返回同一订单，即使报价已到期。已用旧报价提交过下单请求时，重新确认的报价使用新幂等键。旧客户端省略新参数时默认沿用原有 `USD` 路径，并兼容旧版幂等记录。
6. 已生成的订单按其原币种继续付款。需要改币种时先走原渠道核验及取消，确认旧交易不可收款后回结账页重新报价、下单。旧订单待确认或已付款时展示真实状态。新旧订单使用各自的订单号和库存事务。

## 4. SDK 与环境配置

使用支付宝开放平台 Java 通用 SDK 的 v2 ALL 发行线 `com.alipay.sdk:alipay-sdk-java:<固定版本>.ALL`。使用 `AlipayConfig`、`DefaultAlipayClient` 和官方请求/响应模型。启用后按商户配置建立一个 Spring 单例客户端，每次调用创建独立请求对象。首期采用应用私钥加签、支付宝公钥验签，统一 `RSA2`、`UTF-8`、`JSON`。公钥模式以目标应用实际签约和配置为准。 [官方 Java v2 SDK][sdk]

本地核查了官方 README 示例版本 `4.40.1067.ALL`。其 JAR 中 `AbstractAlipayClient` 的静态初始化会把 `jdk.certpath.disabledAlgorithms` 设为空，作用于整个 JVM。这个版本不能原样在商城进程中启用。实施时优先锁定通过字节码与隔离 JVM 回归验证的官方 ALL 版本，同时检查传递依赖与本项目的 Bouncy Castle 兼容性。若官方候选仍有该行为，评估基于官方源码移除全局修改的内部构建，并验证支付宝 HTTPS 证书、响应验签和 Stripe 回归。SDK 版本锁定和证书校验回归是启用前的验收项。

| 环境变量 | 设计要求 |
| --- | --- |
| `ALIPAY_ENABLED` | 默认 `false`。控制 SDK、回调、查询和退款处理能力。 |
| `ALIPAY_CHECKOUT_ENABLED` | 默认 `false`。控制新 `CNY` 订单和支付宝收银台入口。暂停收款时单独关闭此项，保留存量账务处理。 |
| `ALIPAY_WAP_ENABLED` | 默认 `false`。开通手机网站支付并通过验收后启用移动端入口。 |
| `ALIPAY_GATEWAY_EXPIRY_VERIFIED` | 默认 `false`。只有在当前应用和网关验证旧链接到期后无法付款且覆盖临界支付场景后才开启；切换应用或环境时重新验收。未开启时不会仅凭反复查无交易取消已发起支付的订单。 |
| `ALIPAY_APP_ID`、`ALIPAY_SELLER_ID` | 自营应用 ID 与实际收款商户 PID。启用时校验配置，按下单时的商户关联核验。 |
| `ALIPAY_APP_PRIVATE_KEY`、`ALIPAY_PUBLIC_KEY` | 应用私钥与支付宝平台公钥。由部署侧注入，启动时校验密钥格式，屏蔽配置输出、日志和前端返回中的密钥。 |
| `ALIPAY_GATEWAY_URL` | 环境对应的支付宝官方 HTTPS 网关，限制主机与路径。沙箱和生产分别注入。 |
| `ALIPAY_NOTIFY_URL` | 公网 HTTPS 完整地址，固定使用路径 `/api/payments/alipay/webhook`，拒绝重定向及任意查询参数。 |
| `STOREFRONT_BASE_URL` | 复用可信站点配置，服务端生成订单结果页 `return_url`。 |
| `CHECKOUT_USD_TO_CNY_RATE` | 运营维护的正十进制汇率，开放新 `CNY` 下单时必填。 |
| `ALIPAY_CONNECT_TIMEOUT_MS`、`ALIPAY_READ_TIMEOUT_MS` | SDK 连接及读取超时，建议初值分别为 `3000`、`5000`。支付查询复用现有恢复任务周期配置。 |

## 5. 接口与数据

| 接口 | 实施契约 |
| --- | --- |
| `POST /api/orders/quote`（新增） | 登录态接收 `variant_ids`、`quantities`、`address_id`、`currency`，返回 `quote_id`、金额明细、`currency`、`payment_provider` 和 `expires_at`，并提供服务端可用的币种与渠道组合。 |
| `POST /api/orders` | 增加可选 `currency`、`quote_id`，由服务端校验并确定渠道。返回固化后的订单金额、`currency` 和 `payment_provider`。 |
| `POST /api/orders/{orderNo}/checkout` | 保留 `checkout_url`，新增 `payment_provider`、`currency`。登录用户仅能打开自己的待支付且未到期订单。 |
| `GET /api/orders/{orderNo}/payment` | 返回本地收款状态、币种、渠道和通用交易号。结果页按需轮询此接口。 |
| `POST /api/payments/alipay/webhook`（新增） | 精确开放此方法和路径，使用支付宝表单签名作为认证。应答为协议约定的纯文本。 |
| `POST /admin/api/orders/{order_no}/payment-status`、`POST /admin/api/orders/{order_no}/reconcile-payment` | 分别提供只读渠道查单和核验后同步，沿用管理员权限。新增通用渠道状态、商户交易号、渠道交易号、币种与金额匹配结果。 |

订单接口沿用显式 snake_case 参数、方法内响应 DTO 和 `ResponseBuilder`。支付宝 Webhook 使用第三方协议要求的 `text/plain` 应答。新增应用业务时间以 `LocalDateTime` 存储并按 ISO-8601 传输。支付宝 `time_expire` 的日期格式在 SDK 适配边界转换，显式指定并验证网关时间语义。

- 订单增加 `payment_provider`。历史空值在领域层解析为 `stripe`，新单显式存储 `stripe` 或 `alipay`。
- 支付宝记录已发起时间、网关交易截止时间、商户身份以及 `trade_no`。`out_trade_no` 复用本地唯一订单号。同一支付宝应用和商户空间内约束 `trade_no` 的唯一绑定。Stripe 的 `pi_`、`cs_` 和退款字段继续表达 Stripe 专有资源。
- 新增支付宝通知记录，按 `(app_id, notify_id)` 唯一存储处理结果及最少必要字段。记录 `out_trade_no`、`trade_no`、`trade_status`、`total_amount`、通知摘要及处理时间。Redis 可用于临时报价和调度限流，最终订单和通知幂等落在数据库。

## 6. 打开收银台

1. 登录客户打开 `CNY` 订单时，在短事务内读取并锁定订单，检查归属、渠道、金额、有效期和取消标记。先持久化发起事实与固定的支付宝交易截止时间，再向客户端交付能付款的跳转。重复打开复用同一 `out_trade_no`、金额和绝对截止时间。
2. 桌面使用 `AlipayTradePagePayRequest` 调用 `alipay.trade.page.pay`，设置 `FAST_INSTANT_TRADE_PAY`。移动端启用后使用 `AlipayTradeWapPayRequest` 调用 `alipay.trade.wap.pay`，设置 `QUICK_WAP_WAY`。金额用元的两位十进制字符串。使用 SDK 生成签名收银台跳转，优先验证 `pageExecute(request, "GET")` 在目标网关、代理和浏览器中的兼容性。若产品要求表单提交，则由受订单归属保护的本站跳转页交付 SDK 生成的 `POST` 表单。交付前校验 HTTPS、目标主机、订单支付版本与截止时间。 [电脑网站支付][page] · [手机网站支付][wap]
3. SDK 生成跳转后，页面显示“等待付款”。浏览器回跳后，结果页加载当前登录客户的订单并展示服务端确认状态。回跳参数只参与导航。客户退出页面、回退或结果页轮询达到上限时，后台查单继续。

## 7. Webhook、主动查询与入账

### 7.1 Webhook

1. 接收 `POST application/x-www-form-urlencoded`。限制请求体和字段规模，只从表单体解码一次，拒绝重复键和非 `RSA2` 请求。对完整表单字段使用 SDK 的 `AlipaySignature.rsaCheckV1(params, alipayPublicKey, "UTF-8", "RSA2")`，由 SDK 处理签名字段和排序。验签前只做协议和资源检查。
2. 验签后检查 `app_id`、`seller_id`、`notify_id`、`out_trade_no`、`trade_no`、`total_amount` 与本地商户、订单及已绑定交易号。根据 `alipay` 渠道和国内网站支付契约确认 `CNY`。`total_amount` 是核对依据，优惠券、买家支付金额和商户实际收款金额保留各自含义。商户标识缺失时不直接入账，交由受控主动查询确认。签名、身份、订单或金额不符时返回 `failure`，记录脱敏失败原因。 [异步通知规范][notify]
3. 对可直接确认的通知，在同一事务写入去重记录、订单状态、销量及 `ORDER/PAID` Outbox。对需要额外查证的已验证通知，在同一事务保存必要证据和对账任务。提交后返回 HTTP `200` 及精确小写纯文本 `success`。已处理且内容一致的重放返回相同应答。事务失败时返回 `failure`，允许支付宝重发。

### 7.2 定时查单

1. 扩展 `PaymentRecoveryScheduler` 的候选规则，扫描已经开放过支付宝收银台的待确认订单、需确认关单的订单和待退款的记录。按渠道分派，分页并按失败情况退避。多实例按订单短期互斥以控制重复远端调用，以数据库锁和版本保证最终正确。
2. 使用 `AlipayTradeQueryRequest` 和 `alipay.trade.query`，优先用本地 `out_trade_no` 查询。配置支付宝公钥并验证 SDK 对业务成功响应的验签行为，拒绝缺签名、坏签名或字段不匹配的成功结果。在订单绑定的自营应用上下文中查询，校验返回的商户订单号、渠道交易号、金额与状态。查询响应模型没有 `seller_id` 时使用直接收款应用的账户隔离作为身份边界。出现显式币种时要求与国内产品语义一致。 [交易查询规范][query]
3. 远端请求放在事务外。短事务重锁订单，校验渠道、引用、金额、支付版本和状态。快照过期时重新读取并核验。管理员主动核验走同一规则。

### 7.3 状态推进

| 支付宝观测结果 | 订单处理 |
| --- | --- |
| `TRADE_SUCCESS`、`TRADE_FINISHED` | 核验通过后使待支付订单进入 `PAID`。本地已取消或从取消态删除的订单进入冲突款补偿，保留原履约状态。 |
| `WAIT_BUYER_PAY` | 保持待付款，截止后进入关单核验。 |
| `TRADE_CLOSED` | 结合关单应答、支付记录及退款证据区分未付关闭和全额退款，未付关闭可进入取消流程，退款进入退款对账。 |
| 查无交易、限流、超时或未知状态 | 状态待确认，按重试计划对账。关单后是否可释放库存按第 8 节判断。 |

Webhook、定时查单和管理员同步使用同一收款状态推进服务。仅首次合法 `PAID` 转移写入交易绑定、销量和 `ORDER/PAID` Outbox。复用已有邮件及库存链路。乱序通知按当前状态和交易证据处理，存在关闭或退款证据时先查证再决定是否入账。

## 8. 关单、退款与运营

- 用户取消、订单超时以及已创建订单的换币请求都经过渠道关单核验。关单期间冻结收银台重开。对支付宝查询有未付交易时调用 `alipay.trade.close`，再查最终状态。订单行锁内复核支付版本，确认未收款终结后取消订单并恢复库存。
- `pageExecute` 生成的跳转可能已经交给用户，而支付宝尚无交易。一次 `ACQ.TRADE_NOT_EXIST` 只能说明查询当时未找到。发布过跳转的订单，仅在验证绝对 `time_expire` 已被渠道强制执行、超过约定缓冲且再次核验仍无交易后，才能按未付款处理。沙箱和目标环境需覆盖“到期后首次访问此前签出的链接”和“到期前发起但临界时支付”。
- 取消与到账并发时，若渠道已经收款则按同一入账规则处理。若本地取消已提交，只触发退款补偿。支付宝退款使用 `alipay.trade.refund`，退款尝试绑定稳定的 `out_request_no`、原 `trade_no` 和 `CNY` 金额。结果不明时用 `alipay.trade.fastpay.refund.query` 对同一退款请求查询。部分退款入口按现有产品规则和签约能力启用，可退款金额基于订单剩余额度。退款失败或退款窗口结束时进入现有任务重放和人工处理。 [电脑网站支付的关单与退款][page] · [交易退款规范][refund]
- `AdminPanelUI/` 展示渠道、币种、本地和渠道状态、商户号关联、对账时间、金额匹配结果与退款状态，保留查单和“核验并同步”权限区分。客户结果页、订单详情、订单列表和邮件使用订单实际币种格式化金额。
- 灰度时分别验证沙箱与目标商户环境。收款暂停使用 `ALIPAY_CHECKOUT_ENABLED=false`，存量通过回调、查单及退款流程收敛。记录验签失败、金额不符、待确认积压、关单失败和退款补偿指标，日志只保留诊断所需的非敏感信息。

## 9. 实施顺序与验收

| 阶段 | 可交付验收 |
| --- | --- |
| 1. SDK 与配置 | 锁定 ALL 版本，验证 Java 25 上证书限制、SDK 响应验签及传递依赖。覆盖默认禁用、启用参数缺失、沙箱与生产配置隔离。 |
| 2. 币种与报价 | 默认 `USD`，下单前 `USD`/`CNY` 双向切换。核对多 SKU 舍入、金额边界、价格或汇率变动后重新确认、同键跨币种冲突、原请求重放及旧订单兼容。 |
| 3. 收银台与通知 | 用 SDK 实际签名生成回调夹具。覆盖合法支付、坏签名、重复字段、错商户、串单、金额偏差、`notify_id` 重放与事务失败后的重发。 |
| 4. 查询与资金生命周期 | 覆盖回调缺失时查询入账、回调和查单并发、已支付后收到较早状态、关单与支付竞态、旧链接到期、多实例重复任务、补偿退款重放。对账核实一个订单只产生一次收款事件。 |
| 5. 双端与目标环境 | 客户验证切换币种、跳转、回跳等待、继续支付和安全换币。管理员验证币种展示、只读查单、同步及退款权限。完成支付宝桌面链路及已启用移动链路的签约、沙箱和真实支付验收，再开启新单入口。 |

## 10. 接入配置与上线验收

- 在部署环境注入 `.env.example` 中列出的支付宝配置，先使用沙箱应用、商户、密钥及网关完成验签和查单。`CHECKOUT_USD_TO_CNY_RATE` 使用运营确认的正十进制汇率，最多八位小数。
- Gradle 固定 Java ALL SDK `4.40.630.ALL` 的下载摘要，并在构建产物中移除清空 JVM 证书限制的静态初始化。独立 JVM 测试验证 SDK 加载后的证书限制。沙箱和生产密钥分别管理。
- 配置 `ALIPAY_ENABLED=true` 后，可使用 `/api/payments/alipay/webhook` 处理存量通知并进行对账和退款。验收新单流程后使用 `ALIPAY_CHECKOUT_ENABLED=true` 开放人民币报价与跳转。移动签约及手机验收通过后再开启 `ALIPAY_WAP_ENABLED`。
- 沙箱及实际商户需要分别确认真实通知可达、直连商户身份、签名查单、网关绝对截止时间、超期旧链接及关单后的退款行为。`TRADE_CLOSED` 的资金来源不明确时，管理端显示待核验，供运营结合支付宝账单处理。

[sdk]: https://github.com/alipay/alipay-sdk-java-all/blob/master/v2/README.md
[page]: https://s.apifox.cn/apidoc/docs-site/3618910/doc-3271411
[wap]: https://developer.alibaba.com/docs/doc.htm?articleId=107090&docType=1&treeId=203
[notify]: https://developer.alibaba.com/docs/doc.htm?articleId=105902&docType=1&treeId=270
[query]: https://s.apifox.cn/apidoc/docs-site/3618910/doc-3306915
[refund]: https://s.apifox.cn/apidoc/docs-site/3618910/doc-3306923
