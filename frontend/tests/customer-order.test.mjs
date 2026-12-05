import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import test from 'node:test'
import vm from 'node:vm'
import ts from 'typescript'
import * as vue from 'vue'
import * as customerOrder from '../app/utils/customer-order.ts'
import * as customerDisplay from '../app/utils/customer-display.ts'
import * as backCustomerDisplay from '../../back/app/utils/customer-display.ts'
import * as customerPayment from '../app/utils/customer-payment.ts'
import * as backCustomerOrder from '../../back/app/utils/customer-order.ts'
import { customerRequestDetails, customerRequestMessage } from '../app/composables/useCustomerAccountApi.ts'
import { orderPaymentMessages } from '../app/i18n/order-payment.ts'

const require = createRequire(import.meta.url)
const { parse, compileScript, compileTemplate } = require('vue/compiler-sfc')
const accountOrders = 'pages/account/orders.vue'
const logistics = 'pages/account/logistics.vue'
const orderDetail = 'pages/orders/[orderNo]/index.vue'
const paymentResult = 'pages/orders/[orderNo]/payment/result.vue'
const paymentCancelled = 'pages/orders/[orderNo]/payment/cancelled.vue'
const rebuy = 'components/CustomerOrderRebuy.vue'
const session = { userId: vue.ref(7), requireSignIn: async () => 7 }
const order = (orderNo, fields = {}) => ({ order_no: orderNo, customer_id: 7, items: [], ...fields })
const i18n = {
  t: (key, params) => params?.sku ? `${key}:${params.sku}` : key,
  orderStatusLabel: value => value,
  formatDate: String,
  formatMoney: String,
}

function compile(file, expose = '', appPath = '../app/') {
  const source = readFileSync(new URL(`${appPath}${file}`, import.meta.url), 'utf8')
    .replace('</script>', `${expose ? `\ndefineExpose({ ${expose} })\n` : ''}</script>`)
  const { descriptor, errors } = parse(source, { filename: file })
  assert.deepEqual(errors, [])
  const script = compileScript(descriptor, { id: file })
  const template = compileTemplate({
    filename: file,
    source: descriptor.template.content,
    id: file,
    compilerOptions: { bindingMetadata: script.bindings, expressionPlugins: ['typescript'] },
  })
  assert.deepEqual(template.errors, [])
  return script.content
}

function setup(file, expose, api, globals = {}, props = {}) {
  const source = compile(file, expose).replaceAll('import.meta.server', 'false').replaceAll('import.meta.client', 'true')
  const module = { exports: {} }
  const imports = {
    vue: { ...vue, onMounted() {}, onBeforeUnmount() {} },
    '~/utils/customer-display': customerDisplay,
    '~/utils/customer-order': customerOrder,
    '~/utils/customer-payment': customerPayment,
    '~/composables/useStorefrontI18n': { useStorefrontI18n: globals.useStorefrontI18n ?? (() => i18n) },
    '~/composables/useCustomerAccountApi': {
      useCustomerAccountApi: () => api, customerRequestDetails, customerRequestMessage,
    },
  }
  vm.runInNewContext(ts.transpileModule(source, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  }).outputText, {
    module, exports: module.exports, require: path => imports[path] ?? require(path),
    definePageMeta() {}, useHead() {},
    useCustomerSession: () => session, useCustomerAccountApi: () => api,
    useStorefrontI18n: () => i18n, useOrderCheckoutSession: () => ({}),
    useToast: () => ({ add() {} }),
    ...globals,
  })
  const scope = vue.effectScope()
  let page
  scope.run(() => module.exports.default.setup(props, { expose: value => { page = value } }))
  return { page, stop: () => scope.stop() }
}

const tick = () => new Promise(resolve => setImmediate(resolve))

test('order pages and cart restoration compile as Vue SFCs', () => {
  for (const file of [accountOrders, logistics, orderDetail, paymentResult, paymentCancelled, rebuy]) compile(file)
})

test('both order lists show the current payment state after a refund reversal and lost dispute', () => {
  const order = { status: 'REFUNDED', payment_status: 'CANCELLED', payment_cancellation_pending: false }
  const storefronts = [
    { path: '../app/', display: customerDisplay, orders: customerOrder },
    { path: '../../back/app/', display: backCustomerDisplay, orders: backCustomerOrder },
  ]
  for (const { path, display, orders } of storefronts) {
    compile(accountOrders, '', path)
    const page = readFileSync(new URL(`${path}${accountOrders}`, import.meta.url), 'utf8')
    assert.match(page, /t\(customerOrderPaymentLabelKey\(order\)\)/)
    assert.match(page, /customerOrderFulfillmentStatus\(order\)/)
    assert.equal(display.customerOrderPaymentLabelKey(order), 'orderPaymentStatus.CANCELLED')
    assert.equal(display.customerOrderDisplayStatus(order), 'CANCELLED')
    assert.equal(display.customerPaymentResultState(order), 'failed')
    assert.equal(orders.customerOrderFulfillmentStatus(order), 'UNSHIPPED')

    const refunded = { ...order, payment_status: 'REFUNDED', shipped_at: '2026-11-26T12:00:00' }
    assert.equal(display.customerOrderPaymentLabelKey(refunded), 'orderPaymentStatus.REFUNDED')
    assert.equal(orders.customerOrderFulfillmentStatus(refunded), 'SHIPPED')
    assert.equal(display.customerOrderPaymentLabelKey({ ...order, payment_cancellation_pending: true }), 'customerPayment.cancelling')
  }
})

test('fulfillment survives refunds and a single parcel cannot mark a whole order delivered', () => {
  const refund = { status: 'REFUNDED', payment_status: 'REFUNDED' }
  assert.equal(customerOrder.customerOrderFulfillmentStatus(refund), 'UNSHIPPED')
  assert.equal(customerOrder.customerOrderFulfillmentStatus({ ...refund, status: 'COMPLETED' }), 'COMPLETED')
  assert.equal(customerOrder.customerOrderFulfillmentStatus({ ...refund, status: 'DELIVERED' }), 'DELIVERED')
  assert.equal(customerOrder.customerOrderFulfillmentStatus({ ...refund, delivered_at: '2026-11-26T12:00:00' }), 'DELIVERED')
  assert.equal(customerOrder.customerOrderFulfillmentStatus(refund, [{ status: 'DELIVERED' }]), 'SHIPPED')
  assert.equal(customerOrder.customerOrderFulfillmentStatus(refund, [{ status: 'DELETED', shipped_at: '2026-11-26T12:00:00' }]), 'UNSHIPPED')
  assert.equal(customerOrder.customerOrderMayHaveShipments({ status: 'CANCELLED', shipped_at: '2026-11-26T12:00:00' }), true)
  assert.equal(customerOrder.customerCanConfirmShipment({ status: 'OUT_FOR_DELIVERY' }), true)
  assert.equal(customerOrder.customerCanConfirmShipment({ status: 'LABEL_CREATED' }), false)
  assert.equal(customerOrder.customerOrderHasRefundHistory({ status: 'DELIVERED', payment_status: 'PAID', has_refund_history: true }), true)
  assert.equal(customerOrder.customerOrderHasRefundHistory({ status: 'COMPLETED', payment_status: 'REFUND_FAILED' }), true)
  assert.equal(customerOrder.customerOrderHasRefundHistory({ status: 'COMPLETED', payment_status: 'PAID' }), false)
})

test('refund line parsing uses the provider records and supports older single-line results', () => {
  const refund = { stripe_refund_id: 'first', refund_amount: '12.34', provider_refund_status: 'SUCCEEDED' }
  const records = [refund, { provider_refund_id: 'second', refund_amount: '2.00', provider_refund_status: 'PENDING' }]
  assert.deepEqual(customerOrder.customerOrderRefundRecords({ ...refund, refunds: records }), records)
  assert.deepEqual(customerOrder.customerOrderRefundRecords(refund), [refund])
  assert.deepEqual(customerOrder.customerOrderRefundRecords({ ...refund, refunds: [] }), [])
  assert.deepEqual(customerOrder.customerOrderRefundRecords({
    stripe_refund_id: null, refund_amount: null, provider_refund_status: 'PROVIDER_RECORD_UNAVAILABLE',
  }), [])
})

test('restoration eligibility and grouped quantities are independent of cart selection', () => {
  const deadline = Date.parse('2026-11-26T12:00:00Z')
  const pending = { status: 'PENDING_PAYMENT', payment_status: 'PENDING_PAYMENT', expires_at: '2026-11-26T12:00:00' }
  assert.equal(customerOrder.customerOrderCanRebuy(pending, deadline), true)
  assert.equal(customerOrder.customerOrderCanRebuy(pending, deadline - 1), false)
  assert.equal(customerOrder.customerOrderCanRebuy({ ...pending, expires_at: null }, deadline), false)
  assert.equal(customerOrder.customerOrderCanRebuy({ ...pending, payment_cancellation_pending: true }, deadline), false)
  assert.equal(customerOrder.customerOrderCanRebuy({ ...pending, payment_status: 'PROCESSING' }, deadline), false)
  assert.equal(customerOrder.customerOrderCanRebuy({ status: 'CANCELLED', payment_status: 'CANCELLED' }, deadline), true)

  const items = [
    { variant_id: 11, quantity: 2, sku: 'SKU-11' },
    { variant_id: 22, quantity: 1, sku: 'SKU-22' },
    { variant_id: 11, quantity: 1, sku: 'SKU-11' },
    { variant_id: 33, quantity: 2, sku: 'SKU-33' },
  ]
  const saved = customerOrder.customerOrderRestoreProgress({ 22: 'restored', 33: 4, 44: true })
  assert.deepEqual(saved, { 22: 'restored', 33: 'unverified' })
  assert.deepEqual(customerOrder.customerOrderRestoreItems(items, saved), [{ ...items[0], quantity: 3 }, items[3]])
  assert.equal(customerOrder.customerOrderRestoreFailure({ status: 404 }), 'unavailableSku')
  assert.equal(customerOrder.customerOrderRestoreFailure({ status: 409 }), 'stockSku')
  assert.equal(customerOrder.customerOrderRestoreFailure({ status: 400 }), 'rejectedSku')
  for (const detail of [{ status: 408 }, { status: 503 }, { status: 409, transportFailure: true }]) {
    assert.equal(customerOrder.customerOrderRestoreFailure(detail), 'unverifiedSku')
  }
})

test('orders pass filters to server pagination and discard a late page from a previous filter', async t => {
  const calls = []
  let resolvePage
  const { page, stop } = setup(accountOrders, 'loadOrders, setFilter, changePage, orders, totalPages', {
    getOrders(number, size, statuses) {
      calls.push([number, size, [...statuses]])
      if (number === 2) return new Promise(resolve => { resolvePage = resolve })
      const status = statuses[0] || 'PAID'
      return Promise.resolve({ list: [order(status, { status })], pagination: { count: status === 'COMPLETED' ? 3 : 1 } })
    },
    getProfile: async () => ({ id: 7 }),
    getAddresses: async () => ({ list: [] }),
  }, { window: { scrollTo() {} } })
  t.after(stop)
  await page.loadOrders()
  page.setFilter('completed')
  await tick()
  assert.equal(page.totalPages.value, 3)
  assert.equal(page.orders.value[0].status, 'COMPLETED')
  const previous = page.changePage(2)
  await tick()
  page.setFilter('delivered')
  await tick()
  resolvePage({ list: [order('OLD', { status: 'COMPLETED' })], pagination: { count: 3 } })
  await previous
  assert.deepEqual(calls, [[1, 8, []], [1, 8, ['COMPLETED']], [2, 8, ['COMPLETED']], [1, 8, ['DELIVERED']]])
  assert.equal(page.totalPages.value, 1)
  assert.equal(page.orders.value[0].status, 'DELIVERED')
})

test('order detail retains refund access after failure and refreshes fulfillment after refund reconciliation', async t => {
  const calls = []
  let refundAttempts = 0
  const records = [
    { provider_refund_id: 'first', provider_refund_status: 'SUCCEEDED', refund_amount: '15.50', currency: 'USD' },
    { provider_refund_id: 'second', provider_refund_status: 'FAILED', refund_amount: '8.50', currency: 'USD' },
  ]
  const { page, stop } = setup(orderDetail,
    'loadOrder, queryRefundStatus, canQueryRefundStatus, fulfillmentStatus, refundError, refundStatus, refundRecords, shipments',
    {
      getOrder: async no => {
        calls.push('order')
        return order(no, {
          has_refund_history: refundAttempts === 0,
          status: refundAttempts >= 2 ? 'DELIVERED' : 'SHIPPED',
          payment_status: refundAttempts >= 2 ? 'PARTIALLY_REFUNDED' : 'PAID',
        })
      },
      getShipments: async no => {
        calls.push('shipments')
        return { list: [{ order_no: no, shipment_no: 'PARCEL', status: refundAttempts >= 2 ? 'DELIVERED' : 'IN_TRANSIT' }] }
      },
      getOrderRefundStatus: async no => {
        calls.push('refund')
        if (++refundAttempts === 1) throw new Error('provider unavailable')
        return { order_no: no, order_status: 'DELIVERED', payment_status: 'PARTIALLY_REFUNDED',
          refunded_amount: '15.50', remaining_refundable_amount: '84.50', refunds: records }
      },
    }, { useRoute: () => ({ params: { orderNo: 'ORDER' } }) })
  t.after(stop)
  await page.loadOrder()
  assert.equal(page.canQueryRefundStatus.value, true)
  assert.equal(page.refundError.value, 'provider unavailable')
  assert.equal(page.fulfillmentStatus.value, 'SHIPPED')
  assert.equal(customerOrder.customerCanConfirmShipment(page.shipments.value[0]), true)
  calls.length = 0

  await page.queryRefundStatus()
  assert.deepEqual(calls, ['refund', 'order', 'shipments'])
  assert.equal(page.refundError.value, '')
  assert.equal(page.fulfillmentStatus.value, 'DELIVERED')
  assert.equal(page.shipments.value[0].status, 'DELIVERED')
  assert.deepEqual(page.refundRecords.value, records)
  assert.equal(page.refundStatus.value.refunded_amount, '15.50')
  assert.equal(page.refundStatus.value.remaining_refundable_amount, '84.50')
})

test('order detail displays the UTC receipt schedule and clears the hint on closed orders', async t => {
  const messages = orderPaymentMessages['zh-CN'].orderDetail
  const translations = {
    ...i18n,
    t: (key, params) => messages[key.split('.').at(-1)]?.replace('{date}', params?.date) ?? key,
    formatDate(date, style) {
      assert.equal(style, 'long')
      assert.equal(date.toISOString(), '2099-01-25T19:45:00.123Z')
      return '2099年1月26日 03:45'
    },
  }
  let detail = order('ORD-RECEIPT', {
    status: 'DELIVERED',
    payment_status: 'PAID',
    auto_receipt_earliest_at: '2099-01-25T19:45:00.123456',
    auto_receipt_waiting_reason: null,
  })
  const { page, stop } = setup(orderDetail, 'loadOrder, autoReceiptMessage, canComplete', {
    getOrder: async orderNo => {
      assert.equal(orderNo, 'ORD-RECEIPT')
      return detail
    },
    getShipments: async () => ({ list: [] }),
  }, {
    useRoute: () => ({ params: { orderNo: 'ORD-RECEIPT' } }),
    useStorefrontI18n: () => translations,
  })
  t.after(stop)

  await page.loadOrder()
  assert.equal(page.autoReceiptMessage.value, '最早自动确认收货时间：2099年1月26日 03:45')
  assert.equal(page.canComplete.value, true)

  detail = { ...detail, status: 'SHIPPED', auto_receipt_waiting_reason: 'DELIVERY' }
  await page.loadOrder(false)
  assert.equal(page.autoReceiptMessage.value, '最早自动确认收货时间：2099年1月26日 03:45')

  detail = { ...detail, status: 'DELIVERED', auto_receipt_waiting_reason: 'AFTER_SALES' }
  await page.loadOrder(false)
  assert.equal(page.autoReceiptMessage.value, '售后处理中，自动确认收货已暂停。')
  assert.equal(page.canComplete.value, true)

  detail = {
    ...detail,
    status: 'SHIPPED',
    auto_receipt_earliest_at: '2020-01-25T19:45:00',
    auto_receipt_waiting_reason: 'DELIVERY',
  }
  await page.loadOrder(false)
  assert.equal(page.autoReceiptMessage.value, '全部包裹送达后自动确认')
  assert.equal(page.canComplete.value, false)

  detail = { ...detail, status: 'COMPLETED', auto_receipt_earliest_at: null, auto_receipt_waiting_reason: null }
  await page.loadOrder(false)
  assert.equal(page.autoReceiptMessage.value, '')

  detail = order('ORD-RECEIPT', { status: 'DELIVERED', payment_status: 'PAID' })
  await page.loadOrder(false)
  assert.equal(page.autoReceiptMessage.value, '')
  assert.equal(page.canComplete.value, true)
})

test('compiled rebuy only adds missing confirmed quantities and reports stock, delisting and unknown results', async t => {
  const source = order('ORD-7', {
    status: 'CANCELLED', payment_status: 'CANCELLED',
    items: [
      { variant_id: 41, sku: 'A', quantity: 2 }, { variant_id: 42, sku: 'B', quantity: 1 },
      { variant_id: 43, sku: 'C', quantity: 1 }, { variant_id: 44, sku: 'D', quantity: 1 },
    ],
  })
  const calls = []
  const cart = new Map([[41, 3], [99, 6]])
  const saved = new Map()
  const storage = { getItem: key => saved.get(key) ?? null, setItem: (key, value) => saved.set(key, value) }
  const state = new Map()
  const { page, stop } = setup(rebuy, 'rebuy, errors', { getOrder: async () => source }, {
    navigator: { locks: { request: (_key, _options, fn) => fn({}) } },
    window: { localStorage: storage, sessionStorage: storage },
    useState: (key, factory) => {
      if (!state.has(key)) state.set(key, vue.ref(factory()))
      return state.get(key)
    },
    useCustomerCart: () => ({
      captureContext: () => ({ customerId: 7 }), isCurrent: () => true, isBusy: vue.ref(false),
      addItem: async (id, quantity) => {
        calls.push([id, quantity])
        if (id === 42) throw { status: 409 }
        if (id === 43) throw { status: 404 }
        cart.set(id, (cart.get(id) ?? 0) + quantity)
        if (id === 44) throw { status: 503 }
        return { customer_id: 7 }
      },
    }),
    useRouter: () => ({ push: () => assert.fail('partial restoration keeps feedback visible') }),
  }, { order: source })
  t.after(stop)

  await Promise.all([page.rebuy(), page.rebuy()])
  assert.deepEqual(Array.from(page.errors.value), ['orderRebuy.stockSku:B', 'orderRebuy.unavailableSku:C', 'orderRebuy.unverifiedSku:D'])
  await page.rebuy()
  assert.deepEqual(calls, [[41, 2], [42, 1], [43, 1], [44, 1], [42, 1], [43, 1]])
  assert.deepEqual([...cart], [[41, 5], [99, 6], [44, 1]])
  assert.deepEqual(JSON.parse(saved.get('pelissa-order-rebuy:7:ORD-7')), { 41: 'restored', 44: 'unverified' })
})

test('all three storefront locales cover the order filters, refund history and cart restoration', () => {
  for (const locale of ['en-US', 'ru-RU', 'zh-CN']) {
    const source = readFileSync(new URL(`../i18n/locales/${locale}/account.ts`, import.meta.url), 'utf8')
    const messages = vm.runInNewContext(source.replace('export default ', ''), { defineI18nLocale: factory => factory() })
    for (const key of Object.keys(customerOrder.customerOrderFilters)) assert.ok(messages.accountOrders.filters[key], `${locale}/${key}`)
    for (const key of ['title', 'refunded', 'remaining', 'amountUnavailable', 'lastAvailable']) assert.ok(messages.orderRefundHistory[key], `${locale}/${key}`)
    for (const key of ['action', 'alreadyRunning', 'stockSku', 'unavailableSku', 'unverifiedSku']) assert.ok(messages.orderRebuy[key], `${locale}/${key}`)
    assert.ok(messages.orderFulfillment.unshipped, locale)
  }
})
