# Pelissa 客户前端

在 IntelliJ IDEA 中运行 `ShopMallApplication` 和 `back-dev`。新站默认监听 `7490`，支持通过本机和局域网地址访问。

浏览器直接请求 Spring Boot 的 `/api`。开发时默认使用当前页面的协议和主机以及后端端口 `8080`。例如，通过 `http://192.168.1.36:7490` 打开站点时，浏览器请求 `http://192.168.1.36:8080/api`。

后端地址可在 Nuxt 进程环境中通过 `NUXT_PUBLIC_API_BASE` 指定，值为包含 `/api` 的完整 URL。SSR 也使用该地址，可以用 `NUXT_API_SERVER_BASE` 指定独立的内网地址。两项均未设置时，SSR 请求 `http://127.0.0.1:8080/api`。

本地联调可在项目根目录的 `.env` 设置 `SHOPMALL_CORS_ALLOW_ALL_CUSTOMER_ORIGINS=true` 并重启后端，临时放行客户 API 的跨域来源。联调结束后将其设回 `false`。生产环境通过 `SHOPMALL_CORS_ALLOWED_ORIGIN_PATTERNS` 配置站点 Origin，多个地址用逗号分隔，并为浏览器配置 HTTPS 后端地址。

生产环境在 `back` 目录执行 `pnpm install --frozen-lockfile` 和 `pnpm run build`，再运行 `node .output/server/index.mjs`。
