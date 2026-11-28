<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import type { ApiResult } from '~/types/http'

interface CustomerFaqItem {
  id: number
  question: string
  answer: string
  category: string
}

interface CustomerFaqSection {
  category: string
  items: CustomerFaqItem[]
}

const faqSections = ref<CustomerFaqSection[]>([])
const isLoading = ref(true)
const errorMessage = ref('')
const activeIndex = ref(0)
const flatFaqs = computed(() => faqSections.value.flatMap(section => section.items))

async function loadFaqs() {
  isLoading.value = true
  errorMessage.value = ''
  try {
    const response = await $fetch<ApiResult<{ sections: CustomerFaqSection[] }>>('/content/faqs', {
      baseURL: useStorefrontApiBase(),
      headers: { Accept: 'application/json' }
    })
    faqSections.value = response.data.sections || []
    activeIndex.value = 0
  } catch {
    faqSections.value = []
    errorMessage.value = 'FAQ content is temporarily unavailable.'
  } finally {
    isLoading.value = false
  }
}

onMounted(() => void loadFaqs())
useHead(() => ({ title: 'Questions | Pelissa', meta: [{ name: 'description', content: 'Fit, delivery, care and returns guidance for lingerie pieces.' }] }))
</script>

<template>
  <main class="store-page faq-page" aria-busy="isLoading">
    <HelpCenterShell eyebrow="Guidance" title="Considered answers" intro="Fit, delivery, care and returns guidance, grouped for quick reading." index="04">
      <div class="faq-layout">
        <aside class="faq-aside"><p class="store-eyebrow">Service guide</p><h2>Fit and care</h2><p>Answers are curated by the concierge team and refreshed with each collection.</p><NuxtLink class="store-button" to="/contact-us">Contact us <UIcon name="i-lucide-arrow-up-right" /></NuxtLink></aside>
        <section class="faq-list" :aria-label="`Frequently asked questions, ${flatFaqs.length} entries`" aria-live="polite">
          <div v-if="isLoading" class="faq-state"><UIcon name="i-lucide-loader-circle" class="is-spinning" /> Loading guidance…</div>
          <div v-else-if="errorMessage" class="faq-state error" role="alert"><UIcon name="i-lucide-circle-alert" /><span>{{ errorMessage }}</span><button type="button" @click="loadFaqs">Retry</button></div>
          <div v-else-if="!flatFaqs.length" class="faq-state"><UIcon name="i-lucide-inbox" /> No guidance is available right now.</div>
          <template v-else>
            <div v-for="(section, sectionIndex) in faqSections" :key="section.category" class="faq-section">
              <h2>{{ section.category }}</h2>
              <article v-for="(faq, itemIndex) in section.items" :key="faq.id" class="faq-item" :class="{ open: activeIndex === sectionIndex * 100 + itemIndex }">
                <button type="button" :aria-expanded="activeIndex === sectionIndex * 100 + itemIndex" @click="activeIndex = activeIndex === sectionIndex * 100 + itemIndex ? -1 : sectionIndex * 100 + itemIndex">
                  <span class="faq-number">{{ String(sectionIndex + 1).padStart(2, '0') }}.{{ String(itemIndex + 1).padStart(2, '0') }}</span>
                  <span class="faq-question">{{ faq.question }}</span>
                  <UIcon :name="activeIndex === sectionIndex * 100 + itemIndex ? 'i-lucide-minus' : 'i-lucide-plus'" />
                </button>
                <div v-show="activeIndex === sectionIndex * 100 + itemIndex" class="faq-answer"><p>{{ faq.answer }}</p></div>
              </article>
            </div>
          </template>
        </section>
      </div>
    </HelpCenterShell>
  </main>
</template>

<style scoped>
.faq-layout { display: grid; grid-template-columns: minmax(240px, .62fr) minmax(0, 1.38fr); gap: 14px; align-items: start; }
.faq-aside { position: sticky; top: 24px; padding: 31px 27px; color: #fff; background: var(--store-ink); }
.faq-aside .store-eyebrow { color: var(--store-blush); }
.faq-aside h2 { margin: 0; font-family: 'Playfair Display', Georgia, serif; font-size: 34px; font-weight: 500; letter-spacing: -.035em; line-height: 1.05; }
.faq-aside p:not(.store-eyebrow) { margin: 15px 0 28px; color: #c9bfc2; font-size: 12px; line-height: 1.65; }
.faq-aside .store-button { min-height: 43px; display: inline-flex; align-items: center; gap: 8px; padding: 0 15px; border: 1px solid var(--store-blush); color: var(--store-ink); background: var(--store-blush); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .06em; text-decoration: none; text-transform: uppercase; }
.faq-aside .store-button:hover { color: #fff; background: transparent; }
.faq-aside .iconify { width: 14px; height: 14px; }
.faq-list { border-top: 1px solid var(--store-line); }
.faq-section h2 { margin: 35px 0 0; font-family: 'Playfair Display', Georgia, serif; font-size: 30px; font-weight: 500; letter-spacing: -.035em; }
.faq-section h2 + .faq-item { margin-top: 18px; }
.faq-item { border: 1px solid var(--store-line); background: rgba(255,255,255,.45); transition: background .2s ease; }
.faq-item.open { background: #fffdfb; }
.faq-item button { width: 100%; display: grid; grid-template-columns: 50px minmax(0,1fr) 20px; gap: 15px; align-items: center; padding: 23px 21px; border: 0; color: var(--store-ink); background: transparent; cursor: pointer; text-align: left; }
.faq-item button:hover { color: var(--store-wine); }
.faq-number { color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .08em; }
.faq-question { font-family: 'Playfair Display', Georgia, serif; font-size: 20px; line-height: 1.2; }
.faq-item button > .iconify { justify-self: end; color: var(--store-wine); width: 17px; height: 17px; }
.faq-answer { padding: 0 56px 24px 86px; }
.faq-answer p { max-width: 630px; margin: 0; color: var(--store-muted); font-size: 12px; line-height: 1.7; }
.faq-state { min-height: 210px; display: flex; align-items: center; justify-content: center; gap: 9px; color: var(--store-muted); font-size: 12px; }
.faq-state.error { color: var(--store-wine-dark); background: #f7e9e7; }
.faq-state .iconify { width: 18px; height: 18px; }
.faq-state button { min-height: 36px; padding: 0 12px; border: 1px solid var(--store-ink); color: #fff; background: var(--store-ink); cursor: pointer; font-family: 'DM Mono', monospace; font-size: 9px; text-transform: uppercase; }
.is-spinning { animation: faq-spin .8s linear infinite; }
@keyframes faq-spin { to { transform: rotate(360deg); } }
.faq-page :deep(a:focus-visible), .faq-page :deep(button:focus-visible) { outline: 2px solid var(--store-wine); outline-offset: 2px; }
@media (max-width: 720px) { .faq-layout { grid-template-columns: 1fr; } .faq-aside { position: static; } .faq-item button { padding: 18px 14px; grid-template-columns: 38px minmax(0,1fr) 18px; gap: 10px; } .faq-answer { padding: 0 18px 20px 62px; } }
@media (prefers-reduced-motion: reduce) { .is-spinning { animation: none; } }
</style>
