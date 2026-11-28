<script setup lang="ts">
import { computed } from 'vue'
import type { CatalogProduct } from '~/data/catalog'

const catalogApi = useCatalogApi()

const {
  data: products,
  status,
  error,
  refresh,
} = await useAsyncData<CatalogProduct[]>(
  'other-promotions-products',
  async () => (await catalogApi.listProducts({ page: 1, size: 12, sort_by: 'SALES', ascending: false })).list,
  { default: () => [] },
)

const activeProducts = computed(() =>
  products.value.filter(product => product.status === 'ACTIVE' && product.is_sale),
)

const offerBlocks = [
  {
    number: '01',
    code: 'SEASONAL25',
    title: 'Seasonal 25',
    copy: 'A quarter off considered layers. The code is visible only while the seasonal window is open.',
    terms: 'One use per account; excludes gift cards and final-sale swim.',
  },
  {
    number: '02',
    code: 'WELCOME15',
    title: 'Welcome 15',
    copy: 'A first-order reduction for customers beginning their Pelissa edit.',
    terms: 'Applies once to the first eligible order above USD 60.',
  },
]

useHead(() => ({
  title: 'Promotions — Pelissa',
  meta: [{ name: 'description', content: 'Current campaign language, live sale products, and transparent offer conditions.' }],
}))
</script>

<template>
  <div class="editorial-page">
    <StoreHeader />
    <main :aria-busy="status === 'pending'">
      <section class="page-masthead">
        <p class="masthead-kicker">Operations / Offers</p>
        <h1>Reduction,<br>with restraint.</h1>
        <p class="masthead-lede">Campaigns are described plainly, then supported by pieces the catalog currently marks as sale.</p>
      </section>

      <section class="offer-grid" aria-live="polite" :aria-busy="status === 'pending'">
        <article v-for="offer in offerBlocks" :key="offer.code" class="offer-card">
          <span>{{ offer.number }}</span>
          <h2>{{ offer.title }}</h2>
          <p>{{ offer.copy }}</p>
          <strong>{{ offer.code }}</strong>
          <small>{{ offer.terms }}</small>
        </article>
      </section>

      <section class="product-zone">
        <div class="section-head">
          <p>Live Catalog</p>
          <h2>The current sale edit</h2>
        </div>
        <div v-if="status === 'pending'" class="state-card" role="status" aria-live="polite" aria-busy="true">
          <p>Loading sale pieces…</p>
        </div>
        <div v-else-if="error" class="state-card" role="alert" aria-live="assertive">
          <UIcon name="i-lucide-cloud-alert" />
          <h3>Sale catalog unavailable</h3>
          <p>The product request did not complete. Retry when the service is available.</p>
          <button type="button" @click="refresh()">Retry</button>
        </div>
        <div v-else-if="activeProducts.length === 0" class="state-card" aria-live="polite">
          <UIcon name="i-lucide-tag" />
          <h3>No sale products today</h3>
          <p>When the catalog marks a piece for sale, it will appear here.</p>
          <NuxtLink to="/collections/shop">Browse all</NuxtLink>
        </div>
        <template v-else>
          <div class="product-grid">
            <ProductCard v-for="product in activeProducts.slice(0, 8)" :key="product.id" :product="product" />
          </div>
          <p class="zone-note">Prices and availability update directly from the product API.</p>
        </template>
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
  margin: 0 auto;
  padding: clamp(72px, 11vw, 150px) 0 clamp(48px, 7vw, 96px);
}

.masthead-kicker,
.section-head p,
.offer-card span,
.zone-note {
  margin: 0;
  color: var(--store-wine);
  font-family: 'DM Mono', monospace;
  font-size: 10px;
  letter-spacing: .18em;
  text-transform: uppercase;
}

.page-masthead h1,
.offer-card h2,
.section-head h2,
.state-card h3 {
  margin: 0;
  font-family: 'Playfair Display', Georgia, serif;
  font-weight: 500;
  letter-spacing: -.028em;
  line-height: .98;
}

.page-masthead h1 {
  max-width: 720px;
  margin-top: 28px;
  font-size: clamp(56px, 8vw, 116px);
}

.masthead-lede {
  max-width: 480px;
  margin: 30px 0 0;
  color: var(--store-muted);
  font-size: 18px;
  line-height: 1.7;
}

.offer-grid,
.product-grid {
  width: min(100% - clamp(32px, 8vw, 128px), 1200px);
  margin-inline: auto;
}

.offer-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 24px;
  padding-bottom: clamp(72px, 10vw, 130px);
}

.offer-card {
  min-height: 320px;
  display: flex;
  flex-direction: column;
  justify-content: space-between;
  padding: clamp(24px, 3vw, 44px);
  border: 1px solid var(--store-line);
  background: var(--store-linen);
}

.offer-card h2 {
  max-width: 280px;
  margin-top: 26px;
  font-size: clamp(30px, 3.4vw, 46px);
}

.offer-card p,
.offer-card small {
  margin: 12px 0 0;
  color: var(--store-muted);
  line-height: 1.65;
}

.offer-card strong {
  align-self: flex-start;
  margin-top: 24px;
  padding: 8px 14px;
  color: var(--store-paper);
  background: var(--store-wine);
  font-family: 'DM Mono', monospace;
  font-size: 12px;
  letter-spacing: .1em;
}

.offer-card small {
  margin-top: 10px;
  font-size: 13px;
}

.product-zone {
  padding-bottom: clamp(90px, 12vw, 170px);
}

.section-head {
  width: min(100% - clamp(32px, 8vw, 128px), 1200px);
  margin-inline: auto;
  display: flex;
  align-items: flex-end;
  justify-content: space-between;
  gap: 32px;
  margin-bottom: 40px;
}

.section-head h2 {
  max-width: 540px;
  font-size: clamp(34px, 4.2vw, 58px);
}

.product-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: clamp(18px, 2.4vw, 32px);
}

.zone-note {
  margin: 26px auto 0;
  width: min(100% - clamp(32px, 8vw, 128px), 1200px);
}

.state-card {
  width: min(100% - clamp(32px, 8vw, 128px), 1200px);
  margin-inline: auto;
  min-height: 180px;
  display: grid;
  place-content: center;
  gap: 10px;
  padding: 36px;
  border: 1px solid var(--store-line);
  background: rgba(255, 255, 255, .58);
  text-align: center;
}

.state-card .iconify {
  justify-self: center;
  width: 24px;
  height: 24px;
  color: var(--store-wine);
}

.state-card h3 {
  font-size: clamp(22px, 2.5vw, 32px);
}

.state-card p {
  max-width: 420px;
  margin: 0;
  color: var(--store-muted);
}

.state-card button,
.state-card a {
  justify-self: center;
  min-width: 122px;
  min-height: 44px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  padding: 0 18px;
  border: 1px solid var(--store-ink);
  color: var(--store-ink);
  background: transparent;
  font-family: 'DM Mono', monospace;
  font-size: 10px;
  letter-spacing: .08em;
  text-decoration: none;
  text-transform: uppercase;
  transition: color .2s ease, background .2s ease;
}

.state-card button:hover,
.state-card a:hover {
  color: var(--store-paper);
  background: var(--store-ink);
}

.state-card button:focus-visible,
.state-card a:focus-visible {
  outline: 2px solid var(--store-wine);
  outline-offset: 3px;
}

@media (max-width: 960px) {
  .product-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}

@media (max-width: 700px) {
  .offer-grid,
  .section-head {
    display: block;
  }

  .section-head {
    margin-bottom: 30px;
  }
}
</style>
