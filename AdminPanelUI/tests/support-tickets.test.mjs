import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import test from 'node:test'
import vm from 'node:vm'

const require = createRequire(import.meta.url)
const ts = require('typescript')
const vue = require('vue')
const root = new URL('../app/', import.meta.url)
const admin = { id: 11, role: 'ADMIN' }
const support = { id: 21, role: 'SUPPORT' }
const plain = value => JSON.parse(JSON.stringify(value))
const failure = (statusCode, statusMessage) => Object.assign(new Error(statusMessage), { statusCode, statusMessage })

function deferred() {
  let resolve, reject
  const promise = new Promise((yes, no) => { resolve = yes; reject = no })
  return { promise, resolve, reject }
}

async function settle() {
  await new Promise(resolve => setImmediate(resolve))
  await vue.nextTick()
}

function fixture(t, { user = admin, http = {}, query = {}, retrySeconds, clock = Date } = {}) {
  const actor = vue.ref(user)
  const route = vue.reactive({ query })
  const notifications = []
  const dialogs = []
  const downloads = []
  const revoked = []
  const scope = vue.effectScope()
  const modules = new Map()
  const globals = {
    useRuntimeConfig: () => ({ public: { supportTicketIdempotencyTtlSeconds: retrySeconds } }),
    useHttp: () => ({ user: actor, ...http }),
    useRoute: () => route,
    useRouter: () => ({ replace: location => { route.query = location.query } }),
    definePageMeta: () => {},
    document: { body: { append() {} }, createElement: () => ({
      remove() {},
      click() { downloads.push({ url: this.href, name: this.download }) },
    }) },
    URL: { createObjectURL: blob => `blob:${blob.size}`, revokeObjectURL: url => revoked.push(url) },
    setTimeout: callback => callback(),
    Date: clock,
    FormData, File, crypto: globalThis.crypto,
  }
  function load(path, expose = '') {
    if (modules.has(path)) return modules.get(path)
    let source = readFileSync(new URL(path, root), 'utf8')
    if (path.endsWith('.vue')) source = source.match(/<script setup lang="ts">([\s\S]*?)<\/script>/)[1]
    const code = ts.transpileModule(`${source}\n${expose ? `exports.exposed = { ${expose} };` : ''}`, {
      compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
    }).outputText
    const exports = {}
    vm.runInNewContext(code, {
      ...globals,
      exports,
      require: name => {
        if (name === 'vue') return { ...vue, onMounted: callback => callback() }
        if (name === 'naive-ui') {
          return {
            useMessage: () => Object.fromEntries(['error', 'warning', 'success', 'info'].map(level =>
              [level, text => notifications.push({ level, text })])),
            useDialog: () => ({ warning: dialog => dialogs.push(dialog) }),
          }
        }
        if (name.startsWith('~/')) return load(`${name.slice(2)}.ts`)
        throw new Error(`Unexpected import: ${name}`)
      },
    }, { filename: path })
    if (path === 'composables/useSupportTicketApi.ts') globals.useSupportTicketApi = exports.useSupportTicketApi
    modules.set(path, exports)
    return exports
  }
  function page() {
    return scope.run(() => {
      load('composables/useSupportTicketApi.ts')
      return load('pages/support-tickets/index.vue',
        'filters, searchTickets, resetFilters, changePage, changeSupportQueue, statusOptions, tickets, pagination, loading, openDetail, detailOpen, selectedTicketId, changeDetailOpen').exposed
    })
  }
  function drawer() {
    const ticketId = vue.ref(1)
    const open = vue.ref(true)
    const updates = []
    const state = scope.run(() => load('composables/useSupportTicketDetail.ts')
      .useSupportTicketDetail(ticketId, open, () => updates.push(true)))
    return { ...state, ticketId, open, updates }
  }
  t.after(() => scope.stop())
  return { page, drawer, actor, route, notifications, dialogs, downloads, revoked }
}

const row = id => ({ id })
const list = (id, count = 1) => ({ list: [row(id)], pagination: { count } })
const reply = (id, attachments = []) => ({ id, attachments })
const detail = (id, { version = 0, messages = [], hasOlder = false, handler = null, status = 'OPEN', priority = 'MEDIUM' } = {}) => ({
  id, version, status, priority, handled_by: handler, messages,
  message_pagination: { has_more: hasOlder, total: messages.length },
})
const upload = file => ({ id: file.name, name: file.name, status: 'pending', file })
const validFile = () => new File(['text'], 'test.txt', { type: 'text/plain' })

test('the queue route and assignment use the HTTP contract, and late pages or old-session errors cannot replace current rows', async t => {
  const requests = []
  const { page, actor, notifications } = fixture(t, { user: support, query: { active_only: '1' }, http: {
    get: (path, query, options) => {
      const pending = deferred()
      requests.push({ path, query: { ...query }, options, ...pending })
      return pending.promise
    },
  } })
  const ui = page()
  assert.equal(requests[0].path, '/support-tickets')
  assert.deepEqual(plain(requests[0].query), { page: 1, size: 25, assignment: 'CLAIMABLE' })
  assert.equal(requests[0].options.expectedAdminUserId, support.id)
  assert.ok(ui.statusOptions.value.some(option => option.value === 'RESOLVED'))

  ui.changeSupportQueue('MINE')
  assert.equal(requests[1].query.assignment, 'MINE')
  assert.ok(ui.statusOptions.value.some(option => option.value === 'CLOSED'))
  requests[1].resolve(list(2, 8))
  await settle()
  requests[0].resolve(list(1, 99))
  await settle()
  assert.equal(ui.tickets.value[0].id, 2)
  assert.equal(ui.pagination.pageCount, 8)

  const oldPage = ui.changePage(8)
  ui.changeSupportQueue('CLAIMABLE')
  assert.equal(requests[3].query.active_only, undefined)
  requests[2].resolve(list(8, 2))
  await oldPage
  assert.equal(requests.length, 4)
  assert.equal(ui.loading.value, true)
  requests[3].resolve(list(3))
  await settle()
  ui.openDetail(3)
  const oldSession = ui.searchTickets()
  actor.value = admin
  assert.equal(ui.detailOpen.value, false)
  assert.equal(ui.tickets.value.length, 0)
  assert.equal(requests[5].options.expectedAdminUserId, admin.id)
  assert.equal(requests[5].query.assignment, undefined)
  assert.equal(requests[5].query.active_only, true)
  requests[5].resolve(list(4))
  requests[4].reject(failure(403, 'old session'))
  await oldSession
  assert.equal(ui.tickets.value[0].id, 4)
  assert.equal(notifications.length, 0)
})

test('historical reads use actual message IDs as anchors and preserve the latest write baseline', async t => {
  const requests = []
  const { drawer } = fixture(t, { http: { get: (path, query, options) => {
    if (path.endsWith('/assignees')) return Promise.resolve({ list: [] })
    const pending = deferred()
    requests.push({ path, query, options, ...pending })
    return pending.promise
  } } })
  const ui = drawer()
  ui.ticketId.value = 2
  requests[1].resolve(detail(2, { version: 5, messages: [reply(70), reply(12)], hasOlder: true }))
  requests[0].resolve(detail(1))
  await settle()
  assert.equal(ui.detail.value.id, 2)
  ui.managementPriority.value = 'HIGH'
  const history = ui.loadOlder()
  assert.deepEqual(plain(requests[2].query), { message_size: 50, before_message_id: 70 })
  requests[2].resolve(detail(2, { version: 99, messages: [reply(6), reply(85)], hasOlder: true }))
  await history
  assert.deepEqual(Array.from(ui.messages.value, item => item.id), [6, 85, 70, 12])
  assert.equal(ui.detail.value.version, 5)
  assert.equal(ui.managementPriority.value, 'HIGH')

  const outdatedHistory = ui.loadOlder()
  assert.equal(requests[3].query.before_message_id, 6)
  const refresh = ui.refreshDetail()
  requests[4].resolve(detail(2, { version: 6, messages: [reply(12), reply(130)], hasOlder: true }))
  await refresh
  requests[3].resolve(detail(2, { messages: [reply(4)] }))
  await outdatedHistory
  assert.deepEqual(Array.from(ui.messages.value, item => item.id), [6, 85, 70, 12, 130])
  assert.equal(ui.historyLoading.value, false)
})

test('a 409 refreshes the baseline, keeps both drafts, and requires confirmation before resubmitting changed settings', async t => {
  const saves = []
  let server = detail(1)
  const { drawer } = fixture(t, { http: {
    get: async path => path.endsWith('/assignees') ? { list: [] } : server,
    put: async (path, payload, options) => {
      saves.push({ path, payload, options })
      if (saves.length === 1) {
        server = detail(1, { version: 1, status: 'IN_PROGRESS', priority: 'LOW' })
        throw failure(409, '数据已被其他操作更新，请刷新后重试')
      }
      server = detail(1, { version: 2, status: 'RESOLVED', priority: 'LOW' })
    },
  } })
  const ui = drawer()
  await settle()
  ui.managementStatus.value = 'RESOLVED'
  ui.draft.value.content = '保留这份回复'
  await ui.saveManagement()
  assert.equal(ui.detail.value.version, 1)
  assert.equal(ui.detail.value.status, 'IN_PROGRESS')
  assert.equal(ui.managementStatus.value, 'RESOLVED')
  assert.equal(ui.managementPriority.value, 'LOW')
  assert.equal(ui.draft.value.content, '保留这份回复')
  assert.match(ui.conflict.value.reason, /刷新/)
  await ui.saveManagement()
  assert.equal(saves.length, 1)
  ui.confirmConflict()
  await ui.saveManagement()
  assert.deepEqual(saves.map(save => plain(save.payload)), [
    { status: 'RESOLVED', version: 0 }, { status: 'RESOLVED', version: 1 },
  ])
  assert.equal(saves[1].options.payloadMode, 'query')
  assert.equal(saves[1].options.expectedAdminUserId, admin.id)
  assert.notEqual(saves[0].options.headers['Idempotency-Key'], saves[1].options.headers['Idempotency-Key'])
  assert.equal(ui.draft.value.status, undefined)
  assert.equal(ui.draft.value.content, '保留这份回复')
})

test('an ambiguous save keeps its original version and key, and a delayed close confirmation cannot write another ticket', async t => {
  const saves = []
  let version = 0
  const { drawer, dialogs } = fixture(t, { http: {
    get: async path => path.endsWith('/assignees') ? { list: [] } : detail(Number(path.split('/').at(-1)), {
      version,
      status: version ? 'IN_PROGRESS' : 'OPEN',
    }),
    put: async (path, payload, options) => {
      saves.push({ path, payload, key: options.headers['Idempotency-Key'] })
      if (saves.length === 1) throw failure(500, 'response lost')
    },
  } })
  const ui = drawer()
  await settle()
  ui.managementStatus.value = 'IN_PROGRESS'
  ui.managementPriority.value = 'HIGH'
  // Someone else already applied one part of the draft before this submission.
  version = 1
  await ui.refreshDetail()
  await ui.saveManagement()
  assert.equal(saves[0].payload.status, undefined)
  version = 2
  await ui.refreshDetail()
  assert.equal(ui.detail.value.version, 2)
  await ui.saveManagement()
  assert.equal(saves[0].key, saves[1].key)
  assert.equal(saves[1].payload.version, 1)

  ui.managementStatus.value = 'CLOSED'
  await ui.saveManagement()
  ui.ticketId.value = 2
  await settle()
  await dialogs[0].onPositiveClick()
  assert.equal(saves.length, 2)
  ui.ticketId.value = 1
  await settle()
  assert.equal(ui.managementStatus.value, 'CLOSED')
})

test('reply retries keep body, files, key and actor; completed and old-session writes leave other drafts alone', async t => {
  const writes = []
  const { drawer, actor } = fixture(t, { http: {
    get: async path => path.endsWith('/assignees') ? { list: [] } : detail(Number(path.split('/').at(-1))),
    post: (path, form, options) => {
      const pending = deferred()
      writes.push({ path, form, options, ...pending })
      return pending.promise
    },
  } })
  const ui = drawer()
  await settle()
  ui.draft.value.content = ' 发给客户 '
  ui.updateReplyFiles([upload(validFile())])
  ui.updateReplyFiles([...ui.draft.value.uploads, upload(new File(['bad'], 'test.pdf', { type: 'text/plain' }))])
  assert.match(ui.draft.value.uploadError, /application\/pdf/)
  assert.equal(ui.draft.value.uploads.length, 1)
  const first = ui.sendReply()
  writes[0].reject(failure(500, 'response lost'))
  await first
  assert.equal(ui.draft.value.uploads.length, 1)
  assert.equal(ui.draft.value.content, ' 发给客户 ')
  const retry = ui.sendReply()
  assert.equal(writes[1].options.headers['Idempotency-Key'], writes[0].options.headers['Idempotency-Key'])
  assert.equal(writes[1].options.expectedAdminUserId, admin.id)
  assert.equal(writes[1].form.get('content'), '发给客户')
  assert.equal(writes[1].form.get('files').name, 'test.txt')
  ui.ticketId.value = 2
  await settle()
  ui.draft.value.content = '另一张工单'
  writes[1].resolve({})
  await retry
  assert.equal(ui.detail.value.id, 2)
  assert.equal(ui.draft.value.content, '另一张工单')
  ui.ticketId.value = 1
  await settle()
  assert.equal(ui.draft.value.content, '')
  ui.draft.value.content = '新回复'
  const stale = ui.sendReply()
  assert.notEqual(writes[2].options.headers['Idempotency-Key'], writes[1].options.headers['Idempotency-Key'])
  actor.value = { ...admin, id: 42 }
  await settle()
  ui.draft.value.content = '新登录人的草稿'
  writes[2].resolve({})
  await stale
  assert.equal(ui.draft.value.content, '新登录人的草稿')
  assert.equal(ui.updates.length, 1)
})

test('SUPPORT must claim before handling, and ADMIN can assign or remove the assignee', async t => {
  const calls = []
  let handler = null
  const { drawer, actor } = fixture(t, { user: support, http: {
    get: async (path, query, options) => {
      calls.push({ path, options })
      return path.endsWith('/assignees') ? { list: [{ id: support.id, username: 'support' }] } : detail(1, { handler })
    },
    put: async (path, payload, options) => {
      calls.push({ path, payload, options })
      handler = payload.assignee_id || null
    },
  } })
  const ui = drawer()
  await settle()
  assert.equal(ui.canClaim.value, true)
  assert.equal(ui.canHandle.value, false)
  ui.managementPriority.value = 'HIGH'
  await ui.saveManagement()
  assert.equal(calls.length, 1)
  await ui.saveAssignment()
  assert.equal(ui.canHandle.value, true)
  assert.equal(ui.canClaim.value, false)
  assert.equal(calls[1].path, '/support-tickets/1/assignment')
  assert.deepEqual(plain(calls[1].payload), { version: 0, assignee_id: support.id })
  assert.equal(calls[1].options.expectedAdminUserId, support.id)
  actor.value = admin
  await settle()
  assert.ok(calls.some(call => call.path.endsWith('/assignees') && call.options.expectedAdminUserId === admin.id))
  ui.managementAssignee.value = 0
  await ui.saveAssignment()
  const unassign = calls.find(call => call.payload?.assignee_id === 0)
  assert.equal(unassign.options.expectedAdminUserId, admin.id)
  assert.equal(ui.detail.value.handled_by, null)
})

test('a write that completes after reopening supersedes the reopened drawer’s older read', async t => {
  const gets = []
  const pending = deferred()
  const { drawer } = fixture(t, { http: {
    get: path => {
      if (path.endsWith('/assignees')) return Promise.resolve({ list: [] })
      const request = deferred()
      gets.push(request)
      return request.promise
    },
    post: () => pending.promise,
  } })
  const ui = drawer()
  gets[0].resolve(detail(1))
  await settle()
  ui.draft.value.content = '收件确认'
  const sent = ui.sendReply()
  ui.open.value = false
  ui.open.value = true
  assert.equal(ui.draft.value.content, '收件确认')
  assert.equal(ui.busy.value, true)
  pending.resolve({})
  await settle()
  assert.equal(gets.length, 3)
  gets[2].resolve(detail(1, { version: 1, messages: [reply(20)] }))
  await sent
  gets[1].resolve(detail(1))
  await settle()
  assert.equal(ui.detail.value.version, 1)
  assert.deepEqual(Array.from(ui.messages.value, item => item.id), [20])
  assert.equal(ui.draft.value.content, '')
})

test('a pending 409 keeps the reply key after confirmation', async t => {
  const keys = []
  const { drawer } = fixture(t, { http: {
    get: async path => {
      if (path.endsWith('/assignees')) return { list: [] }
      return detail(1, { version: keys.length, messages: [reply(2)] })
    },
    post: async (path, payload, options) => {
      keys.push(options.headers['Idempotency-Key'])
      if (keys.length === 1) throw failure(409, '相同工单请求仍在处理中，请稍后重试')
      return {}
    },
  } })
  const ui = drawer()
  await settle()
  ui.draft.value.content = '正文'
  await ui.sendReply()
  assert.ok(ui.conflict.value)
  await ui.sendReply()
  assert.equal(keys.length, 1)
  ui.confirmConflict()
  await ui.sendReply()
  assert.equal(keys[1], keys[0])
  assert.deepEqual(Array.from(ui.messages.value, item => item.id), [2])
})

test('a ticket link restores its drawer and closing it clears the ticket query', async t => {
  const { page, route } = fixture(t, { query: { ticket_id: '27', active_only: '1' }, http: { get: async () => list(27) } })
  const ui = page()
  assert.equal(ui.detailOpen.value, true)
  assert.equal(ui.selectedTicketId.value, 27)
  ui.changeDetailOpen(false)
  await settle()
  assert.equal(route.query.ticket_id, undefined)
  assert.equal(route.query.active_only, '1')
  ui.openDetail(33)
  assert.equal(route.query.ticket_id, '33')
})

test('expired reply retries require a fresh detail and confirmation before generating a new key', async t => {
  let now = 10_000
  const keys = []
  let reads = 0
  const { drawer } = fixture(t, { retrySeconds: 2, clock: { now: () => now }, http: {
    get: async path => {
      if (path.endsWith('/assignees')) return { list: [] }
      reads++
      return detail(1)
    },
    post: async (path, payload, options) => {
      keys.push(options.headers['Idempotency-Key'])
      if (keys.length === 1) throw failure(500, 'response lost')
      return {}
    },
  } })
  const ui = drawer()
  await settle()
  ui.draft.value.content = '保留回复'
  await ui.sendReply()
  now += 2000
  await ui.sendReply()
  await settle()
  assert.equal(reads, 2)
  assert.match(ui.conflict.value.reason, /超过重试时限/)
  assert.equal(ui.draft.value.content, '保留回复')
  assert.equal(keys.length, 1)
  ui.confirmConflict()
  await ui.sendReply()
  assert.equal(keys.length, 2)
  assert.notEqual(keys[0], keys[1])
})

test('downloads use the protected route, clean up the blob and ignore binary results after a ticket switch', async t => {
  const requests = []
  const attachment = { id: 22, file_name: 'proof.txt', download_url: '/legacy-signed-link' }
  const { drawer, downloads, revoked } = fixture(t, { user: support, http: {
    get: async path => detail(Number(path.split('/').at(-1)), { messages: [reply(1, [attachment])] }),
    getBlob: (path, actorId) => {
      const pending = deferred()
      requests.push({ path, actorId, ...pending })
      return pending.promise
    },
  } })
  const ui = drawer()
  await settle()
  const first = ui.openAttachment(attachment)
  await ui.openAttachment(attachment)
  assert.equal(requests.length, 1)
  assert.equal(requests[0].path, '/support-tickets/1/attachments/22/download')
  assert.equal(requests[0].actorId, support.id)
  requests[0].resolve(new Blob(['proof']))
  await first
  assert.deepEqual(downloads, [{ url: 'blob:5', name: 'proof.txt' }])
  assert.deepEqual(revoked, ['blob:5'])

  const stale = ui.openAttachment(attachment)
  ui.ticketId.value = 2
  await settle()
  requests[1].resolve(new Blob(['stale']))
  await stale
  assert.equal(downloads.length, 1)
})

test('a revoked ticket closes and clears its own draft, while a missing attachment leaves readable tickets open', async t => {
  const attachment = { id: 22, file_name: 'proof.txt' }
  let locked = false
  const { drawer, notifications } = fixture(t, { user: support, http: {
    get: async path => {
      const id = Number(path.split('/').at(-1))
      if (id === 1 && locked) throw failure(403, '工单已转派')
      return detail(id, { handler: support.id, messages: [reply(1, [attachment])] })
    },
    getBlob: async () => {
      throw locked ? failure(403, '工单已转派') : failure(404, '附件不存在')
    },
  } })
  const ui = drawer()
  await settle()
  ui.draft.value.content = '原工单回复'
  await ui.openAttachment(attachment)
  assert.equal(ui.open.value, true)
  assert.equal(ui.draft.value.content, '原工单回复')
  assert.match(notifications.at(-1).text, /附件不存在/)
  ui.ticketId.value = 2
  await settle()
  ui.draft.value.content = '另一工单回复'
  ui.ticketId.value = 1
  await settle()
  locked = true
  await ui.openAttachment(attachment)
  assert.equal(ui.open.value, false)
  assert.equal(ui.detail.value, null)
  assert.equal(ui.updates.length, 1)
  ui.ticketId.value = 2
  ui.open.value = true
  await settle()
  assert.equal(ui.draft.value.content, '另一工单回复')
  locked = false
  ui.ticketId.value = 1
  await settle()
  assert.equal(ui.draft.value.content, '')
})
