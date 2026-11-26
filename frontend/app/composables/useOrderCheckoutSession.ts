import type { CustomerOrderQuote, CustomerPlaceOrderInput } from '~/types/customer-account'

export type CheckoutCartItem = { id: number, variant_id: number, quantity: number }
export type CheckoutCartCleanup = { orderNo: string, items: CheckoutCartItem[] }

export interface OrderCheckoutSessionContext {
  customerId: number
  idempotencyKey: string
  orderNo: string | null
  startedAt: string
  retryAvailableAt?: number
  cartItems?: CheckoutCartItem[]
  submission?: {
    input: CustomerPlaceOrderInput
    quote: CustomerOrderQuote
  }
}

const STORAGE_KEY = 'pelissa_order_checkout'
const CLEANUP_KEY = 'pelissa_order_cart_cleanup'

export function useOrderCheckoutSession() {
  const session = useCustomerSession()
  const cartCleanupRevision = useState('pelissa-order-cart-cleanup-revision', () => 0)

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

  function readCartCleanups(): CheckoutCartCleanup[] {
    if (import.meta.server || !session.userId.value) return []
    try {
      const value = JSON.parse(sessionStorage.getItem(`${CLEANUP_KEY}:${session.userId.value}`) ?? '[]')
      return Array.isArray(value) ? value.filter(entry => typeof entry?.orderNo === 'string'
        && Array.isArray(entry.items) && entry.items.every((item: CheckoutCartItem) =>
          Number.isInteger(item.id) && item.id > 0 && Number.isInteger(item.variant_id) && item.variant_id > 0
          && Number.isInteger(item.quantity) && item.quantity > 0)) : []
    } catch {
      return []
    }
  }

  function writeCartCleanup(customerId: number, orderNo: string, items: CheckoutCartItem[]) {
    if (import.meta.server || customerId !== session.userId.value) return
    const pending = readCartCleanups().filter(entry => entry.orderNo !== orderNo)
    // Completed entries are receipts: never reapply an older order's snapshot
    // after a user has edited the cart again or a delayed response arrives.
    pending.push({ orderNo, items })
    const key = `${CLEANUP_KEY}:${customerId}`
    sessionStorage.setItem(key, JSON.stringify(pending))
    cartCleanupRevision.value += 1
  }

  function queueCartCleanup(customerId: number, orderNo: string, items: CheckoutCartItem[]) {
    if (!readCartCleanups().some(entry => entry.orderNo === orderNo)) writeCartCleanup(customerId, orderNo, items)
  }

  return { read, write, clear, cartCleanupRevision, readCartCleanups, writeCartCleanup, queueCartCleanup }
}
