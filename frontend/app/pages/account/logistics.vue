<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import type { CustomerOrder, CustomerProfile, CustomerShipment } from '~/types/customer-account'
import { customerRequestDetails, useCustomerAccountApi } from '~/composables/useCustomerAccountApi'
import {
  customerStatusTone,
  orderItemCount,
  parseProductSnapshot
} from '~/utils/customer-display'
import {
  customerCanConfirmShipment,
  customerOrderMayHaveShipments,
  customerOrderShippingAddressLine,
  customerShipmentHasTrackingException,
  customerShipmentTracks,
  customerShipmentUnavailable,
  logisticsOrderStatuses
} from '~/utils/customer-order'

definePageMeta({ middleware: ['customer-auth'] })

const { formatDate, orderStatusLabel, t } = useStorefrontI18n()

useHead(() => ({
  title: t('accountLogistics.seoTitle'),
  meta: [{ name: 'description', content: t('accountLogistics.seoDescription') }]
}))

const api = useCustomerAccountApi()
const session = useCustomerSession()
const route = useRoute()
const router = useRouter()

const profile = ref<CustomerProfile | null>(null)
const orders = ref<CustomerOrder[]>([])
const shipments = ref<CustomerShipment[]>([])
const selectedShipment = ref<CustomerShipment | null>(null)
const selectedParcelOrderNo = ref('')
const isLoading = ref(true)
const isLoadingShipments = ref(false)
const isLoadingDetail = ref(false)
const historyError = ref('')
const shipmentError = ref('')
const lookupError = ref('')

const lookupForm = reactive({ carrier: '', trackingNo: '' })
const lookupLoading = ref(false)
const deliveryLoading = ref(false)
const deliveryError = ref('')
const deliveryConfirmOpen = ref(false)
let logisticsVersion = 0
let selectionVersion = 0
const deliveryKeys = new Map<string, string>()

const requestedOrderNo = computed(() => {
  const value = route.query.order_no
  return (Array.isArray(value) ? value[0] : value)?.trim() || ''
})
const requestedShipmentNo = computed(() => {
  const value = route.query.shipment_no
  return (Array.isArray(value) ? value[0] : value)?.trim() || ''
})
const selectedOrder = computed(() => orders.value.find(order => order.order_no === (selectedParcelOrderNo.value || requestedOrderNo.value)) || null)
const selectedOrderShipments = computed(() => {
  const orderNo = selectedParcelOrderNo.value || requestedOrderNo.value
  return orderNo ? shipments.value.filter(shipment => shipment.order_no === orderNo) : shipments.value
})
const requestErrors = computed(() => [...new Set([historyError.value, shipmentError.value].filter(Boolean))])
const showEmpty = computed(() => !isLoadingShipments.value && !requestErrors.value.length && !shipments.value.length)
const showShipmentSelector = computed(() => selectedOrderShipments.value.length > 1
  || (!selectedShipment.value && shipmentError.value === 'unavailable' && selectedOrderShipments.value.length > 0))
const canConfirmSelectedShipment = computed(() => !isLoadingDetail.value && customerCanConfirmShipment(selectedShipment.value))
const hasTrackingException = computed(() => Boolean(selectedShipment.value && customerShipmentHasTrackingException(selectedShipment.value)))
const shipmentProgress = computed(() => {
  const status = selectedShipment.value?.status
  if (status === 'DELIVERED') return 100
  if (status === 'OUT_FOR_DELIVERY') return 82
  if (status === 'IN_TRANSIT') return 55
  if (status === 'LABEL_CREATED') return 24
  if (status === 'LABEL_PENDING') return 10
  if (['CANCELLED', 'DELETED'].includes(status || '')) return 0
  return 16
})
const sortedTracks = computed(() => customerShipmentTracks(selectedShipment.value?.tracks))
const availableOrders = computed(() => orders.value.filter(order => order.order_no === requestedOrderNo.value
  || order.order_no === selectedParcelOrderNo.value
  || customerOrderMayHaveShipments(order)))

function orderLabel(order: CustomerOrder) {
  return `${order.order_no} · ${t('accountLogistics.pieces', orderItemCount(order.items))}`
}

function shipmentDestination(order: CustomerOrder | null) {
  if (!order) return t('accountLogistics.destinationFallback')
  const address = order.shipping_address
  return [address.district, address.city, address.state_or_province, address.country].filter(Boolean).join(', ') || t('accountLogistics.destinationFallback')
}

async function selectOrder(orderNo: string) {
  if (!orderNo || (orderNo === requestedOrderNo.value && !requestedShipmentNo.value && selectedParcelOrderNo.value === orderNo)) return
  await router.push({ path: '/account/logistics', query: { order_no: orderNo } })
}

function logisticsScope() {
  const version = logisticsVersion
  const orderNo = requestedOrderNo.value
  const shipmentNo = requestedShipmentNo.value
  const userId = session.userId.value
  return () => version === logisticsVersion && orderNo === requestedOrderNo.value
    && shipmentNo === requestedShipmentNo.value && userId === session.userId.value
}

function storeShipment(shipment: CustomerShipment) {
  const index = shipments.value.findIndex(item => item.order_no === shipment.order_no && item.shipment_no === shipment.shipment_no)
  if (index >= 0) shipments.value[index] = shipment
  else shipments.value.unshift(shipment)
}

function removeShipment(orderNo: string, shipmentNo: string) {
  shipments.value = shipments.value.filter(item => item.order_no !== orderNo || item.shipment_no !== shipmentNo)
  if (selectedShipment.value?.order_no === orderNo && selectedShipment.value.shipment_no === shipmentNo) {
    selectedShipment.value = null
    deliveryConfirmOpen.value = false
  }
}

async function selectShipment(orderNo: string, shipmentNo: string, listed?: CustomerShipment, keepNotice = false) {
  const version = ++selectionVersion
  const inScope = logisticsScope()
  const current = () => inScope() && version === selectionVersion
  selectedParcelOrderNo.value = orderNo
  selectedShipment.value = listed || null
  if (!keepNotice) shipmentError.value = ''
  deliveryError.value = ''
  deliveryConfirmOpen.value = false
  isLoadingDetail.value = true

  try {
    const detail = await api.getShipment(orderNo, shipmentNo)
    if (!current()) return
    if (detail.status === 'DELETED' || detail.order_no !== orderNo || detail.shipment_no !== shipmentNo) {
      removeShipment(orderNo, shipmentNo)
      shipmentError.value = 'unavailable'
      return
    }
    selectedShipment.value = detail
    storeShipment(detail)
  } catch (error: unknown) {
    if (!current()) return
    if (customerShipmentUnavailable(customerRequestDetails(error))) {
      removeShipment(orderNo, shipmentNo)
      shipmentError.value = 'unavailable'
    } else {
      shipmentError.value = 'latest'
    }
  } finally {
    if (current()) isLoadingDetail.value = false
  }
}

async function loadShipmentsForOrders(
  orderList: CustomerOrder[],
  requested: string,
  explicitShipment: string,
  current: () => boolean,
  sourceSelection: number
) {
  isLoadingShipments.value = true
  const candidates = requested ? [requested] : orderList.filter(customerOrderMayHaveShipments).map(order => order.order_no)
  const results = await Promise.allSettled(candidates.map(async orderNo => {
    const { list } = await api.getShipments(orderNo)
    return (list || []).filter(shipment => shipment.status !== 'DELETED' && shipment.order_no === orderNo)
  }))
  if (!current()) return
  const missingOrder = requested && results.some(result => result.status === 'rejected'
    && customerShipmentUnavailable(customerRequestDetails(result.reason)))
  const confirmed = results.flatMap(result => result.status === 'fulfilled' ? result.value : [])
  const failedCount = results.length - results.filter(result => result.status === 'fulfilled').length

  shipments.value = [
    ...shipments.value,
    ...confirmed.filter(shipment => !shipments.value.some(item => item.order_no === shipment.order_no && item.shipment_no === shipment.shipment_no))
  ]
  if (failedCount) historyError.value = missingOrder ? 'requestedOrder' : failedCount === results.length ? 'carrier' : 'partial'
  isLoadingShipments.value = false

  if (sourceSelection !== selectionVersion) return
  const first = explicitShipment ? confirmed.find(shipment => shipment.shipment_no === explicitShipment) : confirmed[0]
  if (first) {
    await selectShipment(first.order_no, first.shipment_no, first)
  } else if (explicitShipment) {
    if (requested && failedCount && !missingOrder) {
      await selectShipment(requested, explicitShipment)
    } else if (!failedCount || missingOrder) {
      shipmentError.value = 'unavailable'
    }
  }
}

async function loadLogistics() {
  const version = ++logisticsVersion
  const requested = requestedOrderNo.value
  const explicitShipment = requestedShipmentNo.value
  const sourceSelection = ++selectionVersion
  isLoading.value = true
  isLoadingShipments.value = false
  isLoadingDetail.value = false
  orders.value = []
  shipments.value = []
  selectedShipment.value = null
  selectedParcelOrderNo.value = ''
  deliveryConfirmOpen.value = false
  historyError.value = ''
  shipmentError.value = ''
  lookupError.value = ''
  let userId: number | null = null
  const current = () => version === logisticsVersion && requested === requestedOrderNo.value
    && explicitShipment === requestedShipmentNo.value && (!userId || session.userId.value === userId)
  try {
    userId = await session.requireSignIn()
    if (!current() || !userId) return
    const [profileResult, orderResult] = await Promise.allSettled([
      profile.value?.id === userId ? Promise.resolve(profile.value) : api.getProfile(userId),
      api.getOrders(1, 25, logisticsOrderStatuses)
    ])
    if (!current()) return
    profile.value = profileResult.status === 'fulfilled' ? profileResult.value : null
    if (orderResult.status === 'fulfilled') orders.value = orderResult.value.list || []
    else historyError.value = 'load'

    isLoading.value = false
    const shipmentRead = loadShipmentsForOrders(orders.value, requested, explicitShipment, current, sourceSelection)
    if (requested && !orders.value.some(order => order.order_no === requested)) {
      try {
        const order = await api.getOrder(requested)
        if (current() && order.order_no === requested && !orders.value.some(item => item.order_no === requested)) {
          orders.value.unshift(order)
        }
      } catch {
        // The shipment APIs independently verify access to the requested order.
      }
    }
    await shipmentRead
  } catch {
    if (current()) historyError.value = 'load'
  } finally {
    if (current()) isLoading.value = false
  }
}

async function lookupTracking() {
  if (lookupLoading.value) return
  const carrier = lookupForm.carrier.trim()
  const trackingNo = lookupForm.trackingNo.trim()
  lookupError.value = ''
  if (!carrier || !trackingNo) {
    lookupError.value = 'lookupRequired'
    return
  }

  const inScope = logisticsScope()
  const version = ++selectionVersion
  const current = () => inScope() && version === selectionVersion
  if (isLoadingDetail.value) selectedShipment.value = null
  isLoadingDetail.value = false
  deliveryConfirmOpen.value = false
  lookupLoading.value = true
  try {
    const result = await api.trackShipment(carrier, trackingNo)
    if (!current()) return
    if (result.status === 'DELETED') {
      removeShipment(result.order_no, result.shipment_no)
      lookupError.value = 'unavailable'
      return
    }
    storeShipment(result)
    selectedParcelOrderNo.value = result.order_no
    selectedShipment.value = result
    shipmentError.value = ''
    deliveryError.value = ''
    if (!orders.value.some(order => order.order_no === result.order_no)) {
      try {
        const order = await api.getOrder(result.order_no)
        if (current() && order.order_no === result.order_no && !orders.value.some(item => item.order_no === order.order_no)) {
          orders.value.unshift(order)
        }
      } catch {
        // Tracking details remain useful even if the order summary is delayed.
      }
    }
  } catch (error: unknown) {
    if (current()) {
      lookupError.value = customerShipmentUnavailable(customerRequestDetails(error)) ? 'lookup' : 'lookupTemporary'
    }
  } finally {
    lookupLoading.value = false
  }
}

function openShipmentDeliveryConfirm() {
  if (!canConfirmSelectedShipment.value || deliveryLoading.value) return
  deliveryError.value = ''
  deliveryConfirmOpen.value = true
}

function closeShipmentDeliveryConfirm() {
  if (!deliveryLoading.value) deliveryConfirmOpen.value = false
}

async function confirmShipmentDelivery() {
  const shipment = selectedShipment.value
  if (!shipment || !canConfirmSelectedShipment.value || deliveryLoading.value) return
  const current = logisticsScope()
  const selection = selectionVersion
  const isCurrentShipment = () => current() && selection === selectionVersion && selectedShipment.value?.shipment_no === shipment.shipment_no
    && selectedShipment.value.order_no === shipment.order_no
  deliveryConfirmOpen.value = false
  deliveryError.value = ''
  deliveryLoading.value = true
  try {
    const identity = `${shipment.order_no}/${shipment.shipment_no}`
    const key = deliveryKeys.get(identity) ?? (import.meta.client && crypto.randomUUID
      ? crypto.randomUUID()
      : `customer-delivery-${Date.now()}-${Math.random().toString(36).slice(2)}`)
    deliveryKeys.set(identity, key)
    const detail = await api.markShipmentDelivered(shipment.order_no, shipment.shipment_no, key)
    deliveryKeys.delete(identity)
    if (!current()) return
    if (detail.order_no !== shipment.order_no || detail.shipment_no !== shipment.shipment_no) throw new Error()
    if (isCurrentShipment()) selectedShipment.value = detail
    storeShipment(detail)
    const order = await api.getOrder(shipment.order_no).catch(() => null)
    if (current() && order?.order_no === shipment.order_no) {
      orders.value = orders.value.map(previous => previous.order_no === order.order_no ? order : previous)
    }
  } catch (error: unknown) {
    if (!isCurrentShipment()) return
    const failure = customerRequestDetails(error)
    if (customerShipmentUnavailable(failure)) {
      removeShipment(shipment.order_no, shipment.shipment_no)
      shipmentError.value = 'unavailable'
    } else {
      deliveryError.value = failure.status === 409 && !failure.transportFailure ? 'deliveryConflict' : 'delivery'
    }
  } finally {
    deliveryLoading.value = false
  }
}

function safeTrackingUrl(value: string | null | undefined): string | null {
  if (!value) return null
  try {
    const url = new URL(value)
    return ['http:', 'https:'].includes(url.protocol) ? url.toString() : null
  } catch {
    return null
  }
}

watch([requestedOrderNo, requestedShipmentNo, session.userId], () => {
  if (import.meta.client) void loadLogistics()
}, { flush: 'sync' })

onMounted(() => {
  void loadLogistics()
})

onBeforeUnmount(() => {
  logisticsVersion += 1
})
</script>
<template>
  <CustomerAccountShell
    :eyebrow="t('accountLogistics.eyebrow')"
    :title="t('accountLogistics.title')"
    :intro="t('accountLogistics.intro')"
    :profile="profile"
  >
    <div v-if="isLoading" class="logistics-loading" aria-live="polite">
      <div class="logistics-loading-top" />
      <div class="logistics-loading-main" />
    </div>

    <template v-else>
      <div v-for="message in requestErrors" :key="message" class="account-notice account-notice-warning" role="status">
        <UIcon name="i-lucide-info" />
        <span>{{ t(`accountLogistics.errors.${message}`) }}</span>
        <button type="button" @click="loadLogistics">{{ t('accountLogistics.refresh') }}</button>
      </div>

      <section class="logistics-order-picker">
        <div>
          <p class="store-eyebrow">{{ t('accountLogistics.chooseJourney') }}</p>
          <h2>{{ selectedOrder ? t('accountLogistics.order', { orderNo: selectedOrder.order_no }) : t('accountLogistics.dispatchedPieces') }}</h2>
          <p>{{ selectedOrder ? t('accountLogistics.selectedSummary', { count: t('accountLogistics.pieces', orderItemCount(selectedOrder.items)), destination: shipmentDestination(selectedOrder) }) : t('accountLogistics.selectOrderCopy') }}</p>
        </div>
        <label v-if="availableOrders.length" class="order-select-label">
          <span>{{ t('accountLogistics.orderLabel') }}</span>
          <select :value="selectedOrder?.order_no || requestedOrderNo" @change="selectOrder(($event.target as HTMLSelectElement).value)">
            <option v-for="order in availableOrders" :key="order.order_no" :value="order.order_no">{{ orderLabel(order) }}</option>
          </select>
        </label>
      </section>

      <nav v-if="availableOrders.length > 1" class="order-journal-nav" :aria-label="t('accountLogistics.orderHistory')">
        <button
          v-for="order in availableOrders"
          :key="order.order_no"
          type="button"
          :class="{ active: selectedOrder?.order_no === order.order_no }"
          @click="selectOrder(order.order_no)"
        >
          <span>{{ order.order_no }}</span>
          <small>{{ formatDate(order.created_at) }}</small>
        </button>
      </nav>

      <div v-if="isLoadingShipments" class="shipment-loading" aria-live="polite">
        <div v-for="index in 2" :key="index" class="shipment-loading-card" />
      </div>

      <section v-if="!isLoadingShipments && showShipmentSelector" class="shipment-selector-panel">
          <div>
            <p class="panel-kicker">{{ t('accountLogistics.availableShipments') }}</p>
            <h2>{{ t('accountLogistics.arrivingParts', { count: selectedOrderShipments.length }) }}</h2>
          </div>
          <div class="shipment-chips">
            <button
              v-for="shipment in selectedOrderShipments"
              :key="shipment.shipment_no"
              type="button"
              :class="{ active: selectedShipment?.shipment_no === shipment.shipment_no }"
              @click="selectShipment(shipment.order_no, shipment.shipment_no, shipment)"
            >
              <span>{{ shipment.shipment_no }}</span>
              <small>{{ orderStatusLabel(shipment.status) }}</small>
            </button>
          </div>
      </section>

      <template v-if="!isLoadingShipments && selectedShipment">
        <section class="shipment-hero-card">
          <div class="shipment-hero-top">
            <div>
              <span class="shipment-eyebrow">{{ t('accountLogistics.shipment', { shipmentNo: selectedShipment.shipment_no }) }}</span>
              <h2 :class="{ 'shipment-exception-title': hasTrackingException }">{{ hasTrackingException ? t('accountLogistics.exception') : orderStatusLabel(selectedShipment.status) }}</h2>
              <p v-if="hasTrackingException" class="shipment-exception-summary">{{ t('accountLogistics.exceptionSummary') }}</p>
              <p v-else-if="selectedShipment.last_track_status">{{ selectedShipment.last_track_status }}<span v-if="selectedShipment.last_track_location"> · {{ selectedShipment.last_track_location }}</span></p>
              <p v-else>{{ selectedShipment.tracking_no ? t('accountLogistics.carrierHasDetails') : t('accountLogistics.labelPreparing') }}</p>
            </div>
            <span class="status-pill" :class="`tone-${hasTrackingException ? 'muted' : customerStatusTone(selectedShipment.status)}`">{{ hasTrackingException ? t('accountLogistics.exception') : orderStatusLabel(selectedShipment.status) }}</span>
          </div>
          <div v-if="canConfirmSelectedShipment" class="shipment-delivery-action">
            <button type="button" class="store-button" :disabled="deliveryLoading" :aria-busy="deliveryLoading" @click="openShipmentDeliveryConfirm">
              <UIcon :name="deliveryLoading ? 'i-lucide-loader-circle' : 'i-lucide-package-check'" :class="{ 'is-spinning': deliveryLoading }" />
              {{ deliveryLoading ? t('accountLogistics.delivering') : t('accountLogistics.confirmDelivery') }}
            </button>
            <p v-if="deliveryError" class="inline-error"><UIcon name="i-lucide-circle-alert" /> {{ t(`accountLogistics.errors.${deliveryError}`) }}</p>
          </div>
          <div class="shipment-progress" :aria-label="t('accountLogistics.deliveryProgress')">
            <div class="shipment-progress-line"><span :style="{ width: `${shipmentProgress}%` }" /></div>
            <div class="shipment-progress-points">
              <span :class="{ active: shipmentProgress >= 10 }">{{ t('accountLogistics.progressLabel') }}</span>
              <span :class="{ active: shipmentProgress >= 55 }">{{ t('accountLogistics.progressTransit') }}</span>
              <span :class="{ active: shipmentProgress >= 82 }">{{ t('accountLogistics.progressDelivery') }}</span>
              <span :class="{ active: shipmentProgress >= 100 }">{{ t('accountLogistics.progressDelivered') }}</span>
            </div>
          </div>
          <div class="shipment-reference-row">
            <div><span>{{ t('accountLogistics.carrier') }}</span><strong>{{ selectedShipment.carrier || t('accountLogistics.carrierPending') }}</strong></div>
            <div><span>{{ t('accountLogistics.trackingNumber') }}</span><strong>{{ selectedShipment.tracking_no || t('accountLogistics.notAssigned') }}</strong></div>
            <a v-if="safeTrackingUrl(selectedShipment.tracking_url)" :href="safeTrackingUrl(selectedShipment.tracking_url)!" target="_blank" rel="noopener noreferrer">{{ t('accountLogistics.openCarrier') }} <UIcon name="i-lucide-arrow-up-right" /></a>
          </div>
        </section>

        <section class="logistics-detail-grid">
          <div class="tracking-panel">
            <div class="panel-heading-row">
              <div>
                <p class="panel-kicker">{{ t('accountLogistics.movementKicker') }}</p>
                <h2>{{ t('accountLogistics.trackingHistory') }}</h2>
              </div>
              <UIcon v-if="isLoadingDetail" class="is-spinning panel-loading-icon" name="i-lucide-loader-circle" />
            </div>
            <div v-if="sortedTracks.length" class="tracking-timeline">
              <article v-for="(track, index) in sortedTracks" :key="track.carrier_event_id || `${track.occurred_at}-${index}`" class="tracking-event">
                <div class="tracking-event-rail"><span :class="{ current: index === 0 }" /></div>
                <div class="tracking-event-copy">
                  <div class="tracking-event-top">
                    <strong>{{ track.normalized_status === 'EXCEPTION' ? t('accountLogistics.exception') : orderStatusLabel(track.normalized_status || track.status_code) }}</strong>
                    <time>{{ formatDate(track.occurred_at, 'long') }}</time>
                  </div>
                  <p>{{ track.normalized_status === 'EXCEPTION' ? t('accountLogistics.exceptionSummary') : track.description || t('accountLogistics.carrierUpdate') }}</p>
                  <span v-if="track.location"><UIcon name="i-lucide-map-pin" /> {{ track.location }}</span>
                </div>
              </article>
            </div>
            <div v-else class="tracking-empty"><UIcon name="i-lucide-hourglass" /><p>{{ t('accountLogistics.noScans') }}</p></div>
          </div>

          <aside class="shipment-side-column">
            <div class="shipment-info-card">
              <p class="panel-kicker">{{ t('accountLogistics.destinationKicker') }}</p>
              <h3>{{ selectedOrder?.shipping_address.name || t('accountLogistics.yourDelivery') }}</h3>
              <p v-if="selectedOrder">{{ selectedOrder.shipping_address.phone }}</p>
              <p v-if="selectedOrder" class="shipment-address">{{ customerOrderShippingAddressLine(selectedOrder.shipping_address) }}</p>
              <NuxtLink to="/account/profile#addresses">{{ t('accountLogistics.manageAddresses') }} <UIcon name="i-lucide-arrow-up-right" /></NuxtLink>
            </div>

            <div class="shipment-info-card shipment-items-card">
              <p class="panel-kicker">{{ t('accountLogistics.parcelKicker') }}</p>
              <div v-if="selectedShipment.items.length" class="shipment-item-list">
                <div v-for="item in selectedShipment.items" :key="item.order_item_id" class="shipment-item-row">
                  <div class="shipment-item-mark">{{ String(item.quantity).padStart(2, '0') }}</div>
                  <div>
                    <strong>{{ parseProductSnapshot(item.product_snapshot).name }}</strong>
                    <span>{{ orderStatusLabel(item.allocation_status) }}</span>
                  </div>
                </div>
              </div>
              <p v-else class="side-muted">{{ t('accountLogistics.allocationPending') }}</p>
            </div>
          </aside>
        </section>
      </template>

      <section v-else-if="showEmpty" class="logistics-empty">
        <div class="logistics-empty-art" aria-hidden="true"><span>05</span></div>
        <div>
          <p class="panel-kicker">{{ t('accountLogistics.emptyEyebrow') }}</p>
          <h2>{{ t('accountLogistics.emptyTitle') }}</h2>
          <p>{{ t('accountLogistics.emptyCopy') }}</p>
          <NuxtLink class="store-button" to="/account/orders"><UIcon name="i-lucide-receipt-text" /> {{ t('accountLogistics.viewOrders') }}</NuxtLink>
        </div>
      </section>

      <section class="tracking-lookup-panel">
        <div>
          <p class="panel-kicker">{{ t('accountLogistics.lookupEyebrow') }}</p>
          <h2>{{ t('accountLogistics.lookupTitle') }}</h2>
          <p>{{ t('accountLogistics.lookupCopy') }}</p>
        </div>
        <form class="tracking-lookup-form" @submit.prevent="lookupTracking">
          <label class="field-label"><span>{{ t('accountLogistics.carrierCode') }}</span><select v-model="lookupForm.carrier" required><option disabled value="">{{ t('accountLogistics.carrierPlaceholder') }}</option><option v-for="code in ['manual', '4px', 'yunexpress', '17track']" :key="code" :value="code">{{ code }}</option></select></label>
          <label class="field-label"><span>{{ t('accountLogistics.trackingNumber') }}</span><input v-model="lookupForm.trackingNo" type="text" :placeholder="t('accountLogistics.trackingPlaceholder')" autocomplete="off"></label>
          <button class="store-button" type="submit" :disabled="lookupLoading">
            <UIcon :name="lookupLoading ? 'i-lucide-loader-circle' : 'i-lucide-search'" :class="{ 'is-spinning': lookupLoading }" />
            {{ lookupLoading ? t('accountLogistics.lookingUp') : t('accountLogistics.findShipment') }}
          </button>
          <div v-if="lookupError" class="inline-error"><UIcon name="i-lucide-circle-alert" /> {{ t(`accountLogistics.errors.${lookupError}`) }}</div>
        </form>
      </section>

      <div v-if="deliveryConfirmOpen && selectedShipment" class="delivery-confirm-backdrop" role="presentation" @click.self="closeShipmentDeliveryConfirm">
        <section class="delivery-confirm-modal" role="dialog" aria-modal="true" aria-labelledby="delivery-confirm-title">
          <UIcon name="i-lucide-package-check" class="delivery-confirm-icon" aria-hidden="true" />
          <p class="panel-kicker">{{ t('accountLogistics.confirmDeliveryKicker') }}</p>
          <h2 id="delivery-confirm-title">{{ t('accountLogistics.confirmDeliveryTitle') }}</h2>
          <p>{{ t('accountLogistics.deliveryConfirm', { shipmentNo: selectedShipment.shipment_no }) }}</p>
          <div class="delivery-confirm-actions">
            <button type="button" class="store-button store-button-secondary" :disabled="deliveryLoading" @click="closeShipmentDeliveryConfirm">{{ t('accountLogistics.cancelDelivery') }}</button>
            <button type="button" class="store-button" :disabled="deliveryLoading" @click="confirmShipmentDelivery">{{ t('accountLogistics.confirmDelivery') }}</button>
          </div>
        </section>
      </div>
    </template>
  </CustomerAccountShell>
</template>
<style scoped>
.logistics-loading { display: flex; flex-direction: column; gap: 18px; }
.logistics-loading-top,
.logistics-loading-main { position: relative; min-height: 142px; overflow: hidden; border: 1px solid rgba(36,29,33,.08); background: rgba(255,255,255,.52); }
.logistics-loading-main { min-height: 460px; }
.logistics-loading-top::after,
.logistics-loading-main::after,
.shipment-loading-card::after { position: absolute; inset: 0; background: linear-gradient(90deg, transparent, rgba(255,255,255,.65), transparent); content: ''; animation: logistics-shimmer 1.5s infinite; }
@keyframes logistics-shimmer { from { transform: translateX(-100%); } to { transform: translateX(100%); } }

.account-notice { display: flex; align-items: center; gap: 10px; margin-bottom: 19px; padding: 12px 14px; border: 1px solid var(--store-line); color: var(--store-muted); background: rgba(255,255,255,.58); font-size: 12px; line-height: 1.5; }
.account-notice > .iconify { width: 16px; height: 16px; flex: 0 0 auto; color: var(--store-wine); }
.account-notice span { flex: 1; }
.account-notice button { padding: 0; border: 0; color: var(--store-wine-dark); background: none; cursor: pointer; font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .08em; text-transform: uppercase; }

.logistics-order-picker { display: flex; align-items: flex-end; justify-content: space-between; gap: 24px; margin-bottom: 16px; padding: 22px 23px; border: 1px solid var(--store-line); background: rgba(255,255,255,.58); }
.logistics-order-picker h2 { margin: 0; font-family: 'Playfair Display', Georgia, serif; font-size: 32px; font-weight: 500; letter-spacing: -.04em; line-height: 1; }
.logistics-order-picker p:not(.store-eyebrow) { margin: 9px 0 0; color: var(--store-muted); font-size: 11px; }
.order-select-label { min-width: 190px; display: flex; align-items: flex-end; flex-direction: column; gap: 7px; color: var(--store-muted); font-family: 'DM Mono', monospace; font-size: 8px; letter-spacing: .08em; text-transform: uppercase; }
.order-select-label select { width: 100%; min-height: 39px; padding: 0 11px; border: 1px solid var(--store-ink); border-radius: 0; outline: 0; color: var(--store-ink); background: var(--store-paper); font-family: 'DM Mono', monospace; font-size: 9px; }
.order-journal-nav { display: flex; gap: 0; overflow-x: auto; margin-bottom: 17px; border-bottom: 1px solid var(--store-line); }
.order-journal-nav button { position: relative; min-width: 148px; display: flex; align-items: flex-start; flex-direction: column; gap: 5px; min-height: 52px; padding: 10px 13px; border: 0; color: var(--store-muted); background: transparent; cursor: pointer; text-align: left; }
.order-journal-nav button::after { position: absolute; right: 13px; bottom: -1px; left: 13px; height: 2px; background: transparent; content: ''; }
.order-journal-nav button:hover,
.order-journal-nav button.active { color: var(--store-wine); }
.order-journal-nav button.active::after { background: var(--store-wine); }
.order-journal-nav button span { font-family: 'DM Mono', monospace; font-size: 8px; letter-spacing: .06em; }
.order-journal-nav button small { color: var(--store-muted); font-size: 9px; }

.shipment-loading { display: flex; flex-direction: column; gap: 13px; }
.shipment-loading-card { position: relative; min-height: 100px; overflow: hidden; border: 1px solid rgba(36,29,33,.08); background: rgba(255,255,255,.52); }
.shipment-hero-card { position: relative; overflow: hidden; margin-bottom: 18px; padding: 26px 27px 24px; color: #fff; background: var(--store-wine-dark); }
.shipment-hero-card::after { position: absolute; right: -54px; bottom: -74px; width: 240px; height: 240px; border: 1px solid rgba(255,255,255,.23); border-radius: 50%; content: ''; }
.shipment-hero-top { position: relative; z-index: 1; display: flex; align-items: flex-start; justify-content: space-between; gap: 20px; }
.shipment-eyebrow { color: #f0caca; font-family: 'DM Mono', monospace; font-size: 8px; letter-spacing: .12em; }
.shipment-hero-card h2 { margin: 10px 0 0; font-family: 'Playfair Display', Georgia, serif; font-size: clamp(32px,4vw,49px); font-weight: 500; letter-spacing: -.045em; line-height: .98; }
.shipment-hero-card .shipment-exception-title { color: #ffd7a3; }
.shipment-hero-card p { margin: 9px 0 0; color: rgba(255,255,255,.73); font-size: 11px; }
.shipment-hero-card .shipment-exception-summary { max-width: 520px; color: #fff; font-size: 12px; font-weight: 600; line-height: 1.5; }
.shipment-hero-card .status-pill { color: #fff; background: rgba(255,255,255,.16); }
.shipment-delivery-action { position: relative; z-index: 1; display: flex; align-items: center; gap: 12px; margin-top: 18px; }
.shipment-delivery-action .store-button { min-height: 38px; color: var(--store-wine-dark); border-color: #fff; background: #fff; }
.shipment-delivery-action .store-button:hover { color: #fff; background: transparent; }
.shipment-delivery-action .inline-error { color: #ffd7d7; }
.delivery-confirm-backdrop { position: fixed; z-index: 30; inset: 0; display: grid; place-items: center; padding: 20px; background: rgba(36,29,33,.54); }
.delivery-confirm-modal { width: min(100%, 430px); padding: 28px; border: 1px solid var(--store-line); color: var(--store-ink); background: var(--store-paper); box-shadow: 0 22px 70px rgba(36,29,33,.25); }
.delivery-confirm-icon { width: 28px; height: 28px; color: var(--store-wine); }
.delivery-confirm-modal h2 { margin: 10px 0 9px; font-family: 'Playfair Display', Georgia, serif; font-size: 30px; font-weight: 500; letter-spacing: -.035em; }
.delivery-confirm-modal > p:not(.panel-kicker) { margin: 0; color: var(--store-muted); font-size: 12px; line-height: 1.6; }
.delivery-confirm-actions { display: flex; justify-content: flex-end; gap: 10px; margin-top: 23px; }
.store-button-secondary { color: var(--store-ink); background: transparent; }
.store-button-secondary:hover { color: #fff; background: var(--store-ink); }
.shipment-progress { position: relative; z-index: 1; margin-top: 35px; }
.shipment-progress-line { height: 2px; overflow: hidden; background: rgba(255,255,255,.25); }
.shipment-progress-line span { display: block; height: 100%; background: #f4c1c1; transition: width .4s ease; }
.shipment-progress-points { display: flex; justify-content: space-between; gap: 10px; margin-top: 10px; color: rgba(255,255,255,.52); font-family: 'DM Mono', monospace; font-size: 8px; letter-spacing: .04em; text-transform: uppercase; }
.shipment-progress-points span.active { color: #fff; }
.shipment-reference-row { position: relative; z-index: 1; display: flex; align-items: flex-end; gap: 30px; margin-top: 28px; padding-top: 17px; border-top: 1px solid rgba(255,255,255,.22); }
.shipment-reference-row > div { display: flex; flex-direction: column; gap: 6px; }
.shipment-reference-row span { color: rgba(255,255,255,.55); font-family: 'DM Mono', monospace; font-size: 8px; letter-spacing: .08em; }
.shipment-reference-row strong { font-size: 11px; font-weight: 500; }
.shipment-reference-row a { display: inline-flex; align-items: center; gap: 5px; margin-left: auto; color: #fff; font-family: 'DM Mono', monospace; font-size: 8px; letter-spacing: .06em; text-decoration: none; text-transform: uppercase; }
.shipment-reference-row a:hover { color: #f4c1c1; }
.shipment-reference-row a .iconify { width: 13px; height: 13px; }

.shipment-selector-panel { display: flex; align-items: center; justify-content: space-between; gap: 20px; margin-bottom: 18px; padding: 18px 20px; border: 1px solid var(--store-line); background: rgba(255,255,255,.58); }
.shipment-selector-panel h2 { margin: 0; font-family: 'Playfair Display', Georgia, serif; font-size: 24px; font-weight: 500; letter-spacing: -.03em; }
.shipment-chips { display: flex; flex-wrap: wrap; justify-content: flex-end; gap: 7px; }
.shipment-chips button { min-width: 105px; display: flex; align-items: flex-start; flex-direction: column; gap: 4px; padding: 9px 10px; border: 1px solid var(--store-line); color: var(--store-muted); background: transparent; cursor: pointer; text-align: left; }
.shipment-chips button:hover,
.shipment-chips button.active { border-color: var(--store-wine); color: var(--store-wine); background: rgba(241,232,231,.65); }
.shipment-chips button span { font-family: 'DM Mono', monospace; font-size: 8px; letter-spacing: .04em; }
.shipment-chips button small { font-size: 9px; }

.logistics-detail-grid { display: grid; grid-template-columns: minmax(0,1.35fr) minmax(230px,.65fr); gap: 18px; }
.tracking-panel,
.shipment-info-card,
.tracking-lookup-panel { border: 1px solid var(--store-line); background: rgba(255,255,255,.64); }
.tracking-panel { min-height: 395px; padding: 25px 24px; }
.panel-heading-row { display: flex; align-items: flex-start; justify-content: space-between; gap: 15px; margin-bottom: 25px; }
.panel-kicker { margin: 0 0 8px; color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .1em; text-transform: uppercase; }
.panel-heading-row h2 { margin: 0; font-family: 'Playfair Display', Georgia, serif; font-size: 32px; font-weight: 500; letter-spacing: -.04em; line-height: 1; }
.panel-loading-icon { width: 17px; height: 17px; color: var(--store-wine); }
.tracking-timeline { display: flex; flex-direction: column; }
.tracking-event { display: grid; grid-template-columns: 25px minmax(0,1fr); gap: 12px; min-height: 79px; }
.tracking-event-rail { position: relative; display: flex; justify-content: center; }
.tracking-event-rail::before { position: absolute; top: 0; bottom: -1px; width: 1px; background: var(--store-line); content: ''; }
.tracking-event:last-child .tracking-event-rail::before { bottom: 50%; }
.tracking-event-rail span { position: relative; z-index: 1; width: 9px; height: 9px; margin-top: 5px; border: 2px solid var(--store-paper); border-radius: 50%; background: var(--store-muted); box-shadow: 0 0 0 1px var(--store-muted); }
.tracking-event-rail span.current { width: 11px; height: 11px; margin-top: 4px; background: var(--store-wine); box-shadow: 0 0 0 1px var(--store-wine), 0 0 0 5px rgba(154,64,85,.12); }
.tracking-event-copy { min-width: 0; padding-bottom: 20px; }
.tracking-event-top { display: flex; align-items: baseline; justify-content: space-between; gap: 12px; }
.tracking-event-top strong { color: var(--store-ink); font-size: 12px; font-weight: 600; }
.tracking-event-top time { color: var(--store-muted); font-family: 'DM Mono', monospace; font-size: 8px; letter-spacing: .02em; text-align: right; }
.tracking-event-copy p { margin: 6px 0 0; color: var(--store-muted); font-size: 10px; line-height: 1.5; }
.tracking-event-copy > span { display: inline-flex; align-items: center; gap: 5px; margin-top: 7px; color: var(--store-wine); font-size: 9px; }
.tracking-event-copy > span .iconify { width: 12px; height: 12px; }
.tracking-empty { min-height: 210px; display: flex; align-items: center; justify-content: center; flex-direction: column; gap: 11px; color: var(--store-muted); text-align: center; }
.tracking-empty .iconify { width: 24px; height: 24px; color: var(--store-blush); }
.tracking-empty p { max-width: 260px; margin: 0; font-size: 11px; line-height: 1.6; }

.shipment-side-column { display: flex; flex-direction: column; gap: 18px; }
.shipment-info-card { padding: 23px 21px; }
.shipment-info-card h3 { margin: 0 0 5px; font-family: 'Playfair Display', Georgia, serif; font-size: 25px; font-weight: 500; letter-spacing: -.03em; }
.shipment-info-card > p:not(.panel-kicker) { margin: 0; color: var(--store-muted); font-size: 10px; line-height: 1.55; }
.shipment-info-card .shipment-address { margin-top: 12px !important; color: var(--store-ink) !important; }
.shipment-info-card > a { display: inline-flex; align-items: center; gap: 5px; margin-top: 17px; color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 8px; letter-spacing: .05em; text-decoration: none; text-transform: uppercase; }
.shipment-info-card > a:hover { color: var(--store-ink); }
.shipment-info-card > a .iconify { width: 13px; height: 13px; }
.shipment-item-list { display: flex; flex-direction: column; gap: 12px; }
.shipment-item-row { display: grid; grid-template-columns: 31px minmax(0,1fr); align-items: center; gap: 10px; padding-top: 10px; border-top: 1px solid rgba(36,29,33,.1); }
.shipment-item-mark { width: 30px; height: 30px; display: grid; place-items: center; color: var(--store-wine); background: var(--store-linen); font-family: 'DM Mono', monospace; font-size: 8px; }
.shipment-item-row strong,
.shipment-item-row span { display: block; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.shipment-item-row strong { font-size: 10px; font-weight: 600; }
.shipment-item-row span { margin-top: 4px; color: var(--store-muted); font-size: 9px; }
.side-muted { margin-top: 14px !important; font-style: italic; }

.logistics-empty { min-height: 260px; display: grid; grid-template-columns: 180px minmax(0,1fr); align-items: center; gap: 28px; padding: 28px; border: 1px dashed var(--store-line); background: rgba(241,232,231,.34); }
.logistics-empty-art { height: 190px; display: grid; place-items: center; color: rgba(255,255,255,.88); background: linear-gradient(135deg, rgba(154,64,85,.28), rgba(36,29,33,.8)), url('/lingerie/hero-lace.jpg') center / cover; font-family: 'Playfair Display', Georgia, serif; font-size: 57px; }
.logistics-empty h2 { margin: 0; font-family: 'Playfair Display', Georgia, serif; font-size: 34px; font-weight: 500; letter-spacing: -.04em; }
.logistics-empty p:not(.panel-kicker) { max-width: 450px; margin: 10px 0 20px; color: var(--store-muted); font-size: 12px; line-height: 1.6; }
.store-button { min-height: 43px; display: inline-flex; align-items: center; justify-content: center; gap: 8px; padding: 0 15px; border: 1px solid var(--store-ink); color: #fff; background: var(--store-ink); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .06em; text-decoration: none; text-transform: uppercase; transition: color .2s ease, background .2s ease; }
.store-button:hover { color: var(--store-ink); background: transparent; }
.store-button .iconify { width: 14px; height: 14px; }

.tracking-lookup-panel { display: grid; grid-template-columns: minmax(0,.8fr) minmax(0,1.2fr); gap: 27px; margin-top: 18px; padding: 24px; }
.tracking-lookup-panel h2 { margin: 0; font-family: 'Playfair Display', Georgia, serif; font-size: 29px; font-weight: 500; letter-spacing: -.035em; line-height: 1; }
.tracking-lookup-panel > div:first-child p:last-child { max-width: 270px; margin: 10px 0 0; color: var(--store-muted); font-size: 11px; line-height: 1.55; }
.tracking-lookup-form { display: grid; grid-template-columns: minmax(100px,.55fr) minmax(150px,1fr) auto; align-items: end; gap: 12px; }
.field-label { display: flex; flex-direction: column; gap: 7px; color: var(--store-ink); font-size: 10px; font-weight: 600; }
.field-label input { width: 100%; min-height: 42px; box-sizing: border-box; padding: 0 11px; border: 1px solid rgba(36,29,33,.2); outline: 0; color: var(--store-ink); background: rgba(251,247,245,.86); font-size: 11px; }
.field-label input:focus { border-color: var(--store-wine); box-shadow: 0 0 0 3px rgba(154,64,85,.1); }
.tracking-lookup-form .store-button { min-height: 42px; white-space: nowrap; }
.tracking-lookup-form .store-button:disabled { cursor: wait; opacity: .55; }
.inline-error { grid-column: 1 / -1; display: flex; align-items: flex-start; gap: 7px; color: #9a4055; font-size: 10px; line-height: 1.5; }
.inline-error .iconify { width: 14px; height: 14px; flex: 0 0 auto; }

@media (max-width: 900px) {
  .logistics-detail-grid { grid-template-columns: 1fr; }
  .shipment-side-column { display: grid; grid-template-columns: repeat(2, minmax(0,1fr)); }
  .tracking-lookup-panel { grid-template-columns: 1fr; }
}

@media (max-width: 650px) {
  .logistics-order-picker { align-items: flex-start; flex-direction: column; padding: 19px 17px; }
  .order-select-label { width: 100%; align-items: stretch; }
  .order-journal-nav button { min-width: 130px; }
  .shipment-selector-panel { align-items: flex-start; flex-direction: column; padding: 17px; }
  .shipment-chips { justify-content: flex-start; }
  .shipment-hero-card { padding: 22px 18px 20px; }
  .shipment-hero-top { flex-direction: column; gap: 13px; }
  .shipment-hero-top .status-pill { align-self: flex-start; }
  .shipment-progress { margin-top: 28px; }
  .shipment-progress-points { font-size: 7px; }
  .shipment-reference-row { align-items: flex-start; flex-wrap: wrap; gap: 17px 24px; }
  .shipment-reference-row a { width: 100%; margin-left: 0; }
  .tracking-panel,
  .shipment-info-card,
  .tracking-lookup-panel { padding: 20px 17px; }
  .shipment-side-column { display: flex; }
  .tracking-event-top { align-items: flex-start; flex-direction: column; gap: 5px; }
  .tracking-event-top time { text-align: left; }
  .logistics-empty { grid-template-columns: 1fr; padding: 22px 18px; }
  .logistics-empty-art { height: 150px; }
  .tracking-lookup-form { grid-template-columns: 1fr; }
  .tracking-lookup-form .store-button { width: 100%; }
}

@media (prefers-reduced-motion: reduce) {
  .logistics-loading-top::after,
  .logistics-loading-main::after,
  .shipment-loading-card::after,
  .is-spinning { animation: none; }
}
</style>
