<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useHttp } from '~/composables/useHttp'

interface JournalSummary {
  slug: string
  title: string
  category: string
  excerpt: string
  cover_image: string | null
  cover_alt: string | null
  published_at: string | null
  reading_minutes: number
}

interface JournalListResponse {
  list: JournalSummary[]
  pagination: { page: number, size: number, total_items: number, total_pages: number }
}

const http = useHttp()
const articles = ref<JournalSummary[]>([])
const totalPages = ref(1)
const currentPage = ref(1)
const isLoading = ref(true)
const errorMessage = ref('')
const activeCategory = ref('')

const route = useRoute()
const router = useRouter()
const categories = computed(() => Array.from(new Set(articles.value.map(article => article.category))).sort())
const filteredArticles = computed(() => activeCategory.value
  ? articles.value.filter(article => article.category === activeCategory.value)
  : articles.value)

function requestedPage() {
  const value = Number(route.query.page)
  return Number.isInteger(value) && value > 0 ? value : 1
}

async function loadJournal(page = requestedPage()) {
  isLoading.value = true
  errorMessage.value = ''
  try {
    const result = await http.get<JournalListResponse>('/content/journal', {
      page,
      size: 12
    })
    articles.value = result.list ?? []
    totalPages.value = Math.max(1, result.pagination?.total_pages ?? 1)
    currentPage.value = page
    if (page > totalPages.value) await loadJournal(totalPages.value)
  } catch {
    articles.value = []
    totalPages.value = 1
    errorMessage.value = 'The journal is temporarily unavailable.'
  } finally {
    isLoading.value = false
  }
}

function goToPage(page: number) {
  if (page === currentPage.value || isLoading.value) return
  void router.push({ query: { ...route.query, page: String(page) } })
}

watch(() => route.query.page, () => void loadJournal())
onMounted(() => void loadJournal())

function formatDate(value: string | null) {
  if (!value) return 'Unscheduled'
  const date = new Date(value)
  return Number.isNaN(date.getTime()) ? value : date.toLocaleDateString('en-US', { day: 'numeric', month: 'long', year: 'numeric' })
}

useHead(() => ({
  title: 'Journal | Pelissa',
  meta: [{ name: 'description', content: 'Editorial notes on fit, material and the quiet craft of lingerie.' }]
}))
</script>

<template>
  <main class="store-page journal-page" aria-busy="isLoading">
    <StoreHeader />

    <section class="journal-hero">
      <div class="store-container">
        <p class="store-eyebrow">Editorial</p>
        <h1>Notes from the fitting room</h1>
        <p>Slow observations on fabric, construction and the relationship between comfort and confidence.</p>
      </div>
    </section>

    <section class="store-container journal-body" aria-live="polite">
      <div class="journal-toolbar">
        <button
          v-for="category in categories"
          :key="category"
          type="button"
          :aria-pressed="activeCategory === category"
          @click="activeCategory = activeCategory === category ? '' : category"
        >
          {{ category }}
        </button>
      </div>

      <div v-if="isLoading" class="journal-grid" aria-hidden="true">
        <article v-for="index in 6" :key="index" class="journal-card skeleton">
          <span class="journal-cover" />
          <span class="journal-skeleton journal-skeleton-title" />
          <span class="journal-skeleton journal-skeleton-text" />
        </article>
      </div>

      <div v-else-if="errorMessage" class="journal-state error" role="alert">
        <UIcon name="i-lucide-circle-alert" />
        <span>{{ errorMessage }}</span>
        <button type="button" @click="loadJournal()">Retry</button>
      </div>

      <div v-else-if="!filteredArticles.length" class="journal-state">
        <UIcon name="i-lucide-inbox" />
        <p>No journal entries have been published yet.</p>
      </div>

      <template v-else>
        <div class="journal-grid">
          <article v-for="article in filteredArticles" :key="article.slug" class="journal-card">
            <NuxtLink :to="`/journal/${encodeURIComponent(article.slug)}`">
              <div class="journal-cover">
                <img v-if="article.cover_image" :src="article.cover_image" :alt="article.cover_alt || article.title" loading="lazy">
                <span v-else aria-hidden="true">P°</span>
              </div>
              <div class="journal-meta">
                <span>{{ article.category }}</span>
                <span>{{ formatDate(article.published_at) }}</span>
              </div>
              <h2>{{ article.title }}</h2>
              <p>{{ article.excerpt }}</p>
              <span class="journal-read">Read · {{ article.reading_minutes }} min</span>
            </NuxtLink>
          </article>
        </div>

        <nav v-if="totalPages > 1" class="journal-pagination" aria-label="Journal pages">
          <button type="button" :disabled="currentPage <= 1" @click="goToPage(currentPage - 1)">Previous</button>
          <span>{{ currentPage }} / {{ totalPages }}</span>
          <button type="button" :disabled="currentPage >= totalPages" @click="goToPage(currentPage + 1)">Next</button>
        </nav>
      </template>
    </section>

    <StoreFooter />
  </main>
</template>

<style scoped>
.journal-hero { padding: clamp(64px, 8vw, 124px) 0; color: var(--store-paper); background: var(--store-ink); }
.journal-hero h1 { max-width: 760px; margin: 0; font-family: 'Playfair Display', Georgia, serif; font-size: clamp(46px, 6vw, 90px); font-weight: 500; letter-spacing: -.05em; line-height: .96; }
.journal-hero p { max-width: 560px; margin: 22px 0 0; color: #c9bfc2; font-size: 15px; line-height: 1.7; }
.journal-body { padding-top: clamp(52px, 6vw, 82px); padding-bottom: clamp(70px, 9vw, 126px); }
.journal-toolbar { display: flex; flex-wrap: wrap; gap: 9px; margin-bottom: 38px; }
.journal-toolbar button { min-height: 34px; padding: 0 13px; border: 1px solid var(--store-line); color: var(--store-muted); background: transparent; cursor: pointer; font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .06em; text-transform: uppercase; }
.journal-toolbar button:hover, .journal-toolbar button[aria-pressed='true'] { color: var(--store-paper); background: var(--store-wine); border-color: var(--store-wine); }
.journal-grid { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 26px; }
.journal-card { border: 1px solid transparent; }
.journal-card.skeleton { border-color: var(--store-line); background: rgba(255,255,255,.5); }
.journal-card a { display: block; color: inherit; text-decoration: none; }
.journal-cover { display: grid; place-items: center; aspect-ratio: 4 / 5; overflow: hidden; background: linear-gradient(135deg, rgba(154,64,85,.16), rgba(241,232,231,.9)); }
.journal-cover img { width: 100%; height: 100%; object-fit: cover; transition: transform .35s ease; }
.journal-card a:hover .journal-cover img { transform: scale(1.03); }
.journal-cover span { color: var(--store-wine); font-family: 'Playfair Display', Georgia, serif; font-size: 54px; font-style: italic; }
.journal-meta { display: flex; justify-content: space-between; gap: 12px; margin-top: 18px; color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .05em; text-transform: uppercase; }
.journal-card h2 { margin: 12px 0 0; color: var(--store-ink); font-family: 'Playfair Display', Georgia, serif; font-size: 27px; font-weight: 500; letter-spacing: -.03em; line-height: 1.1; }
.journal-card p { margin: 12px 0 0; color: var(--store-muted); font-size: 13px; line-height: 1.7; }
.journal-read { display: inline-flex; margin-top: 16px; color: var(--store-ink); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .07em; text-transform: uppercase; }
.journal-card.skeleton .journal-skeleton { display: block; height: 16px; margin-top: 16px; background: linear-gradient(90deg, rgba(154,64,85,.08), rgba(154,64,85,.18), rgba(154,64,85,.08)); animation: journal-shimmer 1.3s ease-in-out infinite; }
.journal-skeleton-title { width: 72%; height: 26px; }
.journal-skeleton-text { width: 92%; }
.journal-pagination { display: flex; align-items: center; justify-content: center; gap: 16px; margin-top: 52px; color: var(--store-muted); font-family: 'DM Mono', monospace; font-size: 10px; }
.journal-pagination button { min-height: 38px; padding: 0 14px; border: 1px solid var(--store-line); color: var(--store-ink); background: transparent; cursor: pointer; font-family: 'DM Mono', monospace; font-size: 9px; text-transform: uppercase; }
.journal-pagination button:disabled { color: var(--store-muted); cursor: not-allowed; opacity: .5; }
.journal-state { display: flex; align-items: center; justify-content: center; gap: 10px; min-height: 240px; border: 1px dashed var(--store-line); color: var(--store-muted); }
.journal-state.error { color: var(--store-wine-dark); background: #f7e9e7; border-style: solid; }
.journal-state.error span { flex: 1; }
.journal-state.error button { min-height: 34px; padding: 0 12px; border: 1px solid var(--store-wine-dark); color: var(--store-wine-dark); background: transparent; cursor: pointer; font-family: 'DM Mono', monospace; font-size: 9px; text-transform: uppercase; }
.journal-state.error button:hover { color: #fff; background: var(--store-wine-dark); }
.journal-state .iconify { width: 18px; height: 18px; color: var(--store-wine); }
@keyframes journal-shimmer { 50% { opacity: .45; } }
.journal-page :deep(a:focus-visible), .journal-page :deep(button:focus-visible) { outline: 2px solid var(--store-wine); outline-offset: 2px; }
@media (max-width: 900px) { .journal-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
@media (max-width: 620px) { .journal-grid { grid-template-columns: 1fr; } .journal-state { flex-wrap: wrap; padding: 20px; } .journal-state.error span { flex-basis: calc(100% - 32px); } .journal-state.error button { margin-left: 32px; } }
@media (prefers-reduced-motion: reduce) { .journal-skeleton, .journal-cover img { transition: none; animation: none; } }
</style>
