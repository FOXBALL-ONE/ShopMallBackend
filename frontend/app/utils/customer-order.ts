import type { CustomerRequestDetails } from '~/composables/useCustomerAccountApi'
import type { CustomerOrder, CustomerOrderItem, CustomerOrderRefundStatus, CustomerOrderStatus, CustomerShipment } from '~/types/customer-account'
import { customerCanPayOrder } from './customer-display.ts'
import { customerPaymentDeadline } from './customer-payment.ts'

export const customerOrderFilters = {
  all: [],
  open: ['PENDING_PAYMENT', 'PAID'],
  shipped: ['SHIPPED'],
  delivered: ['DELIVERED'],
  completed: ['COMPLETED'],
  cancelled: ['CANCELLED'],
  refunds: ['REFUNDING', 'REFUNDED']
} as const satisfies Record<string, readonly CustomerOrderStatus[]>

export function customerOrderFulfillmentStatus(order: CustomerOrder, shipments: readonly CustomerShipment[] = []) {
  if (order.status === 'COMPLETED' || order.status === 'DELIVERED') return order.status
  if (order.delivered_at) return 'DELIVERED'
  if (order.status === 'SHIPPED' || order.shipped_at || shipments.some(customerShipmentWasDispatched)) return 'SHIPPED'
  if (order.status === 'REFUNDING' || order.status === 'REFUNDED') return 'UNSHIPPED'
  return order.status
}

export function customerOrderMayHaveShipments(order: CustomerOrder) {
  return Boolean(order.shipped_at || order.delivered_at || logisticsOrderStatuses.includes(order.status))
}

export const logisticsOrderStatuses: readonly CustomerOrderStatus[] = ['PAID', 'SHIPPED', 'DELIVERED', 'COMPLETED', 'REFUNDING', 'REFUNDED']

function customerShipmentWasDispatched(shipment: CustomerShipment) {
  return shipment.status !== 'DELETED' && (Boolean(shipment.shipped_at || shipment.delivered_at)
    || customerCanConfirmShipment(shipment) || shipment.status === 'DELIVERED')
}

export function customerCanConfirmShipment(shipment: CustomerShipment | null | undefined) {
  return shipment?.status === 'IN_TRANSIT' || shipment?.status === 'OUT_FOR_DELIVERY'
}

export function customerOrderHasRefundHistory(order: CustomerOrder | null | undefined) {
  return Boolean(order?.has_refund_history || order?.status === 'REFUNDING' || order?.status === 'REFUNDED'
    || ['REFUNDING', 'REFUND_FAILED', 'PARTIALLY_REFUNDED', 'REFUNDED'].includes(order?.payment_status || ''))
}

export function customerOrderRefundRecords(result: CustomerOrderRefundStatus | null) {
  if (!result) return []
  if (result.refunds !== undefined) return result.refunds
  return result.provider_refund_id || result.stripe_refund_id || result.refund_amount != null ? [result] : []
}

export function customerOrderCanRebuy(
  order: Pick<CustomerOrder, 'status' | 'payment_status' | 'payment_cancellation_pending' | 'expires_at'>,
  now: number
) {
  if (order.payment_cancellation_pending || order.payment_status === 'PROCESSING') return false
  return order.status === 'CANCELLED'
    || (customerCanPayOrder(order) && customerPaymentDeadline(order.expires_at) <= now)
}

export type CustomerOrderRestoreProgress = Record<number, 'restored' | 'unverified'>

export function customerOrderRestoreProgress(value: unknown): CustomerOrderRestoreProgress {
  if (!value || typeof value !== 'object') return {}
  return Object.fromEntries(Object.entries(value).flatMap(([variantId, state]) => {
    if (!/^[1-9]\d*$/.test(variantId)) return []
    if (state === 'restored') return [[variantId, state]]
    if (state === 'unverified' || (typeof state === 'number' && state > 0)) return [[variantId, 'unverified']]
    return []
  }))
}

export function customerOrderRestoreItems(
  items: readonly Pick<CustomerOrderItem, 'variant_id' | 'sku' | 'quantity'>[],
  progress: CustomerOrderRestoreProgress
) {
  const byVariant = new Map<number, typeof items[number]>()
  for (const item of items) {
    if (progress[item.variant_id] === 'restored') continue
    const previous = byVariant.get(item.variant_id)
    byVariant.set(item.variant_id, previous ? { ...previous, quantity: previous.quantity + item.quantity } : item)
  }
  return [...byVariant.values()]
}

export function customerOrderRestoreFailure({ status, transportFailure }: CustomerRequestDetails) {
  if (transportFailure || status < 400 || status >= 500 || [408, 425].includes(status)) return 'unverifiedSku'
  if (status === 404) return 'unavailableSku'
  if (status === 409) return 'stockSku'
  return 'rejectedSku'
}
