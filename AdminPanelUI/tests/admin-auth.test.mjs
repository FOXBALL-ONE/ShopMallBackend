import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import test from 'node:test'
import vm from 'node:vm'

const require = createRequire(import.meta.url)
const ts = require('typescript')
const vue = require('vue')
const app = new URL('../app/', import.meta.url)
const authBase = '/api'
const adminBase = '/admin/api'
const supportSessionBase = `${adminBase}/session`

function profile(role, id = 42) {
  return { id, role, username: `user${id}`, first_name: 'A', last_name: 'B', email: 'a@example.com' }
}

function accessToken(role, id = 42, nonce = 'initial') {
  const claims = Buffer.from(JSON.stringify({ sub: String(id), role, typ: 'access', jti: nonce }))
  return `header.${claims.toString('base64url')}.signature`
}

const ok = data => ({ status: 200, data })
const expired = { status: 401, message: 'Access token expired' }

function deferred() {
  let resolve
  let reject
  const promise = new Promise((yes, no) => { resolve = yes; reject = no })
  return { promise, resolve, reject }
}

const compiled = new Map()
function sourceFor(path, expose) {
  const key = `${path}:${expose}`
  if (!compiled.has(key)) {
    const file = readFileSync(new URL(path, app), 'utf8')
    const source = path.endsWith('.vue') ? file.match(/<script setup lang="ts">([\s\S]*?)<\/script>/)[1] : file
    compiled.set(key, ts.transpileModule(
      `${source.replaceAll('import.meta.client', 'true').replaceAll('import.meta.server', 'false')}
      ${expose ? `exports.exposed = { ${expose} };` : ''}`,
      { compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 } },
    ).outputText)
  }
  return compiled.get(key)
}

function createApp(t, { user = null, token = null, path = '/login', loginAuthEnabled = true, handleRequest } = {}) {
  const cookies = { admin_auth_token: vue.ref(token), admin_user_info: vue.ref(user) }
  const route = vue.reactive({ path })
  const navigations = []
  const calls = []
  const mounted = []
  const scope = vue.effectScope()
  t.after(() => scope.stop())
  function navigateTo(destination) {
    navigations.push(destination)
    route.path = destination
    return destination
  }
  const useRuntimeConfig = () => ({ public: { apiBase: authBase, adminApiBase: adminBase, loginAuthEnabled } })
  const mockVue = { ...vue, onMounted: callback => mounted.push(callback), onBeforeUnmount() {} }
  const mockFetch = ({ defaults }) => {
    const run = async (url, options) => {
      const call = {
        url: `${defaults.baseURL}${url}`,
        method: options.method,
        query: options.query ?? options.params,
        credentials: options.credentials ?? defaults.credentials,
        token: options.headers?.get('Authorization'),
        key: options.headers?.get('Idempotency-Key'),
        retry: options.retry,
        body: options.body,
        responseType: options.responseType,
        cache: options.cache,
      }
      calls.push(call)
      assert.ok(handleRequest, `Unexpected request to ${call.url}`)
      return handleRequest(call)
    }
    run.raw = run
    return run
  }
  const load = (relative, expose = '') => {
    const exports = {}
    const context = {
      ...mockVue, exports, Headers, URLSearchParams, atob,
      useHttp: (...args) => httpModule.useHttp(...args),
      useCookie: key => cookies[key],
      useRuntimeConfig,
      useRoute: () => route,
      useRouter: () => ({ replace: navigateTo }),
      createError: error => Object.assign(new Error(error.statusMessage), error),
      defineNuxtRouteMiddleware: callback => callback,
      definePageMeta() {},
      navigateTo,
      window: { matchMedia: () => ({ matches: false, addEventListener() {} }) },
      require: name => {
        if (name === 'vue') return mockVue
        if (name === 'naive-ui') return { createDiscreteApi: () => ({ message: { warning() {}, error() {} } }) }
        if (name === 'ofetch') return { createFetch: mockFetch }
        if (name === '@lucide/vue') return {}
        if (name === '~/composables/useHttp') return httpModule
        throw new Error(`Unexpected import ${name}`)
      },
    }
    scope.run(() => vm.runInNewContext(sourceFor(relative, expose), context))
    return exports.exposed ?? exports
  }

  const httpModule = load('composables/useHttp.ts')
  return {
    cookies, route, navigations, calls, mounted,
    auth: httpModule.useHttp(),
    admin: httpModule.useHttp(adminBase),
    customer: httpModule.useHttp(authBase),
    guard: load('middleware/auth.global.ts').default,
    login: () => load('pages/login.vue', 'handleSubmit, loginRole, model, errorMessage'),
    layout: () => load('layouts/default.vue', 'handleLogout, visibleMenuOptions, canShowPage, isSupport, workspaceReady, sessionError, verifySession'),
  }
}

test('login persists the effective role and id, then opens the role home', async t => {
  for (const [role, destination] of [['SUPPORT', '/support-tickets'], ['ADMIN', '/']]) {
    const token = accessToken(role)
    const { id, ...userInfo } = profile(role)
    const identifier = 'ops+shop@example.invalid'
    const password = 'test &=+ 密码'
    const app = createApp(t, { handleRequest: async ({ url, method, body, query, retry, credentials }) => {
      assert.equal(url, role === 'SUPPORT' ? `${supportSessionBase}/login` : '/api/auth/login')
      assert.equal(method, 'POST')
      assert.equal(query, undefined)
      assert.equal(retry, 0)
      assert.equal(credentials, 'include')
      assert.ok(body instanceof URLSearchParams)
      const request = new Request(new URL(url, 'https://shop.example'), { method, body })
      assert.match(request.headers.get('content-type'), /^application\/x-www-form-urlencoded\b/)
      assert.deepEqual(Object.fromEntries(await request.formData()), { identifier, password })
      return ok({ access_token: token, user_id: id, user_info: userInfo })
    } })
    const login = app.login()
    assert.equal(login.loginRole.value, 'ADMIN')
    login.loginRole.value = role
    login.model.identifier = identifier
    login.model.password = password
    await login.handleSubmit()
    assert.equal(app.cookies.admin_auth_token.value, token)
    assert.equal(app.cookies.admin_user_info.value.role, role)
    assert.equal(app.cookies.admin_user_info.value.id, id)
    assert.deepEqual(app.navigations, [destination])
    assert.equal(app.guard({ path: destination }), undefined)
  }
})

test('customer login is rejected and its refresh cookie is cleared', async t => {
  const app = createApp(t, { handleRequest: ({ url }) => {
    if (url.endsWith('/login')) return ok({ access_token: accessToken('CUSTOMER'), user_id: 42, user_info: profile('CUSTOMER') })
    assert.equal(url, '/api/auth/logout')
    return ok({})
  } })
  const login = app.login()
  await login.handleSubmit()
  assert.equal(login.errorMessage.value, '该账号没有管理后台权限')
  assert.equal(app.auth.token.value, null)
  assert.equal(app.auth.user.value, null)
  assert.deepEqual(app.navigations, [])
})

test('failed support login never attempts a shared login or refresh', async t => {
  const app = createApp(t, { handleRequest: () => expired })
  const login = app.login()
  login.loginRole.value = 'SUPPORT'
  await login.handleSubmit()
  assert.equal(login.errorMessage.value, expired.message)
  assert.deepEqual(app.calls.map(call => call.url), [`${supportSessionBase}/login`])
})

test('route guard restricts restored support sessions to ticket routes, including when the login guard is disabled', t => {
  for (const loginAuthEnabled of [true, false]) {
    const app = createApp(t, { user: profile('SUPPORT'), token: accessToken('SUPPORT'), loginAuthEnabled })
    for (const path of ['/', '/login', '/orders/1', '/support-tickets-archive']) {
      assert.equal(app.guard({ path }), '/support-tickets')
    }
    for (const path of ['/support-tickets', '/support-tickets/23']) {
      assert.equal(app.guard({ path }), undefined)
    }
  }
  const anonymous = createApp(t)
  assert.equal(anonymous.guard({ path: '/support-tickets' }), '/login')
  const admin = createApp(t, { user: profile('ADMIN'), token: accessToken('ADMIN') })
  assert.equal(admin.guard({ path: '/login' }), '/')
  for (const path of ['/', '/orders/1', '/support-tickets']) assert.equal(admin.guard({ path }), undefined)
})

test('support layout loads and persists its own session, shows the ticket menu, and logs out', async t => {
  const updated = { ...profile('SUPPORT'), first_name: 'Updated' }
  const app = createApp(t, {
    user: profile('SUPPORT'), token: accessToken('SUPPORT'), path: '/support-tickets',
    handleRequest: ({ url }) => url === '/admin/api/session' ? ok(updated) : ok({}),
  })
  const layout = app.layout()
  assert.equal(layout.workspaceReady.value, false)
  await app.mounted[0]()
  assert.equal(layout.workspaceReady.value, true)
  assert.equal(app.auth.user.value.first_name, 'Updated')
  assert.equal(app.auth.user.value.role, 'SUPPORT')
  assert.deepEqual(Array.from(layout.visibleMenuOptions.value, item => item.key), ['support-tickets'])
  assert.equal(layout.canShowPage.value, true)
  await layout.handleLogout()
  assert.deepEqual(app.calls.map(call => [call.method, call.url]), [
    ['GET', '/admin/api/session'], ['POST', `${supportSessionBase}/logout`],
  ])
  assert.equal(app.auth.token.value, null)
  assert.equal(app.auth.user.value, null)
  assert.deepEqual(app.navigations, ['/login'])
})

test('each role refreshes its own profile and logs out through its own cookie endpoints', async t => {
  for (const role of ['SUPPORT', 'ADMIN']) {
    const sessionBase = role === 'SUPPORT' ? supportSessionBase : `${authBase}/auth`
    const refreshed = accessToken(role, 42, 'renewed')
    const updated = { ...profile(role), first_name: 'Updated' }
    const app = createApp(t, {
      user: profile(role), token: accessToken(role), path: role === 'SUPPORT' ? '/support-tickets' : '/orders/1',
      handleRequest: ({ url, token }) => {
        if (url === `${sessionBase}/refresh`) return ok({ access_token: refreshed })
        if (url === `${sessionBase}/logout`) return ok({})
        assert.equal(url, '/admin/api/session')
        return token === `Bearer ${refreshed}` ? ok(updated) : expired
      },
    })
    const layout = app.layout()
    await app.mounted[0]()
    assert.equal(app.auth.user.value.role, role)
    assert.equal(app.auth.user.value.first_name, 'Updated')
    assert.equal(app.auth.token.value, refreshed)
    assert.deepEqual(app.navigations, [])
    await layout.handleLogout()
    assert.deepEqual(app.calls.map(call => call.url), [
      '/admin/api/session', `${sessionBase}/refresh`, '/admin/api/session', `${sessionBase}/logout`,
    ])
    for (const call of [app.calls[1], app.calls[3]]) {
      assert.equal(call.method, 'POST')
      assert.equal(call.body, undefined)
      assert.equal(call.query, undefined)
      assert.equal(call.credentials, 'include')
      assert.equal(call.retry, 0)
    }
  }
})

test('switching to a support session redirects an open admin page and filters its menu', async t => {
  const app = createApp(t, {
    user: profile('ADMIN'), token: accessToken('ADMIN'), path: '/users',
  })
  const layout = app.layout()
  assert.ok(layout.visibleMenuOptions.value.some(item => item.key === 'users'))
  assert.ok(layout.visibleMenuOptions.value.some(item => item.key === 'support-tickets'))
  app.auth.setAuth(accessToken('SUPPORT'), profile('SUPPORT'))
  assert.equal(layout.canShowPage.value, false)
  await vue.nextTick()
  assert.equal(app.route.path, '/support-tickets')
  assert.deepEqual(Array.from(layout.visibleMenuOptions.value, item => item.key), ['support-tickets'])
})

test('ordinary ticket GETs and bound writes accept SUPPORT and concurrently share one refresh', async t => {
  const initial = accessToken('SUPPORT')
  const renewed = accessToken('SUPPORT', 42, 'renewed')
  const refresh = deferred()
  const app = createApp(t, {
    user: profile('SUPPORT'), token: initial,
    handleRequest: ({ url, token }) => {
      if (url === `${supportSessionBase}/refresh`) return refresh.promise
      if (token === `Bearer ${initial}`) return expired
      assert.equal(token, `Bearer ${renewed}`)
      return ok('done')
    },
  })
  const files = new FormData()
  files.append('content', 'Support reply')
  const requests = [
    app.admin.get('/support-tickets'),
    app.admin.get('/support-tickets/17'),
    app.admin.get('/support-tickets/assignees', undefined, { expectedAdminUserId: 42 }),
    app.admin.put('/support-tickets/17', { status: 'CLOSED' }, {
      expectedAdminUserId: 42,
      headers: { 'Idempotency-Key': 'update-one', Authorization: `Bearer ${accessToken('ADMIN', 51)}` },
    }),
    app.admin.post('/support-tickets/17/messages', files, {
      expectedAdminUserId: 42, payloadMode: 'json', headers: { 'Idempotency-Key': 'reply-one' },
    }),
    app.admin.put('/support-tickets/17/assignment', { assignee_id: 42 }, { expectedAdminUserId: 42 }),
  ]
  refresh.resolve(ok({ access_token: renewed }))
  assert.deepEqual(await Promise.all(requests), requests.map(() => 'done'))
  assert.equal(app.calls.filter(call => call.url.endsWith('/refresh')).length, 1)
  assert.equal(app.auth.token.value, renewed)
  assert.equal(app.auth.user.value.role, 'SUPPORT')
  const ticketCalls = app.calls.filter(call => call.url.startsWith('/admin/api/support-tickets'))
  assert.equal(ticketCalls.length, 12)
  assert.ok(ticketCalls.every(call => call.retry === 0))
  assert.deepEqual(ticketCalls.filter(call => call.method === 'PUT' && call.url.endsWith('/17')).map(call => call.key), [
    'update-one', 'update-one',
  ])
  assert.deepEqual(ticketCalls.filter(call => call.method === 'POST').map(call => [call.key, call.body]), [
    ['reply-one', files], ['reply-one', files],
  ])
})

test('support logout waits for an in-flight cookie rotation and prevents a ticket replay', async t => {
  const refresh = deferred()
  const refreshStarted = deferred()
  const app = createApp(t, {
    user: profile('SUPPORT'), token: accessToken('SUPPORT'), path: '/support-tickets',
    handleRequest: ({ url }) => {
      if (url === `${supportSessionBase}/refresh`) {
        refreshStarted.resolve()
        return refresh.promise
      }
      if (url === `${supportSessionBase}/logout`) return ok({})
      return expired
    },
  })
  const ticket = app.admin.put('/support-tickets/17', {}, { expectedAdminUserId: 42 })
  await refreshStarted.promise
  const logout = app.layout().handleLogout()
  const callsBeforeLogout = ['/admin/api/support-tickets/17', `${supportSessionBase}/refresh`]
  assert.deepEqual(app.calls.map(call => call.url), callsBeforeLogout)
  refresh.resolve(ok({ access_token: accessToken('SUPPORT', 42, 'renewed') }))
  await assert.rejects(ticket, { statusCode: 403 })
  await logout
  assert.deepEqual(app.calls.map(call => call.url), [...callsBeforeLogout, `${supportSessionBase}/logout`])
  assert.equal(app.auth.user.value, null)
  assert.deepEqual(app.navigations, ['/login'])
})

test('SUPPORT identity cannot be used on admin-only, customer, or lookalike ticket endpoints', async t => {
  const app = createApp(t, { user: profile('SUPPORT'), token: accessToken('SUPPORT') })
  await assert.rejects(app.admin.get('/orders'), { statusCode: 403 })
  await assert.rejects(app.admin.patch('/products/variants/1/stock', { adjustment: 1 }, { expectedAdminUserId: 42 }), { statusCode: 403 })
  await assert.rejects(app.customer.get('/support-tickets'), { statusCode: 403 })
  await assert.rejects(app.admin.get('/support-tickets-archive'), { statusCode: 403 })
  await assert.rejects(app.admin.get('/support-tickets/../users'), { statusCode: 403 })
  await assert.rejects(app.admin.get('/support-tickets/%2e%2e/users'), { statusCode: 403 })
  await assert.rejects(app.admin.put('/session', {}), { statusCode: 403 })
  await assert.rejects(app.customer.post('/auth/logout'), { statusCode: 403 })
  await assert.rejects(app.admin.put('/support-tickets/17', {}, { expectedAdminUserId: 51 }), { statusCode: 403 })
  assert.deepEqual(app.calls, [])
})

test('ticket retries fail on a changed account or effective role', async t => {
  for (const [beforeRole, afterRole, afterId] of [
    ['SUPPORT', 'SUPPORT', 51], ['SUPPORT', 'ADMIN', 42], ['ADMIN', 'SUPPORT', 42],
  ]) {
    const initial = accessToken(beforeRole)
    const refreshed = accessToken(afterRole, afterId, 'renewed')
    const refreshUrl = beforeRole === 'SUPPORT' ? `${supportSessionBase}/refresh` : '/api/auth/refresh'
    const app = createApp(t, {
      user: profile(beforeRole), token: initial,
      handleRequest: ({ url }) => url === refreshUrl ? ok({ access_token: refreshed }) : expired,
    })
    const operation = app.admin.put('/support-tickets/17', {}, { expectedAdminUserId: 42 })
    await assert.rejects(operation, { statusCode: 403 })
    assert.deepEqual(app.calls.map(call => call.url), ['/admin/api/support-tickets/17', refreshUrl])
    assert.equal(app.auth.token.value, initial)
    assert.equal(app.auth.user.value.role, beforeRole)
    assert.equal(app.auth.user.value.id, 42)
  }
})

test('in-flight refresh and profile responses cannot restore a signed-out account or overwrite a new login', async t => {
  const pendingRefresh = deferred()
  const pendingSession = deferred()
  const refreshStarted = deferred()
  const app = createApp(t, {
    user: profile('SUPPORT'), token: accessToken('SUPPORT'),
    handleRequest: ({ url }) => {
      if (url === `${supportSessionBase}/refresh`) {
        refreshStarted.resolve()
        return pendingRefresh.promise
      }
      if (url === '/admin/api/session') return pendingSession.promise
      return expired
    },
  })
  const session = app.admin.get('/session')
  const request = app.admin.post('/support-tickets/17/messages', {}, { expectedAdminUserId: 42 })
  await refreshStarted.promise
  app.auth.clearAuth()
  const newToken = accessToken('SUPPORT', 51)
  app.auth.setAuth(newToken, profile('SUPPORT', 51))
  pendingRefresh.resolve(ok({ access_token: accessToken('SUPPORT', 42, 'renewed') }))
  pendingSession.resolve(ok(profile('SUPPORT')))
  await session
  await assert.rejects(request, { statusCode: 403 })
  assert.equal(app.auth.token.value, newToken)
  assert.equal(app.auth.user.value.id, 51)
  assert.equal(app.calls.filter(call => call.url === '/admin/api/support-tickets/17/messages').length, 1)
})

test('expired support session with no refresh cookie clears local state and returns to login', async t => {
  const app = createApp(t, {
    user: profile('SUPPORT'), token: accessToken('SUPPORT'), path: '/support-tickets',
    handleRequest: ({ url }) => {
      if (url === `${supportSessionBase}/refresh`) return { status: 401, message: '未提供刷新令牌' }
      return url === `${supportSessionBase}/logout` ? ok({}) : expired
    },
  })
  await assert.rejects(app.admin.get('/support-tickets'), { statusCode: 401 })
  assert.equal(app.auth.token.value, null)
  assert.equal(app.auth.user.value, null)
  assert.deepEqual(app.navigations, ['/login'])
  assert.deepEqual(app.calls.map(call => call.url), [
    '/admin/api/support-tickets', `${supportSessionBase}/refresh`, `${supportSessionBase}/logout`,
  ])
})

test('a late attachment 401 reuses the renewed bearer and a file 403 keeps the session', async t => {
  const initial = accessToken('SUPPORT')
  const refreshed = accessToken('SUPPORT', 42, 'renewed')
  const attachment = '/support-tickets/17/attachments/8/download'
  const waiting = deferred()
  const raw = (status, data) => ({ status, statusText: '', _data: new Blob([data]) })
  const app = createApp(t, {
    user: profile('SUPPORT'), token: initial, path: '/support-tickets',
    handleRequest: ({ url, token, responseType }) => {
      if (url.endsWith('/refresh')) return ok({ access_token: refreshed })
      if (responseType === 'blob') {
        if (token === `Bearer ${initial}`) return waiting.promise
        assert.equal(token, `Bearer ${refreshed}`)
        return raw(403, JSON.stringify({ status: 403, message: '工单已转派' }))
      }
      return token === `Bearer ${initial}` ? expired : ok({})
    },
  })
  const file = app.admin.getBlob(attachment, 42)
  await app.admin.get('/support-tickets')
  waiting.resolve(raw(401, 'Access token expired'))
  await assert.rejects(file, { statusCode: 403, message: '工单已转派' })
  assert.equal(app.calls.filter(call => call.url.endsWith('/refresh')).length, 1)
  assert.equal(app.auth.token.value, refreshed)
  assert.deepEqual(app.navigations, [])
  assert.deepEqual(app.calls.filter(call => call.responseType === 'blob').map(call => [call.url, call.cache]), [
    [`${adminBase}${attachment}`, 'no-store'], [`${adminBase}${attachment}`, 'no-store'],
  ])
})

test('terminal support 401 signs out, while temporary validation failure can be retried', async t => {
  const app = createApp(t, {
    user: profile('SUPPORT'), token: accessToken('SUPPORT'), path: '/support-tickets',
    handleRequest: ({ url, responseType }) => {
      if (responseType === 'blob') return { status: 401, statusText: 'Unauthorized', _data: new Blob() }
      if (url.endsWith('/refresh')) return { status: 401, message: '后台会话已撤销' }
      if (url.endsWith('/logout')) return ok({})
      return app.calls.length === 1 ? { status: 503, message: '服务暂不可用' } : ok(profile('SUPPORT'))
    },
  })
  const layout = app.layout()
  await app.mounted[0]()
  assert.equal(layout.sessionError.value, true)
  assert.equal(layout.workspaceReady.value, false)
  assert.equal(app.auth.user.value.role, 'SUPPORT')
  await layout.verifySession()
  assert.equal(layout.workspaceReady.value, true)
  await assert.rejects(app.admin.getBlob('/support-tickets/17/attachments/8/download', 42), { statusCode: 401 })
  assert.equal(layout.workspaceReady.value, false)
  assert.equal(app.auth.user.value, null)
  assert.deepEqual(app.navigations, ['/login'])
  assert.equal(app.calls.filter(call => call.url.endsWith('/refresh')).length, 1)
})
