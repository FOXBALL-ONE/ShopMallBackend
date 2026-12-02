# ShopMall

ShopMall 是一个包含客户商城、运营管理后台和 Kotlin/Spring Boot API 的全栈电商项目。客户侧提供商品浏览、购物车、下单与公告阅读；管理侧覆盖商品、订单、用户、公告、工单、物流和运行状态管理。

## 技术栈

- 后端：Kotlin、Spring Boot 4、Spring Security、Spring Data JPA/JDBC、PostgreSQL、Redis、Stripe
- 客户端：Nuxt 4、Vue 3、Nuxt UI、Pinia
- 管理端：Nuxt 4、Vue 3、Naive UI、ECharts
- 构建与测试：Gradle、JUnit 5、Testcontainers、pnpm

## 项目结构

```text
.
├── src/                         # Kotlin/Spring Boot API 与测试
├── frontend/                    # 客户商城（默认 http://localhost:8088）
├── AdminPanelUI/                # 运营管理后台（使用环境模板时监听 8089）
├── docs/                        # 业务模块设计文档
├── .env.example                 # 后端本地环境变量模板
└── build.gradle.kts             # 后端构建配置
```

`frontend/` 面向顾客，`AdminPanelUI/` 面向管理员和内部运营人员，两者共享后端 API，但不能互换使用。

## 功能概览

- 商品与分类：统一商品类型、规格属性、图片、标签、评论和搜索浏览。
- 账户与鉴权：注册、登录、邮箱验证、双 Token 刷新机制和会话管理。
- 交易：购物车、库存校验、订单创建、Stripe 支付、支付结果、售后和订单查询。
- 公告：管理员可编辑、发布、定时和审计公告；客户侧提供横幅、自动展示、历史与详情页。
- 客服与物流：工单、附件、物流单、运输状态回调与轮询。
- 运营能力：商品/订单/用户管理、运行状态、日志、全局限流和会话控制。

## 本地运行

### 前置条件

- JDK 25
- PostgreSQL 16+（或兼容版本）
- Redis 7+
- Node.js 24（24.15.0 或更新补丁）与 pnpm

### 1. 配置后端

从模板创建本地环境文件并填写 PostgreSQL、Redis 和需要使用的第三方服务配置：

```powershell
Copy-Item .env.example .env
```

至少确认以下本地开发配置正确：

- `DB_URL`、`DB_USERNAME`、`DB_PASSWORD`
- `REDIS_HOST`、`REDIS_PORT`、`REDIS_PASSWORD`
- `JWT_REFRESH_COOKIE_SECURE=false`，以便浏览器在本地 HTTP 环境回传刷新 Cookie
- 需要演示数据时设置 `PRODUCT_METADATA_INITIALIZATION_ENABLED=true` 和 `MOCK_DATA_ENABLED=true`

完整变量说明见 [.env.example](.env.example)。`bootRun` 和 `java -jar` 从启动工作目录读取 `.env`，
也可事先设置系统环境变量 `SHOPMALL_ENV_FILE` 指定绝对路径。文件使用 Java properties 格式，
缺失时使用其他配置来源。系统环境变量优先于文件中的值。`.env`、本地文件存储和日志目录已被 Git 忽略。

启动后端：

```powershell
.\gradlew.bat bootRun
```

后端默认监听 `http://localhost:8080`，客户端 API 前缀为 `http://localhost:8080/api`，管理员 API 前缀为 `http://localhost:8080/admin/api`。

### 2. 启动客户商城

```powershell
Set-Location frontend
Copy-Item .env.example .env
pnpm install
pnpm dev
```

客户商城默认地址为 `http://localhost:8088`。使用 `NUXT_PUBLIC_API_BASE` 可覆盖 API 地址。

### 3. 启动管理后台

在另一个终端执行：

```powershell
Set-Location AdminPanelUI
Copy-Item .env.example .env
pnpm install
pnpm dev
```

使用模板时，管理后台地址为 `http://localhost:8089`。可通过 `NUXT_PUBLIC_API_BASE` 和 `NUXT_PUBLIC_ADMIN_API_BASE` 分别覆盖公共 API 与管理员 API 地址。

### 前端环境文件

两个 Nuxt 应用各自读取目录下的 `.env`。`pnpm dev`、`pnpm build` 和 `pnpm preview` 由 Nuxt 加载，
`pnpm start` 使用 Node.js 从各自目录加载 `.env` 并启动已构建的服务。文件可省略，
系统环境变量优先于文件中的值。`NUXT_PUBLIC_` 配置可被浏览器读取。

如果直接运行发布包，在解压目录放置 `.env` 后执行 `node --env-file-if-exists=.env server/index.mjs`。
使用 Docker Compose 部署时，沿用各服务的 `env_file` 配置。

## 验证与构建

```powershell
# 后端测试
.\gradlew.bat test

# 客户商城生产构建与类型检查
Set-Location frontend
pnpm build
pnpm exec nuxt typecheck

# 管理后台生产构建与类型检查
Set-Location ..\AdminPanelUI
pnpm build
pnpm typecheck
```

应用探活端点：

```powershell
Invoke-WebRequest http://localhost:8080/actuator/health
```

生产部署前请将 `DB_DDL` 调整为 `validate` 或 `none`，关闭模拟数据与开发固定令牌，并为 JWT、文件签名、限流、Stripe、物流回调等配置独立的强随机密钥。

## CNB 容器产物

`dev` 的 `push` 只测试和构建。`master`、`main` 先比对 HEAD 和 CNB_COMMIT，运行离线发布回归，再对同一检出执行 Gradle test、两个发布前端的 Node 测试和三端构建。任一任务失败即阻断镜像、标签、Release、附件和 SSH 部署。
仓库的 `releases/tag/latest` 同时提供应用包和可用 `docker load -i` 导入的镜像包。

CNB 根据 `.cnb/ci.Dockerfile` 复用 Node.js 24、pnpm 11 和 JDK 25 工具镜像。两个前端分别缓存
`node_modules`，共享 pnpm store，并按各自锁文件安装依赖。客户前端的跨入口测试还使用 `back/` 的依赖。后端缓存 Gradle Wrapper、依赖、
项目 `.gradle` 和 `build`，构建前只删除旧 JAR。`copy-on-write` 缓存由成功的流水线更新，
调度到其他节点时可能需要重新下载依赖。详见 [CNB 流水线缓存](https://docs.cnb.cool/zh/build/pipeline-cache.html)。

| 应用 | 应用包 | 镜像包 | 导入后的镜像名 |
| --- | --- | --- | --- |
| 后端 | `backend.jar` | `backend-image.tar` | `shopmall/backend:latest` |
| 客户前端 | `frontend.tar` | `frontend-image.tar` | `shopmall/frontend:latest` |
| 管理前端 | `adnubFrontend.tar` | `adnubFrontend-image.tar` | `shopmall/admin-frontend:latest` |

后端镜像从 `/opt/shopmall/backend.jar` 启动。将宿主机的上传文件和日志目录分别挂载到
`/opt/shopmall/storage` 和 `/opt/shopmall/logs`，替换容器后即可继续使用原有数据。
将生产环境配置放在宿主机的 `/opt/shopmall/.env`，其中 PostgreSQL 和 Redis 地址须能从容器访问。

### 后端 Compose 部署

服务器需要 Docker Compose v2.30 或更高版本，以及 `curl`、`jq` 和 `flock`。在服务器的仓库目录执行安装命令。

```sh
sudo install -d -m 0750 -o 10001 -g 10001 /opt/shopmall/storage /opt/shopmall/logs
sudo install -d -m 0750 /etc/shopmall
sudo install -m 0644 docker/compose.backend.yml /opt/shopmall/compose.backend.yml
sudo install -m 0755 docker/update-backend.sh /usr/local/sbin/update-backend
sudo install -m 0644 docker/shopmall-backend-update.service \
  docker/shopmall-backend-update.timer /etc/systemd/system/
```

在 `/etc/shopmall/cnb-release.header` 写入一行 `Authorization: Bearer <令牌>`，令牌需要该仓库的
`repo-release:r` 权限。设置文件属主为 `root`，权限为 `0600`。在
`/etc/shopmall/backend-update.env` 中设置 `CNB_REPO=OWNER/shopmall`，将 `OWNER` 换成实际仓库路径。
后端默认发布 `8080:8080`。使用其他端口时，在该文件中一并设置 `BACKEND_PORT_MAPPING` 和
`BACKEND_HEALTH_URL`。使用现有 Docker 网络时，在 Compose 配置中将 `default` 网络设为 `external`
并填写原网络的 `name`。

如果已有同名的独立容器，将它的当前镜像标为 `shopmall/backend:deployed`，停止并保留旧容器，然后用
Compose 启动同一版本。这个切换会短暂中断后端。

```sh
old_image="$(sudo docker inspect --format '{{.Image}}' shopmall-backend)"
sudo docker image tag "$old_image" shopmall/backend:deployed
sudo docker stop shopmall-backend
sudo docker rename shopmall-backend shopmall-backend-standalone
sudo docker compose --env-file /etc/shopmall/backend-update.env \
  -f /opt/shopmall/compose.backend.yml up -d backend
```

首次部署或迁移完成后，手动执行一次更新，确认服务和探活正常，再启用定时器。

```sh
sudo systemctl daemon-reload
sudo systemctl start shopmall-backend-update.service
sudo journalctl -u shopmall-backend-update.service -n 50 --no-pager
curl -fsS http://127.0.0.1:8080/actuator/health
sudo systemctl enable --now shopmall-backend-update.timer
```

更新服务从 CNB 的 `latest` 标签下载 `backend-image.tar`，校验后导入本地并重建 Compose 的
`backend` 服务。探活失败时恢复上一个镜像并重建服务。镜像保存在本地 `shopmall/backend:rollback`
标签下，同一坏包会跳过，直到 Release 发布新附件。

两个前端镜像均监听容器端口 `3000`。运行时使用 `NUXT_PUBLIC_API_BASE` 指向客户端 API，
并为管理前端设置 `NUXT_PUBLIC_ADMIN_API_BASE` 指向管理员 API。

### CNB 发布后通过 SSH 部署三端

`master` 或 `main` 的 `push` 在三个应用和镜像全部构建完成后，先更新 CNB 的 `latest` Release
并上传六个附件，再把同次构建的三个镜像包通过 SSH 发到 Debian。服务器校验 SHA-256、镜像架构
和提交号，用同一个 Compose 项目启动三端。启动或探活失败时，部署任务报错并尝试恢复部署前的
容器状态。CNB 的 `latest` Release 仍保留已经发布的产物。

#### 1. 准备 Debian 服务器

服务器需要与 CNB 构建镜像相同的 CPU 架构，并安装 Docker、Compose v2.30 或更高版本、
OpenSSH Server、`sudo`、`curl`、Python 3 和 `flock`。在服务器的仓库目录执行以下命令。升级已有服务器时也需重新安装下方部署脚本。
已有后端 Compose 项目时，保留服务器上的 `compose.backend.yml`、数据目录及自定义网络。
部署账号可以执行部署脚本，Compose 配置和运行环境文件由服务器管理员维护。

```sh
sudo install -d -m 0750 -o 10001 -g 10001 /opt/shopmall/storage /opt/shopmall/logs
sudo install -d -m 0750 /etc/shopmall
sudo test -f /opt/shopmall/compose.backend.yml ||
  sudo install -m 0644 docker/compose.backend.yml /opt/shopmall/compose.backend.yml
sudo install -m 0644 docker/compose.frontends.yml /opt/shopmall/compose.frontends.yml
sudo install -m 0755 docker/deploy-release.sh /usr/local/sbin/deploy-shopmall-release
```

沿用 `/opt/shopmall/.env` 的后端生产配置，并准备两个前端的运行配置。将示例域名换成浏览器
和服务器均可访问的生产 API 地址。

```dotenv
# /opt/shopmall/frontend.env
NUXT_PUBLIC_API_BASE=https://api.example.com/api
```

```dotenv
# /opt/shopmall/admin-frontend.env
NUXT_PUBLIC_API_BASE=https://api.example.com/api
NUXT_PUBLIC_ADMIN_API_BASE=https://api.example.com/admin/api
```

客户前端和管理前端默认绑定到 `127.0.0.1:3000` 和 `127.0.0.1:3001`，由本机 HTTPS
反向代理分别转发。可在仅 root 可写的 `/etc/shopmall/deploy.env` 中以 Bash `KEY=value`
设置 `FRONTEND_PORT`、`ADMIN_FRONTEND_PORT`，以及沿用已有后端部署的 `BACKEND_DATA_DIR`、
`BACKEND_COMPOSE_PROJECT`、`BACKEND_CONTAINER`、`BACKEND_PORT_MAPPING` 或 `BACKEND_HEALTH_URL`。
`BACKEND_DATA_DIR` 自定义时，两个 Compose 文件和三个应用环境文件均放在该目录。
如果已经启用后端定时拉取，切换到 SSH 部署前执行 `sudo systemctl disable --now shopmall-backend-update.timer`，
并等待正在执行的 `shopmall-backend-update.service` 退出。

#### 2. 配置 SSH 和 CNB 密钥仓库

为 SSH 准备专用账号 `shopmall-release` 和独立的 Ed25519 密钥对。流水线使用无口令的部署私钥。
把公钥安装到该账号的
`~/.ssh/authorized_keys`，在公钥行前加 `restrict,command="/usr/bin/sudo -n /usr/local/sbin/deploy-shopmall-release"`
及一个空格，限制这把公钥只能执行部署。用 `sudo visudo -f /etc/sudoers.d/shopmall-release` 增加一条规则，
仅允许此账号免密执行不带参数的部署脚本。

```sudoers
shopmall-release ALL=(root) NOPASSWD: /usr/local/sbin/deploy-shopmall-release ""
```

在 CNB 密钥仓库 `FOXBALL-ONE/shopmall-secrets` 的 `main` 分支创建 `debian-production.yml`。
使用已有密钥仓库时，修改 `.cnb.yml` 中部署任务的 `imports` 地址。下面的 `known_hosts`
条目应使用从 Debian 控制台核验的 SSH 主机公钥，可在控制台查看 `/etc/ssh/ssh_host_ed25519_key.pub`。
示例使用 SSH 端口 `2222`。若使用 `22`，条目以 `deploy.example.com ssh-ed25519` 开头。

```yaml
allow_slugs: [FOXBALL-ONE/shopmall]
allow_branches: [master, main]
allow_events: [push]
SHOPMALL_SSH_HOST: deploy.example.com
SHOPMALL_SSH_PORT: "2222"
SHOPMALL_SSH_USER: shopmall-release
SHOPMALL_SSH_KEY: |
  <部署私钥的完整文本>
SHOPMALL_SSH_KNOWN_HOSTS: |
  [deploy.example.com]:2222 ssh-ed25519 <已核验的服务器主机公钥>
```

#### 3. 验收

在 CNB 上推送生产分支后，检查 `latest` Release 的提交号和六个附件，并确认 SSH 部署任务
输出相同的提交号。默认端口下可以在 Debian 本机检查三个应用。

```sh
set -eu
probe=$(mktemp)
trap 'rm -f "$probe"' EXIT
test "$(curl -sS --max-time 3 -o "$probe" -w '%{http_code}' http://127.0.0.1:8080/actuator/health)" = 200
python3 -c 'import json,sys; sys.exit(json.load(sys.stdin)["status"] != "UP")' < "$probe"
for url in http://127.0.0.1:3000/ http://127.0.0.1:3001/login; do
  test "$(curl -sS --max-time 3 -o "$probe" -w '%{http_code}' "$url")" = 200
  grep -Fq 'id="__nuxt"' "$probe"
done
```

SSH 部署同时核对容器镜像 ID。失败后逐服务恢复原先的运行、停止或缺席状态及部署标签，对原运行服务再次探活。日志含 `Rollback failed` 且退出码为 2 表示恢复未通过验收。上次替换前的快照在 `BACKEND_STATE_DIR/previous-state.tsv`（默认目录为 `/var/lib/shopmall-backend-update`），依次记录服务、容器状态、容器镜像 ID 和部署标签原 ID。下一次发布会替换该快照，处理故障时先保存副本。

部署方可按[隔离环境演练](docs/deployment-drills.md)验证恢复、支付及通知渠道和容量。

官方文档见 [CNB 流水线语法](https://docs.cnb.cool/zh/build/grammar.html)、
[Release 内置任务](https://docs.cnb.cool/zh/build/internal-steps/git/release.html)、
[附件插件](https://cnb.cool/cnb/plugins/cnbcool/attachments) 和
[密钥仓库](https://docs.cnb.cool/zh/repo/secret.html)。

## 设计文档

- [公告模块](docs/announcement-module-design.md)
- [首页商品推荐模块](docs/home-product-recommendation-module-design.md)
- [API 限流](docs/api-rate-limit-design.md)
- [日志系统](docs/logging-system-design.md)
- [订单创建](docs/order-creation-design.md)
- [消息队列解耦](docs/message-queue-decoupling-design.md)
- [请求 ID](docs/request-id-design.md)

## 开发约定

- 后端 API 请求字段采用 `snake_case`；业务时间使用 ISO-8601 `LocalDateTime` 文本。
- 订单与业务金额默认货币为 USD。
- 数据库迁移不在默认开发范围内；不要为常规业务修改新增迁移脚本。
- 提交信息使用 Conventional Commit 前缀，提交主题与说明使用简体中文。
