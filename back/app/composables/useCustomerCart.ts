import { computed, watch } from 'vue'
import type { CustomerCart, CustomerCartItem } from '~/types/customer-account'
import { customerCartItemPurchasable } from '~/utils/customer-display'
import type { CheckoutCartCleanup } from '~/composables/useOrderCheckoutSession'

type CartContext = { customerId: number | null, generation: number }
type CheckoutSelection = CartContext & { items: CustomerCartItem[] }
type QuantityChange = { id: number, previousQuantity: number }
type CartRuntime = {
  customerId: number | null
  tail: Promise<unknown>
  checkout: CheckoutSelection | null
  cleanups: Map<string, Promise<void>>
  cleanedItemIds: Set<number>
}

type CartRequest = { mutation?: boolean, addedVariantId?: number, updatedItem?: number, removedItem?: number | 'all' }

// Promises stay outside Nuxt's serialized state, scoped to this app/SSR request.
const runtimes = new WeakMap<object, CartRuntime>()

export function useCustomerCart() {
  const api = useCustomerAccountApi()
  const session = useCustomerSession()
  const checkoutSession = useOrderCheckoutSession()
  const { t } = useStorefrontI18n()
  const app = useNuxtApp()
  const cart = useState<CustomerCart | null>('pelissa-customer-cart', () => null)
  const ownerId = useState<number | null>('pelissa-customer-cart-owner', () => null)
  const generation = useState('pelissa-customer-cart-generation', () => 0)
  const pending = useState('pelissa-customer-cart-pending', () => 0)
  const checkoutLocked = useState('pelissa-customer-cart-checkout', () => false)
  const requestError = useState('pelissa-customer-cart-error', () => '')
  const selectedItemIds = useState<number[] | null>('pelissa-customer-cart-selection', () => null)
  const deselectedItemIds = useState<number[]>('pelissa-customer-cart-deselection', () => [])
  const unavailableSelection = useState<CustomerCartItem[]>('pelissa-customer-cart-unavailable-selection', () => [])
  const changedQuantities = useState<QuantityChange[]>('pelissa-customer-cart-changed-quantities', () => [])
  let runtime = runtimes.get(app)
  if (!runtime) {
    runtime = {
      customerId: ownerId.value,
      tail: Promise.resolve(), checkout: null, cleanups: new Map(), cleanedItemIds: new Set()
    }
    runtimes.set(app, runtime)
  }
  const state = runtime

  const items = computed(() => cart.value?.items || [])
  const totalQuantity = computed(() => cart.value?.total_quantity || 0)
  const isBusy = computed(() => pending.value > 0 || checkoutLocked.value)
  const isLoading = computed(() => pending.value > 0)
  const pendingCleanupItems = computed(() => {
    // Checkout confirmation and receipt writes both invalidate pending lines.
    void checkoutSession.cartCleanupRevision.value
    if (!session.isAuthenticated.value) return []
    return checkoutSession.readPendingCartCleanups().flatMap(cleanup => cleanup.items.filter(item => item.updated_at))
  })
  const pendingCleanupIds = computed(() => new Set(pendingCleanupItems.value.map(item => item.id)))
  const pendingCleanupVariantIds = computed(() => new Set(pendingCleanupItems.value.map(item => item.variant_id)))
  const selectedItems = computed(() => items.value.filter(item => selectedItemIds.value?.includes(item.id)
    && !pendingCleanupIds.value.has(item.id)))
  const quantityChanges = computed(() => changedQuantities.value.flatMap(change => {
    const item = selectedItems.value.find(item => item.id === change.id)
    return item ? [{ ...change, item }] : []
  }))
  const selectedSubtotal = computed(() => selectedItems.value.reduce((total, item) => total + Number(item.line_total || 0), 0))
  const canCheckout = computed(() => !isBusy.value && selectedItems.value.length > 0
    && selectedItems.value.length <= 10 && selectedItems.value.every(customerCartItemPurchasable))

  function reset() {
    generation.value += 1
    cart.value = null
    ownerId.value = null
    selectedItemIds.value = null
    deselectedItemIds.value = []
    unavailableSelection.value = []
    changedQuantities.value = []
    pending.value = 0
    checkoutLocked.value = false
    requestError.value = ''
    state.checkout = null
    state.cleanups.clear()
    state.cleanedItemIds.clear()
    state.tail = Promise.resolve()
  }

  function synchronizeSession() {
    const customerId = session.isAuthenticated.value ? session.userId.value : null
    if (state.customerId !== customerId) {
      reset()
      state.customerId = customerId
      ownerId.value = customerId
    }
  }

  watch(
    () => session.isAuthenticated.value ? session.userId.value : null,
    synchronizeSession,
    { immediate: true, flush: 'sync' }
  )

  function captureContext(): CartContext {
    synchronizeSession()
    return { customerId: state.customerId, generation: generation.value }
  }

  function isCurrent(context: CartContext) {
    const sessionCustomerId = session.isAuthenticated.value ? session.userId.value : null
    return Boolean(
      context.customerId
      && context.customerId === state.customerId
      && context.customerId === sessionCustomerId
      && context.generation === generation.value,
    )
  }

  function withItems(cart: CustomerCart, items: CustomerCartItem[]): CustomerCart {
    return {
      ...cart,
      items,
      total_quantity: items.reduce((total, line) => total + line.quantity, 0),
      subtotal: items.reduce((total, line) => total + Number(line.line_total || 0), 0),
    }
  }

  function apply(response: CustomerCart, context: CartContext, { addedVariantId, updatedItem, removedItem }: CartRequest) {
    if (!isCurrent(context)) return null
    if (response.customer_id !== context.customerId) throw new Error(t('checkoutPage.errors.sessionUnavailable'))
    const items = response.items.filter(item => !state.cleanedItemIds.has(item.id))
    const nextCart = items.length === response.items.length ? response : withItems(response, items)
    const nextItems = new Map(items.map(item => [item.id, item]))
    const cleanupIds = pendingCleanupIds.value
    const deselected = new Set(deselectedItemIds.value.filter(id => nextItems.has(id)))
    const unavailable = new Map(unavailableSelection.value.map(item => [item.id, item]))
    const previousSelection = new Set(selectedItemIds.value)
    const nextSelection = new Set(nextCart.items.filter(item => customerCartItemPurchasable(item)
      && !deselected.has(item.id)
      && !cleanupIds.has(item.id)
      // On later cart reads, an unselected or new line needs a local selection.
      && (!cart.value || previousSelection.has(item.id) || unavailable.has(item.id) || item.variant_id === addedVariantId))
      .map(item => item.id))
    if (removedItem === 'all') {
      unavailable.clear()
    } else {
      // Only unexpected losses need review. The customer already chose to
      // remove explicit deletions, including lines purchased in a prior order.
      for (const item of selectedItems.value) {
        if (!nextSelection.has(item.id) && item.id !== removedItem && !cleanupIds.has(item.id)) unavailable.set(item.id, item)
      }
      for (const id of nextSelection) unavailable.delete(id)
      for (const id of cleanupIds) unavailable.delete(id)
      if (removedItem !== undefined) unavailable.delete(removedItem)
    }
    unavailableSelection.value = [...unavailable.values()]
    const quantities = new Map(changedQuantities.value.map(change => [change.id, change.previousQuantity]))
    for (const item of selectedItems.value) {
      const next = nextItems.get(item.id)
      if (nextSelection.has(item.id) && next && next.quantity !== item.quantity
        && item.id !== updatedItem && item.variant_id !== addedVariantId && !quantities.has(item.id)) {
        quantities.set(item.id, item.quantity)
      }
    }
    changedQuantities.value = [...quantities].flatMap(([id, previousQuantity]) => {
      const item = nextItems.get(id)
      return nextSelection.has(id) && item && id !== updatedItem && item.variant_id !== addedVariantId
        && item.quantity !== previousQuantity ? [{ id, previousQuantity }] : []
    })
    deselectedItemIds.value = [...deselected]
    selectedItemIds.value = [...nextSelection]
    cart.value = nextCart
    ownerId.value = nextCart.customer_id
    return nextCart
  }

  function enqueue(request: () => Promise<CustomerCart>, fallback: string, options: CartRequest = {}) {
    const { mutation } = options
    const context = captureContext()
    if (!context.customerId || (mutation && state.checkout)) {
      const error = new Error(t('checkoutPage.errors.sessionUnavailable'))
      requestError.value = error.message
      return Promise.reject(error)
    }
    pending.value += 1
    const result = state.tail.then(async () => {
      if (!isCurrent(context)) {
        if (mutation) throw new Error(t('checkoutPage.errors.sessionUnavailable'))
        return null
      }
      requestError.value = ''
      try {
        const nextCart = await request()
        if (!isCurrent(context) && mutation) throw new Error(t('checkoutPage.errors.sessionUnavailable'))
        return apply(nextCart, context, options)
      } catch (error) {
        if (isCurrent(context)) {
          requestError.value = error instanceof Error && error.message ? error.message : fallback
        } else if (!mutation) {
          return null
        }
        throw error
      } finally {
        if (isCurrent(context)) pending.value -= 1
      }
    })
    // Every read and write shares this queue; a failed operation must not poison later work.
    state.tail = result.catch(() => {})
    return result
  }

  async function refresh(force = false) {
    const context = captureContext()
    if (!context.customerId) return null
    if (!state.checkout) checkoutSession.recoverCartCleanup()
    const result = !force && cart.value && !isBusy.value
      ? cart.value
      : await enqueue(() => api.getCart(), t('cartPage.errors.load'))
    if (!isCurrent(context)) return null
    if (result && !state.checkout) void completeCheckout().catch(() => {})
    return result ? cart.value : null
  }

  async function addItem(variantId: number, quantity: number) {
    if (pendingCleanupVariantIds.value.has(variantId)) throw new Error(t('cartPage.orderedItem'))
    return enqueue(() => api.addCartItem(variantId, quantity), t('cartPage.errors.update'), { mutation: true, addedVariantId: variantId })
  }

  async function updateItem(itemId: number, quantity: number) {
    if (pendingCleanupIds.value.has(itemId)) throw new Error(t('cartPage.orderedItem'))
    return enqueue(() => api.updateCartItem(itemId, quantity), t('cartPage.errors.update'), { mutation: true, updatedItem: itemId })
  }

  async function removeItem(itemId: number) {
    return enqueue(() => api.removeCartItem(itemId), t('cartPage.errors.remove'), { mutation: true, removedItem: itemId })
  }

  async function clear() {
    return enqueue(() => api.clearCart(), t('cartPage.errors.clear'), { mutation: true, removedItem: 'all' })
  }

  function acknowledgeUnavailableItems() {
    synchronizeSession()
    if (isBusy.value) return
    deselectedItemIds.value = [...new Set([...deselectedItemIds.value, ...unavailableSelection.value.map(item => item.id)])]
    unavailableSelection.value = []
  }

  function acknowledgeQuantityChanges() {
    synchronizeSession()
    if (!isBusy.value) changedQuantities.value = []
  }

  function selectItem(itemId: number, selected: boolean) {
    synchronizeSession()
    if (isBusy.value) return
    const ids = selectedItemIds.value || []
    if (!selected) {
      if (!deselectedItemIds.value.includes(itemId)) deselectedItemIds.value.push(itemId)
      changedQuantities.value = changedQuantities.value.filter(change => change.id !== itemId)
      selectedItemIds.value = ids.filter(id => id !== itemId)
      return
    }
    const item = items.value.find(item => item.id === itemId)
    if (!item || pendingCleanupIds.value.has(itemId) || !customerCartItemPurchasable(item) || ids.includes(itemId)) return
    deselectedItemIds.value = deselectedItemIds.value.filter(id => id !== itemId)
    selectedItemIds.value = [...ids, itemId]
  }

  function beginCheckout(): CheckoutSelection {
    const context = captureContext()
    if (!context.customerId || !canCheckout.value) throw new Error(t('checkoutPage.errors.prepare'))
    const selection = { ...context, items: selectedItems.value.map(item => ({ ...item })) }
    state.checkout = selection
    checkoutLocked.value = true
    return selection
  }

  function endCheckout(selection: CheckoutSelection) {
    if (!isCurrent(selection) || state.checkout !== selection) return
    state.checkout = null
    checkoutLocked.value = false
  }

  async function completeCheckout(selection?: CheckoutSelection) {
    const context = selection ?? captureContext()
    if (!isCurrent(context) || (state.checkout && state.checkout !== selection)) {
      throw new Error(t('checkoutPage.errors.sessionUnavailable'))
    }
    if (selection) endCheckout(selection)
    await Promise.all(checkoutSession.readCartCleanups().filter(entry => entry.items.length).map(entry => {
      const existing = state.cleanups.get(entry.orderNo)
      if (existing) return existing
      // Let already queued cart edits settle before comparing the purchase receipt.
      const cleanup = state.tail.then(async () => {
        if (isCurrent(context) && !state.checkout) await cleanCartReceipt(context, entry)
      }).finally(() => {
        if (state.cleanups.get(entry.orderNo) === cleanup) state.cleanups.delete(entry.orderNo)
      })
      state.cleanups.set(entry.orderNo, cleanup)
      return cleanup
    }))
  }

  async function cleanCartReceipt(context: CartContext, cleanup: CheckoutCartCleanup) {
    const items = cleanup.items.filter(item => item.updated_at)
    if (items.length !== cleanup.items.length) {
      checkoutSession.writeCartCleanup(context.customerId!, cleanup.orderNo, items)
    }
    if (!items.length) return

    let remaining = items
    let response = await api.getCart()
    for (const item of items) {
      if (!isCurrent(context) || response.customer_id !== context.customerId) return
      const current = response.items.find(line => line.id === item.id)
      const before = cart.value
      if (item.updated_at && current?.variant_id === item.variant_id
        && current.quantity === item.quantity && current.updated_at === item.updated_at) {
        // The backend rechecks the item snapshot under the cart lock.
        response = await api.removeCartItem(item.id, item.quantity, item.updated_at)
      }
      if (!isCurrent(context) || response.customer_id !== context.customerId) return
      const latest = response.items.find(line => line.id === item.id)
      // A read or another line's write can return a snapshot from before deletion.
      if (!latest) state.cleanedItemIds.add(item.id)
      const local = cart.value?.items.find(line => line.id === item.id)
      if (cart.value && local && (!latest || cart.value === before)) {
        // A cleanup response cannot replace other lines from a newer cart request.
        const nextItems = cart.value.items.flatMap(line => line.id !== item.id ? [line] : latest ? [latest] : [])
        apply(withItems(cart.value, nextItems), context, { removedItem: item.id })
      }
      remaining = remaining.filter(candidate => candidate.id !== item.id)
      checkoutSession.writeCartCleanup(context.customerId!, cleanup.orderNo, remaining)
    }
  }

  return {
    cart,
    items,
    totalQuantity,
    isLoading,
    isBusy,
    requestError,
    generation,
    selectedItemIds,
    selectedItems,
    selectedSubtotal,
    canCheckout,
    unavailableSelection,
    pendingCleanupIds,
    pendingCleanupVariantIds,
    quantityChanges,
    acknowledgeUnavailableItems,
    acknowledgeQuantityChanges,
    selectItem,
    captureContext,
    isCurrent,
    beginCheckout,
    endCheckout,
    completeCheckout,
    refresh,
    addItem,
    updateItem,
    removeItem,
    clear,
    reset
  }
}
