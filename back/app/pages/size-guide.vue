<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useHttp } from '~/composables/useHttp'

interface SizeGuideRow {
  size: string
  bust_cm: number | null
  underbust_cm: number | null
  waist_cm: number | null
  hip_cm: number | null
  recommended: string | null
}

interface SizeGuideCategory {
  code: string
  name: string
  fit_note: string
  rows: SizeGuideRow[]
}

interface SizeGuide {
  updated_at: string | null
  measurement_notes: string[]
  categories: SizeGuideCategory[]
}

const http = useHttp()
const guide = ref<SizeGuide | null>(null)
const isLoading = ref(true)
const errorMessage = ref('')
const activeCode = ref('')
const categories = computed(() => guide.value?.categories ?? [])
const activeCategory = computed(() => categories.value.find(category => category.code === activeCode.value) ?? categories.value[0] ?? null)

async function loadGuide() {
  isLoading.value = true
  errorMessage.value = ''
  try {
    const result = await http.get<{ guide: SizeGuide }>('/content/size-guide')
    guide.value = result.guide
    activeCode.value = categories.value[0]?.code ?? ''
  } catch {
    guide.value = null
    errorMessage.value = 'The size guide is temporarily unavailable.'
  } finally {
    isLoading.value = false
  }
}

function formatMeasure(value: number | null) {
  return value === null || value === undefined ? '—' : `${value} cm`
}

onMounted(() => void loadGuide())

useHead(() => ({
  title: 'Size Guide | Pelissa',
  meta: [{ name: 'description', content: 'Measurements and fit guidance for international lingerie pieces.' }]
}))
</script>

<template>
  <main class="store-page size-page" aria-busy="isLoading">
    <StoreHeader />

    <section class="size-hero">
      <div class="store-container">
        <p class="store-eyebrow">Fit</p>
        <h1>Measure without hurry</h1>
        <p>Wear unpadded underwear, keep the tape parallel to the floor, and record measurements without tightening it.</p>
      </div>
    </section>

    <section class="store-container size-body" aria-live="polite">
      <div v-if="errorMessage" class="size-state error" role="alert">
        <UIcon name="i-lucide-circle-alert" />
        <span>{{ errorMessage }}</span>
        <button type="button" @click="loadGuide">Retry</button>
      </div>

      <div v-else-if="isLoading" class="size-loading" aria-hidden="true">
        <div class="size-loading-nav"><span v-for="index in 3" :key="index" class="size-skeleton size-skeleton-pill" /></div>
        <div class="size-table-skeleton"><span v-for="index in 12" :key="index" class="size-skeleton" /></div>
      </div>

      <div v-else-if="!categories.length" class="size-state">
        <UIcon name="i-lucide-inbox" />
        <p>No size guide has been published yet.</p>
      </div>

      <template v-else>
        <div class="size-layout">
          <aside class="size-aside">
            <div class="size-tabs" aria-label="Size categories">
              <button
                v-for="category in categories"
                :key="category.code"
                type="button"
                :aria-pressed="activeCategory?.code === category.code"
                @click="activeCode = category.code"
              >
                {{ category.name }}
              </button>
            </div>
            <ul v-if="guide?.measurement_notes?.length" class="size-notes">
              <li v-for="note in guide.measurement_notes" :key="note">{{ note }}</li>
            </ul>
          </aside>

          <section v-if="activeCategory" class="size-content">
            <header class="size-content-head">
              <h2>{{ activeCategory.name }}</h2>
              <p>{{ activeCategory.fit_note }}</p>
              <p v-if="guide?.updated_at" class="size-updated">Updated {{ guide.updated_at }}</p>
            </header>

            <div v-if="activeCategory.rows.length" class="size-table-wrap">
              <table>
                <thead>
                  <tr>
                    <th scope="col">Size</th>
                    <th scope="col">Bust</th>
                    <th scope="col">Underbust</th>
                    <th scope="col">Waist</th>
                    <th scope="col">Hip</th>
                    <th scope="col">Recommended</th>
                  </tr>
                </thead>
                <tbody>
                  <tr v-for="row in activeCategory.rows" :key="`${activeCategory.code}-${row.size}`">
                    <th scope="row">{{ row.size }}</th>
                    <td>{{ formatMeasure(row.bust_cm) }}</td>
                    <td>{{ formatMeasure(row.underbust_cm) }}</td>
                    <td>{{ formatMeasure(row.waist_cm) }}</td>
                    <td>{{ formatMeasure(row.hip_cm) }}</td>
                    <td>{{ row.recommended || '—' }}</td>
                  </tr>
                </tbody>
              </table>
            </div>
            <div v-else class="size-state compact">
              <UIcon name="i-lucide-inbox" />
              <p>This category does not have measurements yet.</p>
            </div>
          </section>
        </div>
      </template>
    </section>

    <StoreFooter />
  </main>
</template>

<style scoped>
.size-hero { padding: clamp(64px, 8vw, 116px) 0; background: var(--store-linen); border-bottom: 1px solid var(--store-line); }
.size-hero h1 { max-width: 720px; margin: 0; color: var(--store-wine-dark); font-family: 'Playfair Display', Georgia, serif; font-size: clamp(44px, 5.8vw, 88px); font-weight: 500; letter-spacing: -.05em; line-height: .96; }
.size-hero p { max-width: 620px; margin: 22px 0 0; color: var(--store-muted); font-size: 15px; line-height: 1.7; }
.size-body { padding-top: clamp(46px, 5.6vw, 76px); padding-bottom: clamp(72px, 9vw, 126px); }
.size-layout { display: grid; grid-template-columns: minmax(200px, .38fr) minmax(0, 1fr); gap: clamp(26px, 3vw, 48px); align-items: start; }
.size-tabs { display: grid; gap: 8px; }
.size-tabs button { min-height: 44px; display: flex; align-items: center; padding: 0 14px; border: 1px solid var(--store-line); color: var(--store-muted); background: rgba(255,255,255,.52); cursor: pointer; text-align: left; }
.size-tabs button:hover, .size-tabs button[aria-pressed='true'] { color: var(--store-paper); background: var(--store-wine); border-color: var(--store-wine); }
.size-notes { margin: 24px 0 0; padding: 20px 22px; border: 1px solid var(--store-line); color: var(--store-muted); background: rgba(241,232,231,.35); font-size: 12px; line-height: 1.7; }
.size-notes li + li { margin-top: 9px; }
.size-content-head h2 { margin: 0; color: var(--store-ink); font-family: 'Playfair Display', Georgia, serif; font-size: clamp(30px, 3.6vw, 46px); font-weight: 500; letter-spacing: -.035em; line-height: 1; }
.size-content-head p:not(.size-updated) { max-width: 620px; margin: 14px 0 0; color: var(--store-muted); font-size: 13px; line-height: 1.7; }
.size-updated { margin-top: 16px; color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .07em; text-transform: uppercase; }
.size-table-wrap { overflow-x: auto; margin-top: 30px; border: 1px solid var(--store-line); background: rgba(255,255,255,.55); scrollbar-width: thin; scrollbar-color: var(--store-blush) transparent; }
.size-table-wrap table { width: 100%; min-width: 680px; border-collapse: collapse; }
.size-table-wrap th, .size-table-wrap td { padding: 15px 16px; border-bottom: 1px solid var(--store-line); color: var(--store-muted); font-size: 12px; line-height: 1.4; text-align: left; }
.size-table-wrap thead th { color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .06em; text-transform: uppercase; background: rgba(241,232,231,.65); }
.size-table-wrap tbody th { color: var(--store-ink); font-weight: 600; }
.size-table-wrap tbody tr:last-child th, .size-table-wrap tbody tr:last-child td { border-bottom: 0; }
.size-state { display: flex; align-items: center; justify-content: center; gap: 10px; min-height: 280px; border: 1px dashed var(--store-line); color: var(--store-muted); text-align: center; }
.size-state.compact { min-height: 160px; }
.size-state.error { color: var(--store-wine-dark); background: #f7e9e7; border-style: solid; }
.size-state.error span { flex: 1; }
.size-state.error button { min-height: 34px; padding: 0 12px; border: 1px solid var(--store-wine-dark); color: var(--store-wine-dark); background: transparent; cursor: pointer; font-family: 'DM Mono', monospace; font-size: 9px; text-transform: uppercase; }
.size-state.error button:hover { color: #fff; background: var(--store-wine-dark); }
.size-state .iconify { width: 18px; height: 18px; color: var(--store-wine); }
.size-loading { display: grid; gap: 30px; }
.size-loading-nav { display: flex; gap: 8px; }
.size-skeleton { display: block; height: 14px; background: linear-gradient(90deg, rgba(154,64,85,.08), rgba(154,64,85,.18), rgba(154,64,85,.08)); animation: size-shimmer 1.3s ease-in-out infinite; }
.size-skeleton-pill { width: 140px; height: 40px; }
.size-table-skeleton { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 10px; }
@keyframes size-shimmer { 50% { opacity: .45; } }
.size-page :deep(a:focus-visible), .size-page :deep(button:focus-visible) { outline: 2px solid var(--store-wine); outline-offset: 2px; }
@media (max-width: 820px) { .size-layout { grid-template-columns: 1fr; } .size-table-wrap { min-height: 320px; max-height: 60vh; overflow-y: auto; } .size-loading { display: none; } }
@media (prefers-reduced-motion: reduce) { .size-skeleton { animation: none; } }
</style>
