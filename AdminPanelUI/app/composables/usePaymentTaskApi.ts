import type {
  MailReviewOutcome,
  PaymentTaskListResponse,
  PaymentTaskMailReviewHistory,
  PaymentTaskMailReviewResponse,
  PaymentTaskQuery,
  PaymentTaskResolveResponse,
  PaymentTaskRetryResponse,
  PaymentTaskSummary,
} from '~/types/payment-task'

export const usePaymentTaskApi = () => {
  const config = useRuntimeConfig()
  const adminApiBase = (config.public.adminApiBase as string) || 'http://127.0.0.1:8080/admin/api'
  const { get, post } = useHttp(adminApiBase)

  function list(query: PaymentTaskQuery): Promise<PaymentTaskListResponse> {
    return get<PaymentTaskListResponse>('/payment-tasks', { ...query })
  }

  function summary(): Promise<PaymentTaskSummary> {
    return get<PaymentTaskSummary>('/payment-tasks/summary')
  }

  function retry(taskId: number, reason: string): Promise<PaymentTaskRetryResponse> {
    const form = new FormData()
    form.append('reason', reason)
    return post<PaymentTaskRetryResponse, FormData>(`/payment-tasks/${taskId}/retry`, form, { payloadMode: 'json' })
  }

  function resolve(taskId: number, reason: string): Promise<PaymentTaskResolveResponse> {
    const form = new FormData()
    form.append('reason', reason)
    return post<PaymentTaskResolveResponse, FormData>(`/payment-tasks/${taskId}/resolve`, form, { payloadMode: 'json' })
  }

  function restoreAlipayFulfillment(taskId: number, reason: string): Promise<PaymentTaskResolveResponse> {
    const form = new FormData()
    form.append('reason', reason)
    return post<PaymentTaskResolveResponse, FormData>(`/payment-tasks/${taskId}/restore-alipay-fulfillment`, form, { payloadMode: 'json' })
  }

  function reviewMail(
    taskId: number,
    outcome: MailReviewOutcome,
    reviewVersion: string,
    verified: boolean,
    reason: string,
  ): Promise<PaymentTaskMailReviewResponse> {
    const form = new FormData()
    form.append('outcome', outcome)
    form.append('review_version', reviewVersion)
    form.append('verified', String(verified))
    form.append('reason', reason)
    return post<PaymentTaskMailReviewResponse, FormData>(`/payment-tasks/${taskId}/review-mail`, form, { payloadMode: 'json' })
  }

  function mailReviewHistory(taskId: number, page: number): Promise<PaymentTaskMailReviewHistory> {
    return get<PaymentTaskMailReviewHistory>(`/payment-tasks/${taskId}/mail-review-history`, { page })
  }

  return { list, summary, retry, resolve, restoreAlipayFulfillment, reviewMail, mailReviewHistory }
}
