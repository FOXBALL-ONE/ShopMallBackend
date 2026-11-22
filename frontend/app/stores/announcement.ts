import { defineStore } from 'pinia'
import { ref } from 'vue'
import type { CustomerAnnouncementUserState, CustomerAutoShowAnnouncement } from '~/types/announcement'

interface StoredAnnouncementState {
  state: CustomerAnnouncementUserState
  lastSeenAt: string
  dismissedAt?: string
  acknowledgedAt?: string
  synced?: boolean
}

type AnnouncementStateOwner = number | null
type AnnouncementStates = Record<string, StoredAnnouncementState>

const LOCAL_STATE_PREFIX = 'shopmall:announcement:state:v2:'
const LEGACY_ANONYMOUS_STATE_KEY = 'shopmall:announcement:state:v1'
const SESSION_STATE_PREFIX = 'shopmall:announcement:session:v2:'

function ownerScope(userId: AnnouncementStateOwner) {
  return userId === null ? 'anonymous' : `user:${userId}`
}

function stateKey(userId: AnnouncementStateOwner) {
  return `${LOCAL_STATE_PREFIX}${ownerScope(userId)}`
}

function sessionKey(id: number, userId: AnnouncementStateOwner) {
  return `${SESSION_STATE_PREFIX}${ownerScope(userId)}:${id}`
}

export const useAnnouncementStore = defineStore('customer-announcement', () => {
  const statesByOwner = ref<Record<string, AnnouncementStates>>({})
  const loadedStorage = new Map<string, string | null>()

  function stateRank(state: CustomerAnnouncementUserState) {
    return {
      SEEN: 1,
      DISMISSED: 2,
      ACKNOWLEDGED: 3,
    }[state]
  }

  function load(userId: AnnouncementStateOwner): AnnouncementStates {
    const scope = ownerScope(userId)
    if (typeof window === 'undefined') return {}

    try {
      const key = stateKey(userId)
      let stored = window.localStorage.getItem(key)
      if (userId === null && !stored) {
        stored = window.localStorage.getItem(LEGACY_ANONYMOUS_STATE_KEY)
        if (stored) {
          window.localStorage.setItem(key, stored)
          window.localStorage.removeItem(LEGACY_ANONYMOUS_STATE_KEY)
        }
      }
      if (loadedStorage.get(scope) !== stored) {
        const parsed = stored ? JSON.parse(stored) as AnnouncementStates : {}
        if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) statesByOwner.value[scope] = parsed
        loadedStorage.set(scope, stored)
      }
    } catch {}
    return statesByOwner.value[scope] ?? {}
  }

  function persist(userId: AnnouncementStateOwner, states: AnnouncementStates) {
    const scope = ownerScope(userId)
    statesByOwner.value[scope] = states
    try {
      const serialized = JSON.stringify(states)
      window.localStorage.setItem(stateKey(userId), serialized)
      loadedStorage.set(scope, serialized)
      return true
    } catch {
      return false
    }
  }

  function record(
    id: number,
    state: CustomerAnnouncementUserState,
    userId: AnnouncementStateOwner,
  ): StoredAnnouncementState {
    const now = new Date().toISOString()
    if (typeof window === 'undefined') return { state, lastSeenAt: now, synced: false }
    const states = load(userId)
    const key = String(id)
    const existing = states[key]
    const preferredState = existing && stateRank(existing.state) > stateRank(state) ? existing.state : state

    const recordedState: StoredAnnouncementState = {
      ...existing,
      state: preferredState,
      lastSeenAt: now,
      synced: false,
      ...(state === 'DISMISSED' ? { dismissedAt: now } : {}),
      ...(state === 'ACKNOWLEDGED' ? { acknowledgedAt: now } : {}),
    }
    persist(userId, { ...states, [key]: recordedState })
    return recordedState
  }

  function markSynced(
    id: number,
    expectedState: CustomerAnnouncementUserState,
    expectedLastSeenAt: string,
    userId: AnnouncementStateOwner,
  ) {
    if (typeof window === 'undefined') return
    const states = load(userId)
    const key = String(id)
    const existing = states[key]
    if (!existing || existing.state !== expectedState || existing.lastSeenAt !== expectedLastSeenAt) return

    persist(userId, { ...states, [key]: { ...existing, synced: true } })
  }

  function isAutoShowEligible(announcement: CustomerAutoShowAnnouncement, userId: AnnouncementStateOwner) {
    const state = load(userId)[String(announcement.id)]
    if (state?.state === 'ACKNOWLEDGED' || announcement.user_state === 'ACKNOWLEDGED') return false

    switch (announcement.auto_show_mode) {
      case 'ONCE_PER_ANNOUNCEMENT':
        return !state?.lastSeenAt
      case 'ONCE_PER_BROWSER_SESSION':
        return !wasShownThisSession(announcement.id, userId)
      case 'COOLDOWN': {
        const lastSeenAt = state?.lastSeenAt ? Date.parse(state.lastSeenAt) : Number.NaN
        const cooldownHours = announcement.auto_show_cooldown_hours ?? 0
        return Number.isNaN(lastSeenAt) || lastSeenAt + cooldownHours * 60 * 60 * 1000 <= Date.now()
      }
      case 'EVERY_LOAD':
        return true
    }
  }

  function pendingEntries(userId: AnnouncementStateOwner) {
    return Object.entries(load(userId)).filter(([, state]) => !state.synced)
  }

  function wasShownThisSession(id: number, userId: AnnouncementStateOwner) {
    if (typeof window === 'undefined') return false
    try {
      return window.sessionStorage.getItem(sessionKey(id, userId)) === '1'
    } catch {
      return false
    }
  }

  function rememberShownThisSession(id: number, userId: AnnouncementStateOwner) {
    if (typeof window === 'undefined') return
    try {
      window.sessionStorage.setItem(sessionKey(id, userId), '1')
    } catch {}
  }

  function claimAnonymousStates(userId: number) {
    if (typeof window === 'undefined') return
    const anonymousStates = load(null)
    if (Object.keys(anonymousStates).length === 0) return

    const merged = { ...load(userId) }
    for (const [id, anonymousState] of Object.entries(anonymousStates)) {
      const existing = merged[id]
      const state = existing && stateRank(existing.state) > stateRank(anonymousState.state)
        ? existing.state
        : anonymousState.state
      merged[id] = {
        ...existing,
        ...anonymousState,
        state,
        lastSeenAt: existing && existing.lastSeenAt > anonymousState.lastSeenAt
          ? existing.lastSeenAt
          : anonymousState.lastSeenAt,
        synced: false,
      }
    }

    if (!persist(userId, merged)) return
    try {
      window.localStorage.removeItem(stateKey(null))
      const scope = ownerScope(null)
      statesByOwner.value[scope] = {}
      loadedStorage.set(scope, null)
    } catch {}
  }

  return {
    statesByOwner,
    load,
    record,
    markSynced,
    isAutoShowEligible,
    pendingEntries,
    rememberShownThisSession,
    claimAnonymousStates,
  }
})
