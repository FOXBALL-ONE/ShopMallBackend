<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { catalogPageNumber, catalogSort, catalogSortName } from '~/utils/catalog-query'

const route = useRoute()
const router = useRouter()
const catalogApi = useCatalogApi()
const { catalogCategoryName, t } = useStorefrontI18n()
const { data: categories, error: categoryError, refresh: refreshCategories } = await useCatalogCategories()

const queryInput = ref(typeof route.query.q === 'string' ? route.query.q : '')
const submittedQuery = computed(() => typeof route.query.q === 'string' ? route.query.q.trim() : '')
const page = computed(() => catalogPageNumber(route.query.page))
const collectionFilter = computed(() => Number(route.query.category_id) || null)
const sortBy = computed({
  get: () => catalogSortName(route.query.sort),
  set: value => { void updateFilters({ sort: value }) },
})
const requestQuery = computed(() => ({
  page: page.value,
  size: 24,
  keyword: submittedQuery.value || undefined,
  category_id: collectionFilter.value ?? undefined,
  ...catalogSort(sortBy.value),
}))
const { data: productPage, status, error, refresh } = await useAsyncData(
  () => `search-catalog-${JSON.stringify(requestQuery.value)}`,
  () => catalogApi.listProducts(requestQuery.value),
  { lazy: true },
)
const searchResults = computed(() => productPage.value?.list ?? [])
const pagination = computed(() => productPage.value?.pagination)
const popularCollections = computed(() => categories.value.filter(category => category.parent_id === null).slice(0, 3))
const categoryImages = ['/lingerie/hero-soft.jpg', '/lingerie/lace-green.jpg', '/lingerie/hero-lace.jpg']

function updateFilters(values: Record<string, string | undefined>) {
  return router.replace({ path: '/search', query: { ...route.query, ...values, page: undefined } })
}

function changePage(next: number) {
  return router.replace({ query: { ...route.query, page: String(next) } })
}

watch(
  () => route.query.q,
  value => {
    queryInput.value = typeof value === 'string' ? value : ''
  }
)

async function submitSearch() {
  const q = queryInput.value.trim()
  await updateFilters({ q: q || undefined })
}

function resetSearch() {
  queryInput.value = ''
  void router.replace('/search')
}

useHead(() => ({
  title: submittedQuery.value
    ? t('catalogPage.search.seoQueryTitle', { query: submittedQuery.value })
    : t('catalogPage.search.seoTitle'),
  meta: [
    { name: 'description', content: t('catalogPage.search.seoDescription') }
  ]
}))
</script>

<template>
  <main class="store-page search-page">
    <StoreHeader />

    <section class="search-hero">
      <div class="store-container search-hero-inner">
        <p class="store-eyebrow">{{ t('catalogPage.search.eyebrow') }}</p>
        <h1>{{ t('catalogPage.search.title') }}</h1>
        <p>{{ t('catalogPage.search.intro') }}</p>
        <form class="search-main-form" role="search" @submit.prevent="submitSearch">
          <UIcon name="i-lucide-search" />
          <label class="store-sr-only" for="catalog-search">{{ t('catalogPage.search.label') }}</label>
          <input
            id="catalog-search"
            v-model="queryInput"
            type="search"
            maxlength="200"
            :placeholder="t('catalogPage.search.placeholder')"
            autofocus
          >
          <button type="submit">{{ t('catalogPage.search.submit') }} <UIcon name="i-lucide-arrow-right" /></button>
        </form>
      </div>
    </section>

    <section class="search-results store-container">
      <div class="search-results-heading">
        <div>
          <p class="store-eyebrow">{{ submittedQuery ? t('catalogPage.search.resultsEyebrow') : t('catalogPage.search.exploreEyebrow') }}</p>
          <h2 v-if="submittedQuery">{{ t('catalogPage.search.resultsFor', { query: submittedQuery }) }}</h2>
          <h2 v-else>{{ t('catalogPage.search.allPieces') }}</h2>
          <span v-if="status === 'success'">{{ t('catalogPage.search.matches', pagination?.total_items ?? 0) }}</span>
        </div>
        <p>{{ t('catalogPage.search.coverage') }}</p>
      </div>

      <div class="search-toolbar">
        <div class="search-collection-filter" :aria-label="t('catalogPage.search.filterLabel')">
          <button :class="{ active: collectionFilter === null }" :aria-pressed="collectionFilter === null" type="button" @click="updateFilters({ category_id: undefined })">
            {{ t('catalogPage.search.all') }}
          </button>
          <button
            v-for="item in categories"
            :key="item.id"
            :class="{ active: collectionFilter === item.id }"
            :aria-pressed="collectionFilter === item.id"
            type="button"
            @click="updateFilters({ category_id: String(item.id) })"
          >
            {{ catalogCategoryName(item.code, item.name) }}
          </button>
        </div>

        <label class="search-sort">
          <span>{{ t('catalogPage.sort.label') }}</span>
          <select v-model="sortBy">
            <option value="newest">{{ t('catalogPage.sort.newest') }}</option>
            <option value="best-selling">{{ t('catalogPage.sort.bestSelling') }}</option>
            <option value="price-low">{{ t('catalogPage.sort.priceLow') }}</option>
            <option value="price-high">{{ t('catalogPage.sort.priceHigh') }}</option>
          </select>
          <UIcon name="i-lucide-chevron-down" />
        </label>
      </div>

      <p v-if="categoryError" role="alert">
        {{ t('catalogPage.search.categoriesFailed') }}
        <button type="button" @click="refreshCategories()">{{ t('common.actions.retry') }}</button>
      </p>

      <div v-if="status === 'pending' || status === 'idle'" class="search-empty" aria-busy="true" role="status">
        <UIcon name="i-lucide-loader-circle" />
        <p>{{ t('catalogPage.search.loading') }}</p>
      </div>
      <div v-else-if="error" class="search-empty" role="alert">
        <UIcon name="i-lucide-cloud-alert" />
        <h2>{{ t('catalogPage.search.loadFailed') }}</h2>
        <button class="store-button" type="button" @click="refresh()">{{ t('common.actions.retry') }}</button>
      </div>
      <div v-else-if="searchResults.length" class="search-product-grid">
        <ProductCard
          v-for="(product, index) in searchResults"
          :key="product.id"
          :product="product"
          :eager="index < 4"
        />
      </div>

      <div v-else class="search-empty">
        <span class="search-empty-icon"><UIcon name="i-lucide-search-x" /></span>
        <p class="store-eyebrow">{{ t('catalogPage.search.emptyEyebrow') }}</p>
        <h2>{{ submittedQuery ? t('catalogPage.search.noMatch', { query: submittedQuery }) : t('catalogPage.search.emptyTitle') }}</h2>
        <p>{{ t('catalogPage.search.emptyCopy') }}</p>
        <button class="store-button" type="button" @click="resetSearch">{{ t('catalogPage.search.clear') }}</button>
      </div>
      <nav v-if="status === 'success' && ((pagination?.total_pages ?? 0) > 1 || page > 1)" class="catalog-pagination" :aria-label="t('catalogPage.pagination.label')">
        <button class="store-button" type="button" :disabled="page <= 1" @click="changePage(page - 1)">{{ t('catalogPage.pagination.previous') }}</button>
        <span aria-live="polite">{{ t('catalogPage.pagination.page', { current: page, total: Math.max(1, pagination?.total_pages ?? 1) }) }}</span>
        <button class="store-button" type="button" :disabled="page >= (pagination?.total_pages ?? 1)" @click="changePage(page + 1)">{{ t('catalogPage.pagination.next') }}</button>
      </nav>
    </section>

    <section v-if="popularCollections.length" class="search-discover">
      <div class="store-container">
        <div class="search-discover-heading">
          <p class="store-eyebrow">{{ t('catalogPage.search.discoverEyebrow') }}</p>
          <h2>{{ t('catalogPage.search.discoverTitle') }}</h2>
        </div>
        <div class="search-discover-grid">
          <NuxtLink v-for="(collection, index) in popularCollections" :key="collection.id" :to="`/collections/${collection.code}`">
            <img :src="categoryImages[index]" :alt="catalogCategoryName(collection.code, collection.name)">
            <div>
              <span>PELISSA</span>
              <strong>{{ catalogCategoryName(collection.code, collection.name) }}</strong>
              <UIcon name="i-lucide-arrow-up-right" />
            </div>
          </NuxtLink>
        </div>
      </div>
    </section>

    <StoreFooter />
  </main>
</template>

<style scoped>
.catalog-pagination { display: flex; align-items: center; justify-content: center; flex-wrap: wrap; gap: 18px; margin-top: 40px; }
.catalog-pagination button:disabled { opacity: .4; cursor: not-allowed; }

.search-hero {
  padding: 96px 0 88px;
  color: #fff;
  background: var(--store-ink);
}

.search-hero-inner {
  max-width: 920px;
  text-align: center;
}

.search-hero .store-eyebrow {
  color: var(--store-blush);
}

.search-hero h1 {
  margin: 0;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(48px, 6vw, 80px);
  font-weight: 500;
  line-height: 1;
}

.search-hero-inner > p:not(.store-eyebrow) {
  margin: 18px auto 31px;
  color: #cbbfc3;
  font-size: 13px;
}

.search-main-form {
  min-height: 65px;
  display: flex;
  align-items: center;
  gap: 13px;
  max-width: 760px;
  margin: auto;
  padding: 7px 8px 7px 19px;
  color: var(--store-ink);
  background: #fff;
}

.search-main-form > .iconify {
  width: 21px;
  height: 21px;
  color: var(--store-plum);
}

.search-main-form input {
  min-width: 0;
  flex: 1;
  border: 0;
  outline: 0;
  color: var(--store-ink);
  background: transparent;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: 20px;
}

.search-main-form input::placeholder {
  color: #a89ca1;
}

.search-main-form button {
  min-width: 132px;
  min-height: 49px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 9px;
  padding: 0 18px;
  border: 1px solid var(--store-wine);
  color: #fff;
  background: var(--store-wine);
  font-family: 'DM Mono', monospace;
  font-size: 9px;
  font-weight: 500;
  letter-spacing: .075em;
  text-transform: uppercase;
  cursor: pointer;
}

.search-main-form button:hover {
  color: var(--store-wine);
  background: transparent;
}

.search-results {
  padding-top: 96px;
  padding-bottom: 124px;
}

.search-results-heading {
  display: flex;
  align-items: end;
  justify-content: space-between;
  gap: 45px;
}

.search-results-heading h2 {
  display: inline;
  margin: 0 14px 0 0;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(38px, 4.4vw, 62px);
  font-weight: 500;
  line-height: 1;
}

.search-results-heading span {
  color: var(--store-muted);
  font-family: 'DM Mono', monospace;
  font-size: 9px;
  text-transform: uppercase;
}

.search-results-heading > p {
  max-width: 410px;
  margin: 0;
  color: var(--store-muted);
  font-size: 13px;
  line-height: 1.65;
}

.search-toolbar {
  min-height: 70px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 24px;
  margin-top: 39px;
  padding: 12px 0;
  border-top: 1px solid var(--store-line);
  border-bottom: 1px solid var(--store-line);
}

.search-collection-filter {
  display: flex;
  gap: 7px;
  overflow-x: auto;
  scrollbar-width: none;
}

.search-collection-filter::-webkit-scrollbar {
  display: none;
}

.search-collection-filter button {
  min-height: 34px;
  flex: 0 0 auto;
  padding: 0 13px;
  border: 1px solid transparent;
  border-radius: 20px;
  color: var(--store-muted);
  background: transparent;
  font-family: 'DM Mono', monospace;
  font-size: 8px;
  letter-spacing: .055em;
  text-transform: uppercase;
  cursor: pointer;
}

.search-collection-filter button:hover,
.search-collection-filter button.active {
  border-color: var(--store-ink);
  color: var(--store-ink);
  background: #fff;
}

.search-sort {
  position: relative;
  min-width: 190px;
  display: flex;
  align-items: center;
  gap: 9px;
  flex: 0 0 auto;
  font-family: 'DM Mono', monospace;
  font-size: 8px;
  letter-spacing: .06em;
  text-transform: uppercase;
}

.search-sort span {
  color: var(--store-muted);
}

.search-sort select {
  flex: 1;
  min-width: 0;
  padding: 4px 20px 4px 0;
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

.search-sort .iconify {
  position: absolute;
  right: 0;
  width: 13px;
  height: 13px;
  pointer-events: none;
}

.search-product-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 44px 16px;
  margin-top: 36px;
}

.search-empty {
  min-height: 500px;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  text-align: center;
}

.search-empty-icon {
  width: 60px;
  height: 60px;
  display: grid;
  place-items: center;
  margin-bottom: 22px;
  border-radius: 50%;
  color: var(--store-wine);
  background: var(--store-linen);
}

.search-empty-icon .iconify {
  width: 25px;
  height: 25px;
}

.search-empty h2 {
  margin: 0;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(38px, 4vw, 56px);
  font-weight: 500;
}

.search-empty > p:not(.store-eyebrow) {
  max-width: 430px;
  margin: 14px 0 24px;
  color: var(--store-muted);
  font-size: 13px;
  line-height: 1.6;
}

.search-discover {
  padding: 96px 0 112px;
  background: var(--store-linen);
}

.search-discover-heading {
  text-align: center;
}

.search-discover-heading h2 {
  margin: 0;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(44px, 5vw, 68px);
  font-weight: 500;
}

.search-discover-grid {
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  gap: 16px;
  margin-top: 44px;
}

.search-discover-grid > a {
  position: relative;
  overflow: hidden;
  aspect-ratio: .82;
  color: #fff;
  text-decoration: none;
}

.search-discover-grid > a::after {
  position: absolute;
  inset: 0;
  background: linear-gradient(180deg, transparent 52%, rgba(30, 17, 23, .6));
  content: '';
}

.search-discover-grid img {
  width: 100%;
  height: 100%;
  display: block;
  object-fit: cover;
  transition: transform .5s ease;
}

.search-discover-grid > a:hover img {
  transform: scale(1.035);
}

.search-discover-grid > a > div {
  position: absolute;
  z-index: 1;
  right: 20px;
  bottom: 20px;
  left: 20px;
  display: grid;
  grid-template-columns: 1fr auto;
  grid-template-areas: 'label icon' 'title icon';
  align-items: center;
  gap: 3px 10px;
}

.search-discover-grid span {
  grid-area: label;
  font-family: 'DM Mono', monospace;
  font-size: 9px;
  letter-spacing: .08em;
}

.search-discover-grid strong {
  grid-area: title;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: 27px;
  font-weight: 500;
}

.search-discover-grid .iconify {
  grid-area: icon;
  width: 20px;
  height: 20px;
}

@media (max-width: 1000px) {
  .search-product-grid {
    grid-template-columns: repeat(3, minmax(0, 1fr));
  }
}

@media (max-width: 820px) {
  .search-hero {
    padding: 76px 0 70px;
  }

  .search-main-form {
    min-height: 58px;
  }

  .search-main-form input {
    font-size: 17px;
  }

  .search-main-form button {
    min-width: 104px;
    min-height: 44px;
    padding-inline: 12px;
  }

  .search-results {
    padding-top: 76px;
    padding-bottom: 90px;
  }

  .search-results-heading {
    align-items: flex-start;
    flex-direction: column;
    gap: 19px;
  }

  .search-toolbar {
    align-items: stretch;
    flex-direction: column;
  }

  .search-sort {
    min-height: 38px;
  }

  .search-product-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
    gap: 35px 12px;
    margin-top: 28px;
  }

  .search-discover {
    padding: 76px 0 86px;
  }

  .search-discover-grid {
    grid-template-columns: 1fr;
    gap: 12px;
    margin-top: 34px;
  }

  .search-discover-grid > a {
    aspect-ratio: 1.15;
  }
}

@media (max-width: 500px) {
  .search-main-form {
    padding-left: 13px;
  }

  .search-main-form button {
    min-width: 49px;
    font-size: 0;
  }

  .search-main-form button .iconify {
    width: 17px;
    height: 17px;
  }

  .search-product-grid {
    gap: 30px 9px;
  }
}
</style>
