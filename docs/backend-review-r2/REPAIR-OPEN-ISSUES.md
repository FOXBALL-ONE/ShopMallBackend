# 第二轮未关闭事项修复与验收

修复范围来自 [未关闭问题清单](RECHECK-OPEN-ISSUES.md)。六组子代理并行实施，主代理对照基线 `0c85a184` 上的任务前工作区审读本轮差异，并在共享工作区运行集中验证。

| 编号 | 修复结果 | 代码与回归 |
| --- | --- | --- |
| OPEN-01 | 已履约订单归档后遭全额拒付，仍会冲减已计销量。保留归档和履约记录，发货库存维持原值。重复事件沿用订单锁及现有事件去重。 | [拒付处理](../../src/main/kotlin/top/foxball/shopmall/service/impl/OrderPaymentServiceImpl.kt) · [支付对账集成测试](../../src/test/kotlin/top/foxball/shopmall/service/payment/OrderPaymentReconciliationIntegrationTest.kt) |
| OPEN-02 | 两套顾客端均显式发送清空电话、生日和头像的表单值。后端将空字符串转成空值，省略字段则保留原内容。 | [资料接口](../../src/main/kotlin/top/foxball/shopmall/controller/UserController.kt) · [顾客端](../../frontend/app/pages/account/profile.vue) · [新顾客端](../../back/app/pages/account/profile.vue) · [账号集成测试](../../src/test/kotlin/top/foxball/shopmall/service/AccountDataConsistencyIntegrationTest.kt) |
| OPEN-03 | 公开注册拒绝含 `@` 的新用户名，注册成功后以验证过的邮箱自动登录。 | [注册接口](../../src/main/kotlin/top/foxball/shopmall/controller/UserController.kt) · [原顾客端注册](../../frontend/app/pages/register.vue) · [新顾客端注册](../../back/app/pages/register.vue) |
| OPEN-04 | 支付任务重排、库存结案、邮件核查和运单恢复先在写事务中锁定管理员账户并复核权限，再获取业务记录锁。 | [支付任务服务](../../src/main/kotlin/top/foxball/shopmall/service/impl/PaymentTaskServiceImpl.kt) · [运单恢复服务](../../src/main/kotlin/top/foxball/shopmall/service/impl/ShipmentRecoveryServiceImpl.kt) |
| OPEN-05 | 中继回收已超租期的邮件准备任务时累计尝试次数，按退避重新调度。达到上限后进入人工队列。已开始 SMTP 传输的任务继续走不确定投递核查流程。 | [Outbox 中继](../../src/main/kotlin/top/foxball/shopmall/service/impl/OutboxRelayScheduler.kt) · [中继测试](../../src/test/kotlin/top/foxball/shopmall/service/OutboxRelaySchedulerTest.kt) |
| OPEN-06 | 运单恢复接口返回当前运单的待核查邮件任务 ID。详情和恢复弹窗可跳到指定任务，支付任务列表保留该任务处理后的状态。 | [运单恢复接口](../../src/main/kotlin/top/foxball/shopmall/controller/admin/AdminShipmentRecoveryController.kt) · [运单页面](../../AdminPanelUI/app/pages/shipments/index.vue) · [支付任务页](../../AdminPanelUI/app/pages/payment-tasks/index.vue) |
| OPEN-07 | 支付任务页可分页查看邮件核查结论、依据、操作者、处理时间和普通重试记录。新增普通邮件重试时，原因开头的系统核查标记由服务端拒绝，旧核查记录沿用原标记解析。 | [邮件审计接口](../../src/main/kotlin/top/foxball/shopmall/controller/admin/AdminPaymentTaskController.kt) · [审计页面](../../AdminPanelUI/app/pages/payment-tasks/index.vue) · [普通重试审计回归](../../.scratch/backend-review-r2/open-fixes-final-full-results/TEST-top.foxball.shopmall.service.PaymentTaskAuthorizationIntegrationTest.xml) |
| OPEN-08 | 日志续读复用已提交的关键词、文件、来源、模式和偏移。切换查询后丢弃旧响应。文件返回 404 时保留已验证结果并提供重新加载入口。 | [日志页面](../../AdminPanelUI/app/pages/logs/index.vue) · [日志交互测试](../../AdminPanelUI/tests/logs.test.mjs) |
| OPEN-09 | 两套顾客端在同一标签页刷新后可复用仍有效的工单幂等键，收到成功回执后移除待确认记录。键与账号、请求字段、工单和附件指纹绑定。 | [幂等键实现](../../frontend/app/utils/support-ticket-request-keys.ts) · [刷新重放及附件测试](../../frontend/tests/customer-support-ticket.test.mjs) |
| OPEN-10 | 修复 `back/` 的类型错误。收藏保存于当前浏览器，商品详情和购买继续使用现有流程。数字下载及其他缺少服务接口的账户功能显示实际可用状态，安全页接入现有改密接口。 | [收藏页](../../back/app/pages/wishlist.vue) · [下载页](../../back/app/pages/account/downloads.vue) · [安全页](../../back/app/pages/account/security.vue) · [页面回归](../../back/tests/customer-account-regressions.test.cjs) |

## 验收记录

| 范围 | 集中验收 | 证据 |
| --- | --- | --- |
| 后端全量 | 1,185 项，1,178 通过，0 失败，7 跳过。后端源码在全量运行期间的校验值一致。 | [JUnit 汇总](../../.scratch/backend-review-r2/open-fixes-final-full-results/summary.json) · [HTML 报告](../../.scratch/backend-review-r2/open-fixes-final-full-report/index.html) |
| Redis 限流补跑 | 5 项通过，使用本机隔离的 Redis 兼容进程。全量跳过的 7 项来自 Testcontainers，其中 5 项限流有此补跑证据，另 2 项 PostgreSQL 用例仍需 Docker 或等价的目标测试环境。 | [JUnit 汇总](../../.scratch/backend-review-r2/open-fixes-redis-results/summary.json) |
| 管理端 `AdminPanelUI/` | 157 项通过，类型检查和生产构建通过。 | [测试](../../.scratch/backend-review-r2/open-fixes-final-admin-test.log) · [类型检查](../../.scratch/backend-review-r2/open-fixes-final-admin-types.log) · [构建](../../.scratch/backend-review-r2/open-fixes-final-admin-build.log) |
| 原顾客端 `frontend/` | 146 项通过，类型检查和生产构建通过。测试包含 `.cjs` 与 `.mjs`。 | [测试](../../.scratch/backend-review-r2/open-fixes-final-storefront-test.log) · [类型检查](../../.scratch/backend-review-r2/open-fixes-final-storefront-types.log) · [构建](../../.scratch/backend-review-r2/open-fixes-final-storefront-build.log) |
| 新顾客端 `back/` | 5 项通过，类型检查和生产构建通过。修复前记录的 52 条 TypeScript 错误已清零。 | [测试](../../.scratch/backend-review-r2/open-fixes-final-back-test.log) · [类型检查](../../.scratch/backend-review-r2/open-fixes-final-back-types.log) · [构建](../../.scratch/backend-review-r2/open-fixes-final-back-build.log) |

首轮后端全量运行中，资料清空测试的历史用户样本缺少胸围单位，触发实体校验。修正样本后，定向运行的 9 项账号集成测试全部通过，同时验证了电话、生日和头像清空后，胸围和单位仍保留。[首轮报告](../../.scratch/backend-review-r2/open-fixes-central-report/index.html) · [账号复跑](../../.scratch/backend-review-r2/open-fixes-profile-report/index.html)

后端使用测试配置、本地 H2 和渠道替身。页面测试使用真实 Vue 模板或 composable 与模拟 API。`git diff --check` 通过，数据库迁移目录无改动。

## 使用与部署边界

- 工单刷新重试使用同一标签页的浏览器存储，按后端默认 15 分钟回执窗口处理。浏览器存储或安全上下文不可用时，重试键只能保留在当前页面。
- 收藏是浏览器本地功能。数字内容交付仍缺少后端的资产与订单授权契约，顾客可以从下载页前往订单或联系客服。
- 邮件处置仍以实际投递记录为依据。多节点部署应统一切换邮件消费者及中继。真实支付、SMTP、承运商、生产 PostgreSQL 的锁竞争和日志节点路由仍待目标环境验证。
- 旧版把邮件核查标记和普通重试理由存入同一个字段。若旧普通理由恰好以合法核查标记加空格开头，审计页可能把它显示为核查结论。现有字段无法追溯区分这类记录。新写入的普通邮件重试会拒绝使用保留前缀。[审计标记解析与校验](../../src/main/kotlin/top/foxball/shopmall/service/OutboxMailReview.kt#L30)
- 归档拒付修复覆盖补丁生效后处理的拒付事件。此前已经处理过的订单销量没有批量回算。
- 历史客户日期、旧工单占用、双站支付回跳和待定业务口径见 [原问题清单](RECHECK-OPEN-ISSUES.md)。
