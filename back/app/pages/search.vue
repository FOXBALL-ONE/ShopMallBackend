<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { catalogPageNumber, catalogSort, catalogSortName } from '~/utils/catalog-query'

const route = useRoute()
const router = useRouter()
const catalogApi = useCatalogApi()
const { catalogCategoryName, t } = useStorefrontI18n()
const { data: categories, status: categoryStatus, error: categoryError, refresh: refreshCategories } = await useCatalogCategories()
const queryInput = ref(typeof route.query.q === 'string' ? route.query.q : '')
const submittedQuery = computed(() => typeof route.query.q === 'string' ? route.query.q.trim() : '')
const page = computed(() => catalogPageNumber(route.query.page))
const categoryFilter = computed(() => Number(route.query.category_id) || null)
const sortBy = computed({
  get: () => catalogSortName(route.query.sort),
  set: value => { void updateFilters({ sort: value }) },
})
const requestQuery = computed(() => ({
  page: page.value,
  size: 24,
  keyword: submittedQuery.value || undefined,
  category_id: categoryFilter.value ?? undefined,
  ...catalogSort(sortBy.value),
}))
const { data: productPage, status, error, refresh } = await useAsyncData(
  () => `other-search-${JSON.stringify(requestQuery.value)}`,
  () => catalogApi.listProducts(requestQuery.value),
  { lazy: true },
)
const results = computed(() => productPage.value?.list ?? [])
const pagination = computed(() => productPage.value?.pagination)
const filterCategories = computed(() => categories.value.filter(category => category.parent_id === null))
const isLoading = computed(() => status.value === 'pending' || status.value === 'idle')
const isRequestFailed = computed(() => Boolean(categoryError.value || error.value))

function updateFilters(values: Record<string, string | undefined>) {
  return router.replace({ path: '/search', query: { ...route.query, ...values, page: undefined } })
}

function changePage(next: number) {
  return router.replace({ query: { ...route.query, page: String(next) } })
}

watch(() => route.query.q, (value) => {
  queryInput.value = typeof value === 'string' ? value : ''
})

async function submitSearch() {
  const query = queryInput.value.trim()
  await updateFilters({ q: query || undefined })
}

function resetSearch() {
  queryInput.value = ''
  void router.replace('/search')
}

async function retrySearch() {
  if (categoryError.value) await refreshCategories()
  await refresh()
}

useHead(() => ({
  title: submittedQuery.value ? t('catalogPage.search.seoQueryTitle', { query: submittedQuery.value }) : t('catalogPage.search.seoTitle'),
  meta: [{ name: 'description', content: t('catalogPage.search.seoDescription') }],
}))
</script>

<template>
  <main class="other-search">
    <StoreHeader />

    <section class="search-cover">
      <div class="cover-inner">
        <p>{{ t('catalogPage.search.eyebrow') }}</p>
        <h1 v-if="submittedQuery">“{{ submittedQuery }}”</h1>
        <h1 v-else>{{ t('catalogPage.search.title') }}</h1>
        <form class="search-main-form" role="search" @submit.prevent="submitSearch">
          <label class="sr-only" for="other-product-search">{{ t('catalogPage.search.label') }}</label>
          <input
            id="other-product-search"
            v-model="queryInput"
            type="search"
            maxlength="200"
            :placeholder="t('catalogPage.search.placeholder')"
          >
          <button type="submit">
            {{ t('catalogPage.search.submit') }} <UIcon name="i-lucide-arrow-right" />
          </button>
        </form>
        <p class="coverage">{{ t('catalogPage.search.coverage') }}</p>
      </div>
    </section>

    <section class="search-body">
      <div class="results-heading">
        <div>
          <p>{{ t(submittedQuery ? 'catalogPage.search.resultsEyebrow' : 'catalogPage.search.exploreEyebrow') }}</p>
          <h2 v-if="submittedQuery">{{ t('catalogPage.search.resultsFor', { query: submittedQuery }) }}</h2>
          <h2 v-else>{{ t('catalogPage.search.allPieces') }}</h2>
        </div>
        <span v-if="status === 'success' && !error" aria-live="polite">
          {{ t('catalogPage.search.matches', pagination?.total_items ?? 0) }}
        </span>
      </div>

      <div class="search-toolbar">
        <div class="category-filter" :aria-label="t('catalogPage.search.filterLabel')">
          <button
            :class="{ active: categoryFilter === null }"
            :aria-pressed="categoryFilter === null"
            type="button"
            @click="updateFilters({ category_id: undefined })"
          >
            {{ t('catalogPage.search.all') }}
          </button>
          <button
            v-for="item in filterCategories"
            :key="item.id"
            :class="{ active: categoryFilter === item.id }"
            :aria-pressed="categoryFilter === item.id"
            type="button"
            @click="updateFilters({ category_id: String(item.id) })"
          >
            {{ catalogCategoryName(item.code, item.name) }}
          </button>
        </div>
        <label class="sort-field">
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

      <div v-if="categoryError && !isLoading" class="notice" role="status">
        {{ t('catalogPage.search.categoriesFailed') }}
        <button type="button" @click="refreshCategories()">{{ t('common.actions.retry') }}</button>
      </div>

      <div v-if="isLoading" class="result-grid" aria-live="polite" aria-busy="true">
        <article v-for="index in 8" :key="index" class="result-skeleton" aria-hidden="true"><span /><strong /><small /></article>
      </div>
      <div v-else-if="error" class="result-state" role="alert">
        <UIcon name="i-lucide-cloud-alert" />
        <h2>{{ t('catalogPage.search.loadFailed') }}</h2>
        <button class="state-button" type="button" @click="retrySearch()">{{ t('common.actions.retry') }}</button>
      </div>
      <div v-else-if="results.length" class="result-grid">
        <ProductCard
          v-for="(product, index) in results"
          :key="product.id"
          :product="product"
          :eager="index < 4"
        />
      </div>
      <div v-else class="result-state">
        <UIcon name="i-lucide-search-x" />
        <h2>{{ t('catalogPage.search.emptyEyebrow') }}</h2>
        <p>{{ t('catalogPage.search.emptyCopy') }}</p>
        <button class="state-button" type="button" @click="resetSearch">{{ t('catalogPage.search.clear') }}</button>
      </div>

      <nav
        v-if="status === 'success' && !error && ((pagination?.total_pages ?? 0) > 1 || page > 1)"
        class="catalog-pagination"
        :aria-label="t('catalogPage.pagination.label')"
      >
        <button type="button" :disabled="page <= 1" @click="changePage(page - 1)">{{ t('catalogPage.pagination.previous') }}</button>
        <span aria-live="polite">{{ t('catalogPage.pagination.page', { current: page, total: Math.max(1, pagination?.total_pages ?? 1) }) }}</span>
        <button type="button" :disabled="page >= (pagination?.total_pages ?? 1)" @click="changePage(page + 1)">{{ t('catalogPage.pagination.next') }}</button>
      </nav>
    </section>

    <section v-if="filterCategories.length && !categoryStatus.includes('pending')" class="discover">
      <div class="discover-inner">
        <p>{{ t('catalogPage.search.discoverEyebrow') }}</p>
        <h2>{{ t('catalogPage.search.discoverTitle') }}</h2>
        <div class="discover-grid">
          <NuxtLink
            v-for="category in filterCategories.slice(0, 3)"
            :key="category.id"
            :to="`/collections/${category.code}`"
          >
            <strong>{{ catalogCategoryName(category.code, category.name) }}</strong>
            <span>{{ category.code }} <UIcon name="i-lucide-arrow-up-right" /></span>
          </NuxtLink>
        </div>
      </div>
    </section>

    <StoreFooter />
  </main>
</template>

<style scoped>
.other-search {
  color: var(--store-ink);
  background: var(--store-paper);
}

.search-cover {
  padding: clamp(86px, 11vw, 148px) clamp(20px, 4vw, 64px);
  background:
    radial-gradient(circle at 14% 18%, rgba(124, 21, 43, .09), transparent 30%),
    var(--store-paper);
}

.cover-inner {
  max-width: 880px;
  margin: 0 auto;
}

.cover-inner p:first-child {
  color: var(--store-wine);
  font-family: 'DM Mono', monospace;
  font-size: 10px;
  letter-spacing: .2em;
  text-transform: uppercase;
}

.cover-inner h1 {
  max-width: 720px;
  margin: 24px 0 0;
  overflow-wrap: anywhere;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(48px, 6.2vw, 90px);
  font-weight: 500;
  letter-spacing: -.05em;
  line-height: .92;
}

.search-main-form {
  display: flex;
  align-items: stretch;
  max-width: 640px;
  margin-top: 40px;
  border-bottom: 1px solid rgba(36, 29, 33, .24);
}

.search-main-form input {
  flex: 1;
  min-width: 0;
  height: 58px;
  padding: 0 12px 0 4px;
  border: 0;
  outline: 0;
  background: transparent;
  font-size: 16px;
}

.search-main-form button {
  min-height: 58px;
  display: inline-flex;
  align-items: center;
  gap: 9px;
  padding: 0 4px;
  border: 0;
  color: var(--store-wine);
  background: transparent;
  font-family: 'DM Mono', monospace;
  font-size: 10px;
  text-transform: uppercase;
  cursor: pointer;
}

.coverage {
  max-width: 530px;
  margin: 18px 0 0;
  color: var(--store-muted);
  font-size: 12px;
  line-height: 1.6;
}

.search-body {
  max-width: 1440px;
  margin: 0 auto;
  padding: clamp(56px, 7vw, 92px) clamp(20px, 4vw, 64px);
}

.results-heading {
  display: flex;
  align-items: end;
  justify-content: space-between;
  gap: 24px;
  padding-bottom: 22px;
  border-bottom: 1px solid var(--store-line);
}

.results-heading p {
  margin: 0;
  color: var(--store-wine);
  font-family: 'DM Mono', monospace;
  font-size: 10px;
  letter-spacing: .16em;
  text-transform: uppercase;
}

.results-heading h2 {
  max-width: 620px;
  margin: 12px 0 0;
  overflow-wrap: anywhere;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(36px, 4.4vw, 62px);
  font-weight: 500;
  letter-spacing: -.04em;
  line-height: .96;
}

.results-heading span {
  flex: 0 0 auto;
  padding: 8px 10px;
  border: 1px solid rgba(117, 99, 106, .28);
  border-radius: 999px;
  color: var(--store-muted);
  background: rgba(255, 255, 255, .42);
  font-family: 'DM Mono', monospace;
  font-size: 8px;
  text-transform: uppercase;
}

.search-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 22px;
  margin-top: 34px;
  padding: 12px 16px;
  border: 1px solid rgba(36, 29, 33, .12);
  background: rgba(255, 255, 255, .68);
  backdrop-filter: blur(10px);
}

.category-filter {
  display: flex;
  gap: 7px;
  overflow-x: auto;
  scrollbar-width: none;
}

.category-filter::-webkit-scrollbar {
  display: none;
}

.category-filter button {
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

.category-filter button.active {
  border-color: var(--store-ink);
  color: #fff;
  background: var(--store-ink);
}

.sort-field {
  position: relative;
  min-width: 190px;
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

.notice {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 12px;
  margin-top: 24px;
  padding: 12px;
  border: 1px solid rgba(124, 21, 43, .2);
  color: var(--store-wine-dark);
  font-size: 12px;
}

.notice button {
  padding: 0;
  border: 0;
  border-bottom: 1px solid currentColor;
  background: transparent;
  font: inherit;
  cursor: pointer;
}

.result-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 52px 20px;
  margin-top: 44px;
}

.result-skeleton span {
  aspect-ratio: .78;
  display: block;
  background: rgba(223, 207, 210, .62);
  animation: search-pulse 1.15s ease-in-out infinite alternate;
}

.result-skeleton strong,
.result-skeleton small {
  height: 11px;
  display: block;
  margin-top: 13px;
  background: rgba(223, 207, 210, .62);
}

.result-skeleton small {
  width: 40%;
}

.result-state {
  min-height: 320px;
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

.result-state .iconify {
  width: 30px;
  height: 30px;
  color: var(--store-wine);
}

.result-state h2 {
  margin: 0;
  color: var(--store-ink);
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(30px, 3.8vw, 46px);
  font-weight: 500;
  letter-spacing: -.03em;
}

.result-state p {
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
  text-transform: uppercase;
  cursor: pointer;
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

.discover {
  padding: clamp(76px, 9vw, 120px) clamp(20px, 4vw, 64px);
  color: var(--store-paper);
  background: var(--store-plum);
}

.discover-inner {
  max-width: 1440px;
  margin: 0 auto;
}

.discover-inner p {
  margin: 0;
  color: rgba(255, 255, 255, .7);
  font-family: 'DM Mono', monospace;
  font-size: 10px;
  letter-spacing: .18em;
  text-transform: uppercase;
}

.discover-inner h2 {
  max-width: 640px;
  margin: 20px 0 0;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(40px, 5vw, 72px);
  font-weight: 500;
  letter-spacing: -.045em;
  line-height: .94;
}

.discover-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 16px;
  margin-top: 44px;
}

.discover-grid a {
  min-height: 170px;
  display: flex;
  flex-direction: column;
  align-items: start;
  justify-content: space-between;
  padding: 20px;
  border: 1px solid rgba(255, 255, 255, .22);
  color: inherit;
  text-decoration: none;
  transition: transform .25s ease, background .25s ease;
}

.discover-grid a:hover {
  transform: translateY(-4px);
  background: rgba(255, 255, 255, .08);
}

.discover-grid strong {
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(24px, 2.3vw, 34px);
  font-weight: 500;
  line-height: 1;
}

.discover-grid span {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  color: rgba(255, 255, 255, .72);
  font-family: 'DM Mono', monospace;
  font-size: 9px;
  text-transform: uppercase;
}

.search-main-form input:focus-visible,
.search-main-form button:focus-visible,
.category-filter button:focus-visible,
.sort-field select:focus-visible,
.notice button:focus-visible,
.state-button:focus-visible,
.catalog-pagination button:focus-visible,
.discover-grid a:focus-visible {
  outline: 2px solid var(--store-wine);
  outline-offset: 3px;
}

@keyframes search-pulse {
  from { opacity: .5; }
  to { opacity: 1; }
}

@media (max-width: 900px) {
  .search-toolbar {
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

  .result-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
    gap: 34px 12px;
  }

  .discover-grid {
    grid-template-columns: 1fr;
  }
}

@media (max-width: 520px) {
  .results-heading {
    align-items: flex-start;
    flex-direction: column;
  }

  .result-state {
    padding: 28px 0;
  }
}
</style>
