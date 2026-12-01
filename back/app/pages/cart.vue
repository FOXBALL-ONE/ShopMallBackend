<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import type { CustomerProfile } from '~/types/customer-account'
import { customerRequestMessage, useCustomerAccountApi } from '~/composables/useCustomerAccountApi'
import { customerCartItemPurchasable, customerCartItemVariant, customerCartQuantityTarget } from '~/utils/customer-display'
import { useStorefrontI18n } from '~/composables/useStorefrontI18n'

definePageMeta({ middleware: ['customer-auth'] })

const api = useCustomerAccountApi()
const customerCart = useCustomerCart()
const session = useCustomerSession()
const toast = useToast()
const { formatMoney, t } = useStorefrontI18n()

useHead(() => ({
  title: 'Cart · Pelissa',
  meta: [{ name: 'description', content: 'Review selected lingerie, quantities and checkout totals.' }]
}))

const profile = ref<CustomerProfile | null>(null)
const isInitializing = ref(true)
const initializedError = ref('')
const localBusyItemId = ref<number | null>(null)
const isClearing = ref(false)
let disposed = false

const items = computed(() => customerCart.items.value)
const unavailableItems = computed(() => items.value.filter(item => !customerCartItemPurchasable(item)))
const selectedCount = computed(() => customerCart.selectedItems.value.reduce((total, item) => total + item.quantity, 0))
const { shippingCountryPolicy } = useStorefrontRegion()
const shippingPreview = computed(() => shippingFeeForSubtotal(shippingCountryPolicy.value, customerCart.selectedSubtotal.value))

async function initialize() {
  isInitializing.value = true
  initializedError.value = ''
  const userId = await session.requireSignIn()
  if (!userId || disposed) return
  try {
    const [cartResult, profileResult] = await Promise.all([
      customerCart.refresh(true).catch(error => {
        throw error
      }),
      profile.value ? Promise.resolve(profile.value) : api.getProfile(userId)
    ])
    if (disposed || session.userId.value !== userId) return
    profile.value = profileResult
    if (!cartResult) throw new Error(t('cartPage.errors.load'))
  } catch (error: unknown) {
    if (!disposed) initializedError.value = customerRequestMessage(error, t('cartPage.errors.load'))
  } finally {
    if (!disposed) isInitializing.value = false
  }
}

function itemVariant(item: typeof items.value[number]) {
  return customerCartItemVariant(item) || item.sku
}

function maxQuantity(item: typeof items.value[number]) {
  return Math.max(1, Math.min(item.stock, 99))
}

function quantityBusy(item: typeof items.value[number]) {
  return customerCart.isBusy.value || localBusyItemId.value !== null || customerCart.pendingCleanupIds.value.has(item.id)
}

async function changeQuantity(item: typeof items.value[number], requested: number) {
  if (quantityBusy(item)) return
  const quantity = customerCartQuantityTarget(item, requested)
  if (quantity === null) return
  localBusyItemId.value = item.id
  try {
    await customerCart.updateItem(item.id, quantity)
  } catch (error: unknown) {
    toast.add({
      title: t('cartPage.errors.updateTitle'),
      description: customerRequestMessage(error, t('cartPage.errors.update')),
      color: 'error'
    })
  } finally {
    localBusyItemId.value = null
  }
}

function commitQuantity(item: typeof items.value[number], event: Event) {
  const input = event.target as HTMLInputElement
  const requested = input.valueAsNumber
  input.value = String(item.quantity)
  return changeQuantity(item, requested)
}

async function removeItem(item: typeof items.value[number]) {
  if (customerCart.isBusy.value || localBusyItemId.value) return
  localBusyItemId.value = item.id
  try {
    await customerCart.removeItem(item.id)
    toast.add({
      title: t('cartPage.notices.removedTitle'),
      description: t('cartPage.notices.removedDescription', { name: item.name }),
      color: 'success'
    })
  } catch (error: unknown) {
    toast.add({
      title: t('cartPage.errors.removeTitle'),
      description: customerRequestMessage(error, t('cartPage.errors.remove')),
      color: 'error'
    })
  } finally {
    localBusyItemId.value = null
  }
}

async function clearCart() {
  if (customerCart.isBusy.value || isClearing.value || !items.value.length) return
  if (import.meta.client && !window.confirm(t('cartPage.clearConfirm'))) return
  isClearing.value = true
  try {
    await customerCart.clear()
    toast.add({
      title: t('cartPage.notices.clearedTitle'),
      description: t('cartPage.notices.clearedDescription'),
      color: 'success'
    })
  } catch (error: unknown) {
    toast.add({
      title: t('cartPage.errors.clearTitle'),
      description: customerRequestMessage(error, t('cartPage.errors.clear')),
      color: 'error'
    })
  } finally {
    isClearing.value = false
  }
}

async function beginCheckout() {
  if (!customerCart.canCheckout.value) return
  try {
    await navigateTo('/checkout')
  } catch {
    toast.add({
      title: t('checkoutPage.errors.temporarilyUnavailable'),
      description: t('checkoutPage.errors.prepare'),
      color: 'error'
    })
  }
}

onMounted(() => {
  void initialize()
})

onBeforeUnmount(() => {
  disposed = true
})
</script>

<template>
  <CustomerAccountShell
    :eyebrow="t('cartPage.eyebrow')"
    :title="t('cartPage.title')"
    :intro="t('cartPage.intro')"
    :profile="profile"
  >
    <div class="transaction-page" :aria-busy="isInitializing || customerCart.isBusy.value">
      <div v-if="initializedError || customerCart.requestError.value" class="transaction-notice" role="alert">
        <UIcon name="i-lucide-triangle-alert" />
        <span>{{ initializedError || customerCart.requestError.value }}</span>
        <button type="button" :disabled="isInitializing" @click="initialize">{{ t('common.actions.retry') }}</button>
      </div>

      <div v-if="customerCart.unavailableSelection.value.length" class="transaction-notice" role="status">
        <UIcon name="i-lucide-package-x" />
        <span>{{ t('cartPage.unavailableWarning', customerCart.unavailableSelection.value.length) }}</span>
        <button type="button" :disabled="customerCart.isBusy.value" @click="customerCart.acknowledgeUnavailableItems()">
          {{ t('common.actions.continue') }}
        </button>
      </div>

      <div v-if="isInitializing" class="editorial-skeleton" aria-live="polite">
        <span class="visually-hidden">Loading shopping bag</span>
        <div v-for="index in 3" :key="index" />
      </div>

      <section v-else-if="!items.length" class="editorial-empty" aria-live="polite">
        <span>01</span>
        <h2>Nothing chosen yet</h2>
        <p>Explore the collection and return when your selection is complete.</p>
        <NuxtLink class="editorial-button" to="/collections/shop">Explore collection</NuxtLink>
      </section>

      <div v-else class="bag-layout">
        <section class="bag-lines" aria-live="polite">
          <article
            v-for="item in items"
            :key="item.id"
            class="bag-line"
            :class="{ unavailable: !customerCartItemPurchasable(item) }"
          >
            <label class="line-select">
              <input
                type="checkbox"
                :checked="!customerCart.pendingCleanupIds.value.has(item.id) && customerCart.selectedItemIds.value?.includes(item.id)"
                :disabled="!customerCartItemPurchasable(item) || customerCart.isBusy.value || customerCart.pendingCleanupIds.value.has(item.id)"
                @change="customerCart.selectItem(item.id, ($event.target as HTMLInputElement).checked)"
              >
            </label>
            <div class="line-media">
              <img v-if="item.primary_image" :src="item.primary_image" :alt="item.name">
              <UIcon v-else name="i-lucide-image" />
            </div>
            <div class="line-copy">
              <span class="line-index">{{ item.sku }}</span>
              <h2>{{ item.name }}</h2>
              <p>{{ item.color }} · {{ itemVariant(item) }}</p>
              <small v-if="customerCart.pendingCleanupIds.value.has(item.id)">{{ t('cartPage.orderedItem') }}</small>
              <small v-else-if="!customerCartItemPurchasable(item)">{{ t('cartPage.unavailableSelection') }}</small>
              <small v-else-if="item.stock <= 5">{{ t('cartPage.lowStock', item.stock) }}</small>
            </div>
            <div class="line-controls">
              <div class="quantity-control">
                <button
                  type="button"
                  aria-label="Decrease quantity"
                  :disabled="quantityBusy(item) || customerCartQuantityTarget(item, item.quantity - 1) === null"
                  @click="changeQuantity(item, item.quantity - 1)"
                >−</button>
                <input
                  :value="item.quantity"
                  type="number"
                  min="1"
                  step="1"
                  aria-label="Quantity"
                  :max="maxQuantity(item)"
                  :disabled="quantityBusy(item)"
                  @change="commitQuantity(item, $event)"
                >
                <button
                  type="button"
                  aria-label="Increase quantity"
                  :disabled="quantityBusy(item) || item.quantity >= maxQuantity(item) || customerCartQuantityTarget(item, item.quantity + 1) === null"
                  @click="changeQuantity(item, item.quantity + 1)"
                >+</button>
              </div>
              <strong>{{ formatMoney(item.line_total, 'USD') }}</strong>
              <button class="text-action" type="button" :disabled="localBusyItemId === item.id || customerCart.isBusy.value" @click="removeItem(item)">
                {{ t('cartPage.remove') }}
              </button>
            </div>
          </article>

          <footer class="bag-actions">
            <button class="text-action" type="button" :disabled="customerCart.isBusy.value || isClearing || !items.length" @click="clearCart">
              {{ t('cartPage.clear') }}
            </button>
          </footer>
        </section>

        <aside class="bag-summary" aria-label="Order summary">
          <p class="store-eyebrow">Summary</p>
          <h2>{{ t('cartPage.pieces', selectedCount) }}</h2>
          <dl>
            <div><dt>{{ t('cartPage.subtotal') }}</dt><dd>{{ formatMoney(customerCart.selectedSubtotal.value, 'USD') }}</dd></div>
            <div><dt>Shipping preview</dt><dd>{{ shippingPreview === null ? t('shippingPolicy.unavailable') : formatMoney(shippingPreview, 'USD') }}</dd></div>
            <div><dt>Estimated tax</dt><dd>Calculated at checkout</dd></div>
          </dl>
          <button
            class="editorial-button full"
            type="button"
            :disabled="!customerCart.canCheckout.value || isInitializing"
            @click="beginCheckout"
          >
            {{ t('cartPage.secureCheckout') }}
          </button>
          <p v-if="!customerCart.canCheckout.value && items.length" class="summary-hint">
            Select at least one available piece. Checkout supports 1–10 lines.
          </p>
          <p class="summary-note">{{ t('shippingPolicy.checkoutQuote') }}</p>
        </aside>
      </div>
    </div>
  </CustomerAccountShell>
</template>

<style scoped>
.transaction-page { display: grid; gap: 28px; }
.transaction-notice { display: flex; gap: 12px; align-items: center; justify-content: space-between; border: 1px solid rgba(107, 23, 33, .28); background: #fbf4f4; padding: 14px 16px; color: #6b1721; }
.transaction-notice button { border: 1px solid currentColor; padding: 7px 14px; font-size: 12px; text-transform: uppercase; letter-spacing: .08em; background: transparent; }
.editorial-skeleton { display: grid; gap: 16px; }
.editorial-skeleton div { height: 108px; background: linear-gradient(90deg, #ece4d8, #f8f3ea, #ece4d8); animation: shimmer 1.3s infinite; }
@keyframes shimmer { 50% { opacity: .6; } }
.editorial-empty { border: 1px solid var(--store-line); background: var(--store-paper); padding: clamp(36px, 6vw, 72px); text-align: center; }
.editorial-empty span { color: var(--store-muted); font-size: 13px; letter-spacing: .2em; }
.editorial-empty h2 { font-family: 'Playfair Display', Georgia, serif; font-size: clamp(30px, 4vw, 46px); margin: 12px 0; }
.editorial-empty p { color: var(--store-muted); margin: 0 0 24px; }
.editorial-button { display: inline-flex; align-items: center; justify-content: center; min-height: 48px; padding: 0 26px; background: #6b1721; color: #f7f1e7; border: 0; text-decoration: none; font-size: 12px; letter-spacing: .1em; text-transform: uppercase; }
.editorial-button.full { width: 100%; }
.editorial-button:disabled { opacity: .45; cursor: not-allowed; }
.bag-layout { display: grid; grid-template-columns: minmax(0, 1fr) 350px; gap: 48px; align-items: start; }
.bag-lines { display: grid; gap: 18px; }
.bag-line { display: grid; grid-template-columns: 20px 100px minmax(0, 1fr) auto; gap: 20px; align-items: center; padding: 24px; border: 1px solid var(--store-line); background: var(--store-paper); }
.bag-line.unavailable { opacity: .62; }
.line-select input { width: 18px; height: 18px; accent-color: #6b1721; }
.line-media { width: 100px; height: 124px; display: grid; place-items: center; background: var(--store-linen); color: var(--store-muted); overflow: hidden; }
.line-media img { width: 100%; height: 100%; object-fit: cover; }
.line-copy h2 { font-family: 'Playfair Display', Georgia, serif; font-size: 22px; margin: 4px 0; }
.line-copy p { margin: 0; color: var(--store-muted); }
.line-copy small { color: #8a4b28; margin-top: 6px; display: block; }
.line-controls { display: grid; justify-items: end; gap: 10px; }
.quantity-control { display: grid; grid-template-columns: 34px 46px 34px; border: 1px solid var(--store-line); }
.quantity-control button { border: 0; background: transparent; min-height: 36px; }
.quantity-control input { border: 0; border-inline: 1px solid var(--store-line); min-height: 36px; text-align: center; background: transparent; }
.quantity-control input::-webkit-outer-spin-button, .quantity-control input::-webkit-inner-spin-button { appearance: none; margin: 0; }
.text-action { border: 0; background: transparent; color: #6b1721; text-decoration: underline; padding: 0; }
.bag-actions { display: flex; justify-content: flex-end; padding-top: 6px; }
.bag-summary { border: 1px solid var(--store-line); background: var(--store-linen); padding: 28px; position: sticky; top: 24px; }
.bag-summary h2 { font-family: 'Playfair Display', Georgia, serif; font-size: 30px; margin: 8px 0 24px; }
.bag-summary dl { display: grid; gap: 14px; margin: 0 0 24px; }
.bag-summary dl div { display: flex; justify-content: space-between; gap: 16px; }
.bag-summary dt { color: var(--store-muted); }
.bag-summary dd { margin: 0; font-weight: 600; }
.summary-hint, .summary-note { color: var(--store-muted); font-size: 13px; line-height: 1.6; margin: 12px 0 0; }
.visually-hidden { position: absolute; width: 1px; height: 1px; clip: rect(0 0 0 0); overflow: hidden; }
button:focus-visible, a:focus-visible, input:focus-visible { outline: 2px solid #6b1721; outline-offset: 2px; }
@media (max-width: 960px) {
  .bag-layout { grid-template-columns: 1fr; }
  .bag-summary { position: static; }
  .bag-line { grid-template-columns: 20px minmax(0, 1fr); }
  .line-media { width: 100%; height: 240px; }
  .line-controls { justify-items: stretch; }
  .line-controls .quantity-control { justify-content: center; }
}
</style>
