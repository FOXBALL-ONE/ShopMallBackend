import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import test from 'node:test'
import vm from 'node:vm'

const require = createRequire(import.meta.url)
const vue = require('vue')
const { compileScript, parse } = require('vue/compiler-sfc')
const ts = require('typescript')
const filename = 'dashboard/index.vue'
const { descriptor, errors } = parse(readFileSync(new URL('../app/pages/index.vue', import.meta.url), 'utf8'), { filename })
assert.deepEqual(errors, [])
const { outputText } = ts.transpileModule(compileScript(descriptor, { id: 'dashboard', inlineTemplate: true }).content, {
  compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
})
const page = new vm.Script(outputText, { filename })

const element = (text = '') => ({ text, children: [], props: {} })
const renderer = vue.createRenderer({
  createElement: () => element(),
  createText: element,
  createComment: () => element(),
  setText: (node, text) => { node.text = text },
  setElementText: (node, text) => { node.text = text; node.children = [] },
  patchProp: (node, key, _old, value) => { node.props[key] = value },
  parentNode: node => node.parent,
  nextSibling: node => node.parent?.children[node.parent.children.indexOf(node) + 1] ?? null,
  insert(node, parent, anchor = null) {
    node.parent = parent
    parent.children.splice(anchor ? parent.children.indexOf(anchor) : parent.children.length, 0, node)
  },
  remove(node) {
    const siblings = node.parent.children
    siblings.splice(siblings.indexOf(node), 1)
  },
})
const passthrough = (_props, { slots }) => vue.h('div', slots.default?.())
const hidden = () => null
const text = node => node.text + node.children.map(text).join('')
const flatten = node => [node, ...node.children.flatMap(flatten)]

function renderRevenue(t, current, previous) {
  const exports = {}
  const requests = []
  page.runInNewContext({
    exports,
    definePageMeta() {},
    useDashboardApi: () => ({
      summary: async () => null,
      operations: async (days) => {
        requests.push(days)
        return {
          period_days: days,
          current_period: { orders: 0, paid_orders: 0, new_customers: 0, revenue: current },
          previous_period: { orders: 0, paid_orders: 0, new_customers: 0, revenue: previous },
          daily: [],
        }
      },
    }),
    require(name) {
      if (name === 'vue') return vue
      if (name === '@lucide/vue') return new Proxy({}, { get: () => hidden })
      if (name === '~/utils/product-input') return { DEFAULT_LOW_STOCK_THRESHOLD: 5 }
      throw new Error(`Unexpected module ${name}`)
    },
  })
  const root = element()
  const app = renderer.createApp(exports.default)
  for (const name of ['NAlert', 'NCard', 'NText', 'NSpin', 'NRadioGroup', 'NRadioButton', 'NEmpty', 'NTooltip', 'NButton', 'NProgress', 'DashboardTrendChart']) {
    app.component(name, passthrough)
  }
  app.mount(root)
  t.after(() => app.unmount())
  return { root, requests }
}

for (const { title, current, previous, expectedChange, expectedClass, currencies } of [
  {
    title: 'shows a USD decline when the current revenue array is empty',
    current: [], previous: [{ currency: 'USD', amount: 42 }, { currency: 'EUR', amount: 50 }],
    expectedChange: '-100.0%', expectedClass: 'change-down', currencies: ['EUR', 'USD'],
  },
  {
    title: 'compares USD across differently ordered revenue arrays and renders all currencies',
    current: [{ currency: 'EUR', amount: 300 }, { currency: 'USD', amount: 15 }],
    previous: [{ currency: 'USD', amount: 10 }, { currency: 'JPY', amount: 1000 }],
    expectedChange: '+50.0%', expectedClass: 'change-up', currencies: ['EUR', 'JPY', 'USD'],
  },
  {
    title: 'keeps the USD card separate when only another currency has revenue',
    current: [{ currency: 'EUR', amount: 40 }], previous: [{ currency: 'EUR', amount: 50 }],
    expectedChange: '持平', expectedClass: 'change-flat', currencies: ['EUR'],
  },
]) {
  test(title, async (t) => {
    const { root, requests } = renderRevenue(t, current, previous)
    await new Promise(resolve => setImmediate(resolve))
    assert.deepEqual(requests, [14])
    const nodes = flatten(root)
    const amount = nodes.find(node => node.props.class === 'metric-value metric-money')
    const usd = current.find(item => item.currency === 'USD')?.amount ?? 0
    const expectedMoney = new Intl.NumberFormat('zh-CN', { style: 'currency', currency: 'USD', maximumFractionDigits: 2 }).format(usd)
    assert.equal(text(amount), expectedMoney)
    assert.match(text(amount.parent), /已支付订单金额（USD）/)
    const change = flatten(amount.parent).find(node => node.props.class === `metric-change ${expectedClass}`)
    assert.equal(text(change), expectedChange)
    assert.deepEqual(nodes.filter(node => node.props.class === 'currency-code').map(text), currencies)
  })
}

test('dashboard explains the stored customer date alongside the UTC order date', async t => {
  const { root } = renderRevenue(t, [], [])
  await new Promise(resolve => setImmediate(resolve))
  assert.match(text(root), /订单按 UTC 创建日期归属.*新增客户按记录中的创建日期归属.*历史客户记录的来源时区未知/)
})
