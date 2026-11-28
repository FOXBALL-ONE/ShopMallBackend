<script setup lang="ts">
import { computed, ref } from 'vue'
import type { CatalogProduct } from '~/data/catalog'
import type { CustomerCartItem } from '~/types/customer-account'
import { useCatalogApi } from '~/composables/useCatalogApi'
import { customerRequestMessage, useCustomerAccountApi } from '~/composables/useCustomerAccountApi'
import { useCustomerCart } from '~/composables/useCustomerCart'
import { useCustomerSession } from '~/composables/useCustomerSession'

definePageMeta({ middleware: ['customer-auth'] })

const catalogApi = useCatalogApi()
const accountApi = useCustomerAccountApi()
const session = useCustomerSession()
const cart = useCustomerCart()

useHead(() => ({
  title: 'Wishlist · Atelier',
  meta: [{ name: 'description', content: 'Saved lingerie pieces, wish notes and live pricing.' }]
}))

const items = ref<CustomerCartItem[]>([])
const savedProducts = ref<CatalogProduct[]>([])
const savedNotes = ref<Record<string, string>>({})
const isLoading = ref(true)
const requestError = ref('')
const actionMessage = ref('')
const actingVariantId = ref<number | null>(null)
const editingNoteId = ref<number | null>(null)
const noteDraft = ref('')
let retryToken = 0

async function loadWishlist() {
  const token = ++retryToken
  isLoading.value = true
  requestError.value = ''
  actionMessage.value = ''
  const userId = await session.requireSignIn('/wishlist')
  if (!userId) return
  try {
    const result = await accountApi.request<{ wishlist: Array<{ variant_id: number, product_id?: number, note?: string, created_at?: string }> }>('/users/me/wishlist')
    if (token !== retryToken) return
    const wishlistItems = Array.isArray(result.wishlist) ? result.wishlist : []
    savedNotes.value = Object.fromEntries(wishlistItems
      .filter(item => typeof item?.variant_id === 'number')
      .map(item => [String(item.variant_id), typeof item.note === 'string' ? item.note : '']))
    const [cartResult] = await Promise.all([cart.refresh(true)])
    if (token !== retryToken) return
    items.value = cartResult?.items ?? []
    const productIds = [...new Set(wishlistItems.map(item => Number(item.product_id)).filter(Number.isSafeInteger))]
    const products: CatalogProduct[] = []
    for (const productId of productIds) {
      try {
        products.push(await catalogApi.getProduct(productId))
      } catch {
      }
    }
    savedProducts.value = products
  } catch (error: unknown) {
    if (token === retryToken) requestError.value = customerRequestMessage(error, 'Wishlist could not be loaded.')
  } finally {
    if (token === retryToken) isLoading.value = false
  }
}

const cartMap = computed(() => new Map(items.value.map(item => [item.variant_id, item])))
const enrichedItems = computed(() => Object.entries(savedNotes.value).map(([key, note]) => {
  const variantId = Number(key)
  const product = savedProducts.value.find(candidate => candidate.variants?.some(variant => variant.id === variantId)) || null
  return {
    variantId,
    note,
    product,
    cartItem: cartMap.value.get(variantId) || null
  }
}))

function openNote(item: (typeof enrichedItems.value)[number]) {
  editingNoteId.value = item.variantId
  noteDraft.value = item.note
}

async function saveNote(item: (typeof enrichedItems.value)[number]) {
  const note = noteDraft.value.trim()
  savedNotes.value[item.variantId] = note
  editingNoteId.value = null
  actionMessage.value = 'Wish note updated locally. Sync with the wishlist endpoint when available.'
}

async function addToBag(item: (typeof enrichedItems.value)[number]) {
  if (actingVariantId.value) return
  actingVariantId.value = item.variantId
  actionMessage.value = ''
  try {
    await cart.addItem(item.variantId, 1)
    actionMessage.value = 'Added to your shopping bag.'
  } catch (error: unknown) {
    actionMessage.value = customerRequestMessage(error, 'This piece could not be added to the bag.')
  } finally {
    actingVariantId.value = null
  }
}

onMounted(() => { void loadWishlist() })
</script>

<template>
  <main class="store-page wishlist-page">
    <StoreHeader />
    <section class="wishlist-cover">
      <div class="cover-inner">
        <p class="cover-eyebrow">Private edit</p>
        <h1>Kept for<br>another fitting.</h1>
        <p class="cover-copy">Pieces held aside, with notes and live availability from your shopping bag.</p>
      </div>
    </section>
    <section class="wishlist-body" :aria-busy="isLoading">
      <div class="state-row" aria-live="polite">
        <template v-if="isLoading">
          <div v-for="index in 3" :key="index" class="skeleton-card" />
        </template>
        <template v-else>
          <div v-if="requestError" class="notice error" role="alert">
            <UIcon name="i-lucide-triangle-alert" /><span>{{ requestError }}</span>
            <button type="button" @click="loadWishlist">Retry</button>
          </div>
          <div v-else-if="!enrichedItems.length" class="empty">
            <span>No. 01</span>
            <h2>Your wishlist is open</h2>
            <p>Save lace, swim and lounge pieces here. Your live bag will show stock and size readiness.</p>
            <NuxtLink class="line-link" to="/collections/shop">Explore the collection</NuxtLink>
          </div>
          <div v-else-if="actionMessage" class="notice" role="status">{{ actionMessage }}</div>
        </template>
      </div>
      <div v-if="!isLoading && enrichedItems.length" class="wishlist-grid" aria-live="polite">
        <article v-for="item in enrichedItems" :key="item.variantId" class="wish-card">
          <div class="wish-media">
            <img v-if="item.product?.image_details?.[0]?.url" :src="item.product.image_details[0].url" :alt="item.product.image_details[0].alt_text || item.product.name">
            <div v-else class="media-fallback">P°</div>
            <span class="wish-index">{{ String(item.variantId).slice(-4) }}</span>
          </div>
          <div class="wish-copy">
            <h2>{{ item.product?.name || item.cartItem?.name || `Variant ${item.variantId}` }}</h2>
            <p class="variant">{{ item.cartItem?.color || item.product?.color || 'Color to confirm' }} · {{ item.cartItem?.size || item.cartItem?.top_size || 'Size to confirm' }}</p>
            <p class="availability" :class="{ ready: item.cartItem && item.cartItem.stock > 0 }">{{ item.cartItem ? `${item.cartItem.stock} available` : 'Awaiting bag sync' }}</p>
            <button class="quiet-action" type="button" @click="openNote(item)">Edit note</button>
          </div>
          <div v-if="editingNoteId === item.variantId" class="note-editor">
            <label for="wishlist-note">Private fitting note</label>
            <textarea id="wishlist-note" v-model="noteDraft" maxlength="280" rows="3" />
            <button class="solid-action" type="button" @click="saveNote(item)">Save note</button>
          </div>
          <button class="solid-action add" type="button" :disabled="Boolean(actingVariantId) || !item.cartItem || item.cartItem.stock < 1" @click="addToBag(item)">
            <UIcon :name="actingVariantId === item.variantId ? 'i-lucide-loader-circle' : 'i-lucide-shopping-bag'" />
            {{ actingVariantId === item.variantId ? 'Adding…' : 'Add to bag' }}
          </button>
        </article>
      </div>
    </section>
    <StoreFooter />
  </main>
</template>

<style scoped>
.wishlist-page { background: var(--store-paper); }
.wishlist-cover { min-height: 340px; display: flex; align-items: flex-end; background: linear-gradient(90deg, rgba(154,64,85,.16), rgba(241,232,231,.9)), var(--store-linen); border-bottom: 1px solid var(--store-line); }
.cover-inner { width: min(100% - 64px, 1440px); margin-inline: auto; padding: 72px 0 54px; }
.cover-eyebrow { margin: 0 0 16px; color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 10px; letter-spacing: .18em; text-transform: uppercase; }
.cover-inner h1 { margin: 0; font-family: 'Playfair Display', Georgia, serif; font-size: clamp(46px, 6vw, 82px); font-weight: 500; letter-spacing: -.05em; line-height: .94; }
.cover-copy { max-width: 480px; margin: 22px 0 0; color: var(--store-muted); font-size: 14px; line-height: 1.7; }
.wishlist-body { width: min(100% - 64px, 1240px); margin-inline: auto; padding: 64px 0 96px; }
.state-row { min-height: 90px; }
.notice { display: flex; align-items: center; gap: 10px; padding: 13px 16px; border: 1px solid var(--store-line); background: rgba(255,255,255,.72); font-size: 13px; }
.notice.error { border-color: rgba(154,64,85,.45); color: var(--store-wine); }
.notice button { margin-left: auto; border: 1px solid currentColor; background: transparent; padding: 7px 12px; font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .1em; text-transform: uppercase; }
.empty { max-width: 520px; }
.empty span { color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 10px; letter-spacing: .18em; }
.empty h2 { margin: 10px 0 0; font-family: 'Playfair Display', Georgia, serif; font-size: clamp(30px, 4vw, 44px); font-weight: 500; letter-spacing: -.03em; }
.empty p { margin: 12px 0 18px; color: var(--store-muted); line-height: 1.7; }
.line-link { display: inline-flex; color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 10px; letter-spacing: .12em; text-transform: uppercase; }
.wishlist-grid { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 36px; margin-top: 30px; }
.wish-card { display: grid; align-content: start; border: 1px solid var(--store-line); background: rgba(255,255,255,.66); }
.wish-media { position: relative; overflow: hidden; aspect-ratio: .82; background: var(--store-linen); }
.wish-media img { width: 100%; height: 100%; object-fit: cover; }
.media-fallback { display: grid; place-items: center; width: 100%; height: 100%; color: var(--store-wine); font-family: 'Playfair Display', Georgia, serif; font-size: 42px; }
.wish-index { position: absolute; top: 14px; left: 14px; color: #fff; background: rgba(36,29,33,.72); padding: 5px 8px; font-family: 'DM Mono', monospace; font-size: 8px; letter-spacing: .12em; }
.wish-copy { padding: 21px 20px 16px; }
.wish-copy h2 { margin: 0; font-family: 'Playfair Display', Georgia, serif; font-size: 24px; font-weight: 500; line-height: 1.15; }
.variant { margin: 10px 0 0; color: var(--store-muted); font-size: 12px; }
.availability { margin: 8px 0 0; color: var(--store-plum); font-size: 11px; }
.availability.ready { color: var(--store-wine); }
.quiet-action { margin-top: 16px; border: 0; padding: 0; color: var(--store-wine); background: none; cursor: pointer; font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .1em; text-transform: uppercase; }
.note-editor { padding: 0 20px 18px; display: grid; gap: 9px; }
.note-editor label { color: var(--store-plum); font-size: 10px; letter-spacing: .1em; text-transform: uppercase; }
.note-editor textarea { resize: vertical; min-height: 78px; border: 1px solid var(--store-line); background: var(--store-paper); padding: 10px; font-size: 13px; line-height: 1.6; }
.solid-action { min-height: 44px; display: inline-flex; align-items: center; justify-content: center; gap: 9px; margin: 0 20px 20px; border: 1px solid var(--store-ink); color: #fff; background: var(--store-ink); cursor: pointer; font-family: 'DM Mono', monospace; font-size: 10px; letter-spacing: .09em; text-transform: uppercase; }
.solid-action:disabled { opacity: .48; cursor: not-allowed; }
.is-spinning { animation: spin .8s linear infinite; }
.wishlist-page :deep(a:focus-visible), .wishlist-page :deep(button:focus-visible), .wishlist-page :deep(textarea:focus-visible) { outline: 2px solid var(--store-wine); outline-offset: 3px; }
@media (max-width: 900px) { .wishlist-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 24px; } }
@media (max-width: 620px) { .cover-inner { padding: 54px 0 40px; } .wishlist-body { padding: 44px 0 72px; } .wishlist-grid { grid-template-columns: 1fr; } }
@media (prefers-reduced-motion: reduce) { .is-spinning { animation: none; } }
</style>
