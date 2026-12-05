import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import { fileURLToPath } from 'node:url'
import vm from 'node:vm'
import test from 'node:test'

// 使用 Vue 响应式状态和 HTTP 模拟执行页面与 API 代码。
// 可直接通过 node --test tests/ 运行。
const root = new URL('../app/', import.meta.url)
const require = createRequire(import.meta.url)
const ts = require('typescript')
const vue = require('vue')
const deferred = () => {
  let resolve, reject
  const promise = new Promise((yes, no) => { resolve = yes; reject = no })
  return { promise, resolve, reject }
}

function load(relative, { api = {}, shipmentApi = {}, http = {}, expose = '', route = { query: {} }, router = null, confirmDelete = () => {} } = {}) {
  let source = readFileSync(new URL(relative, root), 'utf8')
  if (relative.endsWith('.vue')) source = source.match(/<script setup lang="ts">([\s\S]*?)<\/script>/)[1]
  const code = ts.transpileModule(`${source}\n${expose ? `exports.exposed = { ${expose} };` : ''}`, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  }).outputText
  const messages = [], navigations = []
  const message = Object.fromEntries(['error', 'warning', 'success', 'info'].map(
    key => [key, text => messages.push({ type: key, text })],
  ))
  const scope = vue.effectScope()
  const exports = {}
  const context = {
    exports, FormData, URLSearchParams, console,
    definePageMeta() {}, useOrderApi: () => api, usePaymentTaskApi: () => api, useShipmentApi: () => shipmentApi,
    useRuntimeConfig: () => ({ public: {} }), useHttp: () => http,
    useRoute: () => route, navigateTo: value => navigations.push(value),
    useRouter: () => router || { replace: async () => {} },
    useDeleteConfirmation: () => ({ confirmDeleteRequest: confirmDelete }),
    require: name => {
      if (name === 'vue') return { ...vue, onMounted() {} }
      if (name === 'naive-ui') return { useMessage: () => message, NButton: { name: 'NButton' }, NTag: { name: 'NTag' }, NTooltip: { name: 'NTooltip' } }
      if (name === '@lucide/vue') return {}
      if (name.startsWith('~/')) return load(`${name.slice(2)}.ts`).exports
      throw new Error(`Unexpected import: ${name}`)
    },
  }
  scope.run(() => vm.runInNewContext(code, context, { filename: fileURLToPath(new URL(relative, root)) }))
  return { ...exports.exposed, exports, messages, navigations, route, router, stop: () => scope.stop() }
}

const order = (overrides = {}) => ({
  id: 7, order_no: 'ORDER-7', customer_username: 'customer',
  status: 'PENDING_PAYMENT', payment_status: 'PROCESSING',
  payment_intent_id: 'pi_example', stripe_checkout_session_id: null,
  fulfillment_pending: false, can_delete: false, can_permanently_delete: false, deletion_block_reason: null,
  total_amount: '12.50', currency: 'USD', ...overrides,
})
const payment = (overrides = {}) => ({
  order_no: 'ORDER-7', order_status: 'PAID', payment_status: 'PAID',
  provider: 'stripe', provider_status: 'SUCCEEDED', amount: '12.50',
  currency: 'USD', amount_matches_order: true, ...overrides,
})
const shipmentOptions = (overrides = {}) => ({
  can_create: true, can_dispatch: true, block_reason: null,
  carriers: [{ carrier_code: '4px', requires_tracking_no: false }, { carrier_code: 'manual', requires_tracking_no: true }],
  ...overrides,
})

test('split shipment creation keeps the loaded order and submits only once while pending', async t => {
  const creation = deferred()
  const submissions = []
  const page = load('pages/shipments/index.vue', {
    expose: 'openCreate, submitCreate, orderNo',
    route: { query: { order_no: 'ORDER-7' } },
    api: { orderOptions: async () => shipmentOptions(), detail: async () => ({ ...order({
      status: 'SHIPPED', payment_status: 'PAID', fulfillment_pending: true,
    }), items: [{ id: 42, remaining_quantity: 2, product_snapshot: '{}' }] }) },
    shipmentApi: {
      orderOptions: async () => shipmentOptions(),
      create: async (orderNo, payload) => {
        submissions.push([orderNo, Array.from(payload.order_item_ids), Array.from(payload.quantities)])
        return creation.promise
      },
      listAll: async () => ({ list: [], pagination: { total_pages: 1, total_items: 0 } }),
    },
  })
  t.after(page.stop)
  await page.openCreate()
  page.orderNo.value = 'ORDER-8'
  const pending = page.submitCreate()
  const duplicate = page.submitCreate()
  creation.resolve({ shipment: { shipment_no: 'SHIP-7' } })
  await Promise.all([pending, duplicate])
  assert.deepEqual(submissions, [['ORDER-7', [42], [2]]])
})

test('shipment creation rejects delivered orders and fully allocated split orders', async t => {
  let detail = order({ status: 'DELIVERED', payment_status: 'PAID', items: [{ id: 42, remaining_quantity: 2 }] })
  let options = shipmentOptions({ can_create: false, block_reason: '订单未付款' })
  const page = load('pages/shipments/index.vue', {
    expose: 'openCreate, createOpen',
    route: { query: { order_no: 'ORDER-7' } },
    api: { detail: async () => detail },
    shipmentApi: { orderOptions: async () => options },
  })
  t.after(page.stop)
  await page.openCreate()
  assert.equal(page.createOpen.value, false)
  assert.match(page.messages.at(-1).text, /订单未付款/)

  detail = order({ status: 'SHIPPED', payment_status: 'PAID', items: [{ id: 42, remaining_quantity: 0 }] })
  options = shipmentOptions()
  await page.openCreate()
  assert.equal(page.createOpen.value, false)
  assert.match(page.messages.at(-1).text, /已无可分配的待发商品行/)
})

test('shipment create target stays bound to submitted order criteria', async t => {
  const details = []
  const routeUpdates = []
  const page = load('pages/shipments/index.vue', {
    expose: 'openCreate, orderNo, submittedCriteria, resetSearch',
    route: { query: { order_no: 'ORDER-7' } },
    router: { replace: async value => routeUpdates.push(value) },
    api: { detail: async no => {
      details.push(no)
      return { ...order({ status: 'SHIPPED' }), order_no: no, items: [{ id: 42, remaining_quantity: 1 }] }
    } },
    shipmentApi: {
      orderOptions: async () => shipmentOptions(),
      listAll: async () => ({ list: [], pagination: { total_pages: 1, total_items: 0 } }),
    },
  })
  t.after(page.stop)
  page.orderNo.value = 'ORDER-8'
  await page.openCreate()
  assert.deepEqual(details, ['ORDER-7'])
  assert.equal(page.submittedCriteria.value.order_no, 'ORDER-7')
  await page.resetSearch()
  assert.equal(page.submittedCriteria.value.order_no, undefined)
  assert.equal(routeUpdates.at(-1).query.order_no, undefined)
})

test('late shipment options cannot open a create window after the query target changes', async t => {
  const options = deferred()
  const details = []
  const page = load('pages/shipments/index.vue', {
    expose: 'openCreate, orderNo, createOpen, resetSearch',
    route: { query: { order_no: 'ORDER-7' } },
    api: { detail: async no => {
      details.push(no)
      return { ...order({ status: 'SHIPPED' }), order_no: no, items: [{ id: 42, remaining_quantity: 1 }] }
    } },
    shipmentApi: {
      orderOptions: () => options.promise,
      listAll: async () => ({ list: [], pagination: { total_pages: 1, total_items: 0 } }),
    },
  })
  t.after(page.stop)
  const pending = page.openCreate()
  await page.resetSearch()
  options.resolve(shipmentOptions())
  await pending
  assert.equal(page.createOpen.value, false)
  assert.deepEqual(details, [])
})

test('shipment list uses submitted criteria, page totals and clamps a deleted final page', async t => {
  const calls = []
  const row = { shipment: { shipment_no: 'SHIP-1', status: 'LABEL_CREATED', items: [] } }
  const page = load('pages/shipments/index.vue', {
    expose: 'loadShipments, pagination, shipmentSummary, shipments, submittedCriteria',
    api: {},
    shipmentApi: { listAll: async query => {
      calls.push({ ...query })
      return query.page === 4
        ? { list: [], pagination: { total_pages: 2, total_items: 26 } }
        : { list: [row], pagination: { total_pages: 2, total_items: 26 } }
    } },
  })
  t.after(page.stop)
  page.submittedCriteria.value = { order_no: 'ORDER-SUBMITTED', status: 'LABEL_CREATED' }
  page.pagination.page = 4
  await page.loadShipments()
  assert.deepEqual(calls, [
    { order_no: 'ORDER-SUBMITTED', status: 'LABEL_CREATED', page: 4, size: 25 },
    { order_no: 'ORDER-SUBMITTED', status: 'LABEL_CREATED', page: 2, size: 25 },
  ])
  assert.equal(page.pagination.page, 2)
  assert.equal(page.shipmentSummary.value.total, 26)
  assert.equal(page.shipmentSummary.value.readyToDispatch, 1)
})

test('archived remote labels retain shipments in the list and confirmation workflow', async t => {
  const dialogs = []
  const deletions = []
  const page = load('pages/shipments/index.vue', {
    expose: 'columns, canDeleteShipment, shipmentDeletionBlockReason, confirmDeleteShipment',
    confirmDelete: dialog => dialogs.push(dialog),
    shipmentApi: {
      deleteShipment: async shipmentNo => { deletions.push(['archive', shipmentNo]) },
      permanentlyDeleteShipment: async shipmentNo => { deletions.push(['purge', shipmentNo]) },
      listAll: async () => ({ list: [], pagination: { page: 1, size: 20, total_items: 0, total_pages: 1 } }),
    },
  })
  t.after(page.stop)
  const source = readFileSync(new URL('pages/shipments/index.vue', root), 'utf8')
  assert.match(source, /:disabled="!canDeleteShipment\(selectedShipment\)"/)
  assert.match(source, /\{\{ shipmentDeletionBlockReason\(selectedShipment\) \}\}/)
  assert.match(source, /v-if="hasRemoteLabelEvidence\(selected\)">承运商回传的物流轨迹仍可留档/)

  const shipment = (shipmentNo, fields = {}) => ({ shipment: {
    shipment_no: shipmentNo, status: 'DELETED', carrier: '4px', tracking_no: 'REMOTE-123',
    shipped_at: null, delivered_at: null, ...fields,
  } })
  const renderActions = page.columns.find(column => column.key === 'actions').render
  const remote = shipment('SHIP-REMOTE')
  const listAction = renderActions(remote).children.at(-1)
  assert.match(listAction.props.title, /货权核查/)
  assert.equal(listAction.children[0].props.disabled, true)
  listAction.children[0].props.onClick()
  page.confirmDeleteShipment(remote)
  assert.equal(dialogs.length, 0)
  assert.deepEqual(deletions, [])
  assert.match(page.shipmentDeletionBlockReason(shipment('SHIP-DISPATCHED', {
    carrier: 'manual', shipped_at: '2026-11-26T12:00:00',
  })), /履约记录/)
  assert.equal(page.canDeleteShipment(shipment('SHIP-NO-REMOTE-EVIDENCE', { tracking_no: '  ' })), true)

  const cancelledRemote = shipment('SHIP-REMOTE-CANCELLED', { status: 'CANCELLED' })
  assert.equal(page.canDeleteShipment(cancelledRemote), true)
  page.confirmDeleteShipment(cancelledRemote)
  await dialogs.at(-1).onConfirm()
  const archivedManual = shipment('SHIP-MANUAL', { carrier: 'manual' })
  assert.equal(page.canDeleteShipment(archivedManual), true)
  page.confirmDeleteShipment(archivedManual)
  await dialogs.at(-1).onConfirm()
  assert.deepEqual(deletions, [['archive', 'SHIP-REMOTE-CANCELLED'], ['purge', 'SHIP-MANUAL']])
})

test('shipment recovery binds reason, respects pending/cancelled metadata and surfaces failures', async t => {
  const calls = []
  let state = { retryable: true, task_status: 'NEEDS_REPLAY', last_error_code: 'REMOTE_TIMEOUT', task_type: 'SHIPMENT_LABEL_REQUESTED' }
  const page = load('pages/shipments/index.vue', {
    expose: 'openAction, submitAction, actionForm, actionShipment, actionType, actionOpen',
    shipmentApi: {
      get: async () => ({ shipment: { shipment_no: 'SHIP-1', order_no: 'ORDER-1', status: 'LABEL_PENDING' } }),
      recovery: async () => state,
      retryRecovery: async (no, payload) => {
        calls.push([no, payload])
        state = calls.length === 1
          ? { retryable: false, task_status: 'PENDING', last_error_code: null, task_type: 'SHIPMENT_LABEL_REQUESTED' }
          : { retryable: false, task_status: 'CANCELLED', last_error_code: 'CANCELLED', task_type: 'SHIPMENT_LABEL_REQUESTED' }
        return state
      },
      listAll: async () => ({ list: [], pagination: { total_pages: 1, total_items: 0 } }),
    },
  })
  t.after(page.stop)
  const row = { shipment: { shipment_no: 'SHIP-1', order_no: 'ORDER-1', status: 'LABEL_PENDING' } }
  await page.openAction('recovery', row)
  page.actionForm.reason = '核对远程承运商状态后重试'
  await page.submitAction()
  assert.equal(calls.length, 1)
  assert.equal(calls[0][0], 'SHIP-1')
  assert.equal(calls[0][1].reason, '核对远程承运商状态后重试')
  assert.equal(page.actionOpen.value, false)
  assert.match(page.messages.at(-1).text, /仍在后台处理中/)

  state = { retryable: true, task_status: 'NEEDS_REPLAY', last_error_code: null, task_type: 'SHIPMENT_CANCEL_REQUESTED' }
  await page.openAction('recovery', row)
  page.actionForm.reason = ' '.repeat(201)
  await page.submitAction()
  assert.equal(calls.length, 1)
  assert.match(page.messages.at(-1).text, /1–200 个字符/)

  page.actionForm.reason = '再次核对后重试'
  await page.submitAction()
  assert.equal(calls.length, 2)
  assert.match(page.messages.at(-1).text, /已取消/)
})

test('shipment recovery dialog keeps manual mail review links usable and prevents a retry', async t => {
  const row = { shipment: { shipment_no: 'SHIP-53', order_no: 'ORDER-53', status: 'IN_TRANSIT' } }
  const pendingReview = {
    retryable: false,
    task_status: 'NEEDS_REPLAY',
    last_error_code: 'OUTBOX_MAIL_DELIVERY_UNCERTAIN',
    task_type: 'SHIPMENT_DISPATCHED',
    mail_review_task_ids: [53, 42],
  }
  const reads = []
  const retries = []
  let state = pendingReview
  const page = load('pages/shipments/index.vue', {
    expose: 'openAction, submitAction, actionForm, actionOpen, actionShipment, actionRecoveryBlocked, mailReviewLinks, openRecoveryMailTask',
    shipmentApi: {
      get: async () => row,
      recovery: async shipmentNo => { reads.push(shipmentNo); return state },
      retryRecovery: async shipmentNo => {
        retries.push(shipmentNo)
        state = pendingReview
        throw new Error('发货邮件需核对外部记录')
      },
    },
  })
  t.after(page.stop)

  await page.openAction('recovery', row)
  assert.deepEqual(reads, ['SHIP-53'])
  assert.equal(page.actionOpen.value, true)
  assert.equal(page.actionShipment.value.shipment.shipment_no, 'SHIP-53')
  assert.equal(page.actionRecoveryBlocked.value, true)
  page.actionForm.reason = '先核对发件记录'
  await page.submitAction()
  assert.deepEqual(retries, [])
  assert.deepEqual(Array.from(page.mailReviewLinks.value, link => link.taskId), [53, 42])
  await page.openRecoveryMailTask(page.mailReviewLinks.value[1].to)
  assert.equal(page.actionOpen.value, false)
  assert.equal(page.navigations[0].path, '/payment-tasks')
  assert.equal(page.navigations[0].query.task_id, '42')

  state = { ...pendingReview, retryable: true, mail_review_task_ids: [] }
  await page.openAction('recovery', row)
  page.actionForm.reason = '重试已确认未发送的邮件'
  await page.submitAction()
  assert.deepEqual(retries, ['SHIP-53'])
  assert.equal(reads.length, 4)
  assert.equal(page.actionOpen.value, true)
  assert.equal(page.actionRecoveryBlocked.value, true)
  assert.equal(page.mailReviewLinks.value[0].to.query.task_id, '53')
})

test('shipment API uses and validates authoritative logistics and recovery wire shapes', async () => {
  const calls = []
  const responses = [
    { can_create: true, can_dispatch: false, block_reason: '存在争议', carriers: [{ carrier_code: '4px', requires_tracking_no: false }] },
    { retryable: false, task_status: 'PENDING', last_error_code: null, task_type: 'SHIPMENT_LABEL_REQUESTED', mail_review_task_ids: [53, 42] },
    { retryable: false, task_status: 'CANCELLED', last_error_code: 'CANCELLED', task_type: 'SHIPMENT_LABEL_REQUESTED' },
    { retryable: false, mail_review_task_ids: [0] },
  ]
  const { exports } = load('composables/useShipmentApi.ts', { http: {
    get: async (...args) => { calls.push(['get', ...args]); return responses.shift() },
    post: async (...args) => { calls.push(['post', ...args]); return responses.shift() },
  } })
  const api = exports.useShipmentApi()
  assert.deepEqual(await api.orderOptions('ORD /1'), {
    can_create: true, can_dispatch: false, block_reason: '存在争议',
    carriers: [{ carrier_code: '4px', requires_tracking_no: false }],
  })
  assert.deepEqual(await api.recovery('SHIP /1'), {
    retryable: false, task_status: 'PENDING', last_error_code: null, task_type: 'SHIPMENT_LABEL_REQUESTED', mail_review_task_ids: [53, 42],
  })
  assert.deepEqual(await api.retryRecovery('SHIP /1', { reason: '人工核对后重试' }), {
    retryable: false, task_status: 'CANCELLED', last_error_code: 'CANCELLED', task_type: 'SHIPMENT_LABEL_REQUESTED',
  })
  assert.equal(calls[0][1], '/orders/ORD%20%2F1/shipment-options')
  assert.equal(calls[1][1], '/shipments/SHIP%20%2F1/recovery')
  assert.equal(calls[2][1], '/shipments/SHIP%20%2F1/recovery')
  assert.deepEqual(calls[2][2], { reason: '人工核对后重试' })
  await assert.rejects(() => api.recovery('SHIP /1'), /物流任务状态不完整/)
})

test('manual delivery without shipped_at omits operator-selected occurred_at', async t => {
  const deliveries = []
  const page = load('pages/shipments/index.vue', {
    expose: 'openAction, submitAction, actionForm',
    shipmentApi: {
      get: async () => ({ shipment: { shipment_no: 'SHIP-M', order_no: 'ORDER-M', carrier: 'manual', status: 'LABEL_CREATED', shipped_at: null } }),
      markDelivered: async (_no, payload) => {
        deliveries.push(payload)
        return { shipment: { shipment_no: 'SHIP-M', order_no: 'ORDER-M', carrier: 'manual', status: 'DELIVERED', items: [] } }
      },
      listAll: async () => ({ list: [], pagination: { total_pages: 1, total_items: 0 } }),
    },
  })
  t.after(page.stop)
  await page.openAction('delivered', { shipment: { shipment_no: 'SHIP-M', order_no: 'ORDER-M', carrier: 'manual', status: 'LABEL_CREATED', shipped_at: null } })
  page.actionForm.reason = '已与收件人确认交付'
  page.actionForm.occurredAt = Date.now() - 60000
  await page.submitAction()
  assert.equal(deliveries.length, 1)
  assert.equal(deliveries[0].occurred_at, undefined)
})

test('the fulfillment filter persists across API pages and distinguishes split orders', async t => {
  const queries = []
  const pending = order({ status: 'PAID', fulfillment_pending: true })
  const split = order({ id: 8, order_no: 'ORDER-8', status: 'SHIPPED', fulfillment_pending: true })
  const page = load('pages/orders/index.vue', {
    expose: 'filters, pagination, searchOrders, changePage, resetFilters, orders, columns, pageStats, fulfillmentLabel',
    api: {
      list: async query => {
        queries.push({ ...query })
        return { list: [query.page === 1 ? pending : split], pagination: { count: 2 } }
      },
    },
  })
  t.after(page.stop)
  page.pagination.page = 2
  page.filters.fulfillmentPending = true
  await page.searchOrders()
  assert.equal(page.fulfillmentLabel(page.orders.value[0]), '待发货')
  assert.equal(page.pageStats.value.splitAwaitingShipment, 0)
  await page.changePage(2)
  assert.equal(page.orders.value[0].order_no, 'ORDER-8')
  assert.equal(page.pageStats.value.awaitingShipment, 1)
  assert.equal(page.pageStats.value.splitAwaitingShipment, 1)
  const statusCell = page.columns.find(column => column.key === 'status').render(page.orders.value[0])
  assert.equal(statusCell.children[1].children.default(), '拆单待发')
  const actionCell = page.columns.find(column => column.key === 'actions').render(page.orders.value[0])
  actionCell.children[2].props.onClick()
  assert.equal(page.navigations[0].path, '/shipments')
  assert.equal(page.navigations[0].query.order_no, 'ORDER-8')
  assert.equal(page.fulfillmentLabel({ ...split, fulfillment_pending: false }), '')
  await page.resetFilters()
  assert.deepEqual(queries, [
    { page: 1, size: 25, fulfillment_pending: true },
    { page: 2, size: 25, fulfillment_pending: true },
    { page: 1, size: 25 },
  ])
})

test('delivered and completed have separate stages and closed branches have no active fulfillment step', t => {
  const page = load('pages/orders/index.vue', { expose: 'orderFlowSteps, orderFlowBranch, selectedOrder, statusLabel' })
  t.after(page.stop)
  assert.equal(page.statusLabel('DELIVERED'), '已送达')
  assert.equal(page.statusLabel('COMPLETED'), '已结单')
  assert.equal(page.orderFlowSteps.DELIVERED, 4)
  assert.equal(page.orderFlowSteps.COMPLETED, 5)
  for (const status of ['REFUNDING', 'REFUNDED', 'CANCELLED', 'DELETED']) {
    assert.equal(page.orderFlowSteps[status], undefined)
    page.selectedOrder.value = order({ status })
    assert.equal(page.orderFlowBranch.value.label, page.statusLabel(status))
  }
  page.selectedOrder.value = order({ status: 'SHIPPED', payment_status: 'REFUND_FAILED' })
  assert.equal(page.orderFlowBranch.value.label, '退款失败')
  page.selectedOrder.value = order({ status: 'CANCELLED', payment_status: 'REFUNDING' })
  assert.equal(page.orderFlowBranch.value.label, '退款中')
  page.selectedOrder.value = order({ status: 'DELIVERED', payment_status: 'PAID' })
  assert.equal(page.orderFlowBranch.value, null)
  const source = readFileSync(new URL('pages/orders/index.vue', root), 'utf8')
  assert.match(source, /v-if="orderFlowBranch"[\s\S]*v-else-if="orderFlowSteps\[selectedOrder.status\]"/)
  assert.match(source, /<NStep title="待付款" \/>\s*<NStep title="已付款" \/>\s*<NStep title="已发货" \/>\s*<NStep title="已送达" \/>\s*<NStep title="已结单" \/>/)
})

test('deletion uses server capabilities and rechecks the confirmed action before mutating', async t => {
  const calls = [], dialogs = []
  const refundable = order({ status: 'REFUNDED', payment_status: 'REFUNDED', can_delete: true })
  const archived = order({ status: 'DELETED', payment_status: 'REFUNDED', can_permanently_delete: true })
  let detail = refundable
  const page = load('pages/orders/index.vue', {
    expose: 'confirmDelete, canDeleteOrder, orderDeletionReason, columns',
    confirmDelete: dialog => dialogs.push(dialog),
    api: {
      detail: async orderNo => { calls.push(['detail', orderNo]); return detail },
      deleteOrder: async orderNo => { calls.push(['delete', orderNo]) },
      permanentlyDeleteOrder: async orderNo => { calls.push(['permanent', orderNo]) },
      list: async () => ({ list: [], pagination: { count: 1 } }),
    },
  })
  t.after(page.stop)
  const delivered = order({ status: 'DELIVERED', payment_status: 'PAID', deletion_block_reason: '已送达的订单需由顾客确认完成后才能归档' })
  assert.equal(page.canDeleteOrder(delivered), false)
  const actionCell = page.columns.find(column => column.key === 'actions').render(delivered)
  const tooltip = actionCell.children.at(-1)
  assert.equal(tooltip.children.default(), delivered.deletion_block_reason)
  assert.equal(tooltip.children.trigger().children[0].props.disabled, true)
  page.confirmDelete(delivered)
  assert.equal(dialogs.length, 0)
  assert.equal(page.messages.at(-1).text, delivered.deletion_block_reason)

  for (const restricted of [
    order({ status: 'REFUNDED', payment_status: 'REFUND_FAILED', deletion_block_reason: '订单支付或退款尚未结算，不能删除，请先完成资金处理' }),
    order({ status: 'DELETED', payment_status: 'REFUNDED', deletion_block_reason: '订单已有履约历史，不能永久删除' }),
    order({ status: 'DELETED', payment_status: 'REFUNDED', deletion_block_reason: '订单有关联渠道支付或退款记录，需保留用于资金对账' }),
    order({ status: 'DELETED', payment_status: 'REFUNDED', deletion_block_reason: '订单仍有未结案的付款或退款邮件，需保留至通知处理完成' }),
    order({ status: 'DELETED', payment_status: 'CANCELLED', deletion_block_reason: '订单仍有关联运单。请在运单管理中查看删除资格。已有发货、签收或远程面单证据的运单及关联订单需保留' }),
    order({ status: 'CANCELLED', payment_status: 'PAID', deletion_block_reason: '订单支付或退款尚未结算，不能删除，请先完成资金处理' }),
  ]) {
    page.confirmDelete(restricted)
    assert.equal(dialogs.length, 0)
    assert.equal(page.messages.at(-1).text, restricted.deletion_block_reason)
  }
  const missingCapability = { ...refundable }
  delete missingCapability.can_delete
  page.confirmDelete(missingCapability)
  assert.equal(dialogs.length, 0)
  assert.match(page.messages.at(-1).text, /暂未取得删除许可/)
  assert.deepEqual(calls, [])

  page.confirmDelete(refundable)
  assert.equal(dialogs.at(-1).positiveText, '删除')
  await dialogs.at(-1).onConfirm()
  assert.deepEqual(calls.splice(0), [['detail', 'ORDER-7'], ['delete', 'ORDER-7']])

  detail = archived
  page.confirmDelete(refundable)
  await dialogs.at(-1).onConfirm()
  assert.deepEqual(calls.splice(0), [['detail', 'ORDER-7']])
  assert.match(page.messages.at(-1).text, /订单状态已变化/)

  detail = { ...archived, can_permanently_delete: false, deletion_block_reason: '订单仍有关联售后工单，不能永久删除' }
  page.confirmDelete(archived)
  assert.equal(dialogs.at(-1).positiveText, '永久删除')
  await dialogs.at(-1).onConfirm()
  assert.deepEqual(calls.splice(0), [['detail', 'ORDER-7']])
  assert.equal(page.messages.at(-1).text, detail.deletion_block_reason)

  detail = { ...archived, can_permanently_delete: false, payment_status: 'REFUND_FAILED', deletion_block_reason: '订单支付或退款尚未结算' }
  page.confirmDelete(archived)
  await dialogs.at(-1).onConfirm()
  assert.deepEqual(calls.splice(0), [['detail', 'ORDER-7']])
  assert.equal(page.messages.at(-1).text, detail.deletion_block_reason)

  detail = archived
  page.confirmDelete(archived)
  await dialogs.at(-1).onConfirm()
  assert.deepEqual(calls, [['detail', 'ORDER-7'], ['permanent', 'ORDER-7']])
})

test('a status-only response clears old capabilities when order refresh fails', async t => {
  const detail = order({ status: 'REFUNDED', payment_status: 'REFUND_FAILED', can_delete: true, stripe_refund_id: 're_example' })
  const calls = []
  const page = load('pages/orders/index.vue', {
    expose: 'selectedOrder, selectedOrderDetail, queryRefundStatus, confirmDelete',
    confirmDelete: () => calls.push('confirm'),
    api: {
      queryRefundStatus: async () => ({ order_no: detail.order_no, order_status: 'REFUNDED', payment_status: 'REFUNDING' }),
      detail: async () => { throw new Error('detail unavailable') },
      list: async () => { throw new Error('list unavailable') },
    },
  })
  t.after(page.stop)
  page.selectedOrder.value = { ...detail }
  page.selectedOrderDetail.value = { ...detail }
  await page.queryRefundStatus()
  assert.equal(page.selectedOrder.value.payment_status, 'REFUNDING')
  assert.equal(page.selectedOrderDetail.value.can_delete, false)
  page.confirmDelete(page.selectedOrder.value)
  assert.deepEqual(calls, [])
  assert.match(page.messages.at(-1).text, /暂未取得删除许可/)
})

test('a stale shipment detail cannot replace the current drawer', async t => {
  const first = deferred()
  const page = load('pages/shipments/index.vue', {
    expose: 'openDetail, selectedShipment',
    shipmentApi: { get: async shipmentNo => shipmentNo === 'SHIP-7' ? first.promise : { shipment: { shipment_no: shipmentNo } } },
  })
  t.after(page.stop)
  const pending = page.openDetail({ shipment: { shipment_no: 'SHIP-7' } })
  await page.openDetail({ shipment: { shipment_no: 'SHIP-8' } })
  first.resolve({ shipment: { shipment_no: 'SHIP-7' } })
  await pending
  assert.equal(page.selectedShipment.value.shipment.shipment_no, 'SHIP-8')
})

test('order API offers parameter-free reconciliation and no manual status mutation', async () => {
  const calls = []
  const { exports } = load('composables/useOrderApi.ts', { http: { post: async (...args) => calls.push(args) } })
  const api = exports.useOrderApi()
  assert.equal(api.updateStatus, undefined)
  await api.reconcilePayment('ORDER /7')
  assert.equal(calls[0][0], '/orders/ORDER%20%2F7/reconcile-payment')
  assert.equal(calls[0].length, 1, 'must not send status, amount, currency, or a body')
})

test('PROCESSING can reconcile and refresh both order detail and list', async t => {
  const calls = []
  const page = load('pages/orders/index.vue', {
    api: {
      reconcilePayment: async no => { calls.push(['reconcile', no]); return payment() },
      detail: async no => { calls.push(['detail', no]); return order({ status: 'PAID', payment_status: 'PAID' }) },
      list: async () => { calls.push(['list']); return { list: [order({ status: 'PAID', payment_status: 'PAID' })], pagination: { count: 1 } } },
    },
    expose: 'selectedOrder, selectedOrderDetail, loadPaymentStatus, paymentStatus, canQueryPaymentStatus, orders',
  })
  t.after(page.stop)
  page.selectedOrder.value = order()
  page.selectedOrderDetail.value = order()
  assert.equal(page.canQueryPaymentStatus.value, true)
  await page.loadPaymentStatus(true)
  assert.deepEqual(calls.map(call => call[0]).sort(), ['detail', 'list', 'reconcile'])
  assert.equal(page.paymentStatus.value.provider, 'stripe')
  assert.equal(page.selectedOrderDetail.value.payment_status, 'PAID')
  assert.equal(page.orders.value[0].payment_status, 'PAID')
})

test('Alipay can query by merchant order number before a provider trade number exists', async t => {
  const calls = []
  const alipayOrder = order({
    payment_provider: 'alipay', currency: 'CNY', payment_status: 'PENDING_PAYMENT',
    payment_intent_id: null, provider_trade_no: null, merchant_trade_no: 'ORDER-7',
  })
  const startedOrder = { ...alipayOrder, alipay_started_at: '2026-11-22T14:00:00' }
  const paidOrder = { ...startedOrder, status: 'PAID', payment_status: 'PAID', provider_trade_no: 'alipay-trade' }
  const observedPayment = payment({
    provider: 'alipay', payment_provider: 'alipay', currency: 'CNY', query_source: 'ALIPAY_TRADE',
    merchant_trade_no: 'ORDER-7', provider_trade_no: 'alipay-trade', provider_raw_status: 'TRADE_SUCCESS',
  })
  const page = load('pages/orders/index.vue', {
    api: {
      queryPaymentStatus: async () => {
        calls.push('query')
        return observedPayment
      },
      reconcilePayment: async () => { calls.push('reconcile'); return observedPayment },
      detail: async () => { calls.push('detail'); return paidOrder },
      list: async () => { calls.push('list'); return { list: [paidOrder], pagination: { count: 1 } } },
    },
    expose: 'selectedOrder, selectedOrderDetail, loadPaymentStatus, canQueryPaymentStatus, paymentStatus, rawPaymentStatus, paymentQuerySourceLabel',
  })
  t.after(page.stop)
  page.selectedOrderDetail.value = alipayOrder
  assert.equal(page.canQueryPaymentStatus.value, false)
  page.selectedOrder.value = { ...startedOrder }
  page.selectedOrderDetail.value = startedOrder
  assert.equal(page.canQueryPaymentStatus.value, true)

  await page.loadPaymentStatus()
  assert.deepEqual(calls, ['query'])
  assert.equal(page.rawPaymentStatus(page.paymentStatus.value), 'TRADE_SUCCESS')
  assert.equal(page.paymentQuerySourceLabel(page.paymentStatus.value.query_source), '支付宝交易查询')
  assert.equal(page.selectedOrderDetail.value.provider_trade_no, null)
  assert.equal(page.selectedOrderDetail.value.payment_status, 'PENDING_PAYMENT')
  assert.equal(page.selectedOrder.value.payment_status, 'PENDING_PAYMENT')

  await page.loadPaymentStatus(true)
  assert.deepEqual(calls.slice(1).sort(), ['detail', 'list', 'reconcile'])
  assert.equal(page.selectedOrderDetail.value.provider_trade_no, 'alipay-trade')
  assert.equal(page.selectedOrderDetail.value.payment_status, 'PAID')
})

test('Alipay unpaid confirmation sends channel evidence as a form body', async () => {
  const calls = []
  const { exports } = load('composables/useOrderApi.ts', { http: { post: async (...args) => calls.push(args) } })
  const evidence = '商家平台已核对该笔交易从未收款'

  await exports.useOrderApi().confirmAlipayUnpaid('ORDER /7', 'CLOSED_UNPAID', evidence)

  const [path, body, options] = calls[0]
  assert.equal(path, '/orders/ORDER%20%2F7/alipay/confirm-unpaid')
  assert.equal(options.headers['Content-Type'], 'application/x-www-form-urlencoded')
  assert.deepEqual(Object.fromEntries(new URLSearchParams(body)), {
    channel_result: 'CLOSED_UNPAID',
    channel_verified: 'true',
    reason: evidence,
  })
})

test('Alipay unpaid closure requires attestation and valid evidence and refreshes the cancelled order', async t => {
  const pending = order({
    payment_provider: 'alipay', currency: 'CNY', expires_at: '2026-01-01T00:00:00Z',
    alipay_started_at: '2025-12-31T23:30:00', payment_intent_id: null, payment_status: 'PENDING_PAYMENT',
  })
  const closed = payment({
    provider: 'alipay', provider_raw_status: 'TRADE_CLOSED', failure_code: 'ALIPAY_CLOSED_REVIEW',
    order_status: 'PENDING_PAYMENT', payment_status: 'PENDING_PAYMENT',
  })
  const cancelled = { ...pending, status: 'CANCELLED', payment_status: 'CANCELLED' }
  const calls = []
  const page = load('pages/orders/index.vue', {
    api: {
      confirmAlipayUnpaid: async (...args) => {
        calls.push(args)
        return { order_no: pending.order_no, order_status: 'CANCELLED', payment_status: 'CANCELLED' }
      },
      detail: async () => cancelled,
      list: async () => ({ list: [cancelled], pagination: { count: 1 } }),
      queryPaymentStatus: async () => ({ ...closed, failure_code: null, order_status: 'CANCELLED', payment_status: 'CANCELLED' }),
    },
    expose: 'selectedOrder, selectedOrderDetail, paymentStatus, alipayUnpaidForm, alipayUnpaidOpen, alipayUnpaidChannelResult, openAlipayUnpaidConfirmation, submitAlipayUnpaidConfirmation',
  })
  t.after(page.stop)
  page.selectedOrder.value = { ...pending }
  page.selectedOrderDetail.value = { ...pending }
  page.paymentStatus.value = { ...closed, failure_code: 'ALIPAY_CLOSED_PAID_REVIEW' }
  page.openAlipayUnpaidConfirmation()
  assert.equal(page.alipayUnpaidOpen.value, false)

  page.paymentStatus.value = closed
  page.openAlipayUnpaidConfirmation()
  assert.equal(page.alipayUnpaidOpen.value, true)
  await page.submitAlipayUnpaidConfirmation()
  assert.equal(calls.length, 0)

  page.alipayUnpaidForm.verified = true
  page.alipayUnpaidForm.reason = '太短'
  await page.submitAlipayUnpaidConfirmation()
  assert.match(page.alipayUnpaidForm.error, /10 至 200/)
  assert.equal(calls.length, 0)

  const evidence = '商家平台已核对该笔交易从未收款'
  page.alipayUnpaidForm.reason = ` ${evidence} `
  await page.submitAlipayUnpaidConfirmation()

  assert.deepEqual(calls, [['ORDER-7', 'CLOSED_UNPAID', evidence]])
  assert.equal(page.alipayUnpaidOpen.value, false)
  assert.equal(page.selectedOrderDetail.value.status, 'CANCELLED')
  assert.equal(page.paymentStatus.value.payment_status, 'CANCELLED')
})

test('refund status supports Alipay request numbers and the legacy Stripe response', t => {
  const page = load('pages/orders/index.vue', {
    expose: 'selectedOrderDetail, refundStatus, refundRecords, refundAmountCheck, refundPaymentProvider, formatAmount',
  })
  t.after(page.stop)
  page.selectedOrderDetail.value = order({ payment_provider: 'alipay', currency: 'CNY' })
  page.refundStatus.value = {
    payment_provider: 'alipay', provider_refund_id: 'alipay-request', stripe_refund_id: null,
    refund_amount: '12.50', currency: 'CNY', amount_matches_order: true,
  }
  assert.equal(page.refundPaymentProvider.value, 'alipay')
  assert.equal(page.refundRecords.value[0].provider_refund_id, 'alipay-request')
  assert.equal(page.refundAmountCheck.value.type, 'success')
  assert.equal(page.formatAmount('12.50', 'cny'), new Intl.NumberFormat('zh-CN', {
    style: 'currency', currency: 'CNY',
  }).format(12.5))

  page.selectedOrderDetail.value = order()
  page.refundStatus.value = { stripe_refund_id: 're_legacy', refund_amount: '12.50', currency: 'USD' }
  assert.equal(page.refundPaymentProvider.value, 'stripe')
  assert.equal(page.refundRecords.value[0].stripe_refund_id, 're_legacy')
})

test('amount mismatch displays backend verdict and never confirms payment locally', async t => {
  const page = load('pages/orders/index.vue', {
    api: {
      reconcilePayment: async () => payment({ order_status: 'PENDING_PAYMENT', payment_status: 'PROCESSING', amount_matches_order: false }),
      detail: async () => order(),
      list: async () => ({ list: [order()], pagination: { count: 1 } }),
    },
    expose: 'selectedOrder, selectedOrderDetail, loadPaymentStatus, paymentStatus',
  })
  t.after(page.stop)
  page.selectedOrder.value = order()
  page.selectedOrderDetail.value = order()
  await page.loadPaymentStatus(true)
  assert.equal(page.selectedOrderDetail.value.payment_status, 'PROCESSING')
  assert.equal(page.paymentStatus.value.amount_matches_order, false)
  assert.ok(page.messages.some(item => item.type === 'warning' && item.text.includes('金额')))
})

test('Alipay trade not found does not imply closure or successful reconciliation', async t => {
  const pendingOrder = order({ payment_provider: 'alipay', currency: 'CNY', alipay_started_at: '2026-11-22T14:00:00' })
  const page = load('pages/orders/index.vue', {
    api: {
      reconcilePayment: async () => payment({ provider: 'alipay', order_status: pendingOrder.status, payment_status: pendingOrder.payment_status,
        provider_status: 'UNKNOWN', failure_code: 'TRADE_NOT_EXIST', amount: null, currency: null, amount_matches_order: null }),
      detail: async () => pendingOrder,
      list: async () => ({ list: [pendingOrder], pagination: { count: 1 } }),
    },
    expose: 'selectedOrder, selectedOrderDetail, loadPaymentStatus',
  })
  t.after(page.stop)
  page.selectedOrder.value = pendingOrder
  page.selectedOrderDetail.value = pendingOrder
  await page.loadPaymentStatus(true)
  assert.equal(page.selectedOrderDetail.value.status, 'PENDING_PAYMENT')
  assert.ok(page.messages.some(item => item.type === 'info' && item.text.includes('不代表订单已关闭')))
  assert.equal(page.messages.some(item => item.type === 'success'), false)
})

test('pending Alipay refund exposes the attempt without inventing a refund amount', t => {
  const page = load('pages/orders/index.vue', {
    expose: 'selectedOrderDetail, canQueryRefundStatus, refundStatus, refundRecords, refundAmountCheck, canRefundOrder',
  })
  t.after(page.stop)
  const detail = order({ payment_provider: 'alipay', currency: 'CNY', status: 'PAID', payment_status: 'REFUNDING' })
  page.selectedOrderDetail.value = detail
  assert.equal(page.canQueryRefundStatus.value, false)
  page.selectedOrderDetail.value.provider_refund_id = 'refund-attempt'
  assert.equal(page.canQueryRefundStatus.value, true)
  page.refundStatus.value = {
    order_no: detail.order_no, payment_provider: 'alipay', provider_refund_id: 'refund-attempt', provider_refund_status: 'PENDING',
    refund_amount: null, currency: 'CNY', refunded_amount: '0.00', remaining_refundable_amount: '0.00', refunds: [],
  }
  assert.equal(page.refundRecords.value[0].provider_refund_id, 'refund-attempt')
  assert.equal(page.refundRecords.value[0].refund_amount, null)
  assert.equal(page.refundAmountCheck.value.label, '尚无成功退款')
  assert.equal(page.canRefundOrder({ ...detail, payment_status: 'PARTIALLY_REFUNDED' }), false)
  page.refundStatus.value.currency = 'USD'
  assert.equal(page.refundAmountCheck.value.type, 'error')
})

test('REFUNDING orders cannot submit another refund, even if business status differs', t => {
  const page = load('pages/orders/index.vue', { expose: 'canRefundOrder' })
  t.after(page.stop)
  for (const status of ['REFUNDING', 'PAID', 'CANCELLED', 'DELETED']) {
    assert.equal(page.canRefundOrder(order({ status, payment_status: 'REFUNDING' })), false)
  }
  assert.equal(page.canRefundOrder(order({ status: 'REFUNDING', payment_status: 'PAID' })), false)
})

test('failed Alipay refunds on active orders enter details, expose records and can retry when clear', async t => {
  const calls = []
  const detail = order({
    status: 'SHIPPED', payment_status: 'REFUND_FAILED', payment_provider: 'alipay', currency: 'CNY',
    provider_refund_id: 'alipay-attempt', payment_reconcile_error: null, alipay_started_at: '2026-11-22T14:00:00',
  })
  const page = load('pages/orders/index.vue', {
    expose: 'columns, selectedOrder, refundRecords, canRefundOrder, refundActionLabel, alipayRefundRejected, openRefund, submitRefund, queryRefundStatus',
    api: {
      detail: async () => detail,
      queryPaymentStatus: async orderNo => {
        calls.push(['queryPaymentStatus', orderNo])
        return payment({
          order_no: orderNo, order_status: 'SHIPPED', payment_status: 'REFUND_FAILED',
          provider: 'alipay', payment_provider: 'alipay', provider_raw_status: 'TRADE_SUCCESS', currency: 'CNY',
        })
      },
      list: async () => ({ list: [detail], pagination: { count: 1 } }),
      queryRefundStatus: async orderNo => {
        calls.push(['queryRefundStatus', orderNo])
        return {
          order_no: orderNo, order_status: 'SHIPPED', payment_status: 'REFUND_FAILED', payment_provider: 'alipay',
          provider_refund_id: 'alipay-attempt', provider_refund_status: 'FAILED', refund_amount: null,
          refunded_amount: 0, remaining_refundable_amount: 12.50, refunds: [],
        }
      },
      refund: async orderNo => {
        calls.push(['refund', orderNo])
        return order({ status: 'REFUNDING', payment_status: 'REFUNDING' })
      },
    },
  })
  t.after(page.stop)
  const action = page.columns.find(column => column.key === 'actions').render(detail).children[1]
  assert.equal(action.children.default(), '核查退款')
  await action.props.onClick()
  await page.queryRefundStatus()
  assert.equal(page.refundRecords.value[0].provider_refund_id, 'alipay-attempt')
  assert.equal(page.refundRecords.value[0].provider_refund_status, 'FAILED')
  assert.equal(page.refundRecords.value[0].refund_amount, null)
  assert.equal(page.alipayRefundRejected.value, false)
  assert.equal(page.refundActionLabel(page.selectedOrder.value), '重试退款')
  assert.equal(page.canRefundOrder(page.selectedOrder.value), true)
  assert.equal(page.canRefundOrder({ ...detail, status: 'PAID' }), true)
  assert.equal(page.canRefundOrder({ ...detail, payment_provider: 'stripe' }), false)
  for (const status of ['CANCELLED', 'DELETED', 'REFUNDED']) {
    assert.equal(page.canRefundOrder({ ...detail, status, payment_provider: 'stripe' }), true)
  }
  page.openRefund(page.selectedOrder.value)
  await page.submitRefund()
  assert.deepEqual(calls, [
    ['queryPaymentStatus', 'ORDER-7'],
    ['queryRefundStatus', 'ORDER-7'],
    ['queryPaymentStatus', 'ORDER-7'],
    ['refund', 'ORDER-7'],
  ])
})

test('Alipay refund review explains persisted blockers and rechecks them before submission', async t => {
  const paid = order({ status: 'PAID', payment_status: 'PAID', payment_provider: 'alipay', payment_reconcile_error: null })
  let detail = paid
  let refundRequests = 0
  const page = load('pages/orders/index.vue', {
    expose: 'openDetail, selectedOrder, canRefundOrder, currentRefundReviewReason, openRefund, submitRefund, refundActionError',
    api: {
      detail: async () => detail,
      refund: async () => { refundRequests++ },
    },
  })
  t.after(page.stop)
  await page.openDetail(paid)
  page.openRefund(page.selectedOrder.value)
  detail = { ...paid, payment_reconcile_error: 'ALIPAY_REFUND_REVIEW' }
  await page.submitRefund()
  assert.equal(refundRequests, 0)
  assert.equal(page.canRefundOrder(page.selectedOrder.value), false)
  assert.match(page.refundActionError.value, /待核验的退款凭据.*核对退款流水/)

  for (const [code, text] of [
    ['ALIPAY_CLOSED_PAID_REVIEW', /交易已关闭且存在收款记录/],
    ['ALIPAY_REFUND_UNVERIFIED', /尚未核实支付宝退款结果/],
    ['ALIPAY_REFUND_WINDOW_CLOSED', /支付宝退款期限已过/],
    ['ALIPAY_REFUND_NOT_ALLOWED', /支付宝拒绝对该交易发起退款/],
  ]) {
    detail = { ...paid, payment_status: 'REFUND_FAILED', payment_reconcile_error: code }
    await page.openDetail(paid)
    assert.match(page.currentRefundReviewReason.value, text)
    assert.equal(page.canRefundOrder(page.selectedOrder.value), false)
  }
})

test('an older Alipay detail response falls back to read-only lookup and blocks ambiguous refunds', async t => {
  const calls = []
  const detail = order({ status: 'PAID', payment_status: 'REFUND_FAILED', payment_provider: 'alipay',
    provider_refund_id: 'alipay-attempt', alipay_started_at: '2026-11-22T14:00:00' })
  const page = load('pages/orders/index.vue', {
    expose: 'openRefund, submitRefund, refundActionError',
    api: {
      detail: async () => detail,
      queryPaymentStatus: async orderNo => {
        calls.push(['read only', orderNo])
        return payment({ payment_provider: 'alipay', failure_code: 'ALIPAY_CLOSED_PAID_REVIEW', amount_matches_order: true })
      },
      reconcilePayment: async () => { calls.push(['reconcile']) },
      refund: async () => { calls.push(['refund']) },
    },
  })
  t.after(page.stop)
  page.openRefund(detail)
  await page.submitRefund()
  assert.deepEqual(calls, [['read only', 'ORDER-7']])
  assert.match(page.refundActionError.value, /核对退款流水及金额/)
})

test('Alipay refund requires a matching, confirmed collection from the latest lookup', async t => {
  const detail = order({
    status: 'PAID', payment_status: 'PAID', payment_provider: 'alipay', currency: 'CNY',
    alipay_started_at: '2026-11-22T14:00:00', payment_reconcile_error: null,
  })
  let lookup
  const calls = []
  const page = load('pages/orders/index.vue', {
    expose: 'openRefund, closeRefund, openDetail, submitRefund, refundActionError',
    api: {
      detail: async () => ({ ...detail }),
      queryPaymentStatus: async () => lookup,
      reconcilePayment: async () => calls.push('reconcile'),
      refund: async () => calls.push('refund'),
    },
  })
  t.after(page.stop)
  for (const [overrides, reason] of [
    [{ provider_raw_status: 'TRADE_CLOSED', provider_status: 'UNKNOWN' }, /交易已关闭且存在收款记录/],
    [{ provider_status: 'PENDING' }, /尚未核实支付宝收款/],
    [{ failure_code: 'ALIPAY_UNEXPECTED_ERROR' }, /核对原交易及退款流水/],
    [{ order_no: 'OTHER-ORDER' }, /查单结果与该支付宝订单不一致/],
    [{ payment_status: 'REFUNDING' }, /查单期间订单状态已变化/],
  ]) {
    lookup = payment({ provider: 'alipay', provider_raw_status: 'TRADE_SUCCESS', currency: 'CNY' })
    await page.openDetail(detail)
    page.openRefund(detail)
    lookup = { ...lookup, ...overrides }
    await page.submitRefund()
    assert.match(page.refundActionError.value, reason)
    page.closeRefund()
  }
  assert.deepEqual(calls, [])
})

test('a refund notification recorded after preflight remains a manual review at submission', async t => {
  const detail = order({
    status: 'PAID', payment_status: 'PAID', payment_provider: 'alipay', currency: 'CNY',
    alipay_started_at: '2026-11-22T14:00:00', payment_reconcile_error: null,
  })
  const calls = []
  const page = load('pages/orders/index.vue', {
    expose: 'openRefund, submitRefund, refundOpen, refundActionError',
    api: {
      detail: async () => detail,
      queryPaymentStatus: async () => payment({ provider: 'alipay', provider_raw_status: 'TRADE_SUCCESS' }),
      refund: async orderNo => {
        calls.push(orderNo)
        throw new Error('订单存在待核验的支付宝通知或退款记录，请先完成资金核查')
      },
    },
  })
  t.after(page.stop)
  page.openRefund(detail)
  await page.submitRefund()
  assert.deepEqual(calls, ['ORDER-7'])
  assert.equal(page.refundOpen.value, true)
  assert.match(page.refundActionError.value, /支付宝通知或退款记录.*资金核查/)
  assert.equal(page.messages.some(message => message.type === 'success'), false)
})

test('task API uses zero-based pages, omitted default status, and a reason form body', async () => {
  const calls = []
  const capture = method => async (...args) => { calls.push({ method, args }); return {} }
  const { exports } = load('composables/usePaymentTaskApi.ts', { http: { get: capture('GET'), post: capture('POST') } })
  const api = exports.usePaymentTaskApi()
  await api.list({ page: 0, size: 20 })
  await api.summary()
  await api.retry(42, '已确认渠道恢复')
  assert.equal(calls[0].args[0], '/payment-tasks')
  assert.equal(calls[0].args[1].page, 0)
  assert.equal(calls[0].args[1].size, 20)
  assert.equal(Object.hasOwn(calls[0].args[1], 'status'), false)
  assert.equal(calls[1].args[0], '/payment-tasks/summary')
  assert.equal(calls[2].args[0], '/payment-tasks/42/retry')
  assert.ok(calls[2].args[1] instanceof FormData)
  assert.equal(calls[2].args[1].get('reason'), '已确认渠道恢复')
  assert.deepEqual([...calls[2].args[1].keys()], ['reason'])
  assert.equal(calls[2].args[2].payloadMode, 'json', 'existing HTTP helper must send FormData in the body')
})

test('only NEEDS_REPLAY and DEAD tasks can open a retry', t => {
  const page = load('pages/payment-tasks/index.vue', { expose: 'canRetryTask, openRetry, retryOpen, retryTask' })
  t.after(page.stop)
  for (const status of ['PENDING', 'SENT', 'ACKNOWLEDGED', 'UNKNOWN']) {
    const task = { id: 1, status }
    assert.equal(page.canRetryTask(task), false)
    page.openRetry(task)
    assert.equal(page.retryOpen.value, false)
  }
  for (const status of ['NEEDS_REPLAY', 'DEAD']) {
    const task = { id: 2, status }
    assert.equal(page.canRetryTask(task), true)
    page.openRetry(task)
    assert.equal(page.retryTask.value.id, 2)
  }
})

test('inventory review resolves through the manual endpoint and dispute stays in Stripe', async t => {
  const calls = []
  const page = load('pages/payment-tasks/index.vue', {
    route: { query: { order_id: '7', order_no: 'ORDER-7' } },
    api: {
      list: async query => { calls.push(['list', query.order_id]); return { items: [], total: 0, page: 0, size: 20 } },
      summary: async () => ({ pending: 0, failed: 0, needs_replay: 0, dead: 0, inventory_review: 0 }),
      resolve: async (id, reason) => { calls.push(['resolve', id, reason]); return { id, status: 'ACKNOWLEDGED' } },
    },
    expose: 'canRetryTask, canResolveTask, openRetry, retryOpen, retryForm, submitRetry',
  })
  t.after(page.stop)
  const dispute = { id: 1, event_type: 'PAYMENT_DISPUTE', status: 'NEEDS_REPLAY' }
  assert.equal(page.canRetryTask(dispute), false)
  assert.equal(page.canResolveTask(dispute), false)
  page.openRetry(dispute)
  assert.equal(page.retryOpen.value, false)
  const inventory = { id: 2, event_type: 'PAYMENT_INVENTORY_REVIEW', status: 'NEEDS_REPLAY', can_resolve_inventory_review: true }
  assert.equal(page.canRetryTask(inventory), false)
  assert.equal(page.canResolveTask(inventory), true)
  page.openRetry(inventory)
  page.retryForm.reason = '  已核对库存  '
  await page.submitRetry()
  assert.deepEqual(calls, [['resolve', 2, '已核对库存'], ['list', '7']])
  assert.equal(page.retryOpen.value, false)
})

test('legacy inventory review opens from the table and posts a closure form, then refreshes the order filter', async t => {
  const review = {
    id: 42, event_type: 'PAYMENT_INVENTORY_REVIEW', status: 'NEEDS_REPLAY', can_resolve_inventory_review: true,
    resolved_at: null, resolved_by: null,
  }
  let closed = false
  const calls = []
  const { exports } = load('composables/usePaymentTaskApi.ts', {
    http: {
      get: async (path, query) => {
        if (path === '/payment-tasks/summary') return { inventory_review: closed ? 0 : 1 }
        assert.equal(path, '/payment-tasks')
        assert.equal(query.order_id, '7')
        calls.push('list')
        return { items: closed ? [] : [review], total: closed ? 0 : 1, page: 0, size: 20 }
      },
      post: async (path, body, options) => {
        assert.equal(path, '/payment-tasks/42/resolve')
        assert.ok(body instanceof FormData)
        assert.equal(body.get('reason'), '已核对货品并完成调账')
        assert.equal(options.payloadMode, 'json')
        calls.push('resolve')
        closed = true
        return { id: 42, status: 'ACKNOWLEDGED', resolved_at: '2026-11-21T16:09:10', resolved_by: 99 }
      },
    },
  })
  const page = load('pages/payment-tasks/index.vue', {
    route: { query: { order_id: '7' } },
    api: exports.usePaymentTaskApi(),
    expose: 'columns, loadTasks, tasks, summary, retryOpen, retryForm, retryError, submitRetry',
  })
  t.after(page.stop)
  await page.loadTasks()
  const actions = page.columns.find(column => column.key === 'actions')
  const status = page.columns.find(column => column.key === 'status')
  const button = actions.render(page.tasks.value[0])
  assert.equal(button.children.default(), '处理库存核查')
  button.props.onClick()
  assert.equal(page.retryOpen.value, true)
  page.retryForm.reason = '   '
  await page.submitRetry()
  assert.match(page.retryError.value, /1–200/)
  page.retryForm.reason = '  已核对货品并完成调账  '
  await page.submitRetry()
  assert.deepEqual(calls, ['list', 'resolve', 'list'])
  assert.equal(page.retryOpen.value, false)
  assert.equal(page.tasks.value.length, 0)
  assert.equal(page.summary.value.inventory_review, 0)
  assert.equal(actions.render(review), '—')
  assert.equal(status.render(review).children.default(), '库存核查已结案')
})

test('Alipay rejection submits the funding check with its audit reason and preserves the draft on conflict', async t => {
  const calls = []
  let closed = false
  const task = {
    id: 73, event_type: 'ALIPAY_REFUND_REJECTED', status: 'NEEDS_REPLAY',
    alipay_refund_rejection: {
      refund_attempt_key: 'refund-73', channel_code: 'ACQ.TRADE_NOT_ALLOW_REFUND',
      can_restore_fulfillment: true, resolution_reason: null,
    },
  }
  const { exports } = load('composables/usePaymentTaskApi.ts', {
    http: {
      get: async path => path.endsWith('/summary') ? { failed: closed ? 0 : 1 }
        : { items: closed ? [] : [task], total: closed ? 0 : 1, page: 0, size: 20 },
      post: async (path, body) => {
        calls.push([path, body.get('reason')])
        if (calls.length === 1) throw new Error('订单资金状态已变化')
        closed = true
        return { id: 73, status: 'ACKNOWLEDGED', resolved_at: '2026-11-21T16:09:10', resolved_by: 99 }
      },
    },
  })
  const page = load('pages/payment-tasks/index.vue', {
    api: exports.usePaymentTaskApi(),
    expose: 'columns, loadTasks, tasks, canRetryTask, retryOpen, retryForm, retryError, submitRetry',
  })
  t.after(page.stop)
  await page.loadTasks()
  assert.equal(page.canRetryTask(task), false)
  const action = page.columns.find(column => column.key === 'actions').render(page.tasks.value[0])
  assert.equal(action.children.default(), '处理退款拒绝')
  action.props.onClick()
  page.retryForm.reason = '  已核对原交易和退款编号  '
  await page.submitRetry()
  assert.match(page.retryError.value, /订单资金状态已变化/)
  assert.equal(page.retryOpen.value, true)
  assert.match(page.retryForm.reason, /已核对原交易和退款编号/)
  await page.submitRetry()
  assert.equal(page.retryOpen.value, false)
  assert.equal(page.tasks.value.length, 0)
  assert.deepEqual(calls, Array.from({ length: 2 }, () => [
    '/payment-tasks/73/restore-alipay-fulfillment', '已核对原交易和退款编号',
  ]))
})

test('legacy refund without a snapshot can be closed with verified evidence and cannot be requeued', async t => {
  const calls = []
  const page = load('pages/payment-tasks/index.vue', {
    expose: 'columns, openRetry, retryOpen, retryForm, mailOutcome, mailVerified, mailOutcomes, submitRetry',
    api: {
      reviewMail: async (...args) => {
        calls.push(args)
        return { id: 5, status: 'ACKNOWLEDGED' }
      },
      list: async () => ({ items: [], page: 0, size: 20, total: 0 }),
      summary: async () => ({}),
    },
  })
  t.after(page.stop)
  const task = {
    id: 5, event_type: 'REFUND_CONFIRMED', status: 'DEAD', last_error_code: 'REFUND_NOTICE_SNAPSHOT_UNRECOVERABLE',
    replay_block_reason: '退款通知缺少可核验的退款快照，请先核对邮件投递记录。',
    mail_review: { version: 'a'.repeat(64), can_requeue: false },
  }
  const actions = page.columns.find(column => column.key === 'actions')
  const review = page.columns.find(column => column.key === 'review')
  assert.equal(review.render(task), task.replay_block_reason)
  assert.equal(actions.render(task).children.default(), '处理邮件核查')
  page.openRetry(task)
  assert.equal(page.retryOpen.value, true)
  assert.equal(page.mailOutcomes.value.some(option => option.value === 'REQUEUE_CONFIRMED_NOT_SENT'), false)
  page.retryForm.reason = '邮件记录已核对'
  page.mailOutcome.value = 'REQUEUE_CONFIRMED_NOT_SENT'
  page.mailVerified.value = true
  await page.submitRetry()
  page.mailOutcome.value = 'DELIVERY_CONFIRMED'
  page.mailVerified.value = false
  await page.submitRetry()
  assert.equal(calls.length, 0)
  page.mailVerified.value = true
  await page.submitRetry()
  assert.deepEqual(calls, [[5, 'DELIVERY_CONFIRMED', 'a'.repeat(64), true, '邮件记录已核对']])
  assert.equal(page.retryOpen.value, false)
})

test('mail review submits an explicit audited requeue only for an eligible refund snapshot', async t => {
  const fields = []
  const { exports } = load('composables/usePaymentTaskApi.ts', {
    http: {
      post: async (path, form) => {
        fields.push([path, Object.fromEntries(form.entries())])
        return { id: 6, status: 'PENDING' }
      },
      get: async () => ({ items: [], page: 0, size: 20, total: 0 }),
    },
  })
  const page = load('pages/payment-tasks/index.vue', {
    expose: 'openRetry, mailOutcomes, mailOutcome, mailVerified, retryForm, submitRetry',
    api: exports.usePaymentTaskApi(),
  })
  t.after(page.stop)
  page.openRetry({
    id: 6, event_type: 'REFUND_REQUESTED_NOTICE', status: 'NEEDS_REPLAY',
    replay_block_reason: '历史投递结果未知',
    mail_review: { version: 'b'.repeat(64), can_requeue: true, refund_id: 're_example' },
  })
  assert.equal(page.mailOutcomes.value.some(option => option.value === 'REQUEUE_CONFIRMED_NOT_SENT'), true)
  page.mailOutcome.value = 'REQUEUE_CONFIRMED_NOT_SENT'
  page.mailVerified.value = true
  page.retryForm.reason = '发件记录确认未接收，退款已核实'
  await page.submitRetry()
  assert.deepEqual(fields, [[
    '/payment-tasks/6/review-mail',
    {
      outcome: 'REQUEUE_CONFIRMED_NOT_SENT', review_version: 'b'.repeat(64),
      verified: 'true', reason: '发件记录确认未接收，退款已核实',
    },
  ]])
})

test('unconfirmed carrier custody directs staff to verify physical stock, adjust and resolve without retry', async t => {
  const calls = []
  const page = load('pages/payment-tasks/index.vue', {
    api: {
      retry: async (...args) => { calls.push(['retry', ...args]) },
      resolve: async (...args) => { calls.push(['resolve', ...args]) },
      list: async () => ({ items: [], total: 0, page: 0, size: 20 }),
      summary: async () => null,
    },
    expose: 'canRetryTask, canResolveTask, inventoryReviewGuidance, openRetry, retryForm, submitRetry',
  })
  t.after(page.stop)
  const task = {
    id: 3, event_type: 'PAYMENT_INVENTORY_REVIEW', status: 'NEEDS_REPLAY', can_resolve_inventory_review: true,
    last_error_code: 'PAYMENT_INVENTORY_CARRIER_CUSTODY_UNCONFIRMED',
  }
  assert.match(page.inventoryReviewGuidance(task), /确认货品实际在库后再.*库存调账.*结案/)
  assert.equal(page.canRetryTask({ ...task, event_type: 'PAYMENT_REFUND' }), false)
  assert.equal(page.canRetryTask(task), false)
  assert.equal(page.canResolveTask(task), true)
  page.openRetry(task)
  page.retryForm.reason = '已核实实际在库，按 SKU 调账 2 件'
  await page.submitRetry()
  assert.deepEqual(calls, [['resolve', 3, '已核实实际在库，按 SKU 调账 2 件']])
})

test('split refund totals render as fully refunded and reversed amounts allow recovery', t => {
  const page = load('pages/orders/index.vue', { expose: 'selectedOrderDetail, refundStatus, refundAmountCheck, canRefundOrder' })
  t.after(page.stop)
  const refunded = order({ status: 'REFUNDED', payment_status: 'REFUNDED' })
  page.selectedOrderDetail.value = refunded
  page.refundStatus.value = {
    order_no: refunded.order_no, refunded_amount: '12.50', remaining_refundable_amount: '0',
    refunds: [
      { stripe_refund_id: 're_first', refund_amount: '5.00', currency: 'USD', provider_refund_status: 'SUCCEEDED' },
      { stripe_refund_id: 're_second', refund_amount: '7.50', currency: 'USD', provider_refund_status: 'SUCCEEDED' },
    ],
  }
  assert.equal(page.refundAmountCheck.value.label, '已足额退款')
  assert.equal(page.canRefundOrder(refunded), false)
  const reversed = { ...refunded, payment_status: 'REFUND_FAILED' }
  page.refundStatus.value.remaining_refundable_amount = '7.50'
  assert.equal(page.canRefundOrder(reversed), true)
})

test('retry validates trimmed 1..200 characters and refreshes list/summary after acceptance', async t => {
  const calls = []
  const page = load('pages/payment-tasks/index.vue', {
    api: {
      retry: async (id, reason) => { calls.push(['retry', id, reason]); return { id, status: 'PENDING', attempts: 0, replayed_at: '2026-11-21T14:00:00', replayed_by: 3 } },
      list: async query => { calls.push(['list', query]); return { items: [], total: 0, page: 0, size: 20 } },
      summary: async () => { calls.push(['summary']); return { pending: 1, failed: 0, needs_replay: 0, dead: 0 } },
    },
    expose: 'openRetry, retryForm, submitRetry, retryOpen, retryError, tasks',
  })
  t.after(page.stop)
  page.openRetry({ id: 42, status: 'DEAD', attempts: 8 })
  for (const reason of ['', '  ', 'a'.repeat(201)]) {
    page.retryForm.reason = reason
    await page.submitRetry()
    assert.equal(calls.length, 0)
    assert.match(page.retryError.value, /1.*200/)
  }
  page.retryForm.reason = ` ${'a'.repeat(200)} `
  await page.submitRetry()
  assert.equal(calls[0][0], 'retry')
  assert.equal(calls[0][2].length, 200)
  assert.ok(calls.some(call => call[0] === 'summary'))
  assert.ok(calls.some(call => call[0] === 'list' && call[1].page === 0))
  assert.equal(page.retryOpen.value, false)
  assert.ok(page.messages.some(item => item.text.includes('已安排重试')))
})

test('failed retry keeps the reason, shows server error, and never reports success', async t => {
  const page = load('pages/payment-tasks/index.vue', {
    api: {
      retry: async () => { throw { statusMessage: '任务正在处理，请刷新后重试' } },
      list: async () => ({ items: [], total: 0, page: 0, size: 20 }),
      summary: async () => ({ pending: 0, failed: 0, needs_replay: 0, dead: 0 }),
    },
    expose: 'openRetry, retryForm, submitRetry, retryOpen, retryError, retryLoading',
  })
  t.after(page.stop)
  page.openRetry({ id: 42, status: 'NEEDS_REPLAY' })
  page.retryForm.reason = '核对完成'
  await page.submitRetry()
  assert.equal(page.retryOpen.value, true)
  assert.equal(page.retryForm.reason, '核对完成')
  assert.match(page.retryError.value, /任务正在处理/)
  assert.equal(page.retryLoading.value, false)
  assert.equal(page.messages.some(item => item.type === 'success'), false)
})

test('a delayed payment lookup cannot replace a newly opened order', async t => {
  const first = deferred()
  const page = load('pages/orders/index.vue', {
    api: {
      detail: async no => order({ id: no === 'ORDER-7' ? 7 : 8, order_no: no }),
      queryPaymentStatus: async no => no === 'ORDER-7' ? first.promise : payment({ order_no: no }),
    },
    expose: 'openDetail, selectedOrder, selectedOrderDetail, paymentStatus, paymentStatusLoading',
  })
  t.after(page.stop)
  const original = page.openDetail(order())
  await new Promise(resolve => setImmediate(resolve))
  await page.openDetail(order({ id: 8, order_no: 'ORDER-8' }))
  first.resolve(payment())
  await original
  assert.equal(page.selectedOrder.value.order_no, 'ORDER-8')
  assert.equal(page.selectedOrderDetail.value.order_no, 'ORDER-8')
  assert.equal(page.paymentStatus.value.order_no, 'ORDER-8')
  assert.equal(page.paymentStatusLoading.value, false)
})

test('an older lookup for the same reopened order cannot overwrite its current status', async t => {
  const first = deferred()
  let requests = 0
  const page = load('pages/orders/index.vue', {
    api: {
      detail: async () => order(),
      queryPaymentStatus: async () => ++requests === 1 ? first.promise : payment(),
    },
    expose: 'openDetail, selectedOrder, selectedOrderDetail, paymentStatus',
  })
  t.after(page.stop)
  const original = page.openDetail(order())
  await new Promise(resolve => setImmediate(resolve))
  await page.openDetail(order())
  first.resolve(payment({ order_status: 'PENDING_PAYMENT', payment_status: 'PROCESSING' }))
  await original
  assert.equal(page.selectedOrderDetail.value.payment_status, 'PROCESSING')
  assert.equal(page.selectedOrder.value.payment_status, 'PROCESSING')
  assert.equal(page.paymentStatus.value.payment_status, 'PAID')
})

test('payment provider error remains readable and does not trigger a success refresh', async t => {
  const page = load('pages/orders/index.vue', {
    api: { reconcilePayment: async () => { throw { statusMessage: '支付渠道暂不可用，请稍后核验' } } },
    expose: 'selectedOrderDetail, loadPaymentStatus, paymentStatusLoading',
  })
  t.after(page.stop)
  page.selectedOrderDetail.value = order()
  await page.loadPaymentStatus(true)
  assert.equal(page.paymentStatusLoading.value, false)
  assert.ok(page.messages.some(item => item.type === 'error' && item.text.includes('支付渠道暂不可用')))
  assert.equal(page.messages.some(item => item.type === 'success'), false)
})

test('successful reconciliation distinguishes a subsequent detail refresh failure', async t => {
  const page = load('pages/orders/index.vue', {
    api: {
      reconcilePayment: async () => payment(),
      detail: async () => { throw { statusMessage: '详情暂不可用' } },
      list: async () => ({ list: [], pagination: { count: 1 } }),
    },
    expose: 'selectedOrderDetail, loadPaymentStatus, paymentStatus',
  })
  t.after(page.stop)
  page.selectedOrderDetail.value = order()
  await page.loadPaymentStatus(true)
  assert.equal(page.paymentStatus.value.payment_status, 'PAID')
  assert.ok(page.messages.some(item => item.type === 'warning' && item.text.includes('核验已完成') && item.text.includes('刷新订单失败')))
})

test('refund validation cannot open a window for duplicate submissions', async t => {
  const validation = deferred(), refund = deferred()
  let requests = 0
  const page = load('pages/orders/index.vue', {
    api: {
      refund: async () => { requests++; return refund.promise },
      list: async () => ({ list: [], pagination: { count: 1 } }),
    },
    expose: 'selectedOrder, refundFormRef, submitRefund, refundLoading',
  })
  t.after(page.stop)
  page.selectedOrder.value = order({ status: 'PAID', payment_status: 'PAID' })
  page.refundFormRef.value = { validate: () => validation.promise }
  const first = page.submitRefund(), second = page.submitRefund()
  validation.resolve()
  await new Promise(resolve => setImmediate(resolve))
  const requestCount = requests
  refund.resolve(order({ status: 'REFUNDING', payment_status: 'REFUNDING' }))
  await Promise.all([first, second])
  assert.equal(requestCount, 1)
  assert.equal(page.refundLoading.value, false)
})

test('a rejected refund validation unlocks the form for a corrected submission', async t => {
  const validation = deferred()
  const calls = []
  const page = load('pages/orders/index.vue', {
    api: {
      refund: async (...args) => {
        calls.push(args)
        return order({ status: 'REFUNDING', payment_status: 'REFUNDING' })
      },
      list: async () => ({ list: [], pagination: { count: 1 } }),
    },
    expose: 'openRefund, refundForm, refundFormRef, refundLoading, refundOpen, submitRefund',
  })
  t.after(page.stop)
  page.openRefund(order({ status: 'PAID', payment_status: 'PAID' }))
  page.refundForm.reasonDetail = 'a'.repeat(201)
  page.refundFormRef.value = { validate: () => validation.promise }

  const pending = page.submitRefund()
  assert.equal(page.refundLoading.value, true)
  validation.reject(new Error('补充说明不能超过 200 个字符'))
  await pending
  assert.equal(calls.length, 0)
  assert.equal(page.refundLoading.value, false)
  assert.equal(page.refundOpen.value, true)
  assert.equal(page.refundForm.reasonDetail.length, 201)

  page.refundForm.reasonDetail = '已核对订单'
  page.refundFormRef.value = { validate: async () => {} }
  await page.submitRefund()
  assert.deepEqual(calls, [['ORDER-7', undefined, '已核对订单']])
  assert.equal(page.refundLoading.value, false)
  assert.equal(page.refundOpen.value, false)
})

test('task paging converts UI pages and resets to page zero for a status change', async t => {
  const queries = []
  const page = load('pages/payment-tasks/index.vue', {
    api: {
      list: async query => { queries.push(query); return { items: [], total: 90, page: query.page, size: query.size } },
      summary: async () => ({ pending: 1, failed: 5, needs_replay: 3, dead: 2 }),
    },
    expose: 'changePage, changeStatus, pagination, summary',
  })
  t.after(page.stop)
  await page.changePage(3)
  assert.equal(queries[0].page, 2)
  await page.changeStatus('DEAD')
  assert.equal(queries[1].page, 0)
  assert.equal(queries[1].status, 'DEAD')
  assert.equal(page.pagination.page, 1)
  assert.equal(page.summary.value.failed, 5)
})

test('retrying the final item on a page reloads the previous valid page', async t => {
  const queries = []
  const page = load('pages/payment-tasks/index.vue', {
    api: {
      list: async query => { queries.push(query); return { items: [], total: 20, page: query.page, size: query.size } },
      summary: async () => ({ pending: 0, failed: 20, needs_replay: 20, dead: 0 }),
    },
    expose: 'pagination, loadTasks, loading',
  })
  t.after(page.stop)
  page.pagination.page = 2
  await page.loadTasks()
  assert.deepEqual(queries.map(query => query.page), [1, 0])
  assert.equal(page.pagination.page, 1)
  assert.equal(page.loading.value, false)
})

test('out-of-order task responses cannot overwrite current status results', async t => {
  const first = deferred()
  let calls = 0
  const page = load('pages/payment-tasks/index.vue', {
    api: {
      list: async () => ++calls === 1 ? first.promise : { items: [{ id: 2, status: 'DEAD' }], total: 1, page: 0, size: 20 },
      summary: async () => ({ pending: 0, failed: 1, needs_replay: 0, dead: 1 }),
    },
    expose: 'loadTasks, changeStatus, tasks, loading',
  })
  t.after(page.stop)
  const original = page.loadTasks()
  await page.changeStatus('DEAD')
  first.resolve({ items: [{ id: 1, status: 'NEEDS_REPLAY' }], total: 1, page: 0, size: 20 })
  await original
  assert.equal(page.tasks.value[0].id, 2)
  assert.equal(page.loading.value, false)
})

test('list and summary failures are independent and never pretend failed loading is an empty list', async t => {
  let failSummary = true
  const page = load('pages/payment-tasks/index.vue', {
    api: {
      list: async () => {
        if (!failSummary) throw { statusMessage: '任务列表暂不可用' }
        return { items: [{ id: 7, created_at: '2026-11-21T12:30:05' }], total: 1, page: 0, size: 20 }
      },
      summary: async () => {
        if (failSummary) throw { statusMessage: '汇总暂不可用' }
        return { pending: 1, failed: 0, needs_replay: 0, dead: 0 }
      },
    },
    expose: 'loadTasks, tasks, summary, listError, summaryError',
  })
  t.after(page.stop)
  await page.loadTasks()
  assert.equal(page.tasks.value[0].created_at, '2026-11-21T12:30:05')
  assert.match(page.summaryError.value, /汇总暂不可用/)
  assert.equal(page.listError.value, '')
  failSummary = false
  await page.loadTasks()
  assert.match(page.listError.value, /任务列表暂不可用/)
  assert.equal(page.summary.value.pending, 1)
  assert.equal(page.summaryError.value, '')
})

test('pending retry blocks repeat submission while the form validates', async t => {
  const validation = deferred(), response = deferred()
  let requests = 0
  const page = load('pages/payment-tasks/index.vue', {
    api: {
      retry: async () => { requests++; return response.promise },
      list: async () => ({ items: [], total: 0, page: 0, size: 20 }),
      summary: async () => ({ pending: 1, failed: 0, needs_replay: 0, dead: 0 }),
    },
    expose: 'openRetry, retryForm, retryFormRef, submitRetry, retryLoading',
  })
  t.after(page.stop)
  page.openRetry({ id: 7, status: 'NEEDS_REPLAY' })
  page.retryForm.reason = 'a'
  page.retryFormRef.value = { validate: () => validation.promise }
  const first = page.submitRetry(), second = page.submitRetry()
  validation.resolve()
  await new Promise(resolve => setImmediate(resolve))
  const requestCount = requests
  response.resolve({ id: 7, status: 'PENDING', attempts: 0 })
  await Promise.all([first, second])
  assert.equal(requestCount, 1)
  assert.equal(page.retryLoading.value, false)
})

test('templates expose reconciliation and refund-task guidance without manual controls or payload', () => {
  const orderPage = readFileSync(new URL('pages/orders/index.vue', root), 'utf8')
  const taskPage = readFileSync(new URL('pages/payment-tasks/index.vue', root), 'utf8')
  const layout = readFileSync(new URL('layouts/default.vue', root), 'utf8')
  assert.doesNotMatch(orderPage, /manualOrderStatus|updateManualOrderStatus|保存最终状态/)
  assert.match(orderPage, /核验并同步收款结果/)
  assert.match(orderPage, /paymentStatus\.provider/)
  assert.match(orderPage, /paymentStatus\.amount_matches_order/)
  assert.match(orderPage, /退款申请已提交，请勿重复申请/)
  assert.match(orderPage, /openPaymentTasks\(selectedOrder\)/)
  assert.doesNotMatch(taskPage, /\bpayload\b/)
  assert.match(taskPage, /必填，去除首尾空白后为 1–200 个字符/)
  assert.match(layout, /key: 'payment-tasks'/)
})

test('each shipment mail review link opens an exact task and keeps it visible after closure', async t => {
  const shipments = load('pages/shipments/index.vue', { expose: 'recovery, mailReviewLinks' })
  t.after(shipments.stop)
  shipments.recovery.value = { task_status: 'SENT', mail_review_task_ids: [53, 42] }
  const links = shipments.mailReviewLinks.value.map(link => [link.to.path, link.to.query.task_id])
  assert.deepEqual(Array.from(links, link => Array.from(link)), [['/payment-tasks', '53'], ['/payment-tasks', '42']])
  const route = vue.reactive({ query: { ...shipments.mailReviewLinks.value[0].to.query } })
  const queries = []
  const page = load('pages/payment-tasks/index.vue', {
    expose: 'loadTasks, changeStatus, tasks, status, pagination',
    route,
    api: {
      summary: async () => ({}),
      list: async query => {
        queries.push({ ...query })
        const items = [{ id: Number(query.task_id), status: 'ACKNOWLEDGED', mail_review_closed: true }]
        return { items, total: items.length, page: query.page, size: query.size }
      },
    },
  })
  t.after(page.stop)
  await page.loadTasks()
  assert.deepEqual(queries[0], { page: 0, size: 20, task_id: '53' })
  assert.equal(page.tasks.value[0].status, 'ACKNOWLEDGED')
  await page.changeStatus('DEAD')
  route.query = { ...shipments.mailReviewLinks.value[1].to.query }
  await vue.nextTick()
  assert.equal(page.status.value, null)
  assert.deepEqual(queries.at(-1), { page: 0, size: 20, task_id: '42' })
})

test('mail audit uses task-specific pagination and retries the failed history page', async t => {
  const calls = []
  let failPage = true
  const api = load('composables/usePaymentTaskApi.ts', {
    http: {
      get: async (path, query) => {
        calls.push([path, { ...query }])
        if (path === '/payment-tasks/43/mail-review-history') {
          return { page: 0, size: 20, total: 1, items: [{ id: 3, outcome: null, reason: '[工单 S-42] 邮件模板已修复' }] }
        }
        if (query.page === 1 && failPage) throw Error('暂时无法读取')
        return {
          page: query.page,
          size: 1,
          total: 2,
          items: [query.page === 0
            ? { id: 1, outcome: 'MANUALLY_NOTIFIED', reason: '工单 S-42' }
            : { id: 2, outcome: null, reason: '旧重试依据' }],
        }
      },
    },
  }).exports.usePaymentTaskApi()
  const page = load('pages/payment-tasks/index.vue', {
    api, expose: 'columns, openMailReviewHistory, loadMailReviewHistory, history, historyOpen, historyError, historyPageCount',
  })
  t.after(page.stop)
  const auditCell = page.columns.find(column => column.key === 'review').render({ id: 42, mail_review_closed: true })
  await auditCell.children[1].props.onClick()
  assert.equal(page.historyOpen.value, true)
  assert.equal(page.historyPageCount.value, 2)
  assert.equal(page.history.value.items[0].outcome, 'MANUALLY_NOTIFIED')
  assert.equal(page.history.value.items[0].reason, '工单 S-42')
  await page.loadMailReviewHistory(1)
  assert.match(page.historyError.value, /暂时无法读取/)
  failPage = false
  await page.loadMailReviewHistory()
  assert.equal(page.history.value.items[0].outcome, null)
  assert.equal(page.history.value.items[0].reason, '旧重试依据')
  assert.deepEqual(calls, [0, 1, 1].map(page => ['/payment-tasks/42/mail-review-history', { page }]))

  const retryCell = page.columns.find(column => column.key === 'review').render({
    id: 43, event_type: 'PAID', status: 'PENDING', last_replayed_by: 99,
  })
  await retryCell.children[1].props.onClick()
  assert.deepEqual(calls.at(-1), ['/payment-tasks/43/mail-review-history', { page: 0 }])
  assert.equal(page.history.value.items[0].outcome, null)
  assert.equal(page.history.value.items[0].reason, '[工单 S-42] 邮件模板已修复')
})


test('settlement pagination retains full-period totals and resolving the last difference refreshes closure', async t => {
  const urls = []
  const totals = [{ currency: 'USD', local_receipts: '255.50', fees: '3.40', net: '250.10' }]
  let pending = 1
  const page = load('pages/settlements.vue', {
    expose: 'history, active, page, loadLines, resolveLine, reason, lines, outstanding, pages',
    http: {
      get: async (url, params) => {
        urls.push([url, params])
        if (url === '/settlements') {
          return { batches: [{ id: 'batch', line_count: 51, difference_count: 1, totals }] }
        }
        return { lines: params.page === 1 ? [{ id: 71, difference: 'NET' }] : [], outstanding: pending }
      },
      post: async (url, body) => {
        assert.equal(url, '/settlements/lines/71/resolve')
        assert.equal(body.get('reason'), '已核实渠道手续费')
        pending = 0
      },
    },
  })
  t.after(page.stop)
  await page.history()
  assert.equal(page.pages.value, 2)
  page.page.value = 1
  await page.loadLines()
  assert.equal(page.lines.value.length, 1)
  assert.equal(page.active.value.totals[0].fees, '3.40')
  assert.equal(page.outstanding.value, 1)
  page.reason.value = '已核实渠道手续费'
  await page.resolveLine(page.lines.value[0])
  assert.equal(page.outstanding.value, 0)
  assert.equal(urls.at(-1)[1].page, 1)
})
