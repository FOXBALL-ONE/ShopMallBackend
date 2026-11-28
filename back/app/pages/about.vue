<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useHttp } from '~/composables/useHttp'

interface BrandChapter {
  id: string
  title: string
  period: string
  paragraphs: string[]
}

interface BrandPillar {
  code: string
  title: string
  description: string
}

interface BrandStory {
  hero_title: string
  hero_subtitle: string
  manifesto: string
  updated_at: string | null
  chapters: BrandChapter[]
  pillars: BrandPillar[]
}

const http = useHttp()
const story = ref<BrandStory | null>(null)
const isLoading = ref(true)
const errorMessage = ref('')

const chapters = computed(() => story.value?.chapters ?? [])
const pillars = computed(() => story.value?.pillars ?? [])

async function loadStory() {
  isLoading.value = true
  errorMessage.value = ''
  try {
    story.value = await http.get<BrandStory>('/content/brand/story')
  } catch {
    story.value = null
    errorMessage.value = 'The brand record is temporarily unavailable.'
  } finally {
    isLoading.value = false
  }
}

onMounted(() => void loadStory())

useHead(() => ({
  title: 'About | Pelissa',
  meta: [{ name: 'description', content: 'A considered lingerie house shaped by fit, linen and quiet craft.' }]
}))
</script>

<template>
  <main class="store-page brand-page" aria-busy="isLoading">
    <StoreHeader />

    <section class="brand-hero">
      <div class="store-container brand-hero-inner">
        <p class="store-eyebrow">The house</p>
        <h1>{{ story?.hero_title || 'Soft structure, honest fit' }}</h1>
        <p class="brand-lede">{{ story?.hero_subtitle || 'International lingerie made from breathable linen, silk-edged lace and considered support.' }}</p>
        <nav class="brand-nav" aria-label="Brand sections">
          <a href="#manifesto">Manifesto</a>
          <a href="#history">History</a>
          <a href="#principles">Principles</a>
          <NuxtLink to="/journal">Journal</NuxtLink>
        </nav>
      </div>
      <div class="brand-hero-media" aria-hidden="true">
        <img src="/lingerie/hero-soft.jpg" alt="">
      </div>
    </section>

    <section class="store-container brand-section" aria-live="polite">
      <div class="brand-section-head">
        <p class="store-eyebrow">01 — Manifesto</p>
        <h2>Written with intention</h2>
      </div>
      <p v-if="story?.manifesto" class="brand-manifesto">{{ story.manifesto }}</p>
      <div v-else-if="isLoading" class="brand-state">
        <span class="brand-skeleton brand-skeleton-wide" />
        <span class="brand-skeleton" />
        <span class="brand-skeleton brand-skeleton-mid" />
      </div>
      <div v-else-if="errorMessage" class="brand-state error" role="alert">
        <UIcon name="i-lucide-circle-alert" />
        <span>{{ errorMessage }}</span>
        <button type="button" @click="loadStory">Retry</button>
      </div>
    </section>

    <section id="manifesto" class="store-container brand-section" aria-labelledby="brand-history-title">
      <div class="brand-section-head">
        <p class="store-eyebrow">02 — History</p>
        <h2 id="brand-history-title">A slow record</h2>
      </div>
      <div v-if="isLoading" class="brand-chapters">
        <div v-for="index in 2" :key="index" class="brand-chapter">
          <span class="brand-skeleton brand-skeleton-mid" />
          <span class="brand-skeleton" />
          <span class="brand-skeleton brand-skeleton-wide" />
        </div>
      </div>
      <div v-else-if="!chapters.length" class="brand-empty">
        <UIcon name="i-lucide-inbox" />
        <p>No brand chapters have been published yet.</p>
      </div>
      <div v-else class="brand-chapters">
        <article v-for="chapter in chapters" :key="chapter.id" class="brand-chapter">
          <p class="brand-period">{{ chapter.period }}</p>
          <h3>{{ chapter.title }}</h3>
          <p v-for="paragraph in chapter.paragraphs" :key="paragraph">{{ paragraph }}</p>
        </article>
      </div>
    </section>

    <section id="history" class="store-container brand-section principles" aria-labelledby="brand-principles-title">
      <div class="brand-section-head">
        <p class="store-eyebrow">03 — Principles</p>
        <h2 id="brand-principles-title">The fit standard</h2>
      </div>
      <div v-if="isLoading" class="brand-pillars">
        <div v-for="index in 3" :key="index" class="brand-pillar">
          <span class="brand-skeleton brand-skeleton-mid" />
          <span class="brand-skeleton" />
        </div>
      </div>
      <div v-else-if="!pillars.length" class="brand-empty">
        <UIcon name="i-lucide-inbox" />
        <p>No principles are available right now.</p>
      </div>
      <div v-else class="brand-pillars">
        <article v-for="pillar in pillars" :key="pillar.code" class="brand-pillar">
          <span>{{ pillar.code }}</span>
          <h3>{{ pillar.title }}</h3>
          <p>{{ pillar.description }}</p>
        </article>
      </div>
    </section>

    <section id="principles" class="brand-closing">
      <div class="store-container">
        <p class="store-eyebrow">Continue</p>
        <h2>Read the journal</h2>
        <NuxtLink to="/journal">Open journal <UIcon name="i-lucide-arrow-right" /></NuxtLink>
      </div>
    </section>

    <StoreFooter />
  </main>
</template>

<style scoped>
.brand-hero { position: relative; padding: clamp(68px, 8vw, 138px) 0; background: var(--store-linen); }
.brand-hero-inner { position: relative; z-index: 1; max-width: 820px; }
.brand-hero-inner h1 { max-width: 760px; margin: 0; color: var(--store-wine-dark); font-family: 'Playfair Display', Georgia, serif; font-size: clamp(52px, 7vw, 102px); font-weight: 500; letter-spacing: -.05em; line-height: .95; }
.brand-lede { max-width: 580px; margin: 26px 0 0; color: var(--store-muted); font-size: clamp(15px, 1.3vw, 18px); line-height: 1.75; }
.brand-nav { display: flex; flex-wrap: wrap; gap: 22px; margin-top: 42px; }
.brand-nav a { color: var(--store-ink); font-family: 'DM Mono', monospace; font-size: 10px; letter-spacing: .08em; text-decoration: none; text-transform: uppercase; }
.brand-nav a:hover { color: var(--store-wine); }
.brand-hero-media { position: absolute; inset: 0 0 0 58%; overflow: hidden; }
.brand-hero-media img { width: 100%; height: 100%; object-fit: cover; object-position: center 35%; opacity: .42; mix-blend-mode: multiply; }
.brand-section { padding-top: clamp(64px, 8vw, 128px); }
.brand-section.principles { scroll-margin-top: 40px; }
.brand-section-head { display: grid; gap: 10px; max-width: 620px; }
.brand-section-head h2 { margin: 0; color: var(--store-ink); font-family: 'Playfair Display', Georgia, serif; font-size: clamp(34px, 4vw, 54px); font-weight: 500; letter-spacing: -.04em; line-height: 1; }
.brand-manifesto { max-width: 740px; margin: 36px 0 0; color: var(--store-muted); font-family: 'Playfair Display', Georgia, serif; font-size: clamp(20px, 2vw, 28px); line-height: 1.5; }
.brand-section-head::after { content: ''; margin-top: 30px; border-bottom: 1px solid var(--store-line); }
.brand-chapters { display: grid; gap: clamp(38px, 5vw, 62px); margin-top: 42px; }
.brand-chapter { display: grid; grid-template-columns: minmax(120px, .35fr) minmax(0, 1fr); gap: 34px; padding-bottom: 38px; border-bottom: 1px solid var(--store-line); }
.brand-chapter:last-child { border-bottom: 0; padding-bottom: 0; }
.brand-period { margin: 0; color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 10px; letter-spacing: .08em; text-transform: uppercase; }
.brand-chapter h3 { grid-column: 1 / -1; margin: 0; color: var(--store-ink); font-family: 'Playfair Display', Georgia, serif; font-size: clamp(26px, 3vw, 38px); font-weight: 500; letter-spacing: -.03em; line-height: 1; }
.brand-chapter h3 ~ p { grid-column: 2; }
.brand-chapter p:not(.brand-period) { margin: 0 0 16px; color: var(--store-muted); font-size: 14px; line-height: 1.8; }
.brand-pillars { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 14px; margin-top: 42px; }
.brand-pillar { min-height: 220px; padding: 28px; border: 1px solid var(--store-line); background: rgba(255,255,255,.52); }
.brand-pillar span { color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 9px; }
.brand-pillar h3 { margin: 34px 0 10px; color: var(--store-ink); font-family: 'Playfair Display', Georgia, serif; font-size: 27px; font-weight: 500; }
.brand-pillar p { margin: 0; color: var(--store-muted); font-size: 13px; line-height: 1.7; }
.brand-closing { margin-top: clamp(64px, 8vw, 128px); padding: clamp(52px, 6vw, 88px) 0; color: var(--store-paper); background: var(--store-wine); }
.brand-closing h2 { margin: 0; font-family: 'Playfair Display', Georgia, serif; font-size: clamp(38px, 4.6vw, 68px); font-weight: 500; letter-spacing: -.04em; line-height: 1; }
.brand-closing a { display: inline-flex; align-items: center; gap: 9px; margin-top: 30px; color: var(--store-paper); font-family: 'DM Mono', monospace; font-size: 10px; letter-spacing: .08em; text-decoration: none; text-transform: uppercase; }
.brand-closing a:hover { color: #fff; }
.brand-closing .iconify { width: 15px; height: 15px; }
.brand-state { display: grid; min-height: 180px; align-content: center; gap: 10px; margin-top: 34px; }
.brand-skeleton { height: 18px; background: linear-gradient(90deg, rgba(154,64,85,.1), rgba(154,64,85,.2), rgba(154,64,85,.1)); animation: brand-shimmer 1.3s ease-in-out infinite; }
.brand-skeleton-wide { width: min(100%, 740px); }
.brand-skeleton-mid { width: min(100%, 480px); }
.brand-state.error { min-height: 140px; padding: 20px; color: var(--store-wine-dark); background: #f7e9e7; }
.brand-state.error span { flex: 1; }
.brand-state.error button { min-height: 34px; padding: 0 12px; border: 1px solid var(--store-wine-dark); color: var(--store-wine-dark); background: transparent; cursor: pointer; font-family: 'DM Mono', monospace; font-size: 9px; text-transform: uppercase; }
.brand-state.error button:hover { color: #fff; background: var(--store-wine-dark); }
.brand-state.error .iconify { width: 18px; height: 18px; }
.brand-empty { display: flex; align-items: center; gap: 10px; min-height: 180px; color: var(--store-muted); }
.brand-empty .iconify { width: 18px; height: 18px; color: var(--store-wine); }
@keyframes brand-shimmer { 50% { opacity: .45; } }
.brand-page :deep(a:focus-visible), .brand-page :deep(button:focus-visible) { outline: 2px solid var(--store-wine); outline-offset: 2px; }
@media (max-width: 820px) { .brand-hero { padding-right: 26%; } .brand-hero-media { inset: auto 0 0 72%; } .brand-chapter { grid-template-columns: 1fr; gap: 12px; } .brand-chapter h3, .brand-chapter h3 ~ p { grid-column: auto; } .brand-pillars { grid-template-columns: 1fr; } .brand-section.principles, #manifesto, #history, #principles { scroll-margin-top: 20px; } }
@media (prefers-reduced-motion: reduce) { .brand-skeleton { animation: none; } }
</style>
