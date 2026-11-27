import type { SupportTicketMessage } from '~/types/support-ticket'

const attachmentTypes: Record<string, string> = {
  png: 'image/png',
  jpg: 'image/jpeg',
  jpeg: 'image/jpeg',
  webp: 'image/webp',
  pdf: 'application/pdf',
  txt: 'text/plain',
}

export const SUPPORT_TICKET_ATTACHMENT_ACCEPT = Object.keys(attachmentTypes).map(extension => `.${extension}`).join(',')
export const SUPPORT_TICKET_ATTACHMENT_HINT = '支持 PNG、JPG、JPEG、WebP、PDF、TXT，最多 10 个，合计不超过 50 MiB。'

export function supportTicketAttachmentError(files: readonly File[]): string | null {
  if (files.length > 10 || files.reduce((total, file) => total + file.size, 0) > 50 * 1024 * 1024) {
    return SUPPORT_TICKET_ATTACHMENT_HINT
  }
  for (const file of files) {
    const extension = file.name.trim().match(/\.([^.]+)$/)?.[1]?.toLowerCase()
    const type = extension && Object.hasOwn(attachmentTypes, extension) ? attachmentTypes[extension] : undefined
    if (!type) return `「${file.name}」的格式不受支持。${SUPPORT_TICKET_ATTACHMENT_HINT}`
    if (file.size === 0) return `「${file.name}」是空文件，请选择大于 0 字节的文件。`
    if (file.type.toLowerCase() !== type) return `「${file.name}」的文件类型须为 ${type}，请重新选择原格式文件。`
  }
  return null
}

export function supportTicketErrorMessage(error: unknown): string {
  if (error && typeof error === 'object') {
    const value = error as { statusMessage?: string; message?: string }
    return value.statusMessage || value.message || '未知错误'
  }
  return '未知错误'
}

export function supportTicketErrorStatus(error: unknown): number | undefined {
  if (error && typeof error === 'object') {
    return (error as { statusCode?: number }).statusCode
  }
}

export function mergeSupportTicketMessages(earlier: SupportTicketMessage[], later: SupportTicketMessage[]) {
  const ids = new Set(later.map(item => item.id))
  return [...earlier.filter(item => !ids.has(item.id)), ...later]
}
