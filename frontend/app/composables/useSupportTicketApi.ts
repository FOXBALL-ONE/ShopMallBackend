import type {
  CloseCustomerSupportTicketResponse,
  CreateCustomerSupportTicketInput,
  CreateCustomerSupportTicketResponse,
  CustomerSupportTicketDetail,
  CustomerSupportTicketListQuery,
  CustomerSupportTicketListResponse,
  CustomerSupportTicketMessagePage,
  CustomerSupportTicketOptions,
  SendCustomerSupportTicketMessageResponse
} from '~/types/support-ticket'
import { supportTicketMessagePageSize } from '~/utils/customer-support-ticket'

const formHeaders = { 'Content-Type': 'application/x-www-form-urlencoded;charset=UTF-8' }

export function useSupportTicketApi() {
  const http = useHttp()

  return {
    getOptions() {
      return http.get<CustomerSupportTicketOptions>('/support-tickets/options', undefined, { retry: 0 })
    },

    listTickets(query: CustomerSupportTicketListQuery, signal?: AbortSignal) {
      return http.get<CustomerSupportTicketListResponse>('/support-tickets', { ...query }, { retry: 0, signal })
    },

    getTicket(ticketId: number, { page = 1, beforeMessageId }: CustomerSupportTicketMessagePage = {}) {
      return http.get<CustomerSupportTicketDetail>(`/support-tickets/${ticketId}`, {
        message_page: page,
        message_size: supportTicketMessagePageSize,
        ...(beforeMessageId === undefined ? {} : { before_message_id: beforeMessageId })
      }, { retry: 0 })
    },

    downloadAttachment(ticketId: number, attachmentId: number, signal: AbortSignal) {
      return http.get<Blob>(`/support-tickets/${ticketId}/attachments/${attachmentId}/download`, undefined, {
        retry: 0,
        signal,
        cache: 'no-store',
        redirect: 'error',
        headers: { Accept: '*/*' },
        onRequest({ options }) {
          // Keep the shared HTTP client's authorization and refresh behavior for binary responses.
          const downloadOptions: { responseType?: 'json' | 'blob' } = options
          downloadOptions.responseType = 'blob'
        },
        async onResponse({ response }) {
          const body: unknown = response._data
          if (!(body instanceof Blob)) return
          if (response.ok) {
            response._data = { status: response.status, data: body }
          } else {
            try {
              response._data = JSON.parse(await body.text())
            } catch {
              response._data = undefined
            }
          }
        }
      })
    },

    createTicket({ order_no, ...input }: CreateCustomerSupportTicketInput, key: string, signal: AbortSignal, replayOnly = false) {
      const body = new URLSearchParams(input)
      if (order_no) body.set('order_no', order_no)
      return http.post<CreateCustomerSupportTicketResponse, URLSearchParams>('/support-tickets', body, {
        payloadMode: 'json', retry: 0, signal,
        ...(replayOnly ? { params: { replay_only: true }, businessErrorStatuses: [409] } : {}),
        headers: { ...formHeaders, 'Idempotency-Key': key }
      })
    },

    sendTicketMessage(ticketId: number, content: string | null, files: readonly File[], key: string, signal: AbortSignal, replayOnly = false) {
      const formData = new FormData()
      if (content) formData.append('content', content)
      files.forEach(file => formData.append('files', file, file.name))
      return http.post<SendCustomerSupportTicketMessageResponse, FormData>(`/support-tickets/${ticketId}/messages`, formData, {
        payloadMode: 'json', retry: 0, signal,
        ...(replayOnly ? { params: { replay_only: true }, businessErrorStatuses: [409] } : {}),
        headers: { 'Idempotency-Key': key }
      })
    },

    closeTicket(ticketId: number, signal: AbortSignal) {
      return http.post<CloseCustomerSupportTicketResponse>(`/support-tickets/${ticketId}/close`, undefined, { retry: 0, signal })
    }
  }
}
