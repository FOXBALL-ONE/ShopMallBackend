import { newSupportTicketKey } from '~/utils/customer-support-ticket'

const storagePrefix = 'shopmall:support-ticket:pending:v1:'

interface PendingRequest {
  key: string
  startedAt: number
}

function readPendingRequest(value: string | null): PendingRequest | undefined {
  try {
    const request: unknown = JSON.parse(value ?? 'null')
    if (!request || typeof request !== 'object') return
    if (!('key' in request) || typeof request.key !== 'string'
      || !/^customer-ticket-(?:create|reply)-[a-z0-9-]{1,100}$/i.test(request.key)) return
    if ('startedAt' in request && typeof request.startedAt === 'number' && Number.isSafeInteger(request.startedAt)) {
      return { key: request.key, startedAt: request.startedAt }
    }
    if ('expiresAt' in request && typeof request.expiresAt === 'number' && Number.isSafeInteger(request.expiresAt)) {
      // Earlier versions persisted a deadline exactly 900 seconds after reservation.
      return { key: request.key, startedAt: request.expiresAt - 900_000 }
    }
  } catch {
    // A malformed entry can be discarded during the next reservation.
  }
}

async function sha256(data: ArrayBuffer | Uint8Array<ArrayBuffer>) {
  const digest = await globalThis.crypto.subtle.digest('SHA-256', data)
  return Array.from(new Uint8Array(digest), byte => byte.toString(16).padStart(2, '0')).join('')
}

export function createSupportTicketRequestKeys() {
  const pending = new Map<string, PendingRequest>()
  const completed = new Set<string>()
  const rateLimited = new Set<string>()
  const fileIds = new WeakMap<File, number>()
  let nextFileId = 0

  return {
    async reserve(
      operation: 'create' | 'reply',
      fields: readonly (string | number | null)[],
      files: readonly File[],
      signal: AbortSignal,
      receiptLifetimeSeconds: number | undefined
    ) {
      let storageKey: string | undefined
      let identity: string
      if (globalThis.crypto?.subtle) {
        const attachments = []
        for (const file of files) {
          const digest = await sha256(await file.arrayBuffer())
          if (signal.aborted) return
          const filename = file.name.split(/[/\\]/).at(-1)?.trim()
          const contentType = file.type.split(';')[0]?.trim().toLowerCase()
          attachments.push([filename, contentType, file.size, digest])
        }
        identity = await sha256(new TextEncoder().encode(JSON.stringify([operation, fields, attachments])))
        storageKey = `${storagePrefix}${identity}`
      } else {
        // In insecure contexts keep retry identity in memory, using the selected File objects.
        const attachments = files.map(file => {
          let id = fileIds.get(file)
          if (id === undefined) {
            id = ++nextFileId
            fileIds.set(file, id)
          }
          return id
        })
        identity = JSON.stringify([operation, fields, attachments])
      }
      if (signal.aborted) return

      let storage: Storage | undefined
      let previous = pending.get(identity)
      if (import.meta.client && storageKey) {
        try {
          storage = window.sessionStorage
          const saved = readPendingRequest(storage?.getItem(storageKey) ?? null)
          if (saved && !completed.has(saved.key)) previous ??= saved
        } catch {
          // The in-memory record remains available when session storage cannot be read.
        }
      }
      const keyInStorage = storageKey

      function begin(previousRequest?: PendingRequest) {
        const request = previousRequest ?? { key: newSupportTicketKey(operation), startedAt: Date.now() }
        const { key } = request
        const replayOnly = Boolean(previousRequest) && !rateLimited.delete(key)
        pending.set(identity, request)
        if (storage && keyInStorage) {
          try {
            storage.setItem(keyInStorage, JSON.stringify(request))
          } catch {
            // Keep tracking the unresolved request in memory.
          }
        }
        return {
          key,
          replayOnly,
          allowRateLimitedRetry() {
            if (!replayOnly) rateLimited.add(key)
          },
          complete() {
            if (pending.get(identity)?.key === key) pending.delete(identity)
            if (import.meta.client && keyInStorage) {
              try {
                const currentStorage = window.sessionStorage
                if (readPendingRequest(currentStorage.getItem(keyInStorage))?.key === key) {
                  currentStorage.removeItem(keyInStorage)
                }
              } catch {
                completed.add(key)
              }
            }
          }
        }
      }

      const replace = () => {
        if (previous) rateLimited.delete(previous.key)
        return begin()
      }
      if (previous) {
        const age = Date.now() - previous.startedAt
        if (receiptLifetimeSeconds === undefined || age < 0 || age >= receiptLifetimeSeconds * 1000) {
          return { key: previous.key, replace }
        }
      }
      return { key: previous?.key, replace, submit: () => begin(previous) }
    }
  }
}
