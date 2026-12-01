# 限流设置写入契约

管理端通过 `GET /admin/api/rate-limit-settings` 获取当前策略的 `settings_id` 和 `version`。未保存运行时策略时，初始值为 `default` 和 `0`。首次保存分配新的 `settings_id`。普通保存和全局开关更新保留代次并递增版本。恢复损坏策略时会分配新代次，版本可能从 `1` 开始。所有成功写入都返回新的完整快照。

`PUT /admin/api/rate-limit-settings` 和 `PUT` 或 `PATCH /admin/api/rate-limit-settings/enabled` 要求同时传入 `expected_settings_id` 和 `expected_version`。当任意值与当前策略不同，接口返回 `409`，客户端应重新读取并核对新快照。缺少任一参数时返回 `400`。

升级时应先确保所有处理限流管理写入的后端实例已启用双字段校验，再部署新管理端并刷新已经打开的页面。滚动期间可以暂时停用这些写入口或只把写入路由到已升级实例。旧版页面和调用脚本需要升级，以便从新快照读取并提交两个字段。
