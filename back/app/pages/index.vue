<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import type { HomeRecommendationSection } from '~/types/home-recommendation'
import { catalogImages } from '~/utils/catalog-images'

const HERO_CAROUSEL_CODE = 'hero_carousel'
const HERO_CAROUSEL_MAX_ITEMS = 8

const {
  data: homePayload,
  status: recommendationStatus,
  error: recommendationError,
  refresh: refreshRecommendations,
} = await useAsyncData('other-home-one-recommendations', () => useHomeRecommendationApi().current(), {
  default: () => ({
    plan_id: null,
    plan_version: 0,
    request_id: '',
    generated_at: '',
    expires_at: '',
    fallback: true,
    categories_configured: false,
    categories: [],
    sections: [],
  }),
})
const {
  data: catalogCategories,
  status: categoryStatus,
  error: categoryError,
  refresh: refreshCategories,
} = await useCatalogCategories()
const { catalogCategoryName, t } = useStorefrontI18n()
const router = useRouter()

type OtherHeroSlide = {
  id: number
  eyebrow: string
  title: string
  copy: string
  image: string
  alt: string
  position: string
  to: string
}

const editorialSections = computed(() => homePayload.value.sections
  .filter(section => section.code !== HERO_CAROUSEL_CODE)
  .filter(section => section.groups.some(group => group.products.length > 0)))
const heroProducts = computed(() => {
  const configured = homePayload.value.sections.find(section => section.code === HERO_CAROUSEL_CODE)?.groups[0]?.products ?? []
  const fallback = homePayload.value.sections
    .filter(section => section.code !== HERO_CAROUSEL_CODE)
    .flatMap(section => section.groups.flatMap(group => group.products))
  const toSlides = (products: typeof configured) => {
    const seen = new Set<number>()
    return products.flatMap(product => {
      const images = catalogImages(product)
      const imageIndex = images.findIndex(image => image.url.trim())
      const image = images[imageIndex]
      if (!image || seen.has(product.id)) return []
      seen.add(product.id)
      return [{ product, image, imageIndex }]
    }).slice(0, HERO_CAROUSEL_MAX_ITEMS)
  }
  const configuredSlides = toSlides(configured)
  return configuredSlides.length ? configuredSlides : toSlides(fallback)
})
const heroSlides = computed<OtherHeroSlide[]>(() => heroProducts.value.map(({ product, image, imageIndex }) => {
  return {
    id: product.id,
    eyebrow: product.badge?.trim() || (product.is_sale ? t('productCard.sale') : product.is_new ? t('productCard.new') : 'ISSUE 01'),
    title: product.name,
    copy: product.description.trim() || product.highlight[0] || t('home.featuredFallback'),
    image: image.url,
    alt: image.alt_text?.trim() || product.name,
    position: product.image_positions?.[imageIndex] || 'center 38%',
    to: `/product/${product.id}`,
  }
}))
const activeHeroIndex = ref(0)
const activeHero = computed(() => heroSlides.value[activeHeroIndex.value] ?? null)
const categoryLinks = computed(() => {
  if (homePayload.value.categories_configured) {
    return homePayload.value.categories.map(category => ({
      id: category.category_id,
      name: catalogCategoryName(category.code, category.name),
      code: category.code,
      image: category.image_url,
      alt: category.alt_text?.trim() || catalogCategoryName(category.code, category.name),
    }))
  }
  return catalogCategories.value.filter(category => category.parent_id === null).map(category => ({
    id: category.id,
    name: catalogCategoryName(category.code, category.name),
    code: category.code,
    image: '',
    alt: catalogCategoryName(category.code, category.name),
  }))
})
const showCategorySkeleton = computed(() => !homePayload.value.categories_configured && categoryStatus.value === 'pending')
const showCategoryError = computed(() => !homePayload.value.categories_configured && categoryStatus.value !== 'pending' && Boolean(categoryError.value))
const searchQuery = ref('')
let carouselTimer: ReturnType<typeof setInterval> | undefined

function showSlide(index: number) {
  activeHeroIndex.value = index
}

function stepHero(direction: -1 | 1) {
  if (heroSlides.value.length < 2) return
  activeHeroIndex.value = (activeHeroIndex.value + direction + heroSlides.value.length) % heroSlides.value.length
}

function restartHeroTimer() {
  if (carouselTimer) clearInterval(carouselTimer)
  carouselTimer = heroSlides.value.length > 1 ? setInterval(() => stepHero(1), 9000) : undefined
}

async function submitSearch() {
  const query = searchQuery.value.trim()
  await router.push({ path: '/search', query: query ? { q: query } : {} })
}

useHead(() => ({
  title: 'Aysia Atelier — Quiet Desire',
  meta: [{ name: 'description', content: 'A curated lingerie and swim editorial built from the live home recommendation plan.' }],
}))

watch(() => heroSlides.value.length, () => {
  if (activeHeroIndex.value >= heroSlides.value.length) activeHeroIndex.value = 0
  if (import.meta.client) restartHeroTimer()
}, { immediate: true })

onMounted(() => {
  if (typeof IntersectionObserver === 'undefined') return
  const observer = new IntersectionObserver((entries) => {
    entries.forEach((entry) => {
      if (entry.isIntersecting) entry.target.classList.add('is-visible')
    })
  }, { threshold: .18 })
  document.querySelectorAll('.other-home-one [data-reveal]').forEach((element) => {
    observer.observe(element)
  })
})

onBeforeUnmount(() => {
  if (carouselTimer) clearInterval(carouselTimer)
})
</script>

<template>
  <div class="other-home-one">
    <StoreHeader />
    <main>
      <section class="magazine-hero" :aria-busy="recommendationStatus === 'pending'">
        <div class="hero-frame">
          <div class="hero-index">
            <span>01</span>
            <strong>Atelier</strong>
          </div>
          <div class="hero-copy">
            <p class="hero-kicker">Intimates in slow motion</p>
            <h1>Quiet desire,<br>precisely cut.</h1>
            <p class="hero-lede">A live edit of pieces selected by the storefront recommendation engine, arranged like a printed collection.</p>
            <form class="hero-search" role="search" @submit.prevent="submitSearch">
              <label class="sr-only" for="other-home-one-search">Search pieces</label>
              <input id="other-home-one-search" v-model="searchQuery" type="search" maxlength="200" placeholder="Lace, soft cups, swim…">
              <button type="submit" aria-label="Search"><UIcon name="i-lucide-arrow-right" /></button>
            </form>
          </div>
          <div class="hero-stage">
            <div v-if="recommendationStatus === 'pending'" class="hero-skeleton" aria-live="polite" aria-busy="true" role="status">
              <p>Loading the current edit</p>
            </div>
            <div v-else-if="recommendationError" class="hero-state" role="alert" aria-live="assertive">
              <UIcon name="i-lucide-cloud-alert" />
              <h2>Recommendations unavailable</h2>
              <p>The edit could not be loaded. Retry when the service is available.</p>
              <button type="button" @click="refreshRecommendations()">Retry</button>
            </div>
            <div v-else-if="!activeHero" class="hero-state" aria-live="polite">
              <UIcon name="i-lucide-package-open" />
              <h2>No featured pieces yet</h2>
              <p>The configured edit has no publishable products.</p>
              <NuxtLink to="/collections/shop">Browse all</NuxtLink>
            </div>
            <NuxtLink v-else :key="activeHero.id" class="hero-media" :to="activeHero.to">
              <img :src="activeHero.image" :alt="activeHero.alt" :style="{ objectPosition: activeHero.position }">
              <div class="hero-caption">
                <span>{{ activeHero.eyebrow }}</span>
                <strong>{{ activeHero.title }}</strong>
                <p>{{ activeHero.copy }}</p>
              </div>
            </NuxtLink>
            <div v-if="heroSlides.length > 1 && activeHero" class="hero-controls">
              <button type="button" aria-label="Previous product" @click="stepHero(-1)"><UIcon name="i-lucide-arrow-left" /></button>
              <div class="hero-dots" role="tablist" aria-label="Featured products">
                <button
                  v-for="(slide, index) in heroSlides"
                  :key="slide.id"
                  type="button"
                  role="tab"
                  :class="{ active: index === activeHeroIndex }"
                  :aria-selected="index === activeHeroIndex"
                  :aria-label="`Show ${slide.title}`"
                  @click="showSlide(index)"
                />
              </div>
              <button type="button" aria-label="Next product" @click="stepHero(1)"><UIcon name="i-lucide-arrow-right" /></button>
            </div>
          </div>
        </div>
      </section>

      <section class="category-index" data-reveal>
        <div class="section-head">
          <p>Chapters</p>
          <h2>Every category, as a page turn.</h2>
        </div>
        <div class="category-rail" aria-live="polite" :aria-busy="showCategorySkeleton">
          <template v-if="showCategorySkeleton">
            <div v-for="index in 5" :key="index" class="category-skeleton" aria-hidden="true"><span /><strong /></div>
          </template>
          <div v-else-if="showCategoryError" class="rail-state" role="alert">
            <UIcon name="i-lucide-cloud-alert" />
            <p>Categories could not be loaded.</p>
            <button type="button" @click="refreshCategories()">Retry</button>
          </div>
          <template v-else>
            <NuxtLink v-for="(category, index) in categoryLinks" :key="category.id" class="category-page" :to="`/collections/${category.code}`">
              <span class="category-number">{{ String(index + 1).padStart(2, '0') }}</span>
              <span v-if="category.image" class="category-image-wrap"><img :src="category.image" :alt="category.alt" loading="lazy"></span>
              <span v-else class="category-image-wrap category-placeholder">{{ category.name.slice(0, 1) }}</span>
              <strong>{{ category.name }}</strong>
              <UIcon name="i-lucide-arrow-up-right" />
            </NuxtLink>
          </template>
          <div v-if="!showCategorySkeleton && !showCategoryError && categoryLinks.length === 0" class="rail-state">
            <UIcon name="i-lucide-folder-open" />
            <p>No active categories are configured.</p>
          </div>
        </div>
      </section>

      <section v-if="recommendationStatus === 'pending'" class="edit-area">
        <div class="section-head">
          <p>The Edit</p>
          <h2>Curated recommendation floors</h2>
        </div>
        <div class="edit-grid" aria-live="polite" aria-busy="true">
          <article v-for="index in 8" :key="index" class="edit-skeleton" aria-hidden="true"><span /><strong /><small /></article>
        </div>
      </section>
      <div v-else-if="recommendationError" class="edit-area">
        <div class="rail-state edit-state" role="alert">
          <UIcon name="i-lucide-cloud-alert" />
          <h2>Recommendations unavailable</h2>
          <button type="button" @click="refreshRecommendations()">Retry</button>
        </div>
      </div>
      <template v-else-if="editorialSections.length">
        <HomeRecommendationSection
          v-for="(section, index) in editorialSections"
          :key="section.code"
          :section="section"
          :eager="index === 0"
        />
      </template>
      <section v-else class="edit-area">
        <div class="rail-state edit-state" aria-live="polite">
          <UIcon name="i-lucide-package-open" />
          <h2>No recommendation sections</h2>
          <p>The recommendation plan has no sections with products.</p>
          <NuxtLink to="/collections/shop">Browse all pieces</NuxtLink>
        </div>
      </section>

      <section class="closing" data-reveal>
        <div class="closing-copy">
          <p>Issue 01</p>
          <h2>Where restraint becomes intimacy.</h2>
          <p class="closing-lede">Browse the catalog directly, or follow one of the configured recommendation sections above.</p>
          <div class="closing-actions">
            <NuxtLink class="dark-link" to="/collections/shop">Open catalog <UIcon name="i-lucide-arrow-right" /></NuxtLink>
            <NuxtLink class="line-link" to="/search">Search the archive <UIcon name="i-lucide-arrow-up-right" /></NuxtLink>
          </div>
        </div>
      </section>
    </main>
    <StoreFooter />
  </div>
</template>

<style scoped>
.other-home-one main {
  color: var(--store-ink);
  background: var(--store-paper);
}

.magazine-hero {
  min-height: min(92vh, 860px);
  padding: clamp(24px, 4vw, 52px) clamp(16px, 4vw, 64px);
  background:
    radial-gradient(circle at 82% 8%, rgba(124, 21, 43, .08), transparent 34%),
    var(--store-paper);
}

.hero-frame {
  min-height: min(84vh, 760px);
  display: grid;
  grid-template-columns: 82px minmax(0, .72fr) minmax(0, 1fr);
  align-items: stretch;
  gap: clamp(20px, 4vw, 56px);
  border: 1px solid rgba(36, 29, 33, .12);
  background: rgba(255, 255, 255, .36);
}

.hero-index {
  display: grid;
  grid-template-rows: auto 1fr;
  gap: 16px;
  padding: 24px 0;
  border-right: 1px solid var(--store-line);
  writing-mode: vertical-rl;
}

.hero-index span,
.hero-index strong {
  font-family: 'DM Mono', monospace;
  font-size: 10px;
  letter-spacing: .22em;
  text-transform: uppercase;
}

.hero-index span {
  color: var(--store-wine);
}

.hero-copy {
  align-self: center;
  padding: clamp(24px, 4vw, 58px);
}

.hero-kicker,
.section-head p,
.closing-copy p:first-child {
  color: var(--store-wine);
  font-family: 'DM Mono', monospace;
  font-size: 10px;
  letter-spacing: .18em;
  text-transform: uppercase;
}

.hero-copy h1 {
  max-width: 520px;
  margin: 26px 0 0;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(52px, 6vw, 88px);
  font-weight: 500;
  letter-spacing: -.05em;
  line-height: .92;
}

.hero-lede {
  max-width: 410px;
  margin: 28px 0 34px;
  color: var(--store-muted);
  font-size: 14px;
  line-height: 1.7;
}

.hero-search {
  position: relative;
  width: min(100%, 310px);
}

.hero-search input {
  width: 100%;
  height: 54px;
  padding: 0 52px 0 18px;
  border: 1px solid rgba(36, 29, 33, .22);
  background: rgba(255, 255, 255, .76);
}

.hero-search button {
  position: absolute;
  top: 0;
  right: 0;
  width: 52px;
  height: 54px;
  display: grid;
  place-items: center;
  border: 0;
  color: var(--store-wine);
  background: transparent;
  cursor: pointer;
}

.hero-stage {
  position: relative;
  min-width: 0;
  display: grid;
}

.hero-media,
.hero-skeleton,
.hero-state {
  grid-area: 1 / 1;
}

.hero-media {
  position: relative;
  display: block;
  overflow: hidden;
  margin: clamp(18px, 2vw, 38px);
  background: var(--store-linen);
}

.hero-media img {
  width: 100%;
  height: 100%;
  min-height: min(64vh, 590px);
  display: block;
  object-fit: cover;
  transition: transform .9s cubic-bezier(.2, .6, .2, 1);
}

.hero-media:hover img {
  transform: scale(1.025);
}

.hero-media::after {
  position: absolute;
  inset: 0;
  background: linear-gradient(180deg, rgba(20, 10, 14, .05) 34%, rgba(20, 10, 14, .73));
  content: '';
}

.hero-caption {
  position: absolute;
  z-index: 1;
  right: clamp(18px, 3vw, 42px);
  bottom: clamp(18px, 3vw, 42px);
  max-width: min(430px, 82%);
  color: #fff;
}

.hero-caption span {
  font-family: 'DM Mono', monospace;
  font-size: 9px;
  letter-spacing: .14em;
  text-transform: uppercase;
}

.hero-caption strong {
  display: block;
  margin-top: 11px;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(25px, 2.3vw, 37px);
  font-weight: 500;
  line-height: 1;
}

.hero-caption p {
  display: -webkit-box;
  overflow: hidden;
  margin: 12px 0 0;
  color: rgba(255, 255, 255, .78);
  font-size: 12px;
  line-height: 1.55;
  -webkit-box-orient: vertical;
  -webkit-line-clamp: 2;
}

.hero-controls {
  position: absolute;
  right: 0;
  bottom: -52px;
  left: 0;
  z-index: 2;
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 14px;
}

.hero-controls > button {
  width: 36px;
  height: 36px;
  display: grid;
  place-items: center;
  border: 1px solid rgba(36, 29, 33, .22);
  border-radius: 50%;
  background: var(--store-paper);
  cursor: pointer;
}

.hero-dots {
  display: flex;
  gap: 8px;
}

.hero-dots button {
  width: 24px;
  height: 3px;
  padding: 0;
  border: 0;
  background: rgba(36, 29, 33, .18);
  cursor: pointer;
}

.hero-dots button.active {
  background: var(--store-wine);
}

.hero-skeleton,
.hero-state {
  align-self: center;
  justify-self: center;
  width: min(420px, 82%);
  min-height: 220px;
  display: grid;
  place-items: center;
  align-content: center;
  gap: 10px;
  padding: 34px;
  border-top: 1px solid var(--store-line);
  border-bottom: 1px solid var(--store-line);
  text-align: center;
}

.hero-skeleton p {
  margin: 0;
  color: var(--store-muted);
  font-family: 'DM Mono', monospace;
  font-size: 10px;
  letter-spacing: .1em;
  text-transform: uppercase;
  animation: soft-pulse 1.15s ease-in-out infinite alternate;
}

.hero-state .iconify {
  width: 26px;
  height: 26px;
  color: var(--store-wine);
}

.hero-state h2,
.hero-state p {
  margin: 0;
}

.hero-state h2 {
  font-family: 'Playfair Display', Georgia, serif;
  font-size: 25px;
  font-weight: 500;
}

.hero-state button,
.hero-state a,
.rail-state button,
.rail-state a {
  min-height: 38px;
  display: inline-flex;
  align-items: center;
  padding: 0 14px;
  border: 1px solid var(--store-ink);
  color: var(--store-ink);
  background: transparent;
  font-family: 'DM Mono', monospace;
  font-size: 9px;
  text-transform: uppercase;
  cursor: pointer;
  text-decoration: none;
}

.category-index {
  padding: clamp(92px, 11vw, 158px) clamp(16px, 4vw, 64px);
}

.section-head {
  max-width: 720px;
  margin: 0 auto;
  text-align: center;
}

.section-head h2 {
  margin: 15px 0 0;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(38px, 4.6vw, 68px);
  font-weight: 500;
  letter-spacing: -.04em;
  line-height: .98;
}

.category-rail {
  display: grid;
  grid-template-columns: repeat(5, minmax(0, 1fr));
  gap: 16px;
  margin-top: clamp(42px, 5vw, 72px);
}

.category-page {
  position: relative;
  min-width: 0;
  padding: 16px;
  border: 1px solid rgba(36, 29, 33, .12);
  color: inherit;
  background: rgba(255, 255, 255, .54);
  text-decoration: none;
  transition: transform .25s ease, box-shadow .25s ease;
}

.category-page:hover {
  transform: translateY(-5px);
  box-shadow: 0 18px 45px rgba(70, 34, 44, .1);
}

.category-number {
  color: var(--store-wine);
  font-family: 'DM Mono', monospace;
  font-size: 9px;
  letter-spacing: .1em;
}

.category-image-wrap {
  aspect-ratio: .72;
  display: grid;
  place-items: center;
  overflow: hidden;
  margin-top: 14px;
  background: var(--store-linen);
}

.category-image-wrap img {
  width: 100%;
  height: 100%;
  display: block;
  object-fit: cover;
}

.category-placeholder {
  color: var(--store-plum);
  font-family: 'Playfair Display', Georgia, serif;
  font-size: 52px;
}

.category-page strong {
  display: block;
  margin-top: 15px;
  overflow: hidden;
  font-size: 14px;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.category-page .iconify {
  position: absolute;
  top: 16px;
  right: 16px;
  width: 16px;
  height: 16px;
  color: var(--store-wine);
}

.category-skeleton span {
  aspect-ratio: .72;
  display: block;
  background: rgba(223, 207, 210, .72);
  animation: soft-pulse 1.1s ease-in-out infinite alternate;
}

.category-skeleton strong {
  width: 70%;
  height: 13px;
  display: block;
  margin-top: 14px;
  background: rgba(223, 207, 210, .72);
}

.rail-state {
  min-height: 220px;
  grid-column: 1 / -1;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 12px;
  padding: 30px;
  border-top: 1px solid var(--store-line);
  border-bottom: 1px solid var(--store-line);
  color: var(--store-muted);
  text-align: center;
}

.rail-state .iconify {
  width: 25px;
  height: 25px;
  color: var(--store-wine);
}

.rail-state h2 {
  margin: 0;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: 24px;
}

.rail-state p {
  max-width: 430px;
  margin: 0;
  font-size: 13px;
  line-height: 1.6;
}

.edit-area {
  padding-bottom: clamp(84px, 9vw, 120px);
}

.edit-area .section-head {
  margin-top: 0;
}

.edit-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 18px;
  max-width: 1440px;
  margin: 42px auto 0;
  padding: 0 clamp(16px, 4vw, 64px);
}

.edit-skeleton span {
  aspect-ratio: .78;
  display: block;
  background: rgba(255, 255, 255, .72);
  animation: soft-pulse 1.1s ease-in-out infinite alternate;
}

.edit-skeleton strong,
.edit-skeleton small {
  height: 12px;
  display: block;
  margin-top: 14px;
  background: rgba(255, 255, 255, .72);
}

.edit-skeleton small {
  width: 40%;
}

.edit-state {
  max-width: 820px;
  margin: 44px auto 0;
  border-left: 1px solid var(--store-line);
  border-right: 1px solid var(--store-line);
}

.closing {
  padding: clamp(92px, 12vw, 164px) clamp(20px, 6vw, 92px);
  color: var(--store-paper);
  background: var(--store-plum);
}

.closing-copy {
  max-width: 760px;
}

.closing-copy h2 {
  max-width: 680px;
  margin: 22px 0 0;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(44px, 5.6vw, 84px);
  font-weight: 500;
  letter-spacing: -.045em;
  line-height: .92;
}

.closing-lede {
  max-width: 520px;
  margin: 26px 0 0;
  color: rgba(255, 255, 255, .76);
  font-size: 14px;
  line-height: 1.65;
}

.closing-actions {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 18px 26px;
  margin-top: 36px;
}

.dark-link {
  min-height: 46px;
  display: inline-flex;
  align-items: center;
  gap: 10px;
  padding: 0 20px;
  border: 1px solid #fff;
  color: var(--store-plum);
  background: #fff;
  font-family: 'DM Mono', monospace;
  font-size: 10px;
  text-decoration: none;
  text-transform: uppercase;
}

.dark-link:hover {
  color: #fff;
  background: transparent;
}

.line-link {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  padding-bottom: 4px;
  border-bottom: 1px solid currentColor;
  color: inherit;
  font-family: 'DM Mono', monospace;
  font-size: 10px;
  text-decoration: none;
  text-transform: uppercase;
}

.other-home-one [data-reveal] {
  opacity: 0;
  transform: translateY(24px);
  transition: opacity .7s ease, transform .7s ease;
}

.other-home-one [data-reveal].is-visible {
  opacity: 1;
  transform: translateY(0);
}

.hero-media:focus-visible,
.category-page:focus-visible,
.hero-search button:focus-visible,
.hero-controls button:focus-visible,
.hero-dots button:focus-visible,
.hero-state button:focus-visible,
.rail-state button:focus-visible,
.rail-state a:focus-visible,
.dark-link:focus-visible,
.line-link:focus-visible {
  outline: 2px solid var(--store-wine);
  outline-offset: 3px;
}

@keyframes soft-pulse {
  from { opacity: .5; }
  to { opacity: 1; }
}

@media (max-width: 920px) {
  .hero-frame {
    grid-template-columns: 1fr;
  }

  .hero-index {
    display: none;
  }

  .hero-stage {
    padding-bottom: 70px;
  }

  .category-rail {
    grid-template-columns: repeat(3, minmax(0, 1fr));
  }

  .edit-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}

@media (max-width: 620px) {
  .hero-copy {
    padding: 28px 20px;
  }

  .hero-media {
    margin: 20px;
  }

  .hero-media img {
    min-height: 420px;
  }

  .category-rail {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }

  .rail-state {
    align-items: flex-start;
    text-align: left;
  }
}
</style>
