<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { customerRequestMessage, useCustomerAccountApi } from '~/composables/useCustomerAccountApi'
import { useCustomerSession } from '~/composables/useCustomerSession'

definePageMeta({ middleware: ['customer-auth'] })

const accountApi = useCustomerAccountApi()
const session = useCustomerSession()

useHead(() => ({
  title: 'Signed-in devices · Atelier',
  meta: [{ name: 'description', content: 'Review active sessions and revoke unfamiliar devices.' }]
}))

const sessions = ref<Session[]>([])
const isLoading = ref(true)
const requestError = ref('')
const actionMessage = ref('')
const actingSessionId = ref<string | null>(null)

type Session = {
  id: string
  device: string
  browser: string
  ip_address: string
  location: string | null
  current: boolean
  created_at: string
  last_active_at: string
}

const summary = computed(() => `${sessions.value.length} active session${sessions.value.length === 1 ? '' : 's'}`)

async function loadSessions() {
  isLoading.value = true
  requestError.value = ''
  const userId = await session.requireSignIn('/account/sessions')
  if (!userId) return
  try {
    const result = await accountApi.request<{ sessions: Session[] }>('/users/me/sessions')
    sessions.value = Array.isArray(result.sessions) ? result.sessions : []
  } catch (error: unknown) {
    requestError.value = customerRequestMessage(error, 'Sessions could not be loaded.')
  } finally {
    isLoading.value = false
  }
}

async function revoke(id: string) {
  if (actingSessionId.value) return
  actingSessionId.value = id
  try {
    await accountApi.delete(`/users/me/sessions/${encodeURIComponent(id)}`)
    sessions.value = sessions.value.filter(item => item.id !== id)
    actionMessage.value = 'Session revoked.'
  } catch (error: unknown) {
    actionMessage.value = customerRequestMessage(error, 'Session could not be revoked.')
  } finally {
    actingSessionId.value = null
  }
}

onMounted(() => { void loadSessions() })
</script>

<template>
  <CustomerAccountShell
    eyebrow="Trusted devices"
    title="Signed-in sessions"
    intro="Recognize each device. Keep one quiet list of access."
  >
    <section class="session-page" :aria-busy="isLoading">
      <div class="page-heading"><span>Access index</span><h2>Active devices</h2><p aria-live="polite">{{ summary }}</p></div>
      <div v-if="isLoading" class="list" aria-live="polite"><div v-for="index in 4" :key="index" class="skeleton" /></div>
      <div v-else aria-live="polite">
        <div v-if="requestError" class="notice error" role="alert"><UIcon name="i-lucide-triangle-alert" /><span>{{ requestError }}</span><button type="button" @click="loadSessions">Retry</button></div>
        <div v-else-if="!sessions.length" class="empty"><span>No. 01</span><h3>No active sessions</h3><p>Sign in again to review this list.</p></div>
        <ul v-else class="list">
          <li v-for="item in sessions" :key="item.id" :class="{ current: item.current }">
            <span class="device-icon" aria-hidden="true"><UIcon name="i-lucide-monitor-smartphone" /></span>
            <div><strong>{{ item.device || 'Device' }}</strong><p>{{ item.browser || 'Browser' }} · {{ item.ip_address || 'Unknown IP' }}{{ item.location ? ` · ${item.location}` : '' }}</p><small>Last active {{ item.last_active_at || item.created_at || 'recently' }}</small></div>
            <span v-if="item.current" class="current-pill">Current</span>
            <button class="text danger" type="button" :disabled="actingSessionId === item.id" @click="revoke(item.id)">{{ actingSessionId === item.id ? 'Revoking…' : 'Revoke' }}</button>
          </li>
        </ul>
        <div v-if="actionMessage" class="notice" role="status">{{ actionMessage }}</div>
      </div>
    </section>
  </CustomerAccountShell>
</template>

<style scoped>
.session-page { display: grid; gap: 22px; }
.page-heading { display: grid; gap: 8px; }
.page-heading span { color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .18em; text-transform: uppercase; }
.page-heading h2 { margin: 0; font-family: 'Playfair Display', Georgia, serif; font-size: 34px; font-weight: 500; letter-spacing: -.03em; }
.page-heading p { margin: 0; color: var(--store-plum); font-size: 11px; }
.list { list-style: none; margin: 0; padding: 0; display: grid; gap: 12px; }
.list li { display: grid; grid-template-columns: 48px minmax(0, 1fr) auto auto; align-items: center; gap: 18px; padding: 17px 18px; border: 1px solid var(--store-line); background: rgba(255,255,255,.72); }
.list li.current { border-color: rgba(154,64,85,.6); background: var(--store-linen); }
.device-icon { width: 38px; height: 38px; display: grid; place-items: center; border: 1px solid var(--store-line); color: var(--store-wine); }
.device-icon .iconify { width: 17px; height: 17px; }
.list strong { display: block; font-size: 14px; }
.list p { margin: 4px 0 0; color: var(--store-muted); font-size: 12px; }
.list small { display: block; margin-top: 5px; color: var(--store-plum); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .06em; text-transform: uppercase; }
.current-pill { color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 8px; letter-spacing: .12em; text-transform: uppercase; }
.text { border: 0; padding: 0; color: var(--store-wine); background: none; cursor: pointer; font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .1em; text-transform: uppercase; }
.text:disabled { opacity: .55; cursor: wait; }
.notice { display: flex; align-items: center; gap: 9px; padding: 12px 15px; border: 1px solid var(--store-line); background: rgba(255,255,255,.78); font-size: 12px; }
.notice.error { border-color: rgba(154,64,85,.5); color: var(--store-wine); }
.notice button { margin-left: auto; border: 1px solid currentColor; background: transparent; padding: 6px 10px; }
.empty { max-width: 520px; }
.empty span { color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .18em; }
.empty h3 { margin: 8px 0 0; font-family: 'Playfair Display', Georgia, serif; font-size: 28px; font-weight: 500; }
.empty p { margin: 9px 0 0; color: var(--store-muted); font-size: 12px; }
.skeleton { min-height: 82px; background: linear-gradient(90deg, var(--store-linen), rgba(255,255,255,.8), var(--store-linen)); animation: shimmer 1.3s ease infinite; }
.session-page :deep(a:focus-visible), .session-page :deep(button:focus-visible) { outline: 2px solid var(--store-wine); outline-offset: 3px; }
@media (max-width: 760px) { .list li { grid-template-columns: 40px minmax(0, 1fr); } .current-pill, .text { grid-column: 2; } }
@media (prefers-reduced-motion: reduce) { .skeleton { animation: none; } }
@keyframes shimmer { 50% { opacity: .7; } }
</style>
