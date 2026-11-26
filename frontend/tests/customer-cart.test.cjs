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
  let context = null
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
    setCheckoutContext(value) { context = value },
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
        useOrderCheckoutSession: () => ({
          read: () => context,
          write: value => { context = value },
          clear: () => { context = null },
        }),
        useToast: () => ({ add: notice => notices.push(notice) }),
        navigateTo: async () => {},
        window: browserWindow,
        URL,
      }, {
        '~/composables/useCustomerAccountApi': {
          useCustomerAccountApi: () => api,
          customerRequestMessage: (error, fallback) => error.message || fallback,
          customerRequestDetails: error => ({
            status: error.status ?? 400, message: error.message,
            transportFailure: error.transportFailure ?? false, retryAfterSeconds: error.retryAfterSeconds ?? 0,
          }),
        },
        '~/utils/customer-display': display,
        '~/utils/customer-payment': { ...browserPayment, isMobilePaymentDevice: () => mobile },
      }, '\nmobile.value = isMobilePaymentDevice(); export const probe = { loadCheckout, openPaymentCheckout, canPay, selectedCurrency, currentQuote, lines, quoteNeedsReview };').probe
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
        throw Object.assign(new Error('结账报价已失效或不再适用，请刷新报价并重新确认'), { status: 409 })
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

test('checkout retries ambiguous order creation with the submitted quote and key after reload', async () => {
  let keys = 0
  const submissions = []
  const h = harness({
    getCart: async () => cartData(1, [11]),
    getAddresses: defaultAddresses,
    issueOrderIdempotencyKey: async () => ({ idempotency_key: `key-${++keys}` }),
    placeOrder: async (input, key) => {
      submissions.push([input.currency, input.quote_id, key])
      if (submissions.length === 2) {
        throw Object.assign(new Error('Order still processing'), { status: 409, retryAfterSeconds: 1 })
      }
      throw Object.assign(new Error('Response missing'), { status: 500, transportFailure: true })
    },
  })
  const checkout = h.checkout()
  await checkout.loadCheckout()
  await tick()
  await checkout.openPaymentCheckout()
  assert.equal(submissions.length, 2)
  const reloaded = h.checkout()
  await reloaded.loadCheckout()
  await reloaded.openPaymentCheckout()
  assert.equal(submissions.length, 4)
  assert.equal(keys, 1)
  assert.ok(submissions.every(([currency, quote, key]) => currency === 'USD' && quote === 'quote-USD' && key === 'key-1'))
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
