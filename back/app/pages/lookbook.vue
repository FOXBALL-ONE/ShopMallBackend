<script setup lang="ts">
import { computed } from 'vue'
import type { CatalogProduct } from '~/data/catalog'
import type { HomeRecommendationResponse } from '~/types/home-recommendation'
import { catalogImages } from '~/utils/catalog-images'

type LookGroup = {
  group_id: number
  code: string
  title: string
  subtitle: string
  image_url: string
  products: CatalogProduct[]
}

const http = useHttp()
const recommendationApi = useHomeRecommendationApi()
const { formatMoney } = useStorefrontI18n()

const {
  data: lookGroups,
  status: lookStatus,
  error: lookError,
  refresh: refreshLooks,
} = await useAsyncData<LookGroup[]>(
  'other-lookbook-groups',
  async () => {
    const response = await http.get<{ list: LookGroup[] }>('/lookbook/groups')
    return response.list ?? []
  },
  { default: () => [] },
)

const {
  data: recommendations,
  status: recommendationStatus,
  error: recommendationError,
  refresh: refreshRecommendations,
} = await useAsyncData<HomeRecommendationResponse['sections']>(
  'other-lookbook-recommendations',
  async () => (await recommendationApi.current()).sections,
  { default: () => [] },
)

const realProducts = computed<CatalogProduct[]>(() => recommendations.value
  .flatMap(section => section.groups.flatMap(group => group.products))
  .filter((product, index, products) => products.findIndex(item => item.id === product.id) === index)
  .slice(0, 12))

const activeGroups = computed<LookGroup[]>(() => lookGroups.value.length > 0 ? lookGroups.value : [{
  group_id: 0,
  code: 'live_catalog',
  title: 'The live edit',
  subtitle: 'Configured groups are unavailable; this page displays products returned by the recommendation API.',
  image_url: '',
  products: realProducts.value.slice(0, 6),
}])

const mergedProducts = computed<CatalogProduct[]>(() => {
  const groupProducts = lookGroups.value.flatMap(group => group.products)
  const ids = new Set(groupProducts.map(product => product.id))
  return [...groupProducts, ...realProducts.value.filter(product => !ids.has(product.id))].slice(0, 18)
})

const displayProducts = computed<CatalogProduct[]>(() =>
  lookGroups.value.length > 0 ? mergedProducts.value : realProducts.value)

const catalogPending = computed(() => recommendationStatus.value === 'pending')

async function refreshAll() {
  if (lookError.value) await refreshLooks()
  if (recommendationError.value) await refreshRecommendations()
}

function productImage(product: CatalogProduct) {
  return catalogImages(product)[0]?.url ?? ''
}

useHead(() => ({
  title: 'Lookbook — Pelissa',
  meta: [{ name: 'description', content: 'An editorial lookbook connected to recommendation groups and real catalog products.' }],
}))
</script>

<template>
  <div class="editorial-page">
    <StoreHeader />
    <main :aria-busy="lookStatus === 'pending' || catalogPending">
      <section class="page-masthead">
        <p class="masthead-kicker">Operations / Editorial</p>
        <h1>Fit as a<br>sequence.</h1>
        <p class="masthead-lede">Looks are arranged in scenes, then linked directly to live catalog products.</p>
      </section>

      <section class="look-zone">
        <div v-if="lookStatus === 'pending'" class="look-skeleton" role="status" aria-live="polite" aria-busy="true">
          <article v-for="index in 2" :key="index" aria-hidden="true" />
        </div>
        <div v-else-if="lookError && activeGroups.length === 0" class="look-state" role="alert" aria-live="assertive">
          <UIcon name="i-lucide-cloud-alert" />
          <h2>Lookbook unavailable</h2>
          <p>The editorial groups could not be loaded. Retry or browse the live catalog instead.</p>
          <div class="state-actions">
            <button type="button" @click="refreshLooks()">Retry</button>
            <NuxtLink to="/collections/shop">Browse catalog</NuxtLink>
          </div>
        </div>
        <template v-else>
          <article v-for="(look, lookIndex) in activeGroups" :key="look.group_id" class="look-scene" :class="{ alternate: lookIndex % 2 === 1 }">
            <div class="scene-media">
              <img v-if="look.image_url" :src="look.image_url" :alt="look.title" loading="lazy">
              <div v-else class="scene-placeholder" aria-hidden="true"><span>{{ String(lookIndex + 1).padStart(2, '0') }}</span></div>
            </div>
            <div class="scene-copy">
              <p>{{ look.code.replaceAll('_', ' ') }}</p>
              <h2>{{ look.title }}</h2>
              <span class="scene-line" />
              <p class="scene-subtitle">{{ look.subtitle }}</p>
              <div v-if="look.products.length" class="scene-products">
                <NuxtLink v-for="product in look.products.slice(0, 3)" :key="product.id" :to="`/product/${product.id}`">
                  <img v-if="productImage(product)" :src="productImage(product)" :alt="product.name" loading="lazy">
                  <strong>{{ product.name }}</strong>
                  <small>{{ formatMoney(product.price) }}</small>
                </NuxtLink>
              </div>
              <p v-else class="scene-empty">No products are attached to this scene.</p>
            </div>
          </article>
        </template>
      </section>

      <section class="piece-zone">
        <div class="section-head">
          <p>Index</p>
          <h2>Every piece<br>in the story.</h2>
        </div>
        <div v-if="catalogPending" class="piece-grid" aria-live="polite" aria-busy="true">
          <article v-for="index in 8" :key="index" class="piece-skeleton" aria-hidden="true" />
        </div>
        <div v-else-if="recommendationError && displayProducts.length === 0" class="look-state" role="alert" aria-live="assertive">
          <UIcon name="i-lucide-cloud-alert" />
          <h2>Products unavailable</h2>
          <p>The recommendation request did not complete.</p>
          <button type="button" @click="refreshAll()">Retry</button>
        </div>
        <div v-else-if="displayProducts.length === 0" class="look-state" aria-live="polite">
          <UIcon name="i-lucide-package-open" />
          <h2>No linked products yet</h2>
          <p>The current editorial plan has no publishable products.</p>
          <NuxtLink to="/collections/shop">Browse all pieces</NuxtLink>
        </div>
        <div v-else class="piece-grid">
          <NuxtLink v-for="product in displayProducts" :key="product.id" class="piece-card" :to="`/product/${product.id}`">
            <img v-if="productImage(product)" :src="productImage(product)" :alt="product.name" loading="lazy">
            <span v-else aria-hidden="true" />
            <strong>{{ product.name }}</strong>
            <small>{{ formatMoney(product.price) }}</small>
          </NuxtLink>
        </div>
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
  padding: clamp(72px, 11vw, 145px) 0 clamp(54px, 7vw, 100px);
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
  max-width: 720px;
  margin: 28px 0 0;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(56px, 8vw, 116px);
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

.look-zone,
.piece-zone,
.section-head {
  width: min(100% - clamp(32px, 8vw, 128px), 1200px);
  margin-inline: auto;
}

.look-zone {
  display: grid;
  gap: clamp(30px, 5vw, 80px);
  padding-bottom: clamp(80px, 11vw, 150px);
}

.look-scene {
  display: grid;
  grid-template-columns: minmax(0, .8fr) minmax(0, 1fr);
  border: 1px solid var(--store-line);
  background: rgba(255, 255, 255, .5);
}

.look-scene.alternate {
  grid-template-columns: minmax(0, 1fr) minmax(0, .8fr);
}

.look-scene.alternate .scene-media {
  order: 2;
}

.scene-media {
  min-height: 460px;
  background: var(--store-linen);
}

.scene-media img {
  width: 100%;
  height: 100%;
  object-fit: cover;
}

.scene-placeholder {
  height: 100%;
  display: grid;
  place-items: center;
  color: rgba(154, 64, 85, .22);
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(90px, 12vw, 170px);
}

.scene-copy {
  padding: clamp(28px, 4vw, 64px);
}

.scene-copy > p:first-child {
  margin: 0;
  color: var(--store-wine);
  font-family: 'DM Mono', monospace;
  font-size: 10px;
  letter-spacing: .18em;
  text-transform: uppercase;
}

.scene-copy h2 {
  margin: 20px 0 0;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(38px, 4.6vw, 66px);
  font-weight: 500;
  line-height: 1.02;
}

.scene-line {
  width: 68px;
  height: 1px;
  margin: 24px 0;
  display: block;
  background: var(--store-wine);
}

.scene-subtitle,
.scene-empty {
  max-width: 440px;
  margin: 0;
  color: var(--store-muted);
  line-height: 1.7;
}

.scene-products {
  margin-top: 32px;
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 16px;
}

.scene-products a,
.piece-card {
  color: inherit;
  text-decoration: none;
}

.scene-products img,
.piece-card img {
  width: 100%;
  aspect-ratio: .82;
  object-fit: cover;
  background: #e6d8d5;
}

.scene-products strong,
.piece-card strong {
  display: block;
  margin-top: 12px;
  font-weight: 500;
  line-height: 1.4;
}

.scene-products small,
.piece-card small {
  display: block;
  margin-top: 4px;
  color: var(--store-wine);
  font-family: 'DM Mono', monospace;
}

.look-skeleton article,
.piece-skeleton {
  border: 1px solid var(--store-line);
  background: linear-gradient(90deg, var(--store-linen), rgba(255, 255, 255, .72), var(--store-linen));
  animation: skeleton 1.5s ease-in-out infinite;
}

.look-skeleton {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 24px;
}

.look-skeleton article {
  min-height: 440px;
}

.look-state {
  min-height: 240px;
  display: grid;
  align-content: center;
  justify-items: center;
  gap: 12px;
  padding: 36px;
  border: 1px solid var(--store-line);
  background: rgba(255, 255, 255, .55);
  text-align: center;
}

.look-state .iconify {
  width: 24px;
  height: 24px;
  color: var(--store-wine);
}

.look-state h2 {
  margin: 0;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(26px, 3vw, 40px);
  font-weight: 500;
}

.look-state p {
  max-width: 420px;
  margin: 0;
  color: var(--store-muted);
}

.state-actions,
.look-state button,
.look-state a {
  justify-self: center;
}

.state-actions {
  display: flex;
  gap: 12px;
}

.look-state button,
.look-state a {
  min-height: 44px;
  display: inline-flex;
  align-items: center;
  padding: 0 18px;
  border: 1px solid var(--store-ink);
  color: var(--store-ink);
  background: transparent;
  font-family: 'DM Mono', monospace;
  font-size: 10px;
  letter-spacing: .08em;
  text-decoration: none;
  text-transform: uppercase;
}

.look-state button:hover,
.look-state a:hover {
  color: var(--store-paper);
  background: var(--store-ink);
}

.piece-zone {
  padding-bottom: clamp(90px, 12vw, 170px);
}

.section-head {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
  margin-bottom: 36px;
}

.section-head p {
  margin: 0;
  color: var(--store-wine);
  font-family: 'DM Mono', monospace;
  font-size: 10px;
  letter-spacing: .18em;
  text-transform: uppercase;
}

.section-head h2 {
  margin: 0;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(34px, 4.4vw, 62px);
  font-weight: 500;
  line-height: 1.03;
}

.piece-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: clamp(18px, 2.4vw, 30px);
}

.piece-skeleton {
  aspect-ratio: .82;
}

.look-scene:focus-within,
.scene-products a:focus-visible,
.piece-card:focus-visible {
  outline: 2px solid var(--store-wine);
  outline-offset: 4px;
}

.look-state button:focus-visible,
.look-state a:focus-visible {
  outline: 2px solid var(--store-wine);
  outline-offset: 3px;
}

@keyframes skeleton {
  0%, 100% { opacity: .72; }
  50% { opacity: 1; }
}

@media (max-width: 960px) {
  .look-scene,
  .look-scene.alternate,
  .look-skeleton,
  .section-head {
    grid-template-columns: 1fr;
  }

  .look-scene.alternate .scene-media,
  .scene-media {
    order: 0;
  }

  .piece-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
</style>
