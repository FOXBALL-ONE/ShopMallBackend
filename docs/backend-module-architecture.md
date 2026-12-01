# ShopMall 后端模块与关系分析

> 分析日期：2026-11-29。本文依据当前工作区源码进行静态分析，覆盖商城主后端 `src/main/kotlin/top/foxball/shopmall/`。本文不代表运行环境验收结果，也不将历史分支、其他工作区或设计方案视为当前已实现能力。

## 1. 整体架构

当前后端是一个 **Spring Boot 单体应用，采用技术分层组织代码**。业务模块共同使用数据库、Redis 和应用进程，模块边界主要由类和业务职责划分，没有拆成多个 Gradle 子模块。

主要技术包括 Kotlin、Spring Boot、Spring MVC、Spring Security、Spring Data JPA、JdbcTemplate、PostgreSQL、Redis、JavaMail、Actuator 和 Micrometer。

依据：[工程定义](../settings.gradle.kts)、[构建依赖](../build.gradle.kts)。

### 1.1 代码组织

| 目录 | 职责 |
| --- | --- |
| `controller/` | 客户端、公共接口及支付、物流回调入口；部分管理入口也在此目录 |
| `controller/admin/` | 管理员及内部人员使用的后台接口 |
| `service/`、`service/impl/` | 业务服务接口、实现与业务协调逻辑 |
| `service/payMent/` | 支付渠道接口及 Stripe、支付宝适配 |
| `entity/jdbc/` | 关系型数据库实体与相关业务模型 |
| `repository/` | JPA Repository、JDBC 查询、锁与条件更新 |
| `authentication/` | JWT、认证过滤器、令牌签发与刷新 |
| `logistics/` | 承运商接口、注册表和具体实现 |
| `logging/`、`metrics/`、`ratelimit/` | 日志、指标与限流能力 |
| `config/` | 配置属性、组件装配、调度及启动初始化 |
| `shared/`、`handler/` | 统一响应、异常处理及共享能力；其中也包含部分订单、支付和物流逻辑 |

客户接口主要位于 `/api/**`，管理接口主要位于 `/admin/api/**`。两类入口复用业务服务。管理员、客服与顾客共用用户体系，通过权限规则控制访问范围。

### 1.2 工程范围

- `frontend/` 是面向顾客的前端，`AdminPanelUI/` 是管理前端，两者不是后端业务模块。
- `back/` 是另一个独立 Nuxt 客户端工程，不能根据目录名称将其认定为商城后端。
- `TemplateGeneration/` 是独立的 Nuxt/Nitro 工程，包含自身的认证、项目、资源和生成任务等能力，未纳入根 Gradle 构建。本文不将其计入商城主后端模块；其实际部署情况未核验。

## 2. 模块清单

按职责可划分为以下 15 组。这是业务划分，不代表存在 15 个独立工程或部署单元。

| 模块 | 主要职责 | 代表入口或实现 | 主要关联 |
| --- | --- | --- | --- |
| 用户与认证权限 | 注册登录、邮箱验证、密码重置、用户资料、地址、后台会话、客服授权 | `AuthController`、`UserService`、`AdminSessionController`、`AdminAccessService` | 所有需要身份和权限的业务 |
| 商品目录与库存 | 商品、SKU、类型属性、分类、标签、媒体、库存调账 | `ProductService`、`ProductVariantService`、`AdminProductService` | 购物车、订单、评价、推荐、文件 |
| 购物车 | 保存用户选择的 SKU 和数量，读取当前价格与库存 | `ShoppingCartService` | 用户、商品 SKU |
| 订单与结算 | 报价、金额计算、创建订单、取消、超时、订单完成及查询 | `CheckoutQuoteService`、`OrderService`、`OrderCheckoutService` | 用户地址、SKU、支付、物流 |
| 支付与退款 | Stripe、支付宝、支付回调、退款、对账、争议及失败任务恢复 | `OrderPaymentService`、`AlipayOrderPaymentService`、`PaymentTaskService` | 订单、库存、物流、Outbox |
| 物流履约 | 创建运单、分配订单商品、发货、轨迹、签收、轮询及任务恢复 | `ShipmentService`、`ShipmentOutboxProcessor`、`ShipmentRecoveryService` | 订单、支付状态、承运商、邮件 |
| 文件存储 | 上传、元数据、签名下载、文件删除与引用检查 | `FileService`、`FileLinkSigner` | 用户、商品媒体、工单附件、订单快照 |
| 客服工单 | 咨询及售后工单、认领分派、回复、附件、状态流转 | `SupportTicketService` | 用户、客服权限、订单、文件 |
| 商品评价 | 评论提交、审核、展示、商品评分汇总 | `CustomerReviewService` | 用户、商品 |
| 首页推荐 | 推荐方案、栏目、分组、商品选择、自动推荐、发布排期 | `HomeRecommendationService`、`AdminHomeRecommendationService` | 商品、分类、标签、类型 |
| 公告 | 草稿、发布排期、下线、展示、用户阅读状态、审计 | `AnnouncementService` | 用户、后台权限 |
| 经营概览与运营报表 | 订单及业务状态数量、低库存、订单趋势、新增客户统计 | `AdminDashboardService`、`AdminDashboardReportRepository` | 订单、用户、商品、物流、工单 |
| 系统状态 | 应用、JVM、HTTP、数据库连接池、Redis、磁盘状态 | `AdminSystemStatusService` | Actuator、Micrometer、基础设施 |
| 日志管理 | 动态日志配置、实时查看、历史查询、文件保留与清理 | `LoggingSettingsService`、`LiveLogService`、`LogHistoryService` | Redis 配置同步、本地日志文件 |
| 接口限流 | 用户及匿名 IP 限流、运行时策略管理 | `ApiRateLimitService`、`AdminRateLimitController` | 请求过滤器、认证信息、Redis |

邮件、Outbox 和定时调度是多业务共享的支撑能力，详见第 6 节。

## 3. 模块关系

### 3.1 业务关系图

下图实线表示访问或影响方向，虚线表示业务关联。箭头不意味着所有访问都通过目标模块的 Service 完成；当前源码存在直接访问其他业务 Repository 的情况。

```mermaid
flowchart TD
    CART[购物车] -->|读取 SKU 与现价| PRODUCT[商品与库存]
    ORDER[订单与结算] -->|读取规格、扣减库存| PRODUCT
    ORDER -->|发起支付或退款| PAYMENT[支付与退款]
    PAYMENT -->|更新付款状态| ORDER
    PAYMENT -->|销量、退款库存处理| PRODUCT

    ADMIN[管理员履约操作] --> SHIPMENT[物流履约]
    SHIPMENT -->|读取订单、更新交付状态| ORDER
    PAYMENT -->|全额退款时关闭未完成履约| SHIPMENT

    TICKET[客服工单] -.关联订单.-> ORDER
    TICKET -->|附件授权与读取| FILE[文件存储]
    PRODUCT -->|商品图片和视频| FILE

    REVIEW[商品评价] -->|审核后更新评分| PRODUCT
    HOME[首页推荐] -->|查询商品、分类、标签| PRODUCT

    DASH[经营概览] -->|跨业务聚合查询| ORDER
    DASH --> PRODUCT
    DASH --> SHIPMENT
    DASH --> TICKET
```

用户权限横跨这些模块。公告主要关联用户阅读状态，业务上相对独立。

### 3.2 三类依赖关系

| 关系类型 | 当前项目中的例子 | 理解方式 |
| --- | --- | --- |
| 同步服务调用 | 订单调用报价服务，工单调用文件服务，支付调用渠道适配器 | 当前调用链中直接执行，调用方需要处理成功或失败 |
| 跨业务 Repository 访问 | 订单直接扣 SKU 库存，物流直接更新订单，报表直接聚合多业务表 | 业务之间共享数据模型和事务边界，修改时需联合评估 |
| 异步事件与任务 | 支付回调后续处理、支付对账、退款补偿、物流任务、订单邮件 | 经 Outbox 和 Redis Stream 投递，可能重试或需要人工恢复 |

商品、订单、支付和物流之间的关系最紧密。当前项目的业务边界没有完全通过独立服务接口隔离。

## 4. 核心数据归属与实体关系

| 数据关系 | 当前实现及意义 |
| --- | --- |
| 商品 → SKU | 一个商品包含多个 SKU；价格、库存和销量主要保存在 SKU |
| 商品 → 类型、分类、标签 | 结构化关联，用于规格约束、展示、检索和推荐 |
| 商品类型 → 属性定义 | 约束商品级及 SKU 级属性 |
| 购物车 → 购物车项 → SKU | 保存当前选择的 SKU 与数量，展示时读取实时商品信息 |
| 订单 → 订单明细 | 明细保存商品/SKU 标识、成交价格及商品快照，保留购买时的信息 |
| 订单 → 收货地址 | 保存地址快照，避免用户修改地址影响历史订单 |
| 运单 → 订单、订单行 | 通过订单 ID、订单行 ID 关联；运单行保存履约数量及商品快照 |
| 工单 → 订单 | 可空的 JPA 订单关联；售后工单要求关联订单 |
| 工单 → 消息 → 附件 → 文件 | 工单服务负责业务权限，文件服务负责底层内容读取 |
| 商品媒体 → 文件 | 主要通过 URL 关联；删除文件时还检查商品及订单快照引用 |
| 推荐配置 → 商品、分类、标签 | 保存标识并查询商品域数据，未复制另一套商品主数据 |
| 公告 → 用户状态 | 记录用户阅读、展示等状态，并保留公告操作审计 |
| Outbox → 订单或运单等聚合 | 保存聚合类型、ID、事件类型与负载，不是直接的 JPA 对象关联 |

商品与订单之间需要区分实时数据和历史快照：修改商品名称、价格或图片，不应被理解为历史订单随之重新定价。文件删除又需要检查历史订单快照，因此存在反向引用保护。

源码入口：

- [Product.kt](../src/main/kotlin/top/foxball/shopmall/entity/jdbc/Product.kt)
- [OrderEntity.kt](../src/main/kotlin/top/foxball/shopmall/entity/jdbc/OrderEntity.kt)
- [ShipmentItem.kt](../src/main/kotlin/top/foxball/shopmall/entity/jdbc/ShipmentItem.kt)
- [SupportTicket.kt](../src/main/kotlin/top/foxball/shopmall/entity/jdbc/SupportTicket.kt)
- [StoredFileRepository.kt](../src/main/kotlin/top/foxball/shopmall/repository/StoredFileRepository.kt)

## 5. 关键业务链路

### 5.1 购物车、报价与下单

```text
用户选择商品 SKU
    → 购物车保存 SKU 与数量
    → 下单接口独立接收 SKU ID、数量及地址等信息
    → 报价与校验
    → 下单事务重新校验并扣减可售库存
    → 保存订单、订单明细及地址/商品快照
    → 发起支付
```

这里有两个重要边界：

1. 购物车不占用库存。订单接口没有调用 `ShoppingCartService`，也不会在下单事务中自动清空购物车。
2. 报价本身不扣库存，也不保证下单时仍然有库存。库存占用发生在创建订单的事务内，通过扣减 SKU 可售数量实现。

商品源价格及配送政策金额以 USD 为基准。当前报价支持 USD/Stripe 和 CNY/支付宝；人民币报价按配置汇率换算，CNY 订单保存人民币金额及结算汇率。当前报价逻辑中的税费、优惠金额为零。

源码入口：[ShoppingCartServiceImpl.kt](../src/main/kotlin/top/foxball/shopmall/service/impl/ShoppingCartServiceImpl.kt)、[CheckoutQuoteService.kt](../src/main/kotlin/top/foxball/shopmall/service/impl/CheckoutQuoteService.kt)、[OrderServiceImpl.kt](../src/main/kotlin/top/foxball/shopmall/service/impl/OrderServiceImpl.kt)。

### 5.2 支付成功、取消与库存

| 阶段 | 库存及订单行为 |
| --- | --- |
| 报价 | 检查库存、计算金额，不扣库存 |
| 下单 | 在订单事务内扣减可售库存，作为订单占用 |
| 支付成功 | 推进订单及付款状态，增加 SKU 销量，不再次扣库存 |
| 客户取消 | 核实渠道状态并满足关单条件后，取消订单并释放库存 |
| 超时取消 | 到期仅触发检查；仍需确认未收款且可关闭交易，不能直接释放正在支付中的订单库存 |
| 迟到收款 | 已取消订单后续发生收款时，进入退款补偿流程 |

Stripe 回调验签、去重落库后，后续处理通过 Outbox 执行。支付宝通知在充分校验后可以直接确认收款；需要进一步核验的情况进入支付对账。

两个渠道并未完全通过同一个对称接口接入：Stripe 使用 `PaymentInterface` 实现，支付宝使用专用 Gateway 和订单协调服务，订单层存在渠道分支。

`OrderStatus` 表示订单生命周期，`OrderPaymentStatus` 表示付款和退款状态。订单取消后仍可能处于资金补偿阶段，不能仅凭订单业务状态判断资金处理已经结束。

源码入口：[OrderCollection.kt](../src/main/kotlin/top/foxball/shopmall/service/impl/OrderCollection.kt)、[OrderPaymentServiceImpl.kt](../src/main/kotlin/top/foxball/shopmall/service/impl/OrderPaymentServiceImpl.kt)、[AlipayOrderPaymentService.kt](../src/main/kotlin/top/foxball/shopmall/service/impl/AlipayOrderPaymentService.kt)、[OrderTimeoutProcessor.kt](../src/main/kotlin/top/foxball/shopmall/service/impl/OrderTimeoutProcessor.kt)。

### 5.3 支付、发货、签收与订单完成

```text
支付确认 PAID
    → 管理员创建运单并分配订单行
    → 管理员执行发货
    → 运单进入运输状态，订单首次进入 SHIPPED
    → 运单签收
    → 物流服务汇总全部订单行及相关包裹
    → 满足全部交付条件后，订单进入 DELIVERED
    → 客户确认订单完成，进入 COMPLETED
```

- 支付成功事件当前用于付款确认邮件等处理，**不会自动创建运单或发货**。
- 第一张运单发出即可使订单进入 `SHIPPED`，该状态不代表所有商品已发出。
- 当前支持将不同订单行分配到不同运单，但要求一条订单行的完整数量一起分配，不支持将同一订单行的数量再拆成多个包裹。
- 物流服务在当前事务内直接访问 `OrderRepository` 汇总并更新订单状态，不依赖异步消费才能推进签收状态。
- 运单分配的释放不等于商品库存回补；商品库存由订单和支付相关逻辑管理。

源码入口：[AdminShipmentController.kt](../src/main/kotlin/top/foxball/shopmall/controller/admin/AdminShipmentController.kt)、[ShipmentServiceImpl.kt](../src/main/kotlin/top/foxball/shopmall/service/impl/ShipmentServiceImpl.kt)、[OutboxMessageHandler.kt](../src/main/kotlin/top/foxball/shopmall/service/impl/OutboxMessageHandler.kt)。

### 5.4 退款与履约关闭

```text
退款申请
    → 保存退款状态和处理任务
    → 调用支付渠道并确认退款结果
    → 确认全额退款
    → 检查库存、销量及未完成物流
    → 回补能够确认尚未发货的库存
    → 关闭相关未完成履约，必要时发布远程面单取消任务
    → 不确定数量进入人工核查
```

退款同时涉及资金、库存和履约。已发货商品不自动回库；远程面单取消也不能单独证明货物尚未被揽收。部分退款不会触发这套全额退款库存处理。

订单上的退款库存处理标记与锁用于防止重复处理。取消时已经释放的库存，不应在迟到付款的退款确认后再次回补。若库存处理存在差异，会记录人工核查任务，不能把退款成功理解为库存已经全部自动修复。

源码入口：[PaymentInventoryService.kt](../src/main/kotlin/top/foxball/shopmall/service/impl/PaymentInventoryService.kt)、[ShipmentOutboxProcessor.kt](../src/main/kotlin/top/foxball/shopmall/service/impl/ShipmentOutboxProcessor.kt)。

### 5.5 客服工单与权限

```text
顾客创建咨询或售后工单
    → 校验顾客身份；关联订单时校验订单归属
    → 客服认领，或管理员分派
    → 回复、处理及附件访问
    → 已解决或关闭
```

- 顾客只能操作自己的工单。
- 客服访问可领取或自己负责的工单，回复和处理前需要成为负责人；管理员可以分派和转派。
- 附件下载先经过工单可见性和附件归属校验，再调用文件服务读取。
- 顾客追问可以重新打开已解决工单；关闭后的工单不继续发消息或重新打开。
- 撤销客服权限或停用账号，会同步影响会话有效性和未关闭工单的分配。
- **工单关联订单，但当前工单服务不直接调用退款服务。** 售后沟通与资金退款属于不同操作流程。

源码入口：[SupportTicketServiceImpl.kt](../src/main/kotlin/top/foxball/shopmall/service/impl/SupportTicketServiceImpl.kt)、[SupportRoleAuthorizationService.kt](../src/main/kotlin/top/foxball/shopmall/service/SupportRoleAuthorizationService.kt)。

### 5.6 评价、推荐与公告

- **商品评价**：提交后进入待审核状态；审核、删除或修改已通过评价时，同步重算商品评分。当前没有自动核验订单购买记录，`verifiedPurchase` 可由管理员审核设置。
- **首页推荐**：通过方案、栏目、分组和条目组织展示内容，引用商品、分类、标签等数据；支持手工选择、自动策略和发布排期。
- **公告**：独立维护发布生命周期、用户阅读状态及管理审计。
- 公告和推荐通过定时任务推进发布及过期状态，不应根据“定时发布”推断存在用户消息推送链路。

源码入口：[CustomerReviewServiceImpl.kt](../src/main/kotlin/top/foxball/shopmall/service/impl/CustomerReviewServiceImpl.kt)、[HomeRecommendationServiceImpl.kt](../src/main/kotlin/top/foxball/shopmall/service/impl/HomeRecommendationServiceImpl.kt)、[AnnouncementServiceImpl.kt](../src/main/kotlin/top/foxball/shopmall/service/impl/AnnouncementServiceImpl.kt)。

## 6. 共享基础设施与异步处理

### 6.1 Outbox 与 Redis Stream

实际异步链路为：

```mermaid
flowchart LR
    BUSINESS[业务事务] --> OUTBOX[数据库 Outbox]
    OUTBOX --> RELAY[OutboxRelayScheduler]
    RELAY --> STREAM[Redis Stream]
    STREAM --> CONSUMER[OrderEventConsumer]
    CONSUMER --> HANDLER[OutboxMessageHandler]
    HANDLER --> PAYMENT[支付对账与退款补偿]
    HANDLER --> SHIPMENT[物流任务]
    HANDLER --> MAIL[订单邮件]
```

该机制用于失败重试、任务恢复和人工重放。支付任务恢复归交易域，物流任务恢复归物流域，二者共享底层存储和投递机制，但各自受到业务状态和权限约束。

常规任务状态为 `PENDING → SENT → ACKNOWLEDGED`。投递失败耗尽可以进入 `DEAD`；消费失败耗尽可以进入 `NEEDS_REPLAY`。部分 Outbox 记录直接用于审计、幂等凭据或人工核查，并不进入普通消费流程。

业务数据与 Outbox 能否原子提交，取决于调用方的真实数据库事务。数据库、Redis 和外部服务之间存在不同事务边界；这些机制提供重试和去重能力，不能直接推导出外部副作用严格只执行一次。

源码入口：[OutboxEvent.kt](../src/main/kotlin/top/foxball/shopmall/entity/jdbc/OutboxEvent.kt)、[OutboxEventRepository.kt](../src/main/kotlin/top/foxball/shopmall/repository/OutboxEventRepository.kt)、[OutboxMessageHandler.kt](../src/main/kotlin/top/foxball/shopmall/service/impl/OutboxMessageHandler.kt)。

### 6.2 其他共享能力

| 基础能力 | 主要用途与边界 |
| --- | --- |
| PostgreSQL、JPA、JdbcTemplate | 业务持久化、行锁、跨表查询与报表聚合 |
| Redis | 刷新令牌、验证码、短期报价、限流、幂等协调、消息流、配置同步 |
| SMTP 邮件 | 验证码、密码重置、付款/退款/发货通知 |
| 本地文件系统 | 上传文件、日志文件；数据库保存文件元数据 |
| 定时任务 | 订单超时、支付恢复、物流轮询、订单交付协调、公告及推荐排期、历史数据清理 |
| 统一响应与异常处理 | 统一 API 输出和业务错误转换 |
| Actuator 与 Micrometer | 运行状态和应用指标；是否接入外部监控平台需另行核验 |

邮件存在两种调用方式：验证码、密码重置主要在请求链路中直接调用 SMTP；订单通知通过 Outbox 触发，消费者最终仍同步发送邮件。发送成功与任务确认不是一个原子操作，重试时仍需考虑重复邮件。

日志内容存放在本地文件及本实例缓冲区；Redis 用于日志配置同步，不是集中日志内容存储。

## 7. 主要耦合点与修改影响

| 修改范围 | 需要联合评估的模块 | 原因 |
| --- | --- | --- |
| SKU 身份、价格、库存及删除规则 | 商品、购物车、订单、支付退款 | 订单直接扣减 SKU 库存；商品修改和删除会检查订单及购物车引用 |
| 订单状态和付款状态 | 订单、支付、物流、报表 | 状态参与支付补偿、发货资格、交付汇总和统计 |
| 退款处理 | 支付、库存、物流、邮件 | 全额退款涉及库存回补、履约关闭和通知 |
| 用户删除、停用及客服授权 | 用户、会话、工单、订单、文件 | 存在历史数据保护、会话失效和工单释放逻辑 |
| 文件删除 | 文件、商品、订单、工单 | 需要检查媒体 URL、历史订单快照及附件引用 |
| Outbox 事件与清理策略 | 支付、物流、邮件、任务恢复 | 同一存储同时承担异步投递、恢复依据及部分审计职责 |
| 报表统计口径 | 经营报表、订单、用户，扩展时还涉及退款 | 当前报表直接访问业务数据，指标含义受状态和时间归属影响 |

最紧密的业务组合是 **商品库存—订单—支付—物流**。这四组逻辑共享状态与数据库事务，修改其中一组时通常需要联合验证。经营概览主要跨业务读取数据；用户生命周期和文件删除则具有较广的写入或引用检查范围。

源码入口：[AdminDashboardServiceImpl.kt](../src/main/kotlin/top/foxball/shopmall/service/impl/AdminDashboardServiceImpl.kt)、[UserServiceImpl.kt](../src/main/kotlin/top/foxball/shopmall/service/impl/UserServiceImpl.kt)、[ProductVariantServiceImpl.kt](../src/main/kotlin/top/foxball/shopmall/service/impl/ProductVariantServiceImpl.kt)。

## 8. 当前实现边界

### 8.1 物流供应商

当前具体承运商实现只有 `ManualCarrier`。已存在承运商接口、回调和轮询框架，以及其他承运商名称或枚举，不代表对应第三方物流服务已经接通。

依据：[ManualCarrier.kt](../src/main/kotlin/top/foxball/shopmall/logistics/ManualCarrier.kt)。

### 8.2 经营报表与销售分析

当前已有 Dashboard 及基础运营报表：订单和其他业务状态数量、低库存、本期/前期/每日订单与新增客户等。

现有收入统计按订单创建日归属，对已付款订单金额分币种求和；未扣除退款形成净收入，也不等同于按实际收款日归属的销售分析。当前商城主后端源码中没有独立的 `AdminSalesAnalyticsController/Service/Repository` 实现。

依据：[AdminDashboardReportRepository.kt](../src/main/kotlin/top/foxball/shopmall/repository/AdminDashboardReportRepository.kt)。

### 8.3 其他功能范围

在本次源码覆盖范围内，未发现优惠券、积分、会员权益、采购和多仓的独立模块。订单折扣字段和 SKU 的单一库存数量，本身不能代表这些业务能力已经实现。

同样，售后工单不等于自动退款，商品评价的已购标记不等于自动购买校验，运单取消也不等于商品自动回库。

## 9. 核查范围与限制

- 依据当前源码，分别分析了交易支付、商品内容、身份与客服、物流履约、平台运维五组职责，并交叉核对关键链路。
- 本次只读分析未修改业务代码，未启动应用，未执行构建或测试，未核验实际支付、物流、邮件及部署配置。
- 本文描述的是代码中的模块职责、调用方向和处理机制，不代表外部服务已经可用，也不代表所有运行场景均已验收。
