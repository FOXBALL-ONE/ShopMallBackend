const assert = require('node:assert/strict')
const fs = require('node:fs')
const path = require('node:path')
const vm = require('node:vm')
const { test } = require('node:test')
const ts = require('typescript')
const vue = require('vue')

const app = path.resolve(__dirname, '../app')

function execute(file, globals = {}, imports = {}, probe = '') {
  let source = fs.readFileSync(path.join(app, file), 'utf8')
  if (file.endsWith('.vue')) source = source.match(/<script setup lang="ts">([\s\S]*?)<\/script>/)[1]
  source = source.replaceAll('import.meta.server', 'false').replaceAll('import.meta.client', 'true')
  const module = { exports: {} }
  vm.runInNewContext(ts.transpileModule(source + probe, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  }).outputText, {
    module, exports: module.exports,
    require: id => imports[id] ?? (id === 'vue'
      ? { ...vue, onMounted() {}, onBeforeUnmount() {} }
      : require(id)),
    ...globals,
  })
  return module.exports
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
      purchasable: true, line_total: 10, unit_price: 10,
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
    })),
  }
}

function harness(api, mobile = false) {
  api = { quoteOrder: async input => quoteFor(input), ...api }
  const states = new Map()
  const nuxt = {}
  const session = {
    userId: vue.ref(1), isAuthenticated: vue.ref(true), accessToken: vue.ref('session-a'),
    requireSignIn: async () => session.userId.value,
  }
  const i18n = { t: key => key, formatMoney: String }
  const globals = {
    Date,
    useCustomerAccountApi: () => api,
    useCustomerSession: () => sessionForCart,
    useNuxtApp: () => nuxt,
    useStorefrontI18n: () => i18n,
    useState: (key, init) => {
      if (!states.has(key)) states.set(key, vue.ref(init()))
      return states.get(key)
    },
  }
  let sessionForCart = session
  const factory = execute('composables/useCustomerCart.ts', globals, {
    '~/utils/customer-display': display,
  })
  const cart = factory.useCustomerCart()
  const storage = new Map()
  const checkoutSession = execute('composables/useOrderCheckoutSession.ts', {
    ...globals,
    sessionStorage: {
      getItem: key => storage.get(key) ?? null,
      setItem: (key, value) => storage.set(key, value),
      removeItem: key => storage.delete(key),
    },
  }).useOrderCheckoutSession()
  const notices = []
  const redirects = []
  const openedTabs = []
  const browserWindow = {
    open(url, target) {
      openedTabs.push([url, target])
      return { closed: false, close() { this.closed = true }, location: { replace: target => redirects.push(target) } }
    },
  }
  const browserPayment = execute('utils/customer-payment.ts', { URL, window: browserWindow })
  return {
    cart, session, notices, redirects, openedTabs,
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
      }, '\nexport { updateQuantity };').updateQuantity
    },
    checkout() {
      return execute('pages/checkout/index.vue', {
        ...globals,
        useCustomerCart: () => factory.useCustomerCart(),
        definePageMeta() {}, useHead() {},
        useOrderCheckoutSession: () => checkoutSession,
        useToast: () => ({ add: notice => notices.push(notice) }),
        navigateTo: async () => {},
        window: browserWindow,
        URL,
      }, {
        '~/composables/useCustomerAccountApi': {
          ...accountApi,
          useCustomerAccountApi: () => api,
        },
        '~/utils/customer-display': display,
        '~/utils/customer-payment': { ...browserPayment, isMobilePaymentDevice: () => mobile },
      }, '\nmobile.value = isMobilePaymentDevice(); export const probe = { loadCheckout, openPaymentCheckout, canPay, selectedCurrency, currentQuote, lines, quoteNeedsReview, hasOrderConflict, pendingSubmission, submissionState, retrySeconds, requestError };').probe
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
      const page = scope.run(() => execute('pages/orders/[orderNo]/index.vue', {
        ...globals,
        definePageMeta() {}, useHead() {},
        useRoute: () => route,
        useOrderCheckoutSession: () => checkoutSession,
        useToast: () => ({ add: notice => notices.push(notice) }),
      }, {
        '~/composables/useCustomerAccountApi': { ...accountApi, useCustomerAccountApi: () => api },
        '~/composables/useStorefrontI18n': { useStorefrontI18n: () => i18n },
        '~/utils/customer-display': display,
        '~/utils/customer-order': customerOrder,
        '~/utils/customer-payment': browserPayment,
      }, '\nexport const probe = { loadOrder, order, shipments };').probe)
      return { ...page, route, stop: () => scope.stop() }
    },
  }
}

const tick = () => new Promise(resolve => setImmediate(resolve))
const defaultAddresses = async () => ({ list: [{ id: 'address', is_default: true }] })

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
  const h = harness({
    getShipment: async () => detail.promise,
    markShipmentDelivered: async () => delivery.promise,
    getOrder: async orderNo => ({ order_no: orderNo, status: 'SHIPPED' }),
  })
  const page = h.logistics('order-a')
  t.after(page.stop)
  page.shipments.value = [first, second]
  const loading = page.selectShipment(first)
  const confirming = page.confirmShipmentDelivery()
  await page.selectShipment(second, false)
  detail.resolve(first)
  await loading
  assert.equal(page.selectedShipment.value.shipment_no, 'shipment-b')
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
  const clearedOrders = []
  const timers = []
  const ordersChecked = []
  const api = {
    getOrder: async () => ({ ...actualOrder }),
    getOrderPayment: async orderNo => {
      ordersChecked.push(orderNo)
      return { ...actualOrder, ...states.shift() }
    },
  }
  const result = execute('pages/orders/[orderNo]/payment/result.vue', {
    definePageMeta() {}, useHead() {},
    useRoute: () => ({ params: { orderNo: actualOrder.order_no }, query: { session_id: 'unrelated', status: 'PAID' } }),
    useStorefrontI18n: () => ({ t: key => key }),
    useCustomerSession: () => ({ requireSignIn: async () => 1 }),
    useOrderCheckoutSession: () => ({ clear: orderNo => clearedOrders.push(orderNo) }),
    setTimeout: callback => (timers.push(callback), timers.length),
    clearTimeout() {},
  }, {
    '~/composables/useCustomerAccountApi': { useCustomerAccountApi: () => api },
    '~/utils/customer-display': display,
    '~/utils/customer-payment': customerPayment,
  }, '\nexport const probe = { loadResult, state, isPolling };').probe

  await result.loadResult()
  assert.equal(result.state.value, 'verifying')
  timers.shift()()
  await tick()
  assert.equal(result.state.value, 'processing')
  assert.equal(result.isPolling.value, true)
  assert.deepEqual(clearedOrders, [])
  timers.shift()()
  await tick()
  assert.equal(result.state.value, 'verifying')
  assert.equal(result.isPolling.value, true)
  assert.deepEqual(clearedOrders, [])
  timers.shift()()
  await tick()
  assert.equal(result.state.value, 'success')
  assert.equal(result.isPolling.value, false)
  assert.deepEqual(ordersChecked, ['order-1', 'order-1', 'order-1', 'order-1'])
  assert.deepEqual(clearedOrders, ['order-1'])
  assert.deepEqual(timers, [])
})
