<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import type { CustomerOrder, CustomerOrderPayment } from '~/types/customer-account'
import { customerRequestMessage, useCustomerAccountApi } from '~/composables/useCustomerAccountApi'
import { customerPaymentResultState, parseProductSnapshot } from '~/utils/customer-display'
import { customerOrderPaymentProvider } from '~/utils/customer-payment'

definePageMeta({ middleware: ['customer-auth'], key: route => String(route.params.orderNo) })

type ResultState = 'loading' | 'verifying' | 'error' | ReturnType<typeof customerPaymentResultState>

const MAX_VERIFICATION_ATTEMPTS = 15
const VERIFICATION_DELAY_MS = 2000
const route = useRoute()
const api = useCustomerAccountApi()
const session = useCustomerSession()
const checkoutSession = useOrderCheckoutSession()
const { formatDate, formatMoney } = useStorefrontI18n()

useHead(() => ({
  title: 'Payment result',
  meta: [{ name: 'robots', content: 'noindex' }]
}))

const order = ref<CustomerOrder | null>(null)
const state = ref<ResultState>('loading')
const message = ref('')
const attempts = ref(0)
const isPolling = ref(false)
let verificationTimer: ReturnType<typeof setTimeout> | null = null
let disposed = false

const orderNo = computed(() => String(route.params.orderNo || '').trim())
const providerName = computed(() => order.value ? (customerOrderPaymentProvider(order.value) === 'alipay' ? 'Alipay' : 'Card payment') : '')
const itemCount = computed(() => (order.value?.items || []).reduce((total, item) => total + item.quantity, 0))
const firstItem = computed(() => order.value?.items[0] ? parseProductSnapshot(order.value.items[0].product_snapshot) : null)
const title = computed(() => {
  if (state.value === 'success') return 'Payment confirmed'
  if (state.value === 'failed') return 'Payment was not completed'
  if (state.value === 'pending' || state.value === 'verifying') return 'Payment is updating'
  if (state.value === 'processing') return 'Payment processing'
  if (state.value === 'refunding') return 'Refund in progress'
  if (state.value === 'refunded') return 'Refund complete'
  if (state.value === 'refundFailed') return 'Refund failed'
  if (state.value === 'partiallyRefunded') return 'Partial refund recorded'
  if (state.value === 'error') return 'Status unavailable'
  return 'Checking payment'
})

function applyPaymentState(payment: Pick<CustomerOrderPayment, 'status' | 'payment_status' | 'payment_cancellation_pending'>) {
  if (order.value) {
    order.value.status = payment.status
    order.value.payment_status = payment.payment_status
    order.value.payment_cancellation_pending = payment.payment_cancellation_pending
  }
  const nextState = customerPaymentResultState(payment)
  if (nextState === 'pending') {
    state.value = 'verifying'
    message.value = 'The provider has not returned a final response yet.'
    return false
  }
  if (payment.status !== 'PENDING_PAYMENT') checkoutSession.clear(orderNo.value)
  state.value = nextState
  message.value = nextState === 'success' ? 'Your payment has been confirmed.' : 'A payment decision has been recorded.'
  return nextState !== 'processing' || payment.status !== 'PENDING_PAYMENT'
}

function scheduleVerification() {
  if (verificationTimer) clearTimeout(verificationTimer)
  verificationTimer = setTimeout(() => { void verifyPayment() }, VERIFICATION_DELAY_MS)
}

async function verifyPayment() {
  if (verificationTimer) { clearTimeout(verificationTimer); verificationTimer = null }
  if (disposed || !isPolling.value) return
  const customerId = session.userId.value
  if (state.value !== 'processing') state.value = 'verifying'
  attempts.value += 1
  try {
    const payment = await api.getOrderPayment(orderNo.value)
    if (disposed || session.userId.value !== customerId) return
    if (payment.order_no !== orderNo.value) throw new Error('Payment record does not match this order.')
    if (applyPaymentState(payment)) {
      isPolling.value = false
      if (customerPaymentResultState(payment) === 'success' && order.value && !order.value.paid_at) {
        const confirmed = await api.getOrder(orderNo.value).catch(() => null)
        if (!disposed && session.userId.value === customerId && confirmed) order.value.paid_at = confirmed.paid_at
      }
      return
    }
    if (attempts.value < MAX_VERIFICATION_ATTEMPTS) { scheduleVerification(); return }
    isPolling.value = false
    if (state.value !== 'processing') { state.value = 'pending'; message.value = 'Verification paused. Check again shortly.' }
  } catch (error: unknown) {
    if (disposed || session.userId.value !== customerId) return
    isPolling.value = false
    state.value = 'error'
    message.value = customerRequestMessage(error, 'Payment status is temporarily unavailable.')
  }
}

async function loadResult() {
  const userId = await session.requireSignIn()
  if (!userId || disposed) return
  state.value = 'loading'
  message.value = ''
  try {
    const orderResult = await api.getOrder(orderNo.value)
    if (disposed || session.userId.value !== userId) return
    if (orderResult.order_no !== orderNo.value) throw new Error('Payment record does not match this order.')
    order.value = orderResult
    if (applyPaymentState(orderResult)) return
    isPolling.value = true
    await verifyPayment()
  } catch (error: unknown) {
    if (disposed || session.userId.value !== userId) return
    state.value = 'error'
    message.value = customerRequestMessage(error, 'Payment result could not be loaded.')
  }
}

function retryVerification() {
  if (isPolling.value) return
  attempts.value = 0
  message.value = ''
  if (!order.value) { void loadResult(); return }
  isPolling.value = true
  void verifyPayment()
}

onMounted(() => { void loadResult() })
onBeforeUnmount(() => {
  disposed = true
  if (verificationTimer) clearTimeout(verificationTimer)
})
</script>

<template>
  <main class="result-page">
    <StoreHeader />
    <section class="result-band" aria-live="polite" :aria-busy="state === 'loading' || state === 'verifying'">
      <div class="store-container result-layout">
        <div class="result-copy">
          <p class="store-eyebrow">{{ state === 'success' ? 'Confirmed' : 'Payment status' }}</p>
          <h1>{{ title }}</h1>
          <p class="result-message">{{ message || 'We are checking the payment provider.' }}</p>
          <div v-if="order" class="result-reference"><span>Order</span><strong>{{ order.order_no }}</strong></div>
          <div v-if="state === 'error'" class="result-actions"><button class="editorial-button" type="button" @click="retryVerification">Check again</button>
            <NuxtLink class="outline-button" to="/account/orders">View orders</NuxtLink></div>
          <div v-else-if="order" class="result-actions">
            <NuxtLink class="editorial-button" :to="`/orders/${encodeURIComponent(orderNo)}`">View order</NuxtLink>
            <NuxtLink class="outline-button" to="/account/orders">All orders</NuxtLink>
          </div>
        </div>
        <aside v-if="order" class="result-summary">
          <p class="store-eyebrow">Receipt</p>
          <h2>{{ firstItem?.name || 'Pelissa order' }}</h2>
          <p class="receipt-copy">{{ itemCount }} pieces · {{ providerName }} · {{ order.currency }}</p>
          <dl><div><dt>Payment</dt><dd>{{ order.payment_status.replaceAll('_', ' ').toLowerCase() }}</dd></div>
            <div><dt>Order status</dt><dd>{{ order.status.replaceAll('_', ' ').toLowerCase() }}</dd></div>
            <div><dt>Total</dt><dd>{{ formatMoney(order.total_amount, order.currency) }}</dd></div>
            <div><dt>Placed</dt><dd>{{ formatDate(order.created_at, 'long') }}</dd></div></dl>
          <NuxtLink class="panel-link" :to="`/orders/${encodeURIComponent(orderNo)}`">Full order record</NuxtLink>
        </aside>
        <div v-else class="result-skeleton" />
      </div>
    </section>
    <StoreFooter />
  </main>
</template>

<style scoped>
.result-page { background: #fbf7f5; }
.result-band { min-height: 620px; display: flex; align-items: center; border-bottom: 1px solid #e6d9cb; background: #f3e9e8; }
.result-layout { width: 100%; display: grid; grid-template-columns: minmax(0, 1.15fr) minmax(300px, .85fr); gap: 60px; align-items: center; }
.result-copy h1 { font-family: 'Playfair Display', Georgia, serif; font-size: clamp(40px, 5.5vw, 66px); margin: 12px 0 18px; }
.result-message { max-width: 520px; margin: 0; color: #6d6459; line-height: 1.7; }
.result-reference { width: fit-content; display: flex; align-items: center; gap: 18px; margin-top: 24px; padding: 12px 15px; border-left: 3px solid #6b1721; background: rgba(255,255,255,.55); }
.result-reference span { color: #6d6459; font-size: 11px; text-transform: uppercase; letter-spacing: .12em; }
.result-actions { display: flex; gap: 14px; margin-top: 28px; }
.result-summary { border: 1px solid #e6d9cb; background: #fffaf3; padding: 28px; }
.result-summary p { margin: 0; color: #6b1721; font-size: 10px; letter-spacing: .18em; text-transform: uppercase; }
.result-summary h2 { font-family: 'Playfair Display', Georgia, serif; font-size: 30px; margin: 8px 0; }
.receipt-copy { margin-bottom: 20px !important; color: #6d6459 !important; font-size: 12px !important; letter-spacing: normal !important; text-transform: none !important; }
.result-summary dl { display: grid; gap: 12px; margin: 0 0 20px; }
.result-summary dl div { display: flex; justify-content: space-between; gap: 12px; }
.result-summary dt { color: #6d6459; } .result-summary dd { margin: 0; font-weight: 600; }
.panel-link { color: #6b1721; }
.editorial-button, .outline-button { display: inline-flex; align-items: center; justify-content: center; min-height: 44px; padding: 0 20px; font-size: 11px; letter-spacing: .1em; text-transform: uppercase; text-decoration: none; }
.editorial-button { border: 0; background: #6b1721; color: #f7f1e7; }
.outline-button { border: 1px solid #6b1721; background: transparent; color: #6b1721; }
.result-skeleton { height: 340px; border: 1px solid #e6d9cb; background: linear-gradient(90deg, #ece4d8, #f8f3ea, #ece4d8); animation: shimmer 1.3s infinite; }
@keyframes shimmer { 50% { opacity: .6; } }
button:focus-visible, a:focus-visible { outline: 2px solid #6b1721; outline-offset: 2px; }
@media (max-width: 860px) { .result-layout { grid-template-columns: 1fr; gap: 34px; } }
</style>
