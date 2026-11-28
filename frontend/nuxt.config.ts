// https://nuxt.com/docs/api/configuration/nuxt-config
export default defineNuxtConfig({
  compatibilityDate: '2025-07-15',
  ssr: true,
  devtools: { enabled: true },
  css: ['~/assets/css/storefront.css'],
  modules: [
    '@nuxt/eslint',
    '@nuxt/image',
    '@nuxt/ui',
    'nuxt-umami',
    '@nuxtjs/eslint-module',
    '@nuxtjs/i18n',
    '@nuxtjs/seo',
    '@pinia/nuxt',
    'dayjs-nuxt',
  ],
  runtimeConfig: {
    public: {
      apiBase: process.env.NUXT_PUBLIC_API_BASE || 'http://localhost:8080/api'
    }
  },
  // nuxt-site-config (via @nuxtjs/seo): resolves the `%siteName` token used in
  // the default title template `%s %separator %siteName`. Without this block the
  // token renders literally in page <title> values.
  site: {
    name: process.env.NUXT_PUBLIC_SITE_NAME || 'Pelissa',
    url: process.env.NUXT_PUBLIC_SITE_URL || process.env.STOREFRONT_BASE_URL || 'https://pelissa.com',
  },
  devServer: {
    port: Number(process.env.PORT || 8088),
    host: '0.0.0.0'
  },
  // dayjs-nuxt 的客户端插件在 Vite dev 下会因 `dayjs.min.js` 无 default 导出而
  // 抛错，导致整个前端 hydration 中断、所有事件处理器未绑定。预打包 dayjs 及其
  // 插件即可修复 CJS→ESM 的 default 互操作。
  vite: {
    optimizeDeps: {
      // 必须覆盖 `.nuxt/dayjs.imports.mjs` 生成文件里引用的全部 dayjs 子路径，
      // 让 esbuild 在同一次预打包中处理整张 dayjs 依赖图，否则插件间的
      // 内部引用（如缺失具名导出）会在客户端抛错并中断 hydration。
      include: [
        'dayjs',
        'dayjs/plugin/updateLocale',
        'dayjs/plugin/timezone',
        'dayjs/plugin/localizedFormat',
        'dayjs/plugin/relativeTime',
        'dayjs/plugin/utc',
        'dayjs/locale/en',
        'dayjs/locale/zh-cn',
        'dayjs/locale/ru',
      ],
    },
  },
  dayjs: {
    locales: ['en', 'zh-cn', 'ru'],
    defaultLocale: 'en',
    plugins: ["timezone", "localizedFormat"],
    defaultTimezone: "Asia/Shanghai",
  },
  i18n: {
    strategy: 'no_prefix',
    defaultLocale: 'en-US',
    langDir: 'locales',
    locales: [
      {
        code: 'en-US',
        language: 'en-US',
        name: 'English',
        files: [
          'en-US/common.ts',
          'en-US/storefront.ts',
          'en-US/auth.ts',
          'en-US/catalog.ts',
          'en-US/commerce.ts',
          'en-US/account.ts',
          'en-US/legal.ts',
        ],
      },
      {
        code: 'zh-CN',
        language: 'zh-CN',
        name: '简体中文',
        files: [
          'zh-CN/common.ts',
          'zh-CN/storefront.ts',
          'zh-CN/auth.ts',
          'zh-CN/catalog.ts',
          'zh-CN/commerce.ts',
          'zh-CN/account.ts',
          'zh-CN/legal.ts',
        ],
      },
      {
        code: 'ru-RU',
        language: 'ru-RU',
        name: 'Русский',
        files: [
          'ru-RU/common.ts',
          'ru-RU/storefront.ts',
          'ru-RU/auth.ts',
          'ru-RU/catalog.ts',
          'ru-RU/commerce.ts',
          'ru-RU/account.ts',
          'ru-RU/legal.ts',
        ],
      },
    ],
    detectBrowserLanguage: {
      useCookie: true,
      cookieKey: 'pelissa_locale',
      fallbackLocale: 'en-US',
      redirectOn: 'root',
    },
    compilation: {
      strictMessage: true,
      escapeHtml: false,
    },
  },
  umami: {
    enabled: true,
    id: "48c0a518-a6fc-4d5f-94e5-9a755117729e",
    host: "https://umami.anycast.work",
    autoTrack: true,
    ignoreLocalhost: true,
    useDirective: true,
  },
})
