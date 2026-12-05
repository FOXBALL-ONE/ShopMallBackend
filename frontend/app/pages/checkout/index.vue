<script setup lang="ts">
import { customerCanPayOrder, customerCartItemVariant, formatAddressLine } from '~/utils/customer-display'

definePageMeta({ middleware: ['customer-auth'], key: route => `${route.path}:${JSON.stringify(route.query.order ?? null)}` })

const checkout = useCustomerCheckout()
const {
  paymentOptions, customerCart, t, formatMoney,
  addresses, selectedAddressId, clientMessage, pendingOrder, pendingSubmission, submissionState, hasOrderConflict,
  selectedCurrency, availableOptions, isQuoting, isRefreshingCart, cartRefreshRequired, quoteError, quoteNeedsReview, removedAddress,
  isLoading, preparationFailed, isSubmitting, requestError, hasOpenedPayment, cartItems, unavailableItems, changedQuantities,
  exceedsOrderLineLimit, changedQuotedItems, pricedOrder, quotedDelivery, currency, isOrderLocked, isExpired, retrySeconds, lines,
  canPay, payButtonLabel, deadlineLabel, addressLabel, optionAvailable, confirmQuoteSpecifications, refreshCartForQuote,
  loadCheckout, openPaymentCheckout,
  providerName, isPaymentProcessing, isCancellationPending, retryLabel
} = checkout

useHead(() => ({
  title: t('checkoutPage.seoTitle'),
  meta: [{ name: 'description', content: t('checkoutPage.seoDescription') }]
}))
</script>

<template>
  <main class="store-page checkout-page">
    <StoreHeader />

    <div class="checkout-progress-wrap">
      <nav class="store-container checkout-progress" :aria-label="t('checkoutPage.progressLabel')">
        <NuxtLink to="/cart"><span>01</span> {{ t('checkoutPage.cart') }}</NuxtLink>
        <UIcon name="i-lucide-chevron-right" />
        <strong><span>02</span> {{ t('checkoutPage.delivery') }}</strong>
        <UIcon name="i-lucide-chevron-right" />
        <span><b>03</b> {{ t('checkoutPage.payment') }}</span>
      </nav>
    </div>

    <header class="store-container checkout-heading">
      <div>
        <p class="store-eyebrow">{{ t('checkoutPage.eyebrow') }}</p>
        <h1>{{ t('checkoutPage.title') }}</h1>
      </div>
      <div class="checkout-security">
        <span><UIcon name="i-lucide-shield-check" /></span>
        <div><strong>{{ t('checkoutPage.protectedTitle') }}</strong><small>{{ t('checkoutPage.protectedCopy') }}</small></div>
      </div>
    </header>

    <div v-if="isLoading" class="store-container checkout-loading" aria-live="polite">
      <div /><div /><div />
    </div>

    <div v-else class="store-container checkout-layout">
      <section class="checkout-main">
        <div v-if="requestError" class="checkout-notice error" role="alert">
          <UIcon name="i-lucide-circle-alert" />
          <span>{{ requestError }}</span>
          <button v-if="cartRefreshRequired" type="button" :disabled="isRefreshingCart" @click="refreshCartForQuote">{{ t('customerPayment.retryQuote') }}</button>
          <button v-else-if="preparationFailed" type="button" @click="loadCheckout">{{ t('paymentPage.result.checkAgain') }}</button>
          <button v-else type="button" :aria-label="t('checkoutPage.dismiss')" @click="requestError = ''"><UIcon name="i-lucide-x" /></button>
        </div>

        <div v-if="retrySeconds > 0 && !pendingSubmission" class="checkout-notice waiting" role="status">
          <UIcon name="i-lucide-hourglass" />
          <span><strong>{{ t('checkoutPage.rateLimitedTitle') }}</strong> {{ t('checkoutPage.rateLimitedCopy', { time: retryLabel }) }}</span>
        </div>

        <div v-if="hasOrderConflict" class="checkout-notice waiting" role="status">
          <UIcon name="i-lucide-circle-alert" />
          <span>{{ t('customerPayment.orderConflict') }}</span>
          <div class="checkout-notice-actions">
            <NuxtLink to="/account/orders">{{ t('customerPayment.viewOrders') }}</NuxtLink>
            <button type="button" @click="hasOrderConflict = false">{{ t('customerPayment.reviewNewQuote') }}</button>
          </div>
        </div>

        <div v-if="pendingOrder && (isPaymentProcessing || isCancellationPending)" class="checkout-notice waiting" role="status">
          <UIcon name="i-lucide-hourglass" />
          <span v-if="isCancellationPending">{{ t('customerPayment.cancellationPending') }}</span>
          <span v-else><strong>{{ t('orderStatus.PROCESSING') }}</strong> {{ t('paymentPage.result.processingMessage') }}</span>
          <NuxtLink :to="`/orders/${encodeURIComponent(pendingOrder.order_no)}/payment/result`">{{ t('paymentPage.result.checkAgain') }}</NuxtLink>
        </div>
        <div v-else-if="pendingOrder" class="checkout-notice reserved" role="status">
          <UIcon name="i-lucide-timer" />
          <span>{{ t('customerPayment.reserved', { orderNo: pendingOrder.order_no, time: deadlineLabel }) }}</span>
        </div>
        <div v-else-if="pendingSubmission && !isSubmitting" class="checkout-notice waiting" role="status">
          <UIcon name="i-lucide-hourglass" />
          <span v-if="!pendingSubmission.submission">{{ t('customerPayment.legacyOrderUnknown') }}</span>
          <span v-else>
            {{ t(submissionState === 'processing' ? 'customerPayment.orderProcessing' : 'customerPayment.retryExisting') }}
            {{ retrySeconds > 0 ? t('checkoutPage.rateLimitedCopy', { time: retryLabel }) : '' }}
          </span>
          <NuxtLink to="/account/orders">{{ t('customerPayment.viewOrders') }}</NuxtLink>
        </div>

        <section class="checkout-section">
          <div class="section-heading">
            <span class="section-icon"><UIcon name="i-lucide-map-pin" /></span>
            <div><p>{{ t('checkoutPage.deliverySection') }}</p><h2>{{ t('checkoutPage.deliveryTitle') }}</h2></div>
            <NuxtLink v-if="!pendingOrder && !pendingSubmission" to="/account/profile#addresses"><UIcon name="i-lucide-plus" /> {{ t('checkoutPage.manageAddresses') }}</NuxtLink>
          </div>

          <div v-if="pendingOrder" class="fixed-address">
            <span class="address-check"><UIcon name="i-lucide-check" /></span>
            <div>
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
            <span class="locked-label"><UIcon name="i-lucide-lock-keyhole" /> {{ t('checkoutPage.confirmed') }}</span>
          </div>

          <p v-else-if="pendingSubmission" class="locked-label">{{ t('checkoutPage.savedOrderAddress') }}</p>

          <div v-else-if="addresses.length" class="address-list">
            <label
              v-for="address in addresses"
              :key="address.id"
              class="address-option"
              :class="{ selected: selectedAddressId === address.id }"
            >
              <input v-model="selectedAddressId" type="radio" name="delivery-address" :value="address.id" :disabled="isOrderLocked">
              <span class="radio-mark"><UIcon name="i-lucide-check" /></span>
              <span class="address-copy">
                <span class="address-title"><strong>{{ addressLabel(address) }}</strong><small v-if="address.is_default">{{ t('checkoutPage.default') }}</small></span>
                <b>{{ address.name }}</b>
                <span>{{ formatAddressLine(address) }}</span>
                <span>{{ address.phone }}</span>
              </span>
            </label>
          </div>

          <div v-else class="address-empty">
            <span><UIcon name="i-lucide-map-pinned" /></span>
            <div><strong>{{ t('checkoutPage.addAddressTitle') }}</strong><p>{{ t('checkoutPage.addAddressCopy') }}</p></div>
            <NuxtLink class="outline-action" to="/account/profile#addresses"><UIcon name="i-lucide-plus" /> {{ t('checkoutPage.addAddress') }}</NuxtLink>
          </div>
          <p v-if="!isOrderLocked && removedAddress && !selectedAddressId" role="status">{{ t('customerPayment.addressRemoved') }}</p>
        </section>

        <section class="checkout-section">
          <div class="section-heading">
            <span class="section-icon"><UIcon name="i-lucide-message-square-text" /></span>
            <div><p>{{ t('checkoutPage.noteSection') }}</p><h2>{{ t('checkoutPage.noteTitle') }}</h2></div>
          </div>
          <label class="message-field">
            <span>{{ t('checkoutPage.optionalMessage') }} <small>{{ clientMessage.length }} / 500</small></span>
            <textarea
              v-model="clientMessage"
              maxlength="500"
              rows="4"
              :disabled="isOrderLocked"
              :placeholder="t('checkoutPage.notePlaceholder')"
            />
          </label>
        </section>
      </section>

      <aside class="order-summary">
        <div class="summary-heading">
          <div><p>{{ t('checkoutPage.orderSection') }}</p><h2>{{ t('checkoutPage.orderSummary') }}</h2></div>
          <NuxtLink v-if="!isOrderLocked" to="/cart">{{ t('checkoutPage.editCart') }}</NuxtLink>
        </div>

        <fieldset v-if="!pendingOrder && !pendingSubmission" class="payment-options" :disabled="isSubmitting">
          <legend>{{ t('customerPayment.method') }}</legend>
          <label v-for="option in paymentOptions" :key="option.currency" class="payment-option"
                 :class="{ selected: selectedCurrency === option.currency }">
            <input v-model="selectedCurrency" type="radio" name="payment-currency" :value="option.currency"
                   :disabled="!optionAvailable(option) && option.currency !== selectedCurrency && option.currency !== 'USD'">
            <span>{{ t(`customerPayment.provider.${option.payment_provider}`) }}</span>
            <small>{{ option.currency }}</small>
          </label>
          <small v-if="availableOptions.length && !optionAvailable(paymentOptions[1])" class="payment-option-hint">
            {{ t('customerPayment.alipayUnavailable') }}
          </small>
          <small class="payment-option-hint">{{ t('shippingPolicy.paymentCurrency') }}</small>
        </fieldset>
        <div v-else class="fixed-payment">
          <span>{{ t('customerPayment.method') }}</span>
          <strong>{{ providerName }} · {{ currency }}</strong>
          <template v-if="pendingOrder && customerCanPayOrder(pendingOrder)">
            <small>{{ t('customerPayment.currencyLocked') }}</small>
            <NuxtLink :to="`/orders/${encodeURIComponent(pendingOrder.order_no)}`">{{ t('paymentPage.result.viewOrder') }}</NuxtLink>
          </template>
        </div>

        <div v-if="lines.length" class="checkout-lines">
          <article v-for="line in lines" :key="line.key" class="checkout-line">
            <div class="line-image">
              <img v-if="line.image" :src="line.image" :alt="line.name">
              <span v-else>P°</span>
              <b>{{ line.quantity }}</b>
            </div>
            <div class="line-copy">
              <strong>{{ line.name }}</strong><span>{{ line.detail }}</span>
              <span v-if="line.unitPrice != null">{{ t('orderDetail.each', { price: formatMoney(line.unitPrice, currency) }) }}</span>
            </div>
            <strong v-if="line.lineTotal != null" class="line-price">{{ formatMoney(line.lineTotal, currency) }}</strong>
          </article>
        </div>
        <div v-else-if="!pricedOrder && !unavailableItems.length" class="summary-empty">
          <UIcon name="i-lucide-shopping-cart" />
          <strong>{{ t('checkoutPage.emptyTitle') }}</strong>
          <NuxtLink to="/collections/shop">{{ t('checkoutPage.returnToShop') }}</NuxtLink>
        </div>

        <div v-if="pricedOrder" class="summary-totals" aria-live="polite">
          <div><span>{{ t('checkoutPage.subtotal') }}</span><strong>{{ formatMoney(pricedOrder.items_subtotal, currency) }}</strong></div>
          <div><span>{{ t('checkoutPage.delivery') }}</span><strong>{{ formatMoney(pricedOrder.shipping_fee, currency) }}</strong></div>
          <div v-if="quotedDelivery"><span>{{ quotedDelivery.service }}</span><strong>{{ quotedDelivery.estimate }}</strong></div>
          <div><span>{{ t('checkoutPage.tax') }}</span><strong>{{ formatMoney(pricedOrder.tax_amount, currency) }}</strong></div>
          <div v-if="Number(pricedOrder.discount_amount)"><span>{{ t('orderDetail.discount') }}</span><strong>−{{ formatMoney(pricedOrder.discount_amount, currency) }}</strong></div>
          <div class="total-line"><span>{{ t('checkoutPage.total') }} ({{ currency }})</span><strong>{{ formatMoney(pricedOrder.total_amount, currency) }}</strong></div>
          <p v-if="quotedDelivery" class="import-charges-note">{{ t('shippingPolicy.importCharges') }}</p>
        </div>
        <div v-if="!isOrderLocked && (isQuoting || quoteNeedsReview)" class="quote-feedback" role="status">
          {{ isQuoting ? t('customerPayment.quoting') : t('customerPayment.quoteChanged') }}
        </div>
        <div v-if="quoteError" class="summary-warning" role="alert">
          <UIcon name="i-lucide-circle-alert" />
          <div>{{ quoteError }} <button class="retry-quote" type="button" :disabled="isQuoting" @click="refreshCartForQuote">{{ t('customerPayment.retryQuote') }}</button></div>
        </div>

        <div v-if="changedQuotedItems.length && !isOrderLocked" class="summary-warning" role="status">
          <UIcon name="i-lucide-circle-alert" />
          <div>
            <strong>{{ t('checkoutPage.quoteSpecificationsChanged') }}</strong>
            <ul class="summary-review-items">
              <li v-for="item in changedQuotedItems" :key="item.variant_id">
                {{ item.sku }} · {{ customerCartItemVariant(item) || t('checkoutPage.pieceFallback') }}
              </li>
            </ul>
            <button class="retry-quote" type="button" :disabled="customerCart.isBusy.value" @click="confirmQuoteSpecifications">
              {{ t('checkoutPage.confirmQuoteSpecifications') }}
            </button>
          </div>
        </div>

        <div v-if="unavailableItems.length && !isOrderLocked" class="summary-warning" role="status">
          <UIcon name="i-lucide-circle-alert" />
          <div>
            <strong>{{ t('checkoutPage.selectedItemsUnavailable') }}</strong>
            <ul class="summary-review-items">
              <li v-for="item in unavailableItems" :key="item.id">
                {{ item.name }} · {{ customerCartItemVariant(item) || item.sku }} × {{ item.quantity }}
              </li>
            </ul>
            <button v-if="cartItems.length" class="retry-quote" type="button" :disabled="customerCart.isBusy.value"
                    @click="customerCart.acknowledgeUnavailableItems">
              {{ t('checkoutPage.continueWithoutUnavailable') }}
            </button>
            <NuxtLink v-else class="retry-quote" to="/cart">{{ t('checkoutPage.editCart') }}</NuxtLink>
          </div>
        </div>
        <div v-if="changedQuantities.length && !isOrderLocked" class="summary-warning" role="status">
          <UIcon name="i-lucide-circle-alert" />
          <div>
            <strong>{{ t('checkoutPage.cartQuantitiesChanged') }}</strong>
            <ul class="summary-review-items">
              <li v-for="{ item, previousQuantity } in changedQuantities" :key="item.id">
                {{ item.name }} · {{ customerCartItemVariant(item) || item.sku }} × {{ previousQuantity }} → {{ item.quantity }}
              </li>
            </ul>
            <button class="retry-quote" type="button" :disabled="customerCart.isBusy.value" @click="customerCart.acknowledgeQuantityChanges">
              {{ t('checkoutPage.confirmCartQuantities') }}
            </button>
          </div>
        </div>
        <div v-if="exceedsOrderLineLimit" class="summary-warning">
          <UIcon name="i-lucide-list-x" /> {{ t('checkoutPage.lineLimit') }}
        </div>
        <div v-if="isExpired" class="summary-warning">
          <UIcon name="i-lucide-clock-alert" /> {{ t('checkoutPage.expired') }}
        </div>

        <button class="pay-button" type="button" :disabled="!canPay" @click="openPaymentCheckout">
          <UIcon :name="isSubmitting ? 'i-lucide-loader-circle' : 'i-lucide-lock-keyhole'" :class="{ spinning: isSubmitting }" />
          {{ payButtonLabel }}
          <UIcon v-if="!isSubmitting" name="i-lucide-arrow-up-right" />
        </button>
        <NuxtLink v-if="pendingOrder && (hasOpenedPayment || isExpired)" class="payment-fallback" :to="`/orders/${encodeURIComponent(pendingOrder.order_no)}/payment/result`">
          <span v-if="hasOpenedPayment">{{ t('customerPayment.awaitingConfirmation') }} · </span>{{ t('paymentPage.result.checkAgain') }} <UIcon name="i-lucide-arrow-right" />
        </NuxtLink>

        <div class="payment-trust">
          <span><UIcon name="i-lucide-shield-check" /> {{ t('checkoutPage.securePayment') }}</span>
          <span><UIcon name="i-lucide-credit-card" /> {{ providerName }}</span>
        </div>
      </aside>
    </div>

    <StoreFooter />
  </main>
</template>

<style scoped>
.checkout-page { background: #fbf7f5; }
.checkout-progress-wrap { border-bottom: 1px solid var(--store-line); background: #fff; }
.checkout-progress { min-height: 49px; display: flex; align-items: center; gap: 13px; color: var(--store-muted); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: 0; text-transform: uppercase; }
.checkout-progress a, .checkout-progress strong, .checkout-progress > span { display: inline-flex; align-items: center; gap: 7px; color: inherit; text-decoration: none; }
.checkout-progress a:hover, .checkout-progress strong { color: var(--store-ink); }
.checkout-progress span span, .checkout-progress strong span, .checkout-progress b { color: var(--store-wine); font-size: 8px; font-weight: 500; }
.checkout-progress > .iconify { width: 12px; height: 12px; opacity: .45; }

.checkout-heading { min-height: 176px; display: flex; align-items: center; justify-content: space-between; gap: 32px; }
.checkout-heading h1 { margin: 0; font-family: 'Playfair Display', Georgia, serif; font-size: 52px; font-weight: 500; letter-spacing: 0; line-height: 1; }
.checkout-security { display: flex; align-items: center; gap: 12px; padding-left: 28px; border-left: 1px solid var(--store-line); }
.checkout-security > span { width: 40px; height: 40px; display: grid; place-items: center; color: #fff; background: #2d5d50; }
.checkout-security .iconify { width: 19px; height: 19px; }
.checkout-security div { display: flex; flex-direction: column; gap: 3px; }
.checkout-security strong { font-size: 12px; font-weight: 600; }
.checkout-security small { color: var(--store-muted); font-size: 10px; }

.checkout-loading { display: grid; grid-template-columns: minmax(0, 1.45fr) minmax(320px, .75fr); gap: 22px; padding-bottom: 100px; }
.checkout-loading div { position: relative; min-height: 480px; overflow: hidden; border: 1px solid var(--store-line); background: rgba(255,255,255,.68); }
.checkout-loading div:nth-child(2), .checkout-loading div:nth-child(3) { display: none; }
.checkout-loading div:last-child { min-height: 400px; display: block; }
.checkout-loading div::after { position: absolute; inset: 0; background: linear-gradient(90deg, transparent, rgba(255,255,255,.78), transparent); content: ''; animation: shimmer 1.4s infinite; }
@keyframes shimmer { from { transform: translateX(-100%); } to { transform: translateX(100%); } }

.checkout-layout { display: grid; grid-template-columns: minmax(0, 1.45fr) minmax(330px, .75fr); align-items: start; gap: 22px; padding-bottom: 100px; }
.checkout-main { min-width: 0; display: flex; flex-direction: column; gap: 18px; }
.checkout-notice { min-height: 48px; display: flex; align-items: center; gap: 10px; padding: 10px 14px; border: 1px solid; box-sizing: border-box; font-size: 11px; line-height: 1.45; }
.checkout-notice > .iconify { width: 16px; height: 16px; flex: 0 0 auto; }
.checkout-notice span { flex: 1; }
.checkout-notice button { width: 28px; height: 28px; display: grid; place-items: center; padding: 0; border: 0; color: inherit; background: transparent; cursor: pointer; }
.checkout-notice button .iconify { width: 14px; height: 14px; }
.checkout-notice-actions { display: flex; flex-direction: column; align-items: flex-start; gap: 4px; flex: 0 0 auto; }
.checkout-notice-actions button { width: auto; height: auto; text-align: start; text-decoration: underline; }
.checkout-notice.error { border-color: rgba(157,54,67,.3); color: #8d3140; background: #fff2f2; }
.checkout-notice.waiting { border-color: rgba(172,119,30,.32); color: #765116; background: #fff8e9; }
.checkout-notice.reserved { border-color: rgba(45,93,80,.3); color: #285448; background: #eef7f3; }

.checkout-section, .order-summary { border: 1px solid var(--store-line); background: rgba(255,255,255,.72); }
.section-heading, .summary-heading { min-height: 86px; display: flex; align-items: center; gap: 14px; padding: 17px 20px; border-bottom: 1px solid var(--store-line); box-sizing: border-box; }
.section-icon { width: 38px; height: 38px; flex: 0 0 auto; display: grid; place-items: center; border: 1px solid var(--store-line); color: var(--store-wine); background: var(--store-linen); }
.section-icon .iconify { width: 17px; height: 17px; }
.section-heading div, .summary-heading div { flex: 1; }
.section-heading p, .summary-heading p { margin: 0 0 5px; color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 8px; letter-spacing: 0; }
.section-heading h2, .summary-heading h2 { margin: 0; font-family: 'Playfair Display', Georgia, serif; font-size: 27px; font-weight: 500; letter-spacing: 0; line-height: 1; }
.section-heading > a, .summary-heading > a { display: inline-flex; align-items: center; gap: 6px; color: var(--store-muted); font-family: 'DM Mono', monospace; font-size: 8px; letter-spacing: 0; text-decoration: none; text-transform: uppercase; }
.section-heading > a:hover, .summary-heading > a:hover { color: var(--store-wine); }
.section-heading > a .iconify { width: 13px; height: 13px; }

.address-list { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 12px; padding: 18px 20px 21px; }
.address-option { position: relative; min-height: 142px; display: flex; gap: 12px; padding: 15px; border: 1px solid rgba(36,29,33,.16); box-sizing: border-box; cursor: pointer; transition: border-color .2s ease, background .2s ease; }
.address-option:hover, .address-option.selected { border-color: var(--store-wine); background: #fff8f8; }
.address-option input { position: absolute; opacity: 0; pointer-events: none; }
.radio-mark { width: 19px; height: 19px; flex: 0 0 auto; display: grid; place-items: center; border: 1px solid var(--store-line); color: transparent; background: #fff; }
.radio-mark .iconify { width: 12px; height: 12px; }
.address-option.selected .radio-mark { border-color: var(--store-wine); color: #fff; background: var(--store-wine); }
.address-copy { min-width: 0; display: flex; flex-direction: column; gap: 5px; color: var(--store-muted); font-size: 10px; line-height: 1.4; }
.address-title { display: flex; align-items: center; justify-content: space-between; gap: 9px; margin-bottom: 3px; }
.address-title strong { color: var(--store-ink); font-family: 'DM Mono', monospace; font-size: 8px; font-weight: 500; text-transform: uppercase; }
.address-title small { padding: 2px 5px; color: #285448; background: #e5f2ed; font-size: 7px; text-transform: uppercase; }
.address-copy b { color: var(--store-ink); font-size: 11px; font-weight: 600; }
.fixed-address { min-height: 125px; display: grid; grid-template-columns: 31px minmax(0, 1fr) auto; align-items: start; gap: 13px; padding: 21px 20px; box-sizing: border-box; }
.address-check { width: 29px; height: 29px; display: grid; place-items: center; color: #fff; background: #2d5d50; }
.address-check .iconify { width: 15px; height: 15px; }
.fixed-address > div { display: flex; flex-direction: column; gap: 5px; }
.fixed-address strong { font-size: 12px; }
.fixed-address p { max-width: 520px; margin: 0; color: var(--store-muted); font-size: 10px; line-height: 1.55; }
.fixed-address small { color: var(--store-muted); font-size: 9px; }
.locked-label { display: inline-flex; align-items: center; gap: 5px; color: #285448; font-family: 'DM Mono', monospace; font-size: 8px; text-transform: uppercase; }
.locked-label .iconify { width: 12px; height: 12px; }
.address-empty { min-height: 125px; display: grid; grid-template-columns: 42px minmax(0, 1fr) auto; align-items: center; gap: 13px; padding: 20px; }
.address-empty > span { width: 42px; height: 42px; display: grid; place-items: center; color: var(--store-wine); background: var(--store-linen); }
.address-empty > span .iconify { width: 19px; height: 19px; }
.address-empty strong { font-size: 12px; }
.address-empty p { margin: 5px 0 0; color: var(--store-muted); font-size: 10px; line-height: 1.5; }
.outline-action { min-height: 36px; display: inline-flex; align-items: center; gap: 6px; padding: 0 11px; border: 1px solid var(--store-ink); color: var(--store-ink); font-family: 'DM Mono', monospace; font-size: 8px; text-decoration: none; text-transform: uppercase; }
.outline-action:hover { color: #fff; background: var(--store-ink); }
.outline-action .iconify { width: 12px; height: 12px; }

.message-field { display: flex; flex-direction: column; gap: 8px; padding: 18px 20px 21px; color: var(--store-ink); font-size: 10px; font-weight: 600; }
.message-field > span { display: flex; align-items: center; justify-content: space-between; gap: 10px; }
.message-field small { color: var(--store-muted); font-family: 'DM Mono', monospace; font-size: 8px; font-weight: 400; }
.message-field textarea { width: 100%; min-height: 88px; padding: 12px; border: 1px solid rgba(36,29,33,.18); border-radius: 0; box-sizing: border-box; outline: 0; color: var(--store-ink); background: #fff; font: inherit; font-weight: 400; line-height: 1.5; resize: vertical; }
.message-field textarea:focus { border-color: var(--store-wine); box-shadow: 0 0 0 3px rgba(154,64,85,.09); }
.message-field textarea:disabled { color: var(--store-muted); background: #f2eeee; cursor: not-allowed; }

.order-summary { position: sticky; top: 18px; min-width: 0; }
.summary-heading { justify-content: space-between; }
.payment-options { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 8px; margin: 14px 16px; padding: 0; border: 0; }
.payment-options legend { margin-bottom: 7px; padding: 0; color: var(--store-ink); font-size: 11px; font-weight: 600; }
.payment-option { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; min-height: 44px; padding: 7px 9px; border: 1px solid var(--store-line); color: var(--store-ink); cursor: pointer; font-size: 12px; }
.payment-option small { margin-inline-start: auto; color: var(--store-muted); font-family: 'DM Mono', monospace; }
.payment-option input { margin: 0; accent-color: var(--store-wine); }
.payment-option.selected { border-color: var(--store-wine); background: #fff8f8; }
.payment-option:focus-within { outline: 2px solid var(--store-wine); outline-offset: 2px; }
.payment-option:has(input:disabled) { color: var(--store-muted); cursor: not-allowed; }
.payment-option-hint { grid-column: 1 / -1; color: var(--store-muted); font-size: 11px; }
.fixed-payment { display: flex; align-items: baseline; flex-wrap: wrap; gap: 6px 12px; padding: 12px 16px; color: var(--store-muted); font-size: 11px; }
.fixed-payment strong { color: var(--store-ink); }
.fixed-payment small { flex-basis: 100%; font-size: inherit; }
.fixed-payment a, .retry-quote { color: var(--store-wine); text-decoration: underline; text-underline-offset: 2px; }
.quote-feedback { margin: 8px 17px; color: var(--store-wine); font-size: 11px; }
.retry-quote { border: 0; background: transparent; font: inherit; cursor: pointer; }
.checkout-lines { max-height: 370px; overflow-y: auto; }
.checkout-line { min-height: 83px; display: grid; grid-template-columns: 58px minmax(0, 1fr) auto; align-items: center; gap: 11px; padding: 11px 16px; border-bottom: 1px solid rgba(36,29,33,.1); box-sizing: border-box; }
.line-image { position: relative; width: 58px; height: 66px; display: grid; place-items: center; color: var(--store-wine); background: var(--store-linen); font-family: 'Playfair Display', Georgia, serif; }
.line-image img { width: 100%; height: 100%; object-fit: cover; }
.line-image > span { font-size: 20px; }
.line-image b { position: absolute; top: -5px; right: -5px; width: 19px; height: 19px; display: grid; place-items: center; border: 2px solid #fff; border-radius: 50%; color: #fff; background: var(--store-ink); font-family: 'DM Mono', monospace; font-size: 7px; font-weight: 500; }
.line-copy { min-width: 0; display: flex; flex-direction: column; gap: 4px; }
.line-copy strong { overflow: hidden; font-family: 'Playfair Display', Georgia, serif; font-size: 16px; font-weight: 500; text-overflow: ellipsis; white-space: nowrap; }
.line-copy span { overflow: hidden; color: var(--store-muted); font-size: 9px; text-overflow: ellipsis; white-space: nowrap; }
.line-price { font-size: 10px; font-weight: 600; white-space: nowrap; }
.summary-empty { min-height: 180px; display: flex; align-items: center; justify-content: center; flex-direction: column; gap: 9px; color: var(--store-muted); }
.summary-empty > .iconify { width: 24px; height: 24px; color: var(--store-wine); }
.summary-empty strong { color: var(--store-ink); font-size: 12px; }
.summary-empty a { color: var(--store-wine); font-size: 10px; }
.summary-totals { padding: 16px 17px 7px; }
.summary-totals > div { display: flex; align-items: center; justify-content: space-between; gap: 15px; padding: 7px 0; color: var(--store-muted); font-size: 10px; }
.summary-totals > div strong { color: var(--store-ink); font-size: 10px; font-weight: 600; }
.summary-totals .total-line { margin-top: 8px; padding: 15px 0 11px; border-top: 1px solid var(--store-line); color: var(--store-ink); font-size: 12px; }
.summary-totals .total-line strong { color: var(--store-wine); font-family: 'Playfair Display', Georgia, serif; font-size: 25px; font-weight: 500; }
.import-charges-note { margin: 0; color: var(--store-muted); font-size: 11px; }
.summary-warning { display: flex; align-items: flex-start; gap: 7px; margin: 6px 17px 12px; padding: 9px 10px; color: #8d3140; background: #fff1f1; font-size: 9px; line-height: 1.45; }
.summary-warning .iconify { width: 13px; height: 13px; flex: 0 0 auto; }
.summary-review-items { margin: 6px 0; padding-inline-start: 16px; }
.pay-button { width: calc(100% - 34px); min-height: 51px; display: flex; align-items: center; justify-content: center; gap: 9px; margin: 10px 17px 0; padding: 0 14px; border: 1px solid var(--store-ink); color: #fff; background: var(--store-ink); cursor: pointer; font-family: 'DM Mono', monospace; font-size: 9px; font-weight: 500; letter-spacing: 0; text-transform: uppercase; transition: color .2s ease, background .2s ease; }
.pay-button:hover:not(:disabled) { color: var(--store-ink); background: #fff; }
.pay-button:disabled { cursor: not-allowed; opacity: .42; }
.pay-button .iconify { width: 14px; height: 14px; }
.pay-button .iconify:last-child { margin-left: auto; }
.spinning { animation: spin .8s linear infinite; }
@keyframes spin { to { transform: rotate(360deg); } }
.payment-fallback { display: flex; align-items: center; justify-content: center; gap: 6px; margin: 12px 17px 0; color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 8px; text-transform: uppercase; }
.payment-fallback .iconify { width: 12px; height: 12px; }
.payment-trust { display: flex; align-items: center; justify-content: center; gap: 18px; padding: 16px 10px 18px; color: var(--store-muted); font-family: 'DM Mono', monospace; font-size: 7px; text-transform: uppercase; }
.payment-trust span { display: inline-flex; align-items: center; gap: 5px; }
.payment-trust .iconify { width: 12px; height: 12px; color: #2d5d50; }

@media (max-width: 940px) {
  .checkout-heading h1 { font-size: 44px; }
  .checkout-layout, .checkout-loading { grid-template-columns: minmax(0, 1.2fr) minmax(300px, .8fr); }
  .address-list { grid-template-columns: 1fr; }
}

@media (max-width: 760px) {
  .checkout-progress { overflow-x: auto; white-space: nowrap; }
  .checkout-heading { min-height: 144px; align-items: flex-start; flex-direction: column; justify-content: center; gap: 20px; padding-block: 25px; box-sizing: border-box; }
  .checkout-heading h1 { font-size: 40px; }
  .checkout-security { padding: 0; border: 0; }
  .checkout-layout, .checkout-loading { display: block; padding-bottom: 68px; }
  .checkout-loading div:first-child { min-height: 420px; }
  .checkout-loading div:last-child { display: none; }
  .order-summary { position: static; margin-top: 18px; }
  .fixed-address { grid-template-columns: 31px minmax(0, 1fr); }
  .locked-label { grid-column: 2; }
}

@media (max-width: 480px) {
  .checkout-heading h1 { font-size: 35px; }
  .checkout-security > span { width: 36px; height: 36px; }
  .section-heading, .summary-heading { min-height: 78px; padding-inline: 14px; }
  .section-icon { width: 34px; height: 34px; }
  .section-heading h2, .summary-heading h2 { font-size: 23px; }
  .section-heading > a { width: 30px; height: 30px; justify-content: center; overflow: hidden; border: 1px solid var(--store-line); font-size: 0; }
  .address-list, .message-field { padding-inline: 14px; }
  .address-empty { grid-template-columns: 38px minmax(0, 1fr); padding-inline: 14px; }
  .address-empty .outline-action { grid-column: 2; width: fit-content; }
  .checkout-line { grid-template-columns: 54px minmax(0, 1fr) auto; padding-inline: 13px; }
  .line-image { width: 54px; height: 62px; }
  .payment-trust { gap: 11px; }
}
</style>
