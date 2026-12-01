# 01、07、08、09 修复后复核

按本轮修复验收记录和各模块审查，对照共享工作区源码及修复前跟踪文件检查点 `732f0a99cbb9f28da5ae56edd382ee9cae8ad160`。确认 **3 项 P2、1 项 P3**。工单重试在两套顾客端各运行了一次本地 HTTP 替身诊断，其余结论来自静态调用链。行号对应本轮读取的工作区。 [总览](../README.md) · [修复验收](../REPAIR.md) · [01](../modules/01.md) · [07](../modules/07.md) · [08](../modules/08.md) · [09](../modules/09.md)

## 已确认发现

### B-01 · P2 · 两套顾客端可能在旧工单被筛掉时允许重复创建

**触发与影响**　顾客在「已关闭」筛选下打开新建表单。第一次创建实际已提交，新工单是 `OPEN`，但响应丢失。到达回执期限后，顾客保留同一表单并再次提交，页面刷新「已关闭」列表。刷新结果自然没有先前创建的工单，下一次点击已可确认新建。顾客核对显示内容后确认时，第二个键会创建另一张同内容工单。保留在「全部」的后续页也可让原工单落在当前视图之外。

**源码证据**　两套页面的顶部入口可在当前筛选下新建。恢复流程直接把普通 `loadList` 传入创建操作，沿用当前页和状态，收到一个成功页就允许确认并换键。服务端以状态过滤列表，首次保存按实体默认状态创建，业务写入和旧键回执同事务提交。新键获得自己的写入资格。 [原顾客端入口](../../../frontend/app/pages/account/support-tickets.vue#L54) · [新顾客端入口](../../../back/app/pages/account/support-tickets.vue#L31) · [原顾客端恢复门槛](../../../frontend/app/composables/useCustomerSupportTickets.ts#L245) · [原顾客端列表](../../../frontend/app/composables/useCustomerSupportTickets.ts#L383) · [新顾客端恢复门槛](../../../back/app/composables/useCustomerSupportTickets.ts#L245) · [新顾客端创建调用](../../../back/app/composables/useCustomerSupportTickets.ts#L601) · [服务端查询](../../../src/main/kotlin/top/foxball/shopmall/repository/SupportTicketRepository.kt#L43) · [保存与回执](../../../src/main/kotlin/top/foxball/shopmall/service/impl/SupportTicketServiceImpl.kt#L104) · [工单默认状态](../../../src/main/kotlin/top/foxball/shopmall/entity/jdbc/SupportTicket.kt#L56)

**实测**　复用现有页面测试工具，在两个当前页面各输入同一份普通工单表单，替身记录首次写入 `50` 后模拟响应丢失，时钟前移到 60 秒期限。第一次重试只加载 `CLOSED`，可见列表仅有预置的已关闭工单 `40`。下一次确认向替身提交新键，记录第二次写入 `51`。两套页面结果一致。现有创建恢复测试覆盖读取成功才允许确认，替身在该用例中恒返回空列表。 [测试工具](../../../frontend/tests/customer-support-ticket-harness.mjs#L11) · [现有创建恢复断言](../../../frontend/tests/customer-support-ticket.test.mjs#L490)

### B-02 · P2 · 环境模式下旧会话的在途资料保存仍可在撤销提交后落库

**触发与影响**　普通顾客在资料页保存电话、头像或量体资料，访问令牌已通过过滤器。管理员的强制改密事务先取得同一账号锁并提交。资料保存随后取得锁，即使原访问令牌的账号版本已经失效，仍会更新资料并返回成功。两套顾客端使用同一后端入口。

**源码证据**　过滤器在控制器之前校验会话。`updateUsers` 在用户行锁内调用资料变更，但 `updateProfile` 仅在数据库授权模式复核锁内会话。强制改密在环境模式同事务递增 `user.authVersion`，地址写已在同一模式检查这个版本。资料路径仍缺这一步。此项为防御性静态核对。 [原顾客端资料保存](../../../frontend/app/pages/account/profile.vue#L211) · [新顾客端资料保存](../../../back/app/pages/account/profile.vue#L144) · [资料控制器](../../../src/main/kotlin/top/foxball/shopmall/controller/UserController.kt#L611) · [锁内资料变更](../../../src/main/kotlin/top/foxball/shopmall/service/impl/UserServiceImpl.kt#L98) · [账号行锁查询](../../../src/main/kotlin/top/foxball/shopmall/service/impl/UserServiceImpl.kt#L371) · [后台强制改密入口](../../../src/main/kotlin/top/foxball/shopmall/controller/admin/AdminUserController.kt#L509) · [改密写版本](../../../src/main/kotlin/top/foxball/shopmall/service/impl/UserServiceImpl.kt#L148) · [会话版本检查](../../../src/main/kotlin/top/foxball/shopmall/service/AdminAccessService.kt#L142)

### B-03 · P2 · 新顾客端将评价首页均分显示为商品评价均分

**触发与影响**　顾客查看有超过 24 条已通过评价的商品。若最近 24 条均为五分，较早 24 条均为一分，评价区会显示 `5.0 / 5`，同页商品摘要按后端聚合值显示 `3.0`。早期评价也无法从该评价区翻读。已有商品达到分页上限即可触发。

**源码证据**　公开接口按默认 `size=24` 分页并返回总数。`back/` 请求未传页码、响应类型只读取 `list`，评价区从首批结果重算并渲染评分，模板只遍历已取条目。后端 `product.score` 由全部已通过评价聚合，同页摘要已经读取这个字段。这个调用方适配缺口早于本轮审核版本改动。`frontend/` 的商品页没有这条评价请求或这套评分渲染。 [公开接口及分页字段](../../../src/main/kotlin/top/foxball/shopmall/controller/CustomerReviewController.kt#L43) · [后端均分](../../../src/main/kotlin/top/foxball/shopmall/service/impl/CustomerReviewServiceImpl.kt#L134) · [新顾客端首批请求与计算](../../../back/app/pages/product/%5Bid%5D.vue#L46) · [同页摘要评分](../../../back/app/pages/product/%5Bid%5D.vue#L312) · [评价区渲染](../../../back/app/pages/product/%5Bid%5D.vue#L409) · [原顾客端商品页](../../../frontend/app/pages/product/%5Bid%5D.vue)

### B-04 · P3 · 当前密码输错或改密事务回滚时，已验证的验证码仍被消费

**触发与影响**　顾客在新顾客端安全页用刚收到的验证码改密，正确填写验证码但打错当前密码。改正密码后立即重提，原验证码已失效，需要重新发码。密码验证通过后若关系库提交失败也会失去验证码，虽然密码和认证版本随事务回滚。该路径早于本轮注册验证码修复，且改密仍使用立即消费的旧重载。

**源码证据**　改密先锁用户、复核会话，再调用四参数 `verifyCode`，随后才比对当前密码。四参数调用使 Redis 脚本立即删除记录，五参数调用才会在事务中预占并在回滚后释放。接口约定先校验验证码，再比对密码，因此密码输错时验证码已经完成了消费，事务回滚也不会恢复 Redis 记录。 [新顾客端提交](../../../back/app/pages/account/security.vue#L44) · [改密控制器](../../../src/main/kotlin/top/foxball/shopmall/controller/AuthController.kt#L221) · [改密事务](../../../src/main/kotlin/top/foxball/shopmall/service/impl/AuthServiceImpl.kt#L61) · [校验顺序约定](../../../src/main/kotlin/top/foxball/shopmall/service/AuthService.kt#L27) · [两种验证码重载与事务回调](../../../src/main/kotlin/top/foxball/shopmall/service/impl/MailServiceImpl.kt#L101) · [Redis 消费分支](../../../src/main/kotlin/top/foxball/shopmall/service/impl/MailServiceImpl.kt#L228)

## 已闭合的原发现与兼容边界

- **01**　顾客改密、管理员改密和软删使用关系库认证版本，访问令牌及刷新令牌都会比对。四种地址写及历史订单保存默认地址走锁内校验。注册路由事务中的验证码预占以提交或回滚决定消费或释放，签发兼容升级前没有 `issueId` 的记录。后台保留原样的含 `@` 历史用户名，拒绝将该格式写成新用户名。 [访问令牌](../../../src/main/kotlin/top/foxball/shopmall/authentication/JwtAuthenticationFilter.kt#L65) · [刷新令牌](../../../src/main/kotlin/top/foxball/shopmall/authentication/LoginTokenAuthenticationImpl.kt#L125) · [地址写](../../../src/main/kotlin/top/foxball/shopmall/service/impl/UserServiceImpl.kt#L170) · [订单保存地址](../../../src/main/kotlin/top/foxball/shopmall/service/impl/OrderServiceImpl.kt#L500) · [注册入口](../../../src/main/kotlin/top/foxball/shopmall/controller/UserController.kt#L56) · [旧验证码比较](../../../src/main/kotlin/top/foxball/shopmall/service/impl/MailServiceImpl.kt#L228) · [后台旧用户名检查](../../../src/main/kotlin/top/foxball/shopmall/service/impl/AdminUserServiceImpl.kt#L120)
- **07**　普通、受保护和双方工单附件下载都调用共享处理。不可满足的范围从该处理直接返回无正文 416，有效范围交回 MVC 写出。商品和视频稳定地址的签发、解析与商品写入采用同一签名规则，未改变且有原文件元数据的旧绑定沿用。当前复核未确认新的文件存储缺陷。 [共享响应](../../../src/main/kotlin/top/foxball/shopmall/controller/FileDownloadResponse.kt#L13) · [普通与保护下载](../../../src/main/kotlin/top/foxball/shopmall/controller/FileController.kt#L214) · [顾客附件](../../../src/main/kotlin/top/foxball/shopmall/controller/SupportTicketController.kt#L312) · [后台附件](../../../src/main/kotlin/top/foxball/shopmall/controller/admin/AdminSupportTicketController.kt#L302) · [签发与解析](../../../src/main/kotlin/top/foxball/shopmall/service/impl/ProductImageServiceImpl.kt#L54) · [商品写入](../../../src/main/kotlin/top/foxball/shopmall/service/impl/ProductServiceImpl.kt#L310)
- **08**　有效期限同步到两套顾客端。旧本地 `expiresAt` 记录可还原保留键，期限内不明结果走只读重放。数据库回执和业务写同事务，Redis 完成标识在提交后同步，回滚释放占用。B-01 的缺口发生在需要人工核对、以新键再次提交时。 [原顾客端旧键识别](../../../frontend/app/utils/support-ticket-request-keys.ts#L11) · [新顾客端旧键识别](../../../back/app/utils/support-ticket-request-keys.ts#L11) · [后端只读重放](../../../src/main/kotlin/top/foxball/shopmall/service/SupportTicketRequestProtection.kt#L150) · [提交与回滚](../../../src/main/kotlin/top/foxball/shopmall/service/SupportTicketRequestProtection.kt#L225)
- **09**　后台列表、详情及审核结果带内容版本，批准在商品锁内比较当前版本，冲突发生在修改状态与均分之前。仓库中的 `AdminPanelUI/` 源码未找到此审核 API 的调用方，外部批准调用者必须带回 `content_version`，为 `REPAIR.md` 已记录的接口兼容要求。旧评分漂移是否已有具体存量、目标数据库并发行为等沿用模块报告的待验收边界。 [后台列表](../../../src/main/kotlin/top/foxball/shopmall/controller/admin/AdminCustomerReviewController.kt#L40) · [审核入口](../../../src/main/kotlin/top/foxball/shopmall/controller/admin/AdminCustomerReviewController.kt#L181) · [锁内校验和聚合](../../../src/main/kotlin/top/foxball/shopmall/service/impl/CustomerReviewServiceImpl.kt#L83) · [旧数据记录](../modules/09.md#旧数据和环境待核实)

## 已知待产品决定

- **客服回复附件留档（07-03）**　硬删一名符合条件的顾客时，工单附件关联随消息移除。客服回复上传按发送人归属，后续文件清理只处理被删顾客名下文件，因而客服名下的元数据和文件可以保留。是否随工单删除或保留可查归档关系，由产品确定。本项单列，未计入确认缺陷。 [上传归属](../../../src/main/kotlin/top/foxball/shopmall/service/impl/SupportTicketServiceImpl.kt#L562) · [删除关联](../../../src/main/kotlin/top/foxball/shopmall/service/impl/UserServiceImpl.kt#L345) · [按所有者清理](../../../src/main/kotlin/top/foxball/shopmall/service/impl/UserServiceImpl.kt#L368) · [原留档项](../modules/07.md#07-03--p3--顾客硬删后随工单删除的客服回复附件失去工单关联)
