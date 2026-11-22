export type PaymentTaskStatus = 'PENDING' | 'SENT' | 'ACKNOWLEDGED' | 'NEEDS_REPLAY' | 'DEAD'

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
  dispute?: PaymentDispute | null
  resolved_at?: string | null
  resolved_by?: number | null
}

export interface PaymentTaskQuery {
  /** Unlike the order list, payment task pagination starts at zero. */
  page: number
  size: number
  /** Omitted means NEEDS_REPLAY and DEAD, as selected by the backend. */
  status?: PaymentTaskStatus
  order_id?: string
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
