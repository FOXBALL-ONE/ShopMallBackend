<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useHttp } from '~/composables/useHttp'

interface JournalBlock {
  type: 'paragraph' | 'quote' | 'image'
  text?: string
  caption?: string
  image_url?: string
  image_alt?: string
}

interface JournalArticle {
  slug: string
  title: string
  category: string
  excerpt: string
  published_at: string | null
  updated_at: string | null
  reading_minutes: number
  cover_image: string | null
  cover_alt: string | null
  blocks: JournalBlock[]
}

const http = useHttp()
const route = useRoute()
const article = ref<JournalArticle | null>(null)
const isLoading = ref(true)
const errorMessage = ref('')
const isNotFound = ref(false)
const blocks = computed(() => article.value?.blocks ?? [])
const slug = computed(() => Array.isArray(route.params.slug) ? route.params.slug[0] : route.params.slug)

async function loadArticle() {
  const currentSlug = slug.value
  if (!currentSlug) {
    isNotFound.value = true
    isLoading.value = false
    return
  }
  isLoading.value = true
  errorMessage.value = ''
  isNotFound.value = false
  try {
    article.value = await http.get<JournalArticle>(`/content/journal/${encodeURIComponent(currentSlug)}`)
  } catch (error: unknown) {
    const status = (error as { statusCode?: number, status?: number }).statusCode
      ?? (error as { status?: number }).status
    isNotFound.value = status === 404
    article.value = null
    errorMessage.value = isNotFound.value
      ? 'This journal entry does not exist.'
      : 'The journal entry is temporarily unavailable.'
  } finally {
    isLoading.value = false
  }
}

onMounted(() => void loadArticle())

function formatDate(value: string | null) {
  if (!value) return 'Unscheduled'
  const date = new Date(value)
  return Number.isNaN(date.getTime()) ? value : date.toLocaleDateString('en-US', { day: 'numeric', month: 'long', year: 'numeric' })
}

useHead(() => ({
  title: article.value?.title ? `${article.value.title} | Pelissa` : 'Journal | Pelissa',
  meta: [{ name: 'description', content: article.value?.excerpt || 'Editorial notes from Pelissa.' }]
}))
</script>

<template>
  <main class="store-page article-page" aria-busy="isLoading">
    <StoreHeader />

    <article class="article-shell">
      <div class="store-container">
        <NuxtLink class="article-back" to="/journal">Back to journal <UIcon name="i-lucide-arrow-left" /></NuxtLink>

        <div v-if="isLoading" class="article-loading" aria-live="polite">
          <span class="article-skeleton article-skeleton-title" />
          <span class="article-skeleton article-skeleton-line" />
          <span class="article-skeleton article-skeleton-line short" />
          <span class="article-cover article-cover-skeleton" />
        </div>

        <div v-else-if="errorMessage" class="article-state" :class="{ notfound: isNotFound }" role="alert" aria-live="polite">
          <UIcon :name="isNotFound ? 'i-lucide-search-x' : 'i-lucide-circle-alert'" />
          <h1>{{ errorMessage }}</h1>
          <p v-if="!isNotFound">You can try again or return to the complete journal.</p>
          <div class="article-actions">
            <button v-if="!isNotFound" type="button" @click="loadArticle">Retry</button>
            <NuxtLink to="/journal">Back to journal</NuxtLink>
          </div>
        </div>

        <template v-else-if="article">
          <header class="article-header">
            <div class="article-meta">
              <span>{{ article.category }}</span>
              <span>{{ formatDate(article.published_at) }}</span>
              <span>{{ article.reading_minutes }} min</span>
            </div>
            <h1>{{ article.title }}</h1>
            <p>{{ article.excerpt }}</p>
          </header>
          <figure v-if="article.cover_image" class="article-cover">
            <img :src="article.cover_image" :alt="article.cover_alt || article.title">
          </figure>

          <div v-if="blocks.length" class="article-body">
            <template v-for="(block, index) in blocks" :key="`${block.type}-${index}`">
              <p v-if="block.type === 'paragraph'">{{ block.text }}</p>
              <blockquote v-else-if="block.type === 'quote'">{{ block.text }}</blockquote>
              <figure v-else>
                <img v-if="block.image_url" :src="block.image_url" :alt="block.image_alt || block.caption || article.title">
                <figcaption v-if="block.caption">{{ block.caption }}</figcaption>
              </figure>
            </template>
          </div>
          <div v-else class="article-empty">
            <UIcon name="i-lucide-inbox" />
            <p>This entry does not have readable content yet.</p>
          </div>

          <footer class="article-footer">
            <NuxtLink to="/journal">Return to journal <UIcon name="i-lucide-arrow-up-right" /></NuxtLink>
          </footer>
        </template>
      </div>
    </article>

    <StoreFooter />
  </main>
</template>

<style scoped>
.article-shell { min-height: 70vh; padding-top: clamp(42px, 5vw, 70px); padding-bottom: clamp(72px, 9vw, 128px); }
.article-back { display: inline-flex; align-items: center; gap: 8px; color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .08em; text-decoration: none; text-transform: uppercase; }
.article-back:hover { color: var(--store-ink); }
.article-back .iconify { width: 13px; height: 13px; }
.article-header { max-width: 780px; margin-top: 32px; }
.article-meta { display: flex; flex-wrap: wrap; gap: 18px; color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .06em; text-transform: uppercase; }
.article-header h1 { margin: 16px 0 0; color: var(--store-ink); font-family: 'Playfair Display', Georgia, serif; font-size: clamp(42px, 5.5vw, 80px); font-weight: 500; letter-spacing: -.05em; line-height: .97; }
.article-header p { margin: 24px 0 0; color: var(--store-muted); font-size: clamp(15px, 1.2vw, 18px); line-height: 1.7; }
.article-cover, .article-cover-skeleton { margin: clamp(36px, 5vw, 64px) 0 0; aspect-ratio: 16 / 10; overflow: hidden; background: var(--store-linen); }
.article-cover img { width: 100%; height: 100%; object-fit: cover; }
.article-cover-skeleton { background: linear-gradient(110deg, rgba(154,64,85,.08), rgba(154,64,85,.18), rgba(154,64,85,.08)); animation: article-shimmer 1.3s ease-in-out infinite; }
.article-body { max-width: 700px; margin-top: clamp(42px, 5vw, 68px); }
.article-body p { margin: 0 0 24px; color: var(--store-muted); font-size: 15px; line-height: 1.85; }
.article-body blockquote { margin: 0 0 34px; padding: 26px 30px; border-left: 2px solid var(--store-wine); color: var(--store-ink); background: var(--store-linen); font-family: 'Playfair Display', Georgia, serif; font-size: clamp(22px, 2vw, 30px); font-style: italic; line-height: 1.35; }
.article-body figure { margin: 0 0 34px; }
.article-body img { width: 100%; height: auto; }
.article-body figcaption { margin-top: 10px; color: var(--store-muted); font-family: 'DM Mono', monospace; font-size: 10px; letter-spacing: .04em; }
.article-footer { max-width: 700px; margin-top: 54px; padding-top: 22px; border-top: 1px solid var(--store-line); }
.article-footer a { display: inline-flex; align-items: center; gap: 8px; color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .08em; text-decoration: none; text-transform: uppercase; }
.article-footer a:hover { color: var(--store-ink); }
.article-footer .iconify { width: 13px; height: 13px; }
.article-loading { max-width: 780px; display: grid; gap: 14px; padding-top: 34px; }
.article-skeleton { height: 18px; background: linear-gradient(90deg, rgba(154,64,85,.08), rgba(154,64,85,.18), rgba(154,64,85,.08)); animation: article-shimmer 1.3s ease-in-out infinite; }
.article-skeleton-title { width: 74%; height: 46px; }
.article-skeleton-line.short { width: 48%; }
.article-state { display: grid; place-items: center; min-height: 360px; padding: 36px; margin-top: 32px; border: 1px dashed var(--store-line); color: var(--store-muted); text-align: center; }
.article-state.notfound { background: rgba(241,232,231,.6); }
.article-state h1 { margin: 16px 0 0; color: var(--store-ink); font-family: 'Playfair Display', Georgia, serif; font-size: clamp(28px, 3vw, 44px); font-weight: 500; }
.article-state p { max-width: 480px; margin: 12px 0 0; font-size: 13px; line-height: 1.6; }
.article-actions { display: flex; gap: 12px; margin-top: 24px; }
.article-actions button { min-height: 40px; padding: 0 15px; border: 1px solid var(--store-ink); color: #fff; background: var(--store-ink); cursor: pointer; font-family: 'DM Mono', monospace; font-size: 9px; text-transform: uppercase; }
.article-actions button:hover { color: var(--store-ink); background: transparent; }
.article-actions a { display: inline-flex; align-items: center; min-height: 40px; padding: 0 15px; border: 1px solid var(--store-wine); color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .06em; text-decoration: none; text-transform: uppercase; }
.article-actions a:hover { color: #fff; background: var(--store-wine); }
.article-state .iconify { width: 22px; height: 22px; color: var(--store-wine); }
.article-empty { display: flex; align-items: center; gap: 10px; min-height: 180px; margin-top: 40px; color: var(--store-muted); }
.article-empty .iconify { width: 18px; height: 18px; color: var(--store-wine); }
@keyframes article-shimmer { 50% { opacity: .45; } }
.article-page :deep(a:focus-visible), .article-page :deep(button:focus-visible) { outline: 2px solid var(--store-wine); outline-offset: 2px; }
@media (max-width: 680px) { .article-cover, .article-cover-skeleton { aspect-ratio: 4 / 5; } .article-state { padding: 24px; } .article-actions { width: 100%; flex-direction: column; } .article-actions button, .article-actions a { width: 100%; justify-content: center; } }
@media (prefers-reduced-motion: reduce) { .article-skeleton, .article-cover-skeleton { animation: none; } }
</style>
