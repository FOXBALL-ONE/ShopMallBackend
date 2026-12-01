# ShopMall 修复后复审 02–06

2026 年 12 月 1 日。以当前共享工作区为准，对照[原审查](../README.md)、[修复验收](../REPAIR.md)及 [02](../modules/02.md)、[03](../modules/03.md)、[04](../modules/04.md)、[05](../modules/05.md)、[06](../modules/06.md)模块报告。确认 **3 项 P2、2 项 P3**，其中一项库存缺口只适用于已有的旧归档状态。原 P1 已修复，本次未确认新的 P1。

## 已确认缺陷

### A-01 · P2 · 永久删除已全退订单会切断尚待发送的退款回执及后续资金对账

**业务触发。** 一笔未发货、无运单及售后工单的订单全退成功，邮件任务仍在等待消费或重试。管理员从订单列表先归档，再执行永久删除。Stripe 与支付宝都会在退款确认时入队邮件任务。Stripe 订单另有一个独立后果，渠道随后返回已退款交易的退款失败或冲正事件时，应用已无法更新此笔交易。

**预期与实际。** 待发回执应能继续交付，后续退款事件应能找到可对账的交易记录。目前永久删除只检查履约、工单和待核查库存关系，支付状态为 `REFUNDED` 时允许删除，即使已有关联渠道支付或退款记录。邮件准备会按订单主键读取订单，删除后直接抛出缺订单异常，重试无法改变结果。Stripe 退款处理按 `PaymentIntent` 查订单，删除后在同步金额与记录事件处理完成之前抛错。永久删除本身是已有流程，需决定以延迟删除或保留最小交易关联实现后续处理。

**证据强度：高，源码与既有用例交叉。** 实际后台按钮使用 `can_permanently_delete`。现有测试明确断言已带 Stripe 支付和退款引用的全退订单可永久删除。两个渠道的回执生产和同一个工作者的依赖由源码确定。当前复审未新跑数据库及渠道用例，也未核实真实渠道事件到达频率。

- 后台入口及实际删除。[AdminPanelUI/app/pages/orders/index.vue:805](../../../AdminPanelUI/app/pages/orders/index.vue#L805) · [src/main/kotlin/top/foxball/shopmall/controller/admin/AdminOrderController.kt:705](../../../src/main/kotlin/top/foxball/shopmall/controller/admin/AdminOrderController.kt#L705) · [src/main/kotlin/top/foxball/shopmall/service/impl/OrderServiceImpl.kt:849](../../../src/main/kotlin/top/foxball/shopmall/service/impl/OrderServiceImpl.kt#L849) · [永久删除判定:923](../../../src/main/kotlin/top/foxball/shopmall/service/impl/OrderServiceImpl.kt#L923)
- 回执生产、消费及失败点。[src/main/kotlin/top/foxball/shopmall/service/impl/OrderPaymentServiceImpl.kt:818](../../../src/main/kotlin/top/foxball/shopmall/service/impl/OrderPaymentServiceImpl.kt#L818) · [src/main/kotlin/top/foxball/shopmall/service/impl/AlipayOrderPaymentService.kt:605](../../../src/main/kotlin/top/foxball/shopmall/service/impl/AlipayOrderPaymentService.kt#L605) · [src/main/kotlin/top/foxball/shopmall/service/impl/OutboxMessageHandler.kt:74](../../../src/main/kotlin/top/foxball/shopmall/service/impl/OutboxMessageHandler.kt#L74) · [src/main/kotlin/top/foxball/shopmall/service/impl/OrderMailServiceImpl.kt:255](../../../src/main/kotlin/top/foxball/shopmall/service/impl/OrderMailServiceImpl.kt#L255)
- 迟到事件关联及对照。[src/main/kotlin/top/foxball/shopmall/service/impl/OrderPaymentServiceImpl.kt:152](../../../src/main/kotlin/top/foxball/shopmall/service/impl/OrderPaymentServiceImpl.kt#L152) · [src/test/kotlin/top/foxball/shopmall/service/OrderFinancialDeletionTest.kt:116](../../../src/test/kotlin/top/foxball/shopmall/service/OrderFinancialDeletionTest.kt#L116) · [仅逻辑归档的冲正及补退用例:1067](../../../src/test/kotlin/top/foxball/shopmall/service/payment/OrderPaymentReconciliationIntegrationTest.kt#L1067)

### A-02 · P2 · 确认订单后的清理收据写入失败，购物车刷新不能恢复

**业务触发。** 顾客从任一顾客端购物车正常下单。服务端确认订单，前端已保存含订单号和购物车快照的结算会话，浏览器在单独写入购物车清理收据时发生暂时性写入失败。顾客随后回到购物车，此时存储写入已恢复。原订单可继续打开收银台。

**预期与实际。** 购物车刷新应将仍在确认会话中的清理快照恢复为待处理收据，仅删除未改变的购物车行，或至少将这类行标为待清理。当前 `refresh` 只处理已存在的收据，收据列表为空时，原购物车行仍被默认选中，可用结算入口也保持启用。复测中，重新打开结算页会查原订单并生成收据，随后安全清理且下单请求始终只有一次。观察到的是购物车把原行重新呈为可结算，未观察到重复下单或扣款。

**证据强度：高，两套顾客端各有一项可执行诊断。** 使用实际结算及购物车组合函数、模拟订单 API 和临时存储写入失败，分别观测到付款窗口继续、购物车刷新未做删除，以及重新进入结算后的恢复对照。既有测试覆盖支付结果页重载和已存在收据时的 API 失败重试。

- 顾客入口及购物车刷新。[frontend/app/pages/cart.vue:255](../../../frontend/app/pages/cart.vue#L255) · [back/app/pages/cart.vue:135](../../../back/app/pages/cart.vue#L135) · [frontend/app/composables/useCustomerCart.ts:210](../../../frontend/app/composables/useCustomerCart.ts#L210) · [back/app/composables/useCustomerCart.ts:279](../../../back/app/composables/useCustomerCart.ts#L279)
- 会话保存及重新进入结算的对照。[frontend/app/composables/useCustomerCheckout.ts:568](../../../frontend/app/composables/useCustomerCheckout.ts#L568) · [back/app/composables/useCustomerCheckout.ts:378](../../../back/app/composables/useCustomerCheckout.ts#L378) · [back/app/composables/useOrderCheckoutSession.ts:103](../../../back/app/composables/useOrderCheckoutSession.ts#L103) · [隔离诊断:10](../../../.scratch/backend-review-2026-12-01/post-repair/A/storefront-receipt.cjs#L10) · [已有结果页恢复测试:483](../../../frontend/tests/customer-cart.test.cjs#L483)

### A-03 · P2 · 旧归档部分发货订单全额拒付时，未发货部分绕过库存及运单处置

**业务触发。** 一笔存量 Stripe 订单为 `DELETED`、归档前为 `SHIPPED`，两条订单行中第一条已有可核对的发货运单行，另一条尚未发货且仍保留待发分配。之后收到渠道确认的全额拒付。当前流程不能新归档 `SHIPPED`，已有测试明确覆盖此存量状态。

**预期与实际。** 资金进入全额拒付终态，已发件继续保留库存结果，未发件按可见履约证据回库或转人工核查，并关闭未发运单。非归档分支执行共同的库存与履约处置，旧归档 `SHIPPED` 分支直接逐行冲减销量，跳过 `closeFulfillment`。未发件不会发生回库、实物核查或运单分配释放。作为对照，同一归档前状态收到全额退款时，退款分支明确调用共同处置。整个过程中已经发出的件均应免于回库。

**证据强度：高，源码确认条件成立时的结果。** 既有归档拒付集成测试覆盖 `DELETED + SHIPPED` 和已发货库存不变，夹具未建立上述两个有明确实物流向的包裹。现网是否存在这一组合及数量待查，未做持久化复测。

- 真实事件分流及分支区别。[src/main/kotlin/top/foxball/shopmall/service/impl/OrderPaymentServiceImpl.kt:126](../../../src/main/kotlin/top/foxball/shopmall/service/impl/OrderPaymentServiceImpl.kt#L126) · [归档拒付:299](../../../src/main/kotlin/top/foxball/shopmall/service/impl/OrderPaymentServiceImpl.kt#L299) · [归档退款对照:830](../../../src/main/kotlin/top/foxball/shopmall/service/impl/OrderPaymentServiceImpl.kt#L830)
- 未发货识别、运单关闭和回库。[src/main/kotlin/top/foxball/shopmall/service/impl/PaymentInventoryService.kt:52](../../../src/main/kotlin/top/foxball/shopmall/service/impl/PaymentInventoryService.kt#L52) · [库存结算:99](../../../src/main/kotlin/top/foxball/shopmall/service/impl/PaymentInventoryService.kt#L99) · [旧状态回归:206](../../../src/test/kotlin/top/foxball/shopmall/service/payment/OrderPaymentReconciliationIntegrationTest.kt#L206) · [现行归档门槛:916](../../../src/main/kotlin/top/foxball/shopmall/service/impl/OrderServiceImpl.kt#L916)

### A-04 · P3 · `back/` 订单列表在全退冲正后的拒付终态显示「已退款」

**业务触发。** 普通未归档订单曾全额退款，退款冲正后又确认全额拒付。修复后的后端保留订单履约状态 `REFUNDED`，将支付状态设为 `CANCELLED`，退款余额为零。

**预期与实际。** 顾客侧的资金标签应与最终支付状态一致，并能区分保留的履约终态。`back/` 订单卡片在 `CANCELLED` 支付状态回退到 `order.status`，显示「已退款」，同一站点支付结果页却判为失败。原 `frontend/` 订单列表已单独展示支付状态，未发现该列表同类回退。后台也直接展示本地支付状态。

**证据强度：高，状态算法已执行。** 两套工具函数在合成状态上均返回 `REFUNDED` 和 `failed`，实际列表中有该标签调用的是 `back/`。未启动浏览器。

- 资金状态写入与余额。[src/main/kotlin/top/foxball/shopmall/service/impl/OrderPaymentServiceImpl.kt:299](../../../src/main/kotlin/top/foxball/shopmall/service/impl/OrderPaymentServiceImpl.kt#L299) · [余额计算:562](../../../src/main/kotlin/top/foxball/shopmall/service/impl/OrderPaymentServiceImpl.kt#L562)
- 顾客和后台展示。[back/app/pages/account/orders.vue:180](../../../back/app/pages/account/orders.vue#L180) · [back/app/utils/customer-display.ts:70](../../../back/app/utils/customer-display.ts#L70) · [back/app/pages/orders/[orderNo]/payment/result.vue:56](../../../back/app/pages/orders/%5BorderNo%5D/payment/result.vue#L56) · [frontend/app/pages/account/orders.vue:299](../../../frontend/app/pages/account/orders.vue#L299) · [AdminPanelUI/app/pages/orders/index.vue:256](../../../AdminPanelUI/app/pages/orders/index.vue#L256)

### A-05 · P3 · 已归档远程面单运单仍显示可永久删除

**业务触发。** 管理员对有远程跟踪号、尚未记录发货的已取消运单执行逻辑删除，随后在「已删除」列表或详情打开该运单。适用于以前已有的远程面单数据，或将来启用远程适配器后的业务。

**预期与实际。** 管理端应按接口的保留规则禁用永久删除并说明实物核查原因。当前 UI 只看 `DELETED` 和发货、签收时间，按钮可按，详情说明称只能永久删除且不会再接收物流更新。接口在订单锁和运单锁下拒绝有远程面单证据的记录，轨迹处理仍允许为此类归档单留痕。关联订单的删除说明还引导先永久删除该运单，操作无法完成。后端保留规则正常，缺口位于管理操作资格和说明。

**证据强度：高，静态对照已闭合。** 响应已有承运商和跟踪号，页面与写路径的条件可直接对照。当前只注册 Manual，不能通过现行接入新增这种远程面单。

- 列表、详情及实际请求。[AdminPanelUI/app/pages/shipments/index.vue:315](../../../AdminPanelUI/app/pages/shipments/index.vue#L315) · [永久删除提交:342](../../../AdminPanelUI/app/pages/shipments/index.vue#L342) · [列表:1012](../../../AdminPanelUI/app/pages/shipments/index.vue#L1012) · [详情:1145](../../../AdminPanelUI/app/pages/shipments/index.vue#L1145)
- 后端保护、留痕与订单提示。[src/main/kotlin/top/foxball/shopmall/service/impl/ShipmentServiceImpl.kt:340](../../../src/main/kotlin/top/foxball/shopmall/service/impl/ShipmentServiceImpl.kt#L340) · [归档轨迹:705](../../../src/main/kotlin/top/foxball/shopmall/service/impl/ShipmentServiceImpl.kt#L705) · [src/main/kotlin/top/foxball/shopmall/entity/jdbc/Shipment.kt:154](../../../src/main/kotlin/top/foxball/shopmall/entity/jdbc/Shipment.kt#L154) · [src/main/kotlin/top/foxball/shopmall/service/impl/OrderServiceImpl.kt:934](../../../src/main/kotlin/top/foxball/shopmall/service/impl/OrderServiceImpl.kt#L934)

## 原报告复核

| 条目 | 当前入口及结果 |
| --- | --- |
| 02-01、02-02 | 新站内媒体绑定通过文件读取一致的用途签名校验；新建及编辑必填定义均持类型锁校验容量。首次加购与软删除均使用商品锁，H2 两种顺序已验收，目标 PostgreSQL 仍属部署验证。[商品媒体保存:312](../../../src/main/kotlin/top/foxball/shopmall/service/impl/ProductServiceImpl.kt#L312) · [规格创建:92](../../../src/main/kotlin/top/foxball/shopmall/service/impl/ProductTypeServiceImpl.kt#L92) · [规格编辑:122](../../../src/main/kotlin/top/foxball/shopmall/service/impl/ProductTypeServiceImpl.kt#L122) · [加购:38](../../../src/main/kotlin/top/foxball/shopmall/service/impl/ShoppingCartServiceImpl.kt#L38) · [软删除:214](../../../src/main/kotlin/top/foxball/shopmall/service/impl/AdminProductServiceImpl.kt#L214) |
| 03-1、03-2、03-3 | `back/` 购物车导航不再上锁，结算提交时锁定快照，数量输入调用服务端保存。两套结果页清除会话前先入队收据，写入失败保留原快照。清除前补写和已保存收据的范围已有通过结果，A-02 是另一恢复入口。[购物车数量:85](../../../back/app/pages/cart.vue#L85) · [购物车导航:135](../../../back/app/pages/cart.vue#L135) · [提交取锁:483](../../../back/app/composables/useCustomerCheckout.ts#L483) · [会话清理:76](../../../back/app/composables/useOrderCheckoutSession.ts#L76) · [原顾客端会话清理:76](../../../frontend/app/composables/useOrderCheckoutSession.ts#L76) |
| 04-1 | 已作废、已归档远程面单会参与核查，已有物理轨迹优先认作已发，待核查量限于未确认发货数量。现有付款对账集成回归覆盖归档、轨迹及改配，未复现原先作废再退款直接多回库。A-03 的原因在归档拒付绕过共同处理。[退款库存:52](../../../src/main/kotlin/top/foxball/shopmall/service/impl/PaymentInventoryService.kt#L52) · [面单回归:614](../../../src/test/kotlin/top/foxball/shopmall/service/payment/OrderPaymentReconciliationIntegrationTest.kt#L614) |
| 05-01、05-02、05-03 | 保留订单行的全退冲正可进入全额拒付终态且余额归零；自动候选包含有支付引用的 Stripe `REFUND_FAILED`，只查已存在退款；支付宝人工关单在最终事务锁内重新检查管理员资格，随后核对订单修订号。[拒付:299](../../../src/main/kotlin/top/foxball/shopmall/service/impl/OrderPaymentServiceImpl.kt#L299) · [恢复候选:49](../../../src/main/kotlin/top/foxball/shopmall/repository/OrderRepository.kt#L49) · [自动对账:201](../../../src/main/kotlin/top/foxball/shopmall/service/impl/OrderPaymentServiceImpl.kt#L201) · [人工关单:438](../../../src/main/kotlin/top/foxball/shopmall/service/impl/AlipayOrderPaymentService.kt#L438) |
| 06-01 | 运单列表的恢复弹窗对 `retryable=false` 且有任务 ID 的响应保持打开。提交前重读发现转为待人工时也保留弹窗。复跑现有一项实际组件脚本回归，验证精确链接和禁止普通重试。[运单弹窗:705](../../../AdminPanelUI/app/pages/shipments/index.vue#L705) · [提交前重读:783](../../../AdminPanelUI/app/pages/shipments/index.vue#L783) · [回归:236](../../../AdminPanelUI/tests/payment-ui.test.mjs#L236) |

## 产品、历史数据与部署验证

- **产品决定。** 整商品删除是否需要清零或核销、停用子分类是否参与父分类汇总、物理删单后是否保留下单间隔及幂等回放历史，继续沿用已有待定项。A-01 的通知失败属于当前应用行为，保留何种交易关联和保留多久由产品与运营选择。[02 待定事项](../modules/02.md#待核实与产品待定) · [04 待核实事项](../modules/04.md#待核实事项)
- **存量数据。** 缺少版本标记的旧购物车快照会跳过条件删除，以免删除无法证明未改变的行。旧整单发货记录缺少可核对运单明细时，退款库存仍走保守分支。A-03 要求有可核对实物明细。已处理过的旧拒付、旧远程面单已确实被永久删除等记录，无法直接由这次补丁回推实际数据。[购物车快照:299](../../../frontend/app/composables/useCustomerCart.ts#L299) · [历史发货库存:68](../../../src/main/kotlin/top/foxball/shopmall/service/impl/PaymentInventoryService.kt#L68) · [05 历史事项](../modules/05.md#历史边界与待核实事项)
- **部署验证。** 真实 PostgreSQL 的用户、商品、订单和运单锁序，支付渠道回跳、异步对账时效及实收金额边界、邮件投递、承运商延迟轨迹与乱序均沿用部署验收。近期对账选择及拒付只依赖实际到达的争议事件，完全漏投争议如何补扫仍属运营口径。无证据表明全额退款成功可作为异步回执已发或渠道永远结算完毕的信号。[修复验收边界](../REPAIR.md#待确认与部署验收) · [05 历史事项](../modules/05.md#历史边界与待核实事项) · [06 待核实事项](../modules/06.md#待核实事项)

## 本次执行

- 从 `frontend/` 执行 `pnpm exec node --test ../.scratch/backend-review-2026-12-01/post-repair/A/storefront-receipt.cjs`，四个观察式断言通过，包括两套购物车实际组合函数和两套状态显示函数。断言验证的是缺陷可观察及正向恢复对照。[隔离脚本](../../../.scratch/backend-review-2026-12-01/post-repair/A/storefront-receipt.cjs)
- 从 `AdminPanelUI/` 执行 `pnpm exec node --test --test-name-pattern "shipment recovery dialog" tests/payment-ui.test.mjs`，一项通过。后端本次只做静态追踪及查阅留存的测试结果。没有运行共享 Gradle、改动业务代码或永久测试、读取真实数据配置、访问渠道或邮件系统。[组内后端既有结果](../../../.scratch/backend-review-2026-12-01/repair/m04-m05-verification/build/test-results/test/TEST-top.foxball.shopmall.service.payment.OrderPaymentReconciliationIntegrationTest.xml)
