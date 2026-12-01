import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import test from 'node:test'
import vm from 'node:vm'

const require = createRequire(import.meta.url)
const vue = require('vue')
const { compileScript, parse } = require('vue/compiler-sfc')
const ts = require('typescript')
const { descriptor, errors } = parse(readFileSync(new URL('../app/pages/index.vue', import.meta.url), 'utf8'))
assert.deepEqual(errors, [])
const { outputText } = ts.transpileModule(compileScript(descriptor, { id: 'dashboard', inlineTemplate: true }).content, {
  compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
})
const dashboard = new vm.Script(outputText)
const node = (text = '') => ({ text, children: [], props: {} })
const renderer = vue.createRenderer({
  createElement: () => node(), createText: node, createComment: () => node(),
  setText: (target, text) => { target.text = text },
  setElementText: (target, text) => { target.text = text; target.children = [] },
  patchProp: (target, key, _old, value) => { target.props[key] = value },
  parentNode: target => target.parent,
  nextSibling: target => target.parent?.children[target.parent.children.indexOf(target) + 1] ?? null,
  insert(target, parent, anchor = null) {
    target.parent = parent
    parent.children.splice(anchor ? parent.children.indexOf(anchor) : parent.children.length, 0, target)
  },
  remove(target) { target.parent.children.splice(target.parent.children.indexOf(target), 1) },
})
const text = target => target.text + target.children.map(text).join('')
const flatten = target => [target, ...target.children.flatMap(flatten)]
const flush = () => new Promise(resolve => setImmediate(resolve))
const emptySummary = {
  orders: { pending_payment: 0, paid: 0, shipped: 0, delivered: 0, completed: 0, cancelled: 0, refunding: 0, refunded: 0 },
  fulfillment_pending_orders: 0,
  shipments: { label_pending: 0, label_created: 0, cancel_pending: 0, in_transit: 0, out_for_delivery: 0, delivered: 0, cancelled: 0, errors: 0 },
  tickets: { open: 0, in_progress: 0, high_priority: 0 },
  products: { active: 0, inactive: 0, deleted: 0, low_stock: 0 },
}
const report = (days, count) => ({
  period_days: days,
  current_period: { orders: count, paid_orders: 0, new_customers: 0, revenue: [] },
  previous_period: { orders: 0, paid_orders: 0, new_customers: 0, revenue: [] },
  daily: [],
})

function mount(t, summaryRequest = async () => emptySummary) {
  const exports = {}
  const requests = []
  const navigations = []
  dashboard.runInNewContext({
    exports, definePageMeta() {},
    useDashboardApi: () => ({
      summary: summaryRequest,
      operations: days => new Promise((resolve, reject) => requests.push({ days, resolve, reject })),
    }),
    require(name) {
      if (name === 'vue') return vue
      if (name === '@lucide/vue') return new Proxy({}, { get: () => () => null })
      if (name === '~/utils/product-input') return { DEFAULT_LOW_STOCK_THRESHOLD: 10 }
      throw new Error(`Unexpected module ${name}`)
    },
  })
  const root = node()
  const app = renderer.createApp(exports.default)
  app.config.globalProperties.navigateTo = target => navigations.push(target)
  const passthrough = (props, { slots }) => vue.h('div', props, slots.default?.())
  app.component('NRadioGroup', vue.defineComponent({
    props: ['value'], emits: ['update:value'],
    setup(props, { emit }) { return () => vue.h('period-control', { days: props.value, choose: days => emit('update:value', days) }) },
  }))
  for (const name of ['NAlert', 'NCard', 'NText', 'NSpin', 'NRadioButton', 'NEmpty', 'NTooltip', 'NButton', 'NProgress', 'DashboardTrendChart']) app.component(name, passthrough)
  app.mount(root)
  t.after(() => app.unmount())
  return {
    requests,
    navigations,
    nodes: () => flatten(root),
    choosePeriod: days => flatten(root).find(item => item.props.days)?.props.choose(days),
    orders: () => {
      const label = flatten(root).find(item => item.props.class === 'metric-label' && text(item) === '周期订单')
      return label ? text(label.parent.children.find(item => item.props.class === 'metric-value')) : null
    },
  }
}

test('late report responses do not replace the selected period', async t => {
  const view = mount(t)
  view.choosePeriod(7)
  await flush()
  view.requests[1].resolve(report(7, 701))
  await flush()
  view.requests[0].resolve(report(14, 141))
  await flush()
  assert.equal(view.orders(), '701')
})

test('a reporting error does not present stale data as the selected period and clears after recovery', async t => {
  const view = mount(t)
  view.requests[0].resolve(report(14, 141))
  await flush()
  view.choosePeriod(7)
  await flush()
  view.requests[1].reject(new Error('synthetic reporting timeout'))
  await flush()
  assert.match(text(view.nodes().find(item => item.props.class === 'dashboard-alert')), /synthetic reporting timeout/)
  assert.match(text(view.nodes().find(item => item.props.class === 'report-period')), /14 天/)
  view.choosePeriod(30)
  await flush()
  view.requests[2].resolve(report(30, 301))
  await flush()
  assert.equal(view.orders(), '301')
  assert.equal(view.nodes().some(item => item.props.class === 'dashboard-alert'), false)
})

test('the first reporting failure does not render an empty result as zero', async t => {
  const view = mount(t)
  view.requests[0].reject(new Error('synthetic first-load failure'))
  await flush()
  assert.equal(view.orders(), null)
  assert.equal(view.nodes().some(item => item.props.description === '运营报表不可用'), true)
})

test('a response with an unexpected period is rejected and the initial snapshot remains unavailable', async t => {
  const view = mount(t)
  view.requests[0].resolve(report(7, 7))
  await flush()
  assert.equal(view.orders(), null)
  assert.match(text(view.nodes().find(item => item.props.class === 'dashboard-alert')), /周期与所选周期不一致/)
})

test('shows the fulfillment queue count and includes refunds in the status distribution', async t => {
  const view = mount(t, async () => ({
    ...emptySummary,
    orders: { ...emptySummary.orders, shipped: 1, refunding: 1, refunded: 2 },
    fulfillment_pending_orders: 1,
  }))
  await flush()

  const fulfillment = view.nodes().find(item => item.props.class === 'operation-row' && text(item).includes('待发货订单'))
  assert.match(text(fulfillment), /待发货订单\s*1/)
  fulfillment.props.onClick()
  assert.equal(view.navigations[0].path, '/orders')
  assert.equal(view.navigations[0].query.fulfillment_pending, 'true')

  const statusRows = view.nodes().filter(item => item.props.class === 'distribution-row').map(text)
  assert.ok(statusRows.some(row => /退款中.*25%/.test(row)))
  assert.ok(statusRows.some(row => /已退款.*50%/.test(row)))
})
