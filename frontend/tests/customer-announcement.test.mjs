import assert from 'node:assert/strict'
import { afterEach, beforeEach, test } from 'node:test'
import { createPinia } from 'pinia'
import { useAnnouncementStore } from '../app/stores/announcement.ts'

function createStorage() {
  const values = new Map()
  return {
    getItem: key => values.get(key) ?? null,
    setItem: (key, value) => values.set(key, value),
    removeItem: key => values.delete(key),
  }
}

function announcement(mode, overrides = {}) {
  return { id: 12, auto_show_mode: mode, auto_show_cooldown_hours: 1, user_state: null, ...overrides }
}

beforeEach(() => {
  globalThis.window = { localStorage: createStorage(), sessionStorage: createStorage() }
})

afterEach(() => {
  delete globalThis.window
})

test('标记已读后重新加载，所有展示模式都跳过该公告', () => {
  useAnnouncementStore(createPinia()).record(12, 'ACKNOWLEDGED', null)
  window.sessionStorage = createStorage()
  const reloadedStore = useAnnouncementStore(createPinia())

  for (const mode of ['ONCE_PER_ANNOUNCEMENT', 'ONCE_PER_BROWSER_SESSION', 'COOLDOWN', 'EVERY_LOAD']) {
    assert.equal(reloadedStore.isAutoShowEligible(announcement(mode), null), false, mode)
    assert.equal(reloadedStore.isAutoShowEligible(announcement(mode, { id: 13 }), null), true, mode)
  }
})

test('登录用户的本地待同步状态和服务端已读状态都能阻止主动弹窗', () => {
  useAnnouncementStore(createPinia()).record(12, 'ACKNOWLEDGED', 120)
  const store = useAnnouncementStore(createPinia())
  const candidate = announcement('EVERY_LOAD')

  assert.equal(store.pendingEntries(120)[0][1].state, 'ACKNOWLEDGED')
  assert.equal(store.isAutoShowEligible(candidate, 120), false)
  assert.equal(store.isAutoShowEligible(candidate, 121), true)
  assert.equal(store.isAutoShowEligible(announcement('EVERY_LOAD', { user_state: 'ACKNOWLEDGED' }), 121), false)
})

test('关闭弹窗后沿用原展示频率，进入详情不会覆盖已确认状态', () => {
  const store = useAnnouncementStore(createPinia())
  store.record(12, 'DISMISSED', null)
  store.rememberShownThisSession(12, null)

  assert.equal(store.isAutoShowEligible(announcement('ONCE_PER_ANNOUNCEMENT'), null), false)
  assert.equal(store.isAutoShowEligible(announcement('ONCE_PER_BROWSER_SESSION'), null), false)
  assert.equal(store.isAutoShowEligible(announcement('COOLDOWN'), null), false)
  assert.equal(store.isAutoShowEligible(announcement('EVERY_LOAD'), null), true)

  store.record(12, 'ACKNOWLEDGED', null)
  assert.equal(store.record(12, 'SEEN', null).state, 'ACKNOWLEDGED')
})

test('旧版访客已读记录登录后仍能抑制弹窗并等待同步', () => {
  window.localStorage.setItem('shopmall:announcement:state:v1', JSON.stringify({
    12: { state: 'ACKNOWLEDGED', lastSeenAt: '2026-11-01T00:00:00.000Z' },
  }))
  const store = useAnnouncementStore(createPinia())
  store.claimAnonymousStates(120)

  assert.equal(store.pendingEntries(120)[0][1].state, 'ACKNOWLEDGED')
  assert.equal(store.isAutoShowEligible(announcement('COOLDOWN'), 120), false)
  assert.equal(store.isAutoShowEligible(announcement('COOLDOWN'), 121), true)
})

test('已经加载的另一个标签写入公告状态时保留已读记录', () => {
  const firstTab = useAnnouncementStore(createPinia())
  const secondTab = useAnnouncementStore(createPinia())
  secondTab.load(null)

  firstTab.record(12, 'ACKNOWLEDGED', null)
  secondTab.record(13, 'DISMISSED', null)

  assert.equal(useAnnouncementStore(createPinia()).isAutoShowEligible(announcement('EVERY_LOAD'), null), false)
})
