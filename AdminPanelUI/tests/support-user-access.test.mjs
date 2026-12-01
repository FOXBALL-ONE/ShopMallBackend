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
const defaultAccount = { id: 21, username: 'staff-21', role: 'CUSTOMER', status: 'ACTIVE', enabled: true,
  auth_version: 0, active_ticket_count: 0, last_support_role_change: null }
const plain = value => JSON.parse(JSON.stringify(value))

function fixture({ account = defaultAccount, write }) {
  const calls = []
  const notices = []
  const scope = vue.effectScope()
  let stored = { ...account }
  const store = updates => { stored = { ...stored, ...updates } }
  const session = vue.ref(admin)
  const http = {
    user: session,
    async get(path, query, options) {
      calls.push({ path, query, options })
      if (path === '/users') {
        const list = query.role && stored.role !== query.role ? [] : [{ ...stored }]
        return { list, pagination: { total_pages: 1, total_items: list.length } }
      }
      assert.equal(path, '/users/21')
      return { ...stored }
    },
    put(path, payload, options) {
      calls.push({ path, payload, options })
      return write({ path, payload, store })
    },
  }
  function load(path, expose = '') {
    const file = readFileSync(new URL(path, root), 'utf8')
    const source = path.endsWith('.vue') ? file.match(/<script setup lang="ts">([\s\S]*?)<\/script>/)[1] : file
    const code = ts.transpileModule(`${source}\n${expose ? `exports.exposed = { ${expose} };` : ''}`, {
      compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
    }).outputText
    const exports = {}
    vm.runInNewContext(code, {
      exports, Intl,
      definePageMeta() {},
      useRuntimeConfig: () => ({ public: {} }),
      useHttp: () => http,
      useUserApi: () => userApi,
      useProductApi: () => ({}),
      useDeleteConfirmation: () => ({}),
      require: name => {
        if (name === 'vue') return { ...vue, onMounted() {} }
        if (name === 'naive-ui') return { useMessage: () => ({
          success: text => notices.push(text), warning: text => notices.push(text), error: text => notices.push(text),
        }) }
        if (name === '@lucide/vue') return {}
        throw new Error(`Unexpected import ${name}`)
      },
    }, { filename: path })
    return exports
  }
  const userApi = load('composables/useUserApi.ts').useUserApi()
  const ui = scope.run(() => load('pages/users/index.vue',
    'openCreate, openEdit, startSupportAction, submitSupportAction, supportActions, supportAction, supportReason, supportReasonError, supportNotice, supportRefreshing, supportNeedsRefresh, editingUser, form, formRules, filters, searchUsers, users, supportProfile').exposed)
  return { ui, calls, notices, store, close: () => scope.stop() }
}

test('the create drawer displays the initial password length below the input before validation', t => {
  const { ui, close } = fixture({})
  t.after(close)
  ui.openCreate()
  const length = ui.formRules.value.password.find(rule => rule.min !== undefined)
  const source = readFileSync(new URL('pages/users/index.vue', root), 'utf8')
  const field = source.match(/<NFormItemGi\b[^>]*path="password"[^>]*>([\s\S]*?)<\/NFormItemGi>/)?.[1]
  assert.ok(field)
  assert.match(field, /aria-describedby': 'initial-password-hint'/)
  assert.ok(field.indexOf('v-model:value="form.password"') < field.indexOf('<small'))
  const hint = field.match(/<small id="initial-password-hint" class="field-hint">([^<]+)<\/small>/)?.[1]
  assert.equal(hint, `密码长度为 ${length.min} 到 ${length.max} 个字符。`)
  assert.deepEqual([length.min, length.max], [8, 72])
})

test('username validation permits an unchanged legacy name and rejects new names with an at sign', async t => {
  const account = { ...defaultAccount, username: 'customer@legacy' }
  const { ui, close } = fixture({ account })
  t.after(close)
  const validateUsername = value => ui.formRules.value.username.at(-1).validator({}, value)

  ui.openCreate()
  assert.equal(validateUsername(account.username), false)
  assert.equal(validateUsername('customer'), true)
  await ui.openEdit(account)
  assert.equal(validateUsername(account.username), true)
  assert.equal(validateUsername('renamed@legacy'), false)
  assert.equal(validateUsername('renamed'), true)
})

test('role grant validates optional reason, reconciles a conflict, refreshes the row and displays persisted audit', async t => {
  let writes = 0
  const audit = { actor_id: admin.id, previous_role: 'CUSTOMER', role: 'SUPPORT', changed_at: '2026-11-27T10:15:00',
    reason: '客服轮岗', released_ticket_count: 0 }
  const { ui, calls, notices, close } = fixture({ write: async ({ payload, store }) => {
    if (++writes === 1) {
      store({ auth_version: 3 })
      throw { statusCode: 409, data: { data: { error: 'AUTH_VERSION_CONFLICT' } } }
    }
    store({ role: 'SUPPORT', auth_version: 4, last_support_role_change: audit })
    return { user_id: 21, role: 'SUPPORT', enabled: true, status: 'ACTIVE', auth_version: 4,
      changed_at: audit.changed_at, released_ticket_count: 0 }
  } })
  t.after(close)
  await ui.openEdit(defaultAccount)
  ui.startSupportAction('grant')
  ui.supportReason.value = '字'.repeat(201)
  assert.match(ui.supportReasonError.value, /最多 200 个字符/)
  await ui.submitSupportAction()
  assert.equal(writes, 0)

  ui.supportReason.value = '  客服轮岗  '
  const submitting = ui.submitSupportAction()
  await ui.submitSupportAction()
  await submitting
  assert.equal(writes, 1)
  assert.equal(ui.editingUser.value.auth_version, 3)
  assert.match(ui.supportNotice.value, /再次确认/)
  assert.equal(ui.supportReason.value, '  客服轮岗  ')
  assert.equal(ui.supportNeedsRefresh.value, false)
  await ui.submitSupportAction()
  const requests = calls.filter(call => call.payload)
  assert.deepEqual(requests.map(call => [call.path, plain(call.payload), call.options.payloadMode,
    call.options.retry, call.options.expectedAdminUserId]), [
    ['/users/21/support-role', { enabled: true, expected_auth_version: 0, reason: '客服轮岗' }, 'query', 0, admin.id],
    ['/users/21/support-role', { enabled: true, expected_auth_version: 3, reason: '客服轮岗' }, 'query', 0, admin.id],
  ])
  assert.equal(ui.supportAction.value, null)
  assert.equal(ui.form.role, 'SUPPORT')
  assert.equal(ui.supportProfile.value, true)
  assert.equal(ui.users.value[0].role, 'SUPPORT')
  assert.deepEqual(plain(ui.editingUser.value.last_support_role_change), audit)
  assert.match(notices.at(-1), /实际收回 0 张/)
  ui.filters.role = 'SUPPORT'
  await ui.searchUsers()
  assert.equal(calls.at(-1).query.role, 'SUPPORT')
})

test('support availability preserves role, sends only availability fields and updates the next allowed action', async t => {
  const account = { ...defaultAccount, role: 'SUPPORT', active_ticket_count: 4 }
  const { ui, calls, notices, close } = fixture({ account, write: async ({ payload, store }) => {
    const accountUpdate = { role: 'SUPPORT', status: payload.enabled ? 'ACTIVE' : 'INACTIVE',
      enabled: payload.enabled, auth_version: payload.expected_auth_version + 1, active_ticket_count: 0 }
    store(accountUpdate)
    return { user_id: 21, ...accountUpdate, changed_at: '2026-11-27T10:15:00',
      released_ticket_count: payload.enabled ? 0 : 3 }
  } })
  t.after(close)
  await ui.openEdit(account)
  assert.deepEqual(plain(ui.supportActions.value), ['revoke', 'disable'])
  ui.startSupportAction('disable')
  await ui.submitSupportAction()
  assert.deepEqual(plain(ui.supportActions.value), ['revoke', 'restore'])
  assert.match(notices.at(-1), /实际收回 3 张/)
  ui.startSupportAction('restore')
  await ui.submitSupportAction()
  assert.deepEqual(plain(ui.supportActions.value), ['revoke', 'disable'])
  assert.deepEqual(calls.filter(call => call.payload).map(call => [call.path, plain(call.payload)]), [
    ['/users/21/support-availability', { enabled: false, expected_auth_version: 0 }],
    ['/users/21/support-availability', { enabled: true, expected_auth_version: 1 }],
  ])
})

test('environment authorization and ambiguous responses gate confirmation until latest details are read', async t => {
  let writes = 0
  const { ui, store, close } = fixture({ write: async ({ store }) => {
    writes++
    if (writes === 1) {
      throw { statusCode: 409, data: { data: { error: 'SUPPORT_ROLE_SOURCE_DISABLED' } } }
    }
    store({ role: 'SUPPORT', auth_version: 5 })
    throw { statusCode: 504 }
  } })
  t.after(close)
  await ui.openEdit(defaultAccount)
  ui.startSupportAction('grant')
  await ui.submitSupportAction()
  assert.deepEqual(plain(ui.supportActions.value), [])
  assert.match(ui.supportNotice.value, /通过配置管理/)
  await ui.submitSupportAction()
  assert.equal(writes, 1)

  store({ auth_version: null })
  await ui.openEdit(defaultAccount)
  assert.deepEqual(plain(ui.supportActions.value), [])
  store({ auth_version: 4 })
  await ui.openEdit(defaultAccount)
  ui.startSupportAction('grant')
  await ui.submitSupportAction()
  assert.match(ui.supportNotice.value, /核对最新授权状态/)
  assert.equal(ui.editingUser.value.role, 'SUPPORT')
  assert.equal(ui.supportRefreshing.value, false)
  await ui.submitSupportAction()
  assert.equal(writes, 2)
})

test('revoking a disabled support account preserves its disabled state, shows released tickets and removes the filtered row', async t => {
  const account = { ...defaultAccount, role: 'SUPPORT', status: 'INACTIVE', enabled: false, active_ticket_count: 7 }
  const audit = { actor_id: admin.id, previous_role: 'SUPPORT', role: 'CUSTOMER', changed_at: '2026-11-27T10:15:00',
    reason: null, released_ticket_count: 2 }
  const { ui, calls, notices, close } = fixture({ account, write: async ({ store }) => {
    const result = { user_id: 21, role: 'CUSTOMER', status: 'INACTIVE', enabled: false, auth_version: 1,
      changed_at: audit.changed_at, released_ticket_count: audit.released_ticket_count }
    store({ ...result, active_ticket_count: 0, last_support_role_change: audit })
    return result
  } })
  t.after(close)
  ui.filters.role = 'SUPPORT'
  await ui.searchUsers()
  assert.equal(ui.users.value.length, 1)
  await ui.openEdit(account)
  assert.equal(ui.editingUser.value.active_ticket_count, 7)
  ui.startSupportAction('revoke')
  ui.supportReason.value = '   '
  await ui.submitSupportAction()
  const request = calls.find(call => call.payload)
  assert.equal(request.path, '/users/21/support-role')
  assert.deepEqual(plain(request.payload), { enabled: false, expected_auth_version: 0 })
  assert.equal(ui.users.value.length, 0)
  assert.equal(ui.form.role, 'CUSTOMER')
  assert.equal(ui.form.status, 'INACTIVE')
  assert.equal(ui.form.enabled, false)
  assert.deepEqual(plain(ui.editingUser.value.last_support_role_change), audit)
  assert.match(notices.at(-1), /实际收回 2 张/)
})
