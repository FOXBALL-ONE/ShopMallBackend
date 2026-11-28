<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import type { ApiResult } from '~/types/http'

interface CustomerLegalSection {
  title: string
  paragraphs?: string[]
  bullets?: string[]
}

interface CustomerLegalDocument {
  document: 'privacy' | 'terms'
  updated_at: string
  intro: string
  notice: string
  sections: CustomerLegalSection[]
}

const document = ref<CustomerLegalDocument | null>(null)
const isLoading = ref(true)
const errorMessage = ref('')
const activeSection = ref(1)
const sections = computed(() => document.value?.sections || [])
let sectionObserver: IntersectionObserver | undefined

async function loadDocument() {
  isLoading.value = true
  errorMessage.value = ''
  try {
    const response = await $fetch<ApiResult<{ document: CustomerLegalDocument }>>('/content/legal/terms-of-service', {
      baseURL: useStorefrontApiBase(),
      headers: { Accept: 'application/json' }
    })
    document.value = response.data.document
  } catch {
    document.value = null
    errorMessage.value = 'The terms of service are temporarily unavailable. No fallback is shown because the legal text must be served from its source.'
  } finally {
    isLoading.value = false
  }
}

onMounted(() => {
  void loadDocument()
  sectionObserver = new IntersectionObserver(entries => {
    const visibleEntries = entries.filter(entry => entry.isIntersecting)
    if (!visibleEntries.length) return
    const nextSection = visibleEntries.sort((left, right) => left.boundingClientRect.top - right.boundingClientRect.top)[0]?.target.id.replace('legal-section-', '')
    if (nextSection) activeSection.value = Number(nextSection)
  }, { rootMargin: '-18% 0px -68% 0px', threshold: 0 })
  sectionElements().forEach(section => sectionObserver?.observe(section))
})
onBeforeUnmount(() => sectionObserver?.disconnect())

function sectionElements() {
  return Array.from(document.querySelectorAll<HTMLElement>('.legal-section[id]'))
}

useHead(() => ({ title: 'Terms of Service | Pelissa', meta: [{ name: 'description', content: 'Ordering, delivery, returns, account use and service terms for Pelissa.' }] }))
</script>

<template>
  <main class="store-page legal-page" aria-busy="isLoading">
    <StoreHeader />
    <header class="legal-heading"><div class="store-container legal-heading-inner"><p class="legal-heading-label">Terms</p><h1>Our shared agreement</h1><p v-if="document?.intro" class="legal-intro">{{ document.intro }}</p><p class="legal-meta"><UIcon name="i-lucide-calendar-days" aria-hidden="true" /><span>{{ document?.updated_at ? `Updated ${document.updated_at}` : 'Legal record' }}</span></p></div></header>
    <div class="store-container legal-layout">
      <aside class="legal-contents" aria-label="Contents"><p class="legal-contents-title">Contents</p><ol><li v-for="(section, index) in sections" :key="section.title"><a :href="`#legal-section-${index + 1}`" :aria-current="activeSection === index + 1 ? 'location' : undefined" @click="activeSection = index + 1"><span aria-hidden="true">{{ String(index + 1).padStart(2, '0') }}</span>{{ section.title }}</a></li></ol></aside>
      <article class="legal-copy">
        <div v-if="isLoading" class="legal-state" aria-live="polite"><UIcon name="i-lucide-loader-circle" class="is-spinning" /> Loading legal record…</div>
        <div v-else-if="errorMessage || !document" class="legal-state error" role="alert"><UIcon name="i-lucide-circle-alert" /><span>{{ errorMessage || 'The legal record could not be loaded.' }}</span><button type="button" @click="loadDocument">Retry</button></div>
        <template v-else>
          <p class="legal-notice"><UIcon name="i-lucide-info" aria-hidden="true" /><span>{{ document.notice }}</span></p>
          <section v-for="(section, index) in sections" :id="`legal-section-${index + 1}`" :key="section.title" class="legal-section"><p class="legal-section-number" aria-hidden="true">{{ String(index + 1).padStart(2, '0') }}</p><div class="legal-section-copy"><h2>{{ section.title }}</h2><p v-for="paragraph in section.paragraphs || []" :key="paragraph">{{ paragraph }}</p><ul v-if="section.bullets?.length"><li v-for="bullet in section.bullets" :key="bullet">{{ bullet }}</li></ul></div></section>
          <section class="legal-contact" aria-labelledby="terms-support-title"><div><p class="legal-contact-label">Questions</p><h2 id="terms-support-title">Contact the care team</h2><p>Contract and service questions are handled through private support.</p></div><NuxtLink class="store-button" to="/account/support-tickets">Contact support <UIcon name="i-lucide-arrow-up-right" aria-hidden="true" /></NuxtLink></section>
        </template>
      </article>
    </div>
    <StoreFooter />
  </main>
</template>

<style scoped>
.legal-page { min-height: 100vh; color: var(--store-ink); background: var(--store-paper); }
.legal-heading { border-top: 1px solid var(--store-line); border-bottom: 1px solid var(--store-line); background: var(--store-linen); }
.legal-heading-inner { padding-top: clamp(42px, 6vw, 74px); padding-bottom: clamp(40px, 5vw, 64px); }
.legal-heading-label, .legal-contents-title, .legal-contact-label { margin: 0; color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 10px; font-weight: 500; letter-spacing: .09em; text-transform: uppercase; }
.legal-heading h1 { max-width: 760px; margin: 13px 0 0; font-family: 'Playfair Display', Georgia, serif; font-size: clamp(38px, 5.1vw, 68px); font-weight: 500; letter-spacing: -.045em; line-height: .98; }
.legal-intro { max-width: 665px; margin: 22px 0 0; color: var(--store-muted); font-size: 15px; line-height: 1.75; }
.legal-meta { display: inline-flex; align-items: center; gap: 8px; margin: 25px 0 0; color: var(--store-muted); font-family: 'DM Mono', monospace; font-size: 10px; letter-spacing: .035em; text-transform: uppercase; }
.legal-meta .iconify { width: 14px; height: 14px; color: var(--store-wine); }
.legal-layout { display: grid; grid-template-columns: minmax(184px, 214px) minmax(0, 760px); justify-content: center; gap: clamp(22px, 2.7vw, 40px); padding-top: clamp(44px, 5.5vw, 74px); padding-bottom: clamp(70px, 9vw, 130px); }
.legal-contents { position: sticky; top: 22px; align-self: start; max-height: calc(100vh - 44px); padding: 15px 12px 15px 15px; overflow-y: auto; border: 1px solid var(--store-line); background: color-mix(in srgb, var(--store-linen) 68%, var(--store-paper)); scrollbar-color: var(--store-blush) transparent; scrollbar-width: thin; }
.legal-contents ol { display: flex; flex-direction: column; margin: 12px 0 0; padding: 0; border-top: 1px solid var(--store-line); list-style: none; }
.legal-contents li { border-bottom: 1px solid var(--store-line); }
.legal-contents a { display: grid; grid-template-columns: 25px minmax(0, 1fr); gap: 8px; padding: 10px 0; color: var(--store-muted); font-size: 12px; line-height: 1.4; text-decoration: none; transition: color .18s ease, padding-left .18s ease; }
.legal-contents a > span { color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 9px; }
.legal-contents a:hover, .legal-contents a[aria-current='location'] { color: var(--store-ink); padding-left: 3px; }
.legal-notice { display: flex; gap: 9px; margin: 0 0 34px; padding: 14px; color: #7b5428; background: #f6ecdb; font-size: 12px; line-height: 1.55; }
.legal-notice .iconify { width: 15px; height: 15px; flex: 0 0 auto; }
.legal-section { display: grid; grid-template-columns: 44px minmax(0,1fr); gap: 17px; padding: 34px 0; border-bottom: 1px solid var(--store-line); }
.legal-section:last-of-type { margin-bottom: 45px; }
.legal-section-number { color: var(--store-wine); font-family: 'Playfair Display', Georgia, serif; font-size: 23px; line-height: 1; }
.legal-section h2 { margin: 0; font-family: 'Playfair Display', Georgia, serif; font-size: clamp(27px, 3vw, 38px); font-weight: 500; letter-spacing: -.035em; line-height: 1; }
.legal-section p:not(.legal-section-number) { margin: 16px 0 0; color: var(--store-muted); font-size: 13px; line-height: 1.8; }
.legal-section ul { margin: 18px 0 0; padding-left: 19px; color: var(--store-muted); font-size: 13px; line-height: 1.8; }
.legal-contact { display: flex; align-items: center; justify-content: space-between; gap: 22px; margin-top: 36px; padding: 27px; border: 1px solid var(--store-line); background: var(--store-linen); }
.legal-contact h2 { margin: 0; font-family: 'Playfair Display', Georgia, serif; font-size: 30px; font-weight: 500; }
.legal-contact p:not(.legal-contact-label) { margin: 9px 0 0; color: var(--store-muted); font-size: 12px; }
.legal-contact .store-button { min-height: 44px; display: inline-flex; align-items: center; gap: 8px; padding: 0 16px; border: 1px solid var(--store-ink); color: #fff; background: var(--store-ink); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .06em; text-decoration: none; text-transform: uppercase; }
.legal-contact .store-button:hover { color: var(--store-ink); background: transparent; }
.legal-contact .iconify { width: 14px; height: 14px; }
.legal-state { min-height: 320px; display: flex; align-items: center; justify-content: center; gap: 9px; color: var(--store-muted); font-size: 12px; }
.legal-state.error { color: var(--store-wine-dark); background: #f7e9e7; }
.legal-state .iconify { width: 18px; height: 18px; }
.legal-state button { min-height: 36px; padding: 0 12px; border: 1px solid var(--store-ink); color: #fff; background: var(--store-ink); cursor: pointer; font-family: 'DM Mono', monospace; font-size: 9px; text-transform: uppercase; }
.is-spinning { animation: legal-spin .8s linear infinite; }
@keyframes legal-spin { to { transform: rotate(360deg); } }
.legal-page :deep(a:focus-visible), .legal-page :deep(button:focus-visible) { outline: 2px solid var(--store-wine); outline-offset: 2px; }
@media (max-width: 760px) { .legal-layout { grid-template-columns: 1fr; } .legal-contents { position: static; max-height: none; } .legal-section { grid-template-columns: 30px minmax(0,1fr); gap: 12px; } .legal-contact { align-items: flex-start; flex-direction: column; } }
@media (prefers-reduced-motion: reduce) { .is-spinning { animation: none; } }
</style>
