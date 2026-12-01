# 后端第二轮复核剩余问题修复与验收

本次由四个子代理并行处理购物车旧清理记录、工单历史占用、Outbox 邮件与历史退款通知、报表日期和日志续页。主代理核对接口交界、审读差异，并在共享工作区统一运行回归。前次处置见 [REPAIR-FOLLOWUP.md](REPAIR-FOLLOWUP.md)。

## 修复结果

| 项目 | 当前行为 | 回归覆盖 |
| --- | --- | --- |
| **R03 · 旧购物车结算记录** | 缺少明细更新时间的旧记录退出自动清理，商品行仍可选择。只有数量条件的旧客户端请求返回当前购物车，保留其中的商品行。新客户端传明细数量和 ISO 更新时间，由后端在购物车锁内同时核对。手动删除沿用原入口。 | [后端集成测试](../../src/test/kotlin/top/foxball/shopmall/service/ShoppingCartConditionalRemovalIntegrationTest.kt)覆盖旧请求、过期快照、快照匹配及手动删除。[顾客端测试](../../frontend/tests/customer-cart.test.cjs)覆盖旧记录、混合记录和清理响应。另一顾客端 `back/` 同步携带更新时间。 |
| **R08 · 旧工单幂等占用** | 持用户行锁后优先读取已提交回执。带所有者的占用在同指纹、无有效回执时可通过 Redis 整值比较并原子接管。历史无所有者占用继续等 TTL。同指纹报告处理中，异指纹报告冲突。 | [单元测试](../../src/test/kotlin/top/foxball/shopmall/service/SupportTicketRequestProtectionTest.kt)和[集成测试](../../src/test/kotlin/top/foxball/shopmall/service/SupportTicketIdempotencyRecoveryIntegrationTest.kt)覆盖回执优先、遗留占用到期、接管竞争及接管后回滚重试。 |
| **R05 · SMTP 投递结果不确定** | 发件前提交投递尝试标记，发送与确认期间持有对应任务行锁。中继跳过正在发送的任务。未进入传输的准备任务可重试。已进入传输但缺少确认的任务过期后进入人工核对，保留可用的尝试编号，运单页也提供处理入口。 | [Outbox 集成测试](../../src/test/kotlin/top/foxball/shopmall/service/OutboxEmailDeliveryIntegrationTest.kt)覆盖缓慢发送跨租约、未发件任务回收、SMTP 替身接收后确认回滚和中继避免再次发送。 |
| **R05 · 历史退款通知** | 运营凭外部邮件及退款记录确认已投递、已人工通知、无需发送或确认未发送后重排。重排要求原退款快照完整。操作在任务行锁内核对版本并登记审计。仅有订单 ID 的旧通知可结案，不能自动构造缺失的退款细节。 | [支付任务集成测试](../../src/test/kotlin/top/foxball/shopmall/service/PaymentTaskRecoveryIntegrationTest.kt)和[管理端测试](../../AdminPanelUI/tests/payment-ui.test.mjs)覆盖历史任务的结案、重排资格、任务版本和审计。 |
| **R12 · 历史客户日期** | 新节点继续以 UTC 写入新客户。管理端说明订单按 UTC 创建日期归属，客户按记录中的创建日期归属，并提示历史记录的来源时区未知。 | [仪表盘回归](../../AdminPanelUI/tests/dashboard-revenue.test.mjs)覆盖口径说明。[JPA 写入回归](../../src/test/kotlin/top/foxball/shopmall/repository/UserCreatedAtJpaTest.kt)覆盖非 UTC JVM 下的新账号与历史更新。 |
| **R14 · 混合版本日志续页** | 旧节点仍可返回文件首页。新版管理端只在响应来自同一服务进程、且能确认应用了上一页文件边界时追加文件。读取内容也核对进程来源。碰到旧节点、另一进程或缺少边界的响应时提示重新加载，避免把不同节点的文件和内容合并展示。 | [管理端日志回归](../../AdminPanelUI/tests/logs.test.mjs)覆盖同源续页、混合版本、跨节点、缺边界及内容串源。[后端接口回归](../../src/test/kotlin/top/foxball/shopmall/controller/AdminLogControllerTest.kt)验证来源和边界字段。 |

## 集中验收

| 范围 | 结果 | 证据 |
| --- | --- | --- |
| 后端全量 | 1,156 项，1,149 通过，0 失败，7 跳过。使用测试配置、H2 和隔离的 loopback Redis 兼容进程。 | [JUnit 汇总](../../.scratch/backend-review-r2/remaining-repair-final-full-results/summary.json) · [Gradle 报告](../../.scratch/backend-review-r2/remaining-repair-final-full-report/index.html) |
| Redis 限流补跑 | 5 项通过，覆盖并发配额、身份隔离、首次写入、原子读取和配置切换。使用本地 Redis 兼容进程替代原用例所需的容器。 | [补跑报告](../../.scratch/backend-review-r2/remaining-repair-redis-report/index.html) |
| 管理端 `AdminPanelUI` | 145 项测试通过，类型检查和生产构建通过。 | [测试](../../.scratch/backend-review-r2/remaining-admin-tests.log) · [类型检查](../../.scratch/backend-review-r2/remaining-admin-types.log) · [构建](../../.scratch/backend-review-r2/remaining-admin-build.log) |
| 顾客端 `frontend` | 61 项测试通过，类型检查和生产构建通过。 | [测试](../../.scratch/backend-review-r2/remaining-storefront-tests.log) · [类型检查](../../.scratch/backend-review-r2/remaining-storefront-types.log) · [构建](../../.scratch/backend-review-r2/remaining-storefront-build.log) |
| 新顾客端 `back` | 生产构建通过。类型检查报告 52 条错误。隔离副本还原本轮改动的四个源码文件后，类型检查报告完全相同的 52 条错误。 | [当前类型检查](../../.scratch/backend-review-r2/remaining-back-types.log) · [基线类型检查](../../.scratch/backend-review-r2/remaining-back-types-baseline-clean.log) · [构建](../../.scratch/backend-review-r2/remaining-back-build.log) |
| 工作区 | `git diff --check` 通过，迁移目录无差异，改动保留在工作区。 | [修复前差异基准](../../.scratch/backend-review-r2/remaining-repair-before-git.txt) |

全量跳过项为 5 个 Redis Testcontainers 用例及 2 个 PostgreSQL Testcontainers 用例，本机没有可用的 Docker 运行环境。IDEA MCP 连接被拒，统一测试使用仓库的 Gradle Wrapper。管理端和顾客端交互回归使用测试渲染器或合成依赖。

## 仍有约束的场景

- **历史工单占用。** 带所有者的现行协议具备锁和同事务回执。旧协议缺少同事务回执，部分客户写入路径也没有同一用户行锁。取得行锁且查不到回执仍无法证明旧请求未提交。旧占用保留原到期时间，以防重复创建。找到有效回执时可立即返回原结果。
- **历史时区和混合版本。** 历史客户日期没有来源时区，按原值统计。统一各节点写入版本后，新记录才会全量使用 UTC。日志历史应由同一进程持续服务，旧节点只能提供首页，节点切换或重启后需要重新加载。
- **邮件外部状态。** 人工核对依赖真实 SMTP 的记录保留和运营处理。旧版遗留的通用邮件异常无法可靠区分准备失败和传输失败，按不确定投递处理。上线时应让运行邮件投递和中继的实例统一使用新状态契约。数据库、邮件服务之间仍有外部状态歧义。
- **目标环境和产品口径。** 生产 PostgreSQL 的锁与报表事务、真实支付渠道、SMTP、承运商、共享文件存储、多实例日志和推荐缓存仍需环境验收。整商品永久删除的库存处置、停用子分类的父级聚合、物理删单后的限频历史、下架商品评价可见性、推荐手选及归档编辑、日志关键词尾读窗口沿用既有待确认项。
