<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import type { CatalogProduct } from '~/data/catalog'
import { catalogImages } from '~/utils/catalog-images'
import { customerRequestDetails } from '~/composables/useCustomerAccountApi'

useHead({
  title: 'Wishlist · Atelier',
  meta: [{ name: 'description', content: 'Saved pieces and fitting notes from this browser.' }]
})

const catalogApi = useCatalogApi()
const wishlist = useCustomerWishlist()
const { formatMoney } = useStorefrontI18n()
const savedProducts = ref<Record<number, CatalogProduct | 'unavailable' | 'error'>>({})
const isLoadingProducts = ref(false)
const storageError = ref('')
const editingNoteId = ref<number | null>(null)
const noteDraft = ref('')
let loadVersion = 0

const productIds = computed(() => wishlist.entries.value.map(entry => entry.productId).join(','))
const isLoading = computed(() => wishlist.status.value === 'loading' || isLoadingProducts.value)
const items = computed(() => wishlist.entries.value.map(entry => {
  const result = savedProducts.value[entry.productId]
  const product = typeof result === 'object' ? result : null
  return { ...entry, product, image: product ? catalogImages(product)[0] : undefined, status: typeof result === 'string' ? result : undefined }
}))
const hasCatalogError = computed(() => items.value.some(item => item.status === 'error'))

async function loadProducts() {
  const version = ++loadVersion
  const ids = wishlist.entries.value.map(entry => entry.productId)
  const results = { ...savedProducts.value }
  const missing = ids.filter(id => !results[id] || results[id] === 'error')
  isLoadingProducts.value = missing.length > 0
  await Promise.all(missing.map(async id => {
    try {
      const product = await catalogApi.getProduct(id)
      results[id] = product.status === 'ACTIVE' ? product : 'unavailable'
    } catch (error: unknown) {
      results[id] = customerRequestDetails(error).status === 404 ? 'unavailable' : 'error'
    }
  }))
  if (version !== loadVersion) return
  savedProducts.value = results
  isLoadingProducts.value = false
}

function openNote(item: (typeof items.value)[number]) {
  editingNoteId.value = item.productId
  noteDraft.value = item.note
  storageError.value = ''
}

function saveNote(productId: number) {
  storageError.value = ''
  try {
    wishlist.saveNote(productId, noteDraft.value)
    editingNoteId.value = null
  } catch {
    storageError.value = 'The note could not be saved in this browser.'
  }
}

function remove(productId: number) {
  storageError.value = ''
  try {
    wishlist.remove(productId)
    if (editingNoteId.value === productId) editingNoteId.value = null
  } catch {
    storageError.value = 'The piece could not be removed from this browser’s wishlist.'
  }
}

watch(productIds, loadProducts, { immediate: true })
onBeforeUnmount(() => { loadVersion += 1 })
</script>

<template>
  <main class="store-page wishlist-page">
    <StoreHeader />
    <section class="wishlist-cover">
      <div class="cover-inner">
        <p class="cover-eyebrow">Wishlist</p>
        <h1>Kept for<br>another fitting.</h1>
        <p class="cover-copy">Your saved pieces and notes are stored only in this browser profile on this device.</p>
      </div>
    </section>
    <section class="wishlist-body" :aria-busy="isLoading">
      <div class="state-row" aria-live="polite">
        <p v-if="isLoading" role="status">Loading saved pieces…</p>
        <div v-else-if="wishlist.status.value === 'unavailable'" class="notice error" role="alert">
          <UIcon name="i-lucide-triangle-alert" aria-hidden="true" />
          <span>Your wishlist could not be read from this browser.</span>
          <button type="button" @click="wishlist.restore">Retry</button>
        </div>
        <template v-else>
          <div v-if="storageError" class="notice error" role="alert">{{ storageError }}</div>
          <div v-if="hasCatalogError" class="notice error" role="alert">
            <UIcon name="i-lucide-triangle-alert" aria-hidden="true" />
            <span>Some saved pieces could not be loaded from the catalog.</span>
            <button type="button" @click="loadProducts">Retry</button>
          </div>
          <div v-if="!items.length" class="empty">
            <h2>Your wishlist is open</h2>
            <p>Use the heart on a product card to save it for another fitting.</p>
            <NuxtLink class="line-link" to="/collections/shop">Explore the collection</NuxtLink>
          </div>
          <div v-else class="wishlist-grid">
            <article v-for="item in items" :key="item.productId" class="wish-card">
              <div class="wish-media">
                <img v-if="item.image" :src="item.image.url" :alt="item.image.alt_text || item.product?.name || ''" loading="lazy">
                <div v-else class="media-fallback" aria-hidden="true">P°</div>
              </div>
              <div class="wish-copy">
                <h2>{{ item.product?.name || (item.status === 'unavailable' ? 'Piece no longer available' : 'Catalog details unavailable') }}</h2>
                <template v-if="item.product">
                  <p class="variant">{{ formatMoney(item.product.price, 'USD') }}<template v-if="item.product.color"> · {{ item.product.color }}</template></p>
                  <p class="availability" :class="{ ready: item.product.warehouse_volume > 0 }">{{ item.product.warehouse_volume > 0 ? 'In stock' : 'Out of stock' }}</p>
                </template>
                <p v-if="item.note && editingNoteId !== item.productId" class="variant">{{ item.note }}</p>
                <div class="wish-actions">
                  <button class="quiet-action" type="button" @click="openNote(item)">{{ item.note ? 'Edit note' : 'Add note' }}</button>
                  <button class="quiet-action" type="button" @click="remove(item.productId)">Remove from wishlist</button>
                </div>
              </div>
              <form v-if="editingNoteId === item.productId" class="note-editor" @submit.prevent="saveNote(item.productId)">
                <label :for="`wishlist-note-${item.productId}`">Fitting note</label>
                <textarea :id="`wishlist-note-${item.productId}`" v-model="noteDraft" maxlength="280" rows="3" />
                <button class="quiet-action" type="submit">Save note</button>
                <button class="quiet-action" type="button" @click="editingNoteId = null">Cancel</button>
              </form>
              <NuxtLink v-if="item.product" class="solid-action" :to="`/product/${item.productId}`">View piece</NuxtLink>
            </article>
          </div>
        </template>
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
.empty h2 { margin: 10px 0 0; font-family: 'Playfair Display', Georgia, serif; font-size: clamp(30px, 4vw, 44px); font-weight: 500; letter-spacing: -.03em; }
.empty p { margin: 12px 0 18px; color: var(--store-muted); line-height: 1.7; }
.line-link { display: inline-flex; color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 10px; letter-spacing: .12em; text-transform: uppercase; }
.wishlist-grid { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 36px; margin-top: 30px; }
.wish-card { display: grid; align-content: start; border: 1px solid var(--store-line); background: rgba(255,255,255,.66); }
.wish-media { position: relative; overflow: hidden; aspect-ratio: .82; background: var(--store-linen); }
.wish-media img { width: 100%; height: 100%; object-fit: cover; }
.media-fallback { display: grid; place-items: center; width: 100%; height: 100%; color: var(--store-wine); font-family: 'Playfair Display', Georgia, serif; font-size: 42px; }
.wish-copy { padding: 21px 20px 16px; }
.wish-copy h2 { margin: 0; font-family: 'Playfair Display', Georgia, serif; font-size: 24px; font-weight: 500; line-height: 1.15; }
.variant { margin: 10px 0 0; color: var(--store-muted); font-size: 12px; }
.availability { margin: 8px 0 0; color: var(--store-plum); font-size: 11px; }
.availability.ready { color: var(--store-wine); }
.wish-actions { display: flex; flex-wrap: wrap; gap: 16px; }
.quiet-action { margin-top: 16px; border: 0; padding: 0; color: var(--store-wine); background: none; cursor: pointer; font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .1em; text-transform: uppercase; }
.note-editor { padding: 0 20px 18px; display: grid; gap: 9px; }
.note-editor label { color: var(--store-plum); font-size: 10px; letter-spacing: .1em; text-transform: uppercase; }
.note-editor textarea { resize: vertical; min-height: 78px; border: 1px solid var(--store-line); background: var(--store-paper); padding: 10px; font-size: 13px; line-height: 1.6; }
.solid-action { text-decoration: none; min-height: 44px; display: inline-flex; align-items: center; justify-content: center; gap: 9px; margin: 0 20px 20px; border: 1px solid var(--store-ink); color: #fff; background: var(--store-ink); cursor: pointer; font-family: 'DM Mono', monospace; font-size: 10px; letter-spacing: .09em; text-transform: uppercase; }
.wishlist-page :deep(a:focus-visible), .wishlist-page :deep(button:focus-visible), .wishlist-page :deep(textarea:focus-visible) { outline: 2px solid var(--store-wine); outline-offset: 3px; }
@media (max-width: 900px) { .wishlist-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 24px; } }
@media (max-width: 620px) { .cover-inner { padding: 54px 0 40px; } .wishlist-body { padding: 44px 0 72px; } .wishlist-grid { grid-template-columns: 1fr; } }
</style>
