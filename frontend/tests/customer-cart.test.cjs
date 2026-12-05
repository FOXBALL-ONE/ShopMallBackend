const assert = require('node:assert/strict')
const fs = require('node:fs')
const path = require('node:path')
const vm = require('node:vm')
const { test } = require('node:test')
const ts = require('typescript')
const vue = require('vue')

const app = path.resolve(__dirname, '../app')
const backApp = path.resolve(__dirname, '../../back/app')
const cartItemUpdatedAt = '2026-11-29T10:20:30.123456'

function execute(file, globals = {}, imports = {}, probe = '', asyncSetup = false) {
  let source = fs.readFileSync(path.resolve(app, file), 'utf8')
  if (file.endsWith('.vue')) source = source.match(/<script setup lang="ts">([\s\S]*?)<\/script>/)[1]
  source = source.replaceAll('import.meta.server', 'false').replaceAll('import.meta.client', 'true')
  const module = { exports: {} }
  const compiled = ts.transpileModule(source + probe, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  }).outputText
  const evaluation = vm.runInNewContext(asyncSetup ? `(async () => { ${compiled} })()` : compiled, {
    module, exports: module.exports,
    require: id => imports[id] ?? (id === 'vue'
      ? { ...vue, onMounted() {}, onBeforeUnmount() {} }
      : require(id)),
    ...globals,
  })
  return asyncSetup ? evaluation.then(() => module.exports) : module.exports
}

function deferred() {
  let resolve, reject
  const promise = new Promise((done, fail) => { resolve = done; reject = fail })
  return { promise, resolve, reject }
}

function cartData(owner, ids) {
  return {
    customer_id: owner, total_quantity: ids.length, subtotal: ids.length * 10,
    items: ids.map(id => ({
      id, variant_id: id, product_id: id, sku: `SKU-${id}`, name: `Product ${id}`,
      color: 'BLACK', size: 'M', quantity: 1, stock: 5, product_status: 'ACTIVE',
      purchasable: true, line_total: 10, unit_price: 10, updated_at: cartItemUpdatedAt,
    })),
  }
}

const display = execute('utils/customer-display.ts')
const customerPayment = execute('utils/customer-payment.ts', { URL })
const customerOrder = execute('utils/customer-order.ts', {}, {
  './customer-display.ts': display,
  './customer-payment.ts': customerPayment,
})
const accountApi = execute('composables/useCustomerAccountApi.ts')
const shippingPolicy = {
  country_code: 'US', currency: 'USD', method: 'standard', fee: 6,
  free_shipping_threshold: 79, min_business_days: 3, max_business_days: 5,
}
const shippingPolicyImports = {
  useShippingPolicy: () => ({
    status: vue.ref('configured'),
    isDestinationEligible: () => true,
    policyForDestination: () => shippingPolicy,
  }),
  shippingFeeForSubtotal: (policy, subtotal) => policy
    ? (Number(subtotal) >= policy.free_shipping_threshold ? 0 : policy.fee)
    : null,
}

function orderError(status, message, { error, retryAfter, transportFailure } = {}) {
  return Object.assign(new Error(message), {
    statusCode: status,
    data: { status, message, data: error ? { error } : {}, retry_after: retryAfter, transport_failure: transportFailure },
  })
}

function quoteFor(input, quoteId = `quote-${input.currency}`) {
  const unitPrice = input.currency === 'CNY' ? 70 : 10
  const total = input.quantities.reduce((sum, quantity) => sum + quantity * unitPrice, 0)
  return {
    quote_id: quoteId,
    currency: input.currency,
    payment_provider: input.currency === 'CNY' ? 'alipay' : 'stripe',
    items_subtotal: total,
    shipping_fee: 0,
    tax_amount: 0,
    discount_amount: 0,
    total_amount: total,
    expires_at: new Date(Date.now() + 300_000).toISOString().slice(0, -1),
    available_options: [
      { currency: 'USD', payment_provider: 'stripe' },
      { currency: 'CNY', payment_provider: 'alipay' },
    ],
    items: input.variant_ids.map((variantId, index) => ({
      variant_id: variantId, quantity: input.quantities[index], unit_price: unitPrice, line_total: input.quantities[index] * unitPrice,
      sku: `SKU-${variantId}`, color: 'BLACK', size: 'M', variant_attributes: [],
    })),
  }
}

function harness(api, mobile = false, appDirectory = app) {
  const executeStorefront = (file, ...args) => execute(path.resolve(appDirectory, file), ...args)
  api = { quoteOrder: async input => quoteFor(input), ...api }
  const states = new Map()
  const nuxt = {}
  const session = {
    userId: vue.ref(1), isAuthenticated: vue.ref(true), accessToken: vue.ref('session-a'),
    requireSignIn: async () => session.userId.value,
  }
  const i18n = {
    t: (key, params) => key === 'shippingPolicy.businessDays' ? `${key}:${params.days}` : key,
    formatMoney: String,
  }
  const globals = {
    Date,
    useCustomerAccountApi: () => api,
    useCustomerSession: () => sessionForCart,
    useNuxtApp: () => nuxt,
    useStorefrontI18n: () => i18n,
    useStorefrontRegion: () => ({
      countryCode: vue.ref('US'),
      shippingCountryPolicy: vue.ref(shippingPolicy),
      shippingDestinationState: vue.ref('eligible'),
    }),
    useState: (key, init) => {
      if (!states.has(key)) states.set(key, vue.ref(init()))
      return states.get(key)
    },
  }
  let sessionForCart = session
  const storage = new Map()
  const checkoutSession = executeStorefront('composables/useOrderCheckoutSession.ts', {
    ...globals,
    sessionStorage: {
      getItem: key => storage.get(key) ?? null,
      setItem: (key, value) => storage.set(key, value),
      removeItem: key => storage.delete(key),
    },
  }).useOrderCheckoutSession()
  globals.useOrderCheckoutSession = () => checkoutSession
  const factory = executeStorefront('composables/useCustomerCart.ts', globals, {
    '~/utils/customer-display': display,
  })
  const cart = factory.useCustomerCart()
  const notices = []
  const redirects = []
  const navigations = []
  const sameTabRedirects = []
  const openedTabs = []
  const paymentTabs = []
  const browserWindow = {
    popupBlocked: false,
    location: { assign: target => sameTabRedirects.push(target) },
    open(url, target) {
      openedTabs.push([url, target])
      if (this.popupBlocked) return null
      const tab = { closed: false, close() { this.closed = true }, location: { replace: target => redirects.push(target) } }
      paymentTabs.push(tab)
      return tab
    },
  }
  const browserPayment = execute('utils/customer-payment.ts', { URL, window: browserWindow })
  return {
    cart, session, notices, redirects, navigations, openedTabs, browserWindow, paymentTabs, sameTabRedirects,
    checkoutSession, storage,
    setCheckoutContext: checkoutSession.write,
    anotherCart(otherSession = session) {
      sessionForCart = otherSession
      try {
        return factory.useCustomerCart()
      } finally {
        sessionForCart = session
      }
    },
    quantityAction(file) {
      return execute(file, {
        ...globals,
        useCustomerCart: () => factory.useCustomerCart(),
        definePageMeta() {}, useHead() {}, defineEmits: () => () => {},
        useToast: () => ({ add: notice => notices.push(notice) }),
      }, {
        '~/composables/useCustomerAccountApi': {
          useCustomerAccountApi: () => api,
          customerRequestMessage: (error, fallback) => error.message || fallback,
        },
        '~/utils/customer-display': display,
        '~/composables/useShippingPolicy': shippingPolicyImports,
      }, '\nexport { updateQuantity };').updateQuantity
    },
    backCartPage(navigateTo) {
      return executeStorefront('pages/cart.vue', {
        ...globals, definePageMeta() {}, useHead() {}, navigateTo,
        useCustomerCart: () => factory.useCustomerCart(),
        useToast: () => ({ add: notice => notices.push(notice) }),
      }, {
        '~/composables/useCustomerAccountApi': { ...accountApi, useCustomerAccountApi: () => api },
        '~/composables/useStorefrontI18n': { useStorefrontI18n: () => i18n },
        '~/utils/customer-display': display,
      }, '\nexport { beginCheckout, changeQuantity, commitQuantity, maxQuantity };')
    },
    paymentResult(orderNo, { query = {}, ...pageGlobals } = {}) {
      return executeStorefront('pages/orders/[orderNo]/payment/result.vue', {
        ...globals, definePageMeta() {}, useHead() {},
        useRoute: () => ({ params: { orderNo }, query }),
        ...pageGlobals,
      }, {
        '~/composables/useCustomerAccountApi': { ...accountApi, useCustomerAccountApi: () => api },
        '~/utils/customer-display': display,
        '~/utils/customer-payment': customerPayment,
      }, '\nexport { loadResult, state, isPolling, message };')
    },
    checkout(orderNo, file = 'pages/checkout/index.vue') {
      const checkoutGlobals = {
        ...globals,
        useCustomerCart: () => factory.useCustomerCart(),
        definePageMeta() {}, useHead() {},
        useRoute: () => ({ query: { order: orderNo } }),
        useOrderCheckoutSession: () => checkoutSession,
        useToast: () => ({ add: notice => notices.push(notice) }),
        navigateTo: async target => { navigations.push(target) },
        window: browserWindow,
        URL,
      }
      const imports = {
        '~/composables/useCustomerAccountApi': {
          ...accountApi,
          useCustomerAccountApi: () => api,
        },
        '~/utils/customer-display': display,
        '~/utils/customer-payment': { ...browserPayment, isMobilePaymentDevice: () => mobile },
      }
      const { useCustomerCheckout } = executeStorefront('composables/useCustomerCheckout.ts', checkoutGlobals, imports)
      return executeStorefront(file, { ...checkoutGlobals, useCustomerCheckout }, imports, '\nexport { checkout as probe };').probe
    },
    async product(file, stock) {
      const product = { id: 1, name: 'Product', variants: [{ id: 11, sku: 'SKU-11', color: 'BLACK', size: null, warehouse_volume: stock, attributes: [] }] }
      const page = await executeStorefront(file, {
        ...globals,
        useRoute: () => ({ params: { id: '1' }, fullPath: '/product/1' }),
        useRouter: () => ({}),
        useHttp: () => ({}),
        useCatalogApi: () => ({}),
        useCustomerCart: () => factory.useCustomerCart(),
        useAsyncData: key => {
          const data = /definitions/.test(key()) ? [] : /reviews|related/.test(key()) ? { list: [] } : product
          return { data: vue.ref(data), status: vue.ref('success'), error: vue.ref(null) }
        },
        useToast: () => ({ add: notice => notices.push(notice) }),
        useHead() {},
        setTimeout: () => 0,
      }, {
        '~/composables/useCustomerAccountApi': accountApi,
        '~/composables/useProductReviews': {
          useProductReviews: () => ({ reviews: vue.ref([]), reviewsStatus: vue.ref('success') }),
        },
        '~/utils/catalog-images': executeStorefront('utils/catalog-images.ts'),
        '~/utils/catalog-variants': executeStorefront('utils/catalog-variants.ts'),
      }, '\nexport const probe = { selectOption, quantity, maximumQuantity, canAddToCart, addButtonLabel, addToCart, addError };', true)
      return page.probe
    },
    cancelled(orderNo, file = 'pages/orders/[orderNo]/payment/cancelled.vue') {
      return executeStorefront(file, {
        ...globals, definePageMeta() {}, useHead() {},
        useRoute: () => ({ params: { orderNo } }),
      }, {
        '~/composables/useCustomerAccountApi': { ...accountApi, useCustomerAccountApi: () => api },
        '~/utils/customer-display': display,
        '~/utils/customer-payment': customerPayment,
      }, '\nexport const probe = { loadPayment, paymentWindowOpen, checkoutTarget };').probe
    },
    logistics(orderNo) {
      const route = vue.reactive({ query: { order_no: orderNo } })
      const scope = vue.effectScope()
      const page = scope.run(() => execute('pages/account/logistics.vue', {
        ...globals,
        crypto: globalThis.crypto,
        definePageMeta() {}, useHead() {},
        useRoute: () => route,
        useRouter: () => ({}),
      }, {
        '~/composables/useCustomerAccountApi': { ...accountApi, useCustomerAccountApi: () => api },
        '~/utils/customer-display': display,
        '~/utils/customer-order': customerOrder,
      }, '\nexport const probe = { loadLogistics, selectShipment, selectedShipment, confirmShipmentDelivery, shipments };').probe)
      return { ...page, route, stop: () => scope.stop() }
    },
    orderDetail(orderNo) {
      const route = vue.reactive({ params: { orderNo } })
      const scope = vue.effectScope()
      const page = scope.run(() => executeStorefront('pages/orders/[orderNo]/index.vue', {
        ...globals,
        definePageMeta() {}, useHead() {},
        useRoute: () => route,
        useOrderCheckoutSession: () => checkoutSession,
        useToast: () => ({ add: notice => notices.push(notice) }),
        navigateTo: async () => {},
      }, {
        '~/composables/useCustomerAccountApi': { ...accountApi, useCustomerAccountApi: () => api },
        '~/composables/useStorefrontI18n': { useStorefrontI18n: () => i18n },
        '~/utils/customer-display': display,
        '~/utils/customer-order': customerOrder,
        '~/utils/customer-payment': { ...browserPayment, isMobilePaymentDevice: () => mobile },
      }, '\nexport const probe = { loadOrder, order, shipments, openPaymentCheckout };').probe)
      return { ...page, route, stop: () => scope.stop() }
    },
  }
}

const tick = () => new Promise(resolve => setImmediate(resolve))
const defaultAddresses = async () => ({ list: [{ id: 'address', is_default: true }] })
const payableOrder = orderNo => ({
  order_no: orderNo, status: 'PENDING_PAYMENT', payment_status: 'PENDING_PAYMENT',
  currency: 'USD', payment_provider: 'stripe', items: [],
  expires_at: new Date(Date.now() + 300_000).toISOString(),
})

for (const [name, storefront] of [['frontend', app], ['back', backApp]]) {
  test(`${name}: stale quote refreshes both snapshots and awaits a new confirmation`, async () => {
    const refreshedCart = deferred()
    const refreshedAddresses = deferred()
    const requests = []
    const submissions = []
    let stale = false
    let keys = 0
    const h = harness({
      getCart: async () => {
        requests.push('cart')
        return stale ? refreshedCart.promise : cartData(1, [11])
      },
      getAddresses: async () => {
        requests.push('addresses')
        return stale ? refreshedAddresses.promise : { list: [{ id: 'address', address1: 'Old street', is_default: true }] }
      },
      quoteOrder: async input => quoteFor(input, stale ? 'refreshed' : 'original'),
      issueOrderIdempotencyKey: async () => ({ idempotency_key: `key-${++keys}` }),
      placeOrder: async (input, key) => {
        submissions.push([input.address_id, input.quote_id, key])
        if (submissions.length === 1) {
          stale = true
          throw orderError(409, 'Quote changed', { error: 'CHECKOUT_QUOTE_INVALID' })
        }
        throw orderError(400, 'Captured new confirmation')
      },
    }, false, storefront)
    const checkout = h.checkout()
    await checkout.loadCheckout()
    await tick()
    const placing = checkout.openPaymentCheckout()
    await tick()
    assert.equal(requests.filter(request => request === 'cart').length, 2)
    assert.equal(requests.filter(request => request === 'addresses').length, 2)
    assert.equal(checkout.canPay.value, false)
    const updatedCart = cartData(1, [11])
    updatedCart.items[0].name = 'Updated product'
    refreshedAddresses.resolve({ list: [{ id: 'address', address1: 'New street', is_default: true }] })
    await tick()
    assert.equal(checkout.currentQuote.value, null)
    assert.equal(checkout.canPay.value, false)
    refreshedCart.resolve(updatedCart)
    await placing
    await tick()
    assert.equal(checkout.addresses.value[0].address1, 'New street')
    assert.equal(checkout.lines.value[0].name, 'Updated product')
    assert.equal(checkout.quoteNeedsReview.value, true)
    assert.equal(checkout.currentQuote.value.quote_id, 'refreshed')
    assert.deepEqual(submissions, [['address', 'original', 'key-1']])
    await checkout.openPaymentCheckout()
    assert.deepEqual(submissions, [['address', 'original', 'key-1'], ['address', 'refreshed', 'key-2']])
  })

  test(`${name}: failed address refresh stays blocked and a deleted address requires a new selection`, async () => {
    const quoteAddresses = []
    let addressReads = 0
    let submits = 0
    const h = harness({
      getCart: async () => cartData(1, [11]),
      getAddresses: async () => {
        if (++addressReads === 1) return defaultAddresses()
        if (addressReads === 2) throw new Error('Address book unavailable')
        return { list: [{ id: 'alternate', is_default: true }] }
      },
      quoteOrder: async input => {
        quoteAddresses.push(input.address_id)
        return quoteFor(input)
      },
      issueOrderIdempotencyKey: async () => ({ idempotency_key: 'key' }),
      placeOrder: async () => {
        submits += 1
        throw orderError(409, 'Quote changed', { error: 'CHECKOUT_QUOTE_INVALID' })
      },
    }, false, storefront)
    const checkout = h.checkout()
    await checkout.loadCheckout()
    await tick()
    await checkout.openPaymentCheckout()
    assert.equal(checkout.requestError.value, 'Address book unavailable')
    assert.equal(checkout.cartRefreshRequired.value, true)
    await checkout.openPaymentCheckout()
    assert.equal(submits, 1)
    await checkout.refreshCartForQuote()
    await tick()
    assert.equal(checkout.removedAddress.value, true)
    assert.equal(checkout.selectedAddressId.value, '')
    assert.equal(checkout.canPay.value, false)
    assert.deepEqual(quoteAddresses, ['address'])
    checkout.selectedAddressId.value = 'alternate'
    await tick()
    assert.equal(checkout.canPay.value, true)
    assert.deepEqual(quoteAddresses, ['address', 'alternate'])
    assert.equal(submits, 1)
  })

  test(`${name}: old address refresh cannot overwrite a new account's checkout`, async () => {
    const oldAddresses = deferred()
    let addressReads = 0
    const h = harness({
      getCart: async () => cartData(h.session.userId.value, [11]),
      getAddresses: async () => {
        if (++addressReads === 2) return oldAddresses.promise
        return { list: [{ id: `address-${h.session.userId.value}`, is_default: true }] }
      },
      issueOrderIdempotencyKey: async () => ({ idempotency_key: 'key' }),
      placeOrder: async () => { throw orderError(409, 'Quote changed', { error: 'CHECKOUT_QUOTE_INVALID' }) },
    }, false, storefront)
    const checkout = h.checkout()
    await checkout.loadCheckout()
    await tick()
    const placing = checkout.openPaymentCheckout()
    await tick()
    assert.equal(checkout.isRefreshingCart.value, true)
    h.session.userId.value = 2
    await tick()
    assert.equal(checkout.selectedAddressId.value, 'address-2')
    oldAddresses.resolve({ list: [{ id: 'late-address-1', is_default: true }] })
    await placing
    assert.equal(checkout.addresses.value[0].id, 'address-2')
    assert.equal(checkout.selectedAddressId.value, 'address-2')
    assert.equal(checkout.canPay.value, true)
  })

  test(`${name}: blocked popup creates one order and retries payment in the current tab`, async () => {
    const placing = deferred()
    const order = payableOrder('created-order')
    const target = 'https://checkout.stripe.com/c/pay/created-order'
    let placeCalls = 0
    let issued = 0
    const launches = []
    const h = harness({
      getCart: async () => cartData(1, [11]),
      getAddresses: defaultAddresses,
      issueOrderIdempotencyKey: async () => ({ idempotency_key: `key-${++issued}` }),
      placeOrder: async () => { placeCalls += 1; return placing.promise },
      getOrderPayment: async () => ({ ...order }),
      openOrderCheckout: async orderNo => {
        launches.push(orderNo)
        if (launches.length === 1) throw orderError(409, 'Cashier temporarily unavailable')
        return { ...order, checkout_url: target }
      },
      removeCartItem: async () => cartData(1, []),
    }, false, storefront)
    h.browserWindow.popupBlocked = true
    const checkout = h.checkout()
    await checkout.loadCheckout()
    await tick()
    const opening = checkout.openPaymentCheckout()
    await checkout.openPaymentCheckout()
    assert.equal(issued, 1)
    placing.resolve({ ...order })
    await opening
    assert.equal(checkout.pendingOrder.value.order_no, order.order_no)
    assert.equal(h.checkoutSession.read().orderNo, order.order_no)
    assert.deepEqual(h.sameTabRedirects, [])
    await checkout.openPaymentCheckout()
    assert.deepEqual(h.sameTabRedirects, [target])
    assert.deepEqual(launches, [order.order_no, order.order_no])
    assert.equal(placeCalls, 1)
    assert.equal(issued, 1)
  })

  test(`${name}: pending order detail preserves its cashier tab and supports popup blocking`, async () => {
    const order = payableOrder('existing-order')
    const target = 'https://checkout.stripe.com/c/pay/existing-order'
    const h = harness({
      getOrder: async () => ({ ...order }),
      getOrderPayment: async () => ({ ...order }),
      openOrderCheckout: async orderNo => ({ ...order, order_no: orderNo, checkout_url: target }),
    }, false, storefront)
    const page = h.orderDetail(order.order_no)
    await page.loadOrder()
    await page.openPaymentCheckout()
    assert.deepEqual(h.redirects, [target])
    assert.equal(h.paymentTabs[0].closed, false)
    h.browserWindow.popupBlocked = true
    await page.openPaymentCheckout()
    assert.deepEqual(h.sameTabRedirects, [target])
    assert.equal(h.paymentTabs[0].closed, false)
    page.stop()
  })

  test(`${name}: an out-of-range USD quote still exposes a valid CNY option for customer selection`, async () => {
    const requests = []
    let submits = 0
    const alipay = { currency: 'CNY', payment_provider: 'alipay' }
    const h = harness({
      getCart: async () => cartData(1, [11]),
      getAddresses: defaultAddresses,
      quoteOrder: async input => {
        requests.push(input.currency)
        if (input.currency === 'USD') throw orderError(409, 'USD 结账金额超出允许范围')
        return { ...quoteFor(input, `cny-${requests.length}`), available_options: [alipay] }
      },
      issueOrderIdempotencyKey: async () => ({ idempotency_key: 'cny-key' }),
      placeOrder: async input => {
        submits += 1
        assert.equal(input.currency, 'CNY')
        assert.equal(input.quote_id, 'cny-3')
        throw orderError(400, 'Captured CNY confirmation')
      },
    }, false, storefront)
    const checkout = h.checkout()
    await checkout.loadCheckout()
    await tick()
    assert.deepEqual(requests, ['USD', 'CNY'])
    assert.equal(checkout.optionAvailable(alipay), true)
    assert.equal(checkout.selectedCurrency.value, 'USD')
    assert.equal(checkout.canPay.value, false)
    assert.equal(checkout.currentQuote.value, null)
    checkout.selectedCurrency.value = 'CNY'
    await tick()
    assert.equal(checkout.currentQuote.value.quote_id, 'cny-3')
    assert.equal(checkout.canPay.value, true)
    assert.equal(submits, 0)
    await checkout.openPaymentCheckout()
    assert.equal(submits, 1)
  })

  test(`${name}: confirmed paid checkout storage does not displace a fresh same-tab cart`, async () => {
    const previousOrder = { ...payableOrder('old-order'), status: 'PAID', payment_status: 'PAID' }
    const h = harness({
      getCart: async () => cartData(1, [22]),
      getAddresses: defaultAddresses,
      getOrder: async () => ({ ...previousOrder }),
    }, false, storefront)
    h.setCheckoutContext({ customerId: 1, idempotencyKey: 'old-key', orderNo: previousOrder.order_no, startedAt: new Date().toISOString() })
    const checkout = h.checkout()
    await checkout.loadCheckout()
    await tick()
    assert.equal(h.checkoutSession.read(), null)
    assert.equal(checkout.pendingOrder.value, null)
    assert.equal(checkout.currentQuote.value.items[0].variant_id, 22)
    assert.equal(checkout.canPay.value, true)
    assert.deepEqual(h.navigations, [])

    const resume = h.checkout(previousOrder.order_no)
    await resume.loadCheckout()
    assert.deepEqual(h.navigations, ['/orders/old-order/payment/result'])
  })
}

test('back cart navigation leaves checkout able to quote, create and pay for the selected items', async () => {
  const order = payableOrder('cart-entry-order')
  const navigations = []
  const submissions = []
  const h = harness({
    getCart: async () => cartData(1, [11]),
    getAddresses: defaultAddresses,
    issueOrderIdempotencyKey: async () => ({ idempotency_key: 'cart-entry-key' }),
    placeOrder: async (input, key) => {
      submissions.push([Array.from(input.variant_ids), Array.from(input.quantities), key])
      return { ...order }
    },
    getOrderPayment: async () => ({ ...order }),
    openOrderCheckout: async () => ({ ...order, checkout_url: 'https://checkout.stripe.com/c/pay/cart-entry-order' }),
    removeCartItem: async () => cartData(1, []),
  }, false, backApp)
  await h.cart.refresh(true)
  const cartPage = h.backCartPage(async url => { navigations.push(url) })
  await cartPage.beginCheckout()
  assert.deepEqual(navigations, ['/checkout'])
  assert.equal(h.cart.isBusy.value, false)

  const checkout = h.checkout()
  await checkout.loadCheckout()
  await tick()
  assert.ok(checkout.currentQuote.value)
  assert.equal(checkout.canPay.value, true)
  await checkout.openPaymentCheckout()
  assert.deepEqual(submissions, [[[11], [1], 'cart-entry-key']])
  assert.deepEqual(h.redirects, ['https://checkout.stripe.com/c/pay/cart-entry-order'])
  assert.equal(h.cart.isBusy.value, false)
})

test('back cart navigation can be retried after failure without leaving the cart locked', async () => {
  const h = harness({ getCart: async () => cartData(1, [11]) }, false, backApp)
  await h.cart.refresh(true)
  const navigations = []
  const cartPage = h.backCartPage(async url => {
    navigations.push(url)
    if (navigations.length === 1) throw new Error('Navigation failed')
  })
  await cartPage.beginCheckout()
  assert.equal(h.cart.isBusy.value, false)
  assert.equal(h.cart.canCheckout.value, true)
  assert.deepEqual(h.notices.map(({ title, description, color }) => [title, description, color]), [
    ['checkoutPage.errors.temporarilyUnavailable', 'checkoutPage.errors.prepare', 'error'],
  ])
  await cartPage.beginCheckout()
  assert.deepEqual(navigations, ['/checkout', '/checkout'])
})

test('back cart input saves an absolute quantity after the update succeeds and restores rejected edits', async () => {
  const server = cartData(1, [11])
  server.items[0].stock = 20
  const firstUpdate = deferred()
  const writes = []
  const h = harness({
    getCart: async () => structuredClone(server),
    updateCartItem: async (id, quantity) => {
      writes.push([id, quantity])
      if (quantity === 4) await firstUpdate.promise
      if (quantity === 5) throw new Error('Could not save quantity')
      server.items[0].quantity = quantity
      server.items[0].line_total = quantity * 10
      server.total_quantity = quantity
      server.subtotal = quantity * 10
      return structuredClone(server)
    },
  }, false, backApp)
  await h.cart.refresh(true)
  const page = h.backCartPage(async () => {})
  const source = fs.readFileSync(path.join(backApp, 'pages/cart.vue'), 'utf8')
  assert.match(source, /<input\s+:value="item\.quantity"[^>]+@change="commitQuantity\(item, \$event\)"/)
  const input = { value: '4', valueAsNumber: 4 }
  const saving = page.commitQuantity(h.cart.items.value[0], { target: input })
  await tick()
  assert.equal(input.value, '1')
  assert.equal(h.cart.items.value[0].quantity, 1)
  assert.equal(h.cart.totalQuantity.value, 1)
  assert.deepEqual(writes, [[11, 4]])
  firstUpdate.resolve()
  await saving
  assert.equal(h.cart.items.value[0].quantity, 4)
  assert.equal(h.cart.totalQuantity.value, 4)

  const rejectedInput = { value: '5', valueAsNumber: 5 }
  await page.commitQuantity(h.cart.items.value[0], { target: rejectedInput })
  assert.equal(rejectedInput.value, '4')
  assert.equal(h.cart.items.value[0].quantity, 4)
  assert.equal(h.notices.at(-1).description, 'Could not save quantity')
  await h.cart.refresh(true)
  assert.equal(h.cart.items.value[0].quantity, 4)
  assert.deepEqual(writes, [[11, 4], [11, 5]])
})

test('back cart input and buttons share stock and 99-unit bounds and reject invalid or unavailable edits', async () => {
  const server = cartData(1, [11])
  const writes = []
  const h = harness({
    getCart: async () => structuredClone(server),
    updateCartItem: async (id, quantity) => {
      writes.push([id, quantity])
      server.items[0].quantity = quantity
      return structuredClone(server)
    },
  }, false, backApp)
  const page = h.backCartPage(async () => {})
  await h.cart.refresh(true)
  assert.equal(page.maxQuantity(h.cart.items.value[0]), 5)
  await page.changeQuantity(h.cart.items.value[0], 25)
  assert.deepEqual(writes, [[11, 5]])

  server.items[0].stock = 120
  server.items[0].quantity = 10
  await h.cart.refresh(true)
  assert.equal(page.maxQuantity(h.cart.items.value[0]), 99)
  await page.changeQuantity(h.cart.items.value[0], 11)
  for (const requested of [NaN, 0, -1, 1.5, 11]) {
    const input = { value: String(requested), valueAsNumber: requested }
    await page.commitQuantity(h.cart.items.value[0], { target: input })
    assert.equal(input.value, '11')
  }
  await page.commitQuantity(h.cart.items.value[0], { target: { value: '100', valueAsNumber: 100 } })
  assert.equal(h.cart.items.value[0].quantity, 99)
  await page.changeQuantity(h.cart.items.value[0], 100)

  server.items[0].variant_status = 'INACTIVE'
  await h.cart.refresh(true)
  await page.commitQuantity(h.cart.items.value[0], { target: { value: '1', valueAsNumber: 1 } })
  assert.deepEqual(writes, [[11, 5], [11, 11], [11, 99]])
})

for (const [name, storefront] of [['frontend', app], ['back', backApp]]) {
  test(`${name} terminal result recovers a missing receipt and removes only unchanged purchased lines`, async () => {
    const server = cartData(1, [11, 22, 33])
    const orderNo = 'receipt-recovery-order'
    const removed = []
    const h = harness({
      getOrder: async () => ({ order_no: orderNo, status: 'PAID', payment_status: 'PAID', items: [] }),
      getCart: async () => structuredClone(server),
      removeCartItem: async (id, quantity, updatedAt) => {
        removed.push([id, quantity, updatedAt])
        server.items = server.items.filter(item => item.id !== id)
        return structuredClone(server)
      },
    }, false, storefront)
    h.setCheckoutContext({
      customerId: 1, idempotencyKey: 'receipt-recovery-key', orderNo,
      startedAt: new Date().toISOString(), cartItems: structuredClone(server.items.slice(0, 2)),
    })
    server.items[1].updated_at = '2026-11-29T10:21:00.000001'
    const result = h.paymentResult(orderNo)
    await result.loadResult()
    assert.equal(result.state.value, 'success')
    assert.equal(h.checkoutSession.read(), null)
    assert.deepEqual(Array.from(h.checkoutSession.readCartCleanups()[0].items, item => item.id), [11, 22])
    await h.cart.refresh(true)
    await h.cart.completeCheckout()
    assert.deepEqual(removed, [[11, 1, cartItemUpdatedAt]])
    assert.deepEqual(Array.from(h.cart.items.value, item => item.id), [22, 33])
    assert.equal(h.checkoutSession.readCartCleanups()[0].items.length, 0)
  })

  test(`${name} terminal result leaves existing partial and completed receipts intact`, async () => {
    const orderNo = 'existing-receipt-order'
    const items = cartData(1, [11, 22]).items
    const h = harness({
      getOrder: async () => ({ order_no: orderNo, status: 'PAID', payment_status: 'PAID', items: [] }),
    }, false, storefront)
    const context = { customerId: 1, idempotencyKey: 'existing-receipt-key', orderNo,
      startedAt: new Date().toISOString(), cartItems: items }
    for (const remaining of [[items[1]], []]) {
      h.setCheckoutContext(context)
      h.checkoutSession.writeCartCleanup(1, orderNo, remaining)
      await h.paymentResult(orderNo).loadResult()
      assert.equal(h.checkoutSession.read(), null)
      assert.deepEqual(Array.from(h.checkoutSession.readCartCleanups()[0].items, item => item.id), remaining.map(item => item.id))
    }
  })

  test(`${name} terminal result retains a snapshot on receipt write failure and recovers on reloading`, async () => {
    const orderNo = 'storage-retry-order'
    const h = harness({
      getOrder: async () => ({ order_no: orderNo, status: 'PAID', payment_status: 'PAID', items: [] }),
    }, false, storefront)
    const cartItems = cartData(1, [11]).items
    h.setCheckoutContext({ customerId: 1, idempotencyKey: 'storage-retry-key', orderNo,
      startedAt: new Date().toISOString(), cartItems })
    const store = h.storage.set.bind(h.storage)
    let rejectReceipt = true
    h.storage.set = (key, value) => {
      if (rejectReceipt && key.startsWith('pelissa_order_cart_cleanup:')) throw new Error('Quota exceeded')
      return store(key, value)
    }
    const result = h.paymentResult(orderNo)
    await result.loadResult()
    assert.equal(result.state.value, 'success')
    assert.equal(h.checkoutSession.read().orderNo, orderNo)
    assert.equal(h.checkoutSession.readCartCleanups().length, 0)
    rejectReceipt = false
    await result.loadResult()
    assert.equal(result.state.value, 'success')
    assert.equal(h.checkoutSession.read(), null)
    assert.equal(h.checkoutSession.readCartCleanups()[0].items[0].updated_at, cartItemUpdatedAt)
  })

  test(`${name} terminal result keeps unrelated orders and a newly signed-in customer's context`, async () => {
    const orderNo = 'old-result-order'
    const response = deferred()
    const h = harness({ getOrder: async () => ({ ...await response.promise }) }, false, storefront)
    h.setCheckoutContext({ customerId: 1, idempotencyKey: 'old-key', orderNo: 'newer-order',
      startedAt: new Date().toISOString(), cartItems: cartData(1, [11]).items })
    const result = h.paymentResult(orderNo)
    const loading = result.loadResult()
    await tick()
    h.session.userId.value = 2
    h.setCheckoutContext({ customerId: 2, idempotencyKey: 'second-key', orderNo,
      startedAt: new Date().toISOString(), cartItems: cartData(2, [22]).items })
    response.resolve({ order_no: orderNo, status: 'PAID', payment_status: 'PAID', items: [] })
    await loading
    assert.equal(h.checkoutSession.read().orderNo, orderNo)
    assert.equal(h.checkoutSession.readCartCleanups().length, 0)

    h.session.userId.value = 1
    await h.paymentResult(orderNo).loadResult()
    assert.equal(h.checkoutSession.read().orderNo, 'newer-order')
    assert.equal(h.checkoutSession.readCartCleanups().length, 0)
  })
}

test('an unavailable cart refresh blocks pricing and payment until the customer retries', async () => {
  let cartUnavailable = false
  let quotes = 0
  const orderKeys = []
  const h = harness({
    getCart: async () => {
      if (cartUnavailable) throw new Error('Cart is unavailable')
      return cartData(1, [11])
    },
    getAddresses: defaultAddresses,
    quoteOrder: async input => quoteFor(input, `quote-${++quotes}`),
    issueOrderIdempotencyKey: async () => ({ idempotency_key: `key-${quotes}` }),
    placeOrder: async (_input, key) => {
      orderKeys.push(key)
      throw orderError(409, 'Quote changed', { error: 'CHECKOUT_QUOTE_INVALID' })
    },
  })
  const page = h.checkout()
  await page.loadCheckout()
  await tick()
  assert.equal(page.canPay.value, true)
  cartUnavailable = true
  await page.openPaymentCheckout()
  page.selectedCurrency.value = 'CNY'
  await tick()
  assert.equal(page.requestError.value, 'Cart is unavailable')
  assert.equal(page.currentQuote.value, null)
  assert.equal(page.canPay.value, false)
  assert.equal(quotes, 1)
  await page.openPaymentCheckout()
  assert.deepEqual(orderKeys, ['key-1'])
  cartUnavailable = false
  await page.refreshCartForQuote()
  await tick()
  assert.equal(page.currentQuote.value.quote_id, 'quote-2')
  assert.equal(page.currentQuote.value.currency, 'CNY')
  assert.equal(page.canPay.value, true)
})

test('new checkout quotes only fresh items and pays while another receipt is blocked', async () => {
  const blockedCleanup = deferred()
  const removed = []
  const additions = []
  const newOrder = payableOrder('new-order')
  const server = cartData(1, [11, 22])
  const h = harness({
    getCart: async () => structuredClone(server), getAddresses: defaultAddresses,
    removeCartItem: async (id, expectedQuantity) => {
      removed.push([id, expectedQuantity])
      if (id === 11) await blockedCleanup.promise
      server.items = server.items.filter(item => item.id !== id)
      return structuredClone(server)
    },
    addCartItem: async (id) => { additions.push(id); return structuredClone(server) },
    issueOrderIdempotencyKey: async () => ({ idempotency_key: 'new-key' }),
    placeOrder: async input => {
      assert.deepEqual(Array.from(input.variant_ids), [22])
      return { ...newOrder }
    },
    getOrderPayment: async () => ({ ...newOrder }),
    openOrderCheckout: async () => ({ ...newOrder, checkout_url: 'https://checkout.stripe.com/c/pay/new' }),
  })
  h.checkoutSession.queueCartCleanup(1, 'old-order', [{ id: 11, variant_id: 11, quantity: 1, updated_at: cartItemUpdatedAt }])
  const page = h.checkout()
  await page.loadCheckout()
  await tick()
  assert.equal(page.canPay.value, true)
  assert.deepEqual(Array.from(page.currentQuote.value.items, item => item.variant_id), [22])
  await assert.rejects(h.cart.addItem(11, 1), /cartPage.orderedItem/)
  assert.deepEqual(additions, [])
  await page.openPaymentCheckout()
  assert.deepEqual(h.redirects, ['https://checkout.stripe.com/c/pay/new'])
  assert.deepEqual(removed, [[11, 1], [22, 1]])
  assert.equal(h.checkoutSession.readCartCleanups().find(entry => entry.orderNo === newOrder.order_no).items.length, 0)
  assert.equal(h.checkoutSession.readCartCleanups().find(entry => entry.orderNo === 'old-order').items.length, 1)
  blockedCleanup.resolve()
  await h.cart.completeCheckout()
  assert.equal(h.cart.items.value.length, 0)
})

test('a late cart read cannot restore an item already removed by receipt cleanup', async () => {
  const beginDelete = deferred()
  const finishDelete = deferred()
  const lateRead = deferred()
  const h = harness({
    getCart: async () => {
      if (readOldSnapshot) {
        readOldSnapshot = false
        return lateRead.promise
      }
      return cartData(1, [11, 22])
    },
    removeCartItem: async () => {
      beginDelete.resolve()
      return finishDelete.promise
    },
  })
  let readOldSnapshot = false
  await h.cart.refresh(true)
  h.checkoutSession.queueCartCleanup(1, 'paid-order', [{ id: 11, variant_id: 11, quantity: 1, updated_at: cartItemUpdatedAt }])
  const cleanup = h.cart.completeCheckout()
  await beginDelete.promise
  readOldSnapshot = true
  const refresh = h.cart.refresh(true)
  await tick()
  finishDelete.resolve(cartData(1, [22]))
  await cleanup
  lateRead.resolve(cartData(1, [11, 22]))
  await refresh
  assert.deepEqual(Array.from(h.cart.items.value, item => item.id), [22])
  assert.deepEqual(Array.from(h.cart.selectedItems.value, item => item.id), [22])
})

test('a saved request replays its original order with a failed cart and address book', async () => {
  const order = payableOrder('replayed-order')
  const submissions = []
  let addressReads = 0
  const input = { variant_ids: [11], quantities: [1], address_id: 'saved-address', currency: 'USD', quote_id: 'saved-quote' }
  const h = harness({
    getCart: async () => { throw new Error('Cart unavailable') },
    getAddresses: async () => { addressReads += 1; throw new Error('Address book unavailable') },
    placeOrder: async (request, key) => { submissions.push([request, key]); return { ...order } },
    getOrderPayment: async () => ({ ...order }),
    openOrderCheckout: async () => ({ ...order, checkout_url: 'https://checkout.stripe.com/c/pay/replayed' }),
  })
  h.setCheckoutContext({
    customerId: 1, orderNo: null, idempotencyKey: 'original-key', startedAt: new Date().toISOString(),
    cartItems: [{ id: 11, variant_id: 11, quantity: 1, updated_at: cartItemUpdatedAt }],
    submission: { input, quote: quoteFor(input, input.quote_id) },
  })
  const page = h.checkout()
  await page.loadCheckout()
  assert.equal(page.canPay.value, true)
  await page.openPaymentCheckout()
  assert.deepEqual(JSON.parse(JSON.stringify(submissions)), [[input, 'original-key']])
  assert.equal(addressReads, 0)
  assert.deepEqual(h.redirects, ['https://checkout.stripe.com/c/pay/replayed'])
  assert.equal(h.checkoutSession.readCartCleanups()[0].items.length, 1)
})

test('a confirmed order 404 clears its old context and allows a fresh checkout', async () => {
  const orderReads = []
  const h = harness({
    getOrder: async orderNo => { orderReads.push(orderNo); throw orderError(404, 'Order not found') },
    getCart: async () => cartData(1, [11]), getAddresses: defaultAddresses,
  })
  h.setCheckoutContext({ customerId: 1, orderNo: 'deleted-order', idempotencyKey: 'old-key', startedAt: new Date().toISOString() })
  const page = h.checkout()
  await page.loadCheckout()
  await tick()
  assert.deepEqual(orderReads, ['deleted-order'])
  assert.equal(h.checkoutSession.read(), null)
  assert.equal(page.pendingOrder.value, null)
  assert.equal(page.canPay.value, true)
})

test('a replayed terminal business rejection clears uncertainty and shows the reason', async () => {
  const submissions = []
  const h = harness({
    getCart: async () => cartData(1, [11]), getAddresses: defaultAddresses,
    issueOrderIdempotencyKey: async () => ({ idempotency_key: 'business-key' }),
    placeOrder: async (_input, key) => {
      submissions.push(key)
      if (submissions.length === 1) throw orderError(503, 'Response lost', { transportFailure: true })
      throw orderError(409, 'Verify your email to order.', { error: 'ORDER_SUBMISSION_REJECTED' })
    },
  })
  const page = h.checkout()
  await page.loadCheckout()
  await tick()
  await page.openPaymentCheckout()
  assert.deepEqual(submissions, ['business-key', 'business-key'])
  assert.equal(page.pendingSubmission.value, null)
  assert.equal(h.checkoutSession.read(), null)
  assert.equal(page.requestError.value, 'Verify your email to order.')
})

test('Stripe cancellation resumes the exact payable order on both storefronts', async () => {
  const order = payableOrder('returned-order')
  const orderReads = []
  const h = harness({
    getOrder: async orderNo => { orderReads.push(orderNo); return { ...order } },
    getOrderPayment: async () => ({ ...order }),
    openOrderCheckout: async () => ({ ...order, checkout_url: 'https://checkout.stripe.com/c/pay/resumed' }),
  })
  const cancelled = h.cancelled(order.order_no)
  await cancelled.loadPayment()
  assert.equal(cancelled.paymentWindowOpen.value, true)
  assert.equal(cancelled.checkoutTarget.value.path, '/checkout')
  h.setCheckoutContext({
    customerId: 1, orderNo: 'unrelated-do-not-touch', idempotencyKey: 'unrelated', startedAt: new Date().toISOString(),
    cartItems: [{ id: 11, variant_id: 11, quantity: 1 }],
  })
  const page = h.checkout(cancelled.checkoutTarget.value.query.order)
  await page.loadCheckout()
  assert.deepEqual(orderReads, ['returned-order'])
  assert.equal(page.pendingOrder.value.order_no, order.order_no)
  assert.equal(page.canPay.value, true)
  await page.openPaymentCheckout()
  assert.deepEqual(h.redirects, ['https://checkout.stripe.com/c/pay/resumed'])
  assert.equal(h.checkoutSession.read().orderNo, 'unrelated-do-not-touch')
  assert.equal(h.checkoutSession.readCartCleanups().length, 0)
  const alternateH = harness({
    getOrder: async orderNo => { orderReads.push(orderNo); return { ...order } },
    getOrderPayment: async () => ({ ...order }),
    openOrderCheckout: async () => ({ ...order, checkout_url: 'https://checkout.stripe.com/c/pay/resumed' }),
  }, false, backApp)
  const alternateReturn = alternateH.cancelled(order.order_no)
  await alternateReturn.loadPayment()
  assert.equal(alternateReturn.paymentWindowOpen.value, true)
  assert.equal(alternateReturn.checkoutTarget.value.path, '/checkout')
  const alternateCheckout = alternateH.checkout(alternateReturn.checkoutTarget.value.query.order)
  await alternateCheckout.loadCheckout()
  assert.equal(alternateCheckout.canPay.value, true)
  await alternateCheckout.openPaymentCheckout()
  assert.deepEqual(alternateH.redirects, ['https://checkout.stripe.com/c/pay/resumed'])
  assert.deepEqual(orderReads, ['returned-order', 'returned-order'])
})

test('product pages show sold out before selection and account for existing SKU quantities', async () => {
  const file = 'pages/product/[id].vue'
  for (const appDirectory of [app, backApp]) {
    const server = cartData(1, [11])
    server.items[0].quantity = 98
    server.items[0].stock = 150
    const additions = []
    const h = harness({
      getCart: async () => structuredClone(server),
      addCartItem: async (id, quantity) => {
        additions.push([id, quantity])
        server.items[0].quantity += quantity
        return structuredClone(server)
      },
    }, false, appDirectory)
    const soldOut = await h.product(file, 0)
    assert.equal(soldOut.addButtonLabel.value, 'productDetail.soldOut')
    assert.equal(soldOut.canAddToCart.value, false)
    await soldOut.addToCart()
    assert.deepEqual(additions, [])

    const inStock = await h.product(file, 150)
    await tick()
    inStock.selectOption('color', '"BLACK"')
    assert.equal(inStock.maximumQuantity.value, 1)
    assert.equal(inStock.canAddToCart.value, true)
    await inStock.addToCart()
    assert.deepEqual(additions, [[11, 1]])
    assert.equal(inStock.maximumQuantity.value, 0)
    assert.equal(inStock.canAddToCart.value, false)

    server.items[0].quantity = 2
    await h.cart.refresh(true)
    const limitedStock = await h.product(file, 3)
    await tick()
    limitedStock.selectOption('color', '"BLACK"')
    assert.equal(limitedStock.maximumQuantity.value, 1)
    server.items[0].quantity = 3
    await limitedStock.addToCart()
    assert.equal(limitedStock.addError.value, 'productDetail.cartQuantityChanged')
    assert.equal(limitedStock.addButtonLabel.value, 'productDetail.cartLimitReached')
    assert.deepEqual(additions, [[11, 1]])
  }
})

test('cart changes from another tab require review before the changed quantity can be ordered', async () => {
  const server = cartData(1, [11])
  const h = harness({ getCart: async () => structuredClone(server), getAddresses: defaultAddresses })
  await h.cart.refresh()
  server.items[0].quantity = 3
  const checkout = h.checkout()
  await checkout.loadCheckout()
  await tick()
  assert.equal(checkout.lines.value[0].quantity, 3)
  assert.equal(checkout.canPay.value, false)
  h.cart.acknowledgeQuantityChanges()
  await tick()
  assert.equal(checkout.canPay.value, true)
})

test('stock invalidated during checkout is refreshed before the customer can quote the remaining items', async () => {
  const server = cartData(1, [11, 22])
  const requests = []
  const h = harness({
    getCart: async () => structuredClone(server), getAddresses: defaultAddresses,
    quoteOrder: async input => {
      requests.push(Array.from(input.variant_ids))
      if (!server.items[0].purchasable && input.variant_ids.includes(11)) throw orderError(409, 'SKU 库存不足: 11')
      return quoteFor(input)
    },
    issueOrderIdempotencyKey: async () => ({ idempotency_key: 'first' }),
    placeOrder: async () => { throw orderError(409, 'Quote changed', { error: 'CHECKOUT_QUOTE_INVALID' }) },
  })
  const checkout = h.checkout()
  await checkout.loadCheckout()
  await tick()
  assert.equal(checkout.canPay.value, true)
  server.items[0].purchasable = false
  server.items[0].stock = 0
  await checkout.openPaymentCheckout()
  await tick()
  assert.deepEqual(Array.from(h.cart.unavailableSelection.value, item => item.id), [11])
  assert.deepEqual(requests, [[11, 22]])
  assert.equal(checkout.canPay.value, false)
  h.cart.acknowledgeUnavailableItems()
  await tick()
  assert.deepEqual(requests, [[11, 22], [22]])
  assert.equal(checkout.canPay.value, true)
})

test('cart cleanup serializes expected quantity and item timestamp while manual removal omits them', async () => {
  const requests = []
  const http = execute('composables/useHttp.ts', {
    Headers, URL,
    useCookie: () => vue.ref(null),
    useToast: () => ({ add() {} }),
    useRouter: () => ({}),
    useRuntimeConfig: () => ({ public: { apiBase: 'https://shop.example.test/api' } }),
    useStorefrontI18n: () => ({ currentLocale: vue.ref('en-US'), t: key => key }),
    watch: vue.watch,
    clearTimeout() {},
  }, {
    ofetch: { createFetch: () => async (url, options) => {
      requests.push({ url, options })
      return { status: 200, data: cartData(1, []) }
    } },
  }).useHttp()
  for (const appDirectory of [app, backApp]) {
    const api = execute(path.join(appDirectory, 'composables/useCustomerAccountApi.ts'), {
      useHttp: () => http,
    }).useCustomerAccountApi()
    await api.removeCartItem(11, 2, cartItemUpdatedAt)
    await api.removeCartItem(22)
    const [cleanup, manual] = requests.splice(0)
    assert.equal(cleanup.url, '/cart/items/11')
    assert.equal(cleanup.options.method, 'DELETE')
    assert.equal(cleanup.options.query.expected_quantity, 2)
    assert.equal(cleanup.options.query.expected_updated_at, cartItemUpdatedAt)
    assert.deepEqual(Object.keys(cleanup.options.query), ['expected_quantity', 'expected_updated_at'])
    assert.equal(cleanup.options.body, undefined)
    assert.equal(manual.url, '/cart/items/22')
    assert.equal(manual.options.query, undefined)
  }
})

for (const appDirectory of [app, backApp]) {
  const storefront = path.basename(path.dirname(appDirectory))

  test(`${storefront}: cart refresh recovers a confirmed checkout after receipt and API failures`, async () => {
    let server = cartData(1, [11])
    let submissions = 0
    let blockReceiptWrite = true
    let blockRemoval = true
    const removals = []
    const order = payableOrder('confirmed-refresh-order')
    const h = harness({
      getCart: async () => structuredClone(server),
      getAddresses: defaultAddresses,
      issueOrderIdempotencyKey: async () => ({ idempotency_key: 'confirmed-refresh-key' }),
      placeOrder: async () => { submissions++; return { ...order } },
      getOrderPayment: async () => ({ ...order }),
      openOrderCheckout: async () => ({ ...order, checkout_url: 'https://checkout.stripe.com/c/pay/confirmed-refresh' }),
      removeCartItem: async (...args) => {
        removals.push(args)
        if (blockRemoval) throw new Error('Temporary cart API failure')
        server = cartData(1, [])
        return structuredClone(server)
      },
    }, false, appDirectory)
    const setStorage = h.storage.set.bind(h.storage)
    h.storage.set = (key, value) => {
      if (blockReceiptWrite && key === 'pelissa_order_cart_cleanup:1') throw new Error('Temporary receipt write failure')
      return setStorage(key, value)
    }
    const checkout = h.checkout()
    await checkout.loadCheckout()
    await tick()
    await checkout.openPaymentCheckout()
    assert.equal(h.checkoutSession.read().orderNo, order.order_no)
    assert.equal(h.redirects.length, 1)

    await h.cart.refresh(true)
    assert.equal(h.checkoutSession.readCartCleanups().length, 0)
    assert.equal(h.cart.pendingCleanupIds.value.has(11), true)
    assert.equal(h.cart.canCheckout.value, false)
    assert.deepEqual(removals, [])

    blockReceiptWrite = false
    await h.cart.refresh(true)
    await tick()
    assert.deepEqual(removals, [[11, 1, cartItemUpdatedAt]])
    assert.equal(h.checkoutSession.readCartCleanups()[0].items.length, 1)
    assert.equal(h.cart.canCheckout.value, false)

    blockRemoval = false
    await h.cart.refresh()
    await tick()
    await h.cart.refresh(true)
    await tick()
    assert.deepEqual(removals, [[11, 1, cartItemUpdatedAt], [11, 1, cartItemUpdatedAt]])
    assert.equal(h.checkoutSession.readCartCleanups()[0].items.length, 0)
    assert.equal(h.cart.items.value.length, 0)
    assert.equal(submissions, 1)
  })

  test(`${storefront}: confirmed snapshot recovery respects account, variant, quantity and timestamp`, async () => {
    let customer = 1
    const server = cartData(1, [11, 22, 33, 44, 55])
    server.items[1].updated_at = '2026-11-29T10:20:31.123456'
    server.items[2].quantity = 2
    server.items[4].variant_id = 56
    const items = [11, 22, 33, 44, 55].map(id => ({
      id, variant_id: id, quantity: 1, updated_at: id === 44 ? undefined : cartItemUpdatedAt,
    }))
    const removals = []
    const h = harness({
      getCart: async () => customer === 1 ? structuredClone(server) : cartData(customer, [11]),
      removeCartItem: async (...args) => {
        removals.push(args)
        server.items = server.items.filter(item => item.id !== args[0])
        return structuredClone(server)
      },
    }, false, appDirectory)
    const confirmed = {
      customerId: 1, idempotencyKey: 'account-confirmed-key', orderNo: 'account-confirmed-order',
      startedAt: cartItemUpdatedAt, cartItems: items,
    }
    h.setCheckoutContext(confirmed)
    customer = 2
    h.session.userId.value = 2
    h.storage.set('pelissa_order_checkout:2', JSON.stringify(confirmed))
    await h.cart.refresh(true)
    assert.equal(h.cart.canCheckout.value, true)
    h.setCheckoutContext({ ...confirmed, customerId: 2, orderNo: null })
    await h.cart.refresh(true)
    assert.equal(h.cart.canCheckout.value, true)
    assert.equal(h.checkoutSession.readCartCleanups().length, 0)
    assert.deepEqual(removals, [])

    customer = 1
    h.session.userId.value = 1
    await h.cart.refresh(true)
    await h.cart.completeCheckout()
    assert.deepEqual(removals, [[11, 1, cartItemUpdatedAt]])
    assert.deepEqual(Array.from(h.cart.items.value, item => item.id), [22, 33, 44, 55])
    assert.equal(h.checkoutSession.readCartCleanups()[0].items.length, 0)
  })

  test(`${storefront}: legacy cleanup receipts preserve edited lines and retire without API calls`, async () => {
    const requests = []
    const server = cartData(1, [11, 22])
    server.items[0].quantity = 2
    const h = harness({
      getCart: async () => { requests.push('GET'); return structuredClone(server) },
      removeCartItem: async (...args) => { requests.push(args); return cartData(1, []) },
    }, false, appDirectory)
    const legacyItems = [
      { id: 11, variant_id: 11, quantity: 2 },
      { id: 22, variant_id: 22, quantity: 1, updated_at: null },
    ]
    h.storage.set('pelissa_order_cart_cleanup:1', JSON.stringify([{ orderNo: 'legacy-order', items: legacyItems }]))
    // The original quantity was 2, but the line was edited to 3 and back to 2 before this app loaded.
    await h.cart.completeCheckout()

    assert.deepEqual(requests, [])
    assert.equal(h.checkoutSession.readCartCleanups()[0].items.length, 0)
    h.checkoutSession.queueCartCleanup(1, 'legacy-order', legacyItems)
    assert.equal(h.checkoutSession.readCartCleanups()[0].items.length, 0)
    await h.cart.refresh(true)
    assert.deepEqual(Array.from(h.cart.selectedItems.value, item => [item.id, item.quantity]), [[11, 2], [22, 1]])
    assert.deepEqual(requests, ['GET'])
  })

  test(`${storefront}: mixed cleanup receipt sends only the lines matching the complete snapshot`, async () => {
    const requests = []
    const server = cartData(1, [11, 22, 33, 44])
    server.items[1].updated_at = '2026-11-29T10:20:31.123456'
    server.items[3].updated_at = null
    const h = harness({
      getCart: async () => structuredClone(server),
      removeCartItem: async (...args) => {
        requests.push(args)
        server.items = server.items.filter(item => item.id !== args[0])
        return structuredClone(server)
      },
    }, false, appDirectory)
    h.checkoutSession.queueCartCleanup(1, 'mixed-order', [
      { id: 11, variant_id: 11, quantity: 1 },
      { id: 22, variant_id: 22, quantity: 1, updated_at: cartItemUpdatedAt },
      { id: 33, variant_id: 33, quantity: 1, updated_at: cartItemUpdatedAt },
      { id: 44, variant_id: 44, quantity: 1, updated_at: cartItemUpdatedAt },
    ])
    await h.cart.refresh(true)
    await h.cart.completeCheckout()

    assert.deepEqual(requests, [[33, 1, cartItemUpdatedAt]])
    assert.deepEqual(Array.from(h.cart.items.value, item => item.id), [11, 22, 44])
    assert.equal(h.checkoutSession.readCartCleanups()[0].items.length, 0)
  })
}

test('server quantity changed by another tab after refresh is preserved by conditional cleanup', async () => {
  const server = cartData(1, [11])
  const requests = []
  const h = harness({
    getCart: async () => structuredClone(server),
    removeCartItem: async (id, expectedQuantity) => {
      requests.push([id, expectedQuantity])
      // Another tab modifies the same persisted cart line after our GET response.
      server.items[0].quantity = 2
      server.items = server.items.filter(item => item.id !== id || (expectedQuantity !== undefined && item.quantity !== expectedQuantity))
      return structuredClone(server)
    },
  })
  h.checkoutSession.queueCartCleanup(1, 'confirmed-order', [{ id: 11, variant_id: 11, quantity: 1, updated_at: cartItemUpdatedAt }])
  await h.cart.refresh(true)
  await h.cart.completeCheckout()
  assert.deepEqual(requests, [[11, 1]])
  assert.equal(h.cart.items.value[0].quantity, 2)
  assert.equal(h.checkoutSession.readCartCleanups().find(entry => entry.orderNo === 'confirmed-order').items.length, 0)
  server.items[0].quantity = 1
  h.checkoutSession.queueCartCleanup(1, 'confirmed-order', [{ id: 11, variant_id: 11, quantity: 1, updated_at: cartItemUpdatedAt }])
  await h.cart.refresh(true)
  assert.equal(requests.length, 1, 'a protected later edit must not be retried as an old purchase')
  assert.equal(h.cart.items.value[0].quantity, 1)
})

test('manual cart deletion stays unconditional', async () => {
  const requests = []
  const h = harness({ removeCartItem: async (...args) => { requests.push(args); return cartData(1, []) } })
  await h.cart.removeItem(11)
  assert.deepEqual(requests, [[11]])
})

test('empty-cart reads and later additions remain selectable without overriding explicit deselection', async () => {
  let server = cartData(1, [])
  const h = harness({ getCart: async () => structuredClone(server), getAddresses: defaultAddresses,
    addCartItem: async id => { server = cartData(1, [...server.items.map(item => item.id), id]); return structuredClone(server) } })
  await h.cart.refresh(true)
  await h.cart.addItem(11, 1)
  const checkout = h.checkout()
  await checkout.loadCheckout()
  await tick()
  assert.equal(checkout.lines.value.length, 1)
  assert.equal(checkout.canPay.value, true)
  h.cart.selectItem(11, false)
  await h.cart.addItem(22, 1)
  assert.deepEqual(Array.from(h.cart.selectedItemIds.value), [22])
  server.items[1].stock = 0
  await h.cart.refresh(true)
  assert.equal(h.cart.selectedItems.value.length, 0)
  server.items[1].stock = 5
  await h.cart.refresh(true)
  assert.deepEqual(Array.from(h.cart.selectedItemIds.value), [22])
})

test('same-account token renewal preserves checkout selection and queued cart mutations', async () => {
  let server = cartData(1, [11, 22])
  const adding = deferred()
  const requests = []
  let h
  h = harness({
    getCart: async () => structuredClone(server),
    getAddresses: defaultAddresses,
    addCartItem: async id => {
      requests.push(['add', id])
      await adding.promise
      h.session.accessToken.value = 'session-renewed'
      server = cartData(1, [...server.items.map(item => item.id), id])
      return structuredClone(server)
    },
    updateCartItem: async (id, quantity) => {
      requests.push(['update', id, quantity])
      server.items.find(item => item.id === id).quantity = quantity
      return structuredClone(server)
    },
  })
  const checkout = h.checkout()
  await checkout.loadCheckout()
  h.cart.selectItem(22, false)
  await tick()
  assert.equal(checkout.canPay.value, true)

  const add = h.cart.addItem(33, 1)
  const update = h.cart.updateItem(11, 2)
  adding.resolve()
  await Promise.all([add, update])
  await h.cart.refresh(true)
  await tick()
  assert.deepEqual(requests, [['add', 33], ['update', 11, 2]])
  assert.deepEqual(Array.from(h.cart.selectedItemIds.value), [11, 33])
  assert.deepEqual(Array.from(checkout.currentQuote.value.items, item => item.variant_id), [11, 33])
  assert.equal(checkout.canPay.value, true)
})

test('a switched access token identifies the new account while the remembered account cookie catches up', () => {
  const tokenFor = id => `jwt.${Buffer.from(JSON.stringify({ sub: String(id) })).toString('base64url')}.signature`
  const token = vue.ref(tokenFor(1))
  const rememberedId = vue.ref(1)
  const { useCustomerSession } = execute('composables/useCustomerSession.ts', {
    atob, computed: vue.computed,
    useCookie: key => key === 'chat_auth_token' ? token : rememberedId,
    useRoute: () => ({}),
    useRouter: () => ({}),
    watch: vue.watch,
  })
  const session = useCustomerSession()
  assert.equal(session.userId.value, 1)
  token.value = tokenFor(2)
  assert.equal(session.userId.value, 2)
  assert.equal(session.isAuthenticated.value, true)
  token.value = null
  assert.equal(session.isAuthenticated.value, false)
})

test('a selected item that becomes unavailable or disappears blocks checkout until explicitly excluded', async () => {
  let server = cartData(1, [11, 22, 33])
  const quoteRequests = []
  const h = harness({
    getCart: async () => structuredClone(server),
    getAddresses: defaultAddresses,
    quoteOrder: async input => {
      quoteRequests.push(Array.from(input.variant_ids))
      return quoteFor(input)
    },
  })
  await h.cart.refresh(true)
  server.items[1].stock = 0
  server.items[1].purchasable = false
  server.items.pop()
  const checkout = h.checkout()
  await checkout.loadCheckout()
  await tick()
  assert.deepEqual(quoteRequests, [])
  assert.equal(checkout.canPay.value, false)
  await checkout.openPaymentCheckout()
  assert.deepEqual(h.openedTabs, [])
  assert.deepEqual(Array.from(h.cart.unavailableSelection.value, item => item.name), ['Product 22', 'Product 33'])

  h.cart.acknowledgeUnavailableItems()
  await tick()
  assert.deepEqual(quoteRequests, [[11]])
  assert.equal(checkout.canPay.value, true)
  server = cartData(1, [11, 22])
  await h.cart.refresh(true)
  assert.deepEqual(Array.from(h.cart.selectedItemIds.value), [11], 'a restocked line still needs customer selection after explicit exclusion')
})

test('checkout preserves the reviewed selection when another tab adds a line or unselected stock returns', async () => {
  let server = cartData(1, [11, 22, 44])
  server.items[2].stock = 0
  const submissions = []
  const h = harness({
    getCart: async () => structuredClone(server),
    getAddresses: defaultAddresses,
    issueOrderIdempotencyKey: async () => ({ idempotency_key: 'key' }),
    placeOrder: async input => {
      submissions.push(Array.from(input.variant_ids))
      throw orderError(400, 'Captured input')
    },
  })
  await h.cart.refresh(true)
  h.cart.selectItem(22, false)
  server = cartData(1, [11, 22, 33, 44])
  const checkout = h.checkout()
  await checkout.loadCheckout()
  await tick()
  assert.deepEqual(Array.from(h.cart.items.value, item => item.id), [11, 22, 33, 44])
  assert.deepEqual(Array.from(checkout.currentQuote.value.items, item => item.variant_id), [11])
  await checkout.openPaymentCheckout()
  assert.deepEqual(submissions, [[11]])

  h.cart.selectItem(33, true)
  await tick()
  assert.deepEqual(Array.from(checkout.currentQuote.value.items, item => item.variant_id), [11, 33])
})

test('a confirmed unpaid order pays while cart cleanup is still running and retains its retry receipt on failure', async () => {
  let reads = 0
  let server = cartData(1, [11])
  const cleanup = deferred()
  const removals = []
  const order = {
    order_no: 'confirmed-order', status: 'PENDING_PAYMENT', payment_status: 'PENDING_PAYMENT',
    currency: 'USD', payment_provider: 'stripe', items: [], expires_at: new Date(Date.now() + 300_000).toISOString(),
  }
  const h = harness({
    getCart: async () => structuredClone(server),
    getAddresses: async () => { throw new Error('addresses temporarily unavailable') },
    removeCartItem: async (id, expectedQuantity) => {
      removals.push([id, expectedQuantity])
      if (removals.length === 1) await cleanup.promise
      server = cartData(1, [])
      return structuredClone(server)
    },
    getOrder: async () => { reads++; return { ...order } },
    getOrderPayment: async () => ({ ...order }),
    openOrderCheckout: async () => ({ ...order, checkout_url: 'https://checkout.stripe.com/c/pay/confirmed' }),
  })
  h.setCheckoutContext({
    customerId: 1, idempotencyKey: 'confirmed-key', orderNo: order.order_no, startedAt: new Date().toISOString(),
    cartItems: [{ id: 11, variant_id: 11, quantity: 1, updated_at: cartItemUpdatedAt }],
  })
  const checkout = h.checkout()
  await checkout.loadCheckout()
  await tick()
  assert.equal(reads, 1)
  assert.equal(checkout.pendingOrder.value.order_no, order.order_no)
  assert.deepEqual(removals, [[11, 1]])
  assert.equal(checkout.canPay.value, true)
  await checkout.openPaymentCheckout()
  assert.deepEqual(h.redirects, ['https://checkout.stripe.com/c/pay/confirmed'])
  cleanup.reject(new Error('cart deletion temporarily unavailable'))
  await tick()
  assert.equal(h.checkoutSession.readCartCleanups()[0].items.length, 1)
  await h.cart.refresh(true)
  await h.cart.completeCheckout()
  assert.deepEqual(removals, [[11, 1], [11, 1]])
  assert.equal(h.checkoutSession.readCartCleanups()[0].items.length, 0)
  assert.equal(checkout.canPay.value, true)
})

test('more than ten cart lines require visible selection rather than silently dropping a line', async () => {
  const h = harness({ getCart: async () => cartData(1, Array.from({ length: 11 }, (_, index) => index + 1)) })
  await h.cart.refresh(true)
  assert.equal(h.cart.selectedItems.value.length, 11)
  assert.equal(h.cart.canCheckout.value, false)
  h.cart.selectItem(11, false)
  assert.equal(h.cart.selectedSubtotal.value, 100)
  assert.equal(h.cart.canCheckout.value, true)
  for (const file of ['pages/cart.vue', 'components/StoreCartPopover.vue']) {
    const source = fs.readFileSync(path.join(app, file), 'utf8')
    const { parse, compileTemplate } = require('vue/compiler-sfc')
    const { descriptor } = parse(source)
    assert.deepEqual(compileTemplate({ source: descriptor.template.content, filename: file, id: file }).errors, [])
    assert.match(descriptor.template.content, /type="checkbox"/)
    assert.match(descriptor.template.content, /customerCart\.selectItem\(item.id/)
    assert.match(descriptor.template.content, /checkoutPage.lineLimit/)
    assert.match(source, /customerCart\.selectedSubtotal/)
  }
})

test('actual cart, popover, checkout and saved-order summaries retain custom SKU attributes', async () => {
  const server = cartData(1, [11])
  server.items[0].variant_attributes = [{ code: 'cup', value: 'D' }, { code: 'color', value: 'BLACK' }]
  const h = harness({
    getCart: async () => structuredClone(server), getAddresses: defaultAddresses,
    quoteOrder: async input => {
      const quote = quoteFor(input)
      quote.items[0].variant_attributes = [...server.items[0].variant_attributes].reverse()
      return quote
    },
  })
  const checkout = h.checkout()
  await checkout.loadCheckout()
  await tick()
  assert.match(checkout.lines.value[0].detail, /cup: D/)
  assert.equal(checkout.canPay.value, true, 'attribute ordering does not change what is being purchased')
  for (const file of ['pages/cart.vue', 'components/StoreCartPopover.vue']) {
    const page = execute(file, {
      useCustomerCart: () => h.cart, useCustomerSession: () => h.session,
      useToast: () => ({ add() {} }), useStorefrontI18n: () => ({ t: key => key, formatMoney: String }),
      useStorefrontRegion: () => ({
        countryCode: vue.ref('US'),
        shippingCountryPolicy: vue.ref(shippingPolicy),
        shippingDestinationState: vue.ref('eligible'),
      }),
      definePageMeta() {}, useHead() {}, defineEmits: () => () => {},
    }, { '~/utils/customer-display': display,
      '~/composables/useCustomerAccountApi': { useCustomerAccountApi: () => ({}), customerRequestMessage: String },
      '~/composables/useShippingPolicy': shippingPolicyImports,
    }, '\nexport { itemVariant };')
    assert.match(page.itemVariant(server.items[0]), /cup: D/)
    assert.equal(page.itemVariant(server.items[0]).match(/BLACK/g).length, 1)
  }
  h.setCheckoutContext({ customerId: 1, idempotencyKey: 'saved', orderNo: 'saved-order', startedAt: new Date().toISOString() })
  const savedOrder = {
    order_no: 'saved-order', status: 'PENDING_PAYMENT', payment_status: 'PENDING_PAYMENT',
    currency: 'USD', items: [{ id: 1, quantity: 1, product_snapshot: JSON.stringify({ name: 'Piece', color: 'BLACK', size: 'M', variantAttributes: { cup: 'D' } }) }],
  }
  const restored = harness({ getCart: async () => server, getAddresses: defaultAddresses, getOrder: async () => savedOrder })
  restored.setCheckoutContext(h.checkoutSession.read())
  const page = restored.checkout()
  await page.loadCheckout()
  assert.match(page.lines.value[0].detail, /cup: D/)
  assert.match(page.lines.value[0].detail, /size: M/)
})

test('a same-price quote uses current SKU options and requires explicit review before payment', async () => {
  let server = cartData(1, [11])
  const submissions = []
  const h = harness({
    getCart: async () => structuredClone(server),
    getAddresses: defaultAddresses,
    quoteOrder: async input => {
      const quote = quoteFor(input)
      Object.assign(quote.items[0], { sku: 'SKU-NEW', color: 'RED', size: 'L', variant_attributes: [{ code: 'cup', value: 'D' }] })
      return quote
    },
    issueOrderIdempotencyKey: async () => ({ idempotency_key: 'key' }),
    placeOrder: async input => {
      submissions.push(input)
      throw orderError(400, 'Captured purchase')
    },
  })
  await h.cart.refresh(true)
  server = cartData(1, [11])
  Object.assign(server.items[0], { sku: 'SKU-NEW', color: 'RED', size: 'L', variant_attributes: [{ code: 'cup', value: 'D' }] })
  const checkout = h.checkout()
  await checkout.loadCheckout()
  await tick()
  assert.equal(checkout.currentQuote.value.total_amount, 10)
  assert.match(checkout.lines.value[0].detail, /color: RED · size: L · cup: D/)
  assert.deepEqual(Array.from(checkout.changedQuotedItems.value, item => item.sku), ['SKU-NEW'])
  assert.equal(checkout.canPay.value, false)
  await checkout.openPaymentCheckout()
  assert.deepEqual(submissions, [])

  checkout.confirmQuoteSpecifications()
  assert.equal(checkout.canPay.value, true)
  await checkout.openPaymentCheckout()
  assert.equal(submissions[0].quote_id, 'quote-USD')
})

test('checkout uses the chosen address and shows the server delivery estimate in USD and CNY', async () => {
  const calls = []
  const h = harness({
    getCart: async () => cartData(1, [11]),
    getAddresses: async () => ({ list: [
      { id: 'ca', country: 'CA', is_default: true },
      { id: 'outside', country: 'BR' },
      { id: 'us', country: 'US' },
    ] }),
    quoteOrder: async input => {
      calls.push([input.address_id, input.currency])
      if (input.address_id === 'ca') {
        throw orderError(400, 'Policy missing', { error: 'CHECKOUT_SHIPPING_POLICY_MISSING' })
      }
      if (input.address_id === 'outside') {
        throw orderError(400, 'Unsupported', { error: 'CHECKOUT_SHIPPING_DESTINATION_UNSUPPORTED' })
      }
      const quote = quoteFor(input)
      quote.shipping_fee = input.currency === 'CNY' ? 42 : 6
      quote.total_amount += quote.shipping_fee
      quote.shipping_policy = { ...shippingPolicy, min_business_days: 4, max_business_days: 7 }
      return quote
    },
  })
  const checkout = h.checkout()
  await checkout.loadCheckout()
  await tick()
  assert.equal(checkout.quoteError.value, 'shippingPolicy.checkoutPolicyMissing')
  assert.equal(checkout.quotedDelivery.value, null)
  assert.equal(checkout.canPay.value, false)

  checkout.selectedAddressId.value = 'outside'
  await tick()
  assert.equal(checkout.quoteError.value, 'shippingPolicy.checkoutDestinationUnsupported')
  assert.equal(checkout.canPay.value, false)

  checkout.selectedAddressId.value = 'us'
  await tick()
  assert.equal(checkout.quoteError.value, '')
  assert.equal(checkout.quotedDelivery.value.service, 'shippingPolicy.standardService')
  assert.equal(checkout.quotedDelivery.value.estimate, 'shippingPolicy.businessDays:4–7')
  assert.equal(checkout.pricedOrder.value.shipping_fee, 6)
  assert.equal(checkout.canPay.value, true)

  checkout.selectedCurrency.value = 'CNY'
  await tick()
  assert.equal(checkout.pricedOrder.value.shipping_fee, 42)
  assert.equal(checkout.pricedOrder.value.total_amount, 112)
  assert.equal(checkout.currency.value, 'CNY')
  assert.equal(checkout.quotedDelivery.value.estimate, 'shippingPolicy.businessDays:4–7')
  assert.deepEqual(calls, [['ca', 'USD'], ['outside', 'USD'], ['us', 'USD'], ['us', 'CNY']])
})

test('an unconfigured storefront preference leaves cart checkout available for another delivery address', async () => {
  const h = harness({ getCart: async () => cartData(1, [11]) })
  await h.cart.refresh(true)
  const page = execute('pages/cart.vue', {
    useCustomerCart: () => h.cart, useCustomerSession: () => h.session,
    useToast: () => ({ add() {} }), useStorefrontI18n: () => ({ t: key => key, formatMoney: String }),
    useStorefrontRegion: () => ({
      shippingCountryPolicy: vue.ref(null), shippingDestinationState: vue.ref('missing'),
    }),
    definePageMeta() {}, useHead() {},
  }, {
    '~/utils/customer-display': display,
    '~/composables/useCustomerAccountApi': { useCustomerAccountApi: () => ({}), customerRequestMessage: String },
    '~/composables/useShippingPolicy': shippingPolicyImports,
  }, '\nexport { shippingEstimateLabel, shippingOfferLabel };')
  assert.equal(page.shippingEstimateLabel.value, 'shippingPolicy.unavailable')
  assert.equal(page.shippingOfferLabel.value, 'shippingPolicy.region.missing')
  assert.equal(h.cart.canCheckout.value, true)
  const source = fs.readFileSync(path.join(app, 'pages/cart.vue'), 'utf8')
  assert.ok(source.includes(`:to="customerCart.canCheckout.value ? '/checkout' : '/cart'"`))
})

test('confirmed orders remove only submitted unchanged cart lines even when payment launch fails', async () => {
  for (const appDirectory of [app, backApp]) {
    const server = cartData(1, [11, 22])
    const removed = []
    let submitted = 0
    const order = payableOrder('clean-order')
    const h = harness({
      getCart: async () => structuredClone(server), getAddresses: defaultAddresses,
      issueOrderIdempotencyKey: async () => ({ idempotency_key: 'clean-key' }),
      placeOrder: async () => { submitted++; return { ...order } },
      getOrderPayment: async () => ({ ...order }),
      openOrderCheckout: async () => { throw new Error('payment temporarily unavailable') },
      removeCartItem: async (id, quantity, updatedAt) => {
        removed.push([id, quantity, updatedAt])
        server.items = server.items.filter(item => item.id !== id)
        return structuredClone(server)
      },
    }, false, appDirectory)
    const checkout = h.checkout()
    await checkout.loadCheckout()
    h.cart.selectItem(22, false)
    await tick()
    await checkout.openPaymentCheckout()
    assert.deepEqual(removed, [[11, 1, cartItemUpdatedAt]])
    assert.deepEqual(server.items.map(item => item.id), [22])
    const context = h.checkoutSession.read()
    assert.equal(context.orderNo, order.order_no)
    assert.equal(context.cartItems[0].updated_at, cartItemUpdatedAt)
    await checkout.openPaymentCheckout()
    assert.equal(submitted, 1)
    assert.deepEqual(removed, [[11, 1, cartItemUpdatedAt]])
  }
})

test('failed cleanup persists independently and retries safely after order context is cleared', async () => {
  let server = cartData(1, [11])
  let attempts = 0
  const h = harness({ getCart: async () => structuredClone(server),
    removeCartItem: async id => {
      attempts++
      if (attempts === 1) throw new Error('offline')
      server.items = server.items.filter(item => item.id !== id)
      return structuredClone(server)
    } })
  h.checkoutSession.queueCartCleanup(1, 'created', [{ id: 11, variant_id: 11, quantity: 1, updated_at: cartItemUpdatedAt }])
  await h.cart.refresh(true)
  await assert.rejects(h.cart.completeCheckout(), /offline/)
  assert.equal(h.cart.isBusy.value, false)
  h.checkoutSession.clear()
  // Simulate a full app reload with the same per-account browser session storage.
  const fresh = harness({ getCart: async () => structuredClone(server), removeCartItem: async id => {
    attempts++; server.items = server.items.filter(item => item.id !== id); return structuredClone(server)
  } })
  for (const [key, value] of h.storage) fresh.storage.set(key, value)
  await fresh.cart.refresh(true)
  await fresh.cart.completeCheckout()
  assert.equal(fresh.cart.items.value.length, 0)
  assert.equal(attempts, 2)
  server = cartData(1, [33])
  fresh.checkoutSession.queueCartCleanup(1, 'created', [{ id: 33, variant_id: 33, quantity: 1, updated_at: cartItemUpdatedAt }])
  await fresh.cart.refresh(true)
  assert.equal(fresh.cart.items.value.length, 1, 'a completed order cannot be queued for cleanup a second time')
  assert.equal(attempts, 2)
})

test('cleanup retains changed quantities and new same-SKU lines, and isolates accounts', async () => {
  const server = cartData(1, [11, 22, 33])
  server.items[0].quantity = 2
  server.items[2].variant_id = 11
  let removed = 0
  const h = harness({ getCart: async () => structuredClone(server), removeCartItem: async () => { removed++; return server } })
  h.checkoutSession.queueCartCleanup(1, 'earlier', [
    { id: 11, variant_id: 11, quantity: 1, updated_at: cartItemUpdatedAt },
    { id: 99, variant_id: 11, quantity: 1, updated_at: cartItemUpdatedAt },
  ])
  await h.cart.refresh(true)
  await h.cart.completeCheckout()
  assert.equal(removed, 0)
  assert.equal(h.cart.items.value.length, 3)
  server.items[0].quantity = 1
  h.checkoutSession.queueCartCleanup(1, 'earlier', [{ id: 11, variant_id: 11, quantity: 1, updated_at: cartItemUpdatedAt }])
  await h.cart.refresh(true)
  assert.equal(removed, 0, 'an intentionally retained edit must not be removed by a later refresh')
  h.checkoutSession.queueCartCleanup(1, 'pending-account-a', [{ id: 22, variant_id: 22, quantity: 1, updated_at: cartItemUpdatedAt }])
  h.session.userId.value = 2
  assert.equal(h.checkoutSession.readCartCleanups().length, 0)
  h.checkoutSession.writeCartCleanup(1, 'pending-account-a', [])
  h.session.userId.value = 1
  assert.equal(h.checkoutSession.readCartCleanups().find(item => item.orderNo === 'pending-account-a').items.length, 1)
})

test('queued cart additions finish before cleanup compares the original purchase snapshot', async () => {
  let server = cartData(1, [11])
  const read = deferred()
  let reads = 0
  let removed = 0
  const h = harness({ getCart: async () => ++reads === 1 ? read.promise : structuredClone(server),
    addCartItem: async () => { server.items[0].quantity++; return structuredClone(server) },
    removeCartItem: async () => { removed++; return cartData(1, []) } })
  const refresh = h.cart.refresh(true)
  await tick()
  const add = h.cart.addItem(11, 1)
  h.checkoutSession.queueCartCleanup(1, 'created', [{ id: 11, variant_id: 11, quantity: 1, updated_at: cartItemUpdatedAt }])
  read.resolve(cartData(1, [11]))
  await Promise.all([refresh, add])
  await h.cart.completeCheckout()
  assert.equal(removed, 0)
  assert.equal(h.cart.items.value[0].quantity, 2)
})

test('ambiguous order creation retains its cart until the original key confirms one order after reload', async () => {
  let server = cartData(1, [11])
  let removed = 0
  let accepted = false
  const keys = []
  const order = { order_no: 'ambiguous-order', status: 'PENDING_PAYMENT', payment_status: 'PENDING_PAYMENT', currency: 'USD', payment_provider: 'stripe', items: [], expires_at: new Date(Date.now() + 300000).toISOString() }
  const api = {
    getCart: async () => structuredClone(server), getAddresses: defaultAddresses,
    issueOrderIdempotencyKey: async () => ({ idempotency_key: 'original-key' }),
    placeOrder: async (_input, key) => {
      keys.push(key)
      if (!accepted) throw orderError(503, 'unknown result', { transportFailure: true })
      return { ...order }
    },
    getOrderPayment: async () => ({ ...order }),
    openOrderCheckout: async () => ({ ...order, checkout_url: 'https://checkout.stripe.com/c/pay/ambiguous' }),
    removeCartItem: async id => { removed++; server.items = server.items.filter(item => item.id !== id); return structuredClone(server) },
  }
  const first = harness(api)
  const page = first.checkout()
  await page.loadCheckout()
  await tick()
  await page.openPaymentCheckout()
  assert.equal(removed, 0)
  assert.equal(server.items.length, 1)
  assert.equal(first.checkoutSession.readCartCleanups().length, 0)
  assert.deepEqual(Array.from(first.checkoutSession.read().cartItems, item => item.id), [11])
  const restored = harness(api)
  for (const [key, value] of first.storage) restored.storage.set(key, value)
  accepted = true
  const retry = restored.checkout()
  await retry.loadCheckout()
  await tick()
  await retry.openPaymentCheckout()
  assert.ok(keys.every(key => key === 'original-key'))
  assert.equal(removed, 1)
  assert.equal(server.items.length, 0)
  assert.equal(restored.redirects.length, 1)
})

test('storage failure after order confirmation cannot make retry create a replacement order', async () => {
  let created = 0
  const order = { order_no: 'storage-order', status: 'PENDING_PAYMENT', payment_status: 'PENDING_PAYMENT', currency: 'USD', payment_provider: 'stripe', items: [], expires_at: new Date(Date.now() + 300000).toISOString() }
  let h
  h = harness({ getCart: async () => cartData(1, [11]), getAddresses: defaultAddresses,
    issueOrderIdempotencyKey: async () => ({ idempotency_key: 'storage-key' }),
    placeOrder: async () => { created++; h.storage.set = () => { throw new Error('quota exceeded') }; return { ...order } },
    getOrderPayment: async () => ({ ...order }),
    openOrderCheckout: async () => ({ ...order, checkout_url: 'https://checkout.stripe.com/c/pay/storage' }),
  })
  const page = h.checkout()
  await page.loadCheckout()
  await tick()
  await page.openPaymentCheckout()
  assert.equal(h.redirects.length, 1)
  await page.openPaymentCheckout()
  assert.equal(created, 1)
  assert.equal(h.redirects.length, 2)
  assert.equal(h.cart.isBusy.value, false)
})

test('base and custom size and color both survive cart and snapshot display without duplicate identical values', () => {
  const item = cartData(1, [11]).items[0]
  item.variant_attributes = [{ code: 'size', value: 'LONG' }, { code: 'color', value: 'WARM' }, { code: 'cup', value: 'D' }]
  const text = display.customerCartItemVariant(item)
  assert.match(text, /size: M/)
  assert.match(text, /size: LONG/)
  assert.match(text, /color: BLACK/)
  assert.match(text, /color: WARM/)
  const snapshot = display.parseProductSnapshot(JSON.stringify({ name: item.name, size: item.size, color: item.color, variant_attributes: item.variant_attributes }))
  assert.equal(snapshot.variant, text)
  item.variant_attributes[0].value = 'M'
  assert.equal(display.customerCartItemVariant(item).match(/size: M/g).length, 1)
})

test('both cart quantity controls reduce an overstock line to the available quantity', async () => {
  const requests = []
  const h = harness({
    updateCartItem: async (id, quantity) => {
      requests.push([id, quantity])
      item.quantity = quantity
      return cartData(1, [id])
    },
  })
  for (const file of ['pages/cart.vue', 'components/StoreCartPopover.vue']) {
    const { items: [item] } = cartData(1, [11])
    Object.assign(item, { quantity: 8, stock: 3, purchasable: false, variant_status: 'ACTIVE' })
    const changeQuantity = h.quantityAction(file)
    await changeQuantity(item, 7)
  }
  assert.deepEqual(requests, [[11, 3], [11, 3]])
})

test('a stale cart instance cannot reset a new owner while its old cookies catch up', async () => {
  const old = deferred()
  let requests = 0
  const h = harness({ getCart: () => ++requests === 1 ? old.promise : Promise.resolve(cartData(2, [22])) })
  const earlier = h.cart.refresh(true)
  await tick()
  const otherSession = { userId: vue.ref(2), isAuthenticated: vue.ref(true), accessToken: vue.ref('session-b') }
  const newCart = h.anotherCart(otherSession)
  await newCart.refresh(true)
  old.resolve(cartData(1, [11]))
  await earlier
  assert.equal(newCart.cart.value?.customer_id, 2)
})

test('an old account response cannot replace the new account cart', async () => {
  const old = deferred()
  const next = deferred()
  let requests = 0
  const h = harness({ getCart: () => ++requests === 1 ? old.promise : next.promise })
  const first = h.cart.refresh(true)
  await tick()
  h.cart.reset()
  h.session.userId.value = 2
  const second = h.cart.refresh(true)
  await tick()
  next.resolve(cartData(2, [22]))
  await second
  old.resolve(cartData(1, [11]))
  await first
  assert.equal(h.cart.cart.value.customer_id, 2)
})

test('checkout submits the shared cart after a popover deletion and quantity change', async () => {
  let server = cartData(1, [11, 22])
  let submitted
  const h = harness({
    getCart: async () => server,
    getAddresses: async () => ({ list: [{ id: 'address', is_default: true }] }),
    removeCartItem: async id => (server = cartData(1, server.items.filter(item => item.id !== id).map(item => item.id))),
    updateCartItem: async (id, quantity) => {
      server.items.find(item => item.id === id).quantity = quantity
      return structuredClone(server)
    },
    issueOrderIdempotencyKey: async () => ({ idempotency_key: 'key' }),
    placeOrder: async input => {
      submitted = input
      throw Object.assign(new Error('Captured input'), { status: 400 })
    },
  })
  const checkout = h.checkout()
  await checkout.loadCheckout()
  await h.cart.refresh(true)
  await h.anotherCart().removeItem(11)
  await h.anotherCart().updateItem(22, 3)
  await tick()
  assert.equal(checkout.canPay.value, true)
  await checkout.openPaymentCheckout()
  assert.deepEqual(Array.from(submitted.variant_ids), [22])
  assert.deepEqual(Array.from(submitted.quantities), [3])
})

test('checkout waits for cart edits and re-reads the latest lines before creating an order', async () => {
  let server = cartData(1, [11])
  const mutation = deferred()
  const submissions = []
  const h = harness({
    getCart: async () => structuredClone(server),
    getAddresses: defaultAddresses,
    updateCartItem: () => mutation.promise,
    issueOrderIdempotencyKey: async () => ({ idempotency_key: 'key' }),
    placeOrder: async input => {
      submissions.push(input)
      throw new Error('Captured input')
    },
  })
  const checkout = h.checkout()
  await checkout.loadCheckout()
  const updating = h.anotherCart().updateItem(11, 3)
  assert.equal(checkout.canPay.value, false)
  await checkout.openPaymentCheckout()
  assert.equal(submissions.length, 0)
  server.items[0].quantity = 3
  mutation.resolve(structuredClone(server))
  await updating
  await tick()
  await checkout.openPaymentCheckout()
  assert.deepEqual(Array.from(submissions[0].variant_ids), [11])
  assert.deepEqual(Array.from(submissions[0].quantities), [3])
})

test('switching accounts while requesting an order key does not submit the previous cart', async () => {
  const key = deferred()
  const keyRequested = deferred()
  let submitted = false
  const h = harness({
    getCart: async () => cartData(h.session.userId.value, [11]),
    getAddresses: defaultAddresses,
    issueOrderIdempotencyKey: () => {
      keyRequested.resolve()
      return key.promise
    },
    placeOrder: async () => {
      submitted = true
      throw new Error('Captured input')
    },
  })
  const checkout = h.checkout()
  await checkout.loadCheckout()
  await tick()
  const placing = checkout.openPaymentCheckout()
  await keyRequested.promise
  h.session.userId.value = 2
  h.session.accessToken.value = 'session-b'
  key.resolve({ idempotency_key: 'old-key' })
  await placing
  assert.equal(submitted, false)
  assert.equal(h.notices.length, 0)
})

test('checkout refreshes a stale CNY quote and waits for a second confirmation with a new key', async () => {
  let quotes = 0
  let keys = 0
  const submissions = []
  const h = harness({
    getCart: async () => cartData(1, [11]),
    getAddresses: defaultAddresses,
    quoteOrder: async input => quoteFor(input, `quote-${++quotes}`),
    issueOrderIdempotencyKey: async () => ({ idempotency_key: `key-${++keys}` }),
    placeOrder: async (input, key) => {
      submissions.push([input.currency, input.quote_id, key])
      if (submissions.length === 1) {
        throw orderError(409, 'Quote changed', { error: 'CHECKOUT_QUOTE_INVALID' })
      }
      throw Object.assign(new Error('Captured input'), { status: 400 })
    },
  })
  const checkout = h.checkout()
  await checkout.loadCheckout()
  await tick()
  assert.equal(checkout.currentQuote.value.total_amount, 10)
  checkout.selectedCurrency.value = 'CNY'
  await tick()
  assert.equal(checkout.currentQuote.value.total_amount, 70)
  assert.equal(checkout.lines.value[0].unitPrice, 70)
  assert.equal(checkout.lines.value[0].lineTotal, 70)
  await checkout.openPaymentCheckout()
  await tick()
  assert.equal(checkout.quoteNeedsReview.value, true)
  assert.equal(checkout.canPay.value, true)
  assert.deepEqual(submissions, [['CNY', 'quote-2', 'key-1']])
  await checkout.openPaymentCheckout()
  assert.deepEqual(submissions, [['CNY', 'quote-2', 'key-1'], ['CNY', 'quote-3', 'key-2']])
})

test('tabs issued the same key with different quotes can recover the conflicting checkout', async () => {
  const issueBoth = deferred()
  const firstOrderCreated = deferred()
  const order = {
    order_no: 'order-a', status: 'PENDING_PAYMENT', payment_status: 'PENDING_PAYMENT',
    currency: 'USD', payment_provider: 'stripe', items: [],
    expires_at: new Date(Date.now() + 300_000).toISOString(),
  }
  const orders = new Map()
  const submissions = []
  let issued = 0
  const server = {
    getCart: async () => cartData(1, [11]),
    getAddresses: defaultAddresses,
    issueOrderIdempotencyKey: async () => {
      if (issued === 2) {
        issued += 1
        throw orderError(429, 'Try later', { error: 'ORDER_WINDOW_LIMIT', retryAfter: 60 })
      }
      if (++issued === 2) issueBoth.resolve()
      await issueBoth.promise
      return { idempotency_key: 'shared-key' }
    },
    placeOrder: async (input, key) => {
      submissions.push([input.quote_id, key])
      if (input.quote_id === 'quote-a') {
        orders.set(key, order)
        firstOrderCreated.resolve()
        return { ...order }
      }
      await firstOrderCreated.promise
      assert.equal(orders.get(key)?.order_no, order.order_no)
      throw orderError(409, 'Key reserved for another request', { error: 'IDEMPOTENCY_KEY_MISMATCH' })
    },
    getOrderPayment: async () => order,
    openOrderCheckout: async () => ({ ...order, checkout_url: 'https://checkout.stripe.com/c/pay/order-a' }),
  }
  let secondQuotes = 0
  const firstTab = harness({ ...server, quoteOrder: async input => quoteFor(input, 'quote-a') })
  const secondTab = harness({ ...server, quoteOrder: async input => quoteFor(input, ++secondQuotes === 1 ? 'quote-b' : 'quote-c') })
  const first = firstTab.checkout()
  const second = secondTab.checkout()
  await Promise.all([first.loadCheckout(), second.loadCheckout()])
  await tick()
  await Promise.all([first.openPaymentCheckout(), second.openPaymentCheckout()])

  assert.equal(firstTab.checkoutSession.read()?.orderNo, order.order_no)
  assert.equal(secondTab.checkoutSession.read(), null, 'the mismatching quote must not remain in recovery storage')
  assert.equal(second.pendingSubmission.value, null)
  assert.equal(second.hasOrderConflict.value, true)
  assert.equal(second.canPay.value, false)
  assert.equal(orders.size, 1)
  assert.equal(issued, 2)
  assert.deepEqual(submissions, [['quote-a', 'shared-key'], ['quote-b', 'shared-key']])
  assert.deepEqual(secondTab.redirects, [])

  second.hasOrderConflict.value = false
  await tick()
  assert.equal(second.currentQuote.value.quote_id, 'quote-c')
  assert.equal(second.quoteNeedsReview.value, true)
  assert.equal(second.canPay.value, true)
  assert.equal(issued, 2, 'refreshing the quote does not issue a key')
  await second.openPaymentCheckout()
  assert.ok(second.retrySeconds.value > 0)
  assert.equal(second.canPay.value, false)
  assert.equal(issued, 3)
  assert.equal(submissions.length, 2)
  assert.equal(orders.size, 1)
})

test('checkout restores the submitted quote, key and cooldown after an ambiguous creation', async t => {
  t.mock.timers.enable({ apis: ['Date'], now: Date.now() })
  let keys = 0
  let cartIds = [11]
  const submissions = []
  const h = harness({
    getCart: async () => cartData(1, cartIds),
    getAddresses: defaultAddresses,
    issueOrderIdempotencyKey: async () => ({ idempotency_key: `key-${++keys}` }),
    placeOrder: async (input, key) => {
      submissions.push([input.currency, input.quote_id, key])
      if (submissions.length === 2) {
        throw orderError(409, 'Order still processing', { error: 'ORDER_REQUEST_PROCESSING', retryAfter: 60 })
      }
      if (submissions.length === 1) throw orderError(500, 'Response missing', { transportFailure: true })
      if (submissions.length === 3) throw orderError(503, 'Service unavailable')
      throw orderError(409, '下单幂等键冲突，请重试查询原订单')
    },
  })
  const checkout = h.checkout()
  await checkout.loadCheckout()
  await tick()
  await checkout.openPaymentCheckout()
  assert.equal(submissions.length, 2)
  assert.equal(checkout.submissionState.value, 'processing')
  assert.ok(checkout.retrySeconds.value > 0)
  cartIds = [22]
  const reloaded = h.checkout()
  await reloaded.loadCheckout()
  assert.equal(reloaded.retrySeconds.value, 60)
  assert.equal(reloaded.lines.value.length, 1)
  assert.equal(reloaded.lines.value[0].lineTotal, 10)
  assert.match(reloaded.lines.value[0].detail, /color: BLACK · size: M/)
  assert.match(reloaded.lines.value[0].key, /11$/)
  await reloaded.openPaymentCheckout()
  assert.equal(submissions.length, 2)
  t.mock.timers.tick(60_000)
  await reloaded.openPaymentCheckout()
  assert.equal(submissions.length, 4)
  assert.equal(keys, 1)
  assert.equal(reloaded.submissionState.value, 'unknown')
  assert.equal(h.checkoutSession.read()?.idempotencyKey, 'key-1')
  assert.ok(submissions.every(([currency, quote, key]) => currency === 'USD' && quote === 'quote-USD' && key === 'key-1'))
})

test('checkout launch honors Retry-After across reload and then reuses the order', async t => {
  t.mock.timers.enable({ apis: ['Date'], now: Date.now() })
  const order = {
    order_no: 'order-a', status: 'PENDING_PAYMENT', payment_status: 'PENDING_PAYMENT',
    currency: 'USD', payment_provider: 'stripe', items: [],
    expires_at: new Date(Date.now() + 300_000).toISOString(),
  }
  const launches = []
  const h = harness({
    getCart: async () => cartData(1, [11]),
    getAddresses: defaultAddresses,
    getOrder: async () => ({ ...order }),
    getOrderPayment: async () => ({ ...order }),
    openOrderCheckout: async orderNo => {
      launches.push(orderNo)
      if (launches.length === 1) throw orderError(503, 'Try later', { retryAfter: 20 })
      return { ...order, checkout_url: 'https://checkout.stripe.com/c/pay/order-a' }
    },
  })
  h.setCheckoutContext({ customerId: 1, idempotencyKey: 'key-a', orderNo: 'order-a', startedAt: new Date().toISOString() })
  const checkout = h.checkout()
  await checkout.loadCheckout()
  await checkout.openPaymentCheckout()
  assert.deepEqual(launches, ['order-a'])
  assert.equal(checkout.retrySeconds.value, 20)
  assert.deepEqual(h.redirects, [])
  const reloaded = h.checkout()
  await reloaded.loadCheckout()
  assert.equal(reloaded.retrySeconds.value, 20)
  await reloaded.openPaymentCheckout()
  assert.deepEqual(launches, ['order-a'])
  t.mock.timers.tick(19_999)
  await reloaded.openPaymentCheckout()
  assert.deepEqual(launches, ['order-a'])
  t.mock.timers.tick(1)
  await reloaded.openPaymentCheckout()
  assert.deepEqual(launches, ['order-a', 'order-a'])
  assert.deepEqual(h.redirects, ['https://checkout.stripe.com/c/pay/order-a'])
})

test('logistics keeps the requested order selected when it has no shipments', async t => {
  const order = orderNo => ({ order_no: orderNo, status: 'PAID' })
  const calls = []
  const h = harness({
    getProfile: async () => ({}),
    getOrders: async () => ({ list: [order('order-b'), order('order-a')] }),
    getShipments: async orderNo => {
      calls.push(orderNo)
      return { list: orderNo === 'order-b' ? [{ order_no: orderNo, shipment_no: 'shipment-b', status: 'IN_TRANSIT' }] : [] }
    },
    getShipment: async (orderNo, shipmentNo) => ({ order_no: orderNo, shipment_no: shipmentNo, status: 'IN_TRANSIT' }),
  })
  const page = h.logistics('order-a')
  t.after(page.stop)
  await page.loadLogistics()
  assert.deepEqual(calls, ['order-a'])
  assert.equal(page.selectedShipment.value, null)
})

test('logistics ignores stale shipment detail and delivery responses when switching packages', async t => {
  const detail = deferred()
  const delivery = deferred()
  const first = { order_no: 'order-a', shipment_no: 'shipment-a', status: 'IN_TRANSIT' }
  const second = { order_no: 'order-a', shipment_no: 'shipment-b', status: 'IN_TRANSIT' }
  const detailRequests = []
  const deliveryRequests = []
  const h = harness({
    getShipment: async (orderNo, shipmentNo) => {
      detailRequests.push([orderNo, shipmentNo])
      if (shipmentNo === second.shipment_no) return second
      return detailRequests.length === 1 ? first : detail.promise
    },
    markShipmentDelivered: async (orderNo, shipmentNo) => {
      deliveryRequests.push([orderNo, shipmentNo])
      return delivery.promise
    },
    getOrder: async orderNo => ({ order_no: orderNo, status: 'SHIPPED' }),
  })
  const page = h.logistics('order-a')
  t.after(page.stop)
  page.shipments.value = [first, second]
  await page.selectShipment(first.order_no, first.shipment_no, first)
  const confirming = page.confirmShipmentDelivery()
  assert.deepEqual(deliveryRequests, [[first.order_no, first.shipment_no]])
  const loading = page.selectShipment(first.order_no, first.shipment_no, first)
  await page.selectShipment(second.order_no, second.shipment_no, second)
  assert.deepEqual(detailRequests, [
    [first.order_no, first.shipment_no],
    [first.order_no, first.shipment_no],
    [second.order_no, second.shipment_no],
  ])
  detail.resolve({ ...first, status: 'OUT_FOR_DELIVERY' })
  await loading
  assert.equal(page.selectedShipment.value.shipment_no, 'shipment-b')
  assert.equal(page.shipments.value[0].status, 'IN_TRANSIT')
  delivery.resolve({ ...first, status: 'DELIVERED' })
  await confirming
  assert.equal(page.selectedShipment.value.shipment_no, 'shipment-b')
  assert.equal(page.shipments.value[0].status, 'DELIVERED')
})

test('logistics keeps the new shipment list when a previous order responds late', async t => {
  const firstRequest = deferred()
  const firstResponse = deferred()
  const first = { order_no: 'order-a', shipment_no: 'shipment-a', status: 'IN_TRANSIT' }
  const second = { order_no: 'order-b', shipment_no: 'shipment-b', status: 'IN_TRANSIT' }
  const h = harness({
    getProfile: async () => ({}),
    getOrders: async () => ({ list: [first, second].map(shipment => ({ order_no: shipment.order_no, status: 'SHIPPED' })) }),
    getShipments: async orderNo => {
      if (orderNo === first.order_no) {
        firstRequest.resolve()
        return firstResponse.promise
      }
      return { list: [second] }
    },
    getShipment: async () => second,
  })
  const page = h.logistics(first.order_no)
  t.after(page.stop)
  const loadingFirst = page.loadLogistics()
  await firstRequest.promise
  page.route.query.order_no = second.order_no
  await tick()
  assert.equal(page.selectedShipment.value.shipment_no, second.shipment_no)

  firstResponse.resolve({ list: [first] })
  await loadingFirst
  assert.equal(page.shipments.value.length, 1)
  assert.equal(page.shipments.value[0].shipment_no, second.shipment_no)
  assert.equal(page.selectedShipment.value.shipment_no, second.shipment_no)
})

test('order detail keeps the new shipment list when a previous order responds late', async t => {
  const firstRequest = deferred()
  const firstResponse = deferred()
  const first = { order_no: 'order-a', shipment_no: 'shipment-a', status: 'IN_TRANSIT' }
  const second = { order_no: 'order-b', shipment_no: 'shipment-b', status: 'IN_TRANSIT' }
  const h = harness({
    getOrder: async orderNo => ({ order_no: orderNo, status: 'SHIPPED', items: [] }),
    getShipments: async orderNo => {
      if (orderNo === first.order_no) {
        firstRequest.resolve()
        return firstResponse.promise
      }
      return { list: [second] }
    },
  })
  const page = h.orderDetail(first.order_no)
  t.after(page.stop)
  const loadingFirst = page.loadOrder()
  await firstRequest.promise
  page.route.params.orderNo = second.order_no
  await tick()
  assert.equal(page.order.value.order_no, second.order_no)
  assert.equal(page.shipments.value[0].shipment_no, second.shipment_no)

  firstResponse.resolve({ list: [first] })
  await loadingFirst
  assert.equal(page.order.value.order_no, second.order_no)
  assert.equal(page.shipments.value.length, 1)
  assert.equal(page.shipments.value[0].shipment_no, second.shipment_no)
})

test('a legacy saved submission leaves recovery when the server confirms its key is invalid', async () => {
  const submissions = []
  let issues = 0
  const h = harness({
    getCart: async () => cartData(1, [11]),
    getAddresses: defaultAddresses,
    quoteOrder: async input => quoteFor(input, 'renewed-quote'),
    issueOrderIdempotencyKey: async () => ({ idempotency_key: `new-key-${++issues}` }),
    placeOrder: async (input, key) => {
      submissions.push([input.quote_id, key])
      if (key === 'old-key') throw orderError(403, 'Key no longer valid', { error: 'ORDER_IDEMPOTENCY_KEY_INVALID' })
      throw orderError(400, 'Captured input')
    },
  })
  const selection = { currency: 'USD', address_id: 'address', variant_ids: [11], quantities: [1] }
  h.storage.set('pelissa_order_checkout', JSON.stringify({
    customerId: 1, idempotencyKey: 'old-key', orderNo: null, startedAt: new Date().toISOString(),
    submission: {
      input: { ...selection, quote_id: 'old-quote' },
      quote: { ...quoteFor(selection, 'old-quote'), expires_at: '2026-01-01T00:00:00' },
    },
  }))
  const checkout = h.checkout()
  await checkout.loadCheckout()
  assert.equal(checkout.currentQuote.value.quote_id, 'old-quote')
  assert.equal(h.storage.has('pelissa_order_checkout'), false)
  await checkout.openPaymentCheckout()
  await tick()
  assert.equal(h.checkoutSession.read(), null)
  assert.equal(checkout.requestError.value, 'customerPayment.orderKeyInvalid')
  assert.equal(checkout.quoteNeedsReview.value, true)
  assert.equal(checkout.currentQuote.value.quote_id, 'renewed-quote')
  assert.equal(issues, 0)

  const reloaded = h.checkout()
  await reloaded.loadCheckout()
  await tick()
  await reloaded.openPaymentCheckout()
  assert.deepEqual(submissions, [['old-quote', 'old-key'], ['renewed-quote', 'new-key-1']])
})

test('a stale response cannot resolve an old checkout after switching away and back to the same customer', async () => {
  const firstResponse = deferred()
  const started = deferred()
  const endStates = []
  let issues = 0
  const h = harness({
    getCart: async () => cartData(h.session.userId.value, [11]),
    getAddresses: defaultAddresses,
    issueOrderIdempotencyKey: async () => ({ idempotency_key: `key-${++issues}` }),
    placeOrder: async (input, key) => {
      endStates.push([input.quote_id, key])
      started.resolve()
      if (endStates.length === 1) return firstResponse.promise
      throw orderError(409, 'Order still processing', { error: 'ORDER_REQUEST_PROCESSING' })
    },
  })
  const checkout = h.checkout()
  await checkout.loadCheckout()
  await tick()
  const placing = checkout.openPaymentCheckout()
  await started.promise
  h.session.userId.value = 2
  h.session.accessToken.value = 'session-b'
  await tick()
  assert.equal(checkout.pendingSubmission.value, null)
  assert.equal(h.checkoutSession.read(), null)
  h.session.userId.value = 1
  h.session.accessToken.value = 'session-a'
  await tick()
  assert.equal(checkout.pendingSubmission.value?.idempotencyKey, 'key-1')
  firstResponse.reject(orderError(403, 'Late response', { error: 'ORDER_IDEMPOTENCY_KEY_INVALID' }))
  await placing
  assert.equal(checkout.pendingSubmission.value?.idempotencyKey, 'key-1')
  assert.equal(h.checkoutSession.read()?.idempotencyKey, 'key-1')
  await checkout.openPaymentCheckout()
  assert.deepEqual(endStates, [['quote-USD', 'key-1'], ['quote-USD', 'key-1']])
  assert.equal(issues, 1)
})

test('a legacy key without its original order request cannot be submitted with a new quote', async () => {
  let issues = 0
  const h = harness({
    getCart: async () => cartData(1, [11]),
    getAddresses: defaultAddresses,
    issueOrderIdempotencyKey: async () => { issues += 1 },
  })
  h.storage.set('pelissa_order_checkout', JSON.stringify({
    customerId: 1, idempotencyKey: 'old-key', orderNo: null, startedAt: new Date().toISOString(),
  }))
  const checkout = h.checkout()
  await checkout.loadCheckout()
  await tick()
  await checkout.openPaymentCheckout()
  assert.equal(checkout.canPay.value, false)
  assert.equal(checkout.pendingSubmission.value?.idempotencyKey, 'old-key')
  assert.equal(issues, 0)
})

test('switching back to USD refreshes its quote and ignores a late CNY response', async () => {
  const cnyQuote = deferred()
  const requests = []
  const h = harness({
    getCart: async () => cartData(1, [11]),
    getAddresses: defaultAddresses,
    quoteOrder: async input => {
      requests.push(input.currency)
      if (input.currency === 'CNY') return cnyQuote.promise
      return quoteFor(input, `quote-${requests.length}`)
    },
  })
  const checkout = h.checkout()
  await checkout.loadCheckout()
  await tick()
  assert.equal(checkout.currentQuote.value.quote_id, 'quote-1')
  checkout.selectedCurrency.value = 'CNY'
  await tick()
  assert.equal(checkout.canPay.value, false)
  checkout.selectedCurrency.value = 'USD'
  await tick()
  cnyQuote.resolve(quoteFor({ currency: 'CNY', variant_ids: [11], quantities: [1] }))
  await tick()
  assert.deepEqual(requests, ['USD', 'CNY', 'USD'])
  assert.equal(checkout.currentQuote.value.quote_id, 'quote-3')
  assert.equal(checkout.lines.value[0].unitPrice, 10)
})

test('checkout cannot create a replacement order when the existing order could not be checked', async () => {
  let quotes = 0
  let orderReads = 0
  const h = harness({
    getCart: async () => cartData(1, [11]),
    getAddresses: defaultAddresses,
    getOrder: async orderNo => {
      if (++orderReads === 1) throw new Error('Status temporarily unavailable')
      return { order_no: orderNo, status: 'CANCELLED', payment_status: 'CANCELLED', payment_cancellation_pending: true, items: [] }
    },
    quoteOrder: async input => { quotes++; return quoteFor(input) },
  })
  h.setCheckoutContext({ customerId: 1, idempotencyKey: 'old-key', orderNo: 'old-order', startedAt: new Date().toISOString() })
  const checkout = h.checkout()
  await checkout.loadCheckout()
  await tick()
  assert.equal(checkout.canPay.value, false)
  await checkout.loadCheckout()
  await tick()
  assert.equal(checkout.canPay.value, false)
  assert.equal(quotes, 0)
})

test('mobile retry opens the existing Alipay order in a new tab', async () => {
  const order = {
    order_no: 'CNY-order', status: 'PENDING_PAYMENT', payment_status: 'PENDING_PAYMENT',
    currency: 'CNY', payment_provider: 'alipay', items: [], expires_at: new Date(Date.now() + 300_000).toISOString(),
  }
  const requestedCheckouts = []
  const h = harness({
    getCart: async () => cartData(1, []),
    getAddresses: defaultAddresses,
    getOrder: async () => ({ ...order }),
    getOrderPayment: async () => order,
    quoteOrder: async () => { throw new Error('Existing orders should not be quoted') },
    openOrderCheckout: async (orderNo, mobile) => {
      assert.deepEqual(h.openedTabs, [['/checkout/redirecting', '_blank']])
      requestedCheckouts.push([orderNo, mobile])
      return { ...order, checkout_url: 'https://openapi.alipay.com/gateway.do?out_trade_no=CNY-order' }
    },
  }, true)
  h.setCheckoutContext({ customerId: 1, idempotencyKey: 'old-key', orderNo: order.order_no, startedAt: '2026-11-22T00:00:00Z' })
  const checkout = h.checkout()
  await checkout.loadCheckout()
  await checkout.openPaymentCheckout()
  assert.deepEqual(requestedCheckouts, [[order.order_no, true]])
  assert.deepEqual(h.redirects, ['https://openapi.alipay.com/gateway.do?out_trade_no=CNY-order'])
})

test('the result page polls local status through processing and ignores payment return parameters', async () => {
  const actualOrder = {
    order_no: 'order-1', status: 'PENDING_PAYMENT', payment_status: 'PENDING_PAYMENT',
    currency: 'CNY', payment_provider: 'alipay', paid_at: null, items: [],
  }
  const states = [
    { status: 'PENDING_PAYMENT', payment_status: 'PENDING_PAYMENT' },
    { status: 'PENDING_PAYMENT', payment_status: 'PROCESSING' },
    { status: 'CANCELLED', payment_status: 'CANCELLED', payment_cancellation_pending: true },
    { status: 'PAID', payment_status: 'PAID' },
  ]
  const timers = []
  const ordersChecked = []
  const h = harness({
    getOrder: async () => ({ ...actualOrder }),
    getOrderPayment: async orderNo => {
      ordersChecked.push(orderNo)
      return { ...actualOrder, ...states.shift() }
    },
  })
  h.setCheckoutContext({ customerId: 1, idempotencyKey: 'polling-key', orderNo: actualOrder.order_no,
    startedAt: new Date().toISOString(), cartItems: cartData(1, [11]).items })
  const result = h.paymentResult(actualOrder.order_no, {
    query: { session_id: 'unrelated', status: 'PAID' },
    setTimeout: callback => (timers.push(callback), timers.length),
    clearTimeout() {},
  })

  await result.loadResult()
  assert.equal(result.state.value, 'verifying')
  timers.shift()()
  await tick()
  assert.equal(result.state.value, 'processing')
  assert.equal(result.isPolling.value, true)
  assert.equal(h.checkoutSession.read().orderNo, actualOrder.order_no)
  assert.equal(h.checkoutSession.readCartCleanups().length, 0)
  timers.shift()()
  await tick()
  assert.equal(result.state.value, 'verifying')
  assert.equal(result.isPolling.value, true)
  assert.equal(h.checkoutSession.read().orderNo, actualOrder.order_no)
  assert.equal(h.checkoutSession.readCartCleanups().length, 0)
  timers.shift()()
  await tick()
  assert.equal(result.state.value, 'success')
  assert.equal(result.isPolling.value, false)
  assert.deepEqual(ordersChecked, ['order-1', 'order-1', 'order-1', 'order-1'])
  assert.equal(h.checkoutSession.read(), null)
  assert.equal(h.checkoutSession.readCartCleanups()[0].orderNo, actualOrder.order_no)
  assert.equal(h.checkoutSession.readCartCleanups()[0].items[0].updated_at, cartItemUpdatedAt)
  assert.deepEqual(timers, [])
})

test('a payment polling error displays the API error and keeps checkout recovery available', async () => {
  const order = payableOrder('polling-error-order')
  const h = harness({
    getOrder: async () => ({ ...order }),
    getOrderPayment: async () => { throw orderError(503, 'Payment status temporarily unavailable') },
  })
  h.setCheckoutContext({ customerId: 1, idempotencyKey: 'polling-error-key', orderNo: order.order_no,
    startedAt: new Date().toISOString(), cartItems: cartData(1, [11]).items })
  const result = h.paymentResult(order.order_no)
  await result.loadResult()
  assert.equal(result.state.value, 'error')
  assert.equal(result.message.value, 'Payment status temporarily unavailable')
  assert.equal(result.isPolling.value, false)
  assert.equal(h.checkoutSession.read().orderNo, order.order_no)
  assert.equal(h.checkoutSession.readCartCleanups().length, 0)
})
