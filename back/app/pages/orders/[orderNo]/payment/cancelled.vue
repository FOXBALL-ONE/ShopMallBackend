<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import type { CustomerOrderPayment } from '~/types/customer-account'
import { customerRequestMessage, useCustomerAccountApi } from '~/composables/useCustomerAccountApi'
import { customerCanPayOrder, customerPaymentResultState } from '~/utils/customer-display'
import { customerPaymentDeadline } from '~/utils/customer-payment'

definePageMeta({ middleware: ['customer-auth'], key: route => String(route.params.orderNo) })

const route = useRoute()
const api = useCustomerAccountApi()
const session = useCustomerSession()
const checkoutSession = useOrderCheckoutSession()

useHead(() => ({
  title: 'Payment interrupted',
  meta: [{ name: 'robots', content: 'noindex' }]
}))

const orderNo = computed(() => String(route.params.orderNo || '').trim())
const payment = ref<CustomerOrderPayment | null>(null)
const state = ref<'loading' | 'pending' | 'closed' | 'error'>('loading')
const message = ref('')
const now = ref(Date.now())
let clockTimer: ReturnType<typeof setInterval> | null = null

const remainingSeconds = computed(() => {
  if (!payment.value?.expires_at) return 0
  return Math.max(0, Math.ceil((customerPaymentDeadline(payment.value.expires_at) - now.value) / 1000))
})
const remainingLabel = computed(() => {
  const minutes = Math.floor(remainingSeconds.value / 60)
  return `${minutes}:${String(remainingSeconds.value % 60).padStart(2, '0')}`
})
const paymentWindowOpen = computed(() => state.value === 'pending' && remainingSeconds.value > 0)
const checkoutTarget = computed(() => ({ path: '/checkout', query: { order: orderNo.value } }))
const title = computed(() => {
  if (state.value === 'closed') return 'Payment window closed'
  if (state.value === 'error') return 'Payment status unavailable'
  if (state.value === 'loading') return 'Checking payment window'
  return 'Payment was interrupted'
})

async function loadPayment() {
  const userId = await session.requireSignIn()
  if (!userId) return
  try {
    const reference = orderNo.value
    const result = await api.getOrderPayment(reference)
    if (orderNo.value !== reference || session.userId.value !== userId) return
    if (result.order_no !== reference) throw new Error('Payment status is temporarily unavailable.')
    payment.value = result
    if (result.payment_cancellation_pending || customerPaymentResultState(result) !== 'pending') {
      await navigateTo(`/orders/${encodeURIComponent(orderNo.value)}/payment/result`, { replace: true })
      return
    }
    const expiresAt = customerPaymentDeadline(result.expires_at)
    if (!customerCanPayOrder(result) || !Number.isFinite(expiresAt) || expiresAt <= Date.now()) {
      if (result.status !== 'PENDING_PAYMENT') checkoutSession.clear(orderNo.value)
      state.value = 'closed'
      message.value = 'The reserved payment window has closed.'
      return
    }
    state.value = 'pending'
    message.value = 'You can return to checkout while the window remains open.'
  } catch (error: unknown) {
    state.value = 'error'
    message.value = customerRequestMessage(error, 'Payment status is temporarily unavailable.')
  }
}

onMounted(() => {
  clockTimer = setInterval(() => { now.value = Date.now() }, 1000)
  void loadPayment()
})
onBeforeUnmount(() => { if (clockTimer) clearInterval(clockTimer) })
</script>

<template>
  <main class="cancelled-page">
    <StoreHeader />
    <section class="cancelled-band" aria-live="polite" :aria-busy="state === 'loading'">
      <div class="store-container cancelled-layout">
        <div>
          <p class="store-eyebrow">Payment return</p>
          <h1>{{ title }}</h1>
          <p class="cancelled-message">{{ message || 'We are checking the payment window.' }}</p>
          <div class="cancelled-reference"><span>Order</span><strong>{{ orderNo }}</strong></div>
          <p v-if="paymentWindowOpen" class="cancelled-deadline">Payment reserved for {{ remainingLabel }}</p>
          <div class="cancelled-actions">
            <NuxtLink v-if="paymentWindowOpen" class="editorial-button" :to="checkoutTarget">Return to checkout</NuxtLink>
            <NuxtLink class="outline-button" :to="`/orders/${encodeURIComponent(orderNo)}`">View order</NuxtLink>
          </div>
        </div>
        <div class="cancelled-visual" aria-hidden="true"><span>Held</span><b>P°</b></div>
      </div>
    </section>
    <StoreFooter />
  </main>
</template>

<style scoped>
.cancelled-page { background: #fbf7f5; }
.cancelled-band { border-bottom: 1px solid #e6d9cb; background: #f3e9e8; }
.cancelled-layout { min-height: 540px; display: grid; grid-template-columns: minmax(0, 1.15fr) minmax(300px, .85fr); gap: 60px; }
.cancelled-layout > div:first-child { display: flex; justify-content: center; flex-direction: column; padding: 60px 0; }
.cancelled-layout h1 { font-family: 'Playfair Display', Georgia, serif; font-size: clamp(38px, 5vw, 62px); margin: 10px 0 18px; }
.cancelled-message { max-width: 520px; margin: 0; color: #6d6459; line-height: 1.7; }
.cancelled-reference { width: fit-content; display: flex; align-items: center; gap: 16px; margin-top: 22px; padding: 11px 14px; border-left: 3px solid #6b1721; background: rgba(255,255,255,.55); }
.cancelled-reference span { color: #6d6459; font-size: 11px; letter-spacing: .12em; text-transform: uppercase; }
.cancelled-deadline { margin-top: 10px !important; color: #6b1721 !important; }
.cancelled-actions { display: flex; gap: 14px; margin-top: 26px; }
.cancelled-visual { position: relative; min-height: 540px; overflow: hidden; background: linear-gradient(180deg, rgba(36,29,33,.05), rgba(36,29,33,.52)), url('/lingerie/lace-black.jpg') center / cover; }
.cancelled-visual::after { position: absolute; inset: 18px; border: 1px solid rgba(255,255,255,.4); content: ''; }
.cancelled-visual span, .cancelled-visual b { position: absolute; color: #fff; }
.cancelled-visual span { top: 30px; left: 32px; font-size: 11px; letter-spacing: .16em; text-transform: uppercase; }
.cancelled-visual b { right: 32px; bottom: 24px; color: #f3d4cf; font-family: 'Playfair Display', Georgia, serif; font-size: 38px; }
.editorial-button, .outline-button { display: inline-flex; align-items: center; justify-content: center; min-height: 44px; padding: 0 20px; font-size: 11px; letter-spacing: .1em; text-transform: uppercase; text-decoration: none; }
.editorial-button { border: 0; background: #6b1721; color: #f7f1e7; }
.outline-button { border: 1px solid #241d21; background: transparent; color: #241d21; }
button:focus-visible, a:focus-visible { outline: 2px solid #6b1721; outline-offset: 2px; }
@media (max-width: 780px) { .cancelled-layout { display: block; } .cancelled-visual { min-height: 220px; } }
</style>
