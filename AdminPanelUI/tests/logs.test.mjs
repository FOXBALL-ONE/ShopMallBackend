import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'
import vm from 'node:vm'
import { compileScript, parse } from 'vue/compiler-sfc'
import ts from 'typescript'
import * as vue from 'vue'

const { h, createRenderer } = vue
const date = '2026-08-08'

function compile(path) {
  let source = readFileSync(new URL(`../app/${path}`, import.meta.url), 'utf8')
  if (path.endsWith('.vue')) {
    const { descriptor, errors } = parse(source, { filename: path })
    assert.deepEqual(errors, [])
    source = compileScript(descriptor, { id: path, inlineTemplate: true }).content
  }
  const { outputText } = ts.transpileModule(source.replaceAll('import.meta.client', 'true'), {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  })
  return new vm.Script(outputText, { filename: path })
}

const pageCode = compile('pages/logs/index.vue')
const apiCode = compile('composables/useLoggingApi.ts')
const settle = () => new Promise(resolve => setImmediate(resolve))
const element = (tag, text = '') => ({ tag, text, children: [], props: {}, parent: null })
const textOf = node => node.text + node.children.map(textOf).join('')
const find = (node, predicate) => predicate(node) ? node : node.children.map(child => find(child, predicate)).find(Boolean)

function detach(node) {
  if (!node.parent) return
  node.parent.children.splice(node.parent.children.indexOf(node), 1)
  node.parent = null
}

const renderer = createRenderer({
  createElement: tag => element(tag),
  createText: text => element('#text', text),
  createComment: () => element('#comment'),
  setText: (node, text) => { node.text = text },
  setElementText: (node, text) => { node.text = text; node.children = [] },
  parentNode: node => node.parent,
  nextSibling: node => node.parent?.children[node.parent.children.indexOf(node) + 1] ?? null,
  patchProp: (node, key, _old, value) => { node.props[key] = value },
  insert(node, parent, anchor = null) {
    detach(node)
    parent.children.splice(anchor ? parent.children.indexOf(anchor) : parent.children.length, 0, node)
    node.parent = parent
  },
  remove: detach,
})

function mount(t, handleGet, handlePut) {
  const calls = []
  const timers = new Map()
  const pane = vue.ref('live')
  const empty = () => null
  const shell = (_props, { slots }) => h('div', slots.default?.())
  const api = {}
  const exports = {}
  const http = {
    get(path, query, options) {
      calls.push({ path, query: { ...query } })
      return path === '/logs/live' ? new Promise(() => {}) : handleGet(path, query, options)
    },
    put(path, query) {
      calls.push({ method: 'PUT', path, query: { ...query } })
      return handlePut(path, query)
    },
  }
  apiCode.runInNewContext({ exports: api, useHttp: () => http, useRuntimeConfig: () => ({ public: {} }) })
  pageCode.runInNewContext({
    exports,
    AbortController,
    TextEncoder,
    definePageMeta() {},
    useLoggingApi: api.useLoggingApi,
    document: {
      visibilityState: 'visible',
      addEventListener() {},
      removeEventListener() {},
      createElement: () => ({ getContext: () => null }),
    },
    window: {
      setInterval(callback, interval) { timers.set(interval, callback); return interval },
      clearInterval(id) { timers.delete(id) },
    },
    require(name) {
      if (name === 'vue') return vue
      if (name === 'naive-ui') return { useMessage: () => ({ success() {}, warning() {}, error() {} }) }
      if (name === '@lucide/vue') return new Proxy({}, { get: () => empty })
      throw new Error(`Unexpected import ${name}`)
    },
  })

  const host = element('root')
  const app = renderer.createApp(exports.default)
  const components = {
    NAlert: (attrs, { slots }) => h('aside', {}, [attrs.title, slots.default?.()]),
    NButton: (attrs, { slots }) => h('button', attrs, slots.default?.() ?? []),
    NInput: (attrs) => h('input', attrs),
    NRadioGroup: (attrs, { slots }) => h('fieldset', attrs, slots.default?.()),
    NTooltip: (_attrs, { slots }) => h('div', slots.trigger?.()),
    NTabs: (_attrs, { slots }) => h('div', slots.default?.()),
    NTabPane: ({ name }, { slots }) => name === pane.value ? h('section', slots.default?.()) : null,
    NVirtualList: {
      props: ['items'],
      setup(props, { expose, slots }) {
        expose({ getScrollContainer: () => null })
        return () => h('div', (props.items ?? []).flatMap(item => slots.default?.({ item }) ?? []))
      },
    },
  }
  for (const name of ['NText', 'NTag', 'NSpin', 'NSpace', 'NForm', 'NFormItem', 'NDescriptions', 'NDescriptionsItem']) {
    components[name] = shell
  }
  for (const name of ['NSelect', 'NCheckbox', 'NEmpty', 'NSwitch', 'NRadioButton']) {
    components[name] = empty
  }
  for (const [name, component] of Object.entries(components)) app.component(name, component)
  app.mount(host)
  t.after(() => {
    app.unmount()
    assert.equal(timers.size, 0)
  })
  return {
    calls,
    text: () => textOf(host),
    tick: () => timers.get(5_000)(),
    async tab(name) {
      pane.value = name
      const tabs = find(host, node => node.props['onUpdate:value'])
      tabs.props['onUpdate:value'](name)
      await settle()
    },
    async click(label) {
      const button = find(host, node => node.tag === 'button' && (node.props['aria-label'] === label || textOf(node).trim() === label))
      assert.ok(button, `Missing button: ${label}`)
      assert.ok(!button.props.disabled && !button.props.loading, `Unavailable button: ${label}`)
      button.props.onClick()
      await settle()
    },
    async keyword(value, submit = false) {
      const input = find(host, node => node.tag === 'input' && node.props.placeholder === '内容筛选')
      assert.ok(input && !input.props.disabled)
      input.props['onUpdate:value'](value)
      await vue.nextTick()
      if (submit) input.props.onKeyup({ key: 'Enter' })
      await settle()
    },
    async editTemplate(value) {
      const input = find(host, node => node.tag === 'input' && node.props.type === 'textarea')
      assert.ok(input && !input.props.disabled)
      input.props['onUpdate:value'](value)
      await settle()
    },
    async mode(value) {
      const group = find(host, node => node.tag === 'fieldset')
      assert.ok(group && !group.props.disabled)
      group.props['onUpdate:value'](value)
      await settle()
    },
    async file(filename) {
      const button = find(host, node => node.tag === 'button' && textOf(node).startsWith(filename))
      assert.ok(button && !button.props.disabled)
      button.props.onClick()
      await settle()
    },
  }
}

test('log status updates on schedule and manual refresh, invalidates stale data and recovers', async t => {
  const healthy = { runtime_status: 'UP', instance_id: 'node-a', active_file: 'active.log' }
  const states = [
    healthy,
    { ...healthy, runtime_status: 'DEGRADED', runtime_error: 'Redis read failed', last_file_error: 'Disk I/O failed', active_file: null },
    Object.assign(new Error('network offline'), { statusCode: 503 }),
    healthy,
  ]
  const page = mount(t, async (path, _query, options) => {
    assert.equal(path, '/logs/status')
    assert.ok(options.signal instanceof AbortSignal)
    const state = states.shift()
    if (state instanceof Error) throw state
    return state
  })
  await settle()
  assert.match(page.text(), /配置同步正常.*active\.log/)

  page.tick()
  await settle()
  assert.match(page.text(), /配置同步异常.*Redis read failed.*日志文件写入异常.*Disk I\/O failed/)
  assert.doesNotMatch(page.text(), /配置同步正常|active\.log/)

  await page.click('刷新当前日志视图')
  assert.match(page.text(), /本机状态读取失败.*network offline/)
  assert.doesNotMatch(page.text(), /配置同步正常|Disk I\/O failed|active\.log/)

  await page.click('刷新当前日志视图')
  assert.match(page.text(), /配置同步正常.*active\.log/)
  assert.doesNotMatch(page.text(), /本机状态读取失败|配置同步异常|日志文件写入异常/)
  assert.equal(page.calls.filter(({ path }) => path === '/logs/status').length, 4)
})

const filename = index => `20260808T120000.000-${index}.log`
const file = index => ({ filename: filename(index), date, file_time: `${date}T12:00:00`, rotation_index: index })
const stablePage = (source, index, offset, boundary = null) => ({
  history_source: source,
  applied_after_file: boundary === null ? null : filename(boundary),
  files: [file(index)],
  next_cursor: offset,
  next_after_file: offset === null ? null : filename(index),
})

const contentPage = (source, index, text, offset = 0, nextOffset = 200, eof = false) => ({
  history_source: source,
  filename: filename(index),
  lines: text ? [{ offset, next_offset: nextOffset, text }] : [],
  next_offset: nextOffset,
  eof,
})
const contentQueries = page => page.calls.filter(({ path }) => path === '/logs/history/content').map(({ query }) => query)

function deferred() {
  let resolve, reject
  const promise = new Promise((res, rej) => { resolve = res; reject = rej })
  return { promise, resolve, reject }
}

function mountHistory(t, pages, content = (query, lastPage) =>
  contentPage(lastPage.history_source, query.rotation_index, null, 0, 0, true)) {
  let lastPage
  const page = mount(t, async (path, query) => {
    if (path === '/logs/status') return { runtime_status: 'UNKNOWN' }
    if (path === '/logs/history/dates') return { history_source: 'source-a', dates: [{ date, size_bytes: 8, file_count: 4 }] }
    if (path === '/logs/history/files') return lastPage = pages.shift()
    if (path === '/logs/history/content') return content(query, lastPage)
    throw new Error(`Unexpected GET ${path}`)
  })
  return page
}

test('log history keeps continuous keyset pages on one source and sends compatible numeric offsets', async t => {
  const page = mountHistory(t, [
    stablePage('source-a', 3, 1),
    stablePage('source-a', 2, 3, 3),
    stablePage('source-a', 1, null, 2),
  ])
  await page.tab('history')
  await page.click('加载更多文件')
  await page.click('加载更多文件')
  assert.deepEqual(page.calls.filter(({ path }) => path === '/logs/history/files').map(({ query }) => query), [
    { date, limit: 100 },
    { date, limit: 100, cursor: 1, after_file: filename(3) },
    { date, limit: 100, cursor: 3, after_file: filename(2) },
  ])
  for (const index of [3, 2, 1]) assert.ok(page.text().includes(filename(index)))
  assert.doesNotMatch(page.text(), /加载更多文件|重新加载文件列表/)
})

test('log history permits an old first page, rejects an old continuation, and restarts a fresh list', async t => {
  const page = mountHistory(t, [
    { files: [file(7)], next_cursor: 1 },
    stablePage('source-a', 3, 1),
    { files: [file(9)], next_cursor: null },
    stablePage('source-b', 5, 1),
    stablePage('source-b', 4, null, 5),
  ])
  await page.tab('history')
  assert.ok(page.text().includes(filename(7)))
  assert.match(page.text(), /未提供来源标识/)
  assert.doesNotMatch(page.text(), /加载更多文件/)
  assert.ok(!page.calls.some(({ path }) => path === '/logs/history/content'))

  await page.click('重新加载文件列表')
  await page.click('加载更多文件')
  assert.ok(page.text().includes(filename(3)))
  assert.ok(!page.text().includes(filename(9)))
  assert.match(page.text(), /无法验证续页/)
  assert.doesNotMatch(page.text(), /加载更多文件/)

  await page.click('重新加载文件列表')
  await page.click('加载更多文件')
  assert.ok(!page.text().includes(filename(3)))
  assert.ok(page.text().includes(filename(5)))
  assert.ok(page.text().includes(filename(4)))
  assert.deepEqual(page.calls.filter(({ path }) => path === '/logs/history/files').map(({ query }) => query), [
    { date, limit: 100 },
    { date, limit: 100 },
    { date, limit: 100, cursor: 1, after_file: filename(3) },
    { date, limit: 100 },
    { date, limit: 100, cursor: 1, after_file: filename(5) },
  ])
})

for (const [description, continuation] of [
  ['another source', stablePage('source-b', 2, null, 3)],
  ['a missing applied boundary on the last page', stablePage('source-a', 2, null)],
  ['a different applied boundary', stablePage('source-a', 2, null, 4)],
  ['a missing next boundary on an intermediate page', { ...stablePage('source-a', 2, 2, 3), next_after_file: undefined }],
  ['a repeated filename', stablePage('source-a', 3, null, 3)],
]) {
  test(`log history rejects ${description}`, async t => {
    const page = mountHistory(t, [stablePage('source-a', 3, 1), continuation])
    await page.tab('history')
    await page.click('加载更多文件')
    assert.ok(page.text().includes(filename(3)))
    assert.equal(page.text().split(filename(3)).length - 1, 2)
    assert.ok(!page.text().includes(filename(2)))
    assert.match(page.text(), /无法验证续页.*重新加载文件列表/)
    assert.doesNotMatch(page.text(), /加载更多文件/)
  })
}

test('log history does not synthesize the missing continuation boundary on a first page', async t => {
  const page = mountHistory(t, [{ ...stablePage('source-a', 3, 1), next_after_file: undefined }])
  await page.tab('history')
  assert.ok(page.text().includes(filename(3)))
  assert.match(page.text(), /文件列表缺少有效续页边界.*重新加载文件列表/)
  assert.doesNotMatch(page.text(), /加载更多文件/)
})

test('log history rejects file contents from a different source even if the filename matches', async t => {
  const page = mountHistory(t, [stablePage('source-a', 3, null)], () => ({
    history_source: 'source-b',
    filename: filename(3),
    lines: [{ offset: 0, text: 'other directory line' }],
    next_offset: 21,
    eof: true,
  }))
  await page.tab('history')
  assert.match(page.text(), /无法验证日志内容.*重新加载文件列表/)
  assert.doesNotMatch(page.text(), /other directory line/)
})

test('log history continues with the submitted keyword and restarts at the beginning on submit', async t => {
  const page = mountHistory(t, [stablePage('source-a', 3, null)], query => {
    if (query.after_offset !== undefined) return contentPage('source-a', 3, 'first keyword continuation', 200, 400, true)
    return contentPage('source-a', 3, query.query ? `first page for ${query.query}` : 'unfiltered page')
  })
  const base = { date, file_time: file(3).file_time, rotation_index: 3, tail: false, limit: 200 }
  await page.tab('history')
  await page.mode('start')
  await page.keyword('  first keyword  ', true)
  await page.keyword('second keyword')
  assert.match(page.text(), /当前结果筛选「first keyword」/)
  await page.click('继续读取')
  assert.match(page.text(), /first page for first keyword.*first keyword continuation/)
  assert.deepEqual(contentQueries(page).slice(-2), [
    { ...base, query: 'first keyword' },
    { ...base, after_offset: 200, query: 'first keyword' },
  ])
  await page.click('查询历史日志内容')
  assert.deepEqual(contentQueries(page).at(-1), { ...base, query: 'second keyword' })
  assert.match(page.text(), /first page for second keyword/)
  assert.doesNotMatch(page.text(), /first keyword/)

  await page.keyword('   ', true)
  assert.deepEqual(contentQueries(page).at(-1), base)
  assert.match(page.text(), /unfiltered page/)
})

test('log history ignores late continuations and earlier searches after a newer search', async t => {
  const continuation = deferred()
  const oldSearch = deferred()
  const newestSearch = deferred()
  const page = mountHistory(t, [stablePage('source-a', 3, null)], query => {
    if (query.after_offset !== undefined) return continuation.promise
    if (query.query === 'old search') return oldSearch.promise
    if (query.query === 'new search') return newestSearch.promise
    return contentPage('source-a', 3, 'verified original content')
  })
  await page.tab('history')
  await page.mode('start')
  await page.click('继续读取')
  await page.keyword('old search', true)
  await page.keyword('new search')
  await page.click('查询历史日志内容')

  continuation.resolve(contentPage('source-a', 3, 'delayed continuation content', 200))
  oldSearch.reject(Object.assign(new Error('missing on other node'), { statusCode: 404 }))
  await settle()
  assert.match(page.text(), /verified original content/)
  assert.doesNotMatch(page.text(), /delayed continuation content|找不到该日志文件|继续读取/)

  newestSearch.resolve(contentPage('source-a', 3, 'newest search content', 0, 321))
  await settle()
  assert.match(page.text(), /newest search content.*继续读取/)
  assert.doesNotMatch(page.text(), /verified original content/)
})

test('log history discards former file and mode responses and preserves keyword tail requests', async t => {
  const oldTail = deferred()
  const oldHead = deferred()
  const page = mountHistory(t, [{ ...stablePage('source-a', 3, null), files: [file(3), file(2)] }], query => {
    if (query.rotation_index === 2) return contentPage('source-a', 2, 'selected file content')
    if (!query.tail) return oldHead.promise
    if (query.query) return oldTail.promise
    return contentPage('source-a', 3, 'initial tail')
  })
  await page.tab('history')
  await page.keyword('needle', true)
  await page.mode('start')
  await page.file(filename(2))
  oldTail.resolve(contentPage('source-a', 3, 'obsolete tail'))
  oldHead.resolve(contentPage('source-a', 3, 'obsolete start'))
  await settle()
  assert.match(page.text(), /selected file content/)
  assert.doesNotMatch(page.text(), /initial tail|obsolete/)

  await page.keyword('unsubmitted draft')
  await page.mode('tail')
  assert.deepEqual(contentQueries(page).slice(-4).map(({ query, rotation_index, tail, after_offset }) => ({
    query, rotation_index, tail, after_offset,
  })), [
    { query: 'needle', rotation_index: 3, tail: true, after_offset: undefined },
    { query: 'needle', rotation_index: 3, tail: false, after_offset: undefined },
    { query: 'needle', rotation_index: 2, tail: false, after_offset: undefined },
    { query: 'needle', rotation_index: 2, tail: true, after_offset: undefined },
  ])
  assert.doesNotMatch(page.text(), /继续读取/)
})

test('log history preserves verified lines after a continuation 404 and can reload on the new node', async t => {
  const page = mountHistory(t, [stablePage('source-a', 3, null), stablePage('source-b', 3, null)], (query, files) => {
    if (query.after_offset !== undefined) throw Object.assign(new Error('file missing'), { statusCode: 404 })
    return contentPage(files.history_source, 3, `verified lines on ${files.history_source}`)
  })
  await page.tab('history')
  await page.mode('start')
  await page.keyword('needle', true)
  await page.keyword('draft')
  await page.click('继续读取')
  assert.match(page.text(), /找不到该日志文件.*重新加载文件列表/)
  assert.match(page.text(), /verified lines on source-a/)
  assert.doesNotMatch(page.text(), /继续读取/)

  await page.click('重新加载文件列表')
  assert.match(page.text(), /verified lines on source-b.*继续读取/)
  assert.doesNotMatch(page.text(), /verified lines on source-a|找不到该日志文件/)
  assert.deepEqual(contentQueries(page).at(-1), {
    date, file_time: file(3).file_time, rotation_index: 3, tail: false, limit: 200, query: 'needle',
  })
})

test('log history lets an initial file 404 recover through a new file list', async t => {
  const page = mountHistory(t, [stablePage('source-a', 3, null), stablePage('source-b', 2, null)], (query, files) => {
    if (query.rotation_index === 3) throw Object.assign(new Error('file missing'), { statusCode: 404 })
    return contentPage(files.history_source, 2, 'available after reload')
  })
  await page.tab('history')
  assert.match(page.text(), /找不到该日志文件.*重新加载文件列表/)
  await page.click('重新加载文件列表')
  assert.doesNotMatch(page.text(), /找不到该日志文件/)
  assert.match(page.text(), /available after reload/)
  assert.deepEqual(contentQueries(page).map(({ rotation_index, tail }) => ({ rotation_index, tail })), [
    { rotation_index: 3, tail: true },
    { rotation_index: 2, tail: true },
  ])
})

test('log history follows the returned offset through a filtered page without matches', async t => {
  const page = mountHistory(t, [stablePage('source-a', 3, null)], query => {
    if (query.after_offset === 200) return contentPage('source-a', 3, null, 0, 500)
    if (query.after_offset === 500) return contentPage('source-a', 3, 'later match', 510, 600, true)
    return contentPage('source-a', 3, 'first match')
  })
  await page.tab('history')
  await page.mode('start')
  await page.keyword('match', true)
  await page.click('继续读取')
  await page.click('继续读取')
  assert.match(page.text(), /first match.*later match/)
  assert.deepEqual(contentQueries(page).slice(-2).map(({ query, after_offset }) => ({ query, after_offset })), [
    { query: 'match', after_offset: 200 },
    { query: 'match', after_offset: 500 },
  ])
})

test('closed log tail ends pagination with a notice and retains verified lines', async t => {
  const page = mountHistory(t, [stablePage('source-a', 3, null)], query => query.after_offset === undefined
    ? contentPage('source-a', 3, 'verified line', 0, 200)
    : { ...contentPage('source-a', 3, null, 200, 215, true), truncated_tail: true })
  await page.tab('history')
  await page.mode('start')
  assert.match(page.text(), /verified line/)
  await page.click('继续读取')
  assert.match(page.text(), /已关闭的日志文件末尾存在未完成记录/)
  assert.match(page.text(), /verified line/)
  assert.deepEqual(contentQueries(page).slice(-2).map(({ tail, after_offset }) => [tail, after_offset]), [[false, undefined], [false, 200]])
  assert.doesNotMatch(page.text(), /继续读取/)
})

test('log settings save submits the loaded generation and reloads after a conflict', async t => {
  let generation = 'generation-a'
  const page = mount(t, async path => {
    if (path === '/logs/status') return { runtime_status: 'UNKNOWN' }
    assert.equal(path, '/logs/settings')
    return {
      settings_id: generation, version: 1, root_level: 'INFO', logger_overrides: [],
      output_template: '{message}', source: 'REDIS',
    }
  }, async () => {
    generation = 'generation-b'
    throw Object.assign(new Error('Conflict'), { statusCode: 409 })
  })
  await page.tab('settings')
  await page.editTemplate('{level} {message}')
  await page.click('保存设置')
  const [firstSave] = page.calls.filter(call => call.method === 'PUT')
  assert.equal(firstSave.query.expected_settings_id, 'generation-a')
  assert.equal(firstSave.query.expected_version, 1)

  await page.editTemplate('{message} {level}')
  await page.click('保存设置')
  const [, secondSave] = page.calls.filter(call => call.method === 'PUT')
  assert.equal(secondSave.query.expected_settings_id, 'generation-b')
  assert.equal(secondSave.query.expected_version, 1)
})

for (const [description, mismatched] of [
  ['a different source', contentPage('source-b', 3, 'invalid continuation', 200, 300)],
  ['a different file', contentPage('source-a', 4, 'invalid continuation', 200, 300)],
  ['overlapping offsets', contentPage('source-a', 3, 'invalid continuation', 199, 300)],
  ['a regressed offset with no matches', contentPage('source-a', 3, null, 0, 100)],
]) {
  test(`log history keeps verified lines when continuation returns ${description}`, async t => {
    const page = mountHistory(t, [stablePage('source-a', 3, null)], query => query.after_offset === undefined
      ? contentPage('source-a', 3, 'verified lines')
      : mismatched)
    await page.tab('history')
    await page.mode('start')
    await page.click('继续读取')
    assert.match(page.text(), /无法验证日志内容.*重新加载文件列表/)
    assert.match(page.text(), /verified lines/)
    assert.doesNotMatch(page.text(), /invalid continuation|继续读取/)
  })
}
