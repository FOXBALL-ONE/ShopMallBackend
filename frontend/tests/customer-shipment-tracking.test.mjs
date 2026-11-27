import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import test from 'node:test'
import vm from 'node:vm'
import ts from 'typescript'
import * as vue from 'vue'
import * as customerOrder from '../app/utils/customer-order.ts'
import * as customerDisplay from '../app/utils/customer-display.ts'
import { customerRequestDetails, customerRequestMessage } from '../app/composables/useCustomerAccountApi.ts'

const require = createRequire(import.meta.url)
const { parse, compileScript, compileTemplate } = require('vue/compiler-sfc')
const session = { userId: vue.ref(7), requireSignIn: async () => 7 }
const sourceFile = 'pages/account/logistics.vue'

const order = (orderNo, fields = {}) => ({
  id: Number(orderNo.replace(/\D/g, '')) || 1,
  order_no: orderNo,
  customer_id: 7,
  status: 'SHIPPED',
  payment_status: 'PAID',
  items: [],
  created_at: '2026-11-27T08:00:00',
  shipping_address: {
    name: 'Customer', phone: '555', country: 'US', state_or_province: 'CA', city: 'San Jose',
    district: 'Downtown', postal_code: '95113', address1: '1 Market Street', address2: null,
    company: null, delivery_instructions: null,
  },
  ...fields,
})

const shipment = (shipmentNo, fields = {}) => ({
  shipment_no: shipmentNo,
  order_no: 'ORDER-1',
  carrier: 'UPS',
  tracking_no: shipmentNo,
  tracking_url: null,
  status: 'IN_TRANSIT',
  shipped_at: '2026-11-27T08:00:00Z',
  delivered_at: null,
  last_track_status: null,
  last_track_location: null,
  last_track_at: null,
  items: [],
  tracks: [],
  ...fields,
})

function compile() {
  const source = readFileSync(new URL(`../app/${sourceFile}`, import.meta.url), 'utf8')
    .replace('</script>', '\ndefineExpose({ loadLogistics, selectShipment, selectedShipment, shipments, historyError, shipmentError, showEmpty, showShipmentSelector, hasTrackingException, safeTrackingUrl })\n</script>')
  const { descriptor, errors } = parse(source, { filename: sourceFile })
  assert.deepEqual(errors, [])
  const script = compileScript(descriptor, { id: sourceFile })
  const template = compileTemplate({
    filename: sourceFile,
    source: descriptor.template.content,
    id: sourceFile,
    compilerOptions: { bindingMetadata: script.bindings, expressionPlugins: ['typescript'] },
  })
  assert.deepEqual(template.errors, [])
  return script.content
}

function setup(api, query = {}) {
  const source = compile().replaceAll('import.meta.server', 'false').replaceAll('import.meta.client', 'true')
  const module = { exports: {} }
  const route = { query: vue.reactive({ ...query }) }
  const router = { push: async () => undefined }
  const i18n = {
    t: key => key,
    orderStatusLabel: value => value,
    formatDate: String,
  }
  const imports = {
    vue: { ...vue, onMounted() {}, onBeforeUnmount() {} },
    '~/utils/customer-display': customerDisplay,
    '~/utils/customer-order': customerOrder,
    '~/composables/useStorefrontI18n': { useStorefrontI18n: () => i18n },
    '~/composables/useCustomerAccountApi': {
      useCustomerAccountApi: () => api, customerRequestDetails, customerRequestMessage,
    },
  }
  vm.runInNewContext(ts.transpileModule(source, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  }).outputText, {
    module,
    exports: module.exports,
    require: path => imports[path] ?? require(path),
    definePageMeta() {},
    useHead() {},
    useCustomerSession: () => session,
    useCustomerAccountApi: () => api,
    useStorefrontI18n: () => i18n,
    useRoute: () => route,
    useRouter: () => router,
    ...globalThis,
    URL,
  })
  const scope = vue.effectScope()
  let page
  scope.run(() => module.exports.default.setup({}, { expose: value => { page = value } }))
  return { page, stop: () => scope.stop() }
}

const tick = () => new Promise(resolve => setImmediate(resolve))
const apiBase = {
  getProfile: async () => ({ id: 7 }),
  getOrder: async orderNo => order(orderNo),
  trackShipment: async () => shipment('TRACKED'),
}

test('does not show an empty delivery history while shipments are loading', async t => {
  let resolveShipments
  const api = {
    ...apiBase,
    getOrders: async () => ({ list: [order('ORDER-1')] }),
    getShipments: () => new Promise(resolve => { resolveShipments = resolve }),
  }
  const { page, stop } = setup(api)
  t.after(stop)
  const load = page.loadLogistics()
  await tick()
  assert.equal(page.showEmpty.value, false)
  resolveShipments({ list: [] })
  await load
  assert.equal(page.showEmpty.value, true)
})

test('carrier tracking links only accept absolute HTTP or HTTPS URLs', t => {
  const { page, stop } = setup(apiBase)
  t.after(stop)
  assert.equal(page.safeTrackingUrl('https://carrier.example/track'), 'https://carrier.example/track')
  assert.equal(page.safeTrackingUrl('/track'), null)
  assert.equal(page.safeTrackingUrl('javascript:alert(1)'), null)
})

test('a missing or 404 deep-linked parcel stays unavailable while confirmed siblings remain selectable', async () => {
  for (const mode of ['absent', '404']) {
    const first = shipment('PARCEL-A')
    const second = shipment('PARCEL-B')
    const api = {
      ...apiBase,
      getOrders: async () => ({ list: [order('ORDER-1')] }),
      getShipments: async () => ({ list: mode === 'absent' ? [second] : [first, second] }),
      getShipment: async (_orderNo, shipmentNo) => {
        if (mode === '404' && shipmentNo === 'PARCEL-A') throw { statusCode: 404 }
        return second
      },
    }
    const { page, stop } = setup(api, { order_no: 'ORDER-1', shipment_no: 'PARCEL-A' })
    await page.loadLogistics()
    await tick()
    await tick()
    assert.equal(page.selectedShipment.value, null, mode)
    assert.equal(page.shipments.value.some(item => item.shipment_no === 'PARCEL-B'), true, mode)
    assert.equal(page.shipmentError.value, 'unavailable', mode)
    assert.equal(page.showShipmentSelector.value, true, mode)
    stop()
  }
})

test('partial shipment reads stay distinct from an actually empty history', async () => {
  const api = {
    ...apiBase,
    getOrders: async () => ({ list: [order('ORDER-1'), order('ORDER-2')] }),
    getShipments: async orderNo => {
      if (orderNo === 'ORDER-2') throw { statusCode: 503 }
      return { list: [shipment('PARCEL-A')] }
    },
    getShipment: async () => shipment('PARCEL-A'),
  }
  const { page, stop } = setup(api)
  await page.loadLogistics()
  await tick()
  assert.equal(page.historyError.value, 'partial')
  assert.equal(page.shipments.value.length, 1)
  assert.equal(page.selectedShipment.value.shipment_no, 'PARCEL-A')
  stop()
})

test('cancelled orders with a shipment remain in the logistics history query', () => {
  assert.equal(customerOrder.customerOrderMayHaveShipments({ status: 'CANCELLED', shipped_at: '2026-11-27T08:00:00Z' }), true)
  assert.equal(customerOrder.logisticsOrderStatuses.includes('CANCELLED'), true)
})

test('latest normalized exception is prominent and addresses include the district', () => {
  const value = shipment('PARCEL-A', {
    tracks: [
      { carrier_event_id: 'old', normalized_status: 'IN_TRANSIT', occurred_at: '2026-11-27T08:00:00Z' },
      { carrier_event_id: 'new', normalized_status: 'EXCEPTION', occurred_at: '2026-11-27T09:00:00Z' },
    ],
  })
  assert.equal(customerOrder.customerShipmentHasTrackingException(value), true)
  assert.match(customerOrder.customerOrderShippingAddressLine(order('ORDER-1').shipping_address), /Downtown/)
  assert.match(readFileSync(new URL('../app/pages/account/logistics.vue', import.meta.url), 'utf8'), /exceptionSummary/)
  assert.match(readFileSync(new URL('../app/pages/orders/[orderNo]/index.vue', import.meta.url), 'utf8'), /exceptionSummary/)
  for (const locale of ['en-US', 'zh-CN', 'ru-RU']) {
    const source = readFileSync(new URL(`../i18n/locales/${locale}/account.ts`, import.meta.url), 'utf8')
    assert.match(source, /exceptionSummary/)
    assert.match(source, /partial:/)
  }
})

test('a late detail response cannot replace a newer parcel selection', async () => {
  let resolveA
  let resolveB
  const api = {
    ...apiBase,
    getShipment: (_orderNo, shipmentNo) => new Promise(resolve => {
      if (shipmentNo === 'PARCEL-A') resolveA = resolve
      else resolveB = resolve
    }),
  }
  const { page, stop } = setup(api, { order_no: 'ORDER-1' })
  const first = shipment('PARCEL-A')
  const second = shipment('PARCEL-B')
  const firstRead = page.selectShipment('ORDER-1', 'PARCEL-A', first)
  const secondRead = page.selectShipment('ORDER-1', 'PARCEL-B', second)
  resolveB(second)
  await secondRead
  resolveA(first)
  await firstRead
  assert.equal(page.selectedShipment.value.shipment_no, 'PARCEL-B')
  stop()
})
