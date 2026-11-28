<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useHttp } from '~/composables/useHttp'

interface CareerRole {
  id: string
  title: string
  summary: string
  location: string
  employment_type: string
  updated_at: string | null
}

interface CareerProgram {
  id: string
  title: string
  summary: string
  location: string
  employment_type: string
  departments: string[]
  roles: CareerRole[]
  application_note: string | null
}

const http = useHttp()
const programs = ref<CareerProgram[]>([])
const isLoading = ref(true)
const errorMessage = ref('')
const activeDepartment = ref('')
const departments = computed(() => Array.from(new Set(programs.value.flatMap(program => program.departments))).sort())
const filteredPrograms = computed(() => activeDepartment.value
  ? programs.value.filter(program => program.departments.includes(activeDepartment.value))
  : programs.value)

async function loadCareers() {
  isLoading.value = true
  errorMessage.value = ''
  try {
    const result = await http.get<{ careers: CareerProgram[] }>('/content/careers')
    programs.value = result.careers ?? []
  } catch {
    programs.value = []
    errorMessage.value = 'Openings are temporarily unavailable.'
  } finally {
    isLoading.value = false
  }
}

onMounted(() => void loadCareers())

useHead(() => ({
  title: 'Careers | Pelissa',
  meta: [{ name: 'description', content: 'Join an international lingerie house built on fit, material and quiet craft.' }]
}))
</script>

<template>
  <main class="store-page careers-page" aria-busy="isLoading">
    <StoreHeader />

    <section class="careers-hero">
      <div class="store-container careers-hero-inner">
        <p class="store-eyebrow">People</p>
        <h1>Work in the details</h1>
        <p>Pelissa develops lingerie across markets with a small team of pattern makers, product thinkers and service specialists.</p>
        <a class="careers-mail" href="mailto:careers@pelissa.com">careers@pelissa.com <UIcon name="i-lucide-arrow-up-right" /></a>
      </div>
    </section>

    <section class="store-container careers-body" aria-live="polite">
      <div v-if="errorMessage" class="careers-state error" role="alert">
        <UIcon name="i-lucide-circle-alert" />
        <span>{{ errorMessage }}</span>
        <button type="button" @click="loadCareers">Retry</button>
      </div>

      <div v-else-if="isLoading" class="careers-grid" aria-hidden="true">
        <article v-for="index in 4" :key="index" class="careers-card skeleton">
          <span class="careers-skeleton careers-skeleton-title" />
          <span class="careers-skeleton careers-skeleton-line" />
          <span class="careers-skeleton careers-skeleton-line short" />
        </article>
      </div>

      <div v-else-if="!filteredPrograms.length" class="careers-state">
        <UIcon name="i-lucide-inbox" />
        <p>No roles are open at the moment.</p>
      </div>

      <template v-else>
        <div class="careers-toolbar">
          <button
            v-for="department in departments"
            :key="department"
            type="button"
            :aria-pressed="activeDepartment === department"
            @click="activeDepartment = activeDepartment === department ? '' : department"
          >
            {{ department }}
          </button>
        </div>

        <div class="careers-grid">
          <article v-for="program in filteredPrograms" :key="program.id" class="careers-card">
            <div class="careers-program-meta">
              <span>{{ program.location }}</span>
              <span>{{ program.employment_type }}</span>
            </div>
            <h2>{{ program.title }}</h2>
            <p>{{ program.summary }}</p>
            <ul class="careers-departments" aria-label="Departments">
              <li v-for="department in program.departments" :key="department">{{ department }}</li>
            </ul>
            <div v-if="program.roles.length" class="careers-roles">
              <article v-for="role in program.roles" :key="role.id" class="careers-role">
                <div>
                  <h3>{{ role.title }}</h3>
                  <p>{{ role.summary }}</p>
                </div>
                <span>{{ role.location }} · {{ role.employment_type }}</span>
              </article>
            </div>
            <p v-if="program.application_note" class="careers-note">{{ program.application_note }}</p>
          </article>
        </div>
      </template>
    </section>

    <StoreFooter />
  </main>
</template>

<style scoped>
.careers-hero { position: relative; padding: clamp(68px, 8vw, 128px) 0; color: var(--store-paper); background: var(--store-wine); }
.careers-hero-inner { max-width: 820px; }
.careers-hero h1 { max-width: 740px; margin: 0; color: rgba(255,255,255,.98); font-family: 'Playfair Display', Georgia, serif; font-size: clamp(48px, 6.4vw, 96px); font-weight: 500; letter-spacing: -.05em; line-height: .95; }
.careers-hero p { max-width: 600px; margin: 24px 0 0; color: rgba(251,247,245,.82); font-size: 15px; line-height: 1.75; }
.careers-mail { display: inline-flex; align-items: center; gap: 8px; margin-top: 32px; color: var(--store-paper); font-family: 'DM Mono', monospace; font-size: 10px; letter-spacing: .08em; text-decoration: none; text-transform: uppercase; }
.careers-mail:hover { color: #fff; }
.careers-mail .iconify { width: 14px; height: 14px; }
.careers-body { padding-top: clamp(50px, 6vw, 80px); padding-bottom: clamp(72px, 9vw, 128px); }
.careers-toolbar { display: flex; flex-wrap: wrap; gap: 9px; margin-bottom: 36px; }
.careers-toolbar button { min-height: 34px; padding: 0 13px; border: 1px solid var(--store-line); color: var(--store-muted); background: transparent; cursor: pointer; font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .06em; text-transform: uppercase; }
.careers-toolbar button:hover, .careers-toolbar button[aria-pressed='true'] { color: var(--store-paper); background: var(--store-ink); border-color: var(--store-ink); }
.careers-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 16px; }
.careers-card { padding: 28px; border: 1px solid var(--store-line); background: rgba(255,255,255,.58); }
.careers-card.skeleton { background: rgba(255,255,255,.5); }
.careers-program-meta { display: flex; justify-content: space-between; gap: 12px; color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .05em; text-transform: uppercase; }
.careers-card h2 { margin: 18px 0 0; color: var(--store-ink); font-family: 'Playfair Display', Georgia, serif; font-size: clamp(28px, 2.8vw, 40px); font-weight: 500; letter-spacing: -.035em; line-height: 1.05; }
.careers-card > p:not(.careers-note) { margin: 15px 0 0; color: var(--store-muted); font-size: 13px; line-height: 1.7; }
.careers-departments { display: flex; flex-wrap: wrap; gap: 7px; margin: 22px 0 0; padding: 0; list-style: none; }
.careers-departments li { min-height: 27px; display: inline-flex; align-items: center; padding: 0 9px; border: 1px solid rgba(154,64,85,.28); color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 9px; }
.careers-roles { margin-top: 24px; border-top: 1px solid var(--store-line); }
.careers-role { display: flex; align-items: flex-start; justify-content: space-between; gap: 20px; padding: 17px 0; border-bottom: 1px solid var(--store-line); }
.careers-role:last-child { border-bottom: 0; padding-bottom: 0; }
.careers-role h3 { margin: 0; color: var(--store-ink); font-family: 'Playfair Display', Georgia, serif; font-size: 22px; font-weight: 500; }
.careers-role p { margin: 7px 0 0; color: var(--store-muted); font-size: 12px; line-height: 1.6; }
.careers-role > span { flex: 0 0 auto; color: var(--store-muted); font-family: 'DM Mono', monospace; font-size: 9px; text-transform: uppercase; }
.careers-note { margin-top: 24px; padding-top: 18px; border-top: 1px solid var(--store-line); color: var(--store-wine-dark); font-size: 12px; line-height: 1.6; }
.careers-state { display: flex; align-items: center; justify-content: center; gap: 10px; min-height: 260px; border: 1px dashed var(--store-line); color: var(--store-muted); }
.careers-state.error { color: var(--store-wine-dark); background: #f7e9e7; border-style: solid; }
.careers-state.error span { flex: 1; }
.careers-state.error button { min-height: 34px; padding: 0 12px; border: 1px solid var(--store-wine-dark); color: var(--store-wine-dark); background: transparent; cursor: pointer; font-family: 'DM Mono', monospace; font-size: 9px; text-transform: uppercase; }
.careers-state.error button:hover { color: #fff; background: var(--store-wine-dark); }
.careers-state .iconify { width: 18px; height: 18px; color: var(--store-wine); }
.careers-skeleton { display: block; height: 16px; margin-top: 16px; background: linear-gradient(90deg, rgba(154,64,85,.08), rgba(154,64,85,.18), rgba(154,64,85,.08)); animation: careers-shimmer 1.3s ease-in-out infinite; }
.careers-skeleton-title { width: 70%; height: 28px; }
.careers-skeleton-line.short { width: 46%; }
@keyframes careers-shimmer { 50% { opacity: .45; } }
.careers-page :deep(a:focus-visible), .careers-page :deep(button:focus-visible) { outline: 2px solid var(--store-wine); outline-offset: 2px; }
@media (max-width: 820px) { .careers-grid { grid-template-columns: 1fr; } .careers-role { align-items: flex-start; flex-direction: column; gap: 8px; } .careers-state { flex-wrap: wrap; padding: 20px; } .careers-state.error span { flex-basis: calc(100% - 32px); } .careers-state.error button { margin-left: 32px; } }
@media (prefers-reduced-motion: reduce) { .careers-skeleton { animation: none; } }
</style>
