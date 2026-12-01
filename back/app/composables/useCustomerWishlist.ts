import { onMounted, readonly } from 'vue'

const storageKey = 'pelissa_back_wishlist_v1'

type WishlistEntry = { productId: number, note: string }

function readEntries(storage: Storage): WishlistEntry[] {
  const stored = storage.getItem(storageKey)
  if (!stored) return []

  let entries: unknown
  try {
    entries = JSON.parse(stored)
  } catch {
    return []
  }
  if (!Array.isArray(entries)) return []

  const saved = new Map<number, WishlistEntry>()
  for (const entry of entries as unknown[]) {
    if (!entry || typeof entry !== 'object' || !('productId' in entry) || !('note' in entry)) continue
    const { productId, note } = entry
    if (typeof productId !== 'number' || !Number.isSafeInteger(productId) || productId < 1 || typeof note !== 'string') continue
    saved.set(productId, { productId, note: note.slice(0, 280) })
  }
  return [...saved.values()]
}

export function useCustomerWishlist() {
  const entries = useState<WishlistEntry[]>('customer-wishlist-entries', () => [])
  const status = useState<'loading' | 'ready' | 'unavailable'>('customer-wishlist-status', () => 'loading')

  function restore() {
    try {
      entries.value = readEntries(window.localStorage)
      status.value = 'ready'
    } catch {
      status.value = 'unavailable'
    }
  }

  onMounted(() => {
    if (status.value === 'loading') restore()
  })

  function save(update: (current: WishlistEntry[]) => WishlistEntry[]) {
    const storage = window.localStorage
    const updated = update(readEntries(storage))
    storage.setItem(storageKey, JSON.stringify(updated))
    entries.value = updated
    status.value = 'ready'
  }

  return {
    entries: readonly(entries),
    status: readonly(status),
    restore,
    contains: (productId: number) => entries.value.some(entry => entry.productId === productId),
    add(productId: number) {
      if (!Number.isSafeInteger(productId) || productId < 1) throw new Error('This piece cannot be saved.')
      save(current => current.some(entry => entry.productId === productId)
        ? current
        : [...current, { productId, note: '' }])
    },
    remove(productId: number) {
      save(current => current.filter(entry => entry.productId !== productId))
    },
    saveNote(productId: number, note: string) {
      save(current => {
        if (!current.some(entry => entry.productId === productId)) throw new Error('This piece is no longer saved.')
        return current.map(entry => entry.productId === productId ? { productId, note: note.trim().slice(0, 280) } : entry)
      })
    }
  }
}
