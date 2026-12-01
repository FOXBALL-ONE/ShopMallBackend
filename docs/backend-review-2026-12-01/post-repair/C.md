# 推荐、公告、报表、系统状态、日志与限流

负责本组的子代理因服务返回 429 未交付。主代理复核了 10–15 的修复差异、现有回归结果和实际调用方。确认 1 项 P2 和 3 项 P3。

| 编号 | 优先级 | 仍可发生的行为与证据 |
| --- | --- | --- |
| C-01 | P2 | **限流旧表单可以覆盖恢复后的新策略。** 管理员打开版本 1 的策略，另一管理员随后恢复一份版本字段不可用的损坏配置。恢复生成新的 `settings_id`，版本重新从 1 开始。第一个管理员保留的页面在保存或切换开关时只传版本，现行 Lua 会接受相同版本。恢复期间比较故障快照已生效，这个缺口发生在恢复成功之后的普通写入。源码确认。建议读写均传策略代次，并在写入时原子比较代次和版本。[页面保存](../../../AdminPanelUI/app/pages/rate-limits/index.vue#L214) · [开关](../../../AdminPanelUI/app/pages/rate-limits/index.vue#L135) · [普通保存](../../../src/main/kotlin/top/foxball/shopmall/ratelimit/RateLimitSettingsService.kt#L506) · [恢复版本](../../../src/main/kotlin/top/foxball/shopmall/ratelimit/RateLimitSettingsService.kt#L586) |
| C-02 | P3 | **首页推荐响应仍返回停用标签。** 同一个商品在商品详情只返回启用标签，公开推荐响应会返回全部标签。推荐组绑定也只检查标签存在，自动选品查询按标签 ID 匹配。主代理使用一个启用和一个停用标签调用实际推荐服务，得到两个标签。前一轮已在跨模块备注中记录，这里计一次。建议统一前台商品投影，并明确已保存的停用筛选应如何处理。[标签定义](../../../src/main/kotlin/top/foxball/shopmall/entity/jdbc/Tag.kt#L60) · [详情](../../../src/main/kotlin/top/foxball/shopmall/controller/ProductController.kt#L165) · [推荐](../../../src/main/kotlin/top/foxball/shopmall/service/impl/HomeRecommendationServiceImpl.kt#L431) · [筛选](../../../src/main/kotlin/top/foxball/shopmall/repository/ProductRepository.kt#L88) |
| C-03 | P3 | **日志读取与轮转相遇时会漏掉已写完整的末行。** 读取先记录文件长度，看到最后一行尚未结束。若写入线程随后补齐换行并关闭文件，读取线程再查询活动文件时会把刚才看到的片段判为永久残尾并返回 EOF。诊断通过临时文件和可控写入时序确认，磁盘已有两行，按 API 续读只能得到第一行。建议返回残尾前复核封存文件长度，发生增长时从最后完整记录的偏移继续。[长度快照](../../../src/main/kotlin/top/foxball/shopmall/logging/LogHistoryService.kt#L129) · [EOF 判定](../../../src/main/kotlin/top/foxball/shopmall/logging/LogHistoryService.kt#L168) |
| C-04 | P3 | **GC 次数采集失败仍会被显示为零。** 同一计时器已记录一次 GC，读数正常时服务返回 1，读数抛错后返回 0，耗时则返回空。若多个计时器中仅一个失败，还可能返回看似完整的部分合计。建议次数和耗时各自表达是否可用，保留真实的零。[后端汇总](../../../src/main/kotlin/top/foxball/shopmall/service/impl/AdminSystemStatusServiceImpl.kt#L132) · [控制器字段](../../../src/main/kotlin/top/foxball/shopmall/controller/admin/AdminSystemStatusController.kt#L54) · [页面](../../../AdminPanelUI/app/pages/system-status/index.vue#L510) |

三项隔离诊断均通过编译并在相应业务断言处失败。C-02 使用商品及仓储替身，C-03 使用临时文件，C-04 使用内存 Micrometer 注册表。C-01 的证据为页面参数、恢复逻辑和普通写入条件的静态对照。[JUnit 结果](../../../.scratch/backend-review-r2/dec01-postrepair-observations-report/index.html) · [诊断源码](../../../.scratch/backend-review-2026-12-01/post-repair/diagnostics/)

公告实际发布历史及顾客端请求顺序、报表周期及部分发货计数，本次定向及页面回归通过。10 模块原轮播回归、14 模块普通封存残尾和长轮询遗漏数，以及 15 模块损坏配置恢复的既有修复仍保留。公告历史大对象查询、报表 PostgreSQL 快照、多实例推荐缓存和 Redis Cluster 的部署证据仍需在相应环境取得。[既有修复](../REPAIR.md) · [本轮后端回归](../../../.scratch/backend-review-r2/dec01-postrepair-audit-report/index.html)
