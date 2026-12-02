<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import type { CustomerOrder, CustomerShipment } from '~/types/customer-account'
import { customerRequestDetails, customerRequestMessage, useCustomerAccountApi } from '~/composables/useCustomerAccountApi'
import { customerStatusTone, orderItemCount, parseProductSnapshot } from '~/utils/customer-display'
import { customerCanConfirmShipment, customerOrderMayHaveShipments } from '~/utils/customer-order'
import { useStorefrontI18n } from '~/composables/useStorefrontI18n'

definePageMeta({ middleware: ['customer-auth'] })

const { formatDate, orderStatusLabel, t } = useStorefrontI18n()
const api = useCustomerAccountApi()
const session = useCustomerSession()
const route = useRoute()
const router = useRouter()

const orders = ref<CustomerOrder[]>([])
const shipments = ref<CustomerShipment[]>([])
const selectedShipment = ref<CustomerShipment | null>(null)
const isLoading = ref(true)
const isLoadingShipments = ref(false)
const isLoadingDetail = ref(false)
const requestError = ref('')
const lookupError = ref('')
const deliveryError = ref('')
const deliveryConfirmOpen = ref(false)
const lookupLoading = ref(false)
const deliveryLoading = ref(false)
const lookupForm = reactive({ carrier: '', trackingNo: '' })
const deliveryKeys = new Map<string, string>()
let logisticsVersion = 0
let shipmentVersion = 0

const requestedOrderNo = computed(() => {
  const value = route.query.order_no
  return Array.isArray(value) ? value[0] || '' : typeof value === 'string' ? value : ''
})
const requestedShipmentNo = computed(() => {
  const value = route.query.shipment_no
  return Array.isArray(value) ? value[0] || '' : typeof value === 'string' ? value : ''
})
const selectedOrder = computed(() => orders.value.find(order => order.order_no === selectedShipment.value?.order_no) || null)
const availableOrders = computed(() => orders.value.filter(order => order.order_no === requestedOrderNo.value || customerOrderMayHaveShipments(order)))
const selectedOrderShipments = computed(() => {
  const orderNo = selectedShipment.value?.order_no
  return orderNo ? shipments.value.filter(item => item.order_no === orderNo && item.status !== 'DELETED') : []
})
const shipmentProgress = computed(() => {
  const status = selectedShipment.value?.status
  if (status === 'DELIVERED') return 100
  if (status === 'OUT_FOR_DELIVERY') return 82
  if (status === 'IN_TRANSIT') return 55
  if (status === 'LABEL_CREATED') return 24
  if (['CANCELLED', 'DELETED'].includes(status || '')) return 0
  return 16
})
const sortedTracks = computed(() => [...(selectedShipment.value?.tracks || [])].sort((a, b) => new Date(b.occurred_at).getTime() - new Date(a.occurred_at).getTime()))

function orderDestination(order: CustomerOrder | null) {
  if (!order) return 'Destination pending'
  const address = order.shipping_address
  return [address.city, address.state_or_province, address.country].filter(Boolean).join(', ') || 'Destination pending'
}

async function selectOrder(orderNo: string) {
  if (!orderNo || orderNo === requestedOrderNo.value) return
  await router.push({ path: '/account/logistics', query: { order_no: orderNo } })
}

async function selectShipment(shipment: CustomerShipment, fetchDetail = true) {
  const version = ++shipmentVersion
  deliveryError.value = ''
  deliveryConfirmOpen.value = false
  isLoadingDetail.value = fetchDetail && shipment.status !== 'DELETED'
  if (shipment.status === 'DELETED') {
    shipments.value = shipments.value.filter(item => item.shipment_no !== shipment.shipment_no || item.order_no !== shipment.order_no)
    selectedShipment.value = null
    requestError.value = 'That shipment is no longer available.'
    return
  }
  selectedShipment.value = shipment
  if (!fetchDetail) return
  try {
    const detail = await api.getShipment(shipment.order_no, shipment.shipment_no)
    if (version !== shipmentVersion) return
    const index = shipments.value.findIndex(item => item.shipment_no === shipment.shipment_no && item.order_no === shipment.order_no)
    if (detail.status === 'DELETED') {
      if (index >= 0) shipments.value.splice(index, 1)
      selectedShipment.value = null
      requestError.value = 'That shipment is no longer available.'
      return
    }
    selectedShipment.value = detail
    if (index >= 0) shipments.value[index] = detail
  } catch (error: unknown) {
    if (version !== shipmentVersion) return
    const failure = customerRequestDetails(error, t('accountLogistics.errors.latest'))
    if (failure.status === 404) {
      shipments.value = shipments.value.filter(item => item.shipment_no !== shipment.shipment_no || item.order_no !== shipment.order_no)
      selectedShipment.value = null
      requestError.value = 'That shipment is no longer available.'
      return
    }
    requestError.value = failure.message
  } finally {
    if (version === shipmentVersion) isLoadingDetail.value = false
  }
}

async function loadShipments(orderList: CustomerOrder[], requested: string, preferredShipment: string, version: number) {
  isLoadingShipments.value = true
  shipments.value = []
  selectedShipment.value = null
  const candidates = orderList.filter(order => requested ? order.order_no === requested : customerOrderMayHaveShipments(order)).slice(0, 12)
  const results = await Promise.allSettled(candidates.map(order => api.getShipments(order.order_no)))
  if (version !== logisticsVersion) return
  for (const result of results) {
    if (result.status === 'fulfilled') shipments.value.push(...(result.value.list || []).filter(item => item.status !== 'DELETED'))
  }
  const first = shipments.value.find(item => item.shipment_no === preferredShipment) || shipments.value[0]
  if (first) await selectShipment(first)
  if (version !== logisticsVersion) return
  isLoadingShipments.value = false
  if (!shipments.value.length && candidates.length && results.every(result => result.status === 'rejected')) {
    requestError.value = 'Carrier updates are temporarily unavailable.'
  }
}

async function loadLogistics() {
  const version = ++logisticsVersion
  const requested = requestedOrderNo.value
  const preferredShipment = requestedShipmentNo.value || (selectedShipment.value?.order_no === requested ? selectedShipment.value.shipment_no : '')
  shipmentVersion += 1
  isLoading.value = true
  isLoadingShipments.value = false
  isLoadingDetail.value = false
  selectedShipment.value = null
  deliveryConfirmOpen.value = false
  requestError.value = ''
  try {
    const userId = await session.requireSignIn('/account/logistics')
    if (version !== logisticsVersion || !userId) return
    const orderResult = await api.getOrders(1, 25)
    if (version !== logisticsVersion) return
    orders.value = orderResult.list || []
    if (requested && !orders.value.some(order => order.order_no === requested)) {
      try {
        const order = await api.getOrder(requested)
        if (version !== logisticsVersion) return
        orders.value.unshift(order)
      } catch (error: unknown) {
        if (version !== logisticsVersion) return
        requestError.value = customerRequestMessage(error, 'The requested order is unavailable.')
      }
    }
    await loadShipments(orders.value, requested, preferredShipment, version)
  } catch (error: unknown) {
    if (version === logisticsVersion) requestError.value = customerRequestMessage(error, 'Logistics data is temporarily unavailable.')
  } finally {
    if (version === logisticsVersion) isLoading.value = false
  }
}

async function lookupTracking() {
  if (lookupLoading.value) return
  const carrier = lookupForm.carrier.trim()
  const trackingNo = lookupForm.trackingNo.trim()
  lookupError.value = ''
  if (!carrier || !trackingNo) {
    lookupError.value = 'Enter both carrier code and tracking number.'
    return
  }
  const version = logisticsVersion
  lookupLoading.value = true
  try {
    const result = await api.trackShipment(carrier, trackingNo)
    if (version !== logisticsVersion) return
    if (result.status === 'DELETED') {
      shipments.value = shipments.value.filter(item => item.shipment_no !== result.shipment_no)
      if (selectedShipment.value?.shipment_no === result.shipment_no) selectedShipment.value = null
      lookupError.value = 'That shipment is no longer available.'
      return
    }
    const existingIndex = shipments.value.findIndex(item => item.shipment_no === result.shipment_no)
    if (existingIndex >= 0) shipments.value[existingIndex] = result
    else shipments.value.unshift(result)
    if (!orders.value.some(order => order.order_no === result.order_no)) {
      const order = await api.getOrder(result.order_no).catch(() => null)
      if (version === logisticsVersion && order) orders.value.unshift(order)
    }
    if (version === logisticsVersion) await selectShipment(result, false)
  } catch (error: unknown) {
    if (version === logisticsVersion) lookupError.value = customerRequestMessage(error, 'Tracking lookup failed.')
  } finally {
    lookupLoading.value = false
  }
}

function closeDeliveryConfirm() {
  if (!deliveryLoading.value) deliveryConfirmOpen.value = false
}

async function confirmDelivery() {
  const shipment = selectedShipment.value
  if (!shipment || !customerCanConfirmShipment(shipment) || deliveryLoading.value || isLoadingDetail.value) return
  const version = logisticsVersion
  const current = () => version === logisticsVersion && selectedShipment.value?.shipment_no === shipment.shipment_no
    && selectedShipment.value.order_no === shipment.order_no
  deliveryConfirmOpen.value = false
  deliveryError.value = ''
  deliveryLoading.value = true
  try {
    const identity = `${shipment.order_no}/${shipment.shipment_no}`
    const key = deliveryKeys.get(identity) ?? (import.meta.client && crypto.randomUUID ? crypto.randomUUID() : `delivery-${Date.now()}-${Math.random().toString(36).slice(2)}`)
    deliveryKeys.set(identity, key)
    const detail = await api.markShipmentDelivered(shipment.order_no, shipment.shipment_no, key)
    deliveryKeys.delete(identity)
    if (version !== logisticsVersion) return
    if (current()) {
      shipmentVersion += 1
      isLoadingDetail.value = false
      selectedShipment.value = detail
    }
    const index = shipments.value.findIndex(item => item.shipment_no === detail.shipment_no && item.order_no === detail.order_no)
    if (index >= 0) shipments.value[index] = detail
  } catch (error: unknown) {
    if (current()) deliveryError.value = customerRequestMessage(error, 'Delivery confirmation failed.')
  } finally {
    deliveryLoading.value = false
  }
}

watch([requestedOrderNo, requestedShipmentNo], () => {
  if (import.meta.client) void loadLogistics()
})
onMounted(() => void loadLogistics())
onBeforeUnmount(() => {
  logisticsVersion += 1
  shipmentVersion += 1
})
</script>

<template>
  <CustomerAccountShell
    eyebrow="Delivery journal"
    title="Follow every piece"
    intro="See carrier scans, parcel allocation and confirm delivery when it arrives."
  >
    <div v-if="isLoading" class="loading-block" aria-live="polite"><div class="skeleton" /><div class="skeleton tall" /></div>

    <template v-else>
      <div v-if="requestError" class="notice" role="status">
        <UIcon name="i-lucide-info" /><span>{{ requestError }}</span><button type="button" @click="loadLogistics">Refresh</button>
      </div>

      <section class="journey-picker">
        <div><p class="kicker">Choose journey</p><h2>{{ selectedOrder ? `Order ${selectedOrder.order_no}` : 'Dispatched pieces' }}</h2><p>{{ selectedOrder ? `${orderItemCount(selectedOrder.items)} pieces · ${orderDestination(selectedOrder)}` : 'Select an order to open its delivery journal.' }}</p></div>
        <label v-if="availableOrders.length"><span>Order</span><select :value="selectedOrder?.order_no || requestedOrderNo" @change="selectOrder(($event.target as HTMLSelectElement).value)"><option v-for="order in availableOrders" :key="order.order_no" :value="order.order_no">{{ order.order_no }} · {{ formatDate(order.created_at) }}</option></select></label>
      </section>

      <div v-if="isLoadingShipments" class="loading-block" aria-live="polite"><div v-for="index in 2" :key="index" class="skeleton shipment" /></div>

      <template v-else-if="selectedShipment">
        <section v-if="selectedOrderShipments.length > 1" class="shipment-picker">
          <div><p class="kicker">Available parcels</p><h3>{{ selectedOrderShipments.length }} arriving parts</h3></div>
          <div class="chips"><button v-for="shipment in selectedOrderShipments" :key="shipment.shipment_no" type="button" :class="{ active: selectedShipment?.shipment_no === shipment.shipment_no }" @click="selectShipment(shipment)"><span>{{ shipment.shipment_no }}</span><small>{{ orderStatusLabel(shipment.status) }}</small></button></div>
        </section>

        <section class="shipment-hero">
          <div class="hero-top"><div><span>{{ selectedShipment.shipment_no }}</span><h2>{{ orderStatusLabel(selectedShipment.status) }}</h2><p v-if="selectedShipment.last_track_status">{{ selectedShipment.last_track_status }}<span v-if="selectedShipment.last_track_location"> · {{ selectedShipment.last_track_location }}</span></p><p v-else>{{ selectedShipment.tracking_no ? 'Carrier has more details.' : 'Label is being prepared.' }}</p></div><span class="status-pill" :class="`tone-${customerStatusTone(selectedShipment.status)}`">{{ orderStatusLabel(selectedShipment.status) }}</span></div>
          <div v-if="customerCanConfirmShipment(selectedShipment)" class="delivery-action">
            <button class="primary-action" type="button" :disabled="deliveryLoading || isLoadingDetail" :aria-busy="deliveryLoading" @click="deliveryConfirmOpen = true"><UIcon :name="deliveryLoading ? 'i-lucide-loader-circle' : 'i-lucide-package-check'" :class="{ spin: deliveryLoading }" />{{ deliveryLoading ? 'Confirming…' : 'Confirm delivery' }}</button>
            <p v-if="deliveryError" class="inline-error" role="alert"><UIcon name="i-lucide-circle-alert" />{{ deliveryError }}</p>
          </div>
          <div class="progress" aria-label="Delivery progress"><div class="progress-line"><span :style="{ width: `${shipmentProgress}%` }" /></div><div class="progress-points"><span :class="{ active: shipmentProgress >= 16 }">Label</span><span :class="{ active: shipmentProgress >= 55 }">Transit</span><span :class="{ active: shipmentProgress >= 82 }">Delivery</span><span :class="{ active: shipmentProgress >= 100 }">Delivered</span></div></div>
          <div class="reference"><div><span>Carrier</span><strong>{{ selectedShipment.carrier || 'Pending' }}</strong></div><div><span>Tracking number</span><strong>{{ selectedShipment.tracking_no || 'Not assigned' }}</strong></div><a v-if="selectedShipment.tracking_url" :href="selectedShipment.tracking_url" target="_blank" rel="noreferrer">Open carrier <UIcon name="i-lucide-arrow-up-right" /></a></div>
        </section>

        <section class="detail-grid">
          <article class="tracking-panel">
            <div class="panel-heading"><div><p class="kicker">Movement</p><h2>Tracking history</h2></div><UIcon v-if="isLoadingDetail" name="i-lucide-loader-circle" class="spin" /></div>
            <div v-if="sortedTracks.length" class="timeline">
              <article v-for="(track, index) in sortedTracks" :key="track.carrier_event_id || `${track.occurred_at}-${index}`">
                <div class="rail"><span :class="{ current: index === 0 }" /></div>
                <div><div class="event-top"><strong>{{ orderStatusLabel(track.normalized_status || track.status_code) }}</strong><time>{{ formatDate(track.occurred_at, 'long') }}</time></div><p>{{ track.description || 'Carrier update.' }}</p><span v-if="track.location"><UIcon name="i-lucide-map-pin" />{{ track.location }}</span></div>
              </article>
            </div>
            <div v-else class="empty-inline"><UIcon name="i-lucide-hourglass" /><p>No scans yet. This timeline refreshes as the carrier reports movement.</p></div>
          </article>
          <aside class="side-column">
            <article><p class="kicker">Destination</p><h3>{{ selectedOrder?.shipping_address.name || 'Your delivery' }}</h3><p v-if="selectedOrder">{{ selectedOrder.shipping_address.phone }}</p><p v-if="selectedOrder" class="address">{{ [selectedOrder.shipping_address.address1, selectedOrder.shipping_address.address2, selectedOrder.shipping_address.city, selectedOrder.shipping_address.state_or_province, selectedOrder.shipping_address.postal_code, selectedOrder.shipping_address.country].filter(Boolean).join(', ') }}</p><NuxtLink to="/account/profile#addresses">Manage addresses <UIcon name="i-lucide-arrow-up-right" /></NuxtLink></article>
            <article><p class="kicker">Parcel</p><div v-if="selectedShipment.items.length" class="items"><div v-for="item in selectedShipment.items" :key="item.order_item_id"><div class="item-mark">{{ String(item.quantity).padStart(2, '0') }}</div><div><strong>{{ parseProductSnapshot(item.product_snapshot).name }}</strong><span>{{ orderStatusLabel(item.allocation_status) }}</span></div></div></div><p v-else class="muted">Item allocation is pending.</p></article>
          </aside>
        </section>
      </template>

      <section v-else class="empty-state"><div class="empty-art" aria-hidden="true"><span>05</span></div><div><p class="kicker">No journeys</p><h2>No dispatched pieces yet</h2><p>Once an order is shipped, its carrier timeline will appear here.</p><NuxtLink class="primary-action" to="/account/orders"><UIcon name="i-lucide-receipt-text" /> View orders</NuxtLink></div></section>

      <section class="lookup-panel">
        <div><p class="kicker">Carrier tracking</p><h2>Find by tracking number</h2><p>Use the carrier code and tracking number from your dispatch email.</p></div>
        <form class="lookup-form" @submit.prevent="lookupTracking">
          <label><span>Carrier code</span><select v-model="lookupForm.carrier" required><option disabled value="">Select a carrier</option><option v-for="code in ['manual', '4px', 'yunexpress', '17track']" :key="code" :value="code">{{ code }}</option></select></label>
          <label><span>Tracking number</span><input v-model="lookupForm.trackingNo" type="text" autocomplete="off"></label>
          <button class="primary-action" type="submit" :disabled="lookupLoading"><UIcon :name="lookupLoading ? 'i-lucide-loader-circle' : 'i-lucide-search'" :class="{ spin: lookupLoading }" />{{ lookupLoading ? 'Looking up…' : 'Find shipment' }}</button>
          <div v-if="lookupError" class="inline-error" role="alert"><UIcon name="i-lucide-circle-alert" />{{ lookupError }}</div>
        </form>
      </section>

      <div v-if="deliveryConfirmOpen && selectedShipment" class="confirm-backdrop" role="presentation" @click.self="closeDeliveryConfirm">
        <section class="confirm-modal" role="dialog" aria-modal="true" aria-labelledby="delivery-confirm-title">
          <UIcon name="i-lucide-package-check" class="confirm-icon" aria-hidden="true" />
          <p class="kicker">Confirm receipt</p><h2 id="delivery-confirm-title">Mark this parcel delivered?</h2>
          <p>{{ selectedShipment.shipment_no }} will be recorded as received.</p>
          <div class="confirm-actions"><button class="ghost-action" type="button" :disabled="deliveryLoading" @click="closeDeliveryConfirm">Cancel</button><button class="primary-action" type="button" :disabled="deliveryLoading" @click="confirmDelivery">Confirm delivery</button></div>
        </section>
      </div>
    </template>
  </CustomerAccountShell>
</template>
