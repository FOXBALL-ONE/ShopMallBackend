import { computed, watch } from 'vue'
import type { CustomerCart, CustomerCartItem } from '~/types/customer-account'
import { customerCartItemPurchasable } from '~/utils/customer-display'

type CartContext = { customerId: number | null, generation: number }
type CheckoutSelection = CartContext & { items: CustomerCartItem[] }
type CartRuntime = {
  customerId: number | null
  token: string | null | undefined
  authenticated: boolean
  tail: Promise<unknown>
  checkout: CheckoutSelection | null
}

// Promises and tokens stay outside Nuxt's serialized state, scoped to this app/SSR request.
const runtimes = new WeakMap<object, CartRuntime>()

export function useCustomerCart() {
  const api = useCustomerAccountApi()
  const session = useCustomerSession()
  const { t } = useStorefrontI18n()
  const app = useNuxtApp()
  const cart = useState<CustomerCart | null>('pelissa-customer-cart', () => null)
  const ownerId = useState<number | null>('pelissa-customer-cart-owner', () => null)
  const generation = useState('pelissa-customer-cart-generation', () => 0)
  const pending = useState('pelissa-customer-cart-pending', () => 0)
  const checkoutLocked = useState('pelissa-customer-cart-checkout', () => false)
  const requestError = useState('pelissa-customer-cart-error', () => '')
  const selectedItemIds = useState<number[] | null>('pelissa-customer-cart-selection', () => null)
  let runtime = runtimes.get(app)
  if (!runtime) {
    runtime = {
      customerId: null, token: undefined, authenticated: false,
      tail: Promise.resolve(), checkout: null
    }
    runtimes.set(app, runtime)
  }
  const state = runtime

  const items = computed(() => cart.value?.items || [])
  const totalQuantity = computed(() => cart.value?.total_quantity || 0)
  const isBusy = computed(() => pending.value > 0 || checkoutLocked.value)
  const isLoading = computed(() => pending.value > 0)
  const selectedItems = computed(() => items.value.filter(item => selectedItemIds.value?.includes(item.id)))
  const selectedSubtotal = computed(() => selectedItems.value.reduce((total, item) => total + Number(item.line_total || 0), 0))
  const canCheckout = computed(() => !isBusy.value && selectedItems.value.length > 0
    && selectedItems.value.length <= 10 && selectedItems.value.every(customerCartItemPurchasable))

  function reset() {
    generation.value += 1
    cart.value = null
    ownerId.value = null
    selectedItemIds.value = null
    pending.value = 0
    checkoutLocked.value = false
    requestError.value = ''
    state.checkout = null
    state.tail = Promise.resolve()
  }

  function synchronizeSession() {
    const customerId = session.isAuthenticated.value ? session.userId.value : null
    const token = session.accessToken.value
    if (state.customerId !== customerId || state.token !== token || state.authenticated !== session.isAuthenticated.value) {
      reset()
      state.customerId = customerId
      state.token = token
      state.authenticated = session.isAuthenticated.value
      ownerId.value = customerId
    }
  }

  watch(
    () => [session.userId.value, session.isAuthenticated.value, session.accessToken.value],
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

  function apply(nextCart: CustomerCart, context: CartContext) {
    if (!isCurrent(context)) return null
    if (nextCart.customer_id !== context.customerId) throw new Error(t('checkoutPage.errors.sessionUnavailable'))
    cart.value = nextCart
    ownerId.value = nextCart.customer_id
    selectedItemIds.value = selectedItemIds.value === null
      ? nextCart.items.filter(customerCartItemPurchasable).slice(0, 10).map(item => item.id)
      : selectedItemIds.value.filter(id => nextCart.items.some(item => item.id === id))
    return nextCart
  }

  function enqueue(request: () => Promise<CustomerCart>, fallback: string, mutation: boolean, checkout?: CheckoutSelection) {
    const context = captureContext()
    if (!context.customerId || (mutation && state.checkout && state.checkout !== checkout)) {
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
        return apply(nextCart, context)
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
    if (!captureContext().customerId) return null
    if (!force && cart.value && !isBusy.value) return cart.value
    return enqueue(() => api.getCart(), t('cartPage.errors.load'), false)
  }

  async function addItem(variantId: number, quantity: number) {
    return enqueue(() => api.addCartItem(variantId, quantity), t('cartPage.errors.update'), true)
  }

  async function updateItem(itemId: number, quantity: number) {
    return enqueue(() => api.updateCartItem(itemId, quantity), t('cartPage.errors.update'), true)
  }

  async function removeItem(itemId: number) {
    return enqueue(() => api.removeCartItem(itemId), t('cartPage.errors.remove'), true)
  }

  async function clear() {
    return enqueue(() => api.clearCart(), t('cartPage.errors.clear'), true)
  }

  function selectItem(itemId: number, selected: boolean) {
    synchronizeSession()
    if (isBusy.value) return
    const ids = selectedItemIds.value || []
    if (!selected) {
      selectedItemIds.value = ids.filter(id => id !== itemId)
      return
    }
    const item = items.value.find(item => item.id === itemId)
    if (!item || !customerCartItemPurchasable(item) || ids.includes(itemId)) return
    if (ids.length >= 10) {
      requestError.value = t('checkoutPage.lineLimit')
      return
    }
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

  async function completeCheckout(selection: CheckoutSelection) {
    if (!isCurrent(selection) || state.checkout !== selection) throw new Error(t('checkoutPage.errors.sessionUnavailable'))
    // The order API does not clear the cart. Remove only the captured submitted lines.
    // Never clear the whole cart: other selected batches must remain available.
    selectedItemIds.value = (selectedItemIds.value || []).filter(id => !selection.items.some(item => item.id === id))
    for (const item of selection.items) {
      if (!isCurrent(selection)) throw new Error(t('checkoutPage.errors.sessionUnavailable'))
      if (items.value.some(current => current.id === item.id)) {
        await enqueue(() => api.removeCartItem(item.id), t('cartPage.errors.remove'), true, selection)
      }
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
