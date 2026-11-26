<script setup lang="ts">
import { computed, onMounted, onBeforeUnmount, ref, watch } from 'vue'
import type { CustomerOrder } from '~/types/customer-account'
import { customerRequestDetails } from '~/composables/useCustomerAccountApi'
import {
  customerOrderCanRebuy,
  customerOrderRestoreFailure,
  customerOrderRestoreItems,
  customerOrderRestoreProgress,
  type CustomerOrderRestoreProgress
} from '~/utils/customer-order'

const props = defineProps<{
  order: Pick<CustomerOrder, 'order_no' | 'status' | 'payment_status' | 'payment_cancellation_pending' | 'expires_at'>
  disabled?: boolean
}>()
const api = useCustomerAccountApi()
const session = useCustomerSession()
const cart = useCustomerCart()
const router = useRouter()
const { t } = useStorefrontI18n()

const busy = useState<string | null>('pelissa-order-rebuy-busy', () => null)
const savedProgress = useState<Record<string, CustomerOrderRestoreProgress>>('pelissa-order-rebuy-progress', () => ({}))
const now = ref(Date.now())
const errors = ref<string[]>([])
const eligible = computed(() => customerOrderCanRebuy(props.order, now.value))
const pendingPayment = computed(() => props.order.status === 'PENDING_PAYMENT' && props.order.payment_status === 'PENDING_PAYMENT'
  && !props.order.payment_cancellation_pending)
const storageKey = computed(() => `pelissa-order-rebuy:${session.userId.value}:${props.order.order_no}`)
let timer: ReturnType<typeof setInterval> | undefined
let disposed = false

watch(pendingPayment, pending => {
  if (timer) clearInterval(timer)
  if (import.meta.client && pending) {
    now.value = Date.now()
    timer = setInterval(() => { now.value = Date.now() }, 1000)
  }
}, { immediate: true })

onMounted(() => { now.value = Date.now() })
watch(storageKey, () => { errors.value = [] })
onBeforeUnmount(() => {
  disposed = true
  if (timer) clearInterval(timer)
})

async function restoreOrder(sourceNo: string, key: string) {
  const context = cart.captureContext()
  const current = () => !disposed && storageKey.value === key && cart.isCurrent(context)
  if (!current() || !context.customerId) return
  const source = await api.getOrder(sourceNo)
  if (!current()) return
  if (source.order_no !== sourceNo || source.customer_id !== context.customerId || !customerOrderCanRebuy(source, Date.now())) {
    errors.value = [t(source.payment_cancellation_pending ? 'customerPayment.cancellationPending' : 'orderRebuy.unavailable')]
    return
  }
  if (!source.items.length) {
    errors.value = [t('orderRebuy.unavailable')]
    return
  }

  const progress = { ...savedProgress.value[key] }
  for (const storage of ['localStorage', 'sessionStorage'] as const) {
    try {
      const saved = window[storage].getItem(key)
      if (saved === null) continue
      Object.assign(progress, customerOrderRestoreProgress(JSON.parse(saved)))
      break
    } catch {
      continue
    }
  }
  const save = () => {
    savedProgress.value[key] = { ...progress }
    for (const storage of ['localStorage', 'sessionStorage'] as const) {
      try {
        window[storage].setItem(key, JSON.stringify(progress))
      } catch {
        continue
      }
    }
  }
  for (const item of customerOrderRestoreItems(source.items, progress)) {
    if (!current()) return
    if (progress[item.variant_id] === 'unverified') {
      errors.value.push(t('orderRebuy.unverifiedSku', { sku: item.sku }))
      continue
    }
    progress[item.variant_id] = 'unverified'
    save()
    try {
      const updatedCart = await cart.addItem(item.variant_id, item.quantity)
      if (!updatedCart) throw new Error(t('orderRebuy.error'))
      progress[item.variant_id] = 'restored'
      save()
    } catch (error: unknown) {
      const message = customerOrderRestoreFailure(customerRequestDetails(error))
      if (message !== 'unverifiedSku') {
        delete progress[item.variant_id]
        save()
      }
      if (current()) errors.value.push(t(`orderRebuy.${message}`, { sku: item.sku }))
    }
  }
  if (current() && !errors.value.length) await router.push('/cart')
}

async function rebuy() {
  if (!eligible.value || props.disabled || busy.value || cart.isBusy.value) return
  const sourceNo = props.order.order_no
  const key = storageKey.value
  busy.value = key
  errors.value = []
  try {
    if (navigator.locks) {
      await navigator.locks.request(key, { ifAvailable: true }, lock => {
        if (lock) return restoreOrder(sourceNo, key)
        if (!disposed && storageKey.value === key) errors.value = [t('orderRebuy.alreadyRunning')]
      })
    } else {
      await restoreOrder(sourceNo, key)
    }
  } catch {
    if (!disposed && storageKey.value === key) errors.value = [t('orderRebuy.error')]
  } finally {
    busy.value = null
  }
}
</script>

<template>
  <div v-if="eligible || errors.length" class="order-rebuy">
    <button v-if="eligible" type="button" :disabled="disabled || busy !== null || cart.isBusy.value" @click="rebuy">
      <UIcon :name="busy === storageKey ? 'i-lucide-loader-circle' : 'i-lucide-shopping-bag'" />
      {{ t(busy === storageKey ? 'orderRebuy.adding' : 'orderRebuy.action') }}
    </button>
    <div v-if="errors.length" class="order-rebuy-feedback" role="status">
      <ul><li v-for="error in errors" :key="error">{{ error }}</li></ul>
      <NuxtLink to="/cart">{{ t('orderRebuy.viewCart') }}</NuxtLink>
    </div>
  </div>
</template>

<style scoped>
.order-rebuy { display: grid; gap: 8px; }
.order-rebuy > button { min-height: 40px; display: inline-flex; align-items: center; justify-content: center; gap: 8px; padding: 0 13px; border: 1px solid var(--store-wine); color: var(--store-wine); background: transparent; cursor: pointer; font-size: 10px; }
.order-rebuy > button:hover:not(:disabled) { color: #fff; background: var(--store-wine); }
.order-rebuy > button:disabled { cursor: wait; opacity: .55; }
.order-rebuy-feedback { color: var(--store-wine); font-size: .8rem; line-height: 1.5; }
.order-rebuy-feedback ul { margin: 0 0 4px; padding-inline-start: 18px; }
.order-rebuy-feedback a { text-decoration: underline; }
</style>
