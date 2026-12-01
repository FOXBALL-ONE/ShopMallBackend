<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import type { CustomerOrder, CustomerProfile } from '~/types/customer-account'
import { customerRequestMessage, useCustomerAccountApi } from '~/composables/useCustomerAccountApi'
import { customerCanPayOrder, customerOrderPaymentLabelKey, customerStatusTone, orderItemCount, parseProductSnapshot } from '~/utils/customer-display'
import { customerOrderFilters, customerOrderFulfillmentStatus } from '~/utils/customer-order'

definePageMeta({ middleware: ['customer-auth'] })

type OrderFilter = keyof typeof customerOrderFilters

const api = useCustomerAccountApi()
const session = useCustomerSession()
const toast = useToast()
const { formatDate, formatMoney, orderStatusLabel, t } = useStorefrontI18n()

useHead(() => ({
  title: 'Orders · Atelier',
  meta: [{ name: 'description', content: 'Review payment, fulfilment and delivery records.' }]
}))

const filterOptions = Object.keys(customerOrderFilters) as OrderFilter[]
const filterLabels: Record<OrderFilter, string> = {
  all: 'All',
  open: 'Open',
  shipped: 'Shipped',
  delivered: 'Delivered',
  completed: 'Completed',
  cancelled: 'Cancelled',
  refunds: 'Refunds'
}
const profile = ref<CustomerProfile | null>(null)
const orders = ref<CustomerOrder[]>([])
const activeFilter = ref<OrderFilter>('all')
const page = ref(1)
const pageSize = 8
const totalPages = ref(1)
const isLoading = ref(true)
const isRefreshing = ref(false)
const isCancelling = ref(false)
const cancelTarget = ref<string | null>(null)
const cancelReason = ref('')
const requestError = ref('')
let disposed = false
let loadVersion = 0

const canCancel = computed(() => orders.value.some(order => customerCanPayOrder(order) && cancelTarget.value === order.order_no))

function orderPreview(order: CustomerOrder) {
  const first = order.items[0]
  if (!first) return { name: 'Pelissa piece', image: null as string | null }
  return parseProductSnapshot(first.product_snapshot)
}

function openCancel(order: CustomerOrder) {
  if (!customerCanPayOrder(order)) return
  cancelTarget.value = order.order_no
  cancelReason.value = ''
}

async function loadOrders(showLoading = true) {
  const version = ++loadVersion
  isLoading.value = showLoading
  isRefreshing.value = !showLoading
  requestError.value = ''
  try {
    const userId = await session.requireSignIn()
    if (version !== loadVersion || !userId) return
    const [profileResult, ordersResult] = await Promise.all([
      profile.value ? Promise.resolve(profile.value) : api.getProfile(userId),
      api.getOrders(page.value, pageSize, customerOrderFilters[activeFilter.value])
    ])
    if (version !== loadVersion) return
    profile.value = profileResult
    totalPages.value = Math.max(Number(ordersResult.pagination?.count || 1), 1)
    orders.value = ordersResult.list || []
  } catch (error: unknown) {
    if (version === loadVersion) requestError.value = customerRequestMessage(error, 'Orders could not be loaded.')
  } finally {
    if (version === loadVersion) { isLoading.value = false; isRefreshing.value = false }
  }
}

async function changeFilter(filter: OrderFilter) {
  if (filter === activeFilter.value) return
  activeFilter.value = filter
  page.value = 1
  totalPages.value = 1
  orders.value = []
  await loadOrders()
}

async function changePage(nextPage: number) {
  if (nextPage < 1 || nextPage > totalPages.value || nextPage === page.value || isLoading.value) return
  page.value = nextPage
  orders.value = []
  await loadOrders()
  if (!disposed) window.scrollTo({ top: 0, behavior: 'smooth' })
}

async function cancelOrder(order: CustomerOrder) {
  if (isCancelling.value || !customerCanPayOrder(order)) return
  if (import.meta.client && !window.confirm(`Cancel order ${order.order_no}? This action cannot be undone.`)) return
  isCancelling.value = true
  const userId = session.userId.value
  const reason = cancelReason.value.trim()
  try {
    let cancelError = ''
    try { await api.cancelOrder(order.order_no, reason || undefined) }
    catch (error: unknown) { cancelError = customerRequestMessage(error, 'Order could not be cancelled.') }
    if (disposed || session.userId.value !== userId) return
    const verified = await api.getOrder(order.order_no).catch(() => null)
    if (verified?.order_no === order.order_no && verified.status === 'CANCELLED' && !verified.payment_cancellation_pending) {
      cancelTarget.value = null
      cancelReason.value = ''
      toast.add({ title: 'Order cancelled', description: `Order ${order.order_no} has been cancelled.`, color: 'success' })
    } else {
      toast.add({
        title: verified?.payment_cancellation_pending ? 'Cancellation processing' : 'Cancellation not confirmed',
        description: verified?.payment_cancellation_pending ? 'The payment cancellation is still processing.' : cancelError,
        color: verified?.payment_cancellation_pending ? 'info' : 'warning'
      })
    }
    await loadOrders(false)
  } finally { isCancelling.value = false }
}

onMounted(() => { void loadOrders() })
onBeforeUnmount(() => { disposed = true; loadVersion += 1 })
</script>

<template>
  <CustomerAccountShell
    eyebrow="Transaction records"
    title="Orders"
    intro="Every selection, payment and delivery, recorded with editorial restraint."
    :profile="profile"
  >
    <div class="orders-page" :aria-busy="isLoading || isRefreshing">
      <div v-if="requestError" class="editorial-notice" role="alert">
        <UIcon name="i-lucide-triangle-alert" /><span>{{ requestError }}</span>
        <button type="button" :disabled="isLoading" @click="loadOrders(false)">Retry</button>
      </div>

      <div class="orders-toolbar">
        <p class="store-eyebrow">Order history</p>
        <button type="button" :disabled="isLoading || isRefreshing" @click="loadOrders(false)">
          <UIcon :name="isRefreshing ? 'i-lucide-loader-circle' : 'i-lucide-refresh-cw'" :class="{ spinning: isRefreshing }" />
          Refresh
        </button>
      </div>

      <nav class="order-filters" aria-label="Order filters">
        <button v-for="filter in filterOptions" :key="filter" type="button" :class="{ active: activeFilter === filter }"
                :aria-pressed="activeFilter === filter" @click="changeFilter(filter)">
          {{ filterLabels[filter] }}
        </button>
      </nav>

      <div v-if="isLoading" class="orders-loading" aria-live="polite"><div v-for="index in 3" :key="index" /></div>
      <section v-else-if="!orders.length && !requestError" class="editorial-empty" aria-live="polite">
        <span>No. 02</span><h2>No matching orders</h2><p>Select another period or begin a new collection choice.</p>
        <NuxtLink class="editorial-button" to="/collections/shop">Explore collection</NuxtLink>
      </section>

      <section v-else class="order-list" aria-live="polite">
        <article v-for="order in orders" :key="order.order_no" class="order-card">
          <header>
            <div><small>Order {{ order.order_no }}</small><h2>{{ formatDate(order.created_at) }}</h2></div>
            <span class="status-pill" :class="`tone-${customerStatusTone(customerOrderFulfillmentStatus(order))}`">
              {{ customerOrderFulfillmentStatus(order) === 'UNSHIPPED' ? t('orderFulfillment.unshipped') : orderStatusLabel(customerOrderFulfillmentStatus(order)) }}
            </span>
          </header>
          <div class="order-body">
            <img v-if="orderPreview(order).image" :src="orderPreview(order).image!" :alt="orderPreview(order).name">
            <div v-else class="image-fallback">P°</div>
            <div class="order-copy">
              <strong>{{ orderPreview(order).name }}</strong>
              <p>{{ orderItemCount(order.items) }} pieces · {{ order.shipping_address.city }}, {{ order.shipping_address.country }}</p>
              <span>{{ t(customerOrderPaymentLabelKey(order)) }}</span>
            </div>
            <div class="order-meta">
              <strong>{{ formatMoney(order.total_amount, order.currency) }}</strong>
              <NuxtLink class="outline-button" :to="`/orders/${encodeURIComponent(order.order_no)}`">Details</NuxtLink>
              <button v-if="customerCanPayOrder(order)" class="ghost-button" type="button" @click="openCancel(order)">Cancel</button>
              <NuxtLink v-if="customerCanPayOrder(order)" class="editorial-button"
                        :to="`/orders/${encodeURIComponent(order.order_no)}/payment/result`">Pay</NuxtLink>
            </div>
          </div>
          <div v-if="cancelTarget === order.order_no" class="cancel-form">
            <label><span>Reason optional · max 200 characters</span>
              <textarea v-model="cancelReason" maxlength="200" rows="3" />
            </label>
            <div><button class="outline-button" type="button" @click="cancelTarget = null">Close</button>
              <button class="danger-button" type="button" :disabled="isCancelling || !canCancel" @click="cancelOrder(order)">Confirm cancellation</button>
            </div>
          </div>
        </article>
      </section>

      <nav v-if="totalPages > 1" class="pagination" aria-label="Order pagination">
        <button type="button" :disabled="page <= 1 || isLoading" @click="changePage(page - 1)">Previous</button>
        <span>Page {{ page }} of {{ totalPages }}</span>
        <button type="button" :disabled="page >= totalPages || isLoading" @click="changePage(page + 1)">Next</button>
      </nav>
    </div>
  </CustomerAccountShell>
</template>

<style scoped>
.orders-page { display: grid; gap: 26px; }
.editorial-notice { display: flex; align-items: center; justify-content: space-between; border: 1px solid rgba(107,23,33,.28); background: #fbf4f4; color: #6b1721; padding: 14px 16px; }
.editorial-notice button { border: 1px solid currentColor; background: transparent; padding: 7px 14px; }
.orders-toolbar { display: flex; justify-content: space-between; align-items: center; gap: 16px; }
.orders-toolbar button { display: inline-flex; align-items: center; gap: 8px; border: 1px solid #e6d9cb; background: transparent; padding: 9px 15px; }
.order-filters { display: flex; flex-wrap: wrap; gap: 8px; border-bottom: 1px solid #e6d9cb; padding-bottom: 16px; }
.order-filters button { border: 1px solid #e6d9cb; background: transparent; padding: 9px 15px; font-size: 11px; letter-spacing: .08em; text-transform: uppercase; }
.order-filters button.active { background: #6b1721; border-color: #6b1721; color: #f7f1e7; }
.orders-loading { display: grid; gap: 16px; }
.orders-loading div { height: 150px; background: linear-gradient(90deg, #ece4d8, #f8f3ea, #ece4d8); animation: shimmer 1.3s infinite; }
.editorial-empty { border: 1px solid #e6d9cb; background: #fffaf3; padding: clamp(34px, 5vw, 68px); text-align: center; }
.editorial-empty span { color: #6d6459; font-size: 12px; letter-spacing: .2em; }
.editorial-empty h2 { font-family: 'Playfair Display', Georgia, serif; font-size: clamp(28px, 4vw, 42px); margin: 12px 0; }
.editorial-empty p { color: #6d6459; margin: 0 0 24px; }
.order-list { display: grid; gap: 18px; }
.order-card { border: 1px solid #e6d9cb; background: #fffaf3; padding: 24px; }
.order-card header { display: flex; justify-content: space-between; align-items: start; gap: 16px; margin-bottom: 20px; }
.order-card small { color: #6d6459; font-size: 11px; }
.order-card h2 { font-family: 'Playfair Display', Georgia, serif; font-size: 22px; margin: 5px 0 0; }
.status-pill { font-size: 10px; text-transform: uppercase; letter-spacing: .08em; border: 1px solid currentColor; padding: 4px 8px; white-space: nowrap; }
.tone-warm { color: #75511a; } .tone-success { color: #285448; } .tone-accent { color: #3e5968; } .tone-muted { color: #6d6459; }
.order-body { display: grid; grid-template-columns: 84px minmax(0, 1fr) auto; gap: 20px; align-items: center; }
.order-body img, .image-fallback { width: 84px; height: 104px; object-fit: cover; display: grid; place-items: center; background: #f3e9e8; color: #6d6459; }
.order-copy strong { font-family: 'Playfair Display', Georgia, serif; font-size: 20px; }
.order-copy p { margin: 5px 0; color: #6d6459; }
.order-copy span { color: #6b1721; font-size: 12px; }
.order-meta { display: grid; justify-items: end; gap: 10px; }
.order-meta strong { font-size: 18px; }
.editorial-button, .outline-button, .ghost-button, .danger-button { display: inline-flex; align-items: center; justify-content: center; min-height: 38px; padding: 0 16px; font-size: 11px; letter-spacing: .08em; text-transform: uppercase; text-decoration: none; }
.editorial-button { border: 0; background: #6b1721; color: #f7f1e7; }
.outline-button { border: 1px solid #6b1721; background: transparent; color: #6b1721; }
.ghost-button { border: 1px solid #e6d9cb; background: transparent; color: #6d6459; }
.danger-button { border: 1px solid #9b2c2c; background: #9b2c2c; color: #fff; }
.danger-button:disabled { opacity: .5; cursor: not-allowed; }
.cancel-form { display: grid; gap: 16px; margin-top: 20px; border-top: 1px solid #e6d9cb; padding-top: 18px; }
.cancel-form label span { display: block; margin-bottom: 8px; color: #6d6459; font-size: 12px; }
.cancel-form textarea { width: 100%; box-sizing: border-box; resize: vertical; border: 1px solid #e6d9cb; padding: 12px; background: #fff; font: inherit; }
.cancel-form div { display: flex; justify-content: flex-end; gap: 10px; }
.pagination { display: flex; align-items: center; justify-content: space-between; gap: 16px; border-top: 1px solid #e6d9cb; padding-top: 18px; }
.pagination button { border: 1px solid #e6d9cb; background: transparent; padding: 9px 15px; }
.pagination button:disabled { opacity: .4; cursor: not-allowed; }
.pagination span { color: #6d6459; font-size: 12px; }
.spinning { animation: spin .8s linear infinite; }
@keyframes spin { to { transform: rotate(360deg); } }
@keyframes shimmer { 50% { opacity: .6; } }
button:focus-visible, a:focus-visible, textarea:focus-visible { outline: 2px solid #6b1721; outline-offset: 2px; }
@media (max-width: 760px) { .order-body { grid-template-columns: 1fr; } .order-meta { justify-items: stretch; } .orders-toolbar { align-items: stretch; flex-direction: column; } }
</style>
