import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import vm from 'node:vm'
import ts from 'typescript'
import * as vue from 'vue'
import { compileScript, parse } from 'vue/compiler-sfc'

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
  const notices = []
  const calls = []
  const apiBase = 'https://admin.example.test/admin/api'
  const api = load('composables/useOrderSettingsApi.ts', {
    useRuntimeConfig: () => ({ public: { adminApiBase: apiBase } }),
    useHttp(base) {
      assert.equal(base, apiBase)
      return {
        get(path, query, options) {
          calls.push({ method: 'GET', path, query, options: { ...options } })
          return http.get()
        },
        put(path, query, options) {
          calls.push({ method: 'PUT', path, query: { ...query }, options: { ...options } })
          return http.put(query)
        },
      }
    },
  })
  const { default: component } = load('pages/orders/settings.vue', {
    definePageMeta() {},
    require(name) {
      if (name === 'vue') return vue
      if (name === '~/composables/useOrderSettingsApi') return api
      if (name === 'naive-ui') return { useMessage: () => ({ success: text => notices.push(text), error: text => notices.push(text) }) }
      if (name === '@lucide/vue') return new Proxy({}, { get: () => () => null })
      throw new Error(`Unexpected import ${name}`)
    },
  })
  const app = renderer.createApp(component)
  for (const [name, tag] of Object.entries({
    NAlert: 'div', NButton: 'button', NCard: 'section', NDescriptions: 'div', NDescriptionsItem: 'div',
    NForm: 'form', NFormItem: 'div', NInput: 'input', NSpace: 'div', NSpin: 'div', NText: 'span',
  })) {
    app.component(name, (attrs, { slots }) => vue.h(tag, attrs, slots.default?.()))
  }
  const host = node('root')
  app.mount(host)
  t.after(() => app.unmount())
  const byTag = tag => find(host, element => element.tag === tag)
  const button = label => find(host, element => element.tag === 'button' && textOf(element).trim() === label)
  return {
    calls,
    notices,
    button,
    input: () => byTag('input'),
    text: () => textOf(host),
    time: () => byTag('time'),
    refresh: () => button('刷新设置').props.onClick(),
    submit: () => byTag('form').props.onSubmit({ preventDefault() {} }),
    edit: value => byTag('input').props['onUpdate:value'](value),
  }
}

const settings = {
  auto_receipt_days: 30,
  settings_id: 'policy-a',
  version: 1,
  effective_from: '2026-12-03T09:00:00.123',
  updated_by: null,
}
const error = statusCode => Object.assign(new Error('Internal transport details'), { statusCode })

test('validates complete integer input and saves both inclusive endpoints as query parameters', async t => {
  let current = settings
  const page = mount(t, {
    async get() { return current },
    async put(query) {
      current = { ...current, auto_receipt_days: query.auto_receipt_days, version: current.version + 1 }
      return current
    },
  })
  await settle()
  assert.deepEqual(page.calls[0], {
    method: 'GET', path: '/order-settings', query: undefined, options: { cache: 'no-store' },
  })
  assert.equal(page.input().props.value, '30')
  assert.equal(page.time().props.datetime, `${settings.effective_from}Z`)
  assert.match(page.text(), /2026-12-03 09:00:00\.123 UTC/)
  const help = page.input().parent.children[1]
  assert.equal(help.props.id, 'auto-receipt-days-help')
  assert.match(textOf(help), /1–365 之间的整数/)
  assert.match(page.text(), /从订单创建时开始计时.*此后新建的订单.*已创建的订单继续沿用原有规则/)
  assert.match(page.text(), /已全部交付.*没有进行中的退款或售后/)

  for (const invalid of ['', '0', '366', '1.5', '1e2', '-1', '３０']) {
    page.edit(invalid)
    await page.submit()
    await settle()
    const feedback = page.input().parent.children[2]
    assert.equal(feedback.props.role, 'alert')
    assert.equal(textOf(feedback), textOf(help))
  }
  assert.equal(page.calls.length, 1)

  for (const [value, version] of [[1, 1], [365, 2]]) {
    page.edit(String(value))
    await page.submit()
    await settle()
    assert.deepEqual(page.calls.at(-1), {
      method: 'PUT', path: '/order-settings',
      query: { auto_receipt_days: value, expected_settings_id: 'policy-a', expected_version: version },
      options: { payloadMode: 'query', retry: 0 },
    })
    assert.equal(page.button('保存').props.disabled, true)
  }
})

test('a failed initial read keeps saving unavailable and refresh loads the server value', async t => {
  let readings = 0
  const page = mount(t, {
    async get() {
      if (++readings === 1) throw error(403)
      return { ...settings, auto_receipt_days: 42 }
    },
  })
  await settle()
  assert.equal(page.input(), undefined)
  assert.equal(page.button('保存'), undefined)
  assert.match(page.text(), /读取订单设置失败。请核对当前账号的管理员权限/)
  assert.doesNotMatch(page.text(), /Internal transport details/)
  await page.refresh()
  await settle()
  assert.equal(page.input().props.value, '42')
  assert.doesNotMatch(page.text(), /读取订单设置失败/)
})

test('a pending save blocks duplicate submissions and refresh and displays the saved effective time', async t => {
  const effectiveFrom = '2026-12-03T10:00:00'
  const pending = Promise.withResolvers()
  const page = mount(t, { async get() { return settings }, put() { return pending.promise } })
  await settle()
  page.edit('45')
  const submission = page.submit()
  await settle()
  assert.equal(page.button('保存').props.loading, true)
  assert.equal(page.input().props.disabled, true)
  assert.equal(page.button('刷新设置').props.disabled, true)
  await page.submit()
  await page.refresh()
  assert.equal(page.calls.length, 2)

  pending.resolve({ ...settings, auto_receipt_days: 45, version: 2, effective_from: effectiveFrom, updated_by: 42 })
  await submission
  await settle()
  assert.equal(page.time().props.datetime, `${effectiveFrom}Z`)
  assert.deepEqual(page.notices, ['订单设置已保存'])
})

test('a conflict preserves the draft through a failed refresh and waits for explicit resubmission', async t => {
  let reads = 0
  const latest = { ...settings, auto_receipt_days: 20, settings_id: 'policy-b', effective_from: '2026-12-03T09:30:00' }
  const page = mount(t, {
    async get() {
      reads++
      if (reads === 1) return settings
      if (reads === 2) throw error(503)
      return latest
    },
    async put(query) {
      if (query.expected_settings_id === 'policy-a') throw error(409)
      return { ...latest, auto_receipt_days: query.auto_receipt_days, version: latest.version + 1 }
    },
  })
  await settle()
  page.edit('60')
  await page.submit()
  await settle()
  assert.match(page.text(), /待保存的天数已保留.*刷新设置/)
  assert.equal(page.button('保存').props.disabled, true)
  await page.submit()
  assert.deepEqual(page.calls.map(call => call.method), ['GET', 'PUT'])

  await page.refresh()
  await settle()
  assert.equal(page.input().props.value, '60')
  assert.equal(page.button('保存').props.disabled, true)
  assert.match(page.text(), /读取订单设置失败/)
  assert.doesNotMatch(page.text(), /Internal transport details/)

  await page.refresh()
  await settle()
  assert.equal(page.input().props.value, '60')
  assert.equal(page.time().props.datetime, `${latest.effective_from}Z`)
  assert.equal(page.button('重新提交').props.disabled, false)
  assert.deepEqual(page.calls.map(call => call.method), ['GET', 'PUT', 'GET', 'GET'])
  await page.submit()
  await settle()
  assert.deepEqual(page.calls.at(-1).query, { auto_receipt_days: 60, expected_settings_id: 'policy-b', expected_version: 1 })
  assert.equal(page.button('保存').props.disabled, true)
})

test('refreshing an edited draft requires review if the saved version has changed', async t => {
  let current = settings
  const page = mount(t, { async get() { return current } })
  await settle()
  page.edit('45')
  current = { ...settings, auto_receipt_days: 20, version: 2 }
  await page.refresh()
  await settle()
  assert.match(page.text(), /已读取最新设置/)
  assert.equal(page.input().props.value, '45')
  assert.equal(page.button('重新提交').props.disabled, false)
  assert.deepEqual(page.calls.map(call => call.method), ['GET', 'GET'])
})

test('save failures show a filtered message and retain the draft for retry', async t => {
  const page = mount(t, {
    async get() { return settings },
    async put() { throw error(429) },
  })
  await settle()
  page.edit('45')
  await page.submit()
  await settle()
  assert.deepEqual(page.notices, ['保存订单设置失败。请求过于频繁，请稍后重试。'])
  assert.equal(page.input().props.value, '45')
  assert.equal(page.time().props.datetime, `${settings.effective_from}Z`)
  assert.equal(page.button('保存').props.disabled, false)
})
