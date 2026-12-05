export type NullableNumber = number | string | null
export type CheckoutCurrency = 'USD' | 'CNY'
export type CustomerPaymentProvider = 'stripe' | 'alipay'

export type CustomerOrderStatus =
  | 'PENDING_PAYMENT'
  | 'PAID'
  | 'REFUNDING'
  | 'REFUNDED'
  | 'SHIPPED'
  | 'DELIVERED'
  | 'COMPLETED'
  | 'CANCELLED'
  | 'DELETED'

export interface CustomerProfile {
  id: number
  email: string
  username: string
  first_name: string
  last_name: string
  phone: string | null
  avatar: string | null
  locale: string | null
  currency: string | null
  birthday: string | null
  bust: NullableNumber
  waist: NullableNumber
  hip: NullableNumber
  torso: NullableNumber
  bra_size: string | null
  cup_size: string | null
  weight: NullableNumber
  weight_unit: string | null
  height: NullableNumber
  length_unit: string | null
  email_verified: boolean
  marketing_consent: boolean
  role: string
  enabled: boolean
  status: string
  last_login_at: string | null
  created_at: string | null
  updated_at: string | null
}

export interface CustomerProfileUpdateInput {
  first_name?: string
  last_name?: string
  // An empty phone, avatar or birthday clears the stored value. Omitted fields are preserved.
  phone?: string
  avatar?: string
  locale?: string
  currency?: string
  birthday?: string
  bust?: NullableNumber
  waist?: NullableNumber
  hip?: NullableNumber
  torso?: NullableNumber
  bra_size?: string
  cup_size?: string
  weight?: NullableNumber
  weight_unit?: string
  height?: NullableNumber
  length_unit?: string
  marketing_consent?: boolean
}

export interface CustomerProfileUpdateResponse {
  id: number
  email: string
  username: string
  first_name: string
  last_name: string
  phone: string | null
  avatar: string | null
  locale: string | null
  currency: string | null
  birthday: string | null
  marketing_consent: boolean
  updated_at: string | null
}

export interface CustomerAddress {
  id: string
  label: string | null
  name: string
  phone: string
  company: string | null
  country_code: string
  state_or_province: string | null
  city: string
  district: string | null
  postal_code: string | null
  address_line1: string
  address_line2: string | null
  is_default: boolean
  delivery_instructions: string | null
}

export interface CustomerAddressInput {
  label?: string
  name: string
  phone: string
  company?: string
  country_code: string
  state_or_province?: string
  city: string
  district?: string
  postal_code?: string
  address_line1: string
  address_line2?: string
  is_default: boolean
  delivery_instructions?: string
}

export interface CustomerAddressMutationResponse {
  id: string
  label: string | null
  name: string
  phone: string
  country_code: string
  city: string
  address_line1: string
  is_default: boolean
}

export interface CustomerAddressDeleteResponse {
  id: string
  deleted: boolean
}

export interface CustomerVariantAttribute {
  code: string
  value: string
}

export interface CustomerCartItem {
  id: number
  product_id: number
  variant_id: number
  sku: string
  product_type: string
  name: string
  color: string
  size: string | null
  top_size: string | null
  bottom_size: string | null
  variant_attributes?: CustomerVariantAttribute[]
  variant_status?: string
  unit_price: NullableNumber
  quantity: number
  line_total: NullableNumber
  stock: number
  product_status: string
  purchasable: boolean
  primary_image: string | null
  created_at: string | null
  updated_at: string | null
}

export interface CustomerCart {
  customer_id: number
  items: CustomerCartItem[]
  total_quantity: number
  subtotal: NullableNumber
  updated_at: string | null
}

export interface CustomerOrderItem {
  id: number
  product_id: number
  variant_id: number
  sku: string
  product_snapshot: string
  unit_price: NullableNumber
  quantity: number
  line_total: NullableNumber
  created_at: string | null
}

export interface CustomerShippingAddress {
  name: string
  phone: string
  country: string
  state_or_province: string | null
  city: string
  district: string | null
  postal_code: string | null
  address1: string
  address2: string | null
  company: string | null
  delivery_instructions: string | null
}

export interface CustomerOrder {
  id: number
  order_no: string
  customer_id: number
  status: CustomerOrderStatus
  payment_status: CustomerPaymentStatus
  items_subtotal: NullableNumber
  shipping_fee: NullableNumber
  shipping_method?: string | null
  tax_amount: NullableNumber
  discount_amount: NullableNumber
  total_amount: NullableNumber
  currency: string
  payment_provider?: CustomerPaymentProvider | null
  payment_cancellation_pending?: boolean
  has_refund_history?: boolean
  payment_intent_id: string | null
  shipping_address: CustomerShippingAddress
  client_message: string | null
  expires_at: string | null
  paid_at: string | null
  cancelled_at: string | null
  shipped_at: string | null
  delivered_at: string | null
  auto_receipt_earliest_at?: string | null
  auto_receipt_waiting_reason?: 'DELIVERY' | 'AFTER_SALES' | null
  cancel_reason: string | null
  refund_reason: string | null
  refund_reason_detail: string | null
  created_at: string | null
  updated_at: string | null
  items: CustomerOrderItem[]
}

export interface CustomerOrdersResponse {
  list: CustomerOrder[]
  pagination: {
    count: number
  }
}

export interface CustomerOrderCancellation {
  id: number
  order_no: string
  status: CustomerOrderStatus
  cancel_reason: string | null
  items: Array<Omit<CustomerOrderItem, 'created_at'>>
}

export interface CustomerOrderCompletion {
  id: number
  order_no: string
  status: CustomerOrderStatus
}

export type CustomerPaymentStatus =
  | 'PENDING_PAYMENT'
  | 'PROCESSING'
  | 'PAID'
  | 'REFUNDING'
  | 'REFUND_FAILED'
  | 'PARTIALLY_REFUNDED'
  | 'REFUNDED'
  | 'CANCELLED'

export interface CustomerOrderIdempotencyKey {
  idempotency_key: string
  expires_at: string
}

interface CustomerOrderSelection {
  variant_ids: number[]
  quantities: number[]
  address_id: string
}

export interface CustomerQuoteInput extends CustomerOrderSelection {
  currency: CheckoutCurrency
  mobile?: boolean
}

export interface CustomerPaymentOption {
  currency: CheckoutCurrency
  payment_provider: CustomerPaymentProvider
}

export interface CustomerOrderQuoteItem extends Pick<CustomerOrderItem, 'variant_id' | 'quantity' | 'unit_price' | 'line_total' | 'sku'> {
  color: string
  size: string | null
  variant_attributes: CustomerVariantAttribute[]
}

export interface CustomerOrderQuote extends CustomerPaymentOption {
  quote_id: string
  items_subtotal: NullableNumber
  shipping_fee: NullableNumber
  shipping_method?: string
  shipping_policy?: CustomerShippingPolicy
  tax_amount: NullableNumber
  discount_amount: NullableNumber
  total_amount: NullableNumber
  expires_at: string
  available_options: CustomerPaymentOption[]
  items: CustomerOrderQuoteItem[]
}

export interface CustomerShippingPolicy {
  currency: string
  method: string
  fee: NullableNumber
  free_shipping_threshold: NullableNumber
  min_business_days: number
  max_business_days: number
}

export interface CustomerPlaceOrderInput extends CustomerOrderSelection {
  client_message?: string
  currency?: CheckoutCurrency
  quote_id?: string
}

export interface CustomerOrderCheckout {
  order_no: string
  status: CustomerOrderStatus
  checkout_url: string
  expires_at: string
  payment_provider: CustomerPaymentProvider
  currency: CheckoutCurrency
}

export interface CustomerOrderPayment {
  order_no: string
  status: CustomerOrderStatus
  payment_status: CustomerPaymentStatus
  checkout_session_id: string | null
  expires_at: string | null
  payment_provider: CustomerPaymentProvider
  currency: CheckoutCurrency
  provider_trade_no: string | null
  payment_cancellation_pending?: boolean
}

export interface CustomerOrderRefund {
  id: number
  order_no: string
  status: CustomerOrderStatus
  payment_status: CustomerPaymentStatus
  cancel_reason: string | null
  refund_reason: string | null
  refund_reason_detail: string | null
  refund_requested_at: string | null
}

export interface CustomerOrderRefundStatus {
  order_no: string
  order_status: CustomerOrderStatus
  payment_status: CustomerPaymentStatus
  stripe_refund_id: string | null
  provider_refund_id?: string | null
  payment_provider?: CustomerPaymentProvider | null
  provider_refund_status: string | null
  refund_amount: NullableNumber
  currency: string | null
  amount_matches_order: boolean | null
  refunded_amount?: NullableNumber
  remaining_refundable_amount?: NullableNumber
  refunds?: CustomerOrderRefundRecord[]
}

export interface CustomerOrderRefundRecord {
  stripe_refund_id?: string | null
  provider_refund_id?: string | null
  provider_refund_status: string | null
  refund_amount: NullableNumber
  currency: string | null
}

export interface CustomerShipmentItem {
  order_item_id: number
  product_snapshot: string
  quantity: number
  allocation_status: string
}

export interface CustomerShipmentTrack {
  carrier_event_id: string
  status_code: string
  normalized_status: string
  source: string
  location: string | null
  description: string | null
  occurred_at: string
  received_at: string | null
}

export type CustomerShipmentStatus =
  | 'LABEL_PENDING'
  | 'LABEL_CREATED'
  | 'CANCEL_PENDING'
  | 'IN_TRANSIT'
  | 'OUT_FOR_DELIVERY'
  | 'DELIVERED'
  | 'CANCELLED'
  | 'DELETED'

export interface CustomerShipment {
  shipment_no: string
  order_no: string
  carrier: string
  tracking_no: string | null
  tracking_url: string | null
  status: CustomerShipmentStatus
  shipped_at: string | null
  delivered_at: string | null
  last_track_status: string | null
  last_track_location: string | null
  last_track_at: string | null
  items: CustomerShipmentItem[]
  tracks: CustomerShipmentTrack[]
}

export interface CustomerShipmentsResponse {
  list: CustomerShipment[]
}

export type CustomerReturnExchangeRequestType = 'RETURN' | 'EXCHANGE' | 'SIZE_EXCHANGE'

export type CustomerReturnExchangeReasonCode =
  | 'FIT'
  | 'QUALITY'
  | 'DAMAGED'
  | 'WRONG_ITEM'
  | 'PREFERENCE'
  | 'OTHER'

export type CustomerReturnExchangeResolution = 'REFUND' | 'REPLACEMENT' | 'STORE_CREDIT'

export interface CustomerReturnExchangeInput {
  request_type: CustomerReturnExchangeRequestType
  contact_name: string
  contact_email: string
  reason_code: CustomerReturnExchangeReasonCode
  reason_detail: string
  item_ids: number[]
  preferred_resolution: CustomerReturnExchangeResolution
  exchange_size?: string
  include_return_shipping?: boolean
  agree_hygiene_policy: boolean
}

export interface CustomerReturnExchangeResponse {
  request_no: string
  status: 'SUBMITTED' | 'UNDER_REVIEW'
  submitted_at: string
}

export interface CustomerSessionUser {
  username: string
  email: string
  first_name: string
  last_name: string
  avatar: string | null
  locale: string | null
  currency: string | null
  role: string
}
