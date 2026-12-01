<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { customerRequestMessage } from '~/composables/useCustomerAccountApi'
import { useProductReviews } from '~/composables/useProductReviews'
import { catalogImages } from '~/utils/catalog-images'
import { buildVariantIndex, evaluateVariantSelection, MISSING_OPTION, optionText, SKU_DIMENSION } from '~/utils/catalog-variants'

const route = useRoute()
const router = useRouter()
const catalogApi = useCatalogApi()
const session = useCustomerSession()
const customerCart = useCustomerCart()
const toast = useToast()
const { catalogProductTypeName, formatMoney, t } = useStorefrontI18n()
const productId = computed(() => Number(route.params.id))
const { data: product, status, error, refresh } = await useAsyncData(
  () => `other-product-${productId.value}`,
  () => catalogApi.getProduct(productId.value),
  { lazy: true },
)
const { data: definitions, error: definitionsError } = useAsyncData(
  () => `other-product-definitions-${product.value?.product_type ?? ''}`,
  () => product.value ? catalogApi.getDefinitions(product.value.product_type) : Promise.resolve([]),
  { default: () => [], lazy: true, server: false },
)
const { data: relatedPage } = useAsyncData(
  () => `other-product-related-${product.value?.id ?? ''}`,
  () => product.value
    ? catalogApi.listProducts({ page: 1, size: 8, product_type: product.value.product_type, sort_by: 'CREATED_AT', ascending: false })
    : Promise.resolve({ list: [], pagination: { page: 1, size: 8, total_items: 0, total_pages: 0 } }),
  { lazy: true, server: false },
)
const relatedProducts = computed(() => (relatedPage.value?.list ?? []).filter(item => item.id !== product.value?.id).slice(0, 4))

const reviewProductId = computed(() => product.value?.id === productId.value ? productId.value : undefined)
const { reviews, reviewsStatus, reviewPage, reviewPageCount, changeReviewPage, refreshReviews } = useProductReviews(reviewProductId)

const selectedImage = ref(0)
const isImagePreviewOpen = ref(false)
const selection = ref<Record<string, string>>({})
const quantity = ref(1)
const isAdding = ref(false)
const isAdded = ref(false)
const addError = ref('')
let feedbackTimer: ReturnType<typeof setTimeout> | undefined

const variantIndex = computed(() => buildVariantIndex(product.value?.variants ?? [], definitions.value))
const variants = computed(() => [...variantIndex.value.variants.values()])
const variantState = computed(() => evaluateVariantSelection(variantIndex.value, selection.value))
const dimensions = computed(() => variantIndex.value.dimensions.map(dimension => ({
  ...dimension,
  label: dimension.kind === 'size' ? t('productDetail.size')
    : dimension.kind === 'color' ? t('productDetail.color')
      : dimension.code === SKU_DIMENSION ? t('productDetail.sku') : dimension.name || dimension.code.replaceAll('_', ' '),
})))
const selectedVariant = computed(() => variantState.value.selectedVariant)
const hasSelection = computed(() => Object.keys(selection.value).length > 0)
const displayedPrice = computed(() => {
  if (selectedVariant.value) return formatMoney(selectedVariant.value.price, 'USD')
  const prices = (variantState.value.matches.length ? variantState.value.matches : variants.value)
    .map(variant => Number(variant.price)).filter(Number.isFinite)
  if (!prices.length) return formatMoney(0, 'USD')
  const minimum = Math.min(...prices)
  const maximum = Math.max(...prices)
  return minimum === maximum ? formatMoney(minimum, 'USD') : `${formatMoney(minimum, 'USD')} – ${formatMoney(maximum, 'USD')}`
})
const cartLine = computed(() => customerCart.cart.value?.customer_id === session.userId.value
  ? customerCart.items.value.find(item => item.variant_id === selectedVariant.value?.id)
  : undefined)
const availableStock = computed(() => Math.min(selectedVariant.value?.warehouse_volume ?? 0, cartLine.value?.stock ?? Infinity))
const maximumQuantity = computed(() => Math.max(0, Math.min(availableStock.value, 99) - (cartLine.value?.quantity ?? 0)))
const checkoutCleanupPending = computed(() => selectedVariant.value
  && customerCart.pendingCleanupVariantIds.value.has(selectedVariant.value.id))
const canAddToCart = computed(() => Boolean(selectedVariant.value && quantity.value <= maximumQuantity.value
  && !checkoutCleanupPending.value && !isAdding.value))
const addButtonLabel = computed(() => {
  if (isAdded.value) return 'productDetail.added'
  if (!variants.value.some(variant => variant.warehouse_volume > 0) || (selectedVariant.value && availableStock.value <= 0)) return 'productDetail.soldOut'
  if (!selectedVariant.value) return 'productDetail.selectOptions'
  if (checkoutCleanupPending.value) return 'cartPage.orderedItem'
  return maximumQuantity.value > 0 ? 'productDetail.addToCart' : 'productDetail.cartLimitReached'
})
const images = computed(() => {
  const images = product.value ? catalogImages(product.value) : []
  return images.length ? images : [{ url: '/lingerie/hero-soft.jpg', alt_text: product.value?.name ?? '', is_primary: true }]
})
const mainImage = computed(() => images.value[selectedImage.value] ?? images.value[0])
const definitionNames = computed(() => new Map(definitions.value.map(definition => [definition.code, definition.name])))
const productAttributes = computed(() => (product.value?.attributes ?? []).map(attribute => ({
  label: definitionNames.value.get(attribute.code) ?? attribute.code.replaceAll('_', ' '),
  value: formatAttribute(attribute.value),
})))

watch(product, () => {
  selection.value = {}
  quantity.value = 1
  selectedImage.value = 0
  isImagePreviewOpen.value = false
  isAdded.value = false
  addError.value = ''
  if (feedbackTimer) clearTimeout(feedbackTimer)
}, { immediate: true })
watch(selectedVariant, () => { quantity.value = 1 })
watch(maximumQuantity, max => { quantity.value = Math.min(quantity.value, Math.max(1, max)) })
watch(() => session.isAuthenticated.value ? session.userId.value : null, customerId => {
  if (import.meta.client && customerId) void customerCart.refresh().catch(() => {})
}, { immediate: true })

function selectionWithout(code: string): Record<string, string> {
  return Object.fromEntries(Object.entries(selection.value).filter(([selectedCode]) => selectedCode !== code))
}

function getOptionAvailability(code: string, value: string) {
  const state = variantState.value.availability.get(code)?.get(value) ?? { available: false, soldOut: false }
  return {
    ...state,
    title: t(state.available ? 'productDetail.available' : state.soldOut ? 'productDetail.soldOutSelection' : 'productDetail.unavailableSelection'),
  }
}

const colorSwatches: Record<string, string> = {
  black: '#1f1d1d',
  blue: '#4c78a8',
  ocean_blue: '#2f6174',
  navy: '#263b63',
  pink: '#d894a6',
  red: '#a84b55',
  seafoam: '#8eb8ae',
  white: '#f8f5f0',
}

function colorSwatch(value: string): string {
  const normalized = (optionText(value) ?? '').trim().toLowerCase().replaceAll(' ', '_')
  return /^#(?:[\da-f]{3}|[\da-f]{6}|[\da-f]{8})$/i.test(normalized) ? normalized : colorSwatches[normalized] ?? '#d8d0cd'
}

function selectOption(code: string, value: string) {
  if (!getOptionAvailability(code, value).available) return
  selection.value = selection.value[code] === value
    ? selectionWithout(code)
    : { ...selectionWithout(code), [code]: value }
  isAdded.value = false
  addError.value = ''
}

function clearOption(code: string) {
  if (!selection.value[code]) return
  selection.value = selectionWithout(code)
  isAdded.value = false
  addError.value = ''
}

function clearAllSelections() {
  if (!hasSelection.value) return
  selection.value = {}
  quantity.value = 1
  isAdded.value = false
  addError.value = ''
}

function changeQuantity(delta: number) {
  quantity.value = Math.min(Math.max(maximumQuantity.value, 1), Math.max(1, quantity.value + delta))
}

async function addToCart() {
  const currentProduct = product.value
  const variant = selectedVariant.value
  const count = quantity.value
  if (!currentProduct || !variant || !canAddToCart.value) return
  isAdding.value = true
  addError.value = ''
  try {
    const userId = await session.requireSignIn(route.fullPath)
    if (!userId) return
    const context = customerCart.captureContext()
    await customerCart.refresh(true)
    if (!customerCart.isCurrent(context) || selectedVariant.value?.id !== variant.id || product.value?.id !== currentProduct.id) return
    if (count > maximumQuantity.value) {
      addError.value = t('productDetail.cartQuantityChanged')
      return
    }
    await customerCart.addItem(variant.id, count)
    isAdded.value = true
    toast.add({
      title: t('productDetail.addedTitle'),
      description: t('productDetail.addedCopy', { count, name: currentProduct.name }),
      color: 'success',
    })
    if (feedbackTimer) clearTimeout(feedbackTimer)
    feedbackTimer = setTimeout(() => { isAdded.value = false }, 2400)
  } catch (requestError: unknown) {
    addError.value = customerRequestMessage(requestError, t('productDetail.addFailed'))
    toast.add({ title: t('productDetail.cartNotUpdated'), description: addError.value, color: 'error' })
  } finally {
    isAdding.value = false
  }
}

function formatAttribute(value: string): string {
  if (value === 'true') return t('productDetail.yes')
  if (value === 'false') return t('productDetail.no')
  return value
}

function formatOption(token: string): string {
  const value = optionText(token)
  return value === null ? t('productDetail.none') : formatAttribute(value)
}

function formatReviewDate(value: string | null) {
  if (!value) return ''
  const date = new Date(value)
  return Number.isNaN(date.getTime()) ? value : date.toLocaleDateString(undefined, { year: 'numeric', month: 'short', day: 'numeric' })
}

function handlePreviewKeydown(event: KeyboardEvent) {
  if (event.key === 'Escape') isImagePreviewOpen.value = false
}

onMounted(() => document.addEventListener('keydown', handlePreviewKeydown))
onBeforeUnmount(() => {
  if (feedbackTimer) clearTimeout(feedbackTimer)
  document.removeEventListener('keydown', handlePreviewKeydown)
})

function openRelated(id: number) {
  return router.push(`/product/${id}`)
}

useHead(() => ({
  title: product.value ? `${product.value.name} — Aysia Other` : 'Product unavailable',
  meta: [{ name: 'description', content: product.value?.description || 'A live catalog product page.' }],
}))
</script>

<template>
  <main class="other-product">
    <StoreHeader />

    <section v-if="status === 'pending' || status === 'idle'" class="product-state" aria-busy="true" aria-live="polite" role="status">
      <UIcon name="i-lucide-loader-circle" class="is-spinning" />
      <p>Loading product</p>
    </section>
    <section v-else-if="error || !product" class="product-state" role="alert" aria-live="assertive">
      <UIcon name="i-lucide-package-x" />
      <h1>Product unavailable</h1>
      <p>The catalog returned no active product for this identifier.</p>
      <button class="state-button" type="button" @click="refresh()">Retry</button>
    </section>

    <template v-else>
      <nav class="product-breadcrumb" aria-label="Product breadcrumb">
        <NuxtLink to="/collections/shop">Shop</NuxtLink>
        <UIcon name="i-lucide-chevron-right" />
        <span>{{ product.name }}</span>
      </nav>

      <section class="product-detail">
        <div class="product-gallery">
          <div class="thumbnails">
            <button
              v-for="(image, index) in images"
              :key="`${image.url}-${index}`"
              type="button"
              :class="{ active: selectedImage === index }"
              :aria-label="`View image ${index + 1}`"
              @click="selectedImage = index"
            >
              <img :src="image.url" :alt="image.alt_text || ''">
            </button>
          </div>
          <div class="main-media">
            <button type="button" aria-label="Open image preview" @click="isImagePreviewOpen = true">
              <img :src="mainImage?.url" :alt="mainImage?.alt_text || product.name">
              <span><UIcon name="i-lucide-zoom-in" /></span>
            </button>
            <span v-if="product.badge" class="media-badge" :class="{ sale: product.is_sale }">
              {{ product.is_sale ? t('productCard.sale') : product.is_new ? t('productCard.new') : product.badge }}
            </span>
          </div>
        </div>

        <div class="purchase-panel">
          <p class="store-eyebrow">{{ catalogProductTypeName(product.product_type) }}</p>
          <div class="title-row">
            <h1>{{ product.name }}</h1>
            <span v-if="product.score > 0"><UIcon name="i-lucide-star" /> {{ product.score.toFixed(1) }}</span>
          </div>
          <p class="price">{{ displayedPrice }} <small>USD</small></p>
          <p v-if="product.fit_sense" class="fit">{{ product.fit_sense }}</p>
          <p v-if="definitionsError" class="stock-line" role="status">{{ t('productDetail.definitionsFallback') }}</p>

          <div class="options">
            <div class="options-heading">
              <span>Choose options</span>
              <button v-if="hasSelection" type="button" @click="clearAllSelections">Clear all</button>
            </div>
            <fieldset v-for="dimension in dimensions" :key="dimension.code">
              <legend>
                <span>{{ dimension.label }}</span>
                <strong>
                  {{ selection[dimension.code] ? formatOption(selection[dimension.code] ?? MISSING_OPTION) : '—' }}
                  <button
                    v-if="selection[dimension.code]"
                    type="button"
                    :aria-label="`Clear ${dimension.label}`"
                    @click="clearOption(dimension.code)"
                  >
                    <UIcon name="i-lucide-x" />
                  </button>
                </strong>
              </legend>
              <div class="option-grid">
                <button
                  v-for="value in dimension.values"
                  :key="value"
                  type="button"
                  :class="{ active: selection[dimension.code] === value, color: dimension.kind === 'color' }"
                  :aria-pressed="selection[dimension.code] === value"
                  :aria-label="`${dimension.label}: ${formatOption(value)}. ${getOptionAvailability(dimension.code, value).title}`"
                  :title="getOptionAvailability(dimension.code, value).title"
                  :disabled="!getOptionAvailability(dimension.code, value).available"
                  @click="selectOption(dimension.code, value)"
                >
                  <span
                    v-if="dimension.kind === 'color' && value !== MISSING_OPTION"
                    class="swatch"
                    :style="{ backgroundColor: colorSwatch(value) }"
                  />
                  {{ formatOption(value) }}
                </button>
              </div>
            </fieldset>
          </div>

          <div class="cart-row">
            <div class="quantity">
              <button type="button" :aria-label="t('productDetail.decrease')" :disabled="quantity <= 1" @click="changeQuantity(-1)"><UIcon name="i-lucide-minus" /></button>
              <span>{{ quantity }}</span>
              <button type="button" :aria-label="t('productDetail.increase')" :disabled="!selectedVariant || quantity >= maximumQuantity" @click="changeQuantity(1)"><UIcon name="i-lucide-plus" /></button>
            </div>
            <button class="add-button" type="button" :disabled="!canAddToCart" @click="addToCart">
              <UIcon v-if="isAdding" name="i-lucide-loader-circle" class="is-spinning" />
              <UIcon v-else-if="isAdded" name="i-lucide-check" />
              <UIcon v-else name="i-lucide-shopping-cart" />
              {{ t(addButtonLabel) }}
            </button>
          </div>
          <p v-if="selectedVariant && availableStock > 0" class="stock-line">{{ t('productDetail.stock', { count: availableStock, sku: selectedVariant.sku }) }}</p>
          <p v-if="addError" class="product-error" role="alert"><UIcon name="i-lucide-circle-alert" /> {{ addError }}</p>
        </div>
      </section>

      <section class="story">
        <div class="story-grid">
          <div class="story-main">
            <p class="store-eyebrow">Details</p>
            <h2>{{ product.name }}</h2>
            <p>{{ product.description }}</p>
            <ul v-if="product.highlight.length"><li v-for="highlight in product.highlight" :key="highlight">{{ highlight }}</li></ul>
          </div>
          <dl class="attributes">
            <template v-for="attribute in productAttributes" :key="attribute.label">
              <dt>{{ attribute.label }}</dt><dd>{{ attribute.value }}</dd>
            </template>
            <template v-for="material in product.materials ?? []" :key="material.name">
              <dt>{{ material.name }}</dt><dd>{{ material.percentage }}%</dd>
            </template>
          </dl>
          <div class="care">
            <div v-if="product.design_and_extras.length">
              <h3>Design & extras</h3><ul><li v-for="item in product.design_and_extras" :key="item">{{ item }}</li></ul>
            </div>
            <div v-if="product.care_instructions.length">
              <h3>Care</h3><ul><li v-for="item in product.care_instructions" :key="item">{{ item }}</li></ul>
            </div>
          </div>
        </div>
      </section>

      <section v-if="reviewProductId !== undefined" class="review-section" :aria-busy="reviewsStatus === 'pending'">
        <div class="review-heading">
          <div>
            <p class="store-eyebrow">Customer reviews</p>
            <h2 v-if="product.score > 0">{{ product.score.toFixed(1) }} / 5</h2>
            <h2 v-else>Reviews</h2>
          </div>
          <button v-if="reviewsStatus === 'success'" type="button" @click="refreshReviews()">Refresh</button>
        </div>
        <div v-if="reviewsStatus === 'pending' || reviewsStatus === 'idle'" class="review-grid" aria-live="polite">
          <article v-for="index in 3" :key="index" class="review-skeleton" aria-hidden="true"><strong /><span /><small /></article>
        </div>
        <div v-else-if="reviewsStatus === 'error'" class="review-state" role="alert">
          <UIcon name="i-lucide-cloud-alert" />
          <p>Reviews could not be loaded.</p>
          <button class="state-button" type="button" @click="refreshReviews()">Retry</button>
        </div>
        <div v-else-if="reviews.length" class="review-grid">
          <article v-for="review in reviews" :key="review.id" class="review-card">
            <div class="review-rating" :aria-label="`${review.rating} out of 5 stars`">
              <UIcon v-for="index in 5" :key="index" :name="index <= review.rating ? 'i-lucide-star' : 'i-lucide-star-off'" />
            </div>
            <strong v-if="review.title">{{ review.title }}</strong>
            <p>{{ review.content }}</p>
            <footer>
              <span>{{ formatReviewDate(review.created_at) }}</span>
              <span v-if="review.verified_purchase">Verified purchase</span>
            </footer>
            <blockquote v-if="review.merchant_reply">
              <strong>Merchant reply</strong>
              <p>{{ review.merchant_reply }}</p>
            </blockquote>
          </article>
        </div>
        <div v-else class="review-state">
          <UIcon name="i-lucide-message-square-off" />
          <p>No published reviews are available for this product.</p>
        </div>
        <nav v-if="reviewPageCount > 1" class="review-pagination" aria-label="Review pages">
          <button class="state-button" type="button" :disabled="reviewPage === 1" @click="changeReviewPage(reviewPage - 1)">Previous</button>
          <span aria-live="polite">Page {{ reviewPage }} of {{ reviewPageCount }}</span>
          <button class="state-button" type="button" :disabled="reviewPage === reviewPageCount" @click="changeReviewPage(reviewPage + 1)">Next</button>
        </nav>
      </section>

      <section v-if="relatedProducts.length" class="related">
        <div class="related-heading">
          <div><p class="store-eyebrow">Related</p><h2>From the same type</h2></div>
          <NuxtLink to="/collections/shop">Shop all <UIcon name="i-lucide-arrow-up-right" /></NuxtLink>
        </div>
        <div class="related-grid">
          <ProductCard v-for="item in relatedProducts" :key="item.id" :product="item" />
          <button class="related-open" type="button" :aria-label="`Open product ${relatedProducts[0]?.name ?? ''}`" @click="openRelated(relatedProducts[0]!.id)">
            View related <UIcon name="i-lucide-arrow-right" />
          </button>
        </div>
      </section>

      <Teleport to="body">
        <div v-if="isImagePreviewOpen" class="image-preview" role="dialog" aria-modal="true" aria-label="Product image preview" @click.self="isImagePreviewOpen = false">
          <div class="preview-panel">
            <button type="button" aria-label="Close image preview" @click="isImagePreviewOpen = false"><UIcon name="i-lucide-x" /></button>
            <img :src="mainImage?.url" :alt="mainImage?.alt_text || product.name">
          </div>
        </div>
      </Teleport>
    </template>

    <StoreFooter />
  </main>
</template>

<style scoped>
.other-product {
  color: var(--store-ink);
  background: var(--store-paper);
}

.product-state {
  min-height: 560px;
  display: grid;
  place-items: center;
  align-content: center;
  gap: 13px;
  text-align: center;
}

.product-state .iconify {
  width: 38px;
  height: 38px;
  color: var(--store-wine);
}

.product-state h1,
.product-state p {
  margin: 0;
}

.state-button {
  min-height: 42px;
  display: inline-flex;
  align-items: center;
  padding: 0 16px;
  border: 1px solid var(--store-ink);
  color: var(--store-ink);
  background: transparent;
  font-family: 'DM Mono', monospace;
  font-size: 9px;
  text-transform: uppercase;
  cursor: pointer;
}

.product-breadcrumb {
  min-height: 60px;
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 0 clamp(20px, 4vw, 64px);
  color: var(--store-muted);
  font-size: 10px;
}

.product-breadcrumb a {
  color: inherit;
  text-decoration: none;
}

.product-breadcrumb span {
  overflow: hidden;
  color: var(--store-ink);
  text-overflow: ellipsis;
  white-space: nowrap;
}

.product-detail {
  display: grid;
  grid-template-columns: minmax(0, 1.22fr) minmax(350px, .78fr);
  gap: clamp(32px, 5vw, 82px);
  padding: 0 clamp(20px, 4vw, 64px) 92px;
}

.product-gallery {
  display: grid;
  grid-template-columns: 76px minmax(0, 1fr);
  align-items: start;
  gap: 11px;
}

.thumbnails {
  display: flex;
  flex-direction: column;
  gap: 9px;
  overflow-y: auto;
}

.thumbnails button {
  aspect-ratio: .78;
  overflow: hidden;
  padding: 0;
  border: 1px solid transparent;
  background: var(--store-linen);
  cursor: pointer;
}

.thumbnails button.active {
  border-color: var(--store-wine);
}

.thumbnails img,
.main-media img,
.preview-panel img {
  width: 100%;
  height: 100%;
  display: block;
  object-fit: cover;
}

.main-media {
  position: relative;
  min-height: min(68vh, 640px);
  overflow: hidden;
  background: var(--store-linen);
}

.main-media > button {
  width: 100%;
  height: 100%;
  padding: 0;
  border: 0;
  background: transparent;
  cursor: zoom-in;
}

.main-media > button span {
  position: absolute;
  right: 14px;
  bottom: 14px;
  width: 38px;
  height: 38px;
  display: grid;
  place-items: center;
  color: #fff;
  background: rgba(24, 12, 17, .68);
}

.media-badge {
  position: absolute;
  top: 16px;
  left: 16px;
  padding: 7px 9px;
  color: #fff;
  background: rgba(24, 12, 17, .72);
  font-family: 'DM Mono', monospace;
  font-size: 8px;
  letter-spacing: .08em;
  text-transform: uppercase;
}

.media-badge.sale {
  background: var(--store-wine);
}

.purchase-panel {
  align-self: start;
  padding-top: 18px;
}

.title-row {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 18px;
}

.title-row h1 {
  max-width: 500px;
  margin: 7px 0 0;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(36px, 3.7vw, 56px);
  font-weight: 500;
  letter-spacing: -.035em;
  line-height: .97;
}

.title-row span {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  color: var(--store-wine-dark);
  font-family: 'DM Mono', monospace;
  font-size: 11px;
}

.title-row .iconify {
  width: 14px;
  height: 14px;
}

.price {
  margin: 23px 0 0;
  font-size: 21px;
}

.price small {
  color: var(--store-muted);
  font-family: 'DM Mono', monospace;
  font-size: 10px;
}

.fit {
  max-width: 430px;
  margin: 18px 0 0;
  color: var(--store-muted);
  font-size: 13px;
  line-height: 1.6;
}

.options {
  margin-top: 38px;
  padding-top: 24px;
  border-top: 1px solid var(--store-line);
}

.options-heading {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-family: 'DM Mono', monospace;
  font-size: 9px;
  letter-spacing: .07em;
  text-transform: uppercase;
}

.options-heading > button {
  padding: 0;
  border: 0;
  border-bottom: 1px solid currentColor;
  color: var(--store-wine-dark);
  background: transparent;
  font: inherit;
  cursor: pointer;
}

.options fieldset {
  margin: 24px 0 0;
  padding: 0;
  border: 0;
}

.options legend {
  display: flex;
  align-items: center;
  justify-content: space-between;
  width: 100%;
  padding: 0 0 11px;
  color: var(--store-muted);
  font-family: 'DM Mono', monospace;
  font-size: 9px;
  text-transform: uppercase;
}

.options legend strong {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  color: var(--store-ink);
}

.options legend strong > button {
  display: grid;
  place-items: center;
  padding: 0;
  border: 0;
  color: var(--store-wine);
  background: transparent;
  cursor: pointer;
}

.option-grid {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}

.option-grid button {
  min-height: 40px;
  display: inline-flex;
  align-items: center;
  gap: 8px;
  padding: 0 12px;
  border: 1px solid rgba(36, 29, 33, .18);
  color: var(--store-ink);
  background: rgba(255, 255, 255, .7);
  cursor: pointer;
}

.option-grid button.active {
  border-color: var(--store-ink);
  background: #fff;
}

.option-grid button:disabled {
  color: rgba(36, 29, 33, .32);
  cursor: not-allowed;
  text-decoration: line-through;
}

.swatch {
  width: 15px;
  height: 15px;
  border: 1px solid rgba(0, 0, 0, .12);
}

.cart-row {
  display: flex;
  align-items: stretch;
  gap: 12px;
  margin-top: 30px;
}

.quantity {
  display: grid;
  grid-template-columns: 42px 44px 42px;
  border: 1px solid rgba(36, 29, 33, .18);
}

.quantity button {
  padding: 0;
  border: 0;
  background: transparent;
  cursor: pointer;
}

.quantity > span {
  display: grid;
  place-items: center;
  border-right: 1px solid rgba(36, 29, 33, .12);
  border-left: 1px solid rgba(36, 29, 33, .12);
  font-size: 12px;
}

.add-button {
  flex: 1;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 9px;
  min-height: 56px;
  border: 0;
  color: #fff;
  background: var(--store-ink);
  font-family: 'DM Mono', monospace;
  font-size: 10px;
  text-transform: uppercase;
  cursor: pointer;
}

.add-button:disabled {
  opacity: .42;
  cursor: not-allowed;
}

.stock-line {
  margin: 14px 0 0;
  color: var(--store-muted);
  font-size: 11px;
}

.product-error {
  display: flex;
  align-items: center;
  gap: 8px;
  margin: 16px 0 0;
  color: var(--store-wine-dark);
  font-size: 12px;
}

.story {
  padding: 0 clamp(20px, 4vw, 64px) 92px;
}

.story-grid {
  display: grid;
  grid-template-columns: minmax(0, 1.1fr) minmax(0, .9fr);
  gap: clamp(32px, 5vw, 80px);
  padding-top: clamp(58px, 7vw, 86px);
  border-top: 1px solid var(--store-line);
}

.story-main h2 {
  margin: 9px 0 0;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(35px, 4vw, 54px);
  font-weight: 500;
  letter-spacing: -.035em;
  line-height: .96;
}

.story-main > p {
  margin: 22px 0 0;
  color: #564951;
  font-size: 14px;
  line-height: 1.7;
}

.story-main ul {
  margin: 24px 0 0;
  padding: 0;
  list-style: none;
}

.story-main li {
  padding: 13px 0;
  border-bottom: 1px solid rgba(36, 29, 33, .09);
  color: #564951;
  font-size: 13px;
}

.attributes {
  margin: 0;
}

.attributes dt {
  padding: 14px 0 0;
  color: var(--store-muted);
  font-family: 'DM Mono', monospace;
  font-size: 9px;
  text-transform: uppercase;
}

.attributes dd {
  margin: 5px 0 0;
  padding-bottom: 14px;
  border-bottom: 1px solid rgba(36, 29, 33, .09);
  font-size: 13px;
}

.care {
  grid-column: 1 / -1;
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 28px;
}

.care h3 {
  margin: 0 0 13px;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: 21px;
  font-weight: 500;
}

.care ul {
  margin: 0;
  padding-left: 18px;
  color: #564951;
  font-size: 13px;
  line-height: 1.7;
}

.review-section {
  padding: 0 clamp(20px, 4vw, 64px) 88px;
}

.review-pagination {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: center;
  gap: 12px;
  margin-top: 20px;
}

.review-pagination button:disabled {
  cursor: default;
  opacity: .5;
}

.review-heading {
  display: flex;
  align-items: end;
  justify-content: space-between;
  gap: 24px;
  padding-bottom: 20px;
  border-bottom: 1px solid var(--store-line);
}

.review-heading h2 {
  margin: 8px 0 0;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(32px, 4vw, 52px);
  font-weight: 500;
  letter-spacing: -.035em;
  line-height: .96;
}

.review-heading button {
  padding: 0;
  border: 0;
  border-bottom: 1px solid currentColor;
  color: var(--store-muted);
  background: transparent;
  font-family: 'DM Mono', monospace;
  font-size: 9px;
  text-transform: uppercase;
  cursor: pointer;
}

.review-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 18px;
  margin-top: 34px;
}

.review-card {
  padding: 22px;
  border: 1px solid rgba(36, 29, 33, .1);
  background: rgba(255, 255, 255, .58);
}

.review-rating {
  display: flex;
  gap: 3px;
}

.review-rating .iconify {
  width: 13px;
  height: 13px;
  color: var(--store-wine);
}

.review-card strong {
  display: block;
  margin-top: 13px;
  font-size: 13px;
}

.review-card p {
  margin: 9px 0 0;
  color: #564951;
  font-size: 12px;
  line-height: 1.65;
}

.review-card footer {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px 12px;
  margin-top: 15px;
  color: var(--store-muted);
  font-family: 'DM Mono', monospace;
  font-size: 8px;
  text-transform: uppercase;
}

.review-card blockquote {
  margin: 15px 0 0;
  padding: 14px;
  border-left: 2px solid var(--store-wine);
  background: rgba(124, 21, 43, .05);
}

.review-card blockquote p {
  margin: 5px 0 0;
}

.review-skeleton strong,
.review-skeleton span,
.review-skeleton small {
  display: block;
  background: rgba(223, 207, 210, .6);
  animation: product-pulse 1.1s ease-in-out infinite alternate;
}

.review-skeleton strong {
  width: 55%;
  height: 13px;
}

.review-skeleton span {
  height: 82px;
  margin-top: 16px;
}

.review-skeleton small {
  width: 45%;
  height: 10px;
  margin-top: 12px;
}

.review-state {
  min-height: 160px;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 10px;
  margin-top: 34px;
  padding: 28px;
  border-top: 1px solid var(--store-line);
  border-bottom: 1px solid var(--store-line);
  color: var(--store-muted);
  text-align: center;
}

.review-state .iconify {
  width: 24px;
  height: 24px;
  color: var(--store-wine);
}

.review-state p {
  max-width: 430px;
  margin: 0;
}

.related {
  padding: 0 clamp(20px, 4vw, 64px) 104px;
}

.related-heading {
  display: flex;
  align-items: end;
  justify-content: space-between;
  gap: 24px;
  padding-bottom: 18px;
  border-bottom: 1px solid var(--store-line);
}

.related-heading h2 {
  margin: 8px 0 0;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(30px, 3.5vw, 46px);
  font-weight: 500;
  letter-spacing: -.03em;
}

.related-heading a {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  padding-bottom: 3px;
  border-bottom: 1px solid currentColor;
  color: inherit;
  font-family: 'DM Mono', monospace;
  font-size: 9px;
  text-decoration: none;
  text-transform: uppercase;
}

.related-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 24px 18px;
  margin-top: 38px;
}

.related-open {
  align-self: center;
  justify-self: center;
  min-height: 44px;
  padding: 0 16px;
  border: 1px solid var(--store-ink);
  color: var(--store-ink);
  background: transparent;
  font-family: 'DM Mono', monospace;
  font-size: 9px;
  text-transform: uppercase;
  cursor: pointer;
}

.image-preview {
  position: fixed;
  inset: 0;
  z-index: 999;
  display: grid;
  place-items: center;
  padding: 24px;
  background: rgba(20, 11, 15, .82);
}

.preview-panel {
  position: relative;
  width: min(100%, 860px);
  max-height: 88vh;
  overflow: hidden;
}

.preview-panel button {
  position: absolute;
  top: 12px;
  right: 12px;
  z-index: 1;
  width: 40px;
  height: 40px;
  display: grid;
  place-items: center;
  border: 0;
  color: #fff;
  background: rgba(20, 11, 15, .7);
  cursor: pointer;
}

.is-spinning {
  animation: spin 1s linear infinite;
}

.thumbnails button:focus-visible,
.main-media > button:focus-visible,
.options-heading > button:focus-visible,
.options legend strong > button:focus-visible,
.option-grid button:focus-visible,
.quantity button:focus-visible,
.add-button:focus-visible,
.state-button:focus-visible,
.review-heading button:focus-visible,
.related-heading a:focus-visible,
.related-open:focus-visible,
.preview-panel button:focus-visible {
  outline: 2px solid var(--store-wine);
  outline-offset: 3px;
}

@keyframes product-pulse {
  from { opacity: .5; }
  to { opacity: 1; }
}

@keyframes spin {
  to { transform: rotate(360deg); }
}

@media (max-width: 900px) {
  .product-detail {
    grid-template-columns: 1fr;
  }

  .product-gallery {
    grid-template-columns: 54px minmax(0, 1fr);
  }

  .main-media {
    min-height: 430px;
  }

  .story-grid {
    grid-template-columns: 1fr;
  }

  .care {
    grid-template-columns: 1fr;
  }

  .review-grid {
    grid-template-columns: 1fr;
  }

  .related-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }

  .related-open {
    grid-column: 1 / -1;
  }
}

@media (max-width: 520px) {
  .cart-row {
    flex-direction: column;
  }

  .quantity {
    justify-content: center;
  }

  .related-grid {
    grid-template-columns: 1fr;
  }
}
</style>
