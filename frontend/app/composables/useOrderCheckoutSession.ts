import type { CustomerOrderQuote, CustomerPlaceOrderInput } from '~/types/customer-account'

export interface OrderCheckoutSessionContext {
  customerId: number
  idempotencyKey: string
  orderNo: string | null
  startedAt: string
  retryAvailableAt?: number
  submission?: {
    input: CustomerPlaceOrderInput
    quote: CustomerOrderQuote
  }
}

const STORAGE_KEY = 'pelissa_order_checkout'

export function useOrderCheckoutSession() {
  const session = useCustomerSession()

  function read(): OrderCheckoutSessionContext | null {
    const customerId = session.userId.value
    if (import.meta.server || !customerId) return null
    const key = `${STORAGE_KEY}:${customerId}`
    const saved = sessionStorage.getItem(key)

    try {
      const legacy = saved === null ? sessionStorage.getItem(STORAGE_KEY) : null
      const value = JSON.parse(saved ?? legacy ?? 'null') as Partial<OrderCheckoutSessionContext> | null
      if (
        value?.customerId !== customerId
        || typeof value.idempotencyKey !== 'string'
        || !value.idempotencyKey.trim()
        || (value.orderNo !== null && typeof value.orderNo !== 'string')
        || typeof value.startedAt !== 'string'
      ) {
        if (saved !== null) sessionStorage.removeItem(key)
        return null
      }
      if (legacy !== null) {
        sessionStorage.setItem(key, legacy)
        sessionStorage.removeItem(STORAGE_KEY)
      }
      const { submission } = value
      const input = submission?.input
      const quote = submission?.quote
      if (!input || !quote || typeof input.quote_id !== 'string' || !input.quote_id
        || input.quote_id !== quote.quote_id || input.currency !== quote.currency
        || (quote.currency !== 'USD' && quote.currency !== 'CNY')
        || typeof input.address_id !== 'string' || !input.address_id
        || (input.client_message != null && typeof input.client_message !== 'string')
        || !Array.isArray(input.variant_ids) || !Array.isArray(input.quantities)
        || input.variant_ids.length === 0 || input.variant_ids.length !== input.quantities.length
        || !input.variant_ids.every(id => Number.isInteger(id) && id > 0)
        || !input.quantities.every(quantity => Number.isInteger(quantity) && quantity > 0)
        || !Array.isArray(quote.items)) {
        return { ...value, submission: undefined } as OrderCheckoutSessionContext
      }
      return value as OrderCheckoutSessionContext
    } catch {
      if (saved !== null) sessionStorage.removeItem(key)
      return null
    }
  }

  function write(value: OrderCheckoutSessionContext) {
    if (import.meta.server || value.customerId !== session.userId.value) return
    sessionStorage.setItem(`${STORAGE_KEY}:${value.customerId}`, JSON.stringify(value))
  }

  function clear(orderNo?: string) {
    const current = read()
    if (current && (!orderNo || current.orderNo === orderNo)) {
      sessionStorage.removeItem(`${STORAGE_KEY}:${current.customerId}`)
    }
  }

  return { read, write, clear }
}
