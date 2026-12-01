import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { createRequire } from 'node:module'
import test from 'node:test'
import vm from 'node:vm'
import { createMemoryHistory, createRouter } from 'vue-router'
import * as links from '../app/utils/announcementActionUrl.ts'

const root = new URL('../../', import.meta.url)
const require = createRequire(new URL('frontend/package.json', root))
const vue = require('vue')
const { compileScript, parse } = require('vue/compiler-sfc')
const ts = require('typescript')

const router = createRouter({
  history: createMemoryHistory(),
  routes: ['/account/profile', '/shipping-returns', '/product/:id', '/cart'].map(path => ({ path, component: {} })),
})

function mountPage(t, app, page, api) {
  const filename = page === 'modal'
    ? `${app}/app/components/AnnouncementExperience.vue`
    : `${app}/app/pages/announcements/${page}.vue`
  const { descriptor, errors } = parse(readFileSync(new URL(filename, root), 'utf8'), { filename })
  assert.deepEqual(errors, [])
  const { outputText } = ts.transpileModule(compileScript(descriptor, { id: filename }).content, {
    compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 },
  })

  const route = vue.reactive({ params: { id: '21' } })
  const mounted = []
  const reported = []
  const navigation = []
  const states = []
  const dependencies = {
    ...vue,
    onMounted: callback => mounted.push(callback),
    useAnnouncementApi: () => api,
    useAnnouncementCenter: () => ({ refreshCurrentAnnouncements: async () => {} }),
    useAnnouncementStore: () => ({
      claimAnonymousStates() {},
      load() {},
      pendingEntries: () => [],
      isAutoShowEligible: () => true,
      markSynced() {},
      record(id, state) {
        reported.push(id)
        states.push(state)
        return { state, lastSeenAt: '2026-12-01T02:00:00Z' }
      },
    }),
    useCustomerSession: () => ({ userId: vue.ref(10) }),
    useStorefrontI18n: () => ({ formatDate: value => value, t: key => key }),
    useHead() {},
    useRoute: () => route,
    useRouter: () => router,
    navigateTo: async path => navigation.push(path),
    document: { activeElement: null },
    HTMLElement: class {},
  }
  const imports = {
    vue: dependencies,
    '~/stores/announcement': { useAnnouncementStore: dependencies.useAnnouncementStore },
    '~/types/announcement': { CUSTOMER_ANNOUNCEMENT_TYPE_OPTIONS: [] },
    '~/utils/announcementActionUrl': links,
  }
  const exports = {}
  vm.runInNewContext(outputText, {
    ...dependencies,
    exports,
    require(path) {
      if (path in imports) return imports[path]
      const name = path.split('/').at(-1)
      assert.ok(name in dependencies, `Unexpected import ${path}`)
      return { [name]: dependencies[name] }
    },
  }, { filename })

  const scope = vue.effectScope()
  t.after(() => scope.stop())
  const state = scope.run(() => exports.default.setup({}, { expose() {} }))
  for (const callback of mounted) callback()
  return { state, route, reported, navigation, states }
}

const settle = () => new Promise(resolve => setImmediate(resolve))
const historyPage = id => ({ items: [{ id }], page: 0, total_pages: 1, total_elements: 1 })

test('storefront entry points keep supported destinations and omit unavailable actions', () => {
  for (const [url, href] of [
    ['/account/security', '/account/profile'], ['/help/shipping/?region=US#fees', '/shipping-returns?region=US#fees'],
    ['/product/42?q=a#details', '/product/42?q=a#details'], ['/cart', '/cart'],
  ]) assert.deepEqual(links.resolveStorefrontLink(router, url), { href, external: false })
  assert.deepEqual(links.resolveStorefrontLink(router, 'https://example.org/a'), { href: 'https://example.org/a', external: true })
  for (const url of [null, '/help/status', '//example.org', 'javascript:void(0)', 'http://example.org']) {
    assert.equal(links.resolveStorefrontLink(router, url), null)
  }
  assert.equal(links.resolveStorefrontPath(router, 'https://example.org/a'), null)
})

test('closing or acknowledging the account reminder stays on the page, opening it uses the profile route', async t => {
  const { state, navigation, states } = mountPage(t, 'frontend', 'modal', {
    getAutoShow: async () => ({ id: 12, action_url: '/account/security', auto_show_mode: 'EVERY_LOAD' }),
    recordState: async () => ({}),
  })
  await settle()
  assert.equal(state.isModalOpen.value, true)
  state.dismissModal()
  assert.equal(state.isModalOpen.value, false)
  await state.loadAutoShowAnnouncement()
  state.acknowledgeModal()
  assert.deepEqual(navigation, [])
  await state.loadAutoShowAnnouncement()
  await state.openAction()
  assert.deepEqual(navigation, ['/account/profile'])
  assert.deepEqual(states, ['DISMISSED', 'ACKNOWLEDGED', 'SEEN'])
})

test('notice detail resolves the same account reminder and hides an unknown destination', async t => {
  const { state } = mountPage(t, 'frontend', '[id]', {
    getOne: async () => ({ id: 21, action_url: '/account/security' }),
    recordState: async () => ({}),
  })
  await settle()
  assert.equal(state.action.value.href, '/account/profile')
  state.announcement.value.action_url = '/help/status'
  assert.equal(state.action.value, null)
})

for (const app of ['frontend', 'back']) {
  test(`${app} history keeps the latest filter result when initial loading finishes last`, async t => {
    const requests = []
    const { state } = mountPage(t, app, 'index', {
      getCurrent: async () => ({ items: [] }),
      getHistory: query => new Promise(resolve => requests.push({ query, resolve })),
    })

    state.filters.keyword = 'delivery'
    state.applyFilters()
    assert.equal(requests.length, 2)
    assert.equal(requests[0].query.keyword, undefined)
    assert.equal(requests[1].query.keyword, 'delivery')

    requests[1].resolve(historyPage(22))
    await settle()
    assert.equal(state.historyItems.value[0].id, 22)
    requests[0].resolve(historyPage(21))
    await settle()
    assert.equal(state.historyItems.value[0].id, 22, 'the active filter must keep its matching results')
  })

  test(`${app} detail keeps the current notice when a previous route finishes last`, async t => {
    const requests = new Map()
    const { state, route, reported } = mountPage(t, app, '[id]', {
      getOne: id => new Promise(resolve => requests.set(id, resolve)),
      recordState: async () => ({}),
    })

    route.params.id = '22'
    await vue.nextTick()
    assert.deepEqual([...requests.keys()], [21, 22])

    requests.get(22)({ id: 22, title: 'Delivery update' })
    await settle()
    assert.equal(state.announcement.value.id, 22)
    requests.get(21)({ id: 21, title: 'Store hours' })
    await settle()
    assert.deepEqual(
      { displayed: state.announcement.value.id, reported },
      { displayed: 22, reported: [22] },
      'only the notice for the current route should be displayed and marked as seen',
    )
  })
}
