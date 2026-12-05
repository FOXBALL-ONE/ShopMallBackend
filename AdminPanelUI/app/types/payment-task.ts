export type PaymentTaskStatus = 'PENDING' | 'SENT' | 'ACKNOWLEDGED' | 'NEEDS_REPLAY' | 'DEAD'

export type MailReviewOutcome =
  | 'DELIVERY_CONFIRMED'
  | 'MANUALLY_NOTIFIED'
  | 'CLOSED_WITHOUT_SENDING'
  | 'REQUEUE_CONFIRMED_NOT_SENT'

export interface PaymentTaskMailReview {
  version: string
  attempt_id: string | null
  refund_id: string | null
  refund_amount: number | string | null
  refund_currency: string | null
  refund_status: string | null
  can_requeue: boolean
}

export interface PaymentInventoryReview {
  order_id: number
  order_no: string | null
  order_item_id: number | null
  variant_id: number
  quantity: number
  operation: string
}

export interface PaymentDispute {
  dispute_id: string
  provider_status: string
  amount: number | string
  currency: string
  reason: string | null
  respond_by: string | null
}

export interface AlipayRefundRejection {
  refund_attempt_key: string
  channel_code: string
  error_code: string
  can_restore_fulfillment: boolean
  resolution_reason: string | null
}

export interface PaymentTask {
  id: number
  aggregate_type: string
  aggregate_id: number
  event_type: string
  status: PaymentTaskStatus
  attempts: number
  /** ISO-8601 date-time strings, preserved as returned by the API. */
  created_at: string | null
  next_attempt_at: string | null
  last_error_code: string | null
  last_replayed_at: string | null
  last_replayed_by: number | null
  inventory_review?: PaymentInventoryReview | null
  can_resolve_inventory_review: boolean
  dispute?: PaymentDispute | null
  resolved_at?: string | null
  resolved_by?: number | null
  replay_block_reason: string | null
  mail_review?: PaymentTaskMailReview | null
  mail_review_closed?: boolean
  alipay_refund_rejection?: AlipayRefundRejection | null
}

export interface PaymentTaskQuery {
  /** Unlike the order list, payment task pagination starts at zero. */
  page: number
  size: number
  /** Omitted means NEEDS_REPLAY and DEAD. Unresolved legacy inventory acknowledgements are classified as NEEDS_REPLAY. */
  status?: PaymentTaskStatus
  order_id?: string
  task_id?: string
}

export interface PaymentTaskListResponse {
  items: PaymentTask[]
  total: number
  page: number
  size: number
}

export interface PaymentTaskSummary {
  pending: number
  failed: number
  needs_replay: number
  dead: number
  inventory_review?: number
}

export interface PaymentTaskRetryResponse {
  id: number
  status: PaymentTaskStatus
  attempts: number
  replayed_at: string | null
  replayed_by: number | null
}

export interface PaymentTaskResolveResponse {
  id: number
  status: PaymentTaskStatus
  resolved_at: string | null
  resolved_by: number | null
}

export interface PaymentTaskMailReviewResponse {
  id: number
  status: PaymentTaskStatus
  reviewed_at: string
  reviewed_by: number
}

export interface PaymentTaskMailReviewAudit {
  id: number
  outcome: MailReviewOutcome | null
  reason: string
  operator_id: number
  acted_at: string
  previous_status: PaymentTaskStatus
  previous_attempts: number
}

export interface PaymentTaskMailReviewHistory {
  items: PaymentTaskMailReviewAudit[]
  total: number
  page: number
  size: number
}
