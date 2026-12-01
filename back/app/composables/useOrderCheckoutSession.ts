import type { CustomerOrderQuote, CustomerPlaceOrderInput } from '~/types/customer-account'

export type CheckoutCartItem = { id: number, variant_id: number, quantity: number, updated_at?: string | null }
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

function isCheckoutCartItem(item: CheckoutCartItem | null): item is CheckoutCartItem {
  return Boolean(item && Number.isInteger(item.id) && item.id > 0
    && Number.isInteger(item.variant_id) && item.variant_id > 0
    && Number.isInteger(item.quantity) && item.quantity > 0
    && (item.updated_at == null || typeof item.updated_at === 'string'))
}

export function useOrderCheckoutSession() {
  const session = useCustomerSession()
  const cartCleanupRevision = useState('pelissa-order-cart-cleanup-revision', () => 0)

  function read(): OrderCheckoutSessionContext | null {
    const customerId = session.userId.value
    if (import.meta.server || !customerId) return null
    const key = `${STORAGE_KEY}:${customerId}`
    try {
      const saved = sessionStorage.getItem(key)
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
      return null
    }
  }

  function write(value: OrderCheckoutSessionContext) {
    if (import.meta.server || value.customerId !== session.userId.value) return
    sessionStorage.setItem(`${STORAGE_KEY}:${value.customerId}`, JSON.stringify(value))
    cartCleanupRevision.value += 1
  }

  function clear(orderNo?: string) {
    try {
      const current = read()
      if (!current || (orderNo && current.orderNo !== orderNo)) return
      if (current.orderNo && current.cartItems?.length) {
        queueCartCleanup(current.customerId, current.orderNo, current.cartItems)
      }
      sessionStorage.removeItem(`${STORAGE_KEY}:${current.customerId}`)
    } catch {
      // Keep the confirmed checkout snapshot available if storage cannot save the receipt.
    }
  }

  function readCartCleanups(): CheckoutCartCleanup[] {
    if (import.meta.server || !session.userId.value) return []
    try {
      const value = JSON.parse(sessionStorage.getItem(`${CLEANUP_KEY}:${session.userId.value}`) ?? '[]')
      return Array.isArray(value) ? value.filter(entry => typeof entry?.orderNo === 'string'
        && Array.isArray(entry.items) && entry.items.every(isCheckoutCartItem)) : []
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

  function missingCartCleanup(receipts: CheckoutCartCleanup[]) {
    const confirmed = read()
    if (!confirmed?.orderNo?.trim() || !Array.isArray(confirmed.cartItems)
      || receipts.some(entry => entry.orderNo === confirmed.orderNo)) return null
    const items = confirmed.cartItems.filter(item => isCheckoutCartItem(item) && item.updated_at?.trim())
    return items.length ? { customerId: confirmed.customerId, orderNo: confirmed.orderNo, items } : null
  }

  function readPendingCartCleanups(): CheckoutCartCleanup[] {
    const receipts = readCartCleanups()
    const missing = missingCartCleanup(receipts)
    // A confirmed line remains unavailable for checkout while receipt storage is failing.
    return missing ? [...receipts, missing] : receipts
  }

  function recoverCartCleanup() {
    const missing = missingCartCleanup(readCartCleanups())
    if (!missing) return
    try {
      writeCartCleanup(missing.customerId, missing.orderNo, missing.items)
    } catch {
      // Keep the confirmed snapshot for the next cart refresh.
    }
  }

  return {
    read, write, clear, cartCleanupRevision, readCartCleanups, readPendingCartCleanups,
    recoverCartCleanup, writeCartCleanup, queueCartCleanup,
  }
}
