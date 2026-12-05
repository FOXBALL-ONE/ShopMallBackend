import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import type {
  CheckoutCurrency,
  CustomerAddress,
  CustomerCartItem,
  CustomerOrder,
  CustomerOrderCheckout,
  CustomerOrderQuote,
  CustomerPaymentOption,
  CustomerPlaceOrderInput,
  CustomerQuoteInput
} from '~/types/customer-account'
import type { OrderCheckoutSessionContext } from '~/composables/useOrderCheckoutSession'
import {
  customerRequestDetails,
  customerRequestMessage,
  useCustomerAccountApi
} from '~/composables/useCustomerAccountApi'
import { customerCanPayOrder, customerCartItemVariant, customerPaymentResultState, parseProductSnapshot } from '~/utils/customer-display'
import { classifyOrderSubmissionFailure, customerCheckoutTarget, customerOrderPaymentProvider, customerPaymentDeadline, customerQuoteItemHasOptions, customerQuoteMatches, isMobilePaymentDevice, openCustomerPaymentTab, redirectToCustomerPayment } from '~/utils/customer-payment'

type CheckoutLine = {
  key: string
  name: string
  detail: string
  image: string | null
  quantity: number
  lineTotal: number | string | null
  unitPrice: number | string | null
}

const paymentOptions = [
  { currency: 'USD', payment_provider: 'stripe' },
  { currency: 'CNY', payment_provider: 'alipay' }
] as const satisfies readonly CustomerPaymentOption[]

export function useCustomerCheckout(routePrefix: '' | '/other' = '') {
  const route = useRoute()
  const api = useCustomerAccountApi()
  const session = useCustomerSession()
  const checkoutSession = useOrderCheckoutSession()
  const toast = useToast()
  const { formatMoney, t } = useStorefrontI18n()

  const customerCart = useCustomerCart()
  const addresses = ref<CustomerAddress[]>([])
  const selectedAddressId = ref('')
  const clientMessage = ref('')
  const pendingOrder = ref<CustomerOrder | null>(null)
  const pendingSubmission = ref<OrderCheckoutSessionContext | null>(null)
  const submissionState = ref<'processing' | 'unknown'>('unknown')
  const hasOrderConflict = ref(false)
  const selectedCurrency = ref<CheckoutCurrency>('USD')
  const mobile = isMobilePaymentDevice()
  const quote = ref<CustomerOrderQuote | null>(null)
  const quoteKey = ref('')
  const availableOptions = ref<CustomerPaymentOption[]>([])
  const isQuoting = ref(false)
  const isRefreshingCart = ref(false)
  const cartRefreshRequired = ref(false)
  const removedAddress = ref(false)
  const quoteError = ref('')
  const quoteNeedsReview = ref(false)
  const reviewedSpecifications = ref<Record<number, string | undefined>>({})
  const isLoading = ref(true)
  const preparationFailed = ref(false)
  const isSubmitting = ref(false)
  const requestError = ref('')
  const hasOpenedPayment = ref(false)
  const retryAvailableAt = ref<number | null>(null)
  const now = ref(Date.now())
  let clockTimer: ReturnType<typeof setInterval> | null = null
  let quoteRequest = 0
  let loadRequest = 0
  let accountRevision = 0

  const checkoutCustomerId = computed(() => session.isAuthenticated.value ? session.userId.value : null)
  const requestedOrderNo = computed(() => typeof route.query.order === 'string' ? route.query.order.trim() : '')
  const cartItems = computed(() => customerCart.selectedItems.value)
  const unavailableItems = customerCart.unavailableSelection
  const changedQuantities = customerCart.quantityChanges
  const exceedsOrderLineLimit = computed(() => !pendingOrder.value && !pendingSubmission.value && cartItems.value.length > 10)
  const selectedAddress = computed(() => addresses.value.find(address => address.id === selectedAddressId.value) || null)
  const quoteInput = computed<CustomerQuoteInput | null>(() => {
    if (isLoading.value || isRefreshingCart.value || cartRefreshRequired.value || preparationFailed.value || pendingOrder.value || pendingSubmission.value || hasOrderConflict.value || !selectedAddress.value
      || !cartItems.value.length || unavailableItems.value.length || exceedsOrderLineLimit.value) return null
    return {
      variant_ids: cartItems.value.map(item => item.variant_id),
      quantities: cartItems.value.map(item => item.quantity),
      address_id: selectedAddress.value.id,
      currency: selectedCurrency.value,
      mobile
    }
  })
  const quoteInputKey = computed(() => quoteInput.value ? JSON.stringify(quoteInput.value) : '')
  const currentQuote = computed(() => pendingSubmission.value?.submission?.quote
    ?? (quoteInputKey.value && quoteKey.value === quoteInputKey.value ? quote.value : null))
  const changedQuotedItems = computed(() => {
    if (pendingOrder.value || pendingSubmission.value) return []
    return currentQuote.value?.items.filter(item => reviewedSpecifications.value[item.variant_id] !== variantSignature(item)) ?? []
  })
  const quoteExpiry = computed(() => !pendingSubmission.value && currentQuote.value
    ? customerPaymentDeadline(currentQuote.value.expires_at)
    : null)
  const pricedOrder = computed(() => pendingOrder.value ?? currentQuote.value)
  const quotedDelivery = computed(() => {
    const policy = currentQuote.value?.shipping_policy
    if (pendingOrder.value || policy?.method !== 'standard') return null
    const min = policy.min_business_days
    const max = policy.max_business_days
    if (!Number.isSafeInteger(min) || !Number.isSafeInteger(max) || min < 1 || max < min) return null
    return {
      service: t('shippingPolicy.standardService'),
      estimate: t('shippingPolicy.businessDays', { days: min === max ? String(min) : `${min}–${max}` }),
    }
  })
  const currency = computed(() => pricedOrder.value?.currency ?? selectedCurrency.value)
  const provider = computed(() => pendingOrder.value
    ? customerOrderPaymentProvider(pendingOrder.value)
    : currentQuote.value?.payment_provider ?? (selectedCurrency.value === 'CNY' ? 'alipay' : 'stripe'))
  const providerName = computed(() => t(`customerPayment.provider.${provider.value}`))
  const isOrderLocked = computed(() => Boolean(pendingOrder.value || pendingSubmission.value || isSubmitting.value))
  const paymentDeadline = computed(() => pendingOrder.value?.expires_at || null)
  const isPaymentProcessing = computed(() => pendingOrder.value?.payment_status === 'PROCESSING')
  const isCancellationPending = computed(() => Boolean(pendingOrder.value?.payment_cancellation_pending))
  const isExpired = computed(() => Boolean(customerCanPayOrder(pendingOrder.value) && customerPaymentDeadline(paymentDeadline.value) <= now.value))
  const retrySeconds = computed(() => retryAvailableAt.value
    ? Math.max(0, Math.ceil((retryAvailableAt.value - now.value) / 1000))
    : 0)

  const lines = computed<CheckoutLine[]>(() => {
    if (pendingOrder.value) {
      return pendingOrder.value.items.map(item => {
        const snapshot = parseProductSnapshot(item.product_snapshot)
        return {
          key: `order-${item.id}`,
          name: snapshot.name,
          detail: snapshot.variant || t('checkoutPage.pieceFallback'),
          image: snapshot.image,
          quantity: item.quantity,
          lineTotal: item.line_total,
          unitPrice: item.unit_price
        }
      })
    }

    if (pendingSubmission.value) {
      return (pendingSubmission.value.submission?.quote.items ?? []).map(quoted => {
        const item = customerCart.items.value.find(item => item.variant_id === quoted.variant_id)
        return {
          key: `quote-${quoted.variant_id}`,
          name: item?.name ?? `#${quoted.variant_id}`,
          detail: (customerQuoteItemHasOptions(quoted) ? customerCartItemVariant(quoted) : '')
            || t('checkoutPage.pieceFallback'),
          image: item?.primary_image ?? null,
          quantity: quoted.quantity,
          lineTotal: quoted.line_total,
          unitPrice: quoted.unit_price
        }
      })
    }

    return cartItems.value.map(item => {
      const quotedItem = currentQuote.value?.items?.find(quoted => quoted.variant_id === item.variant_id && quoted.quantity === item.quantity)
      return {
        key: `cart-${item.id}`,
        name: item.name,
        detail: customerCartItemVariant(quotedItem ?? item) || t('checkoutPage.pieceFallback'),
        image: item.primary_image,
        quantity: item.quantity,
        lineTotal: quotedItem?.line_total ?? null,
        unitPrice: quotedItem?.unit_price ?? null
      }
    })
  })

  const canPay = computed(() => Boolean(
    !isLoading.value
    && !preparationFailed.value
    && !isSubmitting.value
    && retrySeconds.value === 0
    && !isExpired.value
    && (pendingOrder.value
      ? customerCanPayOrder(pendingOrder.value)
      : pendingSubmission.value?.submission || (!customerCart.isBusy.value
        && quoteExpiry.value !== null && quoteExpiry.value > now.value
        && !isQuoting.value && !changedQuotedItems.value.length && !changedQuantities.value.length))
  ))

  const retryLabel = computed(() => {
    const minutes = Math.floor(retrySeconds.value / 60)
    const seconds = retrySeconds.value % 60
    return minutes > 0 ? `${minutes}m ${seconds}s` : `${seconds}s`
  })

  const payButtonLabel = computed(() => {
    if (isCancellationPending.value) return t('customerPayment.cancelling')
    if (isPaymentProcessing.value) return t('orderStatus.PROCESSING')
    if (isSubmitting.value) return t('customerPayment.opening', { provider: providerName.value })
    if (retrySeconds.value > 0) return t('checkoutPage.retryIn', { time: retryLabel.value })
    if (pendingOrder.value) return t('customerPayment.continue', { provider: providerName.value })
    if (pendingSubmission.value) return t('customerPayment.retryOrder')
    if (!currentQuote.value) return t('customerPayment.confirm')
    const amount = `${formatMoney(currentQuote.value.total_amount, currency.value)} ${currency.value}`
    return provider.value === 'alipay'
      ? t('customerPayment.payWithAmount', { provider: providerName.value, amount })
      : t('customerPayment.confirmAmount', { amount })
  })

  const deadlineLabel = computed(() => {
    if (!paymentDeadline.value) return ''
    const remainingSeconds = Math.max(0, Math.floor((customerPaymentDeadline(paymentDeadline.value) - now.value) / 1000))
    const minutes = Math.floor(remainingSeconds / 60)
    const seconds = remainingSeconds % 60
    return `${minutes}:${seconds.toString().padStart(2, '0')}`
  })

  function addressLabel(address: CustomerAddress) {
    return address.label?.trim() || (address.is_default ? t('checkoutPage.defaultAddress') : t('checkoutPage.deliveryAddress'))
  }

  function optionAvailable(option: CustomerPaymentOption) {
    return availableOptions.value.some(available => available.currency === option.currency
      && available.payment_provider === option.payment_provider)
  }

  function variantSignature(item: Pick<CustomerCartItem, 'sku' | 'color' | 'size' | 'variant_attributes'>) {
    const attributes = (item.variant_attributes ?? []).map(attribute => JSON.stringify([attribute.code, attribute.value])).sort()
    return JSON.stringify([item.sku, item.color, item.size ?? null, attributes])
  }

  function rememberCartSpecifications() {
    if (customerCart.cart.value?.customer_id !== checkoutCustomerId.value) return
    for (const item of cartItems.value) {
      reviewedSpecifications.value[item.variant_id] ??= variantSignature(item)
    }
  }

  function confirmQuoteSpecifications() {
    if (isOrderLocked.value || customerCart.isBusy.value) return
    for (const item of changedQuotedItems.value) {
      reviewedSpecifications.value[item.variant_id] = variantSignature(item)
    }
  }

  async function refreshQuote() {
    const input = quoteInput.value
    const key = quoteInputKey.value
    const request = ++quoteRequest
    quote.value = null
    quoteError.value = ''
    isQuoting.value = Boolean(input)
    if (!input) return
    rememberCartSpecifications()

    try {
      const result = await api.quoteOrder(input)
      if (request !== quoteRequest || key !== quoteInputKey.value) return
      availableOptions.value = result.available_options ?? []
      if (!customerQuoteMatches(result, input)) {
        quoteError.value = t('customerPayment.quoteUnavailable')
        return
      }
      quote.value = result
      quoteKey.value = key
    } catch (error: unknown) {
      if (request !== quoteRequest || key !== quoteInputKey.value) return
      const failure = customerRequestDetails(error, t('customerPayment.quoteUnavailable'))
      // A rejected USD quote has no available_options in the current API.
      if (input.currency === 'USD' && failure.status === 409 && failure.message === 'USD 结账金额超出允许范围') {
        const alternate = { ...input, currency: 'CNY' } as const
        const result = await api.quoteOrder(alternate).catch(() => null)
        if (request !== quoteRequest || key !== quoteInputKey.value) return
        availableOptions.value = result && customerQuoteMatches(result, alternate) ? result.available_options : []
        quoteError.value = t('customerPayment.usdAmountUnavailable')
        return
      }
      if ([404, 409].includes(failure.status)) {
        try {
          await customerCart.refresh(true)
        } catch (refreshError: unknown) {
          if (request !== quoteRequest || key !== quoteInputKey.value) return
          requestError.value = customerRequestMessage(refreshError, t('cartPage.errors.load'))
          cartRefreshRequired.value = true
          return
        }
        if (request !== quoteRequest || key !== quoteInputKey.value) return
      }
      if (input.currency === 'CNY' && failure.status === 409) {
        availableOptions.value = availableOptions.value.filter(option => option.currency !== 'CNY')
      }
      if (failure.error === 'CHECKOUT_SHIPPING_POLICY_MISSING') {
        quoteError.value = t('shippingPolicy.checkoutPolicyMissing')
      } else if (failure.error === 'CHECKOUT_SHIPPING_DESTINATION_UNSUPPORTED') {
        quoteError.value = t('shippingPolicy.checkoutDestinationUnsupported')
      } else {
        quoteError.value = failure.message
      }
    } finally {
      if (request === quoteRequest) isQuoting.value = false
    }
  }

  watch(quoteInputKey, () => { void refreshQuote() })
  watch(now, (time) => {
    if (quoteExpiry.value === null || quoteExpiry.value > time || isSubmitting.value) return
    quoteNeedsReview.value = true
    void refreshQuote()
  })

  async function refreshCartForQuote() {
    if (isRefreshingCart.value || isLoading.value) return
    const revision = accountRevision
    isRefreshingCart.value = true
    cartRefreshRequired.value = true
    quoteRequest += 1
    quote.value = null
    quoteError.value = ''
    try {
      const [cartResult, addressResult] = await Promise.allSettled([
        customerCart.refresh(true),
        api.getAddresses()
      ])
      if (revision !== accountRevision) return
      if (cartResult.status === 'rejected') throw cartResult.reason
      if (addressResult.status === 'rejected') throw addressResult.reason
      addresses.value = addressResult.value.list
      if (selectedAddressId.value && !selectedAddress.value) {
        selectedAddressId.value = ''
        removedAddress.value = true
      }
      cartRefreshRequired.value = false
      requestError.value = ''
    } catch (error: unknown) {
      if (revision === accountRevision) requestError.value = customerRequestMessage(error, t('customerPayment.checkoutRefreshFailed'))
    } finally {
      if (revision === accountRevision) isRefreshingCart.value = false
    }
  }

  watch(checkoutCustomerId, () => {
    accountRevision += 1
    quoteRequest += 1
    addresses.value = []
    selectedAddressId.value = ''
    clientMessage.value = ''
    selectedCurrency.value = 'USD'
    pendingOrder.value = null
    pendingSubmission.value = null
    submissionState.value = 'unknown'
    hasOrderConflict.value = false
    availableOptions.value = []
    quote.value = null
    isRefreshingCart.value = false
    cartRefreshRequired.value = false
    removedAddress.value = false
    quoteNeedsReview.value = false
    reviewedSpecifications.value = {}
    retryAvailableAt.value = null
    hasOpenedPayment.value = false
    isSubmitting.value = false
    void loadCheckout()
  }, { flush: 'sync' })

  async function loadCheckout() {
    const revision = accountRevision
    const request = ++loadRequest
    const isCurrentLoad = () => revision === accountRevision && request === loadRequest
    isLoading.value = true
    rememberCartSpecifications()
    try {
      const userId = await session.requireSignIn()
      if (!isCurrentLoad()) return
      requestError.value = ''
      preparationFailed.value = false
      if (!userId) return
      let storedContext = checkoutSession.read()
      const orderNo = requestedOrderNo.value || storedContext?.orderNo
      if (requestedOrderNo.value && storedContext?.orderNo !== orderNo) storedContext = null
      if (orderNo) {
        const order = await api.getOrder(orderNo).catch((error: unknown) => {
          if (!isCurrentLoad()) return null
          const failure = customerRequestDetails(error)
          if (failure.status !== 404 || failure.transportFailure) throw error
          checkoutSession.clear(orderNo)
          storedContext = null
          return null
        })
        if (!isCurrentLoad()) return
        if (order && order.order_no !== orderNo) throw new Error(t('checkoutPage.errors.sessionUnavailable'))
        pendingOrder.value = null
        if (!order && requestedOrderNo.value) {
          await navigateTo(`${routePrefix}/checkout`, { replace: true })
          return
        }
        // The confirmed order owns its shipping address and payment state. Cart
        // cleanup runs independently and keeps its receipt if the request fails.
        if (order && storedContext) void cleanUpConfirmedCart(storedContext, order.order_no)
        if (order && (order.payment_cancellation_pending || order.status === 'PENDING_PAYMENT' || order.payment_status === 'PROCESSING')) {
          pendingOrder.value = order
        } else if (order) {
          checkoutSession.clear(order.order_no)
          if (requestedOrderNo.value) {
            await navigateTo(`${routePrefix}/orders/${encodeURIComponent(order.order_no)}/payment/result`)
            return
          }
        }
      }

      if (storedContext && !storedContext.orderNo) {
        pendingSubmission.value = storedContext
        if (storedContext.submission) {
          const { input, quote } = storedContext.submission
          selectedCurrency.value = quote.currency
          selectedAddressId.value = input.address_id
          clientMessage.value = input.client_message ?? ''
        }
      } else if (!pendingOrder.value) {
        pendingSubmission.value = null
        const [, addressResult] = await Promise.all([
          customerCart.refresh(true),
          api.getAddresses()
        ])
        if (!isCurrentLoad()) return
        cartRefreshRequired.value = false
        addresses.value = addressResult.list
        if (!removedAddress.value && !selectedAddress.value) {
          selectedAddressId.value = addressResult.list.find(address => address.is_default)?.id || addressResult.list[0]?.id || ''
        }
      }
      const savedRetry = storedContext?.retryAvailableAt
      if ((pendingOrder.value || pendingSubmission.value) && typeof savedRetry === 'number' && Number.isFinite(savedRetry)) {
        now.value = Date.now()
        if (savedRetry > now.value) retryAvailableAt.value = savedRetry
      }
    } catch (error: unknown) {
      if (!isCurrentLoad()) return
      preparationFailed.value = true
      requestError.value = customerRequestMessage(error, t('checkoutPage.errors.prepare'))
    } finally {
      if (isCurrentLoad()) isLoading.value = false
    }
  }

  async function cleanUpConfirmedCart(
    context: OrderCheckoutSessionContext,
    orderNo: string,
    selection?: ReturnType<typeof customerCart.beginCheckout>
  ) {
    const revision = accountRevision
    try {
      if (context.cartItems?.length) {
        checkoutSession.queueCartCleanup(context.customerId, orderNo, context.cartItems)
      }
      await customerCart.completeCheckout(selection)
    } catch (error: unknown) {
      if (revision === accountRevision) {
        toast.add({ title: t('checkoutPage.cartCleanupPending'), description: customerRequestMessage(error), color: 'warning' })
      }
    }
  }

  function setRetryDelay(seconds: number) {
    now.value = Date.now()
    retryAvailableAt.value = now.value + seconds * 1000
    const context = checkoutSession.read()
    if (context && context.orderNo === (pendingOrder.value?.order_no ?? null)) {
      checkoutSession.write({ ...context, retryAvailableAt: retryAvailableAt.value })
    }
  }

  async function openPaymentCheckout() {
    now.value = Date.now()
    if (!canPay.value || !checkoutCustomerId.value || import.meta.server) return
    const revision = accountRevision

    isSubmitting.value = true
    requestError.value = ''
    hasOpenedPayment.value = false
    const paymentWindow = openCustomerPaymentTab()
    let paymentOpened = false
    let checkoutSelection: ReturnType<typeof customerCart.beginCheckout> | null = null

    try {
      let order = pendingOrder.value

      if (!order) {
        let context = pendingSubmission.value
        if (!context?.submission) {
          const purchaseQuote = currentQuote.value
          const selection = quoteInput.value
          const selectionKey = quoteInputKey.value
          if (!purchaseQuote || !selection) return
          checkoutSelection = customerCart.beginCheckout()
          const input: CustomerPlaceOrderInput = {
            variant_ids: selection.variant_ids,
            quantities: selection.quantities,
            address_id: selection.address_id,
            client_message: clientMessage.value.trim() || undefined,
            currency: purchaseQuote.currency,
            quote_id: purchaseQuote.quote_id
          }
          const issued = await api.issueOrderIdempotencyKey()
          if (revision !== accountRevision || !customerCart.isCurrent(checkoutSelection)) return
          if (selectionKey !== quoteInputKey.value || currentQuote.value?.quote_id !== purchaseQuote.quote_id
            || !customerQuoteMatches(purchaseQuote, selection)) {
            quoteNeedsReview.value = true
            void refreshQuote()
            return
          }
          context = {
            customerId: checkoutSelection.customerId!,
            idempotencyKey: issued.idempotency_key,
            orderNo: null,
            startedAt: new Date().toISOString(),
            cartItems: checkoutSelection.items.map(({ id, variant_id, quantity, updated_at }) => ({ id, variant_id, quantity, updated_at })),
            submission: { input, quote: purchaseQuote }
          }
          checkoutSession.write(context)
        }

        if (!context.submission || checkoutCustomerId.value !== context.customerId) return
        const orderInput = context.submission.input
        let uncertain = Boolean(pendingSubmission.value)
        pendingSubmission.value = context

        for (let attempt = 0; ; attempt += 1) {
          try {
            order = await api.placeOrder(orderInput, context.idempotencyKey)
            break
          } catch (error: unknown) {
            if (revision !== accountRevision) return
            const failure = customerRequestDetails(error)
            const state = classifyOrderSubmissionFailure(failure)
            const retryDelay = failure.retryAfterSeconds ?? 0
            if (state === 'quote-invalid') cartRefreshRequired.value = true

            if (state === 'conflict' || state === 'quote-invalid' || state === 'key-invalid' || state === 'window-limit'
              || state === 'terminal-rejection' || (state === 'rejected' && !uncertain)) {
              pendingSubmission.value = null
              checkoutSession.clear()
            }
            if (state === 'conflict' || state === 'quote-invalid' || state === 'key-invalid') {
              quote.value = null
              hasOrderConflict.value = state === 'conflict'
              quoteNeedsReview.value = true
              if (state === 'key-invalid') requestError.value = t('customerPayment.orderKeyInvalid')
              if (state === 'quote-invalid') await refreshCartForQuote()
              if (!addresses.value.length && state === 'key-invalid') {
                await loadCheckout()
                if (revision !== accountRevision) return
                requestError.value = t('customerPayment.orderKeyInvalid')
              }
              return
            }
            if (state === 'terminal-rejection' || state === 'window-limit') {
              if (!addresses.value.length) await loadCheckout()
              if (revision !== accountRevision) return
              if (state === 'terminal-rejection') {
                requestError.value = failure.message
                return
              }
            }
            if (state === 'processing' || state === 'unknown') {
              submissionState.value = state
              if (retryDelay > 0) setRetryDelay(retryDelay)
              if (state === 'unknown' && (failure.transportFailure || failure.status >= 500)
                && attempt === 0 && retryDelay === 0) {
                uncertain = true
                continue
              }
              return
            }
            submissionState.value = 'unknown'
            throw error
          }
        }

        if (revision !== accountRevision) return
        pendingOrder.value = order
        pendingSubmission.value = null
        quoteNeedsReview.value = false

        try {
          // Set the in-memory order before storage or cleanup can fail. A stored
          // uncertain submission still retries its original idempotency key.
          checkoutSession.write({ ...context, orderNo: order.order_no, retryAvailableAt: undefined, submission: undefined })
        } catch (error: unknown) {
          if (revision !== accountRevision) return
          // The order is already committed. Keep its payment flow and persist cleanup
          // independently so the next cart refresh can safely retry only these lines.
          toast.add({ title: t('checkoutPage.cartCleanupPending'), description: customerRequestMessage(error), color: 'warning' })
        }
        if (revision !== accountRevision) return
        void cleanUpConfirmedCart(context, order.order_no, checkoutSelection ?? undefined)
        if (checkoutSelection) {
          customerCart.endCheckout(checkoutSelection)
          checkoutSelection = null
        }

        if (customerPaymentResultState(order) !== 'pending') {
          if (order.status !== 'PENDING_PAYMENT') checkoutSession.clear(order.order_no)
          await navigateTo(`${routePrefix}/orders/${encodeURIComponent(order.order_no)}/payment/result`)
          return
        }
        if (!customerCanPayOrder(order)) {
          throw new Error(t('checkoutPage.errors.orderState', { orderNo: order.order_no }))
        }
      }

      // Refresh an existing order before reopening checkout; an async payment may have
      // started in another tab while this page was left open.
      const payment = await api.getOrderPayment(order.order_no)
      if (revision !== accountRevision) return
      order.status = payment.status
      order.payment_status = payment.payment_status
      order.expires_at = payment.expires_at
      order.payment_cancellation_pending = payment.payment_cancellation_pending
      if (!customerCanPayOrder(payment) || !(customerPaymentDeadline(payment.expires_at) > Date.now())) {
        if (payment.status !== 'PENDING_PAYMENT' && !payment.payment_cancellation_pending) checkoutSession.clear(order.order_no)
        await navigateTo(`${routePrefix}/orders/${encodeURIComponent(order.order_no)}/payment/result`)
        return
      }

      let checkout: CustomerOrderCheckout | null = null
      let checkoutError: unknown = new Error(t('checkoutPage.errors.open'))
      for (let attempt = 0; attempt < 2; attempt += 1) {
        try {
          checkout = await api.openOrderCheckout(order.order_no, mobile)
          if (revision !== accountRevision) return
          break
        } catch (error: unknown) {
          if (revision !== accountRevision) return
          checkoutError = error
          const failure = customerRequestDetails(error)
          if (attempt === 0 && !failure.retryAfterSeconds && (failure.transportFailure || failure.status >= 500)) continue
          break
        }
      }

      if (!checkout) {
        try {
          const payment = await api.getOrderPayment(order.order_no)
          if (revision !== accountRevision) return
          if (!customerCanPayOrder(payment)) {
            if (payment.status !== 'PENDING_PAYMENT' && !payment.payment_cancellation_pending) checkoutSession.clear(order.order_no)
            await navigateTo(`${routePrefix}/orders/${encodeURIComponent(order.order_no)}/payment/result`)
            return
          }
        } catch {
          // Preserve the checkout error when the status fallback is also unavailable.
        }
        throw checkoutError
      }
      const target = customerCheckoutTarget(checkout, order)
      if (!target) throw new Error(t('checkoutPage.errors.invalidLink'))
      const openedInTab = redirectToCustomerPayment(target, paymentWindow)
      paymentOpened = true
      if (!openedInTab) return
      hasOpenedPayment.value = true
      toast.add({
        title: t('customerPayment.opened', { provider: providerName.value }),
        description: t('customerPayment.openedOrder', { orderNo: order.order_no }),
        color: 'info'
      })
    } catch (error: unknown) {
      if (revision !== accountRevision) return
      const failure = customerRequestDetails(error, t('checkoutPage.errors.open'))
      const retryDelay = failure.retryAfterSeconds ?? 0
      const hasRetryDelay = retryDelay > 0
      if (hasRetryDelay) setRetryDelay(retryDelay)
      requestError.value = hasRetryDelay ? '' : failure.message
      toast.add({
        title: hasRetryDelay ? t('checkoutPage.errors.temporarilyUnavailable') : t('checkoutPage.errors.notOpened'),
        description: failure.message,
        color: hasRetryDelay ? 'warning' : 'error'
      })
    } finally {
      if (!paymentOpened && paymentWindow && !paymentWindow.closed) paymentWindow.close()
      if (checkoutSelection) customerCart.endCheckout(checkoutSelection)
      if (revision === accountRevision) isSubmitting.value = false
    }
  }

  onMounted(() => {
    clockTimer = setInterval(() => { now.value = Date.now() }, 1000)
    void loadCheckout()
  })

  onBeforeUnmount(() => {
    accountRevision += 1
    quoteRequest += 1
    if (clockTimer) clearInterval(clockTimer)
  })

  return {
    paymentOptions, customerCart, t, formatMoney, currentQuote,
    addresses, selectedAddressId, clientMessage, pendingOrder, pendingSubmission, submissionState, hasOrderConflict,
    selectedCurrency, availableOptions, isQuoting, isRefreshingCart, cartRefreshRequired, quoteError, quoteNeedsReview, removedAddress,
    isLoading, preparationFailed, isSubmitting, requestError, hasOpenedPayment, cartItems, unavailableItems, changedQuantities,
    exceedsOrderLineLimit, changedQuotedItems, pricedOrder, quotedDelivery, currency, isOrderLocked, isExpired, retrySeconds, lines,
    canPay, payButtonLabel, deadlineLabel, addressLabel, optionAvailable, confirmQuoteSpecifications, refreshCartForQuote,
    loadCheckout, openPaymentCheckout,
    providerName, isPaymentProcessing, isCancellationPending, retryLabel
  }
}
