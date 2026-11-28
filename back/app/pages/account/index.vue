<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import type {
  CustomerAddress,
  CustomerCart,
  CustomerOrder,
  CustomerProfile
} from '~/types/customer-account'
import { customerRequestMessage, useCustomerAccountApi } from '~/composables/useCustomerAccountApi'
import { customerOrderDisplayStatus, customerStatusTone, orderItemCount, parseProductSnapshot } from '~/utils/customer-display'

definePageMeta({ middleware: ['customer-auth'] })

const api = useCustomerAccountApi()
const session = useCustomerSession()
const { formatDate, formatMoney, orderStatusLabel } = useStorefrontI18n()

useHead(() => ({
  title: 'Account · Atelier',
  meta: [{ name: 'description', content: 'Your membership, orders and delivery in one quiet overview.' }]
}))

const profile = ref<CustomerProfile | null>(null)
const orders = ref<CustomerOrder[]>([])
const cart = ref<CustomerCart | null>(null)
const addresses = ref<CustomerAddress[]>([])
const isLoading = ref(true)
const requestError = ref('')
let disposed = false

const bagQuantity = computed(() => cart.value?.total_quantity || 0)
const bagSubtotal = computed(() => formatMoney(cart.value?.subtotal, 'USD'))
const pendingCount = computed(() => orders.value.filter(order => customerOrderDisplayStatus(order) === 'PENDING_PAYMENT').length)
const shippingCount = computed(() => orders.value.filter(order => customerOrderDisplayStatus(order) === 'SHIPPED').length)
const defaultAddress = computed(() => addresses.value.find(address => address.is_default) || addresses.value[0] || null)

async function loadOverview() {
  isLoading.value = true
  requestError.value = ''
  const userId = await session.requireSignIn()
  if (!userId || disposed) return
  try {
    const [profileResult, ordersResult, cartResult, addressResult] = await Promise.allSettled([
      profile.value ? Promise.resolve(profile.value) : api.getProfile(userId),
      api.getOrders(1, 5),
      cart.value ? Promise.resolve(cart.value) : api.getCart(),
      api.getAddresses()
    ])
    if (disposed) return
    if (profileResult.status === 'fulfilled') profile.value = profileResult.value
    if (ordersResult.status === 'fulfilled') orders.value = ordersResult.value.list || []
    if (cartResult.status === 'fulfilled') cart.value = cartResult.value
    if (addressResult.status === 'fulfilled') addresses.value = addressResult.value.list || []
    const failures = [profileResult, ordersResult, cartResult, addressResult].filter(result => result.status === 'rejected')
    if (failures.length && !profile.value && !orders.value.length && !cart.value) {
      throw failures[0].status === 'rejected' ? failures[0].reason : new Error('Account unavailable.')
    }
    if (failures.length) requestError.value = customerRequestMessage(
      failures[0].status === 'rejected' ? failures[0].reason : null,
      'Some account details could not be loaded.'
    )
  } catch (error: unknown) {
    requestError.value = customerRequestMessage(error, 'Account could not be loaded.')
  } finally {
    if (!disposed) isLoading.value = false
  }
}

function latestOrderPreview(order: CustomerOrder) {
  const first = order.items[0]
  if (!first) return { name: 'Pelissa piece', image: null as string | null }
  return parseProductSnapshot(first.product_snapshot)
}

onMounted(() => { void loadOverview() })
onBeforeUnmount(() => { disposed = true })
</script>

<template>
  <CustomerAccountShell
    eyebrow="Member atelier"
    title="Your account"
    intro="Tailoring records, deliveries and preferences, held in calm editorial order."
    :profile="profile"
  >
    <div class="account-dashboard" :aria-busy="isLoading">
      <div v-if="requestError" class="editorial-notice" role="alert">
        <UIcon name="i-lucide-triangle-alert" /><span>{{ requestError }}</span>
        <button type="button" :disabled="isLoading" @click="loadOverview">Retry</button>
      </div>

      <div v-if="isLoading" class="dashboard-grid" aria-live="polite">
        <div v-for="index in 4" :key="index" class="skeleton-panel" />
      </div>

      <template v-else>
        <div class="dashboard-grid">
          <NuxtLink class="dashboard-stat" to="/cart">
            <span>Shopping bag</span><strong>{{ bagQuantity }}</strong><small>{{ bagSubtotal }}</small>
          </NuxtLink>
          <NuxtLink class="dashboard-stat" to="/account/orders">
            <span>Awaiting payment</span><strong>{{ pendingCount }}</strong><small>Review or pay</small>
          </NuxtLink>
          <NuxtLink class="dashboard-stat" to="/account/orders">
            <span>In transit</span><strong>{{ shippingCount }}</strong><small>Track delivery</small>
          </NuxtLink>
          <article class="dashboard-stat">
            <span>Default address</span><strong>{{ defaultAddress?.name || '—' }}</strong>
            <small>{{ defaultAddress ? `${defaultAddress.city}, ${defaultAddress.country_code}` : 'Add an address' }}</small>
          </article>
        </div>

        <div class="dashboard-columns">
          <section class="editorial-panel">
            <header><p>Recent orders</p><h2>Latest records</h2></header>
            <div v-if="!orders.length" class="empty-state">
              <span>No. 01</span><strong>No orders yet</strong>
              <NuxtLink class="editorial-button" to="/collections/shop">Explore collection</NuxtLink>
            </div>
            <ul v-else class="order-preview-list">
              <li v-for="order in orders" :key="order.order_no">
                <img v-if="latestOrderPreview(order).image" :src="latestOrderPreview(order).image!" :alt="latestOrderPreview(order).name">
                <div v-else class="image-fallback">P°</div>
                <div><small>{{ formatDate(order.created_at) }}</small><strong>{{ latestOrderPreview(order).name }}</strong></div>
                <span class="status-pill" :class="`tone-${customerStatusTone(customerOrderDisplayStatus(order))}`">
                  {{ orderStatusLabel(customerOrderDisplayStatus(order)) }}
                </span>
                <strong>{{ formatMoney(order.total_amount, order.currency) }}</strong>
                <NuxtLink :to="`/orders/${encodeURIComponent(order.order_no)}`">View</NuxtLink>
              </li>
            </ul>
            <NuxtLink class="panel-link" to="/account/orders">All orders</NuxtLink>
          </section>

          <section class="editorial-panel">
            <header><p>Shopping bag</p><h2>Ready when you are</h2></header>
            <div class="bag-preview">
              <strong>{{ bagQuantity }} pieces</strong><p>{{ bagSubtotal }} subtotal</p>
              <NuxtLink class="editorial-button" to="/cart">Review bag</NuxtLink>
            </div>
            <header><p>Profile</p><h2>Member details</h2></header>
            <dl class="profile-preview">
              <div><dt>Email</dt><dd>{{ profile?.email || '—' }}</dd></div>
              <div><dt>Username</dt><dd>{{ profile?.username || '—' }}</dd></div>
              <div><dt>Currency</dt><dd>{{ profile?.currency || 'USD' }}</dd></div>
            </dl>
            <NuxtLink class="panel-link" to="/account/profile">Edit profile</NuxtLink>
          </section>
        </div>
      </template>
    </div>
  </CustomerAccountShell>
</template>

<style scoped>
.account-dashboard { display: grid; gap: 28px; }
.editorial-notice { display: flex; align-items: center; justify-content: space-between; gap: 12px; border: 1px solid rgba(107,23,33,.28); background: #fbf4f4; color: #6b1721; padding: 14px 16px; }
.editorial-notice button { border: 1px solid currentColor; background: transparent; padding: 7px 14px; }
.dashboard-grid { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 18px; }
.dashboard-stat { display: grid; gap: 5px; border: 1px solid #e6d9cb; background: #fffaf3; padding: 22px; text-decoration: none; color: inherit; }
.dashboard-stat span { color: #6b1721; font-size: 10px; letter-spacing: .16em; text-transform: uppercase; }
.dashboard-stat strong { font-family: 'Playfair Display', Georgia, serif; font-size: 32px; font-weight: 500; }
.dashboard-stat small { color: #6d6459; }
.dashboard-columns { display: grid; grid-template-columns: 1.25fr .75fr; gap: 28px; align-items: start; }
.editorial-panel { border: 1px solid #e6d9cb; background: #fffaf3; padding: 28px; }
.editorial-panel header { display: grid; gap: 5px; margin-bottom: 22px; }
.editorial-panel p { margin: 0; color: #6b1721; font-size: 10px; letter-spacing: .18em; text-transform: uppercase; }
.editorial-panel h2 { font-family: 'Playfair Display', Georgia, serif; font-size: 26px; margin: 0; }
.order-preview-list { list-style: none; margin: 0; padding: 0; display: grid; gap: 16px; }
.order-preview-list li { display: grid; grid-template-columns: 62px minmax(0, 1fr) auto auto auto; align-items: center; gap: 16px; border-bottom: 1px solid #e6d9cb; padding-bottom: 15px; }
.order-preview-list img, .image-fallback { width: 62px; height: 76px; object-fit: cover; display: grid; place-items: center; background: #f3e9e8; color: #6d6459; }
.order-preview-list small { display: block; color: #6d6459; }
.order-preview-list > div:last-of-type strong { font-family: 'Playfair Display', Georgia, serif; font-size: 18px; }
.status-pill { font-size: 10px; text-transform: uppercase; letter-spacing: .08em; border: 1px solid currentColor; padding: 4px 8px; }
.tone-warm { color: #75511a; } .tone-success { color: #285448; } .tone-accent { color: #3e5968; } .tone-muted { color: #6d6459; }
.panel-link { display: inline-flex; margin-top: 16px; color: #6b1721; }
.empty-state { display: grid; justify-items: center; gap: 12px; padding: 26px; text-align: center; color: #6d6459; }
.bag-preview { display: grid; gap: 7px; margin-bottom: 32px; }
.bag-preview strong { font-family: 'Playfair Display', Georgia, serif; font-size: 28px; }
.bag-preview p { margin: 0; color: #6d6459; }
.profile-preview { display: grid; gap: 12px; margin: 0 0 18px; }
.profile-preview div { display: flex; justify-content: space-between; gap: 12px; }
.profile-preview dt { color: #6d6459; } .profile-preview dd { margin: 0; }
.editorial-button { display: inline-flex; align-items: center; justify-content: center; min-height: 44px; padding: 0 20px; border: 0; background: #6b1721; color: #f7f1e7; text-decoration: none; font-size: 11px; letter-spacing: .1em; text-transform: uppercase; }
.skeleton-panel { height: 180px; border: 1px solid #e6d9cb; background: linear-gradient(90deg, #ece4d8, #f8f3ea, #ece4d8); animation: shimmer 1.3s infinite; }
@keyframes shimmer { 50% { opacity: .6; } }
button:focus-visible, a:focus-visible { outline: 2px solid #6b1721; outline-offset: 2px; }
@media (max-width: 1040px) { .dashboard-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); } .dashboard-columns { grid-template-columns: 1fr; } }
@media (max-width: 560px) { .dashboard-grid { grid-template-columns: 1fr; } .order-preview-list li { grid-template-columns: 58px minmax(0, 1fr); } }
</style>
