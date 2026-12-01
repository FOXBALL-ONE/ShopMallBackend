# 后端第二轮修复后的未关闭问题

本页记录修复前的问题与取证。实施及验收见 [未关闭事项修复记录](REPAIR-OPEN-ISSUES.md)。

以当前工作区 `HEAD=0c85a184` 上的未提交改动为检查对象，重点复核 [上轮修复与验收](REPAIR-REMAINING.md)、[第二轮复核](RECHECK.md) 中的兼容处理，并回查早期报告里未纳入修复的场景。两组子代理并行核对业务契约和代码，主代理对照当前源码并运行隔离诊断。此次未修改业务代码。

## 确认仍存在的问题

| 编号 | 优先级 | 触发条件及影响 | 证据 |
| --- | --- | --- | --- |
| OPEN-01 | P2 | **已完成订单归档后，全额拒付未冲减销量。** 系统记录拒付并更新支付状态，但 `DELETED` 订单被归为已经关闭，跳过销量冲减。未归档的同类订单可以冲减。两种情况下已发货库存均保持原值。 | **H2 实测。** 对归档与未归档的合成已发货订单各处理两次等价拒付事件。两条诊断通过，证明当前行为分别为销量 `1 → 1` 和 `1 → 0`，两边库存均为 `5 → 5`。使用 Stripe 替身。[拒付分支](../../src/main/kotlin/top/foxball/shopmall/service/impl/OrderPaymentServiceImpl.kt#L293) · [库存及销量处理](../../src/main/kotlin/top/foxball/shopmall/service/impl/PaymentInventoryService.kt#L114) · [诊断报告](../../.scratch/backend-review-r2/residual-recheck-dispute-report/index.html) |
| OPEN-02 | P2 | **清空电话、生日或头像后仍保留旧值。** 两套顾客端把清空后的值从请求中省略。后端只有收到对应值才更新，页面却提示保存成功，重新加载可见旧数据。 | **源码确认。** [顾客端](../../frontend/app/pages/account/profile.vue#L182) · [新顾客端](../../back/app/pages/account/profile.vue#L116) · [后端字段更新](../../src/main/kotlin/top/foxball/shopmall/controller/UserController.kt#L607) |
| OPEN-03 | P3 | **含 `@` 的用户名能注册，却可能无法用于登录。** 注册入口只限制用户名长度，注册完成后按该用户名自动登录。登录端把含 `@` 的标识当作邮箱查询。用户名与该账号注册邮箱不一致时，自动登录无法通过用户名找到新账号。 | **源码确认。** [注册参数](../../src/main/kotlin/top/foxball/shopmall/controller/UserController.kt#L56) · [自动登录](../../frontend/app/pages/register.vue#L175) · [登录分流](../../src/main/kotlin/top/foxball/shopmall/service/impl/AuthServiceImpl.kt#L35) |
| OPEN-04 | P2 | **邮件人工处置缺少写事务中的管理员复核。** 支付任务修改只在取得任务锁前检查管理员。账号在等待任务锁期间被禁用时，修改流程仍可继续。相同的入口用于重排和库存结案。 | **防御性源码确认，真实双事务结果待验证。** 项目已有在用户行锁下重新检查会话和角色的服务入口。[任务加锁](../../src/main/kotlin/top/foxball/shopmall/service/impl/PaymentTaskServiceImpl.kt#L182) · [管理员复核入口](../../src/main/kotlin/top/foxball/shopmall/service/AdminAccessService.kt#L54) |
| OPEN-05 | P2 | **邮件准备持续超出租期，可反复投递却不进入人工队列。** 准备尚未进入 SMTP 即失去租约时，旧工作者放弃发送。每次回收后成功重新投递不计失败次数。相同条件持续出现时可一直循环。 | **源码确认条件路径。** 需要多个工作者或中继持续在准备结束前回收。实际频率取决于租期与准备耗时。[准备后令牌检查](../../src/main/kotlin/top/foxball/shopmall/service/impl/OutboxMessageHandler.kt#L103) · [中继与失败计数](../../src/main/kotlin/top/foxball/shopmall/service/impl/OutboxRelayScheduler.kt#L53) |
| OPEN-06 | P3 | **从运单跳转无法定位该运单的待核查邮件。** 跳转到全站支付任务列表，恢复详情未给出待核查任务 ID。有多条待办时，需手工辨认关联。 | **源码确认。** [运单跳转](../../AdminPanelUI/app/pages/shipments/index.vue#L1159) · [恢复接口](../../src/main/kotlin/top/foxball/shopmall/controller/admin/AdminShipmentRecoveryController.kt#L31) |
| OPEN-07 | P3 | **邮件核查结论和理由已写入审计，管理端没有查看入口。** 已结案列表展示处理人及时间，接手者无法从页面区分确认投递、人工通知和未发结案，也看不到当时的核查理由。 | **源码确认。** [审计写入](../../src/main/kotlin/top/foxball/shopmall/service/impl/PaymentTaskServiceImpl.kt#L166) · [结案列](../../AdminPanelUI/app/pages/payment-tasks/index.vue#L294) |
| OPEN-08 | P3 | **编辑日志关键词后直接续页会混入另一查询的结果。** 续页沿用旧 `next_offset`，同时提交当前输入的新关键词，之后把响应追加到旧结果。读取文件遇到节点切换引起的 404 时，异常分支也未提供重新加载提示。 | **源码确认。** 同进程来源核对已经生效，查询条件和内容偏移仍缺少绑定。[续页参数与异常分支](../../AdminPanelUI/app/pages/logs/index.vue#L648) |
| OPEN-09 | P2 | **工单同键重放只能覆盖页面存活期间。** 两套顾客端将创建和回复的幂等键保存在内存。若服务端提交成功但响应丢失，客户刷新后重新提交会生成新键，原数据库回执无法用于这次重试，可能重复创建工单或回复。 | **源码确认。** 后端同键回执路径已有集成回归。缺口在前端请求标识的生命周期。[创建与回复](../../frontend/app/composables/useCustomerSupportTickets.ts#L532) · [新顾客端](../../back/app/composables/useCustomerSupportTickets.ts#L532) |
| OPEN-10 | P2 | **新顾客端 `back/` 仍有类型错误及具体断链。** 收藏与数字下载页面调用账户 API 未提供的 `request` 或 `post` 方法。类型检查还报告其他类型和导入问题。 | **本轮复跑确认。** 52 条 TypeScript 错误与修复前隔离基线逐条相同。生产构建通过来自上轮验收。[本轮类型检查](../../.scratch/backend-review-r2/residual-recheck-back-types.log) · [收藏](../../back/app/pages/wishlist.vue#L41) · [下载](../../back/app/pages/account/downloads.vue#L41) |

## 已知历史兼容和部署约束

- **工单旧占用**。无所有者的历史占用继续等 TTL，有有效数据库回执则优先回执。旧版本缺少同事务回执，提前接管可能重复创建。此约束与 OPEN-09 的刷新丢失请求标识是两个问题。[幂等占用处理](../../src/main/kotlin/top/foxball/shopmall/service/SupportTicketRequestProtection.kt#L147)
- **报表历史日期**。新客户时间以 UTC 写入，旧客户记录没有可还原的来源时区，报表保留原日期。滚动部署期间的旧节点仍可能写入本地时间。[客户日期聚合](../../src/main/kotlin/top/foxball/shopmall/repository/AdminDashboardReportRepository.kt#L79)
- **两个顾客端的渠道回跳**。Stripe 和支付宝按各自配置的固定站点生成回跳。若两个顾客端在不同域名同时提供支付，当前实现无法按发起站点选择回跳。是否需要支持并行域名由部署方案确定。[Stripe](../../src/main/kotlin/top/foxball/shopmall/service/impl/OrderCheckoutServiceImpl.kt#L113) · [支付宝](../../src/main/kotlin/top/foxball/shopmall/service/payMent/alipay/AlipayGateway.kt#L72)
- **外部投递和服务验收**。真实 SMTP 投递仍依赖外部记录，旧工作者与新状态契约需统一发布。生产 PostgreSQL 的锁竞争及 UTC 报表、真实支付和承运商、共享文件存储、日志多节点亲和与重启恢复、推荐多实例缓存仍需目标环境验证。[上轮环境边界](REPAIR-REMAINING.md#仍有约束的场景)

## 待定业务规则

| 范围 | 当前行为和待定项 |
| --- | --- |
| 商品库存和分类 | 整商品永久删除检查订单引用，但当前可删除仍有库存余额的归档商品。需定库存核销口径。停用子分类从启用列表隐藏，父分类商品查询仍递归匹配其下商品，需定聚合口径。[删除实现](../../src/main/kotlin/top/foxball/shopmall/service/impl/AdminProductServiceImpl.kt#L234) · [递归查询](../../src/main/kotlin/top/foxball/shopmall/repository/ProductCategoryRepository.kt#L25) |
| 订单和商品评价 | 逻辑归档订单计入下单间隔，永久删除后创建时间不再可查。商品下架或软删后，通过审核的存量评价仍按评价状态查询。需定历史留存和展示规则。[下单间隔查询](../../src/main/kotlin/top/foxball/shopmall/repository/OrderRepository.kt#L103) · [评价读取](../../src/main/kotlin/top/foxball/shopmall/service/impl/CustomerReviewServiceImpl.kt#L30) |
| 推荐和公告 | 首页手选商品是否要受到自动选品条件限制，仍需明确。公告归档弹窗称归档后不能直接编辑，但页面和服务允许编辑，需统一规则及提示。[推荐复核](modules/10.md) · [公告归档提示](../../AdminPanelUI/app/pages/announcements/index.vue#L290) · [公告编辑](../../src/main/kotlin/top/foxball/shopmall/service/impl/AnnouncementServiceImpl.kt#L128) |
| 日志和非退款邮件 | 带关键词尾读目前先确定原始行范围再筛选，需确认是否应改成取最近匹配行。系统核实未发送后的自动重排目前只对快照完整的退款通知开放，付款或发货邮件是否也应开放需明确。[日志尾读](../../src/main/kotlin/top/foxball/shopmall/logging/LogHistoryService.kt#L130) · [邮件重排守门](../../src/main/kotlin/top/foxball/shopmall/service/impl/PaymentTaskServiceImpl.kt#L160) |

## 验证边界

本轮实际运行了归档拒付双场景和 `back/` 类型检查。其余发现由当前源码或已有测试核对。上轮后端回归仍为 1,156 项，1,149 通过、0 失败、7 跳过。其中 5 项限流已有独立兼容 Redis 补跑，2 项 PostgreSQL Testcontainers 仍缺 Docker 环境结果。[上轮 JUnit 汇总](../../.scratch/backend-review-r2/remaining-repair-final-full-results/summary.json) · [归档拒付诊断源码](../../.scratch/backend-review-r2/residual-recheck-sources/ArchivedDisputeSalesRecheckTest.kt)
