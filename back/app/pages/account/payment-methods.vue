<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { customerRequestMessage, useCustomerAccountApi } from '~/composables/useCustomerAccountApi'
import { useCustomerSession } from '~/composables/useCustomerSession'

definePageMeta({ middleware: ['customer-auth'] })

const accountApi = useCustomerAccountApi()
const session = useCustomerSession()

useHead(() => ({
  title: 'Payment methods · Atelier',
  meta: [{ name: 'description', content: 'Saved cards, wallet status and secure checkout defaults.' }]
}))

const methods = ref<PaymentMethod[]>([])
const isLoading = ref(true)
const requestError = ref('')
const actionMessage = ref('')
const isDeleting = ref(false)
const formOpen = ref(false)
const form = ref({ alias: '', expiry: '', is_default: false })

type PaymentMethod = {
  id: string
  brand: string
  last4: string
  expiry_month: number
  expiry_year: number
  holder: string
  is_default: boolean
  created_at: string
}

const displayMethods = computed(() => methods.value.map(method => ({
  ...method,
  expiryLabel: `${String(method.expiry_month).padStart(2, '0')}/${String(method.expiry_year).slice(-2)}`
})))
const defaultMethod = computed(() => displayMethods.value.find(method => method.is_default) || displayMethods.value[0] || null)

async function loadMethods() {
  isLoading.value = true
  requestError.value = ''
  const userId = await session.requireSignIn('/account/payment-methods')
  if (!userId) return
  try {
    const result = await accountApi.request<{ methods: PaymentMethod[] }>('/users/me/payment-methods')
    methods.value = Array.isArray(result.methods) ? result.methods : []
  } catch (error: unknown) {
    requestError.value = customerRequestMessage(error, 'Payment methods could not be loaded.')
  } finally {
    isLoading.value = false
  }
}

function openForm() {
  formOpen.value = true
  form.value = { alias: '', expiry: '', is_default: !methods.value.length }
}

async function saveMethod() {
  const expiry = form.value.expiry.trim()
  const match = /^(0[1-9]|1[0-2])\/(\d{2})$/.exec(expiry)
  if (!match) {
    actionMessage.value = 'Enter the card expiry as MM/YY.'
    return
  }
  try {
    await accountApi.postRaw('/users/me/payment-methods', {
      alias: form.value.alias.trim(),
      expiry_month: Number(match[1]),
      expiry_year: 2000 + Number(match[2]),
      is_default: form.value.is_default
    }, { payloadMode: 'json' })
    formOpen.value = false
    actionMessage.value = 'Payment method saved.'
    await loadMethods()
  } catch (error: unknown) {
    actionMessage.value = customerRequestMessage(error, 'Payment method could not be saved.')
  }
}

async function removeMethod(id: string) {
  if (isDeleting.value) return
  isDeleting.value = true
  try {
    await accountApi.delete(`/users/me/payment-methods/${encodeURIComponent(id)}`)
    actionMessage.value = 'Payment method removed.'
    await loadMethods()
  } catch (error: unknown) {
    actionMessage.value = customerRequestMessage(error, 'Payment method could not be removed.')
  } finally {
    isDeleting.value = false
  }
}

onMounted(() => { void loadMethods() })
</script>

<template>
  <CustomerAccountShell
    eyebrow="Secure checkout"
    title="Payment methods"
    intro="Keep card details minimal, current and controlled."
  >
    <section class="method-page" :aria-busy="isLoading">
      <div class="panel-heading"><span>Wallet index</span><h2>Saved methods</h2></div>
      <div v-if="isLoading" class="grid" aria-live="polite"><div v-for="index in 3" :key="index" class="skeleton" /></div>
      <div v-else aria-live="polite">
        <div v-if="requestError" class="notice error" role="alert"><UIcon name="i-lucide-triangle-alert" /><span>{{ requestError }}</span><button type="button" @click="loadMethods">Retry</button></div>
        <div v-else-if="!displayMethods.length" class="empty">
          <span>No. 01</span><h3>No saved methods</h3>
          <p>Checkout uses Stripe or Alipay securely. You can save a card after your first verified purchase.</p>
          <button class="solid" type="button" @click="openForm">Add a card</button>
        </div>
        <div v-else class="grid">
          <article v-for="method in displayMethods" :key="method.id" class="card" :class="{ primary: method.is_default }">
            <div class="card-top"><span>{{ method.brand || 'Card' }}</span><span v-if="method.is_default">Default</span></div>
            <strong>•••• {{ method.last4 }}</strong>
            <p>{{ method.holder || 'Cardholder' }} · {{ method.expiryLabel }}</p>
            <button class="text" type="button" :disabled="isDeleting" @click="removeMethod(method.id)">Remove</button>
          </article>
        </div>
        <div v-if="actionMessage" class="notice" role="status">{{ actionMessage }}</div>
        <div class="editor" :class="{ open: formOpen }">
          <form v-if="formOpen" @submit.prevent="saveMethod">
            <div class="fields">
              <label><span>Card alias</span><input v-model="form.alias" maxlength="40"></label>
              <label><span>Expiry MM/YY</span><input v-model="form.expiry" inputmode="numeric" maxlength="5" placeholder="08/28"></label>
            </div>
            <p class="hint">The gateway handles card numbers and security data. This form only records display details.</p>
            <div class="actions"><button class="solid" type="submit">Save method</button><button class="quiet" type="button" @click="formOpen = false">Cancel</button></div>
          </form>
          <button v-else class="solid" type="button" @click="openForm">Add payment method</button>
        </div>
        <p class="security-note" aria-live="polite">{{ defaultMethod ? `Default ${defaultMethod.brand || 'card'} ending ${defaultMethod.last4}.` : 'No default card selected.' }}</p>
      </div>
    </section>
  </CustomerAccountShell>
</template>

<style scoped>
.method-page { display: grid; gap: 26px; }
.panel-heading { display: grid; gap: 8px; margin-bottom: 6px; }
.panel-heading span { color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .18em; text-transform: uppercase; }
.panel-heading h2 { margin: 0; font-family: 'Playfair Display', Georgia, serif; font-size: 34px; font-weight: 500; letter-spacing: -.03em; }
.grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(230px, 1fr)); gap: 18px; }
.card { min-height: 160px; display: grid; align-content: space-between; padding: 18px; border: 1px solid var(--store-line); background: rgba(255,255,255,.72); }
.card.primary { border-color: rgba(154,64,85,.7); background: var(--store-linen); }
.card-top { display: flex; justify-content: space-between; color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 8px; letter-spacing: .13em; text-transform: uppercase; }
.card strong { font-family: 'Playfair Display', Georgia, serif; font-size: 26px; font-weight: 500; }
.card p { margin: 4px 0 0; color: var(--store-muted); font-size: 12px; }
.text { justify-self: start; border: 0; padding: 0; color: var(--store-wine); background: none; cursor: pointer; font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .1em; text-transform: uppercase; }
.solid { min-height: 43px; display: inline-flex; align-items: center; justify-content: center; padding: 0 18px; border: 1px solid var(--store-ink); color: #fff; background: var(--store-ink); cursor: pointer; font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .1em; text-transform: uppercase; }
.solid:disabled { opacity: .5; cursor: wait; }
.quiet { min-height: 43px; border: 0; padding: 0 12px; color: var(--store-muted); background: none; cursor: pointer; font-family: 'DM Mono', monospace; font-size: 9px; text-transform: uppercase; }
.editor { border-top: 1px solid var(--store-line); padding-top: 22px; }
.fields { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 16px; }
label { display: grid; gap: 7px; }
label span { color: var(--store-plum); font-family: 'DM Mono', monospace; font-size: 8px; letter-spacing: .12em; text-transform: uppercase; }
input { min-height: 43px; border: 1px solid var(--store-line); padding: 0 12px; background: var(--store-paper); font-size: 13px; }
.hint { margin: 10px 0 16px; color: var(--store-muted); font-size: 11px; }
.actions { display: flex; gap: 12px; align-items: center; }
.notice { display: flex; align-items: center; gap: 9px; padding: 12px 15px; border: 1px solid var(--store-line); background: rgba(255,255,255,.78); font-size: 12px; }
.notice.error { border-color: rgba(154,64,85,.5); color: var(--store-wine); }
.notice button { margin-left: auto; border: 1px solid currentColor; background: transparent; padding: 6px 10px; }
.empty { max-width: 520px; }
.empty span { color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .18em; }
.empty h3 { margin: 8px 0 0; font-family: 'Playfair Display', Georgia, serif; font-size: 28px; font-weight: 500; }
.empty p { margin: 9px 0 18px; color: var(--store-muted); font-size: 12px; line-height: 1.7; }
.security-note { margin: 0; color: var(--store-plum); font-size: 11px; }
.skeleton { min-height: 160px; background: linear-gradient(90deg, var(--store-linen), rgba(255,255,255,.85), var(--store-linen)); animation: shimmer 1.3s ease infinite; }
.method-page :deep(a:focus-visible), .method-page :deep(button:focus-visible), .method-page :deep(input:focus-visible) { outline: 2px solid var(--store-wine); outline-offset: 3px; }
@media (max-width: 620px) { .fields, .grid { grid-template-columns: 1fr; } .actions { align-items: stretch; flex-direction: column; } }
@media (prefers-reduced-motion: reduce) { .skeleton { animation: none; } }
@keyframes shimmer { 50% { opacity: .72; } }
</style>
