import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import test from 'node:test'
import vm from 'node:vm'

const require = createRequire(import.meta.url)
const vue = require('vue')
const { compileScript, parse } = require('vue/compiler-sfc')
const ts = require('typescript')
const source = readFileSync(new URL('../app/pages/system-status/index.vue', import.meta.url), 'utf8')
const { descriptor, errors } = parse(source)
assert.deepEqual(errors, [])
const { outputText } = ts.transpileModule(compileScript(descriptor, { id: 'system-status', inlineTemplate: true }).content, {
  compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
})
const page = new vm.Script(outputText)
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
const allNodes = target => [target, ...target.children.flatMap(allNodes)]
const text = target => target.text + target.children.map(text).join('')

async function renderStatus(t, redis, healthComponents, activeConnections = null, gcMillis = null, gcCount = 2) {
  const exports = {}
  page.runInNewContext({
    exports,
    definePageMeta() {},
    window: { setInterval: () => 1, clearInterval() {} },
    useSystemStatusApi: () => ({
      getStatus: async () => ({
        status: 'UP',
        generated_at: '2026-12-01T08:00:00',
        application: {},
        system: { process_cpu_usage: null, system_cpu_usage: null },
        jvm: { gc_collection_count: gcCount, gc_collection_time_ms: gcMillis },
        http: { request_count: 2, server_error_count: 0, average_duration_ms: 450, max_duration_ms: 100 },
        database: { status: 'UP', active_connections: activeConnections, max_connections: 10 },
        redis: { status: 'UP', ...redis },
        health_components: healthComponents,
      }),
    }),
    require(name) {
      if (name === 'vue') return vue
      if (name === '@lucide/vue') return new Proxy({}, { get: () => () => null })
      throw new Error(`Unexpected module ${name}`)
    },
  })
  const root = node()
  const app = renderer.createApp(exports.default)
  const passthrough = (props, { slots }) => vue.h('div', props, slots.default?.())
  for (const name of ['NSwitch', 'NSelect', 'NTooltip', 'NButton', 'NTag', 'NText', 'NSpin', 'NCard', 'NProgress', 'NAlert', 'NEmpty', 'SystemMetricsChart']) {
    app.component(name, passthrough)
  }
  app.mount(root)
  t.after(() => app.unmount())
  await new Promise(resolve => setImmediate(resolve))
  return root
}

test('displays reported Redis cluster details with the scope of a single probe', async t => {
  const root = await renderStatus(t, { mode: 'cluster' }, [
    { id: 'redis', status: 'UP', details: { mode: 'cluster', cluster_size: '3', known_nodes: '6', slots_up: '16384', slots_fail: '0' } },
  ])
  const redis = allNodes(root).find(item => item.props.class?.includes('redis-card'))
  assert.match(text(redis), /一次单节点探测/)
  assert.match(text(redis), /集群分片3.*集群节点6/)
  assert.match(text(redis), /正常槽位16,384.*故障槽位0/)
  assert.doesNotMatch(text(redis), /Key 数/)
})

test('shows missing utilization and GC time as unavailable and labels both HTTP duration windows', async t => {
  const root = await renderStatus(t, { connected_clients: 4, max_clients: null }, [])
  const content = text(root)
  assert.match(content, /连接利用率\s*--/)
  assert.match(content, /客户端利用率\s*--/)
  assert.match(content, /GC 次数 \/ 累计耗时\s*2 \/ --/)
  assert.match(content, /累计平均耗时450 ms.*近期峰值耗时100 ms/)
})

test('keeps genuinely measured zero utilization, GC count and GC time', async t => {
  const root = await renderStatus(t, { connected_clients: 0, max_clients: 10 }, [], 0, 0, 0)
  const content = text(root)
  assert.match(content, /连接利用率\s*0\.0%/)
  assert.match(content, /客户端利用率\s*0\.0%/)
  assert.match(content, /GC 次数 \/ 累计耗时\s*0 \/ 0 ms/)
})

test('shows unavailable GC count with a reported duration', async t => {
  const root = await renderStatus(t, {}, [], null, 80, null)
  assert.match(text(root), /GC 次数 \/ 累计耗时\s*-- \/ 80 ms/)
})
