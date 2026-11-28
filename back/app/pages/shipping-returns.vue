<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import type { ApiResult } from '~/types/http'

interface CustomerShippingPolicy {
  standard_min_days: number
  standard_max_days: number
  free_shipping_threshold: number
  return_window_days: number
  express_days: string
  notes: string[]
}

const policy = ref<CustomerShippingPolicy | null>(null)
const isLoading = ref(true)
const errorMessage = ref('')
const fallbackNotes = [
  'Dispatch windows are confirmed at checkout and may vary during collection launches.',
  'Return eligibility is checked against delivery date and hygiene guidelines.',
  'Private-fit pieces follow a separate exchange path; contact support before posting.'
]

const standardDays = computed(() => policy.value ? `${policy.value.standard_min_days}–${policy.value.standard_max_days}` : '3–5')
const freeThreshold = computed(() => policy.value ? `$${policy.value.free_shipping_threshold}` : '$79')
const returnDays = computed(() => policy.value ? String(policy.value.return_window_days) : '30')
const expressDays = computed(() => policy.value?.express_days || '1–2 business days')
const notes = computed(() => policy.value?.notes?.length ? policy.value.notes : fallbackNotes)

async function loadPolicy() {
  isLoading.value = true
  errorMessage.value = ''
  try {
    const response = await $fetch<ApiResult<{ policy: CustomerShippingPolicy }>>('/content/shipping-policy', {
      baseURL: useStorefrontApiBase(),
      headers: { Accept: 'application/json' }
    })
    policy.value = response.data.policy
  } catch {
    policy.value = null
    errorMessage.value = 'Live policy values are temporarily unavailable; standard guidance is shown below.'
  } finally {
    isLoading.value = false
  }
}

onMounted(() => void loadPolicy())
useHead(() => ({ title: 'Shipping and returns | Pelissa', meta: [{ name: 'description', content: 'Dispatch timelines, free-shipping thresholds and return guidance.' }] }))
</script>

<template>
  <main class="store-page policy-page" aria-busy="isLoading">
    <HelpCenterShell eyebrow="Delivery and returns" title="Made to arrive calmly" intro="Clear dispatch windows, thresholds and a quiet process for exchanges or returns." index="01">
      <div v-if="errorMessage" class="policy-notice" role="status"><UIcon name="i-lucide-info" /><span>{{ errorMessage }}</span><button type="button" @click="loadPolicy">Refresh</button></div>
      <div class="policy-grid">
        <section class="policy-card policy-card-featured">
          <p class="store-eyebrow">Delivery</p>
          <h2>Standard dispatch</h2>
          <p>Orders are prepared before release to the carrier; timelines begin at dispatch.</p>
          <div class="policy-stat-row"><div><strong>{{ standardDays }}</strong><span>Standard business days</span></div><div><strong>{{ freeThreshold }}</strong><span>Free shipping threshold</span></div><div><strong>{{ returnDays }}</strong><span>Return window days</span></div></div>
        </section>
        <section class="policy-card"><span class="policy-card-number">01</span><h3>Standard delivery</h3><p>Tracked parcels ship within the selected service window and update as the carrier scans.</p><span class="policy-meta">{{ standardDays }} business days</span></section>
        <section class="policy-card"><span class="policy-card-number">02</span><h3>Express delivery</h3><p>Choose a faster route at checkout where the destination supports it.</p><span class="policy-meta">{{ expressDays }}</span></section>
        <section class="policy-card policy-card-wide"><div><p class="store-eyebrow">Returns</p><h2>A considered exchange</h2></div><ol class="policy-steps"><li><span>01</span><p>Contact support within {{ returnDays }} days of delivery.</p></li><li><span>02</span><p>Keep the original packaging and attach the dispatch note.</p></li><li><span>03</span><p>We confirm eligibility and issue the return path.</p></li></ol></section>
      </div>
      <section class="policy-note"><UIcon name="i-lucide-circle-help" /><p>{{ notes.join(' ') }}</p><NuxtLink class="text-link" to="/contact-us">Contact support <UIcon name="i-lucide-arrow-up-right" /></NuxtLink></section>
    </HelpCenterShell>
  </main>
</template>

<style scoped>
.policy-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 14px; }
.policy-card { position: relative; min-height: 220px; padding: 28px; border: 1px solid var(--store-line); background: rgba(255,255,255,.62); }
.policy-card-featured { grid-column: 1 / -1; min-height: auto; padding: 35px; background: var(--store-ink); color: #fff; }
.policy-card-featured .store-eyebrow, .policy-card-wide .store-eyebrow { color: var(--store-blush); }
.policy-card h2 { margin: 0; font-family: 'Playfair Display', Georgia, serif; font-size: clamp(32px, 4vw, 52px); font-weight: 500; letter-spacing: -.035em; line-height: 1; }
.policy-card-featured > p:not(.store-eyebrow) { max-width: 620px; margin: 15px 0 0; color: #c9bfc2; font-size: 13px; line-height: 1.65; }
.policy-stat-row { display: flex; flex-wrap: wrap; gap: 42px; margin-top: 32px; padding-top: 22px; border-top: 1px solid rgba(255,255,255,.2); }
.policy-stat-row div { display: flex; flex-direction: column; gap: 5px; }
.policy-stat-row strong { font-family: 'Playfair Display', Georgia, serif; font-size: 31px; font-weight: 500; }
.policy-stat-row span, .policy-meta { color: var(--store-muted); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .06em; text-transform: uppercase; }
.policy-stat-row span { color: #c9bfc2; }
.policy-card-number { color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .08em; }
.policy-card h3 { margin: 28px 0 10px; font-family: 'Playfair Display', Georgia, serif; font-size: 28px; font-weight: 500; letter-spacing: -.03em; }
.policy-card > p:not(.store-eyebrow) { margin: 0 0 24px; color: var(--store-muted); font-size: 12px; line-height: 1.65; }
.policy-card-wide { grid-column: 1 / -1; display: grid; grid-template-columns: minmax(220px, .65fr) minmax(0, 1.35fr); gap: 40px; min-height: auto; background: var(--store-linen); }
.policy-steps { display: grid; gap: 0; margin: 0; padding: 0; list-style: none; }
.policy-steps li { display: grid; grid-template-columns: 35px 1fr; gap: 14px; padding: 0 0 19px; border-bottom: 1px solid var(--store-line); }
.policy-steps li + li { padding-top: 19px; }
.policy-steps li:last-child { padding-bottom: 0; border-bottom: 0; }
.policy-steps span { color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 9px; }
.policy-steps p { margin: 0; color: var(--store-ink); font-size: 12px; line-height: 1.6; }
.policy-note { display: flex; align-items: center; gap: 12px; margin-top: 17px; padding: 17px 20px; border: 1px solid var(--store-line); color: var(--store-muted); background: rgba(241,232,231,.35); font-size: 11px; line-height: 1.5; }
.policy-notice { display: flex; align-items: center; gap: 10px; margin-bottom: 17px; padding: 13px 16px; color: #7b5428; background: #f6ecdb; font-size: 12px; }
.policy-notice .iconify { width: 16px; height: 16px; flex: 0 0 auto; }
.policy-notice span { flex: 1; }
.policy-notice button { border: 0; color: inherit; background: none; cursor: pointer; font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .08em; text-transform: uppercase; }
.policy-note > .iconify { flex: 0 0 auto; color: var(--store-wine); width: 18px; height: 18px; }
.policy-note p { flex: 1; margin: 0; }
.text-link { display: inline-flex; align-items: center; gap: 5px; flex: 0 0 auto; color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .05em; text-decoration: none; text-transform: uppercase; }
.text-link:hover { color: var(--store-ink); }
.text-link .iconify { width: 13px; height: 13px; }
.policy-page :deep(a:focus-visible), .policy-page :deep(button:focus-visible) { outline: 2px solid var(--store-wine); outline-offset: 2px; }
@media (max-width: 650px) { .policy-grid, .policy-card-wide { grid-template-columns: 1fr; } .policy-card-featured, .policy-card-wide { grid-column: auto; } .policy-card { padding: 22px; } .policy-note, .policy-notice { align-items: flex-start; flex-wrap: wrap; } .policy-note p { flex-basis: calc(100% - 32px); } .policy-note .text-link { margin-left: 32px; } }
</style>
