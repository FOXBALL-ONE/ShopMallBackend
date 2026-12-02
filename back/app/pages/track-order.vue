<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import type { CustomerShipment } from '~/types/customer-account'
import { customerRequestDetails, customerRequestMessage, useCustomerAccountApi } from '~/composables/useCustomerAccountApi'
import { customerStatusTone } from '~/utils/customer-display'
import { useCustomerSession } from '~/composables/useCustomerSession'
import { useStorefrontI18n } from '~/composables/useStorefrontI18n'

const accountApi = useCustomerAccountApi()
const session = useCustomerSession()
const router = useRouter()
const { formatDate, orderStatusLabel } = useStorefrontI18n()
const form = reactive({ orderNo: '', carrier: '', trackingNo: '' })
const orderResult = ref<CustomerShipment[] | null>(null)
const anonymousResult = ref<CustomerShipment | null>(null)
const isSubmitting = ref(false)
const resultMessage = ref('')
const requestError = ref('')
const mode = ref<'order' | 'tracking' | null>(null)

const isAuthenticated = computed(() => session.isAuthenticated.value)
const sortedAnonymousTracks = computed(() => [...(anonymousResult.value?.tracks || [])].sort((left, right) => new Date(right.occurred_at).getTime() - new Date(left.occurred_at).getTime()))

function resetResult() {
  orderResult.value = null
  anonymousResult.value = null
  resultMessage.value = ''
  requestError.value = ''
}
function orderNoPattern(value: string) {
  return /^[A-Za-z0-9][A-Za-z0-9-]{3,39}$/.test(value)
}
async function submitOrderLookup() {
  const orderNo = form.orderNo.trim()
  resetResult()
  if (!orderNoPattern(orderNo)) {
    requestError.value = 'Order number must start with a letter or number and contain 4 to 40 letters, numbers or hyphens.'
    return
  }
  if (!isAuthenticated.value) {
    await router.push({ path: '/login', query: { redirect: `/orders/${encodeURIComponent(orderNo)}` } })
    return
  }
  mode.value = 'order'
  isSubmitting.value = true
  try {
    const shipments = await accountApi.getShipments(orderNo)
    orderResult.value = shipments.list || []
    if (!orderResult.value.length) resultMessage.value = 'No shipments are attached to this order yet.'
  } catch (error: unknown) {
    const failure = customerRequestDetails(error, 'Order tracking is temporarily unavailable.')
    if (failure.status === 404) requestError.value = 'That order number was not found.'
    else requestError.value = failure.message
  } finally {
    isSubmitting.value = false
  }
}
async function submitTrackingLookup() {
  const carrier = form.carrier.trim()
  const trackingNo = form.trackingNo.trim()
  resetResult()
  if (!carrier || !trackingNo) {
    requestError.value = 'Enter both carrier code and tracking number.'
    return
  }
  if (!isAuthenticated.value) {
    await router.push({ path: '/login', query: { redirect: '/track-order' } })
    return
  }
  mode.value = 'tracking'
  isSubmitting.value = true
  try {
    anonymousResult.value = await accountApi.trackShipment(carrier, trackingNo)
    if (anonymousResult.value.status === 'DELETED') {
      anonymousResult.value = null
      resultMessage.value = 'This tracking record is no longer available.'
    }
  } catch (error: unknown) {
    const failure = customerRequestDetails(error, 'Tracking lookup is temporarily unavailable.')
    if (failure.status === 404) requestError.value = 'No shipment matches this carrier code and tracking number.'
    else requestError.value = failure.message
  } finally {
    isSubmitting.value = false
  }
}

onMounted(() => {
  if (isAuthenticated.value) mode.value = 'order'
})

useHead(() => ({ title: 'Track your order | Pelissa', meta: [{ name: 'description', content: 'Follow order shipments with your order number or carrier tracking details.' }] }))
</script>

<template>
  <main class="store-page track-page" :aria-busy="isSubmitting">
    <HelpCenterShell eyebrow="Order visibility" title="Follow your parcel" intro="Signed-in customers can trace an order directly; use the carrier and tracking number from your dispatch email after signing in." index="02">
      <div class="lookup-layout">
        <section class="lookup-panel">
          <p class="store-eyebrow">Order lookup</p>
          <h2>Enter your order number</h2>
          <p class="lookup-copy">Order tracking opens every shipment attached to the order.</p>
          <form class="lookup-form" @submit.prevent="submitOrderLookup">
            <label for="lookup-order-number">Order number</label>
            <div class="input-row"><input id="lookup-order-number" v-model="form.orderNo" type="text" autocomplete="off" :placeholder="isAuthenticated ? '261202143015000123AB12CD34' : 'Sign in to continue'" :aria-invalid="Boolean(requestError)"><button class="store-button" type="submit"><UIcon name="i-lucide-arrow-right" /> Continue</button></div>
            <p class="field-hint">4–40 letters, numbers or hyphens. Anonymous visitors are asked to sign in first.</p>
          </form>
        </section>
        <aside class="lookup-side"><div class="side-mark">02</div><h3>Carrier tracking</h3><p>Lost the order number? Use the carrier code and tracking number from your dispatch email.</p><NuxtLink class="text-link" to="/account/orders">View orders <UIcon name="i-lucide-arrow-up-right" /></NuxtLink></aside>
      </div>

      <section class="anonymous-panel">
        <div><p class="store-eyebrow">Carrier tracking</p><h2>Find by tracking number</h2><p>Sign in to look up a shipment belonging to your account.</p></div>
        <form class="tracking-form" @submit.prevent="submitTrackingLookup">
          <label><span>Carrier code</span><select v-model="form.carrier" required><option disabled value="">Select a carrier</option><option v-for="code in ['manual', '4px', 'yunexpress', '17track']" :key="code" :value="code">{{ code }}</option></select></label>
          <label><span>Tracking number</span><input v-model="form.trackingNo" type="text" autocomplete="off" placeholder="Carrier reference"></label>
          <button class="store-button" type="submit"><UIcon :name="isSubmitting ? 'i-lucide-loader-circle' : 'i-lucide-package-search'" :class="{ 'is-spinning': isSubmitting }" />{{ isSubmitting ? 'Looking up…' : 'Find shipment' }}</button>
        </form>
      </section>

      <div v-if="isSubmitting" class="result-state" aria-live="polite"><UIcon name="i-lucide-loader-circle" class="is-spinning" /> Preparing tracking details…</div>
      <div v-else-if="requestError" class="result-state error" role="alert"><UIcon name="i-lucide-circle-alert" />{{ requestError }}</div>
      <div v-else-if="resultMessage" class="result-state" role="status"><UIcon name="i-lucide-inbox" />{{ resultMessage }}</div>

      <section v-else-if="mode === 'order' && orderResult?.length" class="order-results" aria-label="Order shipments">
        <article v-for="shipment in orderResult" :key="shipment.shipment_no" class="shipment-card">
          <div><p class="shipment-index">{{ shipment.shipment_no }}</p><h3>{{ orderStatusLabel(shipment.status) }}</h3><p v-if="shipment.last_track_status">{{ shipment.last_track_status }}<span v-if="shipment.last_track_location"> · {{ shipment.last_track_location }}</span></p></div>
          <div class="shipment-side"><span class="status-pill" :class="`tone-${customerStatusTone(shipment.status)}`">{{ orderStatusLabel(shipment.status) }}</span><p><strong>{{ shipment.carrier || 'Carrier pending' }}</strong><span>{{ shipment.tracking_no || 'Tracking not assigned' }}</span></p><a v-if="shipment.tracking_url" :href="shipment.tracking_url" target="_blank" rel="noreferrer">Open carrier <UIcon name="i-lucide-arrow-up-right" /></a></div>
        </article>
      </section>

      <section v-else-if="mode === 'tracking' && anonymousResult" class="anonymous-result">
        <header><p class="shipment-index">{{ anonymousResult.shipment_no }}</p><h2>{{ orderStatusLabel(anonymousResult.status) }}</h2><p>{{ anonymousResult.last_track_status || 'No carrier scans yet.' }}<span v-if="anonymousResult.last_track_location"> · {{ anonymousResult.last_track_location }}</span></p><span class="status-pill" :class="`tone-${customerStatusTone(anonymousResult.status)}`">{{ orderStatusLabel(anonymousResult.status) }}</span></header>
        <div class="timeline">
          <article v-for="(track, index) in sortedAnonymousTracks" :key="track.carrier_event_id || `${track.occurred_at}-${index}`"><div class="rail"><span :class="{ current: index === 0 }" /></div><div><div class="event-top"><strong>{{ orderStatusLabel(track.normalized_status || track.status_code) }}</strong><time>{{ formatDate(track.occurred_at, 'long') }}</time></div><p>{{ track.description || 'Carrier update.' }}</p><span v-if="track.location"><UIcon name="i-lucide-map-pin" />{{ track.location }}</span></div></article>
        </div>
        <div v-if="!sortedAnonymousTracks.length" class="result-state"><UIcon name="i-lucide-hourglass" /> No carrier scans are available yet.</div>
      </section>

      <div class="lookup-help-grid">
        <article><UIcon name="i-lucide-mail-check" /><h3>Check dispatch email</h3><p>Carrier code and tracking number are included once the label is created.</p></article>
        <article><UIcon name="i-lucide-package-search" /><h3>Order-linked detail</h3><p>Order lookup exposes item allocation and all parcel journeys.</p></article>
        <article><UIcon name="i-lucide-message-circle-question" /><h3>Need help?</h3><p>Support can merge tracking evidence to your private request.</p></article>
      </div>
    </HelpCenterShell>
  </main>
</template>

<style scoped>
.track-page { color: var(--store-ink); background: var(--store-paper); }
.lookup-layout { display: grid; grid-template-columns: minmax(0, 1.45fr) minmax(240px, .55fr); gap: 14px; }
.lookup-panel { padding: 36px; border: 1px solid var(--store-line); background: #fffdfb; }
.lookup-panel h2 { margin: 0; font-family: 'Playfair Display', Georgia, serif; font-size: clamp(34px, 4vw, 53px); font-weight: 500; letter-spacing: -.04em; line-height: 1; }
.lookup-copy { max-width: 600px; margin: 15px 0 30px; color: var(--store-muted); font-size: 13px; line-height: 1.65; }
.lookup-form label { display: block; margin-bottom: 8px; color: var(--store-ink); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .08em; text-transform: uppercase; }
.input-row { display: flex; gap: 10px; }
.input-row input { min-width: 0; flex: 1; height: 48px; padding: 0 14px; border: 1px solid var(--store-line); color: var(--store-ink); background: var(--store-paper); font-family: 'DM Mono', monospace; font-size: 12px; letter-spacing: .05em; }
.input-row input:focus { outline: 0; border-color: var(--store-wine); box-shadow: 0 0 0 3px rgba(154,64,85,.11); }
.input-row .store-button { flex: 0 0 auto; }
.field-hint { margin: 10px 0 0; color: var(--store-muted); font-size: 10px; line-height: 1.5; }
.lookup-side { padding: 32px 27px; color: #fff; background: var(--store-ink); }
.side-mark { color: var(--store-blush); font-family: 'DM Mono', monospace; font-size: 10px; letter-spacing: .1em; }
.lookup-side h3 { margin: 55px 0 13px; font-family: 'Playfair Display', Georgia, serif; font-size: 31px; font-weight: 500; line-height: 1.05; }
.lookup-side p { margin: 0 0 28px; color: #c9bfc2; font-size: 12px; line-height: 1.65; }
.text-link { display: inline-flex; align-items: center; gap: 5px; color: var(--store-blush); font-family: 'DM Mono', monospace; font-size: 9px; text-decoration: none; text-transform: uppercase; }
.text-link:hover { color: #fff; }
.anonymous-panel { display: grid; grid-template-columns: minmax(0, .8fr) minmax(0, 1.2fr); gap: 27px; margin-top: 14px; padding: 24px; border: 1px solid var(--store-line); background: rgba(255,255,255,.64); }
.anonymous-panel h2 { margin: 0; font-family: 'Playfair Display', Georgia, serif; font-size: 29px; font-weight: 500; letter-spacing: -.035em; line-height: 1; }
.anonymous-panel > div:first-child p:last-child { max-width: 330px; margin: 10px 0 0; color: var(--store-muted); font-size: 11px; line-height: 1.55; }
.anonymous-panel code { padding: 2px 5px; color: var(--store-wine); background: rgba(154,64,85,.09); font-size: 10px; }
.tracking-form { display: grid; grid-template-columns: minmax(100px, .55fr) minmax(150px, 1fr) auto; align-items: end; gap: 12px; }
.tracking-form label { display: flex; flex-direction: column; gap: 7px; color: var(--store-ink); font-size: 10px; font-weight: 600; }
.tracking-form span { color: var(--store-muted); font-family: 'DM Mono', monospace; font-size: 8px; letter-spacing: .07em; text-transform: uppercase; font-weight: 400; }
.tracking-form input { width: 100%; min-height: 42px; box-sizing: border-box; padding: 0 11px; border: 1px solid var(--store-line); outline: 0; color: var(--store-ink); background: rgba(251,247,245,.86); font-size: 11px; }
.tracking-form input:focus { border-color: var(--store-wine); box-shadow: 0 0 0 3px rgba(154,64,85,.1); }
.result-state { display: flex; align-items: center; gap: 9px; min-height: 90px; margin-top: 14px; padding: 20px; color: var(--store-muted); border: 1px solid var(--store-line); background: rgba(255,255,255,.56); font-size: 12px; }
.result-state.error { color: var(--store-wine-dark); background: #f7e9e7; }
.result-state .iconify { width: 18px; height: 18px; flex: 0 0 auto; }
.order-results { display: grid; gap: 12px; margin-top: 14px; }
.shipment-card { display: grid; grid-template-columns: minmax(0,1fr) minmax(230px,.45fr); gap: 22px; padding: 22px; border: 1px solid var(--store-line); background: rgba(255,255,255,.64); }
.shipment-index { margin: 0; color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .1em; text-transform: uppercase; }
.shipment-card h3 { margin: 10px 0 7px; font-family: 'Playfair Display', Georgia, serif; font-size: clamp(26px,3vw,38px); font-weight: 500; }
.shipment-card p:not(.shipment-index) { margin: 0; color: var(--store-muted); font-size: 11px; }
.shipment-side { display: flex; align-items: flex-end; flex-direction: column; gap: 12px; }
.status-pill { padding: 5px 7px; color: #98663d; background: #fbf1e5; border: 1px solid currentColor; font-family: 'DM Mono', monospace; font-size: 8px; letter-spacing: .07em; text-transform: uppercase; }
.status-pill.tone-success { color: #4e654d; background: #edf2e7; }
.status-pill.tone-accent { color: #596c82; background: #edf2f7; }
.status-pill.tone-muted { color: var(--store-muted); background: #efebea; }
.shipment-side p strong { display: block; font-size: 11px; }
.shipment-side p span { display: block; margin-top: 4px; color: var(--store-muted); font-size: 10px; }
.shipment-side a { display: inline-flex; align-items: center; gap: 5px; color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 8px; text-decoration: none; text-transform: uppercase; }
.shipment-side a:hover { color: var(--store-ink); }
.anonymous-result { margin-top: 14px; padding: 25px; border: 1px solid var(--store-line); background: #fffdfb; }
.anonymous-result header { position: relative; padding-bottom: 25px; border-bottom: 1px solid var(--store-line); }
.anonymous-result header h2 { margin: 10px 0 0; font-family: 'Playfair Display', Georgia, serif; font-size: clamp(30px,4vw,48px); font-weight: 500; letter-spacing: -.045em; }
.anonymous-result header p { margin: 10px 0 0; color: var(--store-muted); font-size: 11px; }
.anonymous-result header .status-pill { position: absolute; top: 0; right: 0; }
.timeline { display: flex; flex-direction: column; margin-top: 25px; }
.timeline article { display: grid; grid-template-columns: 25px minmax(0,1fr); gap: 12px; min-height: 79px; }
.rail { position: relative; display: flex; justify-content: center; }
.rail::before { position: absolute; top: 0; bottom: -1px; width: 1px; background: var(--store-line); content: ''; }
.timeline article:last-child .rail::before { bottom: 50%; }
.rail span { position: relative; z-index: 1; width: 9px; height: 9px; margin-top: 5px; border: 2px solid var(--store-paper); border-radius: 50%; background: var(--store-muted); box-shadow: 0 0 0 1px var(--store-muted); }
.rail span.current { width: 11px; height: 11px; margin-top: 4px; background: var(--store-wine); box-shadow: 0 0 0 1px var(--store-wine), 0 0 0 5px rgba(154,64,85,.12); }
.event-top { display: flex; align-items: baseline; justify-content: space-between; gap: 12px; }
.event-top strong { color: var(--store-ink); font-size: 12px; font-weight: 600; }
.event-top time { color: var(--store-muted); font-family: 'DM Mono', monospace; font-size: 8px; text-align: right; }
.timeline p { margin: 6px 0 0; color: var(--store-muted); font-size: 10px; line-height: 1.5; }
.timeline > div > span { display: inline-flex; align-items: center; gap: 5px; margin-top: 7px; color: var(--store-wine); font-size: 9px; }
.lookup-help-grid { display: grid; grid-template-columns: repeat(3, 1fr); gap: 14px; margin-top: 14px; }
.lookup-help-grid article { padding: 24px; border: 1px solid var(--store-line); background: rgba(241,232,231,.35); }
.lookup-help-grid .iconify { width: 22px; height: 22px; color: var(--store-wine); }
.lookup-help-grid h3 { margin: 24px 0 8px; font-family: 'Playfair Display', Georgia, serif; font-size: 22px; font-weight: 500; }
.lookup-help-grid p { margin: 0; color: var(--store-muted); font-size: 11px; line-height: 1.6; }
.is-spinning { animation: track-spin .8s linear infinite; }
@keyframes track-spin { to { transform: rotate(360deg); } }
.track-page :deep(a:focus-visible), .track-page :deep(button:focus-visible), .track-page :deep(input:focus-visible) { outline: 2px solid var(--store-wine); outline-offset: 2px; }
@media (max-width: 860px) { .lookup-layout, .anonymous-panel, .lookup-help-grid { grid-template-columns: 1fr; } .lookup-panel { padding: 25px 20px; } .lookup-side h3 { margin-top: 35px; } .tracking-form { grid-template-columns: 1fr; } .shipment-card { grid-template-columns: 1fr; } .shipment-side { align-items: flex-start; } }
@media (max-width: 520px) { .input-row { flex-direction: column; } .input-row .store-button { width: 100%; } }
@media (prefers-reduced-motion: reduce) { .is-spinning { animation: none; } }
</style>
