import type { CustomerOrder, CustomerOrderCheckout, CustomerOrderQuote, CustomerOrderQuoteItem, CustomerPaymentProvider, CustomerQuoteInput } from '~/types/customer-account'
import type { CustomerRequestDetails } from '~/composables/useCustomerAccountApi'

const alipayGatewayHosts = new Set(['openapi.alipay.com', 'openapi-sandbox.dl.alipaydev.com', 'openapi.alipaydev.com'])

export function customerOrderPaymentProvider(order: Pick<CustomerOrder, 'payment_provider'>): CustomerPaymentProvider {
  return order.payment_provider ?? 'stripe'
}

export function isMobilePaymentDevice() {
  return import.meta.client && (
    /Android|iPhone|iPod|iPad|Mobile/i.test(navigator.userAgent)
    || (/Macintosh/i.test(navigator.userAgent) && navigator.maxTouchPoints > 1)
  )
}

export function openCustomerPaymentTab() {
  let tab: Window | null = null
  try {
    tab = window.open('/checkout/redirecting', '_blank')
    if (tab) tab.opener = null
    return tab
  } catch {
    tab?.close()
    return null
  }
}

export function redirectToCustomerPayment(target: string, tab: Window | null) {
  if (tab && !tab.closed) {
    tab.location.replace(target)
    return true
  }
  window.location.assign(target)
  return false
}

export function customerPaymentDeadline(value: string | null | undefined) {
  if (!value) return Number.NaN
  return Date.parse(/(?:Z|[+-]\d{2}:\d{2})$/i.test(value) ? value : `${value}Z`)
}

export function customerQuoteItemHasOptions(item: CustomerOrderQuoteItem) {
  return typeof item.sku === 'string' && Boolean(item.sku.trim())
    && typeof item.color === 'string'
    && (item.size == null || typeof item.size === 'string')
    && Array.isArray(item.variant_attributes)
    && item.variant_attributes.every(attribute => typeof attribute?.code === 'string' && typeof attribute.value === 'string')
}

export function customerQuoteMatches(quote: CustomerOrderQuote, input: CustomerQuoteInput, now = Date.now()) {
  const provider = input.currency === 'CNY' ? 'alipay' : 'stripe'
  return Boolean(quote.quote_id)
    && quote.currency === input.currency
    && quote.payment_provider === provider
    && customerPaymentDeadline(quote.expires_at) > now
    && quote.available_options?.some(option => option.currency === input.currency && option.payment_provider === provider)
    && quote.total_amount != null && Number.isFinite(Number(quote.total_amount))
    && quote.items?.length === input.variant_ids.length
    && input.variant_ids.every((variantId, index) => quote.items.some(item => item.variant_id === variantId
      && item.quantity === input.quantities[index] && item.unit_price != null && item.line_total != null
      && customerQuoteItemHasOptions(item)))
}

export function classifyOrderSubmissionFailure(failure: CustomerRequestDetails) {
  const { status, error, message, retryAfterSeconds, transportFailure } = failure
  if (transportFailure || status >= 500 || status === 408) return 'unknown'
  if (status === 403 && (error === 'ORDER_IDEMPOTENCY_KEY_INVALID' || (!error && message === '幂等键无效或不属于当前用户'))) {
    return 'key-invalid'
  }
  if ((status === 429 && error === 'ORDER_WINDOW_LIMIT') || (!error && (status === 409 || status === 429) && (
    message === '下单过于频繁，请稍后再试' || /^距上次下单不足 \d+ 分钟，请稍后再试$/.test(message)
  ))) return 'window-limit'
  if (status === 409) {
    if (error === 'ORDER_SUBMISSION_REJECTED') return 'terminal-rejection'
    if (error === 'IDEMPOTENCY_KEY_MISMATCH' || (!error && message === '幂等键已用于不同请求')) return 'conflict'
    if (error === 'CHECKOUT_QUOTE_INVALID' || (!error && message === '结账报价已失效或不再适用，请刷新报价并重新确认')) {
      return 'quote-invalid'
    }
    if (error === 'ORDER_REQUEST_PROCESSING' || (!error && (
      message === '上一次下单请求仍在处理中，请稍后重试' || (retryAfterSeconds ?? 0) > 0
    ))) return 'processing'
  }
  return status === 409 || status === 429 ? 'unknown' : 'rejected'
}

export function customerCheckoutTarget(checkout: CustomerOrderCheckout, order: CustomerOrder, now = Date.now()) {
  if (
    checkout.order_no !== order.order_no
    || checkout.status !== 'PENDING_PAYMENT'
    || checkout.currency !== order.currency
    || checkout.payment_provider !== customerOrderPaymentProvider(order)
    || !(customerPaymentDeadline(checkout.expires_at) > now)
  ) return null

  try {
    const target = new URL(checkout.checkout_url)
    if (target.protocol !== 'https:' || target.username || target.password) return null
    if (checkout.payment_provider === 'alipay' && (
      !alipayGatewayHosts.has(target.hostname) || target.port || target.pathname !== '/gateway.do' || target.hash
    )) return null
    return target.href
  } catch {
    return null
  }
}
