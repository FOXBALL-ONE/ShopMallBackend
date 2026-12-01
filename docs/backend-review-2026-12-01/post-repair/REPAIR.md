# 13 项复核发现的修复验收

本轮覆盖[复核清单](README.md)中的 7 项 P2 和 6 项 P3，按 A、B、C 三组并行。修复前跟踪文件检查点为 `0668d7613be36fdef9192c5b030ce86f0c072e6c`。另记录了开始时的 40 个未跟踪源码或测试文件，以便核对共享工作区的改动。

| 问题 | 修复后的行为 |
| --- | --- |
| A-01 退款回执和渠道对账 | 已全退订单只要仍有关联支付或退款记录，就可归档但不能永久删除。没有渠道记录的旧单仍需等待依赖该订单的邮件结案，列表、详情和永久删除使用相同规则。 |
| A-02 购物车刷新 | 两套顾客端从当前账号已确认的下单快照补建收据。存储暂不可写期间，待清理条目不能再次选中。恢复后只移除数量和时间戳仍匹配的明细，保留已完成收据供后续刷新识别。 |
| A-03 归档订单部分发货后拒付 | 全额拒付沿用退款的逐行库存核对及运单处置。已发货部分不回库，未发货部分按实物证据回库或进入核查。旧单无可核对明细时保守处理。 |
| A-04 拒付资金标签 | 新顾客端订单列表分别显示履约状态和支付状态。全退冲正后又发生全额拒付的订单，资金状态不会再显示为已退款。 |
| A-05 运单删除资格 | 运单列表和详情根据发货、签收及远程面单证据判断能否永久删除，受保护的运单显示原因。订单端也提示先查看运单资格。 |
| B-01 工单过期重试 | 两站查询不带原页面状态筛选的工单，检查各页匹配的主题、类型和订单号，向顾客提供打开候选工单的入口。明确选择另建工单后才发起新请求，核对读取失败时不能继续新建。 |
| B-02 资料写入 | 两种授权模式都在账号行锁内重新核对当前会话。在管理员改密事务后才取得锁的旧请求不能更新资料。 |
| B-03 商品评价 | 新顾客端评价区读取商品总均分，按页展示公开评价，可查看较早记录。切换商品或页码后丢弃旧响应，读取失败可重试。 |
| B-04 改密验证码 | 正确验证码随改密事务预占，输错当前密码或关系库回滚后仍可在原有效期内重试，成功提交才消费。 |
| C-01 限流策略 | 普通保存和开关更新均原子比较策略代次和版本。恢复损坏配置后，即使版本号相同，旧表单也会收到 409。 |
| C-02 首页推荐 | 公开推荐商品隐藏停用标签。新建、复制方案及新增绑定使用启用标签，旧筛选可保留编辑或清除，失效筛选不扩大自动选品。 |
| C-03 日志续读 | 文件输出流关闭后才标记为封存。若末行在读取期间补齐，续读从上一条完整记录之后继续。真正的封存残尾仍能终止续读。 |
| C-04 GC 采样 | 次数和耗时分别判断。任一计时器的相应字段不可读时，该项返回空，页面显示 `--`。可靠的零仍显示为零。 |

[交易、库存和回执原问题](A.md) · [账号与工单原问题](B.md) · [运维及推荐原问题](C.md)

用于复验关键边界的永久用例包括[退款订单的删除资格](../../../src/test/kotlin/top/foxball/shopmall/service/OrderDeletionIntegrationTest.kt)、[归档拒付的部分发货及重复通知](../../../src/test/kotlin/top/foxball/shopmall/service/payment/OrderPaymentReconciliationIntegrationTest.kt)、[账号锁与验证码事务](../../../src/test/kotlin/top/foxball/shopmall/service/AccountDataConsistencyIntegrationTest.kt)、[两套工单页面](../../../frontend/tests/customer-support-ticket.test.mjs)、[新顾客端评价翻页](../../../back/tests/customer-account-regressions.test.cjs)及[限流恢复后的旧表单冲突](../../../src/test/kotlin/top/foxball/shopmall/ratelimit/ApiRateLimitRedisIntegrationTest.kt)。

## 集中验证

| 验收 | 结果与证据 |
| --- | --- |
| 后端全量 | 150 个测试类共 1,261 项，1,250 通过，0 失败，11 项容器用例跳过。9 项 Redis 用例在隔离实例补验通过，余下 2 项 PostgreSQL 容器用例未运行。[HTML 报告](../../../.scratch/backend-review-r2/dec01-postrepair-fix-release-report/index.html) · [JUnit](../../../.scratch/backend-review-r2/dec01-postrepair-fix-release-results/) |
| Redis 及原缺陷诊断 | 隔离 Memurai 中的 9 项 Redis 集成断言全部通过。停用标签、日志末行和 GC 次数由修复前 3 项失败变为 3 项通过。推荐诊断仅为新构造器补入标签仓储替身。[修复前](../../../.scratch/backend-review-r2/dec01-postrepair-observations-report/index.html) · [修复后](../../../.scratch/backend-review-r2/dec01-postrepair-fix-local-v2-report/index.html) |
| 独立购物车回归 | 两套顾客端修复前刷新均未清理已购明细。修复后均清理 1 条、只创建 1 笔订单，重复进入结算没有重复清理。验收脚本检查已完成收据中的待清理明细为零。[修复前](../../../.scratch/backend-review-2026-12-01/post-repair/implementation/cart-before.log) · [修复后](../../../.scratch/backend-review-2026-12-01/post-repair/implementation/cart-final.log) |
| 管理端 | 174 项通过，类型检查和生产构建通过。[测试](../../../.scratch/backend-review-2026-12-01/post-repair/implementation/AdminPanelUI-test-final.log) · [类型检查](../../../.scratch/backend-review-2026-12-01/post-repair/implementation/AdminPanelUI-types-final.log) · [构建](../../../.scratch/backend-review-2026-12-01/post-repair/implementation/AdminPanelUI-build.log) |
| 原顾客端 | 180 项通过，类型检查和生产构建通过。该套件也覆盖新顾客端购物车、订单与工单。[测试](../../../.scratch/backend-review-2026-12-01/post-repair/implementation/frontend-test.log) · [类型检查](../../../.scratch/backend-review-2026-12-01/post-repair/implementation/frontend-types.log) · [构建](../../../.scratch/backend-review-2026-12-01/post-repair/implementation/frontend-build.log) |
| 新顾客端 | 6 项通过，类型检查和生产构建通过，包括评价翻页和旧响应处理。[测试](../../../.scratch/backend-review-2026-12-01/post-repair/implementation/back-test.log) · [类型检查](../../../.scratch/backend-review-2026-12-01/post-repair/implementation/back-types.log) · [构建](../../../.scratch/backend-review-2026-12-01/post-repair/implementation/back-build.log) |

## 上线和数据边界

集中验收期间修正了 GC 计时器测试的资源关闭方式、商品目录 JPA 切片缺少的缓存依赖，以及一笔超出 32 字符限制的合成订单号。最终全量还覆盖了复制包含停用标签的推荐方案时拒绝保存的路径。相对本轮起点的 `git diff --check` 通过，数据库迁移无变更。

限流管理 API 的两个写入入口现在均要求 `expected_settings_id` 和 `expected_version`。缺少代次时返回 400，冲突时返回 409。先升级所有处理写入的后端实例，再发布管理端并刷新已经打开的页面。标签变更会清除本实例的首页推荐缓存，其他实例按已有 TTL 刷新。[限流契约](../../RATE_LIMIT_SETTINGS_API.md)

本轮选择保留带渠道交易关联的全退订单，用于投递回执和后续对账。已经永久删除的历史交易，仍需独立的数据核对。工单过期后通过候选和人工核对支持重新提交，顾客可以明确另建一张相同内容的工单。顾客账号硬删后的客服回复附件留档仍待产品决定。

本地验收使用 H2、隔离 Redis 兼容实例和渠道替身。真实 PostgreSQL、多实例缓存、浏览器支付回跳、支付渠道及 SMTP 投递仍需目标环境验收。
