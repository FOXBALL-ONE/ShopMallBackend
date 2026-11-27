import type { CustomerSupportTicketMessage } from '~/types/support-ticket'

export const supportTicketMessagePageSize = 50

const attachmentTypes: Readonly<Record<string, string>> = {
  png: 'image/png',
  jpg: 'image/jpeg',
  jpeg: 'image/jpeg',
  webp: 'image/webp',
  pdf: 'application/pdf',
  txt: 'text/plain'
}

export const supportTicketAttachmentAccept = Object.keys(attachmentTypes).map(extension => `.${extension}`).join(',')

export function supportTicketAttachmentError(files: readonly File[]) {
  if (files.length > 10) return 'fileCount'
  if (files.reduce((total, file) => total + file.size, 0) > 50 * 1024 * 1024) return 'fileSize'
  for (const file of files) {
    const extension = file.name.trim().match(/\.([^.]+)$/)?.[1]?.toLowerCase() ?? ''
    if (!Object.hasOwn(attachmentTypes, extension) || file.type.split(';')[0]?.trim().toLowerCase() !== attachmentTypes[extension]) {
      return 'fileType'
    }
    if (!file.size) return 'fileEmpty'
  }
  return null
}

export function newSupportTicketKey(operation: 'create' | 'reply') {
  const randomPart = globalThis.crypto?.randomUUID?.() ?? `${Date.now()}-${Math.random().toString(36).slice(2)}`
  return `customer-ticket-${operation}-${randomPart}`
}

export function compareSupportTicketMessages(left: CustomerSupportTicketMessage, right: CustomerSupportTicketMessage) {
  const leftTime = left.created_at ? Date.parse(left.created_at) : 0
  const rightTime = right.created_at ? Date.parse(right.created_at) : 0
  if (leftTime !== rightTime && Number.isFinite(leftTime - rightTime)) return leftTime - rightTime
  const fraction = (value: string | null) => (value?.match(/T\d{2}:\d{2}:\d{2}\.(\d+)/)?.[1] ?? '').padEnd(9, '0')
  return fraction(left.created_at).localeCompare(fraction(right.created_at)) || left.id - right.id
}

export function mergeSupportTicketMessages(
  current: readonly CustomerSupportTicketMessage[],
  incoming: readonly CustomerSupportTicketMessage[]
) {
  const messages = new Map(current.map(message => [message.id, message]))
  for (const message of incoming) messages.set(message.id, message)
  return [...messages.values()].sort(compareSupportTicketMessages)
}

export function supportTicketSessionScope(token: string | null | undefined) {
  const payload = token?.split('.')[1]
  if (!payload) return ''
  try {
    const base64 = payload.replace(/-/g, '+').replace(/_/g, '/')
    const { role, aud, auth_version } = JSON.parse(atob(base64)) as Record<string, unknown>
    // Token refresh changes the access token but keeps the account's authorization scope.
    return JSON.stringify([role, aud, auth_version])
  } catch {
    return ''
  }
}
