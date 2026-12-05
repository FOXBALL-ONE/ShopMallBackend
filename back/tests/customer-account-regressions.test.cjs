const assert = require('node:assert/strict')
const { readFileSync } = require('node:fs')
const path = require('node:path')
const test = require('node:test')
const vm = require('node:vm')
const ts = require('typescript')
const vue = require('vue')
const { compileScript, parse } = require('vue/compiler-sfc')

const appDirectory = path.resolve(__dirname, '../app')

function testApp(storage, http, globals = {}) {
  const state = new Map()
  const modules = new Map()
  const notices = []

  function load(file) {
    const filename = path.resolve(appDirectory, file)
    if (modules.has(filename)) return modules.get(filename)

    const source = readFileSync(filename, 'utf8')
    const script = filename.endsWith('.vue')
      ? compileScript(parse(source, { filename }).descriptor, {
          id: file, inlineTemplate: true, templateOptions: { compilerOptions: { hoistStatic: false } }
        }).content
      : source
    const { outputText } = ts.transpileModule(script.replaceAll('import.meta.client', 'true').replaceAll('import.meta.server', 'false'), {
      compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 }
    })
    const exports = {}
    vm.runInNewContext(outputText, {
      exports,
      require(name) {
        if (name === 'vue') return vue
        const imported = name.startsWith('~/')
          ? path.resolve(appDirectory, name.slice(2))
          : path.resolve(path.dirname(filename), name)
        return load(path.extname(imported) ? imported : `${imported}.ts`)
      },
      definePageMeta() {},
      useHead() {},
      useState(key, initialize) {
        if (!state.has(key)) state.set(key, vue.ref(initialize()))
        return state.get(key)
      },
      useCustomerWishlist: () => load('composables/useCustomerWishlist.ts').useCustomerWishlist(),
      useCatalogApi: () => load('composables/useCatalogApi.ts').useCatalogApi(),
      useCustomerSession: () => ({ clear() {} }),
      useHttp: () => http,
      useToast: () => ({ add: message => notices.push(message) }),
      useStorefrontI18n: () => ({ formatMoney: value => `$${value}`, t: key => key }),
      window: { localStorage: storage },
      URLSearchParams,
      ...globals
    }, { filename })
    modules.set(filename, exports)
    return exports
  }

  function mount(component, props, asyncSetup = false) {
    const root = element('root')
    const app = asyncSetup
      ? renderer.createApp({ render: () => vue.h(vue.Suspense, null, { default: () => vue.h(component, props) }) })
      : renderer.createApp(component, props)
    app.component('StoreHeader', () => null)
    app.component('StoreFooter', () => null)
    app.component('UIcon', () => null)
    app.component('UInputMenu', () => null)
    app.component('ProductCard', () => null)
    app.component('NuxtLink', (props, { slots }) => vue.h('a', { href: props.to }, slots.default()))
    app.component('CustomerAccountShell', (props, { slots }) => vue.h('main', slots.default()))
    app.component('CustomerAccountUnavailable', load('components/CustomerAccountUnavailable.vue').default)
    app.mount(root)
    return { root, unmount: () => app.unmount() }
  }

  return { load, mount, notices }
}

function element(tag, text = '') {
  return {
    tag, text, children: [], props: {}, events: {},
    get options() { return this.children.filter(child => child.tag === 'option') },
    addEventListener(name, handler) { this.events[name] = handler }
  }
}

function remove(node) {
  if (!node.parent) return
  node.parent.children.splice(node.parent.children.indexOf(node), 1)
  node.parent = null
}

const renderer = vue.createRenderer({
  createElement: tag => element(tag),
  createText: value => element('#text', value),
  createComment: () => element('#comment'),
  querySelector: () => element('teleport-target'),
  setText: (node, value) => { node.text = value },
  setElementText: (node, value) => { node.text = value; node.children = [] },
  patchProp: (node, key, _old, value) => { node.props[key] = value },
  parentNode: node => node.parent,
  nextSibling: node => node.parent?.children[node.parent.children.indexOf(node) + 1],
  insert(node, parent, before) {
    remove(node)
    const index = before ? parent.children.indexOf(before) : parent.children.length
    parent.children.splice(index, 0, node)
    node.parent = parent
  },
  remove
})

function find(node, hasMatch) {
  if (hasMatch(node)) return node
  for (const child of node.children) {
    const match = find(child, hasMatch)
    if (match) return match
  }
}

function text(node) {
  return node.text + node.children.map(text).join('')
}

const flush = () => new Promise(resolve => setImmediate(resolve))
const button = (root, label) => find(root, node => node.tag === 'button' && text(node) === label)

test('order detail renders localized auto receipt hints and still submits manual confirmation', async t => {
  const baseOrder = {
    order_no: 'ORD-RECEIPT',
    payment_status: 'PAID',
    items: [],
    shipping_address: { name: 'Test customer', country: 'US' },
  }
  let detail = {
    ...baseOrder,
    status: 'SHIPPED',
    auto_receipt_earliest_at: '2099-01-25T19:45:00.123456',
    auto_receipt_waiting_reason: 'DELIVERY',
  }
  const posted = []
  const app = testApp(null, {
    async get(url) {
      if (url === '/orders/ORD-RECEIPT/shipments') return { list: [] }
      assert.equal(url, '/orders/ORD-RECEIPT')
      return detail
    },
    async post(url) {
      posted.push(url)
      detail = { ...baseOrder, status: 'COMPLETED', auto_receipt_earliest_at: null, auto_receipt_waiting_reason: null }
      return detail
    },
  }, {
    setInterval,
    clearInterval,
    useRoute: () => ({ params: { orderNo: baseOrder.order_no } }),
    useCustomerSession: () => ({ requireSignIn: async () => 7 }),
    useStorefrontI18n: () => ({
      t: (key, params) => messages[key.split('.').at(-1)].replace('{date}', params?.date),
      orderStatusLabel: value => value,
      formatMoney: String,
      formatDate(date, style) {
        if (!date) return ''
        assert.equal(style, 'long')
        assert.equal(date.toISOString(), '2099-01-25T19:45:00.123Z')
        return '2099年1月26日 03:45'
      },
    }),
  })
  const messages = app.load('i18n/order-payment.ts').orderPaymentMessages['zh-CN'].orderDetail
  const mounted = app.mount(app.load('pages/orders/[orderNo]/index.vue').default)
  t.after(mounted.unmount)
  const hint = () => {
    const node = find(mounted.root, node => node.props.class === 'auto-receipt-message')
    return node && text(node)
  }
  const refresh = async () => {
    find(mounted.root, node => node.tag === 'button' && text(node).trim() === 'Refresh').props.onClick()
    await flush()
  }

  await flush()
  assert.equal(hint(), '最早自动确认收货时间：2099年1月26日 03:45')

  detail = {
    ...detail,
    status: 'SHIPPED',
    auto_receipt_earliest_at: '2020-01-25T19:45:00',
    auto_receipt_waiting_reason: 'DELIVERY',
  }
  await refresh()
  assert.equal(hint(), '全部包裹送达后自动确认')

  detail = { ...detail, status: 'DELIVERED', auto_receipt_waiting_reason: 'AFTER_SALES' }
  await refresh()
  assert.equal(hint(), '售后处理中，自动确认收货已暂停。')
  button(mounted.root, 'Complete order').props.onClick()
  await flush()
  assert.deepEqual(posted, ['/orders/ORD-RECEIPT/complete'])
  assert.equal(hint(), undefined)
  assert.equal(button(mounted.root, 'Complete order'), undefined)

  detail = { ...baseOrder, status: 'DELIVERED' }
  await refresh()
  assert.equal(hint(), undefined)
  assert.ok(button(mounted.root, 'Complete order'))
})

const rawProduct = {
  id: 42, name: 'Lace set', status: 'ACTIVE', product_type: 'LINGERIE',
  images: [{ url: '/lace-set.jpg', is_primary: true }],
  variants: [{ id: 9, sku: 'LS-9', color: 'BLACK', price: 29, warehouse_volume: 4 }]
}

test('product reviews display the product score and handle pagination, retries and stale responses', async t => {
  const route = vue.reactive({ params: { id: '42' } })
  const product = vue.ref()
  const requests = []
  const http = {
    get(url, query, options) {
      return new Promise((resolve, reject) => {
        requests.push({ url, query: { ...query }, signal: options.signal, resolve, reject })
      })
    }
  }
  const app = testApp(null, http, {
    AbortController,
    document: { addEventListener() {}, removeEventListener() {} },
    useRoute: () => route,
    useRouter: () => ({}),
    useCustomerSession: () => ({ isAuthenticated: vue.ref(false), userId: vue.ref(null) }),
    useCustomerCart: () => ({ cart: vue.ref(null), items: vue.ref([]), pendingCleanupVariantIds: vue.ref(new Set()) }),
    useStorefrontI18n: () => ({ catalogProductTypeName: value => value, formatMoney: String, t: key => key }),
    useAsyncData(key) {
      const data = key().startsWith('other-product-definitions') ? vue.ref([])
        : key().startsWith('other-product-related') ? vue.ref(null) : product
      return { data, status: vue.ref('success'), error: vue.ref(null) }
    }
  })
  product.value = app.load('composables/useCatalogApi.ts').normalizeCatalogProduct({ ...rawProduct, variants: [], score: 3 })
  const view = app.mount(app.load('pages/product/[id].vue').default, {}, true)
  t.after(view.unmount)
  await flush()

  function assertRequest(id, page) {
    const request = requests.at(-1)
    assert.equal(request.url, `/products/${id}/reviews`)
    assert.deepEqual(request.query, { page, size: 24 })
    return request
  }

  function respond(request, id, rating, totalPages = 2) {
    request.resolve({
      list: Array.from({ length: totalPages ? 24 : 0 }, (_, index) => ({
        id: request.query.page * 100 + index, product_id: id, rating,
        content: `Product ${id} review page ${request.query.page}`, created_at: null
      })),
      pagination: { page: request.query.page, total_pages: totalPages }
    })
  }

  const reviews = () => find(view.root, node => node.tag === 'section' && node.props.class === 'review-section')
  const click = label => button(reviews(), label).props.onClick()
  const reviewText = () => text(reviews())
  respond(assertRequest(42, 1), 42, 5)
  await flush()
  assert.match(reviewText(), /3\.0 \/ 5/)
  assert.match(reviewText(), /Product 42 review page 1/)
  assert.match(reviewText(), /Page 1 of 2/)
  assert.equal(button(reviews(), 'Previous').props.disabled, true)
  assert.doesNotMatch(reviewText(), /5\.0 \/ 5/)

  click('Next')
  await flush()
  const stalePage = assertRequest(42, 2)
  assert.doesNotMatch(reviewText(), /Product 42 review page 1/)
  click('Previous')
  assert.equal(stalePage.signal.aborted, true)
  respond(assertRequest(42, 1), 42, 5)
  await flush()
  respond(stalePage, 42, 1)
  await flush()
  assert.doesNotMatch(reviewText(), /Product 42 review page 2/)

  click('Next')
  assertRequest(42, 2).reject(new Error('Unavailable'))
  await flush()
  assert.match(reviewText(), /Reviews could not be loaded/)
  click('Retry')
  respond(assertRequest(42, 2), 42, 1)
  await flush()
  assert.match(reviewText(), /3\.0 \/ 5/)
  assert.match(reviewText(), /Product 42 review page 2/)
  assert.match(reviewText(), /Page 2 of 2/)
  assert.equal(button(reviews(), 'Next').props.disabled, true)
  assert.doesNotMatch(reviewText(), /1\.0 \/ 5/)

  click('Refresh')
  const staleProduct = assertRequest(42, 2)
  route.params.id = '43'
  await flush()
  assert.equal(staleProduct.signal.aborted, true)
  assert.equal(reviews(), undefined)
  product.value = { ...product.value, id: 43, score: 0 }
  respond(assertRequest(43, 1), 43, 1)
  await flush()
  staleProduct.reject(new Error('Old request failed'))
  await flush()
  assert.match(reviewText(), /Product 43 review page 1/)
  assert.doesNotMatch(reviewText(), /Product 42|Reviews could not be loaded/)

  click('Next')
  respond(assertRequest(43, 2), 43, 1, 0)
  await flush()
  respond(assertRequest(43, 1), 43, 1, 0)
  await flush()
  assert.match(reviewText(), /No published reviews/)
  assert.equal(button(reviews(), 'Next'), undefined)
})

test('saving a product survives a new page session, loads live catalog data, and persists note edits and removal', async t => {
  const values = new Map()
  const storage = {
    getItem: key => values.get(key) ?? null,
    setItem: (key, value) => values.set(key, value)
  }
  const calls = []
  const http = {
    async get(url) {
      calls.push(url)
      return { ...rawProduct, name: 'Latest lace set' }
    }
  }
  const storefront = testApp(storage, http)
  const product = storefront.load('composables/useCatalogApi.ts').normalizeCatalogProduct(rawProduct)
  const card = storefront.mount(storefront.load('components/ProductCard.vue').default, { product })
  t.after(card.unmount)
  const favorite = find(card.root, node => node.props['aria-pressed'] === false)
  favorite.props.onClick()
  await flush()
  assert.equal(favorite.props['aria-pressed'], true)
  assert.deepEqual(calls, [])

  const reopened = testApp(storage, http)
  const wishlist = reopened.mount(reopened.load('pages/wishlist.vue').default)
  t.after(wishlist.unmount)
  await flush()
  assert.match(text(wishlist.root), /only in this browser profile on this device/)
  assert.match(text(wishlist.root), /Latest lace set/)
  assert.deepEqual(calls, ['/products/42'])
  assert.ok(find(wishlist.root, node => node.props.href === '/product/42'))

  button(wishlist.root, 'Add note').props.onClick()
  await flush()
  const note = find(wishlist.root, node => node.tag === 'textarea')
  note.value = 'Try one size down'
  note.events.input({ target: note })
  const form = find(wishlist.root, node => node.tag === 'form')
  form.props.onSubmit({ preventDefault() {} })
  await flush()
  assert.match(text(wishlist.root), /Try one size down/)

  const restored = testApp(storage, http)
  const again = restored.mount(restored.load('pages/wishlist.vue').default)
  t.after(again.unmount)
  await flush()
  assert.match(text(again.root), /Try one size down/)
  button(again.root, 'Remove from wishlist').props.onClick()
  await flush()
  assert.match(text(again.root), /Use the heart on a product card/)
  assert.deepEqual([...values.values()], ['[]'])
})

test('a failed wishlist write leaves the product unsaved and shows an error', async t => {
  const app = testApp({ getItem: () => null, setItem() { throw new Error('Quota exceeded') } }, {})
  const product = app.load('composables/useCatalogApi.ts').normalizeCatalogProduct(rawProduct)
  const card = app.mount(app.load('components/ProductCard.vue').default, { product })
  t.after(card.unmount)
  await flush()
  const favorite = find(card.root, node => node.props['aria-pressed'] === false)
  favorite.props.onClick()
  await flush()
  assert.equal(favorite.props['aria-pressed'], false)
  assert.equal(app.notices[0].color, 'error')
})

test('retried catalog requests preserve saved entries and distinguish removed products from request errors', async t => {
  const calls = []
  const app = testApp({
    getItem: () => JSON.stringify([{ productId: 41, note: 'Older style' }, { productId: 42, note: '' }])
  }, {
    async get(url) {
      calls.push(url)
      if (url === '/products/41') throw Object.assign(new Error('Product removed'), { status: 404 })
      if (calls.length === 2) throw Object.assign(new Error('Catalog unavailable'), { status: 503 })
      return rawProduct
    }
  })
  const page = app.mount(app.load('pages/wishlist.vue').default)
  t.after(page.unmount)
  await flush()
  assert.match(text(page.root), /Piece no longer available/)
  assert.match(text(page.root), /Older style/)
  assert.match(text(page.root), /Some saved pieces could not be loaded/)

  button(page.root, 'Retry').props.onClick()
  await flush()
  assert.deepEqual(calls, ['/products/41', '/products/42', '/products/42'])
  assert.match(text(page.root), /Lace set/)
  assert.doesNotMatch(text(page.root), /Some saved pieces could not be loaded/)
})

test('downloads show the unavailable state and working navigation without requesting entitlements', t => {
  const calls = []
  const app = testApp({}, new Proxy({}, { get: (_, key) => () => calls.push(key) }))
  const page = app.mount(app.load('pages/account/downloads.vue').default)
  t.after(page.unmount)
  assert.match(text(page.root), /Digital downloads are not available yet/)
  assert.ok(find(page.root, node => node.props.href === '/account/orders'))
  assert.ok(find(page.root, node => node.props.href === '/account/support-tickets'))
  assert.deepEqual(calls, [])
})

test('password changes use the verified form-encoded endpoint and unwrap its result', async () => {
  const calls = []
  const result = { password_changed: true, sessions_revoked: true }
  const app = testApp({}, {
    postRaw: async url => calls.push(url),
    async post(url, body, options) {
      calls.push([url, body.toString(), options.payloadMode, options.headers['Content-Type']])
      return result
    }
  })
  const api = app.load('composables/useCustomerAuthApi.ts').useCustomerAuthApi()
  await api.sendPasswordChangeCode()
  assert.equal(await api.changePassword('old + pass', 'secure & fresh', ' 000123 '), result)
  assert.deepEqual(calls, [
    '/auth/password-code',
    ['/auth/change-password', 'current_password=old+%2B+pass&new_password=secure+%26+fresh&verification_code=000123',
      'json', 'application/x-www-form-urlencoded']
  ])
})

function localeCatalog(locale, name) {
  const filename = path.resolve(appDirectory, '../i18n/locales', locale, name + '.ts')
  const source = readFileSync(filename, 'utf8').replace('export default ', '')
  return vm.runInNewContext(source, { defineI18nLocale: load => load() })
}

test('login and password security render the selected language and validate before sending', async context => {
  const language = vue.ref('zh-CN')
  const catalogs = Object.fromEntries(['zh-CN', 'en-US', 'ru-RU'].map(locale => [
    locale, { ...localeCatalog(locale, 'auth'), ...localeCatalog(locale, 'account') }
  ]))
  const translate = key => {
    const message = key.split('.').reduce((value, field) => value?.[field], catalogs[language.value])
    assert.equal(typeof message, 'string', key)
    return message
  }
  const app = testApp(null, {}, {
    useRoute: () => ({ query: {} }), useRouter: () => ({}), useCustomerAuthApi: () => ({}),
    useCustomerSession: () => ({ isAuthenticated: vue.ref(true) }),
    useStorefrontI18n: () => ({ t: translate })
  })
  const login = app.mount(app.load('pages/login.vue').default)
  const security = app.mount(app.load('pages/account/security.vue').default)
  context.after(login.unmount)
  context.after(security.unmount)
  for (const locale of Object.keys(catalogs)) {
    language.value = locale
    await vue.nextTick()
    assert.ok(text(login.root).includes(translate('auth.login.identifier')))
    assert.ok(text(login.root).includes(translate('auth.login.alreadySignedIn')))
    assert.ok(text(security.root).includes(translate('auth.security.instructions')))
    for (const [view, key] of [[login, 'auth.login.required'], [security, 'auth.passwordReset.passwordLength']]) {
      await find(view.root, node => node.tag === 'form').props.onSubmit({ preventDefault() {} })
      await vue.nextTick()
      assert.equal(text(find(view.root, node => node.props.role === 'alert')), translate(key))
    }
  }
})

test('cart translation keys resolve in every selectable language', () => {
  const source = readFileSync(path.join(appDirectory, 'pages/cart.vue'), 'utf8')
  for (const locale of ['zh-CN', 'en-US', 'ru-RU']) {
    const messages = { ...localeCatalog(locale, 'common'), ...localeCatalog(locale, 'commerce') }
    for (const [, key] of source.matchAll(/\bt\('([\w.]+)'/g)) {
      assert.equal(typeof key.split('.').reduce((value, field) => value?.[field], messages), 'string', locale + ' ' + key)
    }
  }
})

test('opening the profile preserves the current language and retries an unsuccessful load', async context => {
  const current = vue.ref('zh-CN')
  let fail = true
  const app = testApp(null, {
    async get(url) {
      if (url.endsWith('/delivery-addresses')) return { list: [] }
      if (fail) throw new Error('Profile temporarily unavailable')
      return { username: 'qa', first_name: '', last_name: '', email_verified: true, locale: 'en-US', currency: 'USD' }
    }
  }, {
    computed: vue.computed, watch: vue.watch, useCustomerAuthApi: () => ({}),
    useCustomerSession: () => ({ requireSignIn: async () => 4, userId: vue.ref(4) }),
    useI18n: () => ({
      locale: current, te: () => true, t: key => key,
      setLocale: value => { current.value = value }
    })
  })
  const view = app.mount(app.load('pages/account/profile.vue').default)
  context.after(view.unmount)
  await flush()
  assert.match(text(view.root), /Profile temporarily unavailable/)
  assert.doesNotMatch(text(view.root), /No saved addresses/)
  assert.equal(find(view.root, node => node.tag === 'form'), undefined)
  fail = false
  await button(view.root, 'Refresh').props.onClick()
  await flush()
  assert.ok(find(view.root, node => node.tag === 'form'))
  assert.equal(current.value, 'zh-CN')
})

test('published content, unavailable services and contact routes use supported storefront entry points', () => {
  const readPage = name => readFileSync(path.join(appDirectory, 'pages', name + '.vue'), 'utf8')
  for (const name of ['about', 'careers', 'stores', 'size-guide', 'journal/index', 'journal/[slug]', 'gift-cards',
    'loyalty', 'newsletter', 'status', 'returns-exchange']) {
    const page = readPage(name)
    const section = page.match(/<StorefrontAvailability section="(\w+)"/)?.[1]
    assert.ok(section, name)
    for (const locale of ['zh-CN', 'en-US', 'ru-RU']) {
      const copy = localeCatalog(locale, 'storefront').storeAvailability[section]
      assert.ok(copy?.title && copy.description, name + ' ' + locale)
    }
    assert.doesNotMatch(page, /useHttp|useFetch|\$fetch|useAsyncData/, name)
  }
  assert.match(readPage('privacy-policy'), /LegalDocumentPage document="privacy"/)
  assert.match(readPage('terms-of-service'), /LegalDocumentPage document="terms"/)
  assert.match(readPage('contact-us'), /mailto:/)
  assert.doesNotMatch(readPage('contact-us'), /support\/inquiries/)
  assert.doesNotMatch(readPage('accessibility'), /accessibility\/statement/)
  assert.doesNotMatch(readPage('lookbook'), /lookbook\/groups/)
  assert.match(readPage('lookbook'), /useHomeRecommendationApi/)
  assert.match(readPage('shipping-returns'), /shippingCountryPolicy/)
  assert.doesNotMatch(readPage('faqs'), /content\/faqs/)
})
