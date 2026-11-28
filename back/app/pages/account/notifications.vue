<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { customerRequestMessage, useCustomerAccountApi } from '~/composables/useCustomerAccountApi'
import { useCustomerSession } from '~/composables/useCustomerSession'

definePageMeta({ middleware: ['customer-auth'] })

const accountApi = useCustomerAccountApi()
const session = useCustomerSession()

useHead(() => ({
  title: 'Notification preferences · Atelier',
  meta: [{ name: 'description', content: 'Choose delivery and editorial contact preferences.' }]
}))

const prefs = reactive({
  order_email: true, order_sms: false, shipping_email: true, shipping_sms: false,
  payment_email: true, restock: true, price_drop: false, editorial: true, fit_studio: true
})
const isLoading = ref(true)
const isSaving = ref(false)
const requestError = ref('')
const actionMessage = ref('')

const channels = computed(() => ([
  { title: 'Order confirmations', note: 'Receipts, payment state and invoice access.', keys: ['order_email', 'order_sms'] },
  { title: 'Delivery care', note: 'Dispatch, customs reminders and arrival updates.', keys: ['shipping_email', 'shipping_sms'] },
  { title: 'Security and payment', note: 'Sign-in notices and payment verification.', keys: ['payment_email'] },
  { title: 'The atelier', note: 'Private fittings, restocks and seasonal editing.', keys: ['restock', 'price_drop', 'editorial', 'fit_studio'] }
]))
const keyLabels = computed(() => new Map([
  ['order_email', 'Email'], ['order_sms', 'SMS'], ['shipping_email', 'Email'], ['shipping_sms', 'SMS'],
  ['payment_email', 'Email'], ['restock', 'Restock'], ['price_drop', 'Price drop'],
  ['editorial', 'Editorial'], ['fit_studio', 'Fit studio']
]))

async function loadPreferences() {
  isLoading.value = true
  requestError.value = ''
  const userId = await session.requireSignIn('/account/notifications')
  if (!userId) return
  try {
    const result = await accountApi.request<Partial<typeof prefs>>('/users/me/notification-preferences')
    Object.entries(result).forEach(([key, value]) => {
      if (key in prefs && typeof value === 'boolean') prefs[key as keyof typeof prefs] = value
    })
  } catch (error: unknown) {
    requestError.value = customerRequestMessage(error, 'Notification preferences could not be loaded.')
  } finally {
    isLoading.value = false
  }
}

async function savePreferences() {
  if (isSaving.value) return
  isSaving.value = true
  actionMessage.value = ''
  try {
    await accountApi.putRaw('/users/me/notification-preferences', { ...prefs }, { payloadMode: 'json' })
    actionMessage.value = 'Notification preferences saved.'
  } catch (error: unknown) {
    actionMessage.value = customerRequestMessage(error, 'Preferences could not be saved.')
  } finally {
    isSaving.value = false
  }
}

onMounted(() => { void loadPreferences() })
</script>

<template>
  <CustomerAccountShell
    eyebrow="Quiet communication"
    title="Notification preferences"
    intro="Only the messages that help you dress, pay and receive with ease."
  >
    <section class="preference-page" :aria-busy="isLoading">
      <div class="page-heading"><span>Contact index</span><h2>Choose your rhythm</h2></div>
      <div v-if="isLoading" class="panels" aria-live="polite"><div v-for="index in 4" :key="index" class="skeleton" /></div>
      <div v-else aria-live="polite">
        <div v-if="requestError" class="notice error" role="alert"><UIcon name="i-lucide-triangle-alert" /><span>{{ requestError }}</span><button type="button" @click="loadPreferences">Retry</button></div>
        <form class="panels" @submit.prevent="savePreferences">
          <section v-for="channel in channels" :key="channel.title" class="panel">
            <header><h3>{{ channel.title }}</h3><p>{{ channel.note }}</p></header>
            <label v-for="key in channel.keys" :key="key" class="switch-row">
              <span>{{ keyLabels.get(key) }}</span>
              <input v-model="prefs[key as keyof typeof prefs]" type="checkbox">
              <span class="switch" aria-hidden="true" />
            </label>
          </section>
          <div class="actions"><button class="solid" type="submit" :disabled="isSaving">{{ isSaving ? 'Saving…' : 'Save preferences' }}</button></div>
        </form>
        <div v-if="actionMessage" class="notice" role="status">{{ actionMessage }}</div>
      </div>
    </section>
  </CustomerAccountShell>
</template>

<style scoped>
.preference-page { display: grid; gap: 24px; }
.page-heading { display: grid; gap: 8px; }
.page-heading span { color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .18em; text-transform: uppercase; }
.page-heading h2 { margin: 0; font-family: 'Playfair Display', Georgia, serif; font-size: 34px; font-weight: 500; letter-spacing: -.03em; }
.panels { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 22px; }
.panel { padding: 24px; border: 1px solid var(--store-line); background: rgba(255,255,255,.7); }
.panel header h3 { margin: 0; font-family: 'Playfair Display', Georgia, serif; font-size: 23px; font-weight: 500; }
.panel header p { max-width: 430px; margin: 8px 0 20px; color: var(--store-muted); font-size: 12px; line-height: 1.7; }
.switch-row { display: grid; grid-template-columns: minmax(0, 1fr) 38px; align-items: center; gap: 14px; border-top: 1px solid rgba(36,29,33,.08); padding: 13px 0; cursor: pointer; }
.switch-row > span:first-child { font-size: 13px; }
.switch-row input { position: absolute; width: 1px; height: 1px; opacity: 0; }
.switch { position: relative; width: 38px; height: 22px; border: 1px solid var(--store-line); background: var(--store-paper); transition: background .2s ease, border-color .2s ease; }
.switch::after { content: ''; position: absolute; top: 3px; left: 3px; width: 14px; height: 14px; background: var(--store-plum); transition: transform .2s ease, background .2s ease; }
.switch-row input:checked + .switch { border-color: var(--store-wine); background: rgba(154,64,85,.12); }
.switch-row input:checked + .switch::after { transform: translateX(16px); background: var(--store-wine); }
.switch-row input:focus-visible + .switch { outline: 2px solid var(--store-wine); outline-offset: 3px; }
.actions { grid-column: 1 / -1; display: flex; }
.solid { min-height: 46px; padding: 0 20px; border: 1px solid var(--store-ink); color: #fff; background: var(--store-ink); cursor: pointer; font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .1em; text-transform: uppercase; }
.solid:disabled { opacity: .55; cursor: wait; }
.notice { display: flex; align-items: center; gap: 9px; padding: 12px 15px; border: 1px solid var(--store-line); background: rgba(255,255,255,.78); font-size: 12px; }
.notice.error { border-color: rgba(154,64,85,.5); color: var(--store-wine); }
.notice button { margin-left: auto; border: 1px solid currentColor; background: transparent; padding: 6px 10px; }
.skeleton { min-height: 180px; background: linear-gradient(90deg, var(--store-linen), rgba(255,255,255,.82), var(--store-linen)); animation: shimmer 1.3s ease infinite; }
.preference-page :deep(a:focus-visible), .preference-page :deep(button:focus-visible) { outline: 2px solid var(--store-wine); outline-offset: 3px; }
@media (max-width: 760px) { .panels { grid-template-columns: 1fr; } }
@media (prefers-reduced-motion: reduce) { .skeleton { animation: none; } }
@keyframes shimmer { 50% { opacity: .7; } }
</style>
