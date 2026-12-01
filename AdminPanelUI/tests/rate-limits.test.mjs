import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import vm from 'node:vm'
import { compileScript, parse } from 'vue/compiler-sfc'
import ts from 'typescript'
import * as vue from 'vue'

function load(path, globals) {
  let source = readFileSync(new URL(`../app/${path}`, import.meta.url), 'utf8')
  if (path.endsWith('.vue')) {
    const { descriptor, errors } = parse(source, { filename: path })
    assert.deepEqual(errors, [])
    source = compileScript(descriptor, { id: path, inlineTemplate: true }).content
  }
  const { outputText } = ts.transpileModule(source, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  })
  const exports = {}
  vm.runInNewContext(outputText, { ...globals, exports }, { filename: path })
  return exports
}

const node = (tag, text = '') => ({ tag, text, props: {}, children: [], parent: null })
const textOf = element => element.text + element.children.map(textOf).join('')
const find = (element, predicate) => predicate(element) ? element : element.children.map(child => find(child, predicate)).find(Boolean)
const all = (element, tag) => [...(element.tag === tag ? [element] : []), ...element.children.flatMap(child => all(child, tag))]
const settle = () => new Promise(resolve => setImmediate(resolve))

function detach(element) {
  if (!element.parent) return
  element.parent.children.splice(element.parent.children.indexOf(element), 1)
  element.parent = null
}

const renderer = vue.createRenderer({
  createElement: node,
  createText: text => node('#text', text),
  createComment: () => node('#comment'),
  setText: (element, text) => { element.text = text },
  setElementText: (element, text) => { element.text = text; element.children = [] },
  parentNode: element => element.parent,
  nextSibling: element => element.parent?.children[element.parent.children.indexOf(element) + 1] ?? null,
  patchProp: (element, key, _old, value) => { element.props[key] = value },
  insert(element, parent, anchor = null) {
    detach(element)
    parent.children.splice(anchor ? parent.children.indexOf(anchor) : parent.children.length, 0, element)
    element.parent = parent
  },
  remove: detach,
})

function mount(t, http) {
  const { useRateLimitApi } = load('composables/useRateLimitApi.ts', {
    useRuntimeConfig: () => ({ public: {} }), useHttp: () => http,
  })
  const { default: component } = load('pages/rate-limits/index.vue', {
    definePageMeta() {},
    useRateLimitApi,
    require(name) {
      if (name === 'vue') return vue
      if (name === 'naive-ui') return { useMessage: () => ({ success() {}, warning() {}, error() {} }) }
      if (name === '@lucide/vue') return new Proxy({}, { get: () => () => null })
      throw new Error(`Unexpected import ${name}`)
    },
  })
  const app = renderer.createApp(component)
  const shell = (_attrs, { slots }) => vue.h('div', slots.default?.())
  for (const tag of ['NAlert', 'NDescriptions', 'NDescriptionsItem', 'NEmpty', 'NFormItem', 'NSpace', 'NSpin', 'NTag', 'NText']) {
    app.component(tag, shell)
  }
  app.component('NForm', {
    setup(_props, { expose, slots }) {
      expose({ restoreValidation() {}, async validate() {} })
      return () => vue.h('form', slots.default?.())
    },
  })
  app.component('NTooltip', (_attrs, { slots }) => vue.h('div', slots.trigger?.()))
  for (const [name, tag] of Object.entries({
    NButton: 'button', NInputNumber: 'quota', NSwitch: 'switch', NCheckbox: 'checkbox', NInput: 'input',
  })) {
    app.component(name, (attrs, { slots }) => vue.h(tag, attrs, slots.default?.()))
  }
  const host = node('root')
  app.mount(host)
  t.after(() => app.unmount())
  return {
    button: label => find(host, element => element.tag === 'button' && textOf(element).trim() === label),
    input: (tag, label = '') => find(host, element => element.tag === tag && textOf(element).includes(label)),
    inputs: tag => all(host, tag),
    text: () => textOf(host),
  }
}

const fail = statusCode => Object.assign(new Error('Unavailable'), { statusCode })
const policy = {
  enabled: false, window_seconds: 60, authenticated_requests_per_minute: 12,
  anonymous_requests_per_minute: 6, excluded_paths: ['/api/catalog/**'],
  version: 8, settings_id: 'generation-a', source: 'REDIS', updated_by: 42, updated_at: '2026-12-01T12:00:00',
}

test('recovery requires explicit confirmation and submits exactly one complete policy', async t => {
  const calls = []
  const page = mount(t, {
    async get() { throw fail(503) },
    async put(path, query, options) {
      calls.push({ path, query: { ...query, excluded_path: Array.from(query.excluded_path ?? []) }, options })
      return policy
    },
  })
  await settle()
  page.button('恢复限速策略').props.onClick()
  await settle()
  assert.equal(page.button('确认恢复').props.disabled, true)
  const [firstQuota, secondQuota] = page.inputs('quota')
  assert.equal(firstQuota.props.value, null)
  assert.equal(secondQuota.props.value, null)
  firstQuota.props['onUpdate:value'](12)
  secondQuota.props['onUpdate:value'](6)
  page.input('switch').props['onUpdate:value'](false)
  page.button('添加路径').props.onClick()
  await settle()
  page.input('input').props['onUpdate:value']('/api/catalog/**')
  page.input('checkbox').props['onUpdate:checked'](true)
  await settle()
  assert.equal(page.button('确认恢复').props.disabled, false)
  page.button('确认恢复').props.onClick()
  await settle()
  assert.equal(calls.length, 1)
  assert.deepEqual(calls[0].query, {
    enabled: false, authenticated_requests_per_minute: 12, anonymous_requests_per_minute: 6,
    excluded_path: ['/api/catalog/**'], confirm_replacement: true,
  })
  assert.equal(calls[0].path, '/rate-limit-settings/recover')
  assert.equal(calls[0].options.retry, 0)
  assert.equal(page.button('确认恢复'), undefined)
  assert.match(page.text(), /Redis 运行时设置/)
})

test('authorization errors keep the restoration action unavailable', async t => {
  const page = mount(t, { async get() { throw fail(403) } })
  await settle()
  assert.equal(page.button('恢复限速策略'), undefined)
  assert.equal(page.button('保存').props.disabled, true)
})

test('policy writes carry both concurrency fields and reload a same-version replacement', async t => {
  const calls = []
  let current = { ...policy, version: 1 }
  const page = mount(t, {
    async get() { return current },
    async put(path, query) {
      calls.push({ path, query })
      if (query.expected_settings_id !== current.settings_id || query.expected_version !== current.version) {
        throw fail(409)
      }
      current = { ...current, enabled: query.enabled, version: current.version + 1 }
      return current
    },
  })
  await settle()
  current = { ...current, settings_id: 'generation-b' }
  page.inputs('quota')[0].props['onUpdate:value'](50)
  await settle()
  await page.button('保存').props.onClick()
  await settle()

  assert.equal(calls[0].path, '/rate-limit-settings')
  assert.equal(calls[0].query.expected_settings_id, 'generation-a')
  assert.equal(calls[0].query.expected_version, 1)
  assert.equal(page.inputs('quota')[0].props.value, policy.authenticated_requests_per_minute)

  await page.input('switch').props['onUpdate:value'](true)
  await settle()
  assert.equal(calls[1].path, '/rate-limit-settings/enabled')
  assert.deepEqual({ ...calls[1].query }, {
    enabled: true, expected_settings_id: 'generation-b', expected_version: 1,
  })

  page.inputs('quota')[0].props['onUpdate:value'](18)
  await settle()
  await page.button('保存').props.onClick()
  assert.equal(calls[2].query.expected_settings_id, 'generation-b')
  assert.equal(calls[2].query.expected_version, 2)
})
