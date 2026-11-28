<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { useCustomerSession } from '~/composables/useCustomerSession'
import { useCustomerAccountApi } from '~/composables/useCustomerAccountApi'
import { customerRequestMessage } from '~/composables/useCustomerAccountApi'
import type { CustomerOrder, CustomerOrderItem, CustomerShipment } from '~/types/customer-account'

definePageMeta({ middleware: ['customer-auth'] })

type RequestType = 'RETURN' | 'EXCHANGE' | 'SIZE_EXCHANGE'
type ReasonCode = 'FIT' | 'QUALITY' | 'DAMAGED' | 'WRONG_ITEM' | 'PREFERENCE' | 'OTHER'
type Resolution = 'REFUND' | 'REPLACEMENT' | 'STORE_CREDIT'
type FormStage = 'draft' | 'validating' | 'submitting' | 'submitted'

interface ReturnSubmission {
  request_type: RequestType
  contact_name: string
  contact_email: string
  reason_code: ReasonCode
  reason_detail: string
  item_ids: number[]
  preferred_resolution: Resolution
  exchange_size?: string
  include_return_shipping?: boolean
  agree_hygiene_policy: boolean
}

const api = useCustomerAccountApi()
const session = useCustomerSession()
const route = useRoute()
const orders = ref<CustomerOrder[]>([])
const shipments = ref<CustomerShipment[]>([])
const selectedOrderNo = ref(typeof route.query.order_no === 'string' ? route.query.order_no : '')
const selectedOrder = computed(() => orders.value.find(order => order.order_no === selectedOrderNo.value) ?? null)
const form = reactive({
  request_type: 'RETURN' as RequestType,
  contact_name: '',
  contact_email: '',
  reason_code: 'FIT' as ReasonCode,
  reason_detail: '',
  preferred_resolution: 'REFUND' as Resolution,
  exchange_size: '',
  include_return_shipping: false,
  agree_hygiene_policy: false
})
const selectedItemIds = ref<number[]>([])
const stage = ref<FormStage>('draft')
const ordersLoading = ref(false)
const submitError = ref('')
const submittedResult = ref<{ request_no: string, status: string, submitted_at: string } | null>(null)
let idempotencyKey = ''

const eligibleStatuses = new Set(['PAID', 'SHIPPED', 'DELIVERED', 'COMPLETED'])
const validationErrors = ref<string[]>([])
const orderItems = computed(() => selectedOrder.value?.items ?? [])
const selectedItems = computed(() => orderItems.value.filter(item => selectedItemIds.value.includes(item.id)))
const isBusy = computed(() => stage.value === 'validating' || stage.value === 'submitting')

function readSnapshot(productSnapshot: string) {
  try {
    const parsed = JSON.parse(productSnapshot) as { name?: unknown }
    return typeof parsed.name === 'string' && parsed.name.trim() ? parsed.name : 'Order item'
  } catch {
    return 'Order item'
  }
}

function toggleItem(itemId: number) {
  selectedItemIds.value = selectedItemIds.value.includes(itemId)
    ? selectedItemIds.value.filter(id => id !== itemId)
    : [...selectedItemIds.value, itemId]
}

function validateForm() {
  const errors: string[] = []
  if (!selectedOrder.value) errors.push('Select an eligible order.')
  if (!form.contact_name.trim()) errors.push('Contact name is required.')
  if (!/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(form.contact_email.trim())) errors.push('Enter a valid contact email.')
  if (form.reason_detail.trim().length < 20) errors.push('Describe the issue with at least 20 characters.')
  if (selectedItemIds.value.length < 1) errors.push('Select at least one item.')
  if (form.request_type === 'SIZE_EXCHANGE' && !form.exchange_size.trim()) errors.push('Exchange size is required.')
  if (!form.agree_hygiene_policy) errors.push('The hygiene policy must be accepted.')
  return errors
}

function buildSubmission(): ReturnSubmission {
  const payload: ReturnSubmission = {
    request_type: form.request_type,
    contact_name: form.contact_name.trim(),
    contact_email: form.contact_email.trim(),
    reason_code: form.reason_code,
    reason_detail: form.reason_detail.trim(),
    item_ids: [...selectedItemIds.value],
    preferred_resolution: form.preferred_resolution,
    agree_hygiene_policy: true
  }
  if (form.request_type === 'SIZE_EXCHANGE') payload.exchange_size = form.exchange_size.trim()
  if (form.request_type === 'RETURN') payload.include_return_shipping = form.include_return_shipping
  return payload
}

async function submitRequest() {
  if (isBusy.value) return
  submitError.value = ''
  stage.value = 'validating'
  const errors = validateForm()
  validationErrors.value = errors
  if (errors.length || !selectedOrder.value) {
    stage.value = 'draft'
    return
  }

  if (!idempotencyKey) {
    idempotencyKey = `returns-${crypto.randomUUID()}`.replace(/[^a-zA-Z0-9._:-]/g, '')
  }
  stage.value = 'submitting'
  try {
    submittedResult.value = await api.postReturnExchangeRequest(
      selectedOrder.value.order_no,
      buildSubmission(),
      idempotencyKey
    )
    stage.value = 'submitted'
  } catch (error: unknown) {
    submittedResult.value = null
    submitError.value = customerRequestMessage(error, 'The request could not be submitted. Please try again later.')
    stage.value = 'draft'
  }
}

async function loadOrderData() {
  ordersLoading.value = true
  submitError.value = ''
  try {
    const userId = await session.requireSignIn('/returns-exchange')
    if (!userId) return
    const requestedOrderNo = selectedOrderNo.value
    const result = await api.getOrders(1, 25)
    orders.value = (result.list || []).filter(order => eligibleStatuses.has(order.status))
    if (requestedOrderNo && !orders.value.some(order => order.order_no === requestedOrderNo)) {
      try {
        const detail = await api.getOrder(requestedOrderNo)
        if (eligibleStatuses.has(detail.status)) orders.value.unshift(detail)
      } catch {
        // Candidate stays unavailable without exposing a fake order.
      }
    }
    if (selectedOrder.value) {
      const shipmentResult = await api.getShipments(selectedOrder.value.order_no)
      shipments.value = shipmentResult.list || []
    }
  } catch (error: unknown) {
    submitError.value = customerRequestMessage(error, 'Order details are temporarily unavailable.')
  } finally {
    ordersLoading.value = false
  }
}

onMounted(() => void loadOrderData())

useHead(() => ({
  title: 'Returns and Exchange | Pelissa',
  meta: [{ name: 'description', content: 'Start an eligible lingerie return or exchange request.' }]
}))
</script>

<template>
  <main class="store-page returns-page" :aria-busy="ordersLoading || isBusy">
    <StoreHeader />

    <section class="returns-hero">
      <div class="store-container">
        <p class="store-eyebrow">Service</p>
        <h1>Return with clarity</h1>
        <p>Sign in to choose an eligible order. Unworn pieces are reviewed against the hygiene policy and delivery window.</p>
      </div>
    </section>

    <section class="store-container returns-body" aria-live="polite">
      <div v-if="submittedResult" class="returns-success" role="status">
        <UIcon name="i-lucide-circle-check" />
        <h2>Request submitted</h2>
        <p>Reference <strong>{{ submittedResult.request_no }}</strong> · {{ submittedResult.status }} · {{ submittedResult.submitted_at }}</p>
        <NuxtLink to="/account/orders">View orders</NuxtLink>
      </div>

      <template v-else>
        <div v-if="submitError" class="returns-alert" role="alert">{{ submitError }}</div>

        <div class="returns-layout">
          <section class="returns-order" aria-labelledby="orders-title">
            <div class="returns-panel-head">
              <p class="store-eyebrow">01 — Order</p>
              <h2 id="orders-title">Eligible orders</h2>
            </div>
            <div v-if="ordersLoading" class="returns-loading"><UIcon name="i-lucide-loader-circle" class="is-spinning" /> Loading orders…</div>
            <div v-else-if="!orders.length" class="returns-empty"><UIcon name="i-lucide-inbox" /><p>No eligible orders are available.</p></div>
            <label v-for="order in orders" v-else :key="order.order_no" class="returns-order-row">
              <input v-model="selectedOrderNo" type="radio" name="return_order" :value="order.order_no">
              <span class="returns-order-copy">
                <strong>{{ order.order_no }}</strong>
                <span>{{ order.status }} · {{ order.currency }} {{ order.total_amount }}</span>
              </span>
            </label>
          </section>

          <section class="returns-form-panel" aria-labelledby="form-title" aria-busy="isBusy">
            <div class="returns-panel-head">
              <p class="store-eyebrow">02 — Request</p>
              <h2 id="form-title">Request details</h2>
            </div>

            <form class="returns-form" novalidate @submit.prevent="submitRequest">
              <fieldset>
                <legend>Items</legend>
                <div v-if="!selectedOrder" class="returns-inline-empty">Select an eligible order first.</div>
                <label v-for="item in orderItems" v-else :key="item.id" class="returns-item">
                  <input type="checkbox" :checked="selectedItemIds.includes(item.id)" @change="toggleItem(item.id)">
                  <span>{{ readSnapshot(item.product_snapshot) }} × {{ item.quantity }}</span>
                </label>
              </fieldset>

              <fieldset>
                <legend>Contact</legend>
                <label for="return-name">Contact name</label>
                <input id="return-name" v-model="form.contact_name" type="text" maxlength="80" autocomplete="name">
                <label for="return-email">Contact email</label>
                <input id="return-email" v-model="form.contact_email" type="email" maxlength="254" autocomplete="email">
              </fieldset>

              <fieldset>
                <legend>Request</legend>
                <label for="request-type">Type</label>
                <select id="request-type" v-model="form.request_type">
                  <option value="RETURN">Return</option>
                  <option value="EXCHANGE">Exchange</option>
                  <option value="SIZE_EXCHANGE">Size exchange</option>
                </select>
                <label for="reason-code">Reason</label>
                <select id="reason-code" v-model="form.reason_code">
                  <option value="FIT">Fit</option>
                  <option value="QUALITY">Quality</option>
                  <option value="DAMAGED">Damaged</option>
                  <option value="WRONG_ITEM">Wrong item</option>
                  <option value="PREFERENCE">Preference</option>
                  <option value="OTHER">Other</option>
                </select>
                <label for="reason-detail">Details</label>
                <textarea id="reason-detail" v-model="form.reason_detail" rows="5" minlength="20" maxlength="2000" />
                <label for="preferred-resolution">Preferred resolution</label>
                <select id="preferred-resolution" v-model="form.preferred_resolution">
                  <option value="REFUND">Refund</option>
                  <option value="REPLACEMENT">Replacement</option>
                  <option value="STORE_CREDIT">Store credit</option>
                </select>
                <div v-if="form.request_type === 'SIZE_EXCHANGE'" class="returns-field">
                  <label for="exchange-size">Desired size</label>
                  <input id="exchange-size" v-model="form.exchange_size" type="text" maxlength="40">
                </div>
                <label v-if="form.request_type === 'RETURN'" class="returns-checkbox">
                  <input v-model="form.include_return_shipping" type="checkbox"> Request return shipping support
                </label>
                <label class="returns-checkbox">
                  <input v-model="form.agree_hygiene_policy" type="checkbox"> I confirm the hygiene and unworn condition policy
                </label>
              </fieldset>

              <div v-if="validationErrors.length" class="returns-validation" role="alert">
                <UIcon name="i-lucide-circle-alert" />
                <ul><li v-for="message in validationErrors" :key="message">{{ message }}</li></ul>
              </div>

              <button class="returns-submit" type="submit" :disabled="isBusy">
                {{ isBusy ? 'Submitting…' : 'Submit request' }}
              </button>
            </form>
          </section>

          <aside class="returns-side" aria-labelledby="policy-title">
            <h2 id="policy-title">Before you submit</h2>
            <ul>
              <li>Unworn, unwashed pieces with hygiene protection intact.</li>
              <li>One request per order; keep the dispatch note available.</li>
              <li>Delivery windows and carrier data come from the selected order.</li>
            </ul>
            <div v-if="shipments.length" class="returns-shipment">
              <h3>Delivery references</h3>
              <p v-for="shipment in shipments" :key="shipment.shipment_no">{{ shipment.carrier }} · {{ shipment.tracking_no || shipment.shipment_no }}</p>
            </div>
          </aside>
        </div>
      </template>
    </section>

    <StoreFooter />
  </main>
</template>

<style scoped>
.returns-hero { padding: clamp(62px, 7.5vw, 118px) 0; background: var(--store-linen); border-bottom: 1px solid var(--store-line); }
.returns-hero h1 { max-width: 740px; margin: 0; color: var(--store-wine-dark); font-family: 'Playfair Display', Georgia, serif; font-size: clamp(44px, 5.6vw, 86px); font-weight: 500; letter-spacing: -.05em; line-height: .96; }
.returns-hero p { max-width: 620px; margin: 22px 0 0; color: var(--store-muted); font-size: 15px; line-height: 1.7; }
.returns-body { padding-top: clamp(42px, 5vw, 72px); padding-bottom: clamp(72px, 9vw, 126px); }
.returns-layout { display: grid; grid-template-columns: minmax(260px, .9fr) minmax(0, 1.5fr) minmax(220px, .65fr); gap: 16px; align-items: start; }
.returns-order, .returns-form-panel, .returns-side { border: 1px solid var(--store-line); background: rgba(255,255,255,.58); }
.returns-order, .returns-side { padding: 26px; }
.returns-form-panel { padding: clamp(24px, 3vw, 34px); }
.returns-panel-head h2, .returns-side h2 { margin: 0; color: var(--store-ink); font-family: 'Playfair Display', Georgia, serif; font-size: clamp(25px, 2.5vw, 34px); font-weight: 500; letter-spacing: -.03em; }
.returns-order-row { display: flex; align-items: flex-start; gap: 11px; padding: 15px 0; border-bottom: 1px solid var(--store-line); cursor: pointer; }
.returns-order-row:last-of-type { border-bottom: 0; padding-bottom: 0; }
.returns-order-copy { display: grid; gap: 5px; }
.returns-order-copy strong { color: var(--store-ink); font-size: 13px; }
.returns-order-copy span:last-child { color: var(--store-muted); font-size: 11px; }
.returns-form { margin-top: 24px; }
.returns-form fieldset { margin: 0 0 28px; padding: 0; border: 0; }
.returns-form legend, .returns-form label:not(.returns-checkbox):not(.returns-item), .returns-form fieldset > .returns-field > label { margin-bottom: 8px; color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .07em; text-transform: uppercase; }
.returns-form legend { display: block; margin-bottom: 16px; }
.returns-form input[type='text'], .returns-form input[type='email'], .returns-form select, .returns-form textarea { width: 100%; min-height: 45px; padding: 11px 13px; margin-bottom: 14px; border: 1px solid var(--store-line); color: var(--store-ink); background: #fffdfb; }
.returns-form textarea { min-height: 130px; resize: vertical; }
.returns-item, .returns-checkbox { display: flex; align-items: flex-start; gap: 9px; margin-bottom: 10px; color: var(--store-muted); font-family: inherit; font-size: 12px; line-height: 1.5; text-transform: none; }
.returns-inline-empty { padding: 16px; border: 1px dashed var(--store-line); color: var(--store-muted); font-size: 12px; }
.returns-validation { display: flex; gap: 10px; margin-bottom: 18px; padding: 13px 15px; color: var(--store-wine-dark); background: #f7e9e7; font-size: 12px; line-height: 1.6; }
.returns-validation ul { flex: 1; margin: 0; padding-left: 17px; }
.returns-submit { width: 100%; min-height: 50px; border: 1px solid var(--store-ink); color: #fff; background: var(--store-ink); cursor: pointer; font-family: 'DM Mono', monospace; font-size: 10px; letter-spacing: .08em; text-transform: uppercase; }
.returns-submit:disabled { color: var(--store-muted); background: var(--store-linen); cursor: not-allowed; border-color: var(--store-line); }
.returns-submit:not(:disabled):hover { color: var(--store-ink); background: transparent; }
.returns-side { color: var(--store-muted); }
.returns-side ul { margin: 18px 0 0; padding-left: 18px; font-size: 12px; line-height: 1.7; }
.returns-side li + li { margin-top: 9px; }
.returns-shipment { margin-top: 22px; padding-top: 18px; border-top: 1px solid var(--store-line); }
.returns-shipment h3 { margin: 0; color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 9px; text-transform: uppercase; }
.returns-shipment p { margin: 9px 0 0; font-size: 11px; }
.returns-success { display: grid; place-items: center; min-height: 340px; padding: 42px; border: 1px solid rgba(154,64,85,.3); background: rgba(255,255,255,.65); text-align: center; }
.returns-success h2 { margin: 16px 0 0; color: var(--store-ink); font-family: 'Playfair Display', Georgia, serif; font-size: clamp(30px, 3vw, 44px); font-weight: 500; }
.returns-success p { margin: 14px 0 0; color: var(--store-muted); font-size: 13px; }
.returns-success a { margin-top: 22px; color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .08em; text-decoration: none; text-transform: uppercase; }
.returns-alert { margin-bottom: 16px; padding: 14px 16px; color: var(--store-wine-dark); background: #f7e9e7; font-size: 12px; }
.returns-loading, .returns-empty { display: flex; align-items: center; gap: 9px; min-height: 130px; color: var(--store-muted); font-size: 12px; }
.returns-empty { justify-content: center; }
.returns-empty .iconify, .returns-success .iconify { width: 20px; height: 20px; color: var(--store-wine); }
.is-spinning { animation: returns-spin .8s linear infinite; }
@keyframes returns-spin { to { transform: rotate(360deg); } }
.returns-page :deep(a:focus-visible), .returns-page :deep(button:focus-visible), .returns-page :deep(input:focus-visible), .returns-page :deep(select:focus-visible), .returns-page :deep(textarea:focus-visible) { outline: 2px solid var(--store-wine); outline-offset: 2px; }
@media (max-width: 1040px) { .returns-layout { grid-template-columns: 1fr 1fr; } .returns-side { grid-column: 1 / -1; } }
@media (max-width: 720px) { .returns-layout { grid-template-columns: 1fr; } .returns-page :deep(.returns-form input), .returns-page :deep(.returns-form select), .returns-page :deep(.returns-form textarea) { font-size: 16px; } }
@media (prefers-reduced-motion: reduce) { .is-spinning { animation: none; } }
</style>
