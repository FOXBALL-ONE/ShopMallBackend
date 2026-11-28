<script setup lang="ts">
import { computed } from 'vue'
import type { CatalogCategory, CollectionSlug } from '~/data/catalog'
import { catalogPageNumber, catalogSort, catalogSortName } from '~/utils/catalog-query'

const route = useRoute()
const router = useRouter()
const catalogApi = useCatalogApi()
const { catalogCategoryName, catalogProductTypeName, t } = useStorefrontI18n()
const slug = computed(() => typeof route.params.slug === 'string' ? route.params.slug : 'shop')
const isShopCollection = computed(() => slug.value === 'shop')
const {
  data: categories,
  status: categoryStatus,
  error: categoryError,
  refresh: refreshCategories,
} = await useCatalogCategories()
const activeCategory = computed<CatalogCategory | null>(() => categories.value.find(category => category.code === slug.value) ?? null)
const page = computed(() => catalogPageNumber(route.query.page))
const productType = computed(() => typeof route.query.type === 'string' ? route.query.type : 'ALL')
const sortBy = computed({
  get: () => catalogSortName(route.query.sort),
  set: value => { void updateFilters({ sort: value }) },
})
const requestQuery = computed(() => ({
  page: page.value,
  size: 24,
  category_id: activeCategory.value?.id,
  product_type: productType.value === 'ALL' ? undefined : productType.value,
  ...catalogSort(sortBy.value),
}))
const {
  data: productPage,
  status: productStatus,
  error: productError,
  refresh: refreshProducts,
} = await useAsyncData(
  () => `other-collection-${slug.value}-${JSON.stringify(requestQuery.value)}`,
  () => catalogApi.listProducts(requestQuery.value),
  { lazy: true },
)
const products = computed(() => productPage.value?.list ?? [])
const pagination = computed(() => productPage.value?.pagination)
const availableTypes = computed(() => [...new Set(products.value.map(product => product.product_type))])
const catalogRequestStatus = computed(() => categoryStatus.value === 'pending' || productStatus.value === 'pending' ? 'pending' : productStatus.value)
const catalogRequestError = computed(() => productError.value || (!isShopCollection.value && categoryStatus.value !== 'pending' && !activeCategory.value))
const collection = computed(() => {
  const name = activeCategory.value ? catalogCategoryName(activeCategory.value.code, activeCategory.value.name) : isShopCollection.value ? 'All pieces' : 'Collection'
  return {
    number: slug.value.slice(0, 12).toUpperCase(),
    eyebrow: 'The live catalog',
    title: name,
    subtitle: isShopCollection.value
      ? 'A continuously updated catalog of the storefront’s current active pieces.'
      : 'A direct catalog query for the selected category, including its products and pagination.',
    description: isShopCollection.value
      ? 'Use type filters and sorting to read the catalog. Results come directly from the product API.'
      : 'This page queries the product list by the matching category ID and falls back to the shop-all route when the category is not active.',
  }
})

async function updateFilters(values: Record<string, string | undefined>) {
  await router.replace({ path: `/collections/${route.params.slug}`, query: { ...route.query, ...values, page: undefined } })
}

function changePage(next: number) {
  return router.replace({ query: { ...route.query, page: String(next) } })
}

async function refreshCatalog() {
  if (categoryError.value) await refreshCategories()
  await refreshProducts()
}

useHead(() => ({
  title: `${collection.value.title} — Other Collections`,
  meta: [{ name: 'description', content: collection.value.description }],
}))

const COLLECTION_SLUGS: CollectionSlug[] = ['shop', 'lounge', 'swim', 'intimate', 'new', 'sale']
const collectionNotFound = computed(() => !isShopCollection.value && categoryStatus.value !== 'pending' && !COLLECTION_SLUGS.includes(slug.value as CollectionSlug) && !activeCategory.value)
</script>

<template>
  <main class="other-collection">
    <StoreHeader />

    <section v-if="collectionNotFound" class="page-state missing" role="alert">
      <UIcon name="i-lucide-folder-x" />
      <h1>Collection not found</h1>
      <p>This slug is not an active category or supported catalog collection.</p>
      <NuxtLink class="state-button" to="/collections/shop">Browse all pieces</NuxtLink>
    </section>

    <template v-else>
      <section class="collection-cover">
        <div class="cover-copy">
          <p class="cover-number">{{ collection.number }}</p>
          <p class="store-eyebrow">{{ collection.eyebrow }}</p>
          <h1>{{ collection.title }}</h1>
          <p class="cover-subtitle">{{ collection.subtitle }}</p>
          <p class="cover-description">{{ collection.description }}</p>
          <div class="cover-meta" aria-live="polite">
            <span v-if="catalogRequestError">Catalog unavailable</span>
            <span v-else-if="catalogRequestStatus === 'pending'">Loading catalog…</span>
            <span v-else>{{ pagination?.total_items ?? 0 }} pieces</span>
            <NuxtLink v-if="!isShopCollection" to="/collections/shop">All pieces <UIcon name="i-lucide-arrow-right" /></NuxtLink>
          </div>
        </div>
        <div class="cover-index">
          <div class="index-heading">
            <strong>Categories</strong>
            <span>{{ categories.length }}</span>
          </div>
          <div v-if="categoryStatus === 'pending'" class="index-skeleton" aria-hidden="true">
            <span v-for="index in 6" :key="index" />
          </div>
          <div v-else-if="categoryError" class="index-state" role="alert">
            <UIcon name="i-lucide-cloud-alert" />
            <p>Category index failed.</p>
            <button type="button" @click="refreshCategories()">Retry</button>
          </div>
          <nav v-else-if="categories.length" aria-label="Other collection categories">
            <NuxtLink
              v-for="category in categories"
              :key="category.id"
              :to="`/collections/${category.code}`"
              :class="{ active: activeCategory?.id === category.id }"
            >
              {{ catalogCategoryName(category.code, category.name) }}
            </NuxtLink>
          </nav>
          <div v-else class="index-state">
            <UIcon name="i-lucide-folder-open" />
            <p>No active categories.</p>
          </div>
        </div>
      </section>

      <section class="catalog-products">
        <div class="catalog-toolbar">
          <div class="type-filter" :aria-label="t('catalogPage.collection.filterLabel')">
            <button
              type="button"
              :class="{ active: productType === 'ALL' }"
              :aria-pressed="productType === 'ALL'"
              @click="updateFilters({ type: undefined })"
            >
              {{ t('catalogPage.productTypes.all') }}
            </button>
            <button
              v-for="type in availableTypes"
              :key="type"
              type="button"
              :class="{ active: productType === type }"
              :aria-pressed="productType === type"
              @click="updateFilters({ type })"
            >
              {{ catalogProductTypeName(type) }}
            </button>
          </div>
          <label class="sort-field">
            <span>{{ t('catalogPage.sort.sortBy') }}</span>
            <select v-model="sortBy">
              <option value="newest">{{ t('catalogPage.sort.newest') }}</option>
              <option value="best-selling">{{ t('catalogPage.sort.bestSelling') }}</option>
              <option value="price-low">{{ t('catalogPage.sort.priceLow') }}</option>
              <option value="price-high">{{ t('catalogPage.sort.priceHigh') }}</option>
            </select>
            <UIcon name="i-lucide-chevron-down" />
          </label>
        </div>

        <div
          v-if="catalogRequestStatus === 'pending' || catalogRequestStatus === 'idle'"
          class="product-grid"
          :aria-label="t('catalogPage.collection.loadingProducts')"
          aria-busy="true"
        >
          <article v-for="index in 8" :key="index" class="product-skeleton" aria-hidden="true"><span /><strong /><small /></article>
        </div>
        <div v-else-if="catalogRequestError" class="page-state" role="alert">
          <UIcon name="i-lucide-cloud-alert" />
          <h2>Catalog request failed</h2>
          <p>Products could not be loaded. Check the service and retry.</p>
          <button class="state-button" type="button" @click="refreshCatalog()">Retry</button>
        </div>
        <div v-else-if="products.length" class="product-grid">
          <ProductCard
            v-for="(product, index) in products"
            :key="product.id"
            :product="product"
            :eager="index < 4"
          />
        </div>
        <div v-else class="page-state">
          <UIcon name="i-lucide-search-x" />
          <h2>No products match</h2>
          <p>Try another category, type filter, or sort order.</p>
          <NuxtLink class="state-button" to="/collections/shop">Clear collection</NuxtLink>
        </div>

        <nav
          v-if="catalogRequestStatus === 'success' && !catalogRequestError && ((pagination?.total_pages ?? 0) > 1 || page > 1)"
          class="catalog-pagination"
          :aria-label="t('catalogPage.pagination.label')"
        >
          <button type="button" :disabled="page <= 1" @click="changePage(page - 1)">Previous</button>
          <span aria-live="polite">{{ t('catalogPage.pagination.page', { current: page, total: Math.max(1, pagination?.total_pages ?? 1) }) }}</span>
          <button type="button" :disabled="page >= (pagination?.total_pages ?? 1)" @click="changePage(page + 1)">Next</button>
        </nav>
      </section>
    </template>

    <StoreFooter />
  </main>
</template>

<style scoped>
.other-collection {
  color: var(--store-ink);
  background: var(--store-paper);
}

.collection-cover {
  min-height: min(76vh, 700px);
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, .68fr);
  border-bottom: 1px solid var(--store-line);
  background:
    radial-gradient(circle at 88% 16%, rgba(124, 21, 43, .09), transparent 26%),
    var(--store-paper);
}

.cover-copy {
  align-self: center;
  padding: clamp(72px, 9vw, 138px) clamp(22px, 5vw, 88px);
}

.cover-number {
  margin: 0;
  color: var(--store-wine);
  font-family: 'DM Mono', monospace;
  font-size: 10px;
  letter-spacing: .24em;
}

.cover-copy h1 {
  max-width: 700px;
  margin: 24px 0 0;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(52px, 6.4vw, 92px);
  font-weight: 500;
  letter-spacing: -.05em;
  line-height: .9;
}

.cover-subtitle {
  max-width: 540px;
  margin: 28px 0 0;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(19px, 1.7vw, 24px);
  font-style: italic;
  line-height: 1.3;
}

.cover-description {
  max-width: 500px;
  margin: 18px 0 0;
  color: var(--store-muted);
  font-size: 13px;
  line-height: 1.7;
}

.cover-meta {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 18px;
  margin-top: 34px;
  color: var(--store-muted);
  font-family: 'DM Mono', monospace;
  font-size: 9px;
  letter-spacing: .08em;
  text-transform: uppercase;
}

.cover-meta a {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  padding-bottom: 3px;
  border-bottom: 1px solid currentColor;
  color: var(--store-ink);
  text-decoration: none;
}

.cover-index {
  border-left: 1px solid var(--store-line);
  background: rgba(255, 255, 255, .52);
}

.index-heading {
  min-height: 78px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 0 clamp(22px, 3vw, 40px);
  border-bottom: 1px solid var(--store-line);
}

.index-heading strong,
.index-heading span {
  font-family: 'DM Mono', monospace;
  font-size: 9px;
  letter-spacing: .12em;
  text-transform: uppercase;
}

.index-heading span {
  color: var(--store-wine);
}

.cover-index nav {
  display: flex;
  flex-direction: column;
}

.cover-index nav a {
  min-height: 62px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 0 clamp(22px, 3vw, 40px);
  border-bottom: 1px solid rgba(36, 29, 33, .08);
  color: inherit;
  text-decoration: none;
  transition: background .25s ease, color .25s ease, padding-left .25s ease;
}

.cover-index nav a:hover,
.cover-index nav a.active {
  color: var(--store-wine-dark);
  background: rgba(255, 255, 255, .76);
  padding-left: clamp(28px, 3.2vw, 50px);
}

.index-skeleton {
  padding: 18px clamp(22px, 3vw, 40px);
}

.index-skeleton span {
  height: 34px;
  display: block;
  margin-bottom: 12px;
  background: rgba(223, 207, 210, .58);
  animation: catalog-pulse 1.1s ease-in-out infinite alternate;
}

.index-state {
  min-height: 180px;
  display: flex;
  align-items: center;
  justify-content: center;
  flex-wrap: wrap;
  gap: 10px;
  padding: 28px clamp(22px, 3vw, 40px);
  color: var(--store-muted);
  text-align: center;
}

.index-state .iconify {
  width: 22px;
  height: 22px;
  color: var(--store-wine);
}

.index-state p {
  width: 100%;
  margin: 0;
}

.index-state button {
  min-height: 36px;
  padding: 0 12px;
  border: 1px solid var(--store-ink);
  color: var(--store-ink);
  background: transparent;
  font-family: 'DM Mono', monospace;
  font-size: 9px;
  text-transform: uppercase;
  cursor: pointer;
}

.catalog-products {
  max-width: 1440px;
  margin: 0 auto;
  padding: clamp(62px, 7vw, 104px) clamp(20px, 4vw, 64px);
}

.catalog-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 22px;
  padding: 12px 16px;
  border: 1px solid rgba(36, 29, 33, .12);
  background: rgba(255, 255, 255, .68);
  backdrop-filter: blur(10px);
}

.type-filter {
  display: flex;
  gap: 7px;
  overflow-x: auto;
  scrollbar-width: none;
}

.type-filter::-webkit-scrollbar {
  display: none;
}

.type-filter button {
  min-height: 36px;
  flex: 0 0 auto;
  padding: 0 14px;
  border: 1px solid transparent;
  border-radius: 999px;
  color: var(--store-muted);
  background: transparent;
  font-family: 'DM Mono', monospace;
  font-size: 8px;
  letter-spacing: .06em;
  text-transform: uppercase;
  cursor: pointer;
}

.type-filter button.active {
  border-color: var(--store-ink);
  color: #fff;
  background: var(--store-ink);
}

.sort-field {
  position: relative;
  min-width: 200px;
  display: flex;
  align-items: center;
  gap: 9px;
  padding-left: 16px;
  border-left: 1px solid var(--store-line);
  font-family: 'DM Mono', monospace;
  font-size: 8px;
  letter-spacing: .06em;
  text-transform: uppercase;
}

.sort-field span {
  color: var(--store-muted);
}

.sort-field select {
  min-width: 0;
  flex: 1;
  padding: 4px 22px 4px 0;
  border: 0;
  outline: 0;
  appearance: none;
  color: var(--store-ink);
  background: transparent;
  cursor: pointer;
}

.sort-field .iconify {
  position: absolute;
  right: 0;
  width: 13px;
  height: 13px;
  pointer-events: none;
}

.product-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 52px 20px;
  margin-top: 48px;
}

.product-skeleton span {
  aspect-ratio: .78;
  display: block;
  background: rgba(223, 207, 210, .62);
  animation: catalog-pulse 1.15s ease-in-out infinite alternate;
}

.product-skeleton strong,
.product-skeleton small {
  height: 11px;
  display: block;
  margin-top: 13px;
  background: rgba(223, 207, 210, .62);
}

.product-skeleton small {
  width: 40%;
}

.page-state {
  min-height: 300px;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 12px;
  margin-top: 44px;
  padding: 40px;
  border-top: 1px solid var(--store-line);
  border-bottom: 1px solid var(--store-line);
  color: var(--store-muted);
  text-align: center;
}

.page-state .iconify {
  width: 28px;
  height: 28px;
  color: var(--store-wine);
}

.page-state h1,
.page-state h2 {
  margin: 0;
  color: var(--store-ink);
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(32px, 4vw, 48px);
  font-weight: 500;
  letter-spacing: -.03em;
}

.page-state p {
  max-width: 430px;
  margin: 0;
  font-size: 13px;
  line-height: 1.6;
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
  text-decoration: none;
  text-transform: uppercase;
}

.state-button:hover {
  color: #fff;
  background: var(--store-ink);
}

.catalog-pagination {
  display: flex;
  align-items: center;
  justify-content: center;
  flex-wrap: wrap;
  gap: 18px;
  margin-top: 48px;
}

.catalog-pagination button {
  min-height: 40px;
  padding: 0 16px;
  border: 1px solid var(--store-ink);
  color: var(--store-ink);
  background: transparent;
  font-family: 'DM Mono', monospace;
  font-size: 9px;
  text-transform: uppercase;
  cursor: pointer;
}

.catalog-pagination button:disabled {
  opacity: .35;
  cursor: not-allowed;
}

.cover-index nav a:focus-visible,
.cover-index .index-state button:focus-visible,
.type-filter button:focus-visible,
.sort-field select:focus-visible,
.product-state button:focus-visible,
.state-button:focus-visible,
.catalog-pagination button:focus-visible,
.cover-meta a:focus-visible {
  outline: 2px solid var(--store-wine);
  outline-offset: 3px;
}

@keyframes catalog-pulse {
  from { opacity: .5; }
  to { opacity: 1; }
}

@media (max-width: 900px) {
  .collection-cover {
    grid-template-columns: 1fr;
  }

  .cover-index {
    border-left: 0;
    border-top: 1px solid var(--store-line);
  }

  .catalog-toolbar {
    align-items: stretch;
    flex-direction: column;
  }

  .sort-field {
    min-width: 0;
    padding-left: 0;
    padding-top: 12px;
    border-left: 0;
    border-top: 1px solid var(--store-line);
  }

  .product-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
    gap: 34px 12px;
  }
}

@media (max-width: 520px) {
  .page-state {
    padding: 26px 0;
  }
}
</style>
