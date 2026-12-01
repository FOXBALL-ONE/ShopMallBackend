import type { CustomerCartItem, CustomerOrder, CustomerOrderItem } from '~/types/customer-account'

export function customerCartItemPurchasable(item: CustomerCartItem) {
  return item.purchasable && item.stock > 0 && item.quantity > 0 && item.quantity <= Math.min(item.stock, 99)
    && (!item.variant_status || item.variant_status === 'ACTIVE')
    && item.product_status === 'ACTIVE'
}

export function customerCartQuantityTarget(item: CustomerCartItem, requested: number) {
  if (!Number.isInteger(requested) || requested < 1 || item.stock < 1 || item.product_status !== 'ACTIVE') return null
  if (item.variant_status && item.variant_status !== 'ACTIVE') return null
  // purchasable may be false solely because the current quantity exceeds stock.
  // Without an explicit active SKU, do not infer that an unavailable item can be adjusted.
  if (!item.purchasable && item.variant_status !== 'ACTIVE') return null
  // An overstocked line must be reducible even when the clicked control requests
  // a value above the current quantity. Clamp it to the available stock.
  if (!customerCartItemPurchasable(item) && item.quantity <= item.stock) return null
  const target = Math.min(requested, item.stock, 99)
  return target !== item.quantity ? target : null
}

export function formatVariantAttributes(attributes: unknown, labels: Record<string, string | undefined> = {}) {
  const entries = Array.isArray(attributes)
    ? attributes.map(attribute => [attribute?.code, attribute?.value])
    : attributes && typeof attributes === 'object' ? Object.entries(attributes) : []
  return entries
    .filter(([code, value]) => typeof code === 'string' && typeof value === 'string' && value.trim())
    .map(([code, value]) => `${labels[code] || code}: ${value}`)
    .join(' · ')
}

export function customerCartItemVariant(
  item: Pick<CustomerCartItem, 'color' | 'size' | 'variant_attributes'> & Partial<Pick<CustomerCartItem, 'top_size' | 'bottom_size'>>,
  labels: ProductSnapshotLabels = {},
) {
  const fallback = {
    color: item.color,
    size: item.size,
    top_size: item.top_size ?? item.variant_attributes?.find(attribute => attribute.code === 'top_size')?.value,
    bottom_size: item.bottom_size ?? item.variant_attributes?.find(attribute => attribute.code === 'bottom_size')?.value,
  }
  return formatProductVariant(fallback, item.variant_attributes, { color: labels.color, size: labels.size, top_size: labels.top, bottom_size: labels.bottom })
}

function formatProductVariant(base: Record<string, unknown>, attributes: unknown, labels: Record<string, string | undefined>) {
  const custom = Array.isArray(attributes)
    ? attributes.map(attribute => [attribute?.code, attribute?.value])
    : attributes && typeof attributes === 'object' ? Object.entries(attributes) : []
  const entries = Object.entries(base).filter(([code, value]) => {
    if (code === 'size' && base.top_size && base.bottom_size && value === `${base.top_size}/${base.bottom_size}`) return false
    return typeof value === 'string' && value.trim()
  })
  for (const [code, value] of custom) {
    if (typeof code !== 'string' || typeof value !== 'string' || !value.trim()) continue
    if (!entries.some(([existingCode, existingValue]) => existingCode === code && existingValue === value)) entries.push([code, value])
  }
  return formatVariantAttributes(entries.map(([code, value]) => ({ code, value })), labels)
}

type OrderPaymentState = Pick<CustomerOrder, 'status' | 'payment_status' | 'payment_cancellation_pending'>

export function customerCanPayOrder(order: OrderPaymentState | null | undefined) {
  return order?.status === 'PENDING_PAYMENT' && order.payment_status === 'PENDING_PAYMENT' && !order.payment_cancellation_pending
}

export function customerCanRefundOrder(order: OrderPaymentState | null | undefined) {
  return order?.status === 'PAID' && ['PAID', 'PARTIALLY_REFUNDED'].includes(order.payment_status)
}

export function customerOrderDisplayStatus(order: OrderPaymentState) {
  if (order.status === 'REFUNDED' && order.payment_status === 'CANCELLED') return order.payment_status
  if (['PROCESSING', 'REFUNDING', 'REFUND_FAILED', 'PARTIALLY_REFUNDED', 'REFUNDED'].includes(order.payment_status)) {
    return order.payment_status
  }
  return order.status
}

export function customerOrderPaymentLabelKey(order: OrderPaymentState) {
  return order.payment_cancellation_pending ? 'customerPayment.cancelling' : `orderPaymentStatus.${order.payment_status}`
}

export function customerPaymentResultState(order: OrderPaymentState) {
  if (order.payment_status === 'REFUND_FAILED') return 'refundFailed'
  if (order.payment_status === 'REFUNDING') return 'refunding'
  if (order.payment_status === 'REFUNDED') return 'refunded'
  if (order.payment_status === 'PARTIALLY_REFUNDED') return 'partiallyRefunded'
  if (order.payment_status === 'PROCESSING') return 'processing'
  if (order.payment_status === 'PAID' && ['PAID', 'SHIPPED', 'DELIVERED', 'COMPLETED'].includes(order.status)) return 'success'
  if (order.payment_cancellation_pending) return 'pending'
  if (['CANCELLED', 'DELETED'].includes(order.status) || order.payment_status === 'CANCELLED') return 'failed'
  return 'pending'
}

export interface ProductSnapshotDisplay {
  name: string
  color: string | null
  image: string | null
  variant: string | null
  sku: string | null
}

export interface ProductSnapshotLabels {
  fallbackName?: string
  size?: string
  top?: string
  bottom?: string
  color?: string
}

export function formatCustomerMoney(value: number | string | null | undefined, currency = 'USD', locale = 'en-US') {
  const amount = Number(value ?? 0)
  if (!Number.isFinite(amount)) return '—'

  try {
    return new Intl.NumberFormat(locale, {
      style: 'currency',
      currency: currency || 'USD',
      maximumFractionDigits: 2
    }).format(amount)
  } catch {
    return `$${amount.toFixed(2)}`
  }
}

export function formatCustomerDate(value: string | null | undefined, withTime = false, locale = 'en-US') {
  if (!value) return '—'
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return value

  return new Intl.DateTimeFormat(locale, withTime
    ? { month: 'short', day: 'numeric', year: 'numeric', hour: 'numeric', minute: '2-digit' }
    : { month: 'short', day: 'numeric', year: 'numeric' }).format(date)
}

export function customerStatusLabel(status: string | null | undefined) {
  const labels: Record<string, string> = {
    PENDING_PAYMENT: 'Awaiting payment',
    PROCESSING: 'Payment processing',
    PAID: 'Preparing',
    REFUNDING: 'Refund in progress',
    REFUND_FAILED: 'Refund failed',
    PARTIALLY_REFUNDED: 'Partially refunded',
    REFUNDED: 'Voided after refund',
    SHIPPED: 'On the way',
    DELIVERED: 'Delivered',
    COMPLETED: 'Complete',
    CANCELLED: 'Cancelled',
    DELETED: 'Removed',
    LABEL_PENDING: 'Preparing label',
    LABEL_CREATED: 'Label created',
    CANCEL_PENDING: 'Cancellation pending',
    IN_TRANSIT: 'In transit',
    OUT_FOR_DELIVERY: 'Out for delivery',
    EXCEPTION: 'Needs attention',
    UNKNOWN: 'Updating'
  }

  return labels[status || ''] || (status ? status.replaceAll('_', ' ').toLowerCase() : 'Updating')
}

export function customerStatusTone(status: string | null | undefined) {
  if (['CANCELLED', 'DELETED', 'REFUNDED', 'REFUND_FAILED', 'EXCEPTION'].includes(status || '')) return 'muted'
  if (['DELIVERED', 'COMPLETED'].includes(status || '')) return 'success'
  if (['SHIPPED', 'IN_TRANSIT', 'OUT_FOR_DELIVERY'].includes(status || '')) return 'accent'
  return 'warm'
}

export function parseProductSnapshot(snapshot: string | null | undefined, labels: ProductSnapshotLabels = {}): ProductSnapshotDisplay {
  const fallback = snapshot?.trim() || labels.fallbackName || 'Pelissa piece'
  try {
    const parsed = JSON.parse(fallback) as Record<string, unknown>
    const name = parsed.name ?? parsed.title ?? parsed.product_name
    const color = parsed.color ?? parsed.colour
    const image = parsed.primary_image ?? parsed.primaryImage ?? parsed.image
    const size = parsed.size
    const topSize = parsed.top_size ?? parsed.topSize
    const bottomSize = parsed.bottom_size ?? parsed.bottomSize
    const sku = parsed.sku
    const variantAttributes = parsed.variantAttributes ?? parsed.variant_attributes
    const attributeLabels: Record<string, string | undefined> = {
      color: labels.color, size: labels.size, top_size: labels.top, bottom_size: labels.bottom
    }
    if (parsed.attributeLabels && typeof parsed.attributeLabels === 'object') {
      for (const [code, label] of Object.entries(parsed.attributeLabels)) {
        if (typeof label === 'string' && label.trim()) attributeLabels[code] = label
      }
    }
    const variant = formatProductVariant({ color, size, top_size: topSize, bottom_size: bottomSize }, variantAttributes, attributeLabels)

    return {
      name: typeof name === 'string' && name.trim() ? name : fallback,
      color: typeof color === 'string' && color.trim() ? color : null,
      image: typeof image === 'string' && image.trim() ? image : null,
      variant: variant || null,
      sku: typeof sku === 'string' && sku.trim() ? sku : null
    }
  } catch {
    return { name: fallback, color: null, image: null, variant: null, sku: null }
  }
}

export function orderItemCount(items: CustomerOrderItem[] | null | undefined) {
  return (items || []).reduce((total, item) => total + Number(item.quantity || 0), 0)
}

export function customerInitials(firstName?: string | null, lastName?: string | null, fallback = 'P') {
  const initials = `${firstName?.trim().charAt(0) || ''}${lastName?.trim().charAt(0) || ''}`.trim()
  return initials || fallback
}

export function formatAddressLine(address: {
  address_line1: string
  address_line2?: string | null
  city: string
  state_or_province?: string | null
  district?: string | null
  postal_code?: string | null
  country_code?: string | null
  country?: string | null
}) {
  return [
    address.address_line1,
    address.address_line2,
    address.district,
    address.city,
    address.state_or_province,
    address.postal_code,
    address.country_code || address.country
  ].filter(Boolean).join(', ')
}
