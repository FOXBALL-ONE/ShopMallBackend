# ShopMall 后端第二轮修复复核

本次复核依据[第二轮审查](README.md)、[修复报告](REPAIR.md)和各模块原始报告，检查基线 `0c85a18408ab1b9ae517f5787175483aa2e40b3c` 到当前工作区的改动，包括新增源码和测试。复核范围涵盖后端 15 组，以及公告、支付任务、运单和日志的管理端交界。[源码文件校验清单](../../.scratch/backend-review-r2/post-repair-source-sha256.txt)

六个子代理使用 `auto/gpt-6.2-sol` 和 `high` 并行复核。主代理集中重跑测试，核对模块交界和证据等级。数据库使用测试配置，支付、邮件和承运商使用测试替身。

## 复核结论

去重后记录 **28 项复核条目，15 项 P2、13 项 P3**，其中包括已定位的缺陷、旧数据兼容缺口及依赖部署条件的风险。各条目标明证据等级。优先处理 Stripe 退款提交入口、库存核查历史记录的结案死角，以及管理端存量 SKU 改价。混合版本日志续页和实时缓冲区配置应纳入升级验收。

### 账号、文件、工单与评价

| 编号 | 优先级 | 场景及当前结果 | 证据 |
| --- | --- | --- | --- |
| R01-1 | P3 | 环境认证模式下，重置密码的数据库事务回滚后，链接可在有效期内重试，原会话却可能已在 Redis 被撤销。 | 源码。现有测试模拟会话撤销，数据库回滚与 Redis 会话联动待验证。[密码重置事务](../../src/main/kotlin/top/foxball/shopmall/service/impl/PasswordResetServiceImpl.kt#L116) · [会话撤销](../../src/main/kotlin/top/foxball/shopmall/shared/RefreshTokenStore.kt#L197) |
| R07-1 | P2 | 新头像或首页分类图可保存缺少有效签名的受管图片地址，顾客读取图片失败，删除端却仍将文件视为在用。另有普通外链与本地资源路径重合时可能阻止删除的问题。 | 保存、读取和删除的源码条件交叉核对。两组报告中的同一引用契约问题合并。[引用写入](../../src/main/kotlin/top/foxball/shopmall/service/impl/FileServiceImpl.kt#L186) · [图片读取校验](../../src/main/kotlin/top/foxball/shopmall/service/impl/ProductImageServiceImpl.kt#L84) · [引用查询](../../src/main/kotlin/top/foxball/shopmall/repository/StoredFileRepository.kt#L59) |
| R07-2 | P3 | 文件恢复调度可能在下载已选定暂存路径后将其移回原路径。即使文件已恢复，当前 HTTP 响应仍可能无法打开之前选定的资源。 | 源码确认时序窗口，最终 HTTP 表现待并发测试。[文件选择](../../src/main/kotlin/top/foxball/shopmall/service/impl/FileServiceImpl.kt#L152) · [调度恢复](../../src/main/kotlin/top/foxball/shopmall/service/impl/FileServiceImpl.kt#L515) · [下载响应](../../src/main/kotlin/top/foxball/shopmall/controller/FileController.kt#L234) |
| R08-1 | P2 | 环境认证模式下，已进入创建流程的售前工单与账号彻底删除并发时，如果删除先提交，创建流程可能仍留下已删除账号名下的工单。 | 源码及仓库基线约束，实际双事务提交结果待确认。[工单创建](../../src/main/kotlin/top/foxball/shopmall/service/impl/SupportTicketServiceImpl.kt#L62) · [权限复查](../../src/main/kotlin/top/foxball/shopmall/service/AdminAccessService.kt#L83) · [写入协调](../../src/main/kotlin/top/foxball/shopmall/service/SupportTicketRequestProtection.kt#L153) |
| R08-2 | P2 | 工单 Redis 占用建立后、数据库提交前退出进程，合法同键重试可能继续收到 409，直到默认 900 秒的占用到期。 | 源码故障路径，进程中断待实证。现有回归测试覆盖常规事务回滚和提交后 Redis 写入失败。[幂等处理](../../src/main/kotlin/top/foxball/shopmall/service/SupportTicketRequestProtection.kt#L147) · [默认有效期](../../src/main/kotlin/top/foxball/shopmall/config/SupportTicketProperties.kt#L17) |
| R09-1 | P3 | 评价页码与页大小计算出的偏移超过 JPA 整数范围时，顾客端和管理端均可能返回 500。 | 控制器及本地 JPA 依赖行为，现有测试使用模拟仓储。[顾客端](../../src/main/kotlin/top/foxball/shopmall/controller/CustomerReviewController.kt#L42) · [管理端](../../src/main/kotlin/top/foxball/shopmall/controller/admin/AdminCustomerReviewController.kt#L41) |

### 商品、购物车与订单

| 编号 | 优先级 | 场景及当前结果 | 证据 |
| --- | --- | --- | --- |
| R02-1 | P2 | 商品类型添加必填规格后，管理员只改存量 SKU 价格会被商品编辑页的当前规格校验先行拦截。后端允许保留原规格改价。 | 前后端分支对照，现有集成测试覆盖后端改价。[商品编辑校验](../../AdminPanelUI/app/components/ProductFormDrawer.vue#L358) · [保存入口](../../AdminPanelUI/app/components/ProductFormDrawer.vue#L490) · [后端回归](../../src/test/kotlin/top/foxball/shopmall/service/ProductCatalogRegressionIntegrationTest.kt#L117) |
| R02-2 | P3 | 升级前已把图片误存为展示视频的商品，只修改名称或价格仍会提交原地址，服务重新校验后拒绝保存。须先清除或替换旧媒体。 | 历史诊断与当前源码对照。[旧数据来源](modules/02.md) · [商品更新](../../src/main/kotlin/top/foxball/shopmall/service/impl/ProductServiceImpl.kt#L264) · [媒体校验](../../src/main/kotlin/top/foxball/shopmall/service/impl/ProductServiceImpl.kt#L302) |
| R03-1 | P3 | 结算清理重试时，已经改过并恢复到原数量的同一明细仍会被删。顾客的新修改没有独立的版本或时间条件供清理校验。 | 前后端只比较明细身份和预期数量。原回归覆盖改成不同数量与更换明细 ID。[顾客端清理](../../frontend/app/composables/useCustomerCart.ts#L299) · [服务端条件删除](../../src/main/kotlin/top/foxball/shopmall/service/impl/ShoppingCartServiceImpl.kt#L70) |
| R03-2 | P3 | 整商品永久删除直接批量清理购物车明细。与顾客清空或手动移除交错时，购物车事务可能提交对已被删除明细的操作。 | 源码确认两条写路径的锁不同。实际冲突及 HTTP 表现待 PostgreSQL 验证。[商品永久删除](../../src/main/kotlin/top/foxball/shopmall/service/impl/AdminProductServiceImpl.kt#L228) · [批量明细清理](../../src/main/kotlin/top/foxball/shopmall/repository/ProductRepository.kt#L204) · [购物车清空](../../src/main/kotlin/top/foxball/shopmall/service/impl/ShoppingCartServiceImpl.kt#L86) |
| R04-1 | P2 | 历史库存差异任务显示 `ACKNOWLEDGED` 却没有人工结案记录时，订单正确保留，但结案接口拒绝该任务，管理端也无结案入口。核查完成后仍无法解除删除保护。 | 已有测试覆盖保留订单，结案及按钮条件由源码确认。[删除资格](../../src/main/kotlin/top/foxball/shopmall/repository/OrderRepository.kt#L138) · [结案服务](../../src/main/kotlin/top/foxball/shopmall/service/impl/PaymentTaskServiceImpl.kt#L86) · [管理端操作](../../AdminPanelUI/app/pages/payment-tasks/index.vue#L85) |

### 支付、Outbox 与物流

| 编号 | 优先级 | 场景及当前结果 | 证据 |
| --- | --- | --- | --- |
| R05-1 | P2 | 已取消订单迟到支付可经 `PAYMENT_CONFLICT_REFUND` 走退款提交。当 Stripe 创建成功但其后列表暂不可见或查询失败，本地未保存已返回的退款 ID。下一次查询仍不可见时，应用可能用同一个幂等键再请求创建。普通退款申请也走该提交入口。 | 两项新增替身诊断均观察到仓储写入缺少已返回的退款 ID。已有通过的延迟可见回归覆盖另一条取消对账入口。实际渠道退款笔数没有验证。[补偿触发](../../src/main/kotlin/top/foxball/shopmall/service/impl/OrderPaymentServiceImpl.kt#L848) · [提交路径](../../src/main/kotlin/top/foxball/shopmall/service/impl/OrderPaymentServiceImpl.kt#L459) |
| R05-2 | P2 | 邮件发送耗时超过 Outbox 租约时，旧工作者可能仍在执行，新工作者可取得新租约并再次发送。影响付款确认、退款和发货通知。 | 源码确认认领与外部发送分离、旧令牌只约束回写。发生条件取决于部署中的租期和邮件耗时。[认领与处理](../../src/main/kotlin/top/foxball/shopmall/service/impl/OutboxMessageHandler.kt#L50) · [中继选择条件](../../src/main/kotlin/top/foxball/shopmall/repository/OutboxEventRepository.kt#L130) |
| R05-3 | P3 | 升级前已保存 Stripe 退款 ID 和申请时间、但未产生申请通知的订单，对账仍无法补发申请邮件。 | 基线与当前补发条件对照。是否补发旧申请待产品确认。[恢复条件](../../src/main/kotlin/top/foxball/shopmall/service/impl/OrderPaymentServiceImpl.kt#L697) |
| R05-4 | P3 | 历史退款确认任务若只含订单 ID，后台允许重排，但消费者仍缺少退款快照，每次处理都可能再次耗尽重试。 | 源码及现有失败状态测试。历史补发或结案口径待确认。[后台重排](../../src/main/kotlin/top/foxball/shopmall/service/impl/PaymentTaskServiceImpl.kt#L64) · [载荷解析](../../src/main/kotlin/top/foxball/shopmall/service/PaymentRefundNotice.kt#L48) · [现有测试](../../src/test/kotlin/top/foxball/shopmall/service/OutboxMessageHandlerTest.kt#L349) |

物流长快照的完整读回、发货通知失败的筛选和重排均有已有直接回归。共享 Outbox 的重复通知风险纳入 R05-2。真实 SMTP、承运商及多节点行为待验收。[修复说明](REPAIR.md)

### 首页推荐与公告

| 编号 | 优先级 | 场景及当前结果 | 证据 |
| --- | --- | --- | --- |
| R10-1 | P2 | 到点切换时，首页分别读取已发布和已排期方案。如果新方案在两次查询之间从 `SCHEDULED` 变为 `PUBLISHED`，两次查询都可能漏掉它。默认推荐随后可被缓存，默认配置下最长约 60 秒。 | 源码确认两次查询及写入顺序。目标环境仍需验证跨实例切换及缓存时长。[首页读取](../../src/main/kotlin/top/foxball/shopmall/service/impl/HomeRecommendationServiceImpl.kt#L73) · [定时激活](../../src/main/kotlin/top/foxball/shopmall/service/impl/AdminHomeRecommendationServiceImpl.kt#L387) |
| R11-1 | P2 | 历史公告的查询资格可能因为时间过去而纳入从未发布的记录。这是原有公告状态与可见性边界的缺口。 | 防御性源码检查。历史展示资格应在列表和详情处统一。[历史列表](../../src/main/kotlin/top/foxball/shopmall/service/impl/AnnouncementServiceImpl.kt#L437) · [详情判断](../../src/main/kotlin/top/foxball/shopmall/service/impl/AnnouncementServiceImpl.kt#L583) |
| R11-2 | P2 | 公告删除与首次记录已读没有共用公告行锁，事务交错时可能出现孤立阅读状态或一方写入失败。 | 源码确认协调缺口。具体结果取决于数据库约束，待 PostgreSQL 双事务验证。[删除事务](../../src/main/kotlin/top/foxball/shopmall/service/impl/AnnouncementServiceImpl.kt#L270) · [读取状态写入](../../src/main/kotlin/top/foxball/shopmall/service/impl/AnnouncementServiceImpl.kt#L481) |
| R11-3 | P3 | 管理端已能查询删除审计，但三处入口均只请求第一页。超过 50 条的历史记录无法通过该页面继续查看。 | 前端调用及后端分页契约。[管理端读取](../../AdminPanelUI/app/pages/announcements/index.vue#L311) · [API 页大小](../../AdminPanelUI/app/composables/useAnnouncementApi.ts#L98) · [后端分页](../../src/main/kotlin/top/foxball/shopmall/controller/AdminAnnouncementController.kt#L584) |

首页分类图片引用的跨模块缺口见 R07-1。公告过期勘误、等长正文审计和按 ID 查询删除记录均有现有回归。

### 经营报表与系统状态

| 编号 | 优先级 | 场景及当前结果 | 证据 |
| --- | --- | --- | --- |
| R12-1 | P3 | 历史客户若由非 UTC JVM 按本地墙上时间保存，客户和订单可能在报表中被归入不同日期。 | 源码及本地依赖行为。历史数据的写入时区和应采用的口径待核对。[客户时间字段](../../src/main/kotlin/top/foxball/shopmall/entity/jdbc/User.kt#L186) · [报表窗口](../../src/main/kotlin/top/foxball/shopmall/service/impl/AdminDashboardServiceImpl.kt#L72) · [客户日期聚合](../../src/main/kotlin/top/foxball/shopmall/repository/AdminDashboardReportRepository.kt#L79) |
| R12-2 | P3 | 管理端概览金额卡按本期第一项币种选择口径。上期有收入、本期没有收入时，主卡可能显示持平，分币种明细显示下降 100%。 | 此项为原有页面逻辑，后端响应已提供分币种数据。[币种选择](../../AdminPanelUI/app/pages/index.vue#L60) · [金额卡](../../AdminPanelUI/app/pages/index.vue#L235) · [分币种明细](../../AdminPanelUI/app/pages/index.vue#L285) |
| R13-1 | P2 | Spring Boot 连接 URL 指定的 Redis 逻辑库与独立的 `database` 属性不一致时，状态页读取其他库的总键数、过期键数和 TTL。此次改为从同一份 `INFO` 采样后，总键数也受影响。 | 三项诊断中，仓库默认配置和 URL 均指向 DB 7 的对照用例读取了正确指标。两处库号不一致的用例显示，连接取 URL 的库号，指标取独立配置的库号。[逻辑库号与采样](../../src/main/kotlin/top/foxball/shopmall/config/DetailedRedisHealthIndicator.kt#L15) |
| R13-2 | P3 | 单个计时器先读完成次数、再读累计耗时，两次读取之间若有请求完成，计算出的平均值可能超过所显示的最大值。GC 指标也分开读取次数和耗时。 | 采集调用顺序和本地 Micrometer 实现互证。[平均值计算](../../src/main/kotlin/top/foxball/shopmall/service/impl/AdminSystemStatusServiceImpl.kt#L135) · [采样顺序](../../src/main/kotlin/top/foxball/shopmall/service/impl/AdminSystemStatusServiceImpl.kt#L196) |

#### 经营报表与系统状态修复后的口径

- **R12-1** `users.created_at` 是无时区列。JPA 新写入 UTC 的 `LocalDateTime`。历史值没有来源时区，报表按其存储日期归属。订单继续按 UTC 日界归属。滚动部署期间旧节点仍可能生成本地时间，混合期间的历史新增客户可能与同一时刻的订单落在不同日期。[客户日期聚合](../../src/main/kotlin/top/foxball/shopmall/repository/AdminDashboardReportRepository.kt#L79)
- **R12-2** 金额主卡固定展示 USD，同币种缺项按零计算。上期有 USD 收入而本期为零时，主卡显示下降 100%。收入明细按两个周期的币种并集分别展示。[仪表盘](../../AdminPanelUI/app/pages/index.vue#L59)
- **R13-1** 独立 Redis 由 Lettuce 工厂的实际库号匹配 `INFO` 的 `dbN`。总键数、过期键数和 TTL 取自同一条记录。工厂无法提供库号时，仅展示服务器级指标。集群沿用节点与槽位指标。[Redis 健康采样](../../src/main/kotlin/top/foxball/shopmall/config/DetailedRedisHealthIndicator.kt#L44)
- **R13-2** HTTP 和 GC 按计时器读取并复核累计次数与耗时，最多尝试三次。读数持续变化或耗时不可用时保留有效次数，HTTP 耗时按可空契约处理，GC 累计耗时按现有契约回退为零。HTTP 最大值采用 Micrometer 的峰值窗口。当其低于累计平均值时，平均值显示为不可用。各计时器和健康组件各自采样。[计时器采样](../../src/main/kotlin/top/foxball/shopmall/service/impl/AdminSystemStatusServiceImpl.kt#L217)

### 日志与限流

| 编号 | 优先级 | 场景及当前结果 | 证据 |
| --- | --- | --- | --- |
| R14-1 | P2 | 滚动升级混跑时，新节点生成的文件名游标落到旧节点续页会返回 400。反向兼容的整数游标仍按旧位置偏移，轮转后可以重复上一页。 | 新旧接口与管理端传参契约，混合版本部署待验证。[日志接口](../../src/main/kotlin/top/foxball/shopmall/controller/admin/AdminLogController.kt#L299) · [游标读取](../../src/main/kotlin/top/foxball/shopmall/logging/LogHistoryService.kt#L73) · [页面续页](../../AdminPanelUI/app/pages/logs/index.vue#L482) |
| R14-2 | P2 | 延迟的管理端保存处理，在 Redis 重建且本机已应用新配置代次后，仍可能把旧代次重新应用，暂时还原旧级别和模板。 | 源码。现有并发测试覆盖延迟读取，保存后应用走不同入口。[日志保存](../../src/main/kotlin/top/foxball/shopmall/controller/admin/AdminLogController.kt#L163) · [配置应用](../../src/main/kotlin/top/foxball/shopmall/logging/RuntimeLoggingManager.kt#L50) |
| R14-3 | P2 | 按仓库默认的最大记录 `256 KB` 计算，旧版接受的 `LOG_LIVE_BUFFER_BYTES=262144` 低于新版要求的 `527998` 字节，沿用这类配置的实例会在启动时失败。仓库默认缓冲区为 16 MiB。 | 配置规则对照。是否有受影响的部署配置待核对。[环境配置](../../src/main/resources/application.yaml#L202) · [缓冲区校验](../../src/main/kotlin/top/foxball/shopmall/logging/LoggingProperties.kt#L53) |
| R14-4 | P2 | 实时日志轮询与刷新按钮不重新读取写入状态。页面可能在磁盘故障后继续显示旧状态。Redis 不可用时，设置接口也无法返回本机状态，管理端可能保留上次的「配置同步正常」。 | 下游依赖、页面加载与刷新逻辑对照。[设置接口](../../src/main/kotlin/top/foxball/shopmall/controller/admin/AdminLogController.kt#L77) · [实时页刷新](../../AdminPanelUI/app/pages/logs/index.vue#L607) · [状态显示](../../AdminPanelUI/app/pages/logs/index.vue#L673) |
| R15-1 | P3 | 限流配置持续损坏时，每个受影响的 503 仍写一条 `ERROR`。已有节流覆盖 Redis 连接失败和查询超时。 | 服务解析失败与过滤器错误分支对照。[限流配置解析](../../src/main/kotlin/top/foxball/shopmall/ratelimit/RateLimitSettingsService.kt#L52) · [过滤器错误处理](../../src/main/kotlin/top/foxball/shopmall/ratelimit/ApiRateLimitFilter.kt#L148) |

首次保存的配置读取竞态已经覆盖。日志通过单次哈希读取，限流在一个 Lua 脚本内读取完整快照。新节点之间的日志续页有轮转和边界文件被删除的测试覆盖。

#### 日志与限流修复后的部署约定

- **R14-1** `GET /admin/api/logs/history/files` 保留数值 `cursor` 和 `next_cursor`。新节点额外接受 `after_file`，并返回 `next_after_file`。管理端续页同时发送数值偏移和文件边界。新节点按文件时间及轮转序号定位，边界文件被清理后仍可续页。旧节点忽略 `after_file`，文件在两次请求之间轮转或清理时，偏移分页仍可能重复或跳过文件。管理端会去重。日志文件存于各节点本机，为同一目录获得连续结果应将查询固定到同一节点。
- **R14-2** 保存响应返回当次 Redis 写入结果。保存后的本地应用和定时、订阅触发的同步都重新读取 Redis，且过期的读取结果不能覆盖本机已确认的新快照。`saved_settings_active` 按代次和版本报告该响应对应的配置是否已在本机生效。
- **R14-3** `LOG_LIVE_BUFFER_BYTES` 仍接受从 `shopmall.logging.max-record-size` 的字节值到 512 MiB，默认 16 MiB。配置值按文本和元数据的估算占用限制实时日志缓冲。大于整个预算的事件会淘汰自身及其之前尚保留的记录，后续轮询通过 `gap` 和 `dropped_count` 反映缺口。文件写入使用独立队列。若要求最大记录在上述缓冲中仍可保留，按仓库默认 `256 KB` 记录上限和元数据上限至少配置 `527998` 字节。
- **R14-4** 管理端每 5 秒及手动刷新时读取 `/admin/api/logs/status`，保留运行设置表单。端点读取本机快照，不依赖日志配置 Redis 查询或限流 Redis 查询，仍走项目既有的管理员认证与授权。身份校验依赖的 Redis 也不可用时，页面会按请求失败处理。状态读取失败会清除旧的健康标识与活动文件。运行设置读取失败单独提示。
- **R15-1** 限流设置损坏和 Redis 连接或超时故障各自记录错误和恢复日志。同类持续故障至多每分钟记录一次错误，受影响的请求仍逐个返回 `503` 并增加 `shopmall.rate_limit.errors`。

## 本轮验证结果

| 验证 | 结果 | 证据 |
| --- | --- | --- |
| 后端全量，接入隔离的 Redis 兼容进程 | 1,110 项：1,103 通过，0 失败，7 跳过。其中五项限流测试有下列等价隔离用例，另两项 PostgreSQL Testcontainers 测试因本机无 Docker 跳过。 | [JUnit 汇总](../../.scratch/backend-review-r2/post-repair-full-redis-results/summary.json) · [全量报告](../../.scratch/backend-review-r2/post-repair-full-redis-report/index.html) |
| 第二轮已修场景复跑 | 98 项原模块诊断与 5 项隔离进程限流场景，共 103 项全部通过。使用修复报告中已记录的诊断适配版本。 | [JUnit 汇总](../../.scratch/backend-review-r2/post-repair-original-diagnostics-results/summary.json) · [测试报告](../../.scratch/backend-review-r2/post-repair-original-diagnostics-report/index.html) |
| 新增 Stripe 诊断 | 主代理初版用正确行为作为断言，2 项均失败。子代理最终版改为断言当前行为，独立 JUnit 执行 2 项均通过。两版均通过 `reconcileConflictRefund` 验证：退款创建成功后列表为空或查询异常，仓储写入没有新退款 ID，订单退款 ID 仍为 `null`。使用替身，未验证真实数据库提交或渠道退款结果。 | [初版 JUnit 汇总](../../.scratch/backend-review-r2/post-repair-targeted-results/summary.json) · [最终诊断源码](../../.scratch/backend-review-r2/recheck-sources/commerce/LatePaymentConflictRefundRecheckTest.kt) · [诊断说明](../../.scratch/backend-review-r2/recheck-sources/commerce/README.md) |
| 新增 Redis 指标诊断 | 最终版 3 项通过。Lettuce 对隔离 Redis 兼容进程成功执行 `PING`，Spring Boot 和连接工厂均从 URL 选中 DB 7。指标取样使用模拟 `INFO`，确认独立配置指向 DB 0 时状态页仍汇报 DB 0。 | [诊断源码](../../.scratch/backend-review-r2/recheck-sources/observability/RedisUrlDatabaseReviewTest.kt) · [最终 JUnit 结果](../../.scratch/backend-review-r2/redis-url-review-results/TEST-top.foxball.shopmall.review.r2.observability.RedisUrlDatabaseReviewTest.xml) |
| 管理端 | 126 项测试、类型检查、生产构建均通过。 | [测试](../../.scratch/backend-review-r2/post-repair-admin-tests.log) · [类型检查](../../.scratch/backend-review-r2/post-repair-admin-typecheck.log) · [构建](../../.scratch/backend-review-r2/post-repair-admin-build.log) |
| 顾客端 | 类型检查和生产构建均通过。 | [类型检查](../../.scratch/backend-review-r2/post-repair-customer-typecheck.log) · [构建](../../.scratch/backend-review-r2/post-repair-customer-build.log) |

IDEA 测试连接不可用，本轮用 Gradle Wrapper 串行执行。首次未接入 Redis 时的 15 项 Spring 上下文失败在隔离进程复跑中全部消失。[首次结果](../../.scratch/backend-review-r2/post-repair-recheck-results/summary.json) 复核前后的 147 个变更源码与测试文件校验值一致。本轮只新增本报告与隔离诊断，没有修改业务源码。

## 环境与产品待确认

- 目标 PostgreSQL 仍需验证订单 UTC 午夜边界、JPA／JDBC 生产事务绑定、付款并发提交、公告删除与已读交错、商品与购物车的清理锁。现有 H2 用例覆盖其中部分时序，仍需数据库环境证据。
- 真实支付、SMTP、承运商、共享文件存储和推荐多实例缓存未参与本次本机测试。
- 评价无分页参数时返回首页 24 条，保留 `data.list` 并新增 `data.pagination`。日志新游标为字符串。两处都是既有修复引入的接口行为变化，当前仓库内对应调用方已核对。
- 保留上一轮的产品待定项，包括整商品永久删除时的库存处置、停用子分类聚合、物理删除订单后的限频历史、商品下架时的评价可见性、推荐手选与归档口径、日志关键词尾读窗口。历史退款通知的补发和结案口径见 R05-3、R05-4。[修复报告](REPAIR.md)
