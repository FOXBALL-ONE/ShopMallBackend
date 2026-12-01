<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { CUSTOMER_ANNOUNCEMENT_TYPE_OPTIONS, type CustomerAnnouncementHistoryItem, type CustomerAnnouncementSummary, type CustomerAnnouncementType } from '~/types/announcement'
import { useAnnouncementApi } from '~/composables/useAnnouncementApi'
import { useStorefrontI18n } from '~/composables/useStorefrontI18n'

const PAGE_SIZE = 12
const announcementApi = useAnnouncementApi()
const { formatDate } = useStorefrontI18n()
const currentAnnouncements = ref<CustomerAnnouncementSummary[]>([])
const historyItems = ref<CustomerAnnouncementHistoryItem[]>([])
const page = ref(0)
const totalPages = ref(0)
const totalElements = ref(0)
const isCurrentLoading = ref(true)
const isHistoryLoading = ref(true)
const errorMessage = ref('')
const filters = reactive({ keyword: '', type: '' as CustomerAnnouncementType | '', year: '' as number | '' })
let historyRequestId = 0
const yearOptions = computed(() => Array.from({ length: 10 }, (_, index) => new Date().getFullYear() - index))

function typeLabel(type: CustomerAnnouncementType) {
  return type === 'IMPORTANT' ? 'Important' : type.charAt(0) + type.slice(1).toLowerCase()
}
function formatDateOrOpen(value: string | null) {
  return value ? formatDate(value, 'long') : 'Open ended'
}
async function loadCurrentAnnouncements() {
  isCurrentLoading.value = true
  try {
    currentAnnouncements.value = (await announcementApi.getCurrent(true, 10)).items
  } catch {
    currentAnnouncements.value = []
  } finally {
    isCurrentLoading.value = false
  }
}
async function loadHistory() {
  const requestId = ++historyRequestId
  isHistoryLoading.value = true
  errorMessage.value = ''
  try {
    const response = await announcementApi.getHistory({
      page: page.value,
      size: PAGE_SIZE,
      ...(filters.type ? { type: filters.type } : {}),
      ...(filters.year ? { year: filters.year } : {}),
      ...(filters.keyword.trim() ? { keyword: filters.keyword.trim() } : {})
    })
    if (requestId !== historyRequestId) return
    historyItems.value = response.items
    page.value = response.page
    totalPages.value = response.total_pages
    totalElements.value = response.total_elements
  } catch {
    if (requestId !== historyRequestId) return
    historyItems.value = []
    totalPages.value = 0
    totalElements.value = 0
    errorMessage.value = 'The announcement archive is temporarily unavailable.'
  } finally {
    if (requestId === historyRequestId) isHistoryLoading.value = false
  }
}
function applyFilters() {
  page.value = 0
  void loadHistory()
}
function resetFilters() {
  filters.keyword = ''
  filters.type = ''
  filters.year = ''
  page.value = 0
  void loadHistory()
}
function changePage(nextPage: number) {
  if (nextPage < 0 || nextPage >= totalPages.value || nextPage === page.value) return
  page.value = nextPage
  void loadHistory().then(() => document.querySelector('.announcement-history')?.scrollIntoView({ behavior: 'smooth', block: 'start' }))
}

onMounted(() => void Promise.all([loadCurrentAnnouncements(), loadHistory()]))

useHead(() => ({ title: 'Announcements | Pelissa', meta: [{ name: 'description', content: 'Collection updates, service notes and seasonal house announcements.' }] }))
</script>

<template>
  <main class="store-page announcement-page">
    <StoreHeader />
    <header class="announcement-hero">
      <div class="store-container">
        <p>House notices</p>
        <h1>Notes from<br><em>the atelier</em></h1>
        <span>Timely collection updates, service changes and quiet announcements.</span>
      </div>
    </header>

    <section class="store-container current" aria-labelledby="current-heading">
      <div class="section-heading"><div><p>Now active</p><h2 id="current-heading">Current notices</h2></div><span>{{ currentAnnouncements.length }} active</span></div>
      <div v-if="isCurrentLoading" class="state" aria-live="polite"><UIcon name="i-lucide-loader-circle" class="spin" /> Loading current notices…</div>
      <div v-else-if="currentAnnouncements.length" class="current-grid">
        <NuxtLink v-for="announcement in currentAnnouncements" :key="announcement.id" :to="`/announcements/${announcement.id}`" class="current-card" :class="`is-${announcement.type.toLowerCase()}`">
          <div class="card-meta"><span>{{ typeLabel(announcement.type) }}</span><span>{{ formatDateOrOpen(announcement.published_at ?? announcement.effective_from) }}</span></div>
          <h3>{{ announcement.title }}</h3><p>{{ announcement.summary }}</p>
          <span class="card-link">Read notice <UIcon name="i-lucide-arrow-up-right" /></span>
        </NuxtLink>
      </div>
      <div v-else class="state"><UIcon name="i-lucide-circle-check-big" /> No current notices.</div>
    </section>

    <section class="announcement-history" aria-labelledby="history-heading">
      <div class="store-container">
        <div class="section-heading"><div><p>Archive</p><h2 id="history-heading">Past notices</h2></div><span>{{ totalElements }} records</span></div>
        <form class="filters" @submit.prevent="applyFilters">
          <label class="keyword"><span>Search</span><span class="input-wrap"><UIcon name="i-lucide-search" /><input v-model="filters.keyword" type="search" maxlength="120" placeholder="Title or subject"></span></label>
          <label><span>Type</span><select v-model="filters.type" @change="applyFilters"><option value="">All types</option><option v-for="option in CUSTOMER_ANNOUNCEMENT_TYPE_OPTIONS" :key="option.value" :value="option.value">{{ typeLabel(option.value) }}</option></select></label>
          <label><span>Year</span><select v-model="filters.year" @change="applyFilters"><option value="">All years</option><option v-for="year in yearOptions" :key="year" :value="year">{{ year }}</option></select></label>
          <button type="submit">Search</button><button type="button" class="reset" @click="resetFilters">Reset</button>
        </form>

        <div v-if="isHistoryLoading" class="state history-state" aria-live="polite"><UIcon name="i-lucide-loader-circle" class="spin" /> Loading archive…</div>
        <div v-else-if="errorMessage" class="state history-state" role="alert"><UIcon name="i-lucide-circle-alert" /><span>{{ errorMessage }}</span><button type="button" @click="loadHistory">Retry</button></div>
        <div v-else-if="historyItems.length" class="history-list">
          <article v-for="announcement in historyItems" :key="announcement.id" class="history-card">
            <div class="history-date"><strong>{{ new Date(announcement.published_at ?? announcement.effective_from).getFullYear() }}</strong><span>{{ formatDateOrOpen(announcement.published_at ?? announcement.effective_from) }}</span></div>
            <div class="history-copy"><div class="card-meta"><span>{{ typeLabel(announcement.type) }}</span><span v-if="announcement.is_read">Previously read</span></div><h3>{{ announcement.title }}</h3><p>{{ announcement.summary }}</p></div>
            <NuxtLink :to="`/announcements/${announcement.id}`" :aria-label="`Read ${announcement.title}`"><span class="visually-hidden">Read notice</span><UIcon name="i-lucide-arrow-right" /></NuxtLink>
          </article>
        </div>
        <div v-else class="state history-state"><UIcon name="i-lucide-inbox" /> No archived notices.</div>

        <nav v-if="totalPages > 1" class="pagination" aria-label="Announcement pages"><button type="button" :disabled="page === 0" @click="changePage(page - 1)"><UIcon name="i-lucide-arrow-left" /> Previous</button><span>Page {{ page + 1 }} of {{ totalPages }}</span><button type="button" :disabled="page >= totalPages - 1" @click="changePage(page + 1)">Next <UIcon name="i-lucide-arrow-right" /></button></nav>
      </div>
    </section>
    <StoreFooter />
  </main>
</template>

<style scoped>
.announcement-page { min-height: 100vh; color: var(--store-ink); background: var(--store-paper); }
.announcement-hero { padding: clamp(76px, 10vw, 145px) 0 clamp(68px, 8vw, 118px); color: #fff; background: linear-gradient(105deg, rgba(52,25,31,.96), rgba(110,40,56,.8)), radial-gradient(circle at 82% 16%, rgba(255,255,255,.2), transparent 32%); }
.announcement-hero p, .section-heading p { margin: 0 0 13px; color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 9px; font-weight: 600; letter-spacing: .12em; text-transform: uppercase; }
.announcement-hero p { color: var(--store-blush); }
.announcement-hero h1 { margin: 0; font-family: 'Playfair Display', Georgia, serif; font-size: clamp(50px, 7.2vw, 104px); font-weight: 500; letter-spacing: -.035em; line-height: .88; }
.announcement-hero h1 em { font-style: italic; }
.announcement-hero .store-container > span { width: min(100%, 540px); display: block; margin-top: 31px; color: rgba(255,255,255,.78); font-size: 13px; line-height: 1.75; }
.current { padding-top: clamp(62px, 8vw, 104px); padding-bottom: clamp(70px, 9vw, 126px); }
.section-heading { display: flex; align-items: flex-end; justify-content: space-between; gap: 25px; padding-bottom: 24px; border-bottom: 1px solid var(--store-ink); }
.section-heading h2 { margin: 0; font-family: 'Playfair Display', Georgia, serif; font-size: clamp(35px, 4.4vw, 57px); font-weight: 500; }
.section-heading > span { color: var(--store-muted); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .06em; text-transform: uppercase; }
.current-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 1px; margin-top: 30px; background: var(--store-line); }
.current-card { min-height: 285px; display: flex; flex-direction: column; align-items: flex-start; padding: clamp(26px, 4vw, 48px); color: var(--store-ink); background: var(--store-paper); text-decoration: none; transition: color .2s ease, background .2s ease; }
.current-card:hover { color: #fff; background: var(--store-wine); }
.current-card.is-important { box-shadow: inset 4px 0 0 var(--store-wine); }
.card-meta { width: 100%; display: flex; justify-content: space-between; gap: 20px; color: var(--store-muted); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .06em; text-transform: uppercase; transition: color .2s ease; }
.current-card:hover .card-meta { color: rgba(255,255,255,.7); }
.current-card h3, .history-card h3 { margin: 33px 0 0; font-family: 'Playfair Display', Georgia, serif; font-size: clamp(27px, 3vw, 40px); font-weight: 500; line-height: 1.08; }
.current-card p, .history-card p { margin: 17px 0 0; color: var(--store-muted); font-size: 12px; line-height: 1.7; }
.current-card:hover p { color: rgba(255,255,255,.76); }
.card-link { display: inline-flex; align-items: center; gap: 6px; margin-top: auto; padding-top: 28px; border-bottom: 1px solid currentColor; font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .08em; text-transform: uppercase; }
.card-link .iconify { width: 12px; height: 12px; }
.announcement-history { padding: clamp(70px, 9vw, 120px) 0; background: #f3eee8; }
.filters { display: grid; grid-template-columns: minmax(220px, 1.5fr) minmax(150px, .65fr) minmax(130px, .55fr) auto auto; align-items: end; gap: 10px; margin: 28px 0 34px; }
.filters label { min-width: 0; display: flex; flex-direction: column; gap: 8px; color: var(--store-muted); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .06em; text-transform: uppercase; }
.filters input, .filters select, .filters button, .state button, .pagination button { height: 43px; border: 1px solid var(--store-line); color: var(--store-ink); background: var(--store-paper); font-family: 'DM Mono', monospace; font-size: 10px; }
.filters input, .filters select { width: 100%; padding: 0 13px; outline: 0; }
.input-wrap { position: relative; display: block; }
.input-wrap .iconify { position: absolute; top: 14px; left: 13px; width: 15px; height: 15px; color: var(--store-wine); }
.input-wrap input { padding-left: 39px; }
.filters button, .state button, .pagination button { padding: 0 17px; border-color: var(--store-ink); color: #fff; background: var(--store-ink); letter-spacing: .06em; text-transform: uppercase; cursor: pointer; }
.filters .reset { color: var(--store-ink); background: transparent; }
.history-list { border-top: 1px solid var(--store-line); }
.history-card { display: grid; grid-template-columns: 145px minmax(0, 1fr) auto; align-items: center; gap: clamp(22px, 4vw, 58px); min-height: 205px; padding: 31px 0; border-bottom: 1px solid var(--store-line); }
.history-date { display: flex; flex-direction: column; gap: 5px; color: var(--store-muted); font-family: 'DM Mono', monospace; font-size: 9px; }
.history-date strong { color: var(--store-wine); font-family: 'Playfair Display', Georgia, serif; font-size: 44px; font-weight: 400; }
.history-card h3 { margin-top: 19px; font-size: clamp(25px, 3vw, 36px); }
.history-card > a { position: relative; width: 50px; height: 50px; display: grid; place-items: center; border: 1px solid var(--store-ink); color: var(--store-ink); text-decoration: none; transition: color .2s ease, background .2s ease; }
.history-card > a:hover { color: #fff; background: var(--store-ink); }
.history-card > a .iconify { width: 17px; height: 17px; }
.state { min-height: 150px; display: flex; align-items: center; justify-content: center; gap: 9px; color: var(--store-muted); font-size: 12px; }
.state--history, .history-state { min-height: 230px; }
.state .iconify { width: 18px; height: 18px; }
.state button { height: 36px; margin-left: 6px; }
.pagination { display: flex; align-items: center; justify-content: center; gap: 24px; margin-top: 38px; }
.pagination button { display: inline-flex; align-items: center; gap: 6px; }
.pagination button:disabled { cursor: not-allowed; opacity: .35; }
.pagination span { color: var(--store-muted); font-family: 'DM Mono', monospace; font-size: 9px; text-transform: uppercase; }
.pagination .iconify { width: 13px; height: 13px; }
.spin { animation: announcement-spin .8s linear infinite; }
@keyframes announcement-spin { to { transform: rotate(360deg); } }
.visually-hidden { position: absolute; width: 1px; height: 1px; overflow: hidden; clip: rect(0 0 0 0); clip-path: inset(50%); white-space: nowrap; }
.announcement-page :deep(a:focus-visible), .announcement-page :deep(button:focus-visible), .announcement-page :deep(input:focus-visible), .announcement-page :deep(select:focus-visible) { outline: 2px solid var(--store-wine); outline-offset: 2px; }
@media (max-width: 900px) { .current-grid { grid-template-columns: 1fr; } .filters { grid-template-columns: 1fr 1fr; } .keyword { grid-column: 1 / -1; } .history-card { grid-template-columns: 105px minmax(0, 1fr) auto; } }
@media (max-width: 620px) { .section-heading { align-items: flex-start; flex-direction: column; } .current-card { min-height: 250px; } .filters { grid-template-columns: 1fr; } .keyword { grid-column: auto; } .history-card { grid-template-columns: 1fr auto; gap: 16px; } .history-date { grid-column: 1 / -1; flex-direction: row; align-items: baseline; } .history-date strong { font-size: 28px; } .history-copy { min-width: 0; } .history-card > a { width: 42px; height: 42px; } .pagination { justify-content: space-between; gap: 8px; } .pagination button { padding: 0 10px; } }
@media (prefers-reduced-motion: reduce) { .spin { animation: none; } }
</style>
