import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import test from 'node:test'
import vm from 'node:vm'

const require = createRequire(import.meta.url)
const vue = require('vue')
const { compileScript, parse } = require('vue/compiler-sfc')
const ts = require('typescript')
const { h, ref } = vue
const root = new URL('../app/', import.meta.url)
const compiled = new Map()

function loadSource(path) {
  if (!compiled.has(path)) {
    let source = readFileSync(new URL(path, root), 'utf8')
    if (path.endsWith('.vue')) {
      const { descriptor, errors } = parse(source, { filename: path })
      assert.deepEqual(errors, [])
      source = compileScript(descriptor, { id: path, inlineTemplate: true }).content
    }
    const { outputText } = ts.transpileModule(source, {
      compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
    })
    compiled.set(path, new vm.Script(outputText, { filename: path }))
  }
  return compiled.get(path)
}

function element(tag, text = '') {
  return { tag, text, children: [], props: {}, parent: null }
}

function detach(node) {
  if (!node.parent) return
  const children = node.parent.children
  children.splice(children.indexOf(node), 1)
  node.parent = null
}

const renderer = vue.createRenderer({
  createElement: tag => element(tag),
  createText: text => element('#text', text),
  createComment: () => element('#comment'),
  setText: (node, text) => { node.text = text },
  setElementText: (node, text) => { node.children = []; node.text = text },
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

const textOf = node => [node.text, ...node.children.map(textOf)].join('').trim()
const find = (node, predicate) => predicate(node) ? node : node.children.map(child => find(child, predicate)).find(Boolean)
const button = (label, click) => h('button', { onClick: click }, label)
const container = (_props, { slots }) => h('div', [slots.header?.(), slots.default?.()])
const hidden = () => null
const withProps = (props, render) => Object.assign(render, { props })

function fixture(t, { rows = [], audits = {} } = {}) {
  const requests = []
  const confirmation = ref(null)
  const modules = new Map()
  const ui = {
    NButton: withProps(['attrType'], ({ attrType }, { slots }) => h('button', { type: attrType }, slots.default?.())),
    NInput: withProps(['inputProps', 'value'], ({ inputProps, value }, { attrs }) => h('input', {
      ...inputProps,
      value,
      onInput: event => {
        for (const update of [attrs['onUpdate:value']].flat()) update?.(event.target.value)
      },
    })),
    NDataTable: withProps(['columns', 'data', 'checkedRowKeys'], ({ columns, data, checkedRowKeys }, { attrs }) =>
      h('div', data.map(row => h('section', { id: `announcement-${row.id}`, key: row.id }, [
        ...columns.filter(column => ['title', 'actions'].includes(column.key)).map(column => column.render(row)),
        button(`选择公告 #${row.id}`, () => attrs['onUpdate:checkedRowKeys']([...checkedRowKeys, row.id])),
      ]))),
    ),
    NDropdown: {
      setup(props, { slots, emit }) {
        const open = ref(false)
        return () => h('div', [
          h('div', { onClick: () => { open.value = props.trigger === 'click' } }, slots.default?.()),
          open.value && props.options.map(option => button(option.label, () => {
            open.value = false
            emit('select', option.key)
          })),
        ])
      },
      props: ['options', 'trigger'],
      emits: ['select'],
    },
    NModal: ({ show, title, 'onUpdate:show': close }, { slots }) => show
      ? h('section', { id: 'modal' }, [h('h2', title), slots.default?.(), button('关闭', () => close(false))])
      : null,
    NText: (attrs, { slots }) => h('span', attrs, slots.default?.()),
    NEmpty: ({ description }) => h('div', description),
    NCollapse: hidden,
    NCollapseItem: hidden,
    NCode: hidden,
    NDrawer: hidden,
    NDrawerContent: hidden,
    NDatePicker: hidden,
    NDivider: hidden,
    NForm: hidden,
    NFormItem: hidden,
    NInputNumber: hidden,
    NSwitch: hidden,
    NTag: container,
    NAlert: container,
    NCard: container,
    NFormItemGi: container,
    NGrid: container,
    NGridItem: container,
    NSpace: container,
    NSpin: container,
    NStatistic: hidden,
    NSelect: hidden,
    NPagination: withProps(['page', 'pageCount'], ({ page, pageCount }, { attrs }) => h('div', [
      ...Array.from({ length: pageCount }, (_, index) => button(`审计页 ${index + 1}`, () => attrs['onUpdate:page'](index + 1))),
    ])),
  }
  const naive = {
    ...ui,
    useMessage: () => ({ success() {}, error() {}, info() {} }),
    useDialog: () => ({ error: options => { confirmation.value = options } }),
  }
  const http = {
    async get(path, query) {
      requests.push({ method: 'GET', path, query: { ...query } })
      if (path === '/announcements') return { items: rows, page: 0, total_pages: 1, total_elements: rows.length }
      const match = /^\/announcements\/(\d+)\/audit-logs$/.exec(path)
      if (!match) throw new Error(`Unexpected GET ${path}`)
      if (!(match[1] in audits)) throw new Error('公告不存在')
      const page = Number(query.page ?? 0)
      const size = Number(query.size ?? 25)
      const items = audits[match[1]]
      return {
        items: items.slice(page * size, (page + 1) * size),
        page,
        size,
        total_elements: items.length,
        total_pages: Math.max(1, Math.ceil(items.length / size)),
      }
    },
    async delete(path, params) {
      requests.push({ method: 'DELETE', path })
      const ids = path.endsWith('/batch') ? params.ids : [Number(path.split('/').at(-1))]
      rows = rows.filter(row => !ids.includes(row.id))
      return path.endsWith('/batch') ? { ids, deleted: ids.length } : { id: ids[0], status: 'DELETED' }
    },
  }
  function load(path) {
    if (modules.has(path)) return modules.get(path)
    const exports = {}
    loadSource(path).runInNewContext({
      exports,
      useRuntimeConfig: () => ({ public: { announcementTimeZone: 'UTC' } }),
      useHttp: () => http,
      definePageMeta() {},
      useDeleteConfirmation: () => load('composables/useDeleteConfirmation.ts').useDeleteConfirmation(),
      require(name) {
        if (name === 'vue') return vue
        if (name === 'naive-ui') return naive
        if (name === '@lucide/vue') return { Megaphone: hidden, Plus: hidden, RefreshCw: hidden, Trash2: hidden }
        if (name.startsWith('~/')) return load(name.slice(2) + (name.endsWith('.vue') ? '' : '.ts'))
        throw new Error(`Unexpected import ${name}`)
      },
    })
    modules.set(path, exports)
    return exports
  }
  const host = element('root')
  const page = load('pages/announcements/index.vue').default
  const app = renderer.createApp({
    render: () => h('main', [
      h(page),
      confirmation.value && button(`确认${confirmation.value.positiveText}`, async () => {
        await confirmation.value.onPositiveClick()
        confirmation.value = null
      }),
    ]),
  })
  for (const [name, component] of Object.entries(ui)) app.component(name, component)
  app.mount(host)
  t.after(() => app.unmount())
  const lookup = id => find(host, node => node.props.id === id)
  const settle = () => new Promise(resolve => setImmediate(resolve))
  return {
    requests,
    lookup,
    settle,
    async click(label, within = host) {
      const target = find(within, node => node.tag === 'button' && textOf(node) === label)
      assert.ok(target, `Missing button: ${label}`)
      const event = { preventDefault() {}, stopPropagation() {} }
      if (target.props.type === 'submit') {
        target.parent.parent.props.onSubmit(event)
      } else if (target.props.onClick) {
        target.props.onClick(event)
      } else {
        target.parent.props.onClick(event)
      }
      await settle()
    },
    async enterId(value) {
      lookup('announcement-audit-id').props.onInput({ target: { value } })
      await settle()
    },
  }
}

const row = id => ({ id, title: `测试公告 ${id}`, summary: '公告摘要', status: 'DRAFT' })
const log = ({ id, announcementId, action = 'UPDATED', before, after }) => ({
  id,
  announcement_id: announcementId,
  action,
  operator_id: 12,
  before_snapshot: JSON.stringify(before),
  after_snapshot: JSON.stringify(after),
  created_at: '2026-11-29T09:30:00',
})
const auditPath = id => `/announcements/${id}/audit-logs`
const auditRequests = requests => requests.filter(request => request.path.endsWith('/audit-logs'))
const deleted = id => log({ id, announcementId: id, action: 'DELETED', before: { title: `测试公告 ${id}` }, after: { title: `测试公告 ${id}` } })

test('管理员可通过公告 ID 查询已删除公告，并看到输入约束和找不到公告的反馈', async t => {
  const ui = fixture(t, { audits: { 42: [deleted(42)] } })
  await ui.settle()
  assert.match(textOf(ui.lookup('announcement-audit-id-hint')), /数字.*1 至 9007199254740991/)
  for (const invalid of ['', '0', '1.5', '1e2', '9007199254740992']) {
    await ui.enterId(invalid)
    await ui.click('查询审计')
    assert.match(textOf(ui.lookup('announcement-audit-id-error')), /数字.*1 至 9007199254740991/)
  }
  assert.deepEqual(auditRequests(ui.requests), [])

  await ui.enterId('42')
  await ui.click('查询审计')
  assert.deepEqual(auditRequests(ui.requests), [{ method: 'GET', path: auditPath(42), query: { page: 0, size: 25 } }])
  assert.match(textOf(ui.lookup('modal')), /公告 #42 的审计记录.*删除公告.*管理员 #12.*2026-11-29 09:30:00/)
  assert.doesNotMatch(textOf(ui.lookup('modal')), /归档公告/)
  assert.equal(ui.lookup('announcement-audit-id-error'), undefined)

  await ui.click('关闭')
  await ui.enterId('100')
  await ui.click('查询审计')
  assert.match(textOf(ui.lookup('modal')), /公告 #100 的审计记录.*公告不存在/)
})

test('审计弹窗按页读取记录并可回到最新页', async t => {
  const audits = Array.from({ length: 51 }, (_, index) => log({
    id: index + 1,
    announcementId: 7,
    before: { title: `旧标题 ${index + 1}` },
    after: { title: `新标题 ${index + 1}` },
  }))
  const ui = fixture(t, { rows: [row(7)], audits: { 7: audits } })
  await ui.settle()

  await ui.click('审计', ui.lookup('announcement-7'))
  assert.match(textOf(ui.lookup('modal')), /新标题 1/)
  await ui.click('审计页 2', ui.lookup('modal'))
  assert.deepEqual(auditRequests(ui.requests).at(-1), {
    method: 'GET', path: auditPath(7), query: { page: 1, size: 25 },
  })
  assert.match(textOf(ui.lookup('modal')), /新标题 26/)
  await ui.click('最新页', ui.lookup('modal'))
  assert.deepEqual(auditRequests(ui.requests).at(-1), {
    method: 'GET', path: auditPath(7), query: { page: 0, size: 25 },
  })
  assert.match(textOf(ui.lookup('modal')), /新标题 1/)
})

test('确认单删或批删后，管理员可从页面直接打开相应公告的删除审计', async t => {
  const ui = fixture(t, {
    rows: [row(11), row(12), row(13)],
    audits: { 11: [deleted(11)], 12: [deleted(12)], 13: [deleted(13)] },
  })
  await ui.settle()
  await ui.click('删除', ui.lookup('announcement-11'))
  await ui.click('确认删除')
  assert.equal(ui.lookup('announcement-11'), undefined)
  await ui.click('查看已删除公告 #11 的审计')
  assert.match(textOf(ui.lookup('modal')), /公告 #11 的审计记录.*删除公告/)
  await ui.click('关闭')

  await ui.click('选择公告 #12')
  await ui.click('选择公告 #13')
  await ui.click('批量删除')
  await ui.click('确认批量删除')
  assert.equal(ui.lookup('announcement-12'), undefined)
  assert.equal(ui.lookup('announcement-13'), undefined)
  for (const id of [12, 13]) {
    await ui.click('查看本批删除审计')
    await ui.click(`公告 #${id}`)
    assert.match(textOf(ui.lookup('modal')), new RegExp(`公告 #${id} 的审计记录.*删除公告`))
    await ui.click('关闭')
  }
  assert.deepEqual(auditRequests(ui.requests).map(request => request.path), [11, 12, 13].map(auditPath))
})

test('从公告行打开审计时，等长正文修改和旧快照变更都有对应的文字说明', async t => {
  const original = { title: '旧标题', content_length: 8 }
  const beforeHash = 'a'.repeat(64)
  const afterHash = 'b'.repeat(64)
  const ui = fixture(t, {
    rows: [row(7), row(8), row(9)],
    audits: {
      7: [log({ id: 1, announcementId: 7, before: { ...original, content_sha256: beforeHash }, after: { ...original, content_sha256: afterHash } })],
      8: [log({ id: 2, announcementId: 8, before: original, after: { ...original, title: '新标题', content_sha256: afterHash } })],
      9: [log({ id: 3, announcementId: 9, before: original, after: { ...original, content_length: 9 } })],
    },
  })
  await ui.settle()
  await ui.click('审计', ui.lookup('announcement-7'))
  assert.match(textOf(ui.lookup('modal')), /正文已修改/)
  assert.doesNotMatch(textOf(ui.lookup('modal')), /该操作未改变快照中记录的公告字段/)
  assert.doesNotMatch(textOf(ui.lookup('modal')), new RegExp(`${beforeHash}|${afterHash}`))
  await ui.click('关闭')
  await ui.click('审计', ui.lookup('announcement-8'))
  assert.match(textOf(ui.lookup('modal')), /变更前旧标题.*变更后新标题/)
  assert.doesNotMatch(textOf(ui.lookup('modal')), /正文已修改/)
  await ui.click('关闭')
  await ui.click('审计', ui.lookup('announcement-9'))
  assert.match(textOf(ui.lookup('modal')), /正文已修改.*变更前8 个字符.*变更后9 个字符/)
})
