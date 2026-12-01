# ShopMall 模块续审修复验收

本页记录 [12 月 1 日审查](README.md) 的修复进度和主代理验收结果。比较基线为共享工作区的跟踪源码检查点 `732f0a99cbb9f28da5ae56edd382ee9cae8ad160`，同时核对修复开始时的 [源码校验清单](../../.scratch/backend-review-2026-12-01/repair/source-sha256.txt)。

| 范围 | 当前验收状态 |
| --- | --- |
| [01 用户与认证权限](modules/01.md) | 会话版本与账号变更同事务提交，地址写入在用户行锁内复核会话。验证码发送使用原子占用，注册回滚释放验证码，发码和注册共用 100 字符限制。后台仅允许原样保留历史含 `@` 的用户名。组内后端 101 项通过。 |
| [02 商品目录与库存](modules/02.md) | 激活商品和 SKU 的必填属性时检查容量。商品媒体的签名问题与 07 共用修复。首次加购和商品软删除覆盖了 H2 下两种提交顺序。[隔离回归](../../.scratch/backend-review-2026-12-01/repair/m02-m07-verification/targeted-retry.log) |
| [03 购物车与结算](modules/03.md) | 结算锁在提交时取得，手输数量经服务端保存，两套顾客端保留可恢复的清理收据。主代理定向复跑 82 项通过。[测试日志](../../.scratch/backend-review-2026-12-01/repair/cart-accepted.log) |
| [04 订单与结算](modules/04.md) | 已取消或归档的远程面单仍作为实物核查证据，待核查数量按订单行限制在尚未确认发货的件数内。04 和 05 组内共 155 项通过。[组内报告](../../.scratch/backend-review-2026-12-01/repair/m04-m05-verification/build/reports/tests/test/index.html) |
| [05 支付与退款](modules/05.md) | 全额退款冲正后可以记录全额拒付，自动对账可找回已有的替代退款。支付宝人工关单在最终写入事务中重新核对管理员权限。 |
| [06 物流履约](modules/06.md) | 待核查邮件保留运单恢复弹窗，显示按具体任务 ID 定位的入口。执行期间转入人工核查时会重新读取状态。 |
| [07 文件存储](modules/07.md) | 普通、受保护和工单附件下载共用 Range 响应处理。站内商品媒体的保存与读取共用地址、签名和文件类型校验，保留未变更的历史绑定。02 和 07 组内共 82 项通过。客服回复附件的留档规则待决定。 |
| [08 客服工单](modules/08.md) | 两套顾客端使用服务端返回的重试期限。到期或无法确认原提交时，先读取列表或会话，客户确认后再发起新操作。主代理定向复跑 37 项通过。[测试日志](../../.scratch/backend-review-2026-12-01/repair/ticket-followup.log) |
| [09 商品评价](modules/09.md) | 后台列表和详情返回内容版本。批准时在商品锁内核对版本，内容已改变或缺少版本时返回 409，保留评价现状和均分。外部批准接口调用方需回传 `content_version`。 |
| [10 首页推荐](modules/10.md) | 发布和到时复验检查轮播图片。读取跨过切换点时用新事务快照重读。两套顾客端展示完整八张，并在旧轮播无图时从其他楼层补位。创建和更新拒绝非法筛选值。 |
| [11 公告](modules/11.md) | 历史列表、详情及阅读状态均依据实际发布证据。无可靠审计的旧下线和过期记录沿用原展示时间判定。两套顾客端防止旧请求覆盖当前列表和详情。10 和 11 组内后端 35 项 JUnit 和 3 项 H2 通过。[公告页面诊断](../../.scratch/backend-review-2026-12-01/repair/announcement-ui.log) |
| [12 经营概览与运营报表](modules/12.md) | 迟到响应不能覆盖当前周期，首次失败单独显示不可用。待发货计数复用订单列表谓词，状态分布纳入退款中和已退款。 |
| [13 系统状态](modules/13.md) | 累计平均耗时和近期峰值独立返回。健康枚举失败隔离在子树内，Redis 集群页注明探测范围并展示槽位，缺值和实测零值分开。12 和 13 组内后端共 35 项通过。 |
| [14 日志管理](modules/14.md) | Redis 保存同时比较代次和版本。已封存的残尾结束续读，保留已读日志并提示残尾。长轮询遗漏数排除已返回事件。 |
| [15 接口限流](modules/15.md) | 管理员可确认替换损坏的完整策略。恢复使用原子比较保护正常策略和已变化的故障快照。持续故障聚合日志，每个失败请求继续计入指标。 |

购物车页的结算入口只负责导航。结算页在实际提交时取得购物车锁。数量编辑等服务端确认后才更新购物车，失败时恢复已保存数量。已确认订单的会话清除前会尝试补齐购物车清理收据，存储写入失败时保留原快照供重试。[购物车入口](../../back/app/pages/cart.vue) · [结算会话](../../frontend/app/composables/useOrderCheckoutSession.ts) · [购物车回归](../../frontend/tests/customer-cart.test.cjs)

## 集中验收

| 检查 | 结果 | 运行记录 |
| --- | --- | --- |
| 后端全量 | 1,237 项，1,227 通过，0 失败，10 跳过 | [HTML](../../.scratch/backend-review-r2/dec01-repair-central-final-report/index.html) · [JUnit](../../.scratch/backend-review-r2/dec01-repair-central-final-results/) · [运行记录](../../.scratch/backend-review-2026-12-01/repair/central-final.log) |
| Redis 本地补验 | 8 项通过。沿用跳过的 Redis 用例及其断言，将连接改为独立回环 Memurai 实例。 | [HTML](../../.scratch/backend-review-r2/dec01-repair-local-redis-report/index.html) · [JUnit](../../.scratch/backend-review-r2/dec01-repair-local-redis-results/) |
| 管理端 `AdminPanelUI/` | 171 项通过，类型检查和生产构建通过 | [测试](../../.scratch/backend-review-2026-12-01/repair/AdminPanelUI-final-test.log) · [类型](../../.scratch/backend-review-2026-12-01/repair/AdminPanelUI-central-types.log) · [构建](../../.scratch/backend-review-2026-12-01/repair/AdminPanelUI-central-build.log) |
| 原顾客端 `frontend/` | 171 项通过，类型检查和生产构建通过 | [测试](../../.scratch/backend-review-2026-12-01/repair/frontend-central-test.log) · [类型](../../.scratch/backend-review-2026-12-01/repair/frontend-central-types.log) · [构建](../../.scratch/backend-review-2026-12-01/repair/frontend-central-build.log) |
| 新顾客端 `back/` | 5 项通过，类型检查和生产构建通过。跨应用回归也在原顾客端套件运行。 | [测试](../../.scratch/backend-review-2026-12-01/repair/back-central-test.log) · [类型](../../.scratch/backend-review-2026-12-01/repair/back-central-types.log) · [构建](../../.scratch/backend-review-2026-12-01/repair/back-central-build.log) |

集成过程中，公告历史的旧仓库替身和历史断言，以及日志页面的续读交互夹具已修正。[后端早期定向结果](../../.scratch/backend-review-r2/dec01-repair-integration-third-report/index.html) · [日志回归](../../AdminPanelUI/tests/logs.test.mjs)

## 待确认与部署验收

- 顾客硬删后，客服回复附件是随工单清理，还是通过可查询的记录留档，仍待产品决定。本轮保留当前处理方式。[文件报告](modules/07.md#L19)
- 容器跳过栏包含 8 项 Redis 和 2 项 PostgreSQL 测试。Redis 的 8 项已在本地兼容进程补验。目标 PostgreSQL 还需验证库存及授权的锁竞争、公告历史大对象查询，以及报表跨时区。实际 Servlet、代理和共享存储应复验文件范围响应。
- 真实 Stripe、支付宝、SMTP、承运商、浏览器支付回跳、Redis Cluster 和多实例缓存切换待目标环境验证。退款替身确认应用处理路径，渠道实际资金和邮件投递需独立核对。
- 评价批准和日志配置保存分别需要内容版本与设置代次。滚动部署时应同步升级相关管理页面及接口调用方。工单仅查询回执模式也要求升级对应服务端，完成升级后再向两个顾客端发布。

此前审查记录的历史数据核实和待选产品口径仍见 [续审总览](README.md#尚需验证或决策)。

修复差异通过 `git diff --check`。数据库迁移无改动，Git `HEAD` 仍为 `0c85a18408ab1b9ae517f5787175483aa2e40b3c`。
