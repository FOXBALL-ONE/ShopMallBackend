# ShopMall 后端第二轮修复最终复核

本报告承接 [第二轮审查总览](README.md)、[修复报告](REPAIR.md) 和 [修复后复核](RECHECK.md)，复核基线为 `0c85a18408ab1b9ae517f5787175483aa2e40b3c`。主代理负责划分责任边界、协调共享契约、审读差异和集中验收；实现由并行责任组完成。责任组按用户要求使用 `auto/gpt-6.2-sol`、`high`，不提交、不推送、不访问真实支付、SMTP、承运商或生产数据。

## 结论

15 组复核条目均已在共享工作区形成对应实现或兼容处理，并补充了永久回归测试。主代理最终集中验证结果如下：

| 验证范围 | 结果 |
| --- | --- |
| 后端全量，隔离 Redis 兼容进程 | 1149 项，0 失败，0 错误，7 跳过 |
| 管理端 `AdminPanelUI` | 135 项测试通过，`pnpm typecheck` 通过，`pnpm build` 通过 |
| 顾客端 `frontend` | 58 项测试通过，`pnpm exec nuxt typecheck` 通过，`pnpm build` 通过 |
| 工作区格式检查 | `git diff --check` 通过 |
| 数据库迁移范围 | `src/main/resources/db/migration` 无差异 |

后端全量命令为：

```text
.scratch/backend-review-r2/test-redis/run-tests.ps1 -Mode Full -RunName recheck-repair-final-full
```

JUnit 结果见 [最终后端结果](../../.scratch/backend-review-r2/recheck-repair-final-full-results)；全量测试报告见 [最终报告目录](../../.scratch/backend-review-r2/recheck-repair-final-full-report)。7 个跳过项由 5 个需要 Docker 的 Redis Testcontainers 测试、1 个物流迁移 Testcontainers 测试和 1 个客服权限迁移 Testcontainers 测试组成。限流场景已经使用隔离 Redis 兼容进程完成等价验证，PostgreSQL migration 场景仍需要目标环境验收。

## 15 组修复状态

| 组 | 结果 | 已闭环内容和主要回归 |
| --- | --- | --- |
| 01 用户与认证权限 | 已修复 | 统一邮箱规范化和旧混合大小写兼容；重复注册返回业务冲突；地址写入统一用户行锁并保持幸存地址 UUID；密码重置事务回滚后保留合法重试路径。回归覆盖 `AccountDataConsistencyIntegrationTest`、`PasswordResetServiceImplTest`、`LoginTokenAuthenticationImplTest`。 |
| 02 商品目录与库存 | 已修复 | SKU 删除入口检查余额；存量 SKU 规格未变时允许单独改价；停用标签不能新增绑定；商品媒体按路由和 MIME 校验；非法商品表单 JSON 返回字段级 400。管理端存量 SKU 校验由 `ProductFormDrawer.vue` 覆盖，回归见 `ProductCatalogRegressionIntegrationTest`、`AdminProductVariantControllerTest`。 |
| 03 购物车 | 已修复 | 写操作先锁购物车根记录并重新读取明细；结算清理同时比较数量和 `updated_at`，覆盖 `2 -> 3 -> 2`；整商品永久删除先锁受影响购物车根记录。双事务永久回归见 `ShoppingCartWriteIntegrationTest`。 |
| 04 订单与结算 | 已修复 | 库存差异在人工结案前继续保护订单；旧 `ACKNOWLEDGED` 任务进入人工处理范围并可结案；逻辑归档继续计入下单间隔；归档订单同键重放返回真实履约状态。回归见 `OrderDeletionIntegrationTest`、`OrderCreationConcurrencyIntegrationTest`、`OrderControllerTest`。 |
| 05 支付与退款 | 已修复 | Stripe 普通退款和迟到支付补偿在后续列表查询前持久化返回的退款 ID；旧退款通知保留原尝试快照；Outbox 令牌、退避、人工重排和历史不可核验状态已统一。回归见 `OrderRefundTransactionTest`、`OrderPaymentReconciliationIntegrationTest`、`OutboxEmailDeliveryIntegrationTest`、`PaymentRefundNoticeCodecTest`。 |
| 06 物流履约 | 已修复 | 超长订单快照改用不可变订单行引用，读取仍返回完整原文；发货通知耗尽重试后进入后台筛选和恢复入口。回归见 `ShipmentServiceIntegrationTest`、`ShipmentRecoveryServiceImplTest`，管理端运单页面测试已通过。 |
| 07 文件存储 | 已修复 | 删除暂存文件可由扫描恢复；孤儿文件按宽限期和上传锁清理；受管头像和首页分类图使用完整签名、文件行锁和图片 MIME 校验；下载响应延迟打开资源，恢复交错时仍重新定位文件并拒绝截断文件。回归见 `FileServiceTransactionIntegrationTest`、`FileControllerTest`。 |
| 08 客服工单 | 已修复 | 工单、回复和旧后台更新将幂等回执与业务写入放在同一事务；Redis 完成记录丢失时从数据库 Outbox 回放；附件清理失败会记录并重试；账号删除与工单创建在用户行锁内复查。回归见 `SupportTicketIdempotencyRecoveryIntegrationTest`、`SupportTicketRequestProtectionTest`。 |
| 09 商品评价 | 已修复 | 账号彻底删除同时清理评价并重算商品均分；审核、编辑和删除复用商品行锁；列表稳定排序并分页；超出 JPA 偏移范围的页码返回参数错误。回归见 `CustomerReviewScoreIntegrationTest`、`CustomerReviewPaginationControllerTest`。 |
| 10 首页推荐 | 已修复 | 同一查询快照选取已发布和排期候选，避免切换窗口漏掉新方案；排期上线前复验商品资格；无商品楼层可使用默认方案；分类图引用在写事务中锁定。回归见 `HomeRecommendationServiceImplTest`、`HomeRecommendationRepositoryIntegrationTest`、`AdminHomeRecommendationServiceImplTest`。 |
| 11 公告 | 已修复 | 历史列表和详情要求真实发布依据；删除、批删与首次已读共用公告行锁；删除后审计可按 ID 分页查询；管理端支持审计分页和等长正文 SHA-256 变更识别。回归见 `AnnouncementServiceImplTest`、`AdminAnnouncementControllerTest`，管理端公告审计测试已通过。 |
| 12 经营概览与运营报表 | 已修复并保留兼容边界 | 新用户 `created_at` 由 JPA 写入 UTC `LocalDateTime`；订单按 UTC 日界和左闭右开区间汇总；概览和报表使用一致读事务；金额主卡固定比较 USD。回归见 `UserCreatedAtJpaTest`、`AdminDashboardReportConsistencyTest`。 |
| 13 系统状态 | 已修复 | 单个健康贡献者异常不会拖垮整棵状态树；HTTP/GC 指标按一致采样处理；Redis 使用 Lettuce 实际逻辑库并从同一份 INFO 样本读取键数、过期数和 TTL。回归见 `AdminSystemStatusSamplingTest`、`DetailedRedisHealthIndicatorTest`。 |
| 14 日志管理 | 已修复并记录滚动升级约束 | 日志历史保留旧数值游标并增加文件边界游标；延迟配置结果不能覆盖新代次；旧版有效缓冲区仍可启动；状态页独立刷新本机状态并区分配置和文件写入故障。回归见 `RuntimeLoggingManagerTest`、`LogHistoryServiceTest`、`LiveLogBufferTest`、`LogRetentionServiceTest`。 |
| 15 接口限流 | 已修复 | 配置读取使用完整原子快照；配置损坏与 Redis 连接、超时故障分别聚合日志；每次受影响请求仍返回 503 并计数。回归见 `RateLimitSettingsReadTest`、`ApiRateLimitFilterTest` 和隔离 Redis 场景。 |

## 主要交界

- **账号、评价和文件**：账号清理先锁用户，再清除待删除账号自己的头像引用并锁文件；评价清理在商品行锁内重算均分；其他账号和首页方案的文件引用继续阻止删除。
- **商品、购物车和订单**：商品永久删除在商品、SKU、购物车根记录和订单引用检查之间保持事务边界；购物车结算清理必须带明细更新时间，避免旧收据删除新修改。
- **支付、Outbox 和物流**：订单、付款、退款和发货通知共用当前投递令牌及状态机；退款通知使用不可变快照。邮件在 Outbox 行锁保护下发送和确认，SMTP 已接收但确认事务中断时仍可能补发，未声称 exactly-once。
- **文件和工单**：下载资源在 HTTP 打开阶段重新定位；工单附件复用文件长度校验；工单幂等结果使用现有 `domain_outbox`，没有新增迁移。
- **推荐和公告**：推荐分类图在写事务内做受管文件引用锁；公告删除、批删和已读记录使用同一公告行锁，审计前端与后端分页契约一致。
- **报表和时钟**：新用户写入使用 UTC，历史无时区数据不回写；订单和用户历史记录的日期语义在报告中分别记录。

## 尚需环境或产品确认

本次本机测试使用测试配置、H2、隔离 Redis 兼容进程、临时文件目录和支付/邮件/承运商替身，不能替代以下验收：

- 目标 PostgreSQL 的 UTC 午夜边界、JPA/JDBC 共享事务、购物车与商品删除锁竞争、公告删除与已读交错、推荐多实例切换。
- 真实 Stripe、支付宝、SMTP、承运商和共享文件存储。Stripe 已受理但本地提交失败时仍依赖渠道幂等键，不能用替身测试推断真实退款笔数。
- SMTP 已接收后应用在 Outbox 确认提交前退出，仍可能产生重复邮件；本报告没有声称邮件 exactly-once。
- 旧版本节点混跑时，旧日志节点仍按整数偏移续页；新节点和管理端已保留兼容游标和去重，但连续历史查询应固定到同一日志节点。
- 历史 `users.created_at` 没有来源时区。滚动发布期间仍需确认旧节点是否会写入非 UTC 墙上时间。
- 保留既有产品待定口径：整商品永久删除时的库存处置、停用子分类是否参与父级聚合、物理删除订单后的限频历史、商品下架后的评价可见性、推荐手选/归档编辑规则、日志关键词尾读窗口，以及历史退款通知的人工补发与结案规则。

本轮没有提交或推送，已有的 `.scratch/`、`docs/` 和其他未跟踪文件均保留。
