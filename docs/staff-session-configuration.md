# 客服账号与后台会话配置

后端以 `SUPPORT_ROLE_SOURCE` 选择客服授权来源。各实例使用同一模式和配置。授权与切换的完整规则见[平台客服角色设计稿](./support-staff-role-design.md)。

| 模式 | 授权入口 | 启用条件 |
| --- | --- | --- |
| `environment`（默认） | `SUPPORT_STAFF_ACCOUNTS` 环境名单 | 按现有部署方式配置，管理端用户详情仅显示账号现状 |
| `database` | 管理端「用户管理 → 用户详情」 | 数据库已支持 `SUPPORT` 角色值，具备持久化会话版本和授权审计，所有实例已清除旧环境名单 |

## 管理端授权模式

Flyway [V3 客服角色迁移](../src/main/resources/db/migration/V3__support_role_authorization.sql) 将 `SUPPORT` 加入 `users.role`，为现有账号初始化 `auth_version=0`，并创建 `support_role_audit` 及工单回收索引。迁移保留已有角色和工单归属。现有客服名单需按设计稿核对，再逐个授予数据库客服角色。

当前后端启动需执行到 [V4 订单退款库存标记迁移](../src/main/resources/db/migration/V4__order_refund_inventory_applied.sql)。工单详情会读取订单实体，该迁移补齐实体使用的字段。

数据库结构和首批账号准备完成后，在各后端实例设置 `SUPPORT_ROLE_SOURCE=database`。从部署环境和后端 `.env` 的所有注入点移除 `SUPPORT_STAFF_ACCOUNTS`。先排空并停止环境授权实例，再启用数据库授权实例。生产切换按项目约定单独执行。

数据库模式会在启动时只读检查 `users.auth_version`、`support_role_audit` 和相关工单字段。部署前还需核验数据库角色约束允许 `SUPPORT`，现有账号都具备非空的初始认证版本。审计保存操作者、目标账号、角色和状态前后值、认证版本、变更时间、原因及实际回收数量。

数据库模式启用后，账号的认证版本决定会话是否仍有效。没有数据库认证版本的旧访问令牌和刷新令牌须重新登录，包括此前登录的顾客和管理员。旧版本的 Redis 刷新记录按原有效期过期。

1. 平台管理员在「用户管理」中定位已启用且状态正常的普通顾客账号，核对账号后选择「授权为客服」。
2. 客服用已有密码打开管理端登录页，选择「客服」后登录。登录成功进入「工单支持」，从「待领取」认领工单，在「我的工单」继续处理。
3. 停用或撤销权限后，该账号的原会话失效，当前负责的未关闭工单回到待领取队列。停用保留客服角色，恢复后使用新会话登录。撤权恢复为普通顾客，账号停用状态由管理员单独处理。

切换后的应急接管沿用数据库模式，由管理员处理和转派工单。当前环境名单模式只识别名单中的普通顾客账号。设计稿中临时恢复环境授权的路径需另备兼容版本并完成演练。

## 环境名单模式

在后端环境变量或后端 `.env` 中设置 `SUPPORT_STAFF_ACCOUNTS`。默认空值表示没有客服账号。每个条目由现有用户 ID 和本次授权 UUID 组成，多个条目以逗号分隔。

```dotenv
SUPPORT_STAFF_ACCOUNTS=101:4e961a0a-1f09-4a32-8e2b-851f253dc270,102:a7805052-52ac-47b1-8aa6-e8ce92e56025
```

只填专用于客服且已存在的 `CUSTOMER` 账号。后台仅在该用户启用且数据库状态为 `ACTIVE` 时授予 `SUPPORT`。配置中的账号若具有 `ADMIN` 持久化角色，认证会拒绝该账号。客服使用后台工单和自己的后台会话接口。密码由管理员重置。

更新配置后重启所有后端实例，并确保它们使用同一份配置和 Redis。部署新配置时，旧配置实例应先停止承接请求。新增条目会使该账号已有会话失效。撤销授权时先停用专用账号，再移除配置条目。再次授权时为该账号生成新的 UUID。授权 UUID 用于区分不同授权批次。

## 登录与续期

| 用途 | 路径 | 会话 |
| --- | --- | --- |
| 店面客户和管理 UI 的管理员 | `POST /api/auth/login`、`POST /api/auth/refresh` 和 `POST /api/auth/logout` | 使用现有认证 Cookie，默认名为 `refresh_token`，默认路径为 `/api/auth` |
| 管理 UI 的客服 | `POST /admin/api/session/login`、`POST /admin/api/session/refresh` 和 `POST /admin/api/session/logout` | 使用仅发送给 `/admin/api/session` 的 HttpOnly Cookie `admin_refresh_token` |
| 后台会话资料 | `GET /admin/api/session` | 接受 `ADMIN` 和 `SUPPORT` 的 Bearer 访问令牌，返回当前账号和有效角色 |

独立后台登录 API 接受 `ADMIN` 和 `SUPPORT`，登录表单字段为 `identifier` 和 `password`。两类刷新令牌分别绑定签发入口。管理 UI 的管理员继续使用现有认证入口，升级前签发且缺少角色声明的管理员刷新令牌到续期时需要重新登录。开发固定令牌仍通过当前数据库账号和会话标识校验。

Redis 保存账号会话撤销标识。生产应使用启用持久化且保留认证键的 Redis，并保持 `REDIS_CLEAR_ON_STARTUP=false`。若需要清空生产 Redis，应同时轮换 `JWT_SECRET`，使已有令牌失效。
