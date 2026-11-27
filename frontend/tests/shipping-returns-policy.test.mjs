import assert from 'node:assert/strict'
import { createRequire } from 'node:module'
import { readFileSync } from 'node:fs'
import { test } from 'node:test'
import { runInNewContext } from 'node:vm'

const require = createRequire(import.meta.url)
const { parse, compileScript, compileTemplate } = require('vue/compiler-sfc')
const { computed, createSSRApp, h, ref } = require('vue')
const { renderToString } = require('vue/server-renderer')
const ts = require('typescript')
const homepage = readFileSync(new URL('../app/pages/index.vue', import.meta.url), 'utf8')
const policyPage = readFileSync(new URL('../app/pages/shipping-returns.vue', import.meta.url), 'utf8')
const orderDetail = readFileSync(new URL('../app/pages/orders/[orderNo]/index.vue', import.meta.url), 'utf8')
const storefrontLocales = ['en-US', 'zh-CN', 'ru-RU'].map(locale => ({
  locale,
  source: readFileSync(new URL(`../i18n/locales/${locale}/storefront.ts`, import.meta.url), 'utf8'),
}))

test('首页配送与退货链接指向政策页', () => {
  assert.match(homepage, /<NuxtLink to="\/shipping-returns">\{\{ t\('footer\.shippingReturns'\) \}\}<\/NuxtLink>/)
  assert.match(homepage, /const \{ countryLabel, currencyCode \} = useStorefrontRegion\(\)/)
  assert.match(homepage, /\{\{ countryLabel \}\} \/ \{\{ currencyCode \}\}/)
})

test('退货与包装说明使用订单详情中的实际售后按钮文案', () => {
  assert.match(policyPage, /t\('shippingReturns\.returnStepOne', \{ supportAction: t\('orderDetail\.afterSales\.contact'\) \}\)/)
  assert.match(policyPage, /t\('shippingReturns\.packagingCopy', \{ supportAction: t\('orderDetail\.afterSales\.contact'\) \}\)/)
  assert.match(policyPage, /to="\/account\/orders">\s+\{\{ t\('shippingReturns\.packagingLink'\)/)
  assert.match(policyPage, /to="\/account\/orders">\s+\{\{ t\('shippingReturns\.returnLink'\)/)
  assert.match(orderDetail, /<CustomerOrderSupportLink :order-no="order\.order_no">[\s\S]*?t\('orderDetail\.afterSales\.contact'\)/)
})

test('配送退货政策页面模板可编译', () => {
  const { descriptor, errors } = parse(policyPage, { filename: 'app/pages/shipping-returns.vue' })
  assert.deepEqual(errors, [])
  const script = compileScript(descriptor, { id: 'shipping-returns-policy' })
  const template = compileTemplate({
    filename: 'app/pages/shipping-returns.vue',
    source: descriptor.template.content,
    id: 'shipping-returns-policy',
    compilerOptions: { bindingMetadata: script.bindings, expressionPlugins: ['typescript'] },
  })

  assert.deepEqual(template.errors, [])
})

test('配送与退货页展示所选市场的费率，并区分缺少配置和查询失败', async () => {
  const { descriptor } = parse(policyPage)
  const script = compileScript(descriptor, { id: 'shipping-policy-render', inlineTemplate: true })
  const compiled = ts.transpileModule(script.content, {
    compilerOptions: { module: ts.ModuleKind.CommonJS },
  }).outputText
  const countryCode = ref('US')
  const countryOptions = ['US', 'CA', 'GB', 'AU', 'CN', 'JP', 'KR', 'SG', 'DE', 'FR'].map(code => ({ code, label: code }))
  const failed = ref(false)
  const shippingCountryPolicy = computed(() => !failed.value && countryCode.value === 'US'
    ? { fee: 8, currency: 'USD', free_shipping_threshold: 91, min_business_days: 4, max_business_days: 7 }
    : null)
  const shippingDestinationState = computed(() => failed.value ? 'unavailable' : shippingCountryPolicy.value ? 'eligible' : 'missing')
  const module = { exports: {} }
  runInNewContext(compiled, {
    module, exports: module.exports, require, computed,
    useHead() {},
    useStorefrontI18n: () => ({ t: key => key, formatMoney: (amount, currency) => `${currency} ${amount}` }),
    useStorefrontRegion: () => ({
      countryCode, countryOptions, shippingCountryPolicy, shippingDestinationState,
      setCountry: country => { countryCode.value = country },
    }),
  })
  const render = () => {
    const app = createSSRApp(module.exports.default)
    app.component('HelpCenterShell', { setup: (_, { slots }) => () => h('main', slots.default()) })
    app.component('NuxtLink', { setup: (_, { slots }) => () => h('a', slots.default()) })
    app.component('UIcon', { render: () => h('span') })
    return renderToString(app)
  }

  const configured = await render()
  assert.equal((configured.match(/<option\b/g) || []).length, 10)
  assert.match(configured, /USD 8</)
  assert.match(configured, /USD 91</)
  assert.match(configured, /4–7/)
  assert.doesNotMatch(configured, /shippingReturns\.express/i)

  countryCode.value = 'CA'
  const missing = await render()
  assert.match(missing, /shippingPolicy\.region\.missing/)
  assert.doesNotMatch(missing, /USD 8<|USD 91<|4–7/)

  failed.value = true
  const unavailable = await render()
  assert.match(unavailable, /shippingPolicy\.region\.unavailable/)
  assert.doesNotMatch(unavailable, /shippingPolicy\.region\.missing|USD 8</)
  assert.match(unavailable, /shippingReturns\.returnStepOne/)
  assert.match(unavailable, /shippingReturns\.packagingCopy/)
})

test('三种语言均将 30 天期限限定为改变心意退货，并说明随附卫生保护条件', () => {
  const expected = {
    'en-US': { deadline: /change-of-mind return.*30 days/, hygiene: /any hygiene seals or liners/, orders: 'Open your orders' },
    'zh-CN': { deadline: /改变心意申请退货.*30 天/, hygiene: /随附的卫生封条或衬垫/, orders: '查看我的订单' },
    'ru-RU': { deadline: /Если вы передумали.*30 дней/, hygiene: /гигиеническими пломбами или вкладышами, если они были/, orders: 'Открыть мои заказы' },
  }
  for (const { locale, source } of storefrontLocales) {
    assert.doesNotMatch(source, /^  shippingPolicy:/m, locale)
    const policy = source.match(/^\s{2}shippingReturns: \{\r?\n([\s\S]*?)^\s{2}\},/m)?.[1] ?? ''
    const message = key => policy.match(new RegExp(`\\b${key}: '([^']*)'`))?.[1] ?? ''
    assert.match(message('returnStepOne'), expected[locale].deadline, locale)
    assert.match(message('returnStepOne'), /\{supportAction\}/, locale)
    assert.match(message('returnStepTwo'), expected[locale].hygiene, locale)
    assert.doesNotMatch(message('note'), /30/, locale)
    assert.match(message('packagingCopy'), /\{supportAction\}/, locale)
    assert.equal(message('packagingLink'), expected[locale].orders, locale)
  }
})
