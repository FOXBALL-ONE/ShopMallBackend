import type {
  PaymentTaskListResponse,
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
    return post<PaymentTaskResolveResponse>(`/payment-tasks/${taskId}/resolve`, { reason }, { payloadMode: 'query' })
  }

  return { list, summary, retry, resolve }
}
