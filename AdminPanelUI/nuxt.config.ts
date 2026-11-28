// https://nuxt.com/docs/api/configuration/nuxt-config
import Components from 'unplugin-vue-components/vite'
import {NaiveUiResolver} from 'unplugin-vue-components/resolvers'

declare const process: { env: { PORT?: string } }

export default defineNuxtConfig({
  ssr: true,
  compatibilityDate: '2025-07-15',
  devtools: { enabled: true },
  modules: ['nuxtjs-naive-ui'],
  runtimeConfig: {
    public: {
      // 浏览器直连的 Cloudflare trace 目标；可用 NUXT_PUBLIC_CLOUDFLARE_TRACE_URL 覆盖。
      cloudflareTraceUrl: 'https://mall.foxball.dev/cdn-cgi/trace',
      // 用户端及管理员共享 API 基址；可用 NUXT_PUBLIC_API_BASE 覆盖
      apiBase: 'http://127.0.0.1:8080/api',
      // 纯管理员 API 基址；可用 NUXT_PUBLIC_ADMIN_API_BASE 覆盖
      adminApiBase: 'http://127.0.0.1:8080/admin/api',
      // 是否启用管理后台的登录验证路由守卫
      loginAuthEnabled: true,
      // 工单原请求的重试时限，需与后端 SUPPORT_TICKET_IDEMPOTENCY_TTL_SECONDS 配套配置。
      supportTicketIdempotencyTtlSeconds: 900,
      // 公告的业务时区，须与后端 ANNOUNCEMENT_TIME_ZONE 保持一致。
      announcementTimeZone: 'Asia/Shanghai',
      // 首页推荐方案的业务时区，须与后端 HOME_RECOMMENDATION_TIME_ZONE 保持一致。
      homeRecommendationTimeZone: 'Asia/Shanghai',
    },
  },
  vite: {
    ssr: {
      // vueuc 的 main 入口指向 CommonJS。EdgeOne 的 SSR Node 运行时
      // 不一定能从该入口推断 VResizeObserver 等具名导出，因此必须在
      // Vite SSR 阶段内联它，避免产物保留 `import { ... } from 'vueuc'`。
      noExternal: ['vueuc'],
    },
    plugins: [
      // 模板里裸用 n-button 等标签时，编译期自动注入 naive-ui 的 import
      Components({
        dts: 'components.d.ts',
        resolvers: [NaiveUiResolver()],
      }),
    ],
  },
  devServer: {
    port: Number(process.env.PORT || 8088),
    host: '0.0.0.0'
  },
})
