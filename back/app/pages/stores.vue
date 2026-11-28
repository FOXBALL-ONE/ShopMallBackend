<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useHttp } from '~/composables/useHttp'

interface StoreLocation {
  id: string
  name: string
  city: string
  country: string
  address: string
  opening_hours: string[]
  phone: string | null
  appointment_note: string | null
  is_temporarily_closed: boolean
}

const http = useHttp()
const stores = ref<StoreLocation[]>([])
const isLoading = ref(true)
const errorMessage = ref('')
const activeCity = ref('')
const cities = computed(() => Array.from(new Set(stores.value.map(store => store.city))).sort())
const filteredStores = computed(() => activeCity.value
  ? stores.value.filter(store => store.city === activeCity.value)
  : stores.value)

async function loadStores() {
  isLoading.value = true
  errorMessage.value = ''
  try {
    const result = await http.get<{ list: StoreLocation[] }>('/content/stores')
    stores.value = result.list ?? []
  } catch {
    stores.value = []
    errorMessage.value = 'Store information is temporarily unavailable.'
  } finally {
    isLoading.value = false
  }
}

onMounted(() => void loadStores())

useHead(() => ({
  title: 'Stores | Pelissa',
  meta: [{ name: 'description', content: 'Private fitting rooms, selected stockists and appointment details.' }]
}))
</script>

<template>
  <main class="store-page stores-page" aria-busy="isLoading">
    <StoreHeader />

    <section class="stores-hero">
      <div class="store-container">
        <p class="store-eyebrow">Appointments</p>
        <h1>Quiet rooms, private fittings</h1>
        <p>Each room offers one-to-one fit advice. Book ahead so the team can prepare selected pieces in your measurements.</p>
      </div>
    </section>

    <section class="store-container stores-body" aria-live="polite">
      <div v-if="errorMessage" class="stores-state error" role="alert">
        <UIcon name="i-lucide-circle-alert" />
        <span>{{ errorMessage }}</span>
        <button type="button" @click="loadStores">Retry</button>
      </div>

      <div v-else-if="isLoading" class="stores-grid" aria-hidden="true">
        <article v-for="index in 4" :key="index" class="stores-card skeleton">
          <span class="stores-skeleton stores-skeleton-title" />
          <span class="stores-skeleton stores-skeleton-line" />
          <span class="stores-skeleton stores-skeleton-line short" />
        </article>
      </div>

      <div v-else-if="!filteredStores.length" class="stores-state">
        <UIcon name="i-lucide-map-pin-off" />
        <p>No stores are available for this selection.</p>
      </div>

      <template v-else>
        <div class="stores-toolbar" aria-label="Filter by city">
          <button
            v-for="city in cities"
            :key="city"
            type="button"
            :aria-pressed="activeCity === city"
            @click="activeCity = activeCity === city ? '' : city"
          >
            {{ city }}
          </button>
        </div>

        <div class="stores-grid">
          <article v-for="location in filteredStores" :key="location.id" class="stores-card">
            <div class="stores-meta">
              <span>{{ location.city }}</span>
              <span>{{ location.country }}</span>
            </div>
            <h2>{{ location.name }}</h2>
            <p class="stores-address">{{ location.address }}</p>
            <dl class="stores-details">
              <div v-if="location.opening_hours?.length">
                <dt>Opening hours</dt>
                <dd>
                  <span v-for="hour in location.opening_hours" :key="hour">{{ hour }}</span>
                </dd>
              </div>
              <div v-if="location.phone">
                <dt>Telephone</dt>
                <dd><a :href="`tel:${location.phone.replace(/[^\d+]/g, '')}`">{{ location.phone }}</a></dd>
              </div>
              <div v-if="location.appointment_note">
                <dt>Appointments</dt>
                <dd>{{ location.appointment_note }}</dd>
              </div>
            </dl>
            <p v-if="location.is_temporarily_closed" class="stores-closed">
              <UIcon name="i-lucide-clock" />
              Temporarily closed
            </p>
          </article>
        </div>
      </template>
    </section>

    <StoreFooter />
  </main>
</template>

<style scoped>
.stores-hero { padding: clamp(64px, 8vw, 120px) 0; border-bottom: 1px solid var(--store-line); background: linear-gradient(120deg, rgba(241,232,231,.94), rgba(251,247,245,.92)), url('/lingerie/lace-white.jpg') center / cover; }
.stores-hero h1 { max-width: 760px; margin: 0; color: var(--store-wine-dark); font-family: 'Playfair Display', Georgia, serif; font-size: clamp(46px, 6vw, 92px); font-weight: 500; letter-spacing: -.05em; line-height: .96; }
.stores-hero p { max-width: 600px; margin: 24px 0 0; color: var(--store-muted); font-size: 15px; line-height: 1.7; }
.stores-body { padding-top: clamp(46px, 5.6vw, 76px); padding-bottom: clamp(72px, 9vw, 126px); }
.stores-toolbar { display: flex; flex-wrap: wrap; gap: 9px; margin-bottom: 36px; }
.stores-toolbar button { min-height: 34px; padding: 0 13px; border: 1px solid var(--store-line); color: var(--store-muted); background: transparent; cursor: pointer; font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .06em; text-transform: uppercase; }
.stores-toolbar button:hover, .stores-toolbar button[aria-pressed='true'] { color: var(--store-paper); background: var(--store-wine); border-color: var(--store-wine); }
.stores-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 16px; }
.stores-card { padding: 28px; border: 1px solid var(--store-line); background: rgba(255,255,255,.6); }
.stores-card.skeleton { background: rgba(255,255,255,.5); }
.stores-meta { display: flex; justify-content: space-between; color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .05em; text-transform: uppercase; }
.stores-card h2 { margin: 18px 0 0; color: var(--store-ink); font-family: 'Playfair Display', Georgia, serif; font-size: clamp(28px, 2.8vw, 40px); font-weight: 500; letter-spacing: -.035em; line-height: 1.05; }
.stores-address { margin: 14px 0 0; color: var(--store-muted); font-size: 13px; line-height: 1.65; }
.stores-details { margin: 24px 0 0; border-top: 1px solid var(--store-line); }
.stores-details div { padding: 15px 0; border-bottom: 1px solid var(--store-line); }
.stores-details div:last-child { border-bottom: 0; }
.stores-details dt { color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .05em; text-transform: uppercase; }
.stores-details dd { display: grid; gap: 4px; margin: 8px 0 0; color: var(--store-muted); font-size: 12px; line-height: 1.55; }
.stores-details a { color: var(--store-ink); text-decoration: none; }
.stores-details a:hover { color: var(--store-wine); }
.stores-closed { display: inline-flex; align-items: center; gap: 8px; margin-top: 18px; color: var(--store-wine-dark); background: #f7e9e7; padding: 8px 10px; font-family: 'DM Mono', monospace; font-size: 9px; text-transform: uppercase; }
.stores-closed .iconify { width: 13px; height: 13px; }
.stores-state { display: flex; align-items: center; justify-content: center; gap: 10px; min-height: 260px; border: 1px dashed var(--store-line); color: var(--store-muted); }
.stores-state.error { color: var(--store-wine-dark); background: #f7e9e7; border-style: solid; }
.stores-state.error span { flex: 1; }
.stores-state.error button { min-height: 34px; padding: 0 12px; border: 1px solid var(--store-wine-dark); color: var(--store-wine-dark); background: transparent; cursor: pointer; font-family: 'DM Mono', monospace; font-size: 9px; text-transform: uppercase; }
.stores-state.error button:hover { color: #fff; background: var(--store-wine-dark); }
.stores-state .iconify { width: 18px; height: 18px; color: var(--store-wine); }
.stores-skeleton { display: block; height: 16px; margin-top: 16px; background: linear-gradient(90deg, rgba(154,64,85,.08), rgba(154,64,85,.18), rgba(154,64,85,.08)); animation: stores-shimmer 1.3s ease-in-out infinite; }
.stores-skeleton-title { width: 66%; height: 28px; }
.stores-skeleton-line.short { width: 45%; }
@keyframes stores-shimmer { 50% { opacity: .45; } }
.stores-page :deep(a:focus-visible), .stores-page :deep(button:focus-visible) { outline: 2px solid var(--store-wine); outline-offset: 2px; }
@media (max-width: 820px) { .stores-grid { grid-template-columns: 1fr; } .stores-card { padding: 22px; } .stores-state { flex-wrap: wrap; padding: 20px; } .stores-state.error span { flex-basis: calc(100% - 32px); } .stores-state.error button { margin-left: 32px; } }
@media (prefers-reduced-motion: reduce) { .stores-skeleton { animation: none; } }
</style>
