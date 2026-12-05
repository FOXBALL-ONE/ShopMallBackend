<script setup lang="ts">
import { customerCartItemVariant, formatAddressLine } from '~/utils/customer-display'

definePageMeta({ middleware: ['customer-auth'], key: route => `${route.path}:${JSON.stringify(route.query.order ?? null)}` })

const checkout = useCustomerCheckout()
const {
  paymentOptions, customerCart, t, formatMoney,
  addresses, selectedAddressId, clientMessage, pendingOrder, pendingSubmission, submissionState, hasOrderConflict,
  selectedCurrency, availableOptions, isQuoting, isRefreshingCart, cartRefreshRequired, quoteError, quoteNeedsReview, removedAddress,
  isLoading, preparationFailed, isSubmitting, requestError, cartItems, unavailableItems, changedQuantities,
  exceedsOrderLineLimit, changedQuotedItems, pricedOrder, currency, isOrderLocked, isExpired, retrySeconds, lines,
  canPay, payButtonLabel, deadlineLabel, addressLabel, optionAvailable, confirmQuoteSpecifications, refreshCartForQuote,
  loadCheckout, openPaymentCheckout
} = checkout

useHead({ title: 'Checkout' })
</script>

<template>
  <main class="checkout-page">
    <StoreHeader />
    <section class="checkout-masthead">
      <div class="store-container">
        <p class="store-eyebrow">Transaction domain</p>
        <h1>Checkout</h1>
        <nav aria-label="Checkout progress">
          <NuxtLink to="/cart"><span>01</span> Bag</NuxtLink>
          <strong><span>02</span> Delivery</strong>
          <span><b>03</b> Payment</span>
        </nav>
      </div>
    </section>

    <div v-if="isLoading" class="store-container checkout-loading" aria-live="polite"><div /><div /></div>
    <div v-else class="store-container checkout-layout">
      <section class="checkout-main">
        <div v-if="requestError" class="editorial-notice error" role="alert">
          <UIcon name="i-lucide-circle-alert" /><span>{{ requestError }}</span>
          <button v-if="cartRefreshRequired" type="button" :disabled="isRefreshingCart" @click="refreshCartForQuote">{{ t('customerPayment.retryQuote') }}</button>
          <button v-else-if="preparationFailed" type="button" @click="loadCheckout">Retry</button>
        </div>
        <div v-if="retrySeconds > 0 && !pendingSubmission" class="editorial-notice waiting" role="status">
          <UIcon name="i-lucide-hourglass" /><span>Payment is temporarily unavailable. Retry in {{ retrySeconds }}s.</span>
        </div>
        <div v-if="hasOrderConflict" class="editorial-notice waiting" role="status">
          <div>
            <p>{{ t('customerPayment.orderConflict') }}</p>
            <NuxtLink to="/account/orders">{{ t('customerPayment.viewOrders') }}</NuxtLink>
            <button type="button" @click="hasOrderConflict = false">{{ t('customerPayment.reviewNewQuote') }}</button>
          </div>
        </div>
        <div v-if="pendingSubmission && !isSubmitting" class="editorial-notice waiting" role="status">
          <span>{{ t(!pendingSubmission.submission ? 'customerPayment.legacyOrderUnknown' : submissionState === 'processing' ? 'customerPayment.orderProcessing' : 'customerPayment.retryExisting') }}</span>
          <NuxtLink to="/account/orders">{{ t('customerPayment.viewOrders') }}</NuxtLink>
        </div>

        <section class="editorial-panel">
          <header><p>Delivery</p><h2>Where should it arrive?</h2></header>
          <div v-if="pendingOrder" class="fixed-address">
            <strong>{{ pendingOrder.shipping_address.name }}</strong>
            <p>{{ formatAddressLine({
              address_line1: pendingOrder.shipping_address.address1,
              address_line2: pendingOrder.shipping_address.address2,
              city: pendingOrder.shipping_address.city,
              district: pendingOrder.shipping_address.district,
              state_or_province: pendingOrder.shipping_address.state_or_province,
              postal_code: pendingOrder.shipping_address.postal_code,
              country: pendingOrder.shipping_address.country
            }) }}</p>
            <small>{{ pendingOrder.shipping_address.phone }}</small>
          </div>
          <p v-else-if="pendingSubmission">{{ t('checkoutPage.savedOrderAddress') }}</p>
          <div v-else-if="addresses.length" class="address-list">
            <label v-for="address in addresses" :key="address.id" class="address-option" :class="{ selected: selectedAddressId === address.id }">
              <input v-model="selectedAddressId" type="radio" name="delivery-address" :value="address.id" :disabled="isOrderLocked">
              <div><strong>{{ addressLabel(address) }}</strong><b>{{ address.name }}</b><p>{{ formatAddressLine(address) }}</p><small>{{ address.phone }}</small></div>
            </label>
          </div>
          <div v-else class="editorial-empty-state">
            <strong>No delivery address yet</strong>
            <NuxtLink class="editorial-button" to="/account/profile">Add address</NuxtLink>
          </div>
          <p v-if="!isOrderLocked && removedAddress && !selectedAddressId" role="status">{{ t('customerPayment.addressRemoved') }}</p>
        </section>

        <section class="editorial-panel">
          <header><p>Note</p><h2>Private instructions</h2></header>
          <label class="message-field">
            <span>Optional note <small>{{ clientMessage.length }} / 500</small></span>
            <textarea v-model="clientMessage" maxlength="500" rows="4" :disabled="isOrderLocked" />
          </label>
        </section>
      </section>

      <aside class="order-summary">
        <header><p>Summary</p><h2>{{ pendingOrder ? 'Confirmed order' : 'Your selection' }}</h2></header>
        <fieldset v-if="!pendingOrder && !pendingSubmission" class="payment-options" :disabled="isSubmitting">
          <legend>Payment</legend>
          <label v-for="option in paymentOptions" :key="option.currency" class="payment-option" :class="{ selected: selectedCurrency === option.currency }">
            <input v-model="selectedCurrency" type="radio" name="payment-currency" :value="option.currency"
                   :disabled="!optionAvailable(option) && option.currency !== selectedCurrency && option.currency !== 'USD'">
            <span>{{ option.payment_provider === 'alipay' ? 'Alipay' : 'Card payment' }}</span><small>{{ option.currency }}</small>
          </label>
          <small v-if="availableOptions.length && !optionAvailable(paymentOptions[1])">Alipay is unavailable for this checkout.</small>
        </fieldset>

        <div class="checkout-lines">
          <article v-for="item in lines" :key="item.key">
            <div><strong>{{ item.name }}</strong><span>{{ item.detail }} × {{ item.quantity }}</span></div>
            <strong v-if="item.lineTotal !== null">{{ formatMoney(item.lineTotal, currency) }}</strong>
          </article>
        </div>

        <dl v-if="pricedOrder" class="summary-totals">
          <div><dt>Subtotal</dt><dd>{{ formatMoney(pricedOrder.items_subtotal, currency) }}</dd></div>
          <div><dt>Delivery</dt><dd>{{ formatMoney(pricedOrder.shipping_fee, currency) }}</dd></div>
          <div><dt>Tax</dt><dd>{{ formatMoney(pricedOrder.tax_amount, currency) }}</dd></div>
          <div class="total"><dt>Total</dt><dd>{{ formatMoney(pricedOrder.total_amount, currency) }}</dd></div>
        </dl>

        <div v-if="isQuoting" class="editorial-notice waiting" role="status">Preparing price quote…</div>
        <div v-else-if="quoteError" class="editorial-notice error" role="alert">
          {{ quoteError }}
          <button type="button" @click="refreshCartForQuote">{{ t('customerPayment.retryQuote') }}</button>
        </div>
        <div v-if="quoteNeedsReview && !isOrderLocked" class="editorial-notice waiting" role="status">{{ t('customerPayment.quoteChanged') }}</div>
        <div v-if="changedQuotedItems.length && !isOrderLocked" class="editorial-notice waiting" role="status">
          <div>
            <strong>{{ t('checkoutPage.quoteSpecificationsChanged') }}</strong>
            <ul>
              <li v-for="item in changedQuotedItems" :key="item.variant_id">
                {{ item.sku }} · {{ customerCartItemVariant(item) || t('checkoutPage.pieceFallback') }}
              </li>
            </ul>
            <button type="button" :disabled="customerCart.isBusy.value" @click="confirmQuoteSpecifications">{{ t('checkoutPage.confirmQuoteSpecifications') }}</button>
          </div>
        </div>
        <div v-if="unavailableItems.length && !isOrderLocked" class="editorial-notice waiting" role="status">
          <div>
            <strong>{{ t('checkoutPage.selectedItemsUnavailable') }}</strong>
            <ul>
              <li v-for="item in unavailableItems" :key="item.id">{{ item.name }} · {{ customerCartItemVariant(item) || item.sku }} × {{ item.quantity }}</li>
            </ul>
            <button v-if="cartItems.length" type="button" :disabled="customerCart.isBusy.value" @click="customerCart.acknowledgeUnavailableItems">{{ t('checkoutPage.continueWithoutUnavailable') }}</button>
            <NuxtLink v-else to="/cart">{{ t('checkoutPage.editCart') }}</NuxtLink>
          </div>
        </div>
        <div v-if="changedQuantities.length && !isOrderLocked" class="editorial-notice waiting" role="status">
          <div>
            <strong>{{ t('checkoutPage.cartQuantitiesChanged') }}</strong>
            <ul>
              <li v-for="{ item, previousQuantity } in changedQuantities" :key="item.id">{{ item.name }} · {{ customerCartItemVariant(item) || item.sku }} × {{ previousQuantity }} → {{ item.quantity }}</li>
            </ul>
            <button type="button" :disabled="customerCart.isBusy.value" @click="customerCart.acknowledgeQuantityChanges">{{ t('checkoutPage.confirmCartQuantities') }}</button>
          </div>
        </div>
        <div v-if="exceedsOrderLineLimit" class="editorial-notice waiting" role="status">{{ t('checkoutPage.lineLimit') }}</div>
        <div v-if="pendingOrder" class="editorial-notice waiting" role="status">
          {{ isExpired ? 'The payment window has expired.' : `Payment reserved until ${deadlineLabel}.` }}
        </div>

        <button class="editorial-button full" type="button" :disabled="!canPay" @click="openPaymentCheckout">
          {{ payButtonLabel }}
        </button>
        <NuxtLink v-if="pendingOrder" class="payment-fallback"
                  :to="`/orders/${encodeURIComponent(pendingOrder.order_no)}/payment/result`">
          Check payment result
        </NuxtLink>
        <p class="summary-note">Secure payment · USD is the default currency.</p>
      </aside>
    </div>
    <StoreFooter />
  </main>
</template>

<style scoped>
.checkout-page { background: #fbf7f5; }
.checkout-masthead { border-bottom: 1px solid #e6d9cb; background: #f3e9e8; padding: 55px 0; }
.checkout-masthead h1 { font-family: 'Playfair Display', Georgia, serif; font-size: clamp(42px, 5vw, 70px); margin: 8px 0 20px; }
.checkout-masthead nav { display: flex; gap: 16px; align-items: center; color: #6d6459; font-size: 11px; letter-spacing: .12em; text-transform: uppercase; }
.checkout-masthead a { color: inherit; text-decoration: none; }
.checkout-masthead span span, .checkout-masthead strong span, .checkout-masthead b { color: #6b1721; font-weight: 600; }
.checkout-loading { display: grid; grid-template-columns: 1fr 350px; gap: 28px; padding: 60px 0; }
.checkout-loading div { height: 430px; background: linear-gradient(90deg, #ece4d8, #f8f3ea, #ece4d8); animation: shimmer 1.3s infinite; }
.checkout-layout { display: grid; grid-template-columns: minmax(0, 1fr) 370px; gap: 42px; align-items: start; padding: 52px 0 90px; }
.checkout-main { display: grid; gap: 28px; }
.editorial-panel { border: 1px solid #e6d9cb; background: #fffaf3; padding: 30px; }
.editorial-panel header { display: grid; gap: 5px; margin-bottom: 22px; }
.editorial-panel p, .order-summary > header p { margin: 0; color: #6b1721; font-size: 10px; letter-spacing: .18em; text-transform: uppercase; }
.editorial-panel h2, .order-summary > header h2 { font-family: 'Playfair Display', Georgia, serif; font-size: 27px; margin: 0; }
.editorial-notice { display: flex; align-items: center; gap: 12px; padding: 14px 16px; font-size: 13px; }
.editorial-notice.error { border: 1px solid rgba(107,23,33,.28); color: #6b1721; background: #fbf4f4; }
.editorial-notice.waiting { border: 1px solid rgba(164,111,27,.28); color: #75511a; background: #fff8e9; }
.editorial-notice button { border: 1px solid currentColor; background: transparent; padding: 7px 14px; }
.address-list { display: grid; gap: 14px; }
.address-option { border: 1px solid #e6d9cb; padding: 18px; background: #fff; cursor: pointer; }
.address-option.selected { border-color: #6b1721; background: #fbf4f4; }
.address-option strong { font-size: 10px; letter-spacing: .12em; text-transform: uppercase; color: #6d6459; }
.address-option b { display: block; margin: 5px 0; }
.address-option p, .address-option small { color: #6d6459; margin: 0; }
.fixed-address strong { font-size: 15px; }
.fixed-address p { margin: 8px 0; color: #6d6459; }
.message-field span { display: flex; justify-content: space-between; margin-bottom: 8px; color: #6d6459; font-size: 12px; }
.message-field textarea { width: 100%; box-sizing: border-box; resize: vertical; border: 1px solid #e6d9cb; padding: 14px; background: #fff; font: inherit; }
.order-summary { border: 1px solid #e6d9cb; background: #f3e9e8; padding: 30px; position: sticky; top: 24px; }
.order-summary > header { margin-bottom: 22px; }
.payment-options { margin: 0 0 22px; padding: 0; border: 0; display: grid; gap: 10px; }
.payment-options legend { padding: 0 0 10px; font-size: 10px; letter-spacing: .16em; text-transform: uppercase; color: #6b1721; }
.payment-option { display: flex; align-items: center; justify-content: space-between; gap: 10px; border: 1px solid #e6d9cb; padding: 13px 15px; background: #fff; cursor: pointer; }
.payment-option.selected { border-color: #6b1721; }
.checkout-lines { display: grid; gap: 14px; margin-bottom: 22px; }
.checkout-lines article { display: flex; justify-content: space-between; gap: 16px; border-bottom: 1px solid #e6d9cb; padding-bottom: 14px; }
.checkout-lines span { color: #6d6459; font-size: 12px; }
.summary-totals { display: grid; gap: 11px; margin: 0 0 24px; }
.summary-totals div { display: flex; justify-content: space-between; gap: 12px; }
.summary-totals dt { color: #6d6459; }
.summary-totals dd { margin: 0; font-weight: 600; }
.summary-totals .total { border-top: 1px solid #6b1721; padding-top: 11px; font-size: 17px; }
.editorial-empty-state { display: grid; justify-items: center; gap: 16px; padding: 20px; text-align: center; }
.editorial-button { display: inline-flex; align-items: center; justify-content: center; min-height: 48px; padding: 0 24px; border: 0; background: #6b1721; color: #f7f1e7; text-decoration: none; font-size: 12px; letter-spacing: .1em; text-transform: uppercase; }
.editorial-button.full { width: 100%; }
.editorial-button:disabled { opacity: .45; cursor: not-allowed; }
.payment-fallback { display: flex; justify-content: center; margin-top: 14px; color: #6b1721; }
.summary-note { color: #6d6459; font-size: 12px; margin: 16px 0 0; }
@keyframes shimmer { 50% { opacity: .58; } }
button:focus-visible, a:focus-visible, input:focus-visible, textarea:focus-visible { outline: 2px solid #6b1721; outline-offset: 2px; }
@media (max-width: 960px) { .checkout-loading, .checkout-layout { grid-template-columns: 1fr; } .order-summary { position: static; } }
@media (max-width: 620px) { .editorial-panel, .order-summary { padding: 22px; } }
</style>
