<script setup lang="ts">
import { computed } from 'vue'
import { catalogPageNumber, catalogSort, catalogSortName } from '~/utils/catalog-query'

const route = useRoute()
const router = useRouter()
const catalogApi = useCatalogApi()
const { catalogCategoryName, catalogProductTypeName, t } = useStorefrontI18n()
const activeSlug = computed(() => String(route.params.slug || 'shop'))
const isShopCollection = computed(() => activeSlug.value === 'shop')
const page = computed(() => catalogPageNumber(route.query.page))
const productType = computed(() => typeof route.query.product_type === 'string' ? route.query.product_type : 'ALL')
const sortBy = computed({
  get: () => catalogSortName(route.query.sort),
  set: value => { void updateFilters({ sort: value }) },
})
const { data: categories, status: categoryStatus, error: categoryError, refresh: refreshCategories } = await useCatalogCategories()
const { data: productTypes } = useAsyncData(
  'catalog-product-types',
  () => catalogApi.listProductTypes().catch(() => []),
  { default: () => [], lazy: true },
)
const activeCategory = computed(() => categories.value.find(category => category.code === activeSlug.value) ?? null)
const collectionNotFound = computed(() => categoryStatus.value === 'success' && !isShopCollection.value && !activeCategory.value)
const requestQuery = computed(() => ({
  page: page.value, size: 24,
  category_id: isShopCollection.value ? undefined : activeCategory.value?.id,
  product_type: productType.value === 'ALL' ? undefined : productType.value,
  ...catalogSort(sortBy.value),
}))
const { data: productPage, status: productStatus, error: productError, refresh: refreshProducts } = await useAsyncData(
  () => `collection-${activeSlug.value}-${JSON.stringify(requestQuery.value)}`,
  () => {
    if (!isShopCollection.value && !activeCategory.value) {
      return Promise.resolve({ list: [], pagination: { page: page.value, size: 24, total_items: 0, total_pages: 0 } })
    }
    return catalogApi.listProducts(requestQuery.value)
  },
  { lazy: true },
)
const catalogRequestStatus = computed(() => {
  // 商品数据已就绪时直接视为加载完成，避免因共享的 categoryStatus 在客户端
  // 保持非 success 而导致分类集合页永久停留在骨架态（商品已在 payload 中）。
  if (productPage.value?.list) return productStatus.value === 'pending' ? 'success' : productStatus.value
  return !isShopCollection.value && categoryStatus.value === 'pending' ? 'pending' : productStatus.value
})
const catalogRequestError = computed(() => productError.value || (!isShopCollection.value && categoryError.value))
const visibleProducts = computed(() => productPage.value?.list ?? [])
const pagination = computed(() => productPage.value?.pagination)
const activeCollection = computed(() => {
  const category = activeCategory.value
  const image = visibleProducts.value.find(product => product.images[0])?.images[0] ?? '/lingerie/hero-corset.jpg'
  if (isShopCollection.value) return {
    label: t('catalogPage.collection.allProducts'),
    eyebrow: t('catalogPage.collection.eyebrow'),
    title: t('catalogPage.collection.shopTitle'),
    subtitle: t('catalogPage.collection.shopSubtitle'),
    description: t('catalogPage.collection.shopDescription'), image,
  }
  return {
    label: category ? catalogCategoryName(category.code, category.name) : t('catalogPage.collection.fallbackLabel'),
    eyebrow: t('catalogPage.collection.eyebrow'),
    title: category ? catalogCategoryName(category.code, category.name) : t('catalogPage.collection.notFoundTitle'),
    subtitle: category ? t('catalogPage.collection.categorySubtitle', { name: catalogCategoryName(category.code, category.name) }) : '',
    description: category ? t('catalogPage.collection.categoryDescription', { name: catalogCategoryName(category.code, category.name) }) : '', image,
  }
})
const availableTypes = computed(() => [...new Set([
  ...productTypes.value.map(type => type.code),
  ...visibleProducts.value.map(product => product.product_type),
  ...(productType.value === 'ALL' ? [] : [productType.value]),
])].sort())

function selectProductType(type: string) {
  void updateFilters({ product_type: type === 'ALL' ? undefined : type })
}

function updateFilters(values: Record<string, string | undefined>) {
  // 必须显式带上当前动态路由 path，否则在 /collections/[slug] 上
  // router.replace({ query }) 不会真正导航（URL/筛选不更新）。
  return router.replace({ path: route.path, query: { ...route.query, ...values, page: undefined } })
}

function changePage(next: number) {
  return router.replace({ path: route.path, query: { ...route.query, page: String(next) } })
}

async function refreshCatalog() {
  if (categoryError.value) await refreshCategories()
  await refreshProducts()
}

useHead(() => ({
  title: `${activeCollection.value.label} | Pelissa`,
  meta: [{ name: 'description', content: activeCollection.value.description }],
}))
</script>

<template>
  <main class="store-page">
    <StoreHeader />

    <section v-if="collectionNotFound" class="collection-empty collection-missing" role="alert">
      <UIcon class="collection-empty-icon" name="i-lucide-folder-x" />
      <h1>{{ t('catalogPage.collection.missingTitle') }}</h1>
      <p>{{ t('catalogPage.collection.missingCopy') }}</p>
      <NuxtLink class="store-button" to="/collections/shop">{{ t('catalogPage.collection.viewAll') }}</NuxtLink>
    </section>

    <template v-else>
      <section class="collection-hero">
        <div class="collection-hero-copy">
          <div>
            <div class="collection-hero-kicker">
              <p class="store-eyebrow">{{ activeCollection.eyebrow }}</p>
              <span v-if="!catalogRequestError">{{ catalogRequestStatus === 'pending' ? t('catalogPage.collection.curating') : t('catalogPage.collection.pieces', pagination?.total_items ?? 0) }}</span>
            </div>
            <h1>{{ activeCollection.title }}</h1>
            <p class="collection-hero-subtitle">{{ activeCollection.subtitle }}</p>
            <p class="collection-hero-description">{{ activeCollection.description }}</p>
            <div class="collection-hero-actions">
              <a href="#collection-products" class="collection-scroll-link collection-scroll-link-primary">
                {{ t('catalogPage.collection.explore') }} <UIcon class="collection-scroll-icon" name="i-lucide-arrow-down" />
              </a>
              <NuxtLink v-if="!isShopCollection" to="/collections/shop" class="collection-scroll-link">
                {{ t('catalogPage.collection.shopAll') }} <UIcon class="collection-scroll-icon" name="i-lucide-arrow-up-right" />
              </NuxtLink>
            </div>
          </div>
        </div>
        <div class="collection-hero-image-wrap">
          <div class="collection-hero-image">
            <img :src="activeCollection.image" :alt="activeCollection.label">
            <div class="collection-hero-image-caption">
              <span>{{ activeCollection.label }}</span>
              <small>{{ t('catalogPage.collection.editorialSelection') }}</small>
            </div>
          </div>
        </div>
      </section>

      <section id="collection-products" class="collection-products store-container">
        <div class="collection-heading">
          <div class="collection-heading-title">
            <p class="store-eyebrow">{{ t('catalogPage.collection.curatedEyebrow') }}</p>
            <div>
              <h2>{{ activeCollection.label }}</h2>
              <span v-if="!catalogRequestError">{{ catalogRequestStatus === 'pending' ? t('catalogPage.collection.loadingProducts') : t('catalogPage.collection.pieces', pagination?.total_items ?? 0) }}</span>
            </div>
          </div>
          <p>{{ t('catalogPage.collection.curatedCopy') }}</p>
        </div>

        <div class="collection-toolbar">
          <div class="collection-type-filter" :aria-label="t('catalogPage.collection.filterLabel')">
            <button
              type="button"
              :class="{ active: productType === 'ALL' }"
              :aria-pressed="productType === 'ALL'"
              @click="selectProductType('ALL')"
            >
              {{ t('catalogPage.productTypes.all') }}
            </button>
            <button
              v-for="type in availableTypes"
              :key="type"
              type="button"
              :class="{ active: productType === type }"
              :aria-pressed="productType === type"
              @click="selectProductType(type)"
            >
              {{ catalogProductTypeName(type) }}
            </button>
          </div>

          <label class="collection-sort">
            <span>{{ t('catalogPage.sort.sortBy') }}</span>
            <select v-model="sortBy">
              <option value="newest">{{ t('catalogPage.sort.newest') }}</option>
              <option value="best-selling">{{ t('catalogPage.sort.bestSelling') }}</option>
              <option value="price-low">{{ t('catalogPage.sort.priceLow') }}</option>
              <option value="price-high">{{ t('catalogPage.sort.priceHigh') }}</option>
            </select>
            <UIcon class="collection-sort-icon" name="i-lucide-chevron-down" />
          </label>
        </div>

        <div
          v-if="catalogRequestStatus === 'pending' || catalogRequestStatus === 'idle'"
          class="collection-product-grid"
          :aria-label="t('catalogPage.collection.loadingProducts')"
          aria-busy="true"
        >
          <article v-for="index in 4" :key="index" class="collection-product-skeleton" aria-hidden="true">
            <div class="collection-product-skeleton-media" />
            <span />
            <small />
          </article>
        </div>

        <div v-else-if="catalogRequestError" class="collection-empty" role="alert">
          <UIcon class="collection-empty-icon" name="i-lucide-cloud-alert" />
          <h3>{{ t('catalogPage.collection.loadFailedTitle') }}</h3>
          <p>{{ t('catalogPage.collection.loadFailedCopy') }}</p>
          <button class="store-button" type="button" @click="refreshCatalog()">{{ t('common.actions.retry') }}</button>
        </div>

        <div v-else-if="visibleProducts.length" class="collection-product-grid">
          <ProductCard
            v-for="(product, index) in visibleProducts"
            :key="product.id"
            :product="product"
            :eager="index < 4"
          />
        </div>

        <div v-else class="collection-empty">
          <UIcon class="collection-empty-icon" name="i-lucide-search-x" />
          <h3>{{ t('catalogPage.collection.emptyTitle') }}</h3>
          <p>{{ t('catalogPage.collection.emptyCopy') }}</p>
          <button v-if="productType !== 'ALL'" class="store-button" type="button" @click="selectProductType('ALL')">{{ t('catalogPage.collection.clearFilter') }}</button>
        </div>
        <nav v-if="catalogRequestStatus === 'success' && !catalogRequestError && ((pagination?.total_pages ?? 0) > 1 || page > 1)" class="catalog-pagination" :aria-label="t('catalogPage.pagination.label')">
          <button class="store-button" type="button" :disabled="page <= 1" @click="changePage(page - 1)">{{ t('catalogPage.pagination.previous') }}</button>
          <span aria-live="polite">{{ t('catalogPage.pagination.page', { current: page, total: Math.max(1, pagination?.total_pages ?? 1) }) }}</span>
          <button class="store-button" type="button" :disabled="page >= (pagination?.total_pages ?? 1)" @click="changePage(page + 1)">{{ t('catalogPage.pagination.next') }}</button>
        </nav>
      </section>

      <section class="collection-note">
        <div class="collection-note-image">
          <img src="/lingerie/lace-texture.jpg" :alt="t('catalogPage.collection.detailImageAlt')">
        </div>
        <div class="collection-note-copy">
          <p class="store-eyebrow">{{ t('catalogPage.collection.detailEyebrow') }}</p>
          <h2>{{ t('catalogPage.collection.detailTitle') }}</h2>
          <p>{{ t('catalogPage.collection.detailCopy') }}</p>
          <NuxtLink v-if="visibleProducts[0]" :to="`/product/${visibleProducts[0].id}`">{{ t('catalogPage.collection.detailLink') }} <UIcon name="i-lucide-arrow-up-right" /></NuxtLink>
        </div>
      </section>
    </template>

    <StoreFooter />
  </main>
</template>

<style scoped>
.catalog-pagination { display: flex; align-items: center; justify-content: center; flex-wrap: wrap; gap: 18px; margin-top: 40px; }
.catalog-pagination button:disabled { opacity: .4; cursor: not-allowed; }

.collection-hero {
  position: relative;
  min-height: 650px;
  display: grid;
  grid-template-columns: minmax(0, .9fr) minmax(0, 1.1fr);
  overflow: hidden;
  background:
    radial-gradient(circle at 8% 14%, rgba(154, 64, 85, .11), transparent 28%),
    linear-gradient(135deg, #f6efed 0%, var(--store-linen) 58%, #eadbdc 100%);
  isolation: isolate;
}

.collection-hero::before {
  position: absolute;
  z-index: -1;
  width: min(34vw, 480px);
  aspect-ratio: 1;
  left: clamp(-190px, -11vw, -80px);
  bottom: -52%;
  border: 1px solid rgba(154, 64, 85, .14);
  border-radius: 50%;
  box-shadow: 0 0 0 42px rgba(255, 255, 255, .14), 0 0 0 84px rgba(154, 64, 85, .035);
  content: '';
}

.collection-hero-copy {
  position: relative;
  z-index: 2;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 96px clamp(40px, 6vw, 112px);
}

.collection-hero-copy::after {
  position: absolute;
  top: 52px;
  bottom: 52px;
  right: 0;
  width: 1px;
  background: linear-gradient(transparent, rgba(36, 29, 33, .16) 18%, rgba(36, 29, 33, .16) 82%, transparent);
  content: '';
}

.collection-hero-copy > div {
  width: 100%;
  max-width: 530px;
}

.collection-hero-kicker {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 24px;
  margin-bottom: 23px;
}

.collection-hero-kicker .store-eyebrow {
  margin: 0;
}

.collection-hero-kicker > span {
  flex: 0 0 auto;
  padding: 7px 10px;
  border: 1px solid rgba(117, 99, 106, .28);
  border-radius: 999px;
  color: var(--store-muted);
  background: rgba(255, 255, 255, .36);
  font-family: 'DM Mono', monospace;
  font-size: 8px;
  letter-spacing: .075em;
  text-transform: uppercase;
}

.collection-hero h1 {
  max-width: 640px;
  margin: 0;
  white-space: pre-line;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(58px, 6.2vw, 94px);
  font-weight: 500;
  letter-spacing: -.045em;
  line-height: .91;
  text-wrap: balance;
}

.collection-hero-subtitle {
  max-width: 430px;
  margin: 31px 0 0;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(19px, 1.6vw, 23px);
  font-style: italic;
  line-height: 1.35;
}

.collection-hero-description {
  max-width: 430px;
  margin: 15px 0 29px;
  color: var(--store-muted);
  font-size: 13px;
  line-height: 1.75;
}

.collection-hero-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 12px 24px;
}

.collection-scroll-link {
  min-height: 44px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 9px;
  padding: 0 4px;
  border-bottom: 1px solid currentColor;
  color: inherit;
  font-family: 'DM Mono', monospace;
  font-size: 9px;
  font-weight: 500;
  letter-spacing: .07em;
  text-decoration: none;
  text-transform: uppercase;
  transition: color .2s ease, transform .2s ease;
}

.collection-scroll-link:hover {
  color: var(--store-wine);
  transform: translateY(-2px);
}

.collection-scroll-link-primary {
  min-width: 174px;
  padding: 0 18px;
  border: 1px solid var(--store-ink);
  color: #fff;
  background: var(--store-ink);
}

.collection-scroll-link-primary:hover {
  color: #fff;
  background: var(--store-wine-dark);
  border-color: var(--store-wine-dark);
}

.collection-scroll-icon {
  width: 14px;
  height: 14px;
}

.collection-hero-image-wrap {
  min-width: 0;
  display: flex;
  padding: 28px 28px 28px 0;
}

.collection-hero-image {
  position: relative;
  min-height: 594px;
  flex: 1;
  overflow: hidden;
  border-radius: 210px 3px 3px 3px;
  background: #d9ced0;
  box-shadow: 0 24px 70px rgba(70, 43, 54, .18);
}

.collection-hero-image::before,
.collection-hero-image::after {
  position: absolute;
  z-index: 1;
  content: '';
  pointer-events: none;
}

.collection-hero-image::before {
  inset: 13px;
  border: 1px solid rgba(255, 255, 255, .42);
  border-radius: 198px 1px 1px 1px;
}

.collection-hero-image::after {
  inset: 0;
  background: linear-gradient(180deg, rgba(30, 17, 23, .02) 42%, rgba(30, 17, 23, .48));
}

.collection-hero-image img {
  width: 100%;
  height: 100%;
  display: block;
  object-fit: cover;
  transition: transform .8s cubic-bezier(.2, .6, .2, 1);
}

.collection-hero-image:hover img {
  transform: scale(1.025);
}

.collection-hero-image-caption {
  position: absolute;
  z-index: 2;
  right: 36px;
  bottom: 31px;
  left: 36px;
  display: flex;
  align-items: end;
  justify-content: space-between;
  gap: 24px;
  color: #fff;
}

.collection-hero-image-caption span {
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(24px, 2.2vw, 34px);
  line-height: 1;
}

.collection-hero-image-caption small {
  font-family: 'DM Mono', monospace;
  font-size: 8px;
  letter-spacing: .08em;
  text-align: right;
  text-transform: uppercase;
}

.collection-products {
  position: relative;
  padding-top: 112px;
  padding-bottom: 132px;
}

.collection-products::before {
  position: absolute;
  top: 0;
  left: 50%;
  width: min(100vw - 64px, 1440px);
  height: 1px;
  background: linear-gradient(90deg, transparent, var(--store-line) 12%, var(--store-line) 88%, transparent);
  content: '';
  transform: translateX(-50%);
}

.collection-heading {
  display: flex;
  align-items: end;
  justify-content: space-between;
  gap: 56px;
}

.collection-heading-title > .store-eyebrow {
  margin-bottom: 17px;
}

.collection-heading-title > div {
  display: flex;
  align-items: baseline;
  flex-wrap: wrap;
  gap: 12px 16px;
}

.collection-heading h2 {
  margin: 0;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(42px, 4.4vw, 66px);
  font-weight: 500;
  letter-spacing: -.025em;
  line-height: .95;
}

.collection-heading span {
  padding: 6px 9px;
  border-radius: 999px;
  color: var(--store-wine-dark);
  background: rgba(154, 64, 85, .09);
  font-family: 'DM Mono', monospace;
  font-size: 8px;
  letter-spacing: .055em;
  text-transform: uppercase;
}

.collection-heading > p {
  max-width: 430px;
  margin: 0;
  padding-left: 22px;
  border-left: 1px solid var(--store-line);
  color: var(--store-muted);
  font-size: 13px;
  line-height: 1.75;
}

.collection-toolbar {
  min-height: 68px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 24px;
  margin-top: 46px;
  padding: 10px 14px;
  border: 1px solid rgba(36, 29, 33, .12);
  background: rgba(255, 255, 255, .68);
  box-shadow: 0 12px 35px rgba(43, 29, 35, .055);
  backdrop-filter: blur(12px);
}

.collection-type-filter {
  display: flex;
  align-items: center;
  gap: 7px;
  overflow-x: auto;
  scrollbar-width: none;
}

.collection-type-filter::-webkit-scrollbar {
  display: none;
}

.collection-type-filter button {
  min-height: 36px;
  flex: 0 0 auto;
  padding: 0 14px;
  border: 1px solid transparent;
  border-radius: 999px;
  color: var(--store-muted);
  background: transparent;
  font-family: 'DM Mono', monospace;
  font-size: 8px;
  letter-spacing: .055em;
  text-transform: uppercase;
  cursor: pointer;
  transition: border-color .2s ease, color .2s ease, background .2s ease, transform .2s ease;
}

.collection-type-filter button:hover {
  border-color: rgba(36, 29, 33, .26);
  color: var(--store-ink);
  background: #fff;
  transform: translateY(-1px);
}

.collection-type-filter button.active {
  border-color: var(--store-ink);
  color: #fff;
  background: var(--store-ink);
}

.collection-sort {
  position: relative;
  min-width: 210px;
  min-height: 38px;
  display: flex;
  align-items: center;
  gap: 9px;
  flex: 0 0 auto;
  padding-left: 18px;
  border-left: 1px solid var(--store-line);
  font-family: 'DM Mono', monospace;
  font-size: 8px;
  letter-spacing: .055em;
  text-transform: uppercase;
}

.collection-sort span {
  color: var(--store-muted);
}

.collection-sort select {
  flex: 1;
  min-width: 0;
  padding: 4px 22px 4px 0;
  border: 0;
  outline: 0;
  appearance: none;
  color: var(--store-ink);
  background: transparent;
  font-size: inherit;
  font-weight: 500;
  text-transform: uppercase;
  cursor: pointer;
}

.collection-sort-icon {
  position: absolute;
  right: 0;
  width: 13px;
  height: 13px;
  pointer-events: none;
}

.collection-product-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 52px 20px;
  margin-top: 46px;
}

.collection-product-skeleton {
  min-width: 0;
}

.collection-product-skeleton-media {
  aspect-ratio: .785;
  overflow: hidden;
  border-radius: 2px;
  background: linear-gradient(110deg, #eee7e9 8%, #f8f2f1 18%, #eee7e9 33%);
  background-size: 220% 100%;
  animation: collection-skeleton-pulse 1.25s linear infinite;
}

.collection-product-skeleton span,
.collection-product-skeleton small {
  width: 72%;
  height: 11px;
  display: block;
  margin-top: 14px;
  background: #eee7e9;
}

.collection-product-skeleton small {
  width: 42%;
  height: 8px;
  margin-top: 9px;
}

@keyframes collection-skeleton-pulse {
  to { background-position-x: -220%; }
}

.collection-empty {
  min-height: 360px;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  padding: 50px;
  text-align: center;
}

.collection-missing {
  min-height: 560px;
  background:
    radial-gradient(circle at 50% 45%, rgba(255, 255, 255, .72), transparent 28%),
    var(--store-linen);
}

.collection-empty-icon {
  width: 32px;
  height: 32px;
  color: var(--store-plum);
}

.collection-empty h1,
.collection-empty h3 {
  margin: 18px 0 8px;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(32px, 4vw, 48px);
  font-weight: 500;
  letter-spacing: -.02em;
}

.collection-empty p {
  margin: 0 0 22px;
  color: var(--store-muted);
  font-size: 13px;
}

.collection-note {
  position: relative;
  display: grid;
  grid-template-columns: 1.08fr .92fr;
  overflow: hidden;
  background: linear-gradient(135deg, #e7c8c7, var(--store-blush));
}

.collection-note::after {
  position: absolute;
  width: 320px;
  height: 320px;
  right: -145px;
  bottom: -180px;
  border: 1px solid rgba(117, 48, 67, .18);
  border-radius: 50%;
  content: '';
}

.collection-note-image {
  position: relative;
  min-height: 540px;
  overflow: hidden;
}

.collection-note-image::after {
  position: absolute;
  inset: 18px;
  border: 1px solid rgba(255, 255, 255, .42);
  content: '';
  pointer-events: none;
}

.collection-note-image img {
  width: 100%;
  height: 100%;
  display: block;
  object-fit: cover;
  object-position: center 47%;
  transition: transform .8s cubic-bezier(.2, .6, .2, 1);
}

.collection-note-image:hover img {
  transform: scale(1.025);
}

.collection-note-copy {
  position: relative;
  z-index: 1;
  max-width: 590px;
  align-self: center;
  padding: 88px clamp(40px, 6vw, 108px);
}

.collection-note-copy h2 {
  margin: 0;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(44px, 4.8vw, 70px);
  font-weight: 500;
  letter-spacing: -.03em;
  line-height: .96;
}

.collection-note-copy > p:not(.store-eyebrow) {
  margin: 22px 0 26px;
  color: #5e464e;
  font-size: 13px;
  line-height: 1.65;
}

.collection-note-copy a {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  padding-bottom: 3px;
  border-bottom: 1px solid currentColor;
  color: inherit;
  font-family: 'DM Mono', monospace;
  font-size: 9px;
  letter-spacing: .065em;
  text-decoration: none;
  text-transform: uppercase;
}

@media (max-width: 1100px) {
  .collection-hero {
    grid-template-columns: minmax(0, .95fr) minmax(0, 1.05fr);
  }

  .collection-hero-copy {
    padding-inline: clamp(32px, 4.5vw, 64px);
  }

  .collection-product-grid {
    grid-template-columns: repeat(3, minmax(0, 1fr));
  }
}

@media (max-width: 820px) {
  .collection-hero {
    min-height: auto;
    grid-template-columns: 1fr;
  }

  .collection-hero::before {
    width: 390px;
    left: -220px;
    bottom: auto;
    top: 70px;
  }

  .collection-hero-copy {
    padding: 72px 24px 68px;
  }

  .collection-hero-copy::after {
    display: none;
  }

  .collection-hero h1 {
    font-size: clamp(55px, 13vw, 78px);
  }

  .collection-hero-image-wrap {
    padding: 0 16px 16px;
  }

  .collection-hero-image {
    min-height: 500px;
    border-radius: 150px 2px 2px 2px;
  }

  .collection-hero-image::before {
    border-radius: 138px 1px 1px 1px;
  }

  .collection-products {
    padding-top: 82px;
    padding-bottom: 96px;
  }

  .collection-products::before {
    width: calc(100vw - 32px);
  }

  .collection-heading {
    align-items: flex-start;
    flex-direction: column;
    gap: 24px;
  }

  .collection-heading > p {
    max-width: 520px;
  }

  .collection-toolbar {
    align-items: stretch;
    flex-direction: column;
    margin-top: 34px;
    padding: 11px;
  }

  .collection-sort {
    min-height: 42px;
    padding: 4px 2px 0;
    border-top: 1px solid var(--store-line);
    border-left: 0;
  }

  .collection-product-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
    gap: 38px 12px;
    margin-top: 32px;
  }

  .collection-note {
    grid-template-columns: 1fr;
  }

  .collection-note-image {
    min-height: 430px;
  }

  .collection-note-copy {
    padding: 72px 24px 82px;
  }
}

@media (max-width: 430px) {
  .collection-hero-kicker {
    align-items: flex-start;
    flex-direction: column;
    gap: 12px;
  }

  .collection-hero-actions {
    align-items: stretch;
    flex-direction: column;
  }

  .collection-scroll-link {
    width: fit-content;
  }

  .collection-scroll-link-primary {
    width: auto;
  }

  .collection-hero-image {
    min-height: 410px;
    border-radius: 112px 2px 2px 2px;
  }

  .collection-hero-image::before {
    border-radius: 100px 1px 1px 1px;
  }

  .collection-hero-image-caption {
    right: 25px;
    bottom: 24px;
    left: 25px;
  }

  .collection-hero-image-caption small {
    display: none;
  }

  .collection-heading > p {
    padding-left: 16px;
  }

  .collection-product-grid {
    gap: 32px 9px;
  }

  .collection-note-image {
    min-height: 360px;
  }
}
</style>
