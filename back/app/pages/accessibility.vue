<script setup lang="ts">
import { computed } from 'vue'

type AccessibilityStatement = {
  statement_version: string
  last_reviewed_at: string
  conformance_status: 'CONFORMS' | 'PARTIALLY_CONFORMS' | 'NOT_CONFORMS' | 'UNDER_REVIEW'
  standards: string[]
  contact_url: string
  contact_email: string
}

const http = useHttp()
const { locale } = useStorefrontI18n()

const {
  data: statement,
  status,
  error,
  refresh,
} = await useAsyncData<AccessibilityStatement | null>(
  'other-accessibility-statement',
  async () => {
    const response = await http.get<{ statement: AccessibilityStatement }>('/accessibility/statement')
    return response.statement
  },
  { default: () => null },
)

const standards = computed(() => statement.value?.standards?.length ? statement.value.standards : ['WCAG 2.1 Level AA'])
const conformanceLabel = computed(() => statement.value
  ? statement.value.conformance_status.replaceAll('_', ' ').toLocaleLowerCase()
  : 'Under review')
const lastReviewed = computed(() => {
  const value = statement.value?.last_reviewed_at
  return value ? new Intl.DateTimeFormat(locale.value, { dateStyle: 'long' }).format(new Date(value)) : '—'
})

const commitments = [
  { title: 'Perceivable', copy: 'Meaningful alt text, contrast checks, and captions for moving media.' },
  { title: 'Operable', copy: 'Visible focus, full keyboard use, and controls with clear names and states.' },
  { title: 'Understandable', copy: 'Plain product language, predictable layout, and explicit validation rules.' },
  { title: 'Robust', copy: 'Semantic HTML, live regions for request states, and resilient fallbacks.' },
]

const routes = [
  { label: 'Report an issue', href: '/contact-us' },
  { label: 'Store policies', href: '/shipping-returns' },
  { label: 'Service status', href: '/status' },
]

useHead(() => ({
  title: 'Accessibility — Pelissa',
  meta: [{ name: 'description', content: 'Our accessibility commitments, review status, and feedback routes.' }],
}))
</script>

<template>
  <div class="editorial-page">
    <StoreHeader />
    <main :aria-busy="status === 'pending'">
      <section class="page-masthead">
        <p class="masthead-kicker">Operations / Access</p>
        <h1>Dressing should<br>be open to all.</h1>
        <p class="masthead-lede">We review the storefront for usability with assistive technology and publish what we know.</p>
      </section>

      <section class="accessibility-zone">
        <div v-if="status === 'pending'" class="statement-card" role="status" aria-live="polite" aria-busy="true">
          <p>Loading accessibility statement…</p>
        </div>
        <div v-else-if="error" class="statement-card" role="alert" aria-live="assertive">
          <UIcon name="i-lucide-cloud-alert" />
          <h2>Statement unavailable</h2>
          <p>The accessibility service did not respond. The commitments below still describe this storefront.</p>
          <button type="button" @click="refresh()">Retry</button>
        </div>
        <div v-else-if="!statement" class="statement-card" aria-live="polite">
          <UIcon name="i-lucide-file-question" />
          <h2>No published statement</h2>
          <p>The service has not returned an official statement. Contact us for details.</p>
          <NuxtLink to="/contact-us">Contact us</NuxtLink>
        </div>
        <article v-else class="statement-card loaded">
          <span>{{ statement.statement_version }}</span>
          <h2>{{ conformanceLabel }}</h2>
          <p>Reviewed {{ lastReviewed }}.</p>
          <div class="standard-list">
            <small v-for="standard in standards" :key="standard">{{ standard }}</small>
          </div>
          <div class="statement-actions">
            <a :href="statement.contact_url || routes[0]?.href">Feedback</a>
            <a :href="`mailto:${statement.contact_email}`">Email</a>
          </div>
        </article>
      </section>

      <section class="commitment-zone">
        <div class="section-head">
          <p>Practice</p>
          <h2>How we build<br>for access.</h2>
        </div>
        <div class="commitment-grid">
          <article v-for="commitment in commitments" :key="commitment.title">
            <h3>{{ commitment.title }}</h3>
            <p>{{ commitment.copy }}</p>
          </article>
        </div>
      </section>

      <section class="feedback-zone">
        <div class="section-head">
          <p>Feedback</p>
          <h2>Tell us what<br>is in the way.</h2>
        </div>
        <div class="route-grid">
          <NuxtLink v-for="route in routes" :key="route.href" :to="route.href">
            {{ route.label }}
            <UIcon name="i-lucide-arrow-up-right" />
          </NuxtLink>
        </div>
      </section>
    </main>
    <StoreFooter />
  </div>
</template>

<style scoped>
.editorial-page main {
  min-width: 0;
  color: var(--store-ink);
  background: var(--store-paper);
}

.page-masthead {
  width: min(100% - clamp(32px, 8vw, 128px), 1200px);
  margin-inline: auto;
  padding: clamp(72px, 11vw, 145px) 0 clamp(50px, 7vw, 96px);
}

.masthead-kicker {
  margin: 0;
  color: var(--store-wine);
  font-family: 'DM Mono', monospace;
  font-size: 10px;
  letter-spacing: .18em;
  text-transform: uppercase;
}

.page-masthead h1 {
  max-width: 760px;
  margin: 28px 0 0;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(52px, 7.6vw, 112px);
  font-weight: 500;
  letter-spacing: -.03em;
  line-height: .97;
}

.masthead-lede {
  max-width: 470px;
  margin: 28px 0 0;
  color: var(--store-muted);
  font-size: 18px;
  line-height: 1.7;
}

.accessibility-zone,
.commitment-zone,
.feedback-zone,
.section-head {
  width: min(100% - clamp(32px, 8vw, 128px), 1200px);
  margin-inline: auto;
}

.accessibility-zone {
  padding-bottom: clamp(70px, 10vw, 130px);
}

.statement-card {
  min-height: 360px;
  display: grid;
  align-content: center;
  justify-items: flex-start;
  gap: 18px;
  padding: clamp(28px, 4vw, 62px);
  border: 1px solid var(--store-line);
  background: var(--store-linen);
}

.statement-card .iconify {
  width: 26px;
  height: 26px;
  color: var(--store-wine);
}

.statement-card span {
  color: var(--store-wine);
  font-family: 'DM Mono', monospace;
  font-size: 10px;
  letter-spacing: .2em;
  text-transform: uppercase;
}

.statement-card h2 {
  margin: 0;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(38px, 5vw, 70px);
  font-weight: 500;
  line-height: 1;
}

.statement-card p {
  max-width: 520px;
  margin: 0;
  color: var(--store-muted);
  line-height: 1.65;
}

.standard-list {
  display: flex;
  flex-wrap: wrap;
  gap: 10px;
}

.standard-list small {
  padding: 8px 12px;
  border: 1px solid var(--store-line);
  color: var(--store-ink);
  font-family: 'DM Mono', monospace;
}

.statement-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 12px;
}

.statement-card button,
.statement-card a {
  min-height: 46px;
  display: inline-flex;
  align-items: center;
  padding: 0 20px;
  border: 1px solid var(--store-ink);
  color: var(--store-ink);
  background: transparent;
  font-family: 'DM Mono', monospace;
  font-size: 10px;
  letter-spacing: .08em;
  text-decoration: none;
  text-transform: uppercase;
}

.statement-card button:hover,
.statement-card a:hover {
  color: var(--store-paper);
  background: var(--store-ink);
}

.statement-card button:focus-visible,
.statement-card a:focus-visible {
  outline: 2px solid var(--store-wine);
  outline-offset: 3px;
}

.section-head {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
  margin-bottom: 38px;
}

.section-head p {
  margin: 0;
  color: var(--store-wine);
  font-family: 'DM Mono', monospace;
  font-size: 10px;
  letter-spacing: .18em;
  text-transform: uppercase;
}

.section-head h2 {
  margin: 0;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(34px, 4.4vw, 62px);
  font-weight: 500;
  line-height: 1.03;
}

.commitment-zone,
.feedback-zone {
  padding-bottom: clamp(80px, 10vw, 150px);
}

.commitment-grid,
.route-grid {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 18px;
}

.commitment-grid article {
  min-height: 240px;
  display: grid;
  align-content: space-between;
  padding: 30px;
  border: 1px solid var(--store-line);
  background: rgba(255, 255, 255, .55);
}

.commitment-grid h3 {
  margin: 0;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: 30px;
  font-weight: 500;
}

.commitment-grid p {
  margin: 0;
  color: var(--store-muted);
  line-height: 1.65;
}

.route-grid {
  grid-template-columns: repeat(3, minmax(0, 1fr));
}

.route-grid a {
  min-height: 180px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 20px;
  padding: 28px;
  border: 1px solid var(--store-line);
  color: var(--store-ink);
  background: var(--store-linen);
  text-decoration: none;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(24px, 2.6vw, 36px);
  font-weight: 500;
}

.route-grid a .iconify {
  width: 22px;
  height: 22px;
  color: var(--store-wine);
}

.route-grid a:hover {
  border-color: var(--store-wine);
  background: rgba(154, 64, 85, .08);
}

.route-grid a:focus-visible {
  outline: 2px solid var(--store-wine);
  outline-offset: 4px;
}

@media (max-width: 1000px) {
  .commitment-grid,
  .route-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}

@media (max-width: 780px) {
  .section-head,
  .commitment-grid,
  .route-grid {
    grid-template-columns: 1fr;
  }
}
</style>
