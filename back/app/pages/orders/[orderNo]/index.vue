<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import type { CustomerOrder, CustomerShipment } from '~/types/customer-account'
import { customerRequestMessage, useCustomerAccountApi } from '~/composables/useCustomerAccountApi'
import {
  customerCanPayOrder,
  customerCanRefundOrder,
  customerStatusTone,
  formatAddressLine,
  orderItemCount,
  parseProductSnapshot
} from '~/utils/customer-display'
import { customerCanConfirmShipment, customerOrderFulfillmentStatus, customerOrderMayHaveShipments } from '~/utils/customer-order'
import { customerPaymentDeadline, isMobilePaymentDevice, openCustomerPaymentTab, customerCheckoutTarget, redirectToCustomerPayment } from '~/utils/customer-payment'

definePageMeta({ middleware: ['customer-auth'], key: route => String(route.params.orderNo) })

const route = useRoute()
const api = useCustomerAccountApi()
const session = useCustomerSession()
const toast = useToast()
const { t, formatDate, formatMoney, orderStatusLabel } = useStorefrontI18n()

useHead(() => ({
  title: `Order detail · ${String(route.params.orderNo || '')}`,
  meta: [{ name: 'robots', content: 'noindex' }]
}))

const orderNo = computed(() => String(route.params.orderNo || '').trim())
const order = ref<CustomerOrder | null>(null)
const shipments = ref<CustomerShipment[]>([])
const isLoading = ref(true)
const isRefreshing = ref(false)
const isCancelling = ref(false)
const isCompleting = ref(false)
const isRefundRequesting = ref(false)
const isOpeningPayment = ref(false)
const requestError = ref('')
const shipmentError = ref('')
const cancelFormOpen = ref(false)
const cancelReason = ref('')
const refundFormOpen = ref(false)
const refundReason = ref('')
const refundReasonDetail = ref('')
const deliveryLoading = ref(false)
const deliveryConfirmNo = ref<string | null>(null)
const now = ref(Date.now())
let clockTimer: ReturnType<typeof setInterval> | null = null
let loadVersion = 0
let orderScope = 0
const deliveryKeys = new Map<string, string>()

const fulfillmentStatus = computed(() => order.value ? customerOrderFulfillmentStatus(order.value, shipments.value) : null)
const isClosed = computed(() => ['CANCELLED', 'REFUNDED', 'DELETED'].includes(fulfillmentStatus.value || ''))
const remainingSeconds = computed(() => {
  const deadline = customerPaymentDeadline(order.value?.expires_at)
  return Number.isFinite(deadline) ? Math.max(0, Math.ceil((deadline - now.value) / 1000)) : null
})
const deadlineLabel = computed(() => {
  if (remainingSeconds.value === null) return ''
  const minutes = Math.floor(remainingSeconds.value / 60)
  return `${minutes}:${String(remainingSeconds.value % 60).padStart(2, '0')}`
})
const isPaymentExpired = computed(() => customerCanPayOrder(order.value) && remainingSeconds.value !== null && remainingSeconds.value <= 0)
const canCancel = computed(() => customerCanPayOrder(order.value))
const canComplete = computed(() => order.value?.status === 'DELIVERED')
const autoReceiptMessage = computed(() => {
  const currentOrder = order.value
  if (!currentOrder?.auto_receipt_earliest_at) return ''
  const earliestAt = new Date(`${currentOrder.auto_receipt_earliest_at}Z`)
  if (Number.isNaN(earliestAt.getTime())) return ''
  if (currentOrder.auto_receipt_waiting_reason === 'AFTER_SALES') return t('orderDetail.autoReceiptWaitingAfterSales')
  if (currentOrder.auto_receipt_waiting_reason === 'DELIVERY' && earliestAt.getTime() <= now.value) {
    return t('orderDetail.autoReceiptWaitingDelivery')
  }
  return t('orderDetail.autoReceiptEarliest', { date: formatDate(earliestAt, 'long') })
})
const canRequestRefund = computed(() => customerCanRefundOrder(order.value) && !order.value?.shipped_at
  && !shipments.value.some(shipment => shipment.shipped_at || shipment.delivered_at))
const actionsBusy = computed(() => isLoading.value || isRefreshing.value || isCancelling.value || isCompleting.value
  || isRefundRequesting.value || isOpeningPayment.value)

function itemDisplay(item: CustomerOrder['items'][number]) {
  return parseProductSnapshot(item.product_snapshot)
}

function safeTrackingUrl(url: string | null | undefined) {
  if (!url) return null
  try { const parsed = new URL(url); return parsed.protocol === 'https:' ? parsed.href : null } catch { return null }
}

function latestTracks(tracks: CustomerShipment['tracks']) {
  return [...tracks].slice(0, 4).reverse()
}

async function loadOrder(showLoading = true) {
  const version = ++loadVersion
  const scope = orderScope
  isLoading.value = showLoading
  isRefreshing.value = !showLoading
  requestError.value = ''
  shipmentError.value = ''
  try {
    const userId = await session.requireSignIn()
    if (!userId || version !== loadVersion || !orderNo.value) return
    const orderResult = await api.getOrder(orderNo.value)
    if (version !== loadVersion || scope !== orderScope) return
    order.value = orderResult
    if (customerOrderMayHaveShipments(orderResult)) {
      try {
        const shipmentResult = await api.getShipments(orderNo.value)
        if (version === loadVersion && scope === orderScope) shipments.value = shipmentResult.list || []
      } catch (error: unknown) {
        shipmentError.value = customerRequestMessage(error, 'Logistics information is temporarily unavailable.')
      }
    } else shipments.value = []
  } catch (error: unknown) {
    if (version === loadVersion && scope === orderScope) requestError.value = customerRequestMessage(error, 'Order could not be loaded.')
  } finally {
    if (version === loadVersion && scope === orderScope) { isLoading.value = false; isRefreshing.value = false }
  }
}

async function openPaymentCheckout() {
  if (!order.value || !customerCanPayOrder(order.value) || isPaymentExpired.value || actionsBusy.value || import.meta.server) return
  const currentOrder = order.value
  const scope = orderScope
  const userId = session.userId.value
  const current = () => scope === orderScope && session.userId.value === userId
  isOpeningPayment.value = true
  requestError.value = ''
  const paymentWindow = openCustomerPaymentTab()
  let paymentOpened = false
  try {
    const payment = await api.getOrderPayment(currentOrder.order_no)
    if (!current()) return
    currentOrder.status = payment.status
    currentOrder.payment_status = payment.payment_status
    currentOrder.expires_at = payment.expires_at
    currentOrder.payment_cancellation_pending = payment.payment_cancellation_pending
    if (!customerCanPayOrder(payment) || !(customerPaymentDeadline(payment.expires_at) > Date.now())) {
      await loadOrder(false)
      return
    }
    const checkout = await api.openOrderCheckout(currentOrder.order_no, isMobilePaymentDevice())
    if (!current()) return
    const target = customerCheckoutTarget(checkout, currentOrder)
    if (!target) throw new Error('Payment provider returned an invalid link.')
    const openedInTab = redirectToCustomerPayment(target, paymentWindow)
    paymentOpened = true
    if (openedInTab) toast.add({ title: 'Payment window opened', description: `Order ${currentOrder.order_no} is waiting for payment.`, color: 'info' })
  } catch (error: unknown) {
    if (current()) requestError.value = customerRequestMessage(error, 'Payment could not be opened.')
  } finally {
    if (!paymentOpened && paymentWindow && !paymentWindow.closed) paymentWindow.close()
    if (scope === orderScope) isOpeningPayment.value = false
  }
}

async function cancelOrder() {
  if (!order.value || !canCancel.value || isCancelling.value) return
  if (import.meta.client && !window.confirm(`Cancel order ${orderNo.value}? This action cannot be undone.`)) return
  isCancelling.value = true
  requestError.value = ''
  try {
    await api.cancelOrder(orderNo.value, cancelReason.value.trim() || undefined)
    await loadOrder(false)
    cancelFormOpen.value = false
    cancelReason.value = ''
  } catch (error: unknown) {
    requestError.value = customerRequestMessage(error, 'Order could not be cancelled.')
  } finally { isCancelling.value = false }
}

async function completeOrder() {
  if (!order.value || !canComplete.value || isCompleting.value) return
  isCompleting.value = true
  requestError.value = ''
  try {
    await api.completeOrder(orderNo.value)
    toast.add({ title: 'Delivery confirmed', description: 'Thank you for completing your order.', color: 'success' })
    await loadOrder(false)
  } catch (error: unknown) {
    requestError.value = customerRequestMessage(error, 'Order could not be completed.')
  } finally { isCompleting.value = false }
}

async function requestRefund() {
  if (!order.value || !canRequestRefund.value || isRefundRequesting.value) return
  isRefundRequesting.value = true
  requestError.value = ''
  try {
    await api.refundOrder(orderNo.value, refundReason.value || undefined, refundReasonDetail.value.trim() || undefined)
    refundFormOpen.value = false
    refundReason.value = ''
    refundReasonDetail.value = ''
    toast.add({ title: 'Refund requested', description: 'The refund request has been submitted.', color: 'success' })
    await loadOrder(false)
  } catch (error: unknown) {
    requestError.value = customerRequestMessage(error, 'Refund could not be requested.')
  } finally { isRefundRequesting.value = false }
}

async function confirmDelivery(shipment: CustomerShipment) {
  if (deliveryLoading.value) return
  const identity = `${shipment.order_no}:${shipment.shipment_no}`
  deliveryConfirmNo.value = shipment.shipment_no
  deliveryLoading.value = true
  try {
    const key = deliveryKeys.get(identity) ?? (import.meta.client && crypto.randomUUID ? crypto.randomUUID() : `delivery-${Date.now()}`)
    deliveryKeys.set(identity, key)
    await api.markShipmentDelivered(shipment.order_no, shipment.shipment_no, key)
    toast.add({ title: 'Parcel delivered', description: `Shipment ${shipment.shipment_no} was marked delivered.`, color: 'success' })
    await loadOrder(false)
  } catch (error: unknown) {
    toast.add({ title: 'Delivery not confirmed', description: customerRequestMessage(error, 'Shipment could not be marked delivered.'), color: 'error' })
  } finally {
    deliveryConfirmNo.value = null
    deliveryLoading.value = false
  }
}

watch(orderNo, () => {
  orderScope += 1
  order.value = null
  shipments.value = []
  isOpeningPayment.value = false
  cancelFormOpen.value = false
  refundFormOpen.value = false
  void loadOrder()
}, { flush: 'sync' })

onMounted(() => {
  clockTimer = setInterval(() => { now.value = Date.now() }, 1000)
  void loadOrder()
})

onBeforeUnmount(() => {
  loadVersion += 1
  orderScope += 1
  if (clockTimer) clearInterval(clockTimer)
})
</script>

<template>
  <main class="order-page">
    <StoreHeader />
    <section class="order-masthead">
      <div class="store-container">
        <nav aria-label="Order breadcrumb"><NuxtLink to="/account/orders">Orders</NuxtLink><span>{{ orderNo }}</span></nav>
        <div v-if="isLoading && !order" class="masthead-skeleton" aria-live="polite" />
        <div v-else-if="order" class="masthead-layout">
          <div><p class="store-eyebrow">{{ orderNo }}</p><h1>Order record</h1>
            <p class="masthead-copy">{{ orderItemCount(order.items) }} pieces · {{ formatDate(order.created_at, 'long') }}</p></div>
          <div>
            <span class="status-pill" :class="`tone-${customerStatusTone(fulfillmentStatus || 'UNKNOWN')}`">{{ orderStatusLabel(fulfillmentStatus || 'UNKNOWN') }}</span>
            <strong>{{ formatMoney(order.total_amount, order.currency) }}</strong>
            <button type="button" :disabled="actionsBusy" @click="loadOrder(false)">
              <UIcon :name="isRefreshing ? 'i-lucide-loader-circle' : 'i-lucide-refresh-cw'" :class="{ spinning: isRefreshing }" /> Refresh
            </button>
          </div>
        </div>
      </div>
    </section>

    <div v-if="requestError" class="store-container editorial-notice" role="alert"><span>{{ requestError }}</span>
      <button type="button" :disabled="actionsBusy" @click="loadOrder(false)">Retry</button></div>

    <section v-if="isLoading && !order" class="store-container detail-loading" aria-live="polite"><div /><div /></section>
    <section v-else-if="!order" class="store-container unavailable" aria-live="polite"><span>404</span><h2>Order unavailable</h2>
      <NuxtLink class="editorial-button" to="/account/orders">Back to orders</NuxtLink></section>

    <template v-else>
      <div v-if="order.status === 'PENDING_PAYMENT' || order.payment_cancellation_pending" class="store-container payment-notice" :class="{ expired: isPaymentExpired }">
        <div><strong v-if="order.payment_cancellation_pending">Payment cancellation processing</strong>
          <strong v-else-if="isPaymentExpired">Payment window closed</strong>
          <strong v-else>Payment reserved for {{ deadlineLabel }}</strong>
          <span>{{ order.payment_cancellation_pending ? 'Refresh for the final state.' : 'Complete payment to secure your selection.' }}</span></div>
        <button v-if="customerCanPayOrder(order) && !isPaymentExpired" type="button" :disabled="actionsBusy" @click="openPaymentCheckout">
          {{ isOpeningPayment ? 'Opening payment…' : 'Continue payment' }}</button>
      </div>

      <div class="store-container detail-layout">
        <div class="detail-main">
          <section class="editorial-panel">
            <header><p>Pieces</p><h2>{{ orderItemCount(order.items) }} items</h2></header>
            <article v-for="item in order.items" :key="item.id" class="order-item">
              <NuxtLink class="item-image" :to="`/product/${item.product_id}`">
                <img v-if="itemDisplay(item).image" :src="itemDisplay(item).image!" :alt="itemDisplay(item).name"><span v-else>P°</span>
              </NuxtLink>
              <div><span>{{ itemDisplay(item).sku || `Product ${item.product_id}` }}</span>
                <NuxtLink :to="`/product/${item.product_id}`">{{ itemDisplay(item).name }}</NuxtLink>
                <small>{{ itemDisplay(item).variant || 'Pelissa piece' }}</small></div>
              <div class="item-quantity"><span>Quantity</span><strong>{{ item.quantity }}</strong></div>
              <div class="item-price"><span>{{ formatMoney(item.unit_price, order.currency) }} each</span><strong>{{ formatMoney(item.line_total, order.currency) }}</strong></div>
            </article>
          </section>

          <section class="editorial-panel">
            <header><p>Delivery</p><h2>Shipping details</h2></header>
            <div class="delivery-grid">
              <div><small>Delivering to</small><strong>{{ order.shipping_address.name }}</strong>
                <p>{{ formatAddressLine({ address_line1: order.shipping_address.address1, address_line2: order.shipping_address.address2, city: order.shipping_address.city, district: order.shipping_address.district, state_or_province: order.shipping_address.state_or_province, postal_code: order.shipping_address.postal_code, country: order.shipping_address.country }) }}</p></div>
              <div><small>Contact</small><strong>{{ order.shipping_address.phone }}</strong><p v-if="order.shipping_address.company">{{ order.shipping_address.company }}</p></div>
              <div v-if="order.client_message"><small>Note</small><p>{{ order.client_message }}</p></div>
            </div>
          </section>

          <section v-if="shipments.length || shipmentError" class="editorial-panel">
            <header><p>Logistics</p><h2>Parcel progress</h2></header>
            <div v-if="shipmentError" class="editorial-notice" role="status">{{ shipmentError }}</div>
            <div v-else-if="!shipments.length" class="empty-state">No parcels yet.</div>
            <article v-for="shipment in shipments" :key="shipment.shipment_no" class="shipment">
              <header><div><small>{{ shipment.carrier }} · {{ shipment.shipment_no }}</small><strong>{{ orderStatusLabel(shipment.status) }}</strong></div>
                <a v-if="safeTrackingUrl(shipment.tracking_url)" :href="safeTrackingUrl(shipment.tracking_url)!" target="_blank" rel="noopener noreferrer">Track</a>
                <button v-if="customerCanConfirmShipment(shipment)" type="button" :disabled="deliveryLoading"
                        @click="deliveryConfirmNo === shipment.shipment_no ? confirmDelivery(shipment) : deliveryConfirmNo = shipment.shipment_no">
                  {{ deliveryConfirmNo === shipment.shipment_no ? 'Confirm' : 'Mark delivered' }}</button></header>
              <dl><div><dt>Tracking number</dt><dd>{{ shipment.tracking_no || 'Pending' }}</dd></div>
                <div><dt>Last location</dt><dd>{{ shipment.last_track_location || 'Updating' }}</dd></div>
                <div><dt>Last update</dt><dd>{{ formatDate(shipment.last_track_at, 'long') }}</dd></div></dl>
              <ol v-if="shipment.tracks.length"><li v-for="track in latestTracks(shipment.tracks)" :key="track.carrier_event_id">
                <strong>{{ track.description || orderStatusLabel(track.normalized_status) }}</strong>
                <small>{{ [track.location, formatDate(track.occurred_at, 'long')].filter(Boolean).join(' · ') }}</small></li></ol>
              <div v-if="deliveryConfirmNo === shipment.shipment_no" class="confirm-warning">
                Confirm only after you receive the parcel.
                <span><button class="outline-button" type="button" @click="deliveryConfirmNo = null">Close</button></span></div>
            </article>
          </section>
        </div>

        <aside class="summary-panel">
          <p class="store-eyebrow">Summary</p><h2>{{ orderStatusLabel(fulfillmentStatus || 'UNKNOWN') }}</h2>
          <dl><div><dt>Items</dt><dd>{{ formatMoney(order.items_subtotal, order.currency) }}</dd></div>
            <div><dt>Delivery</dt><dd>{{ formatMoney(order.shipping_fee, order.currency) }}</dd></div>
            <div><dt>Tax</dt><dd>{{ formatMoney(order.tax_amount, order.currency) }}</dd></div>
            <div class="total"><dt>Total</dt><dd>{{ formatMoney(order.total_amount, order.currency) }}</dd></div></dl>
          <dl class="dates"><div><dt>Order number</dt><dd>{{ order.order_no }}</dd></div>
            <div><dt>Payment status</dt><dd>{{ orderStatusLabel(order.payment_status) }}</dd></div>
            <div><dt>Placed</dt><dd>{{ formatDate(order.created_at, 'long') }}</dd></div>
            <div v-if="order.paid_at"><dt>Paid</dt><dd>{{ formatDate(order.paid_at, 'long') }}</dd></div>
            <div v-if="order.cancelled_at"><dt>Cancelled</dt><dd>{{ formatDate(order.cancelled_at, 'long') }}</dd></div></dl>
          <p v-if="autoReceiptMessage" class="auto-receipt-message">{{ autoReceiptMessage }}</p>
          <div class="summary-actions">
            <NuxtLink v-if="customerCanPayOrder(order)" class="editorial-button" to="/checkout">Checkout</NuxtLink>
            <button v-if="canCancel" class="outline-button" type="button" @click="cancelFormOpen = !cancelFormOpen">Cancel order</button>
            <button v-if="canComplete" class="editorial-button" type="button" :disabled="actionsBusy" @click="completeOrder">Complete order</button>
            <button v-if="canRequestRefund" class="outline-button" type="button" @click="refundFormOpen = !refundFormOpen">Request refund</button>
          </div>
          <div v-if="cancelFormOpen" class="inline-form">
            <label><span>Cancellation reason · optional, max 200</span><textarea v-model="cancelReason" maxlength="200" rows="3" /></label>
            <button class="danger-button" type="button" :disabled="isCancelling" @click="cancelOrder">{{ isCancelling ? 'Cancelling…' : 'Confirm cancellation' }}</button>
          </div>
          <div v-if="refundFormOpen" class="inline-form">
            <label><span>Refund reason</span><input v-model="refundReason" maxlength="80"></label>
            <label><span>Details · optional, max 500</span><textarea v-model="refundReasonDetail" maxlength="500" rows="3" /></label>
            <button class="danger-button" type="button" :disabled="isRefundRequesting" @click="requestRefund">{{ isRefundRequesting ? 'Requesting…' : 'Submit request' }}</button>
          </div>
        </aside>
      </div>
    </template>
    <StoreFooter />
  </main>
</template>

<style scoped>
.order-page { background: #fbf7f5; }
.order-masthead { border-bottom: 1px solid #e6d9cb; background: #f3e9e8; padding: 48px 0; }
.order-masthead nav { display: flex; gap: 10px; align-items: center; color: #6d6459; font-size: 11px; margin-bottom: 20px; }
.order-masthead nav a { color: inherit; text-decoration: none; }
.order-masthead h1 { font-family: 'Playfair Display', Georgia, serif; font-size: clamp(38px, 5vw, 62px); margin: 8px 0; }
.masthead-layout { display: flex; justify-content: space-between; align-items: end; gap: 28px; }
.masthead-copy { margin: 0; color: #6d6459; }
.masthead-layout > div:last-child { display: grid; justify-items: end; gap: 10px; }
.masthead-layout > div:last-child strong { font-size: 22px; }
.masthead-layout > div:last-child button { display: inline-flex; align-items: center; gap: 8px; border: 1px solid #e6d9cb; background: transparent; padding: 8px 14px; }
.status-pill { font-size: 10px; text-transform: uppercase; letter-spacing: .08em; border: 1px solid currentColor; padding: 5px 10px; }
.tone-warm { color: #75511a; } .tone-success { color: #285448; } .tone-accent { color: #3e5968; } .tone-muted { color: #6d6459; }
.editorial-notice { display: flex; align-items: center; justify-content: space-between; gap: 12px; margin-top: 26px; border: 1px solid rgba(107,23,33,.28); background: #fbf4f4; color: #6b1721; padding: 14px 16px; }
.editorial-notice button { border: 1px solid currentColor; background: transparent; padding: 7px 14px; }
.detail-loading { display: grid; grid-template-columns: 1fr 350px; gap: 30px; padding: 55px 0; }
.detail-loading div { height: 400px; background: linear-gradient(90deg, #ece4d8, #f8f3ea, #ece4d8); animation: shimmer 1.3s infinite; }
.unavailable { display: grid; justify-items: center; gap: 14px; padding: 70px 0; text-align: center; }
.unavailable span { color: #6d6459; font-size: 13px; }
.unavailable h2 { font-family: 'Playfair Display', Georgia, serif; font-size: 42px; margin: 0; }
.payment-notice { display: flex; justify-content: space-between; align-items: center; gap: 18px; margin-top: 30px; border: 1px solid rgba(164,111,27,.32); background: #fff8e9; color: #75511a; padding: 18px 20px; }
.payment-notice.expired { border-color: rgba(107,23,33,.3); background: #fbf4f4; color: #6b1721; }
.payment-notice p, .payment-notice span { display: block; margin: 4px 0 0; }
.payment-notice button { min-height: 44px; border: 1px solid #6b1721; background: #6b1721; color: #f7f1e7; padding: 0 20px; }
.detail-layout { display: grid; grid-template-columns: minmax(0, 1fr) 350px; gap: 35px; align-items: start; padding: 42px 0 90px; }
.detail-main { display: grid; gap: 26px; }
.editorial-panel { border: 1px solid #e6d9cb; background: #fffaf3; padding: 28px; }
.editorial-panel header { display: grid; gap: 5px; margin-bottom: 20px; }
.editorial-panel header p, .summary-panel > p { margin: 0; color: #6b1721; font-size: 10px; letter-spacing: .18em; text-transform: uppercase; }
.editorial-panel h2, .summary-panel h2 { font-family: 'Playfair Display', Georgia, serif; font-size: 26px; margin: 0; }
.order-item { display: grid; grid-template-columns: 80px minmax(0, 1fr) auto auto; gap: 18px; align-items: center; border-bottom: 1px solid #e6d9cb; padding-bottom: 18px; margin-bottom: 18px; }
.item-image, .item-image img { width: 80px; height: 100px; display: grid; place-items: center; object-fit: cover; background: #f3e9e8; color: #6d6459; text-decoration: none; }
.order-item span { color: #6d6459; font-size: 11px; }
.order-item a { color: inherit; text-decoration: none; font-family: 'Playfair Display', Georgia, serif; font-size: 20px; }
.order-item small { display: block; color: #6d6459; }
.item-quantity, .item-price { display: grid; justify-items: end; gap: 5px; }
.item-quantity span, .item-price span, .delivery-grid small, .shipment small, dl dt { color: #6d6459; font-size: 11px; }
.delivery-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 24px; }
.delivery-grid p { margin: 6px 0 0; color: #6d6459; }
.shipment { border-top: 1px solid #e6d9cb; padding-top: 18px; margin-top: 18px; }
.shipment header { display: flex; justify-content: space-between; align-items: center; gap: 14px; margin-bottom: 14px; }
.shipment strong { font-size: 14px; }
.shipment header a, .shipment header button { border: 1px solid #6b1721; color: #6b1721; background: transparent; padding: 7px 13px; text-decoration: none; }
.shipment dl { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 14px; margin: 0; }
.shipment dl div { display: grid; gap: 4px; }
.shipment dl dd { margin: 0; }
.shipment ol { list-style: none; margin: 18px 0 0; padding: 0; display: grid; gap: 12px; }
.shipment li { display: grid; gap: 3px; border-left: 2px solid #6b1721; padding-left: 14px; }
.shipment li small { color: #6d6459; }
.confirm-warning { display: flex; justify-content: space-between; align-items: center; gap: 14px; margin-top: 14px; border: 1px solid rgba(107,23,33,.28); background: #fbf4f4; color: #6b1721; padding: 12px 14px; }
.summary-panel { border: 1px solid #e6d9cb; background: #f3e9e8; padding: 28px; position: sticky; top: 24px; }
.summary-panel h2 { margin: 7px 0 22px; }
.summary-panel dl { display: grid; gap: 12px; margin: 0 0 22px; }
.summary-panel dl div { display: flex; justify-content: space-between; gap: 12px; }
.summary-panel dd { margin: 0; font-weight: 600; }
.summary-panel .total { border-top: 1px solid #6b1721; padding-top: 12px; font-size: 17px; }
.summary-panel .dates { color: #6d6459; font-size: 13px; }
.summary-panel .auto-receipt-message { margin: 0 0 16px; color: #6d6459; font-size: 13px; line-height: 1.5; }
.summary-actions { display: grid; gap: 10px; }
.editorial-button, .outline-button, .danger-button { display: inline-flex; align-items: center; justify-content: center; min-height: 44px; padding: 0 18px; font-size: 11px; letter-spacing: .08em; text-transform: uppercase; text-decoration: none; }
.editorial-button { border: 0; background: #6b1721; color: #f7f1e7; }
.outline-button { border: 1px solid #6b1721; background: transparent; color: #6b1721; }
.danger-button { border: 1px solid #9b2c2c; background: #9b2c2c; color: #fff; }
.inline-form { display: grid; gap: 12px; margin-top: 18px; }
.inline-form label span { display: block; margin-bottom: 6px; color: #6d6459; font-size: 12px; }
.inline-form textarea, .inline-form input { width: 100%; box-sizing: border-box; border: 1px solid #e6d9cb; padding: 12px; background: #fff; font: inherit; }
.empty-state { color: #6d6459; padding: 14px 0; }
.spinning { animation: spin .8s linear infinite; }
@keyframes spin { to { transform: rotate(360deg); } }
@keyframes shimmer { 50% { opacity: .6; } }
button:focus-visible, a:focus-visible, input:focus-visible, textarea:focus-visible { outline: 2px solid #6b1721; outline-offset: 2px; }
@media (max-width: 960px) { .detail-loading, .detail-layout { grid-template-columns: 1fr; } .summary-panel { position: static; } .delivery-grid { grid-template-columns: 1fr; } .order-item { grid-template-columns: 1fr; } .item-quantity, .item-price { justify-items: start; } .shipment dl { grid-template-columns: 1fr; } }
</style>
