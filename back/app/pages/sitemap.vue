<script setup lang="ts">
import { computed } from 'vue'
import type { CatalogProduct } from '~/data/catalog'

const catalogApi = useCatalogApi()
const route = useRoute()

const {
  data: categories,
  status: categoryStatus,
  error: categoryError,
  refresh: refreshCategories,
} = await useCatalogCategories()

const {
  data: productPage,
  status: productStatus,
  error: productError,
  refresh: refreshProducts,
} = await useAsyncData(
  'other-sitemap-products',
  () => catalogApi.listProducts({ page: 1, size: 24, sort_by: 'CREATED_AT', ascending: false }),
  {
    default: () => ({
      list: [] as CatalogProduct[],
      pagination: { page: 1, size: 24, total_items: 0, total_pages: 1 },
    }),
  },
)

const topCategories = computed(() => categories.value.filter(category => category.parent_id === null))
const products = computed(() => productPage.value.list.filter(product => product.status === 'ACTIVE'))

const operations = [
  { label: 'Promotions', to: '/promotions' },
  { label: 'Gift cards', to: '/gift-cards' },
  { label: 'Loyalty', to: '/loyalty' },
  { label: 'Lookbook', to: '/lookbook' },
  { label: 'Newsletter', to: '/newsletter' },
  { label: 'Service status', to: '/status' },
  { label: 'Accessibility', to: '/accessibility' },
]

const support = [
  { label: 'FAQs', to: '/faqs' },
  { label: 'Contact us', to: '/contact-us' },
  { label: 'Track order', to: '/track-order' },
  { label: 'Shipping & returns', to: '/shipping-returns' },
  { label: 'Privacy policy', to: '/privacy-policy' },
  { label: 'Terms of service', to: '/terms-of-service' },
]

const currentUrl = computed(() => {
  const siteUrl = useRuntimeConfig().public.siteUrl
  const normalized = typeof siteUrl === 'string' && siteUrl ? siteUrl : 'https://pelissa.com'
  return `${normalized.replace(/\/$/, '')}${route.path}`
})

async function refreshSitemap() {
  if (categoryError.value) await refreshCategories()
  if (productError.value) await refreshProducts()
}

useHead(() => ({
  title: 'Sitemap — Pelissa',
  meta: [{ name: 'description', content: 'A dynamic index of operations, catalog categories, products, and support pages.' }],
}))
</script>

<template>
  <div class="editorial-page">
    <StoreHeader />
    <main :aria-busy="categoryStatus === 'pending' || productStatus === 'pending'">
      <section class="page-masthead">
        <p class="masthead-kicker">Operations / Index</p>
        <h1>The site,<br>laid flat.</h1>
        <p class="masthead-lede">This index is assembled from the active category and product APIs, with fixed operations and support routes.</p>
      </section>

      <section class="sitemap-zone">
        <div v-if="categoryStatus === 'pending' || productStatus === 'pending'" class="zone-state" role="status" aria-live="polite" aria-busy="true">
          <p>Assembling the site index…</p>
        </div>
        <div v-else-if="categoryError || productError" class="zone-state" role="alert" aria-live="assertive">
          <UIcon name="i-lucide-cloud-alert" />
          <h2>Index incomplete</h2>
          <p>One or more catalog requests failed. Fixed pages remain available below.</p>
          <button type="button" @click="refreshSitemap()">Retry</button>
        </div>
        <template v-else>
          <div class="index-grid">
            <section>
              <h2>Categories</h2>
              <div v-if="topCategories.length === 0" class="empty" aria-live="polite">No active categories are configured.</div>
              <nav v-else aria-label="Category index">
                <NuxtLink v-for="category in topCategories" :key="category.id" :to="`/collections/${category.code}`">
                  {{ category.name }}
                </NuxtLink>
              </nav>
            </section>
            <section>
              <h2>Products</h2>
              <div v-if="products.length === 0" class="empty" aria-live="polite">No active products returned.</div>
              <nav v-else aria-label="Product index">
                <NuxtLink v-for="product in products" :key="product.id" :to="`/product/${product.id}`">
                  {{ product.name }}
                </NuxtLink>
              </nav>
            </section>
            <section>
              <h2>Operations</h2>
              <nav aria-label="Operations index">
                <NuxtLink v-for="item in operations" :key="item.to" :to="item.to">{{ item.label }}</NuxtLink>
              </nav>
            </section>
            <section>
              <h2>Support</h2>
              <nav aria-label="Support index">
                <NuxtLink v-for="item in support" :key="item.to" :to="item.to">{{ item.label }}</NuxtLink>
              </nav>
            </section>
          </div>
        </template>
      </section>

      <section class="meta-zone" aria-live="polite">
        <p>Current page</p>
        <strong>{{ currentUrl }}</strong>
        <small>Categories: {{ topCategories.length }} · Products shown: {{ products.length }}</small>
      </section>
    </main>
    <StoreFooter />
  </div>
</template>

<style scoped>
.editorial-page main {
  min-width: 0;
  color: var(--store-ink);
  background: var(--store-paper);
}

.page-masthead {
  width: min(100% - clamp(32px, 8vw, 128px), 1200px);
  margin-inline: auto;
  padding: clamp(72px, 11vw, 145px) 0 clamp(48px, 7vw, 96px);
}

.masthead-kicker {
  margin: 0;
  color: var(--store-wine);
  font-family: 'DM Mono', monospace;
  font-size: 10px;
  letter-spacing: .18em;
  text-transform: uppercase;
}

.page-masthead h1 {
  max-width: 700px;
  margin: 28px 0 0;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(58px, 8vw, 118px);
  font-weight: 500;
  letter-spacing: -.03em;
  line-height: .96;
}

.masthead-lede {
  max-width: 470px;
  margin: 28px 0 0;
  color: var(--store-muted);
  font-size: 18px;
  line-height: 1.7;
}

.sitemap-zone,
.meta-zone {
  width: min(100% - clamp(32px, 8vw, 128px), 1200px);
  margin-inline: auto;
}

.sitemap-zone {
  padding-bottom: clamp(60px, 8vw, 110px);
}

.zone-state {
  min-height: 260px;
  display: grid;
  align-content: center;
  justify-items: center;
  gap: 12px;
  padding: 40px;
  border: 1px solid var(--store-line);
  background: var(--store-linen);
  text-align: center;
}

.zone-state .iconify {
  width: 24px;
  height: 24px;
  color: var(--store-wine);
}

.zone-state h2 {
  margin: 0;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(26px, 3vw, 42px);
  font-weight: 500;
}

.zone-state p {
  max-width: 420px;
  margin: 0;
  color: var(--store-muted);
}

.zone-state button {
  min-height: 44px;
  padding: 0 18px;
  border: 1px solid var(--store-ink);
  background: transparent;
  font-family: 'DM Mono', monospace;
  font-size: 10px;
  letter-spacing: .08em;
  text-transform: uppercase;
}

.zone-state button:hover {
  color: var(--store-paper);
  background: var(--store-ink);
}

.index-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: clamp(28px, 4vw, 60px);
}

.index-grid section {
  min-width: 0;
  padding-bottom: 30px;
  border-bottom: 1px solid var(--store-line);
}

.index-grid h2 {
  margin: 0 0 20px;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(28px, 3vw, 42px);
  font-weight: 500;
}

.index-grid nav {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.index-grid a {
  width: fit-content;
  color: var(--store-ink);
  text-decoration: none;
  border-bottom: 1px solid transparent;
}

.index-grid a:hover {
  border-bottom-color: var(--store-wine);
  color: var(--store-wine);
}

.index-grid a:focus-visible,
.zone-state button:focus-visible {
  outline: 2px solid var(--store-wine);
  outline-offset: 3px;
}

.empty {
  padding: 22px;
  border: 1px dashed var(--store-line);
  color: var(--store-muted);
  font-size: 14px;
}

.meta-zone {
  margin-bottom: clamp(90px, 12vw, 170px);
  padding: 28px 32px;
  border: 1px solid var(--store-line);
  background: rgba(255, 255, 255, .55);
}

.meta-zone p {
  margin: 0;
  color: var(--store-wine);
  font-family: 'DM Mono', monospace;
  font-size: 10px;
  letter-spacing: .18em;
  text-transform: uppercase;
}

.meta-zone strong {
  display: block;
  margin-top: 12px;
  overflow-wrap: anywhere;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(20px, 2.4vw, 32px);
  font-weight: 500;
}

.meta-zone small {
  display: block;
  margin-top: 10px;
  color: var(--store-muted);
}

@media (max-width: 820px) {
  .index-grid {
    grid-template-columns: 1fr;
  }
}
</style>
