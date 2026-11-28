<script setup lang="ts">
import { computed } from 'vue'

type ServiceStatus = {
  service_name: string
  operational: boolean
  status: 'OPERATIONAL' | 'DEGRADED' | 'OUTAGE' | 'MAINTENANCE'
  message: string
  checked_at: string
  incidents: Array<{
    incident_id: number
    title: string
    severity: 'LOW' | 'MEDIUM' | 'HIGH'
    status: 'INVESTIGATING' | 'IDENTIFIED' | 'MONITORING' | 'RESOLVED'
    started_at: string
    resolved_at: string | null
    updates: Array<{ update_id: number; body: string; created_at: string }>
  }>
}

type StatusResponse = {
  overall_status: 'OPERATIONAL' | 'DEGRADED' | 'OUTAGE' | 'MAINTENANCE'
  generated_at: string
  services: ServiceStatus[]
}

const http = useHttp()
const { locale } = useStorefrontI18n()

const fallbackResponse: StatusResponse = {
  overall_status: 'DEGRADED',
  generated_at: '',
  services: [
    { service_name: 'Catalog', operational: false, status: 'DEGRADED', message: 'Catalog requests are slow or unavailable.', checked_at: '', incidents: [] },
    { service_name: 'Orders', operational: false, status: 'DEGRADED', message: 'Order creation may be delayed.', checked_at: '', incidents: [] },
    { service_name: 'Payments', operational: false, status: 'DEGRADED', message: 'Payment status cannot be confirmed.', checked_at: '', incidents: [] },
  ],
}

const {
  data: currentStatus,
  status: requestStatus,
  refresh,
} = await useAsyncData<StatusResponse>(
  'other-service-status',
  async () => {
    try {
      return await http.get<StatusResponse>('/status')
    } catch {
      return fallbackResponse
    }
  },
  { default: () => fallbackResponse },
)

const services = computed(() => currentStatus.value.services ?? [])
const hasLiveStatus = computed(() => currentStatus.value.generated_at !== '')
const statusLabel = computed(() => currentStatus.value.overall_status.replaceAll('_', ' ').toLocaleLowerCase())
const operationalCount = computed(() => services.value.filter(service => service.operational).length)

function formatDate(value: string) {
  if (!value) return '—'
  return new Intl.DateTimeFormat(locale.value, { dateStyle: 'medium', timeStyle: 'short' }).format(new Date(value))
}

useHead(() => ({
  title: 'Service Status — Pelissa',
  meta: [{ name: 'description', content: 'A transparent view of storefront service availability and active incidents.' }],
}))
</script>

<template>
  <div class="editorial-page">
    <StoreHeader />
    <main :aria-busy="requestStatus === 'pending'">
      <section class="page-masthead">
        <p class="masthead-kicker">Operations / Status</p>
        <h1>Clear when<br>it matters.</h1>
        <p class="masthead-lede">Service availability is displayed without decoration. If the status API is unavailable, this page says so.</p>
      </section>

      <section class="status-zone">
        <div v-if="requestStatus === 'pending'" class="status-hero" role="status" aria-live="polite" aria-busy="true">
          <p>Checking services…</p>
        </div>
        <template v-else>
          <div class="status-hero" :class="{ operational: currentStatus.overall_status === 'OPERATIONAL' }" aria-live="polite">
            <span>{{ statusLabel }}</span>
            <strong>{{ operationalCount }}/{{ services.length }} services operational</strong>
            <small v-if="hasLiveStatus">Generated {{ formatDate(currentStatus.generated_at) }}</small>
            <small v-else role="alert">Status API unavailable. The display below is a cautious fallback, not live service data.</small>
            <button type="button" @click="refresh()">Refresh</button>
          </div>

          <div class="service-grid">
            <article v-for="service in services" :key="service.service_name" :class="service.status.toLocaleLowerCase()">
              <div class="service-head">
                <span class="dot" aria-hidden="true" />
                <strong>{{ service.service_name }}</strong>
              </div>
              <p>{{ service.message }}</p>
              <small>{{ service.status.replaceAll('_', ' ').toLocaleLowerCase() }} · {{ formatDate(service.checked_at) }}</small>
            </article>
          </div>

          <div class="incident-zone" aria-live="polite">
            <h2>Recent incidents</h2>
            <div v-if="services.every(service => service.incidents.length === 0)" class="empty">
              No incidents are reported by the status API.
            </div>
            <template v-for="service in services" :key="service.service_name">
              <article v-for="incident in service.incidents" :key="incident.incident_id">
                <strong>{{ incident.title }}</strong>
                <span>{{ incident.severity }} · {{ incident.status.replaceAll('_', ' ').toLocaleLowerCase() }}</span>
                <p>Started {{ formatDate(incident.started_at) }}<template v-if="incident.resolved_at"> · Resolved {{ formatDate(incident.resolved_at) }}</template></p>
                <p v-for="update in incident.updates" :key="update.update_id">{{ update.body }}</p>
              </article>
            </template>
          </div>
        </template>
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
  padding: clamp(72px, 11vw, 145px) 0 clamp(48px, 7vw, 96px);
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
  max-width: 700px;
  margin: 28px 0 0;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(58px, 8vw, 118px);
  font-weight: 500;
  letter-spacing: -.03em;
  line-height: .96;
}

.masthead-lede {
  max-width: 470px;
  margin: 28px 0 0;
  color: var(--store-muted);
  font-size: 18px;
  line-height: 1.7;
}

.status-zone,
.service-grid,
.incident-zone {
  width: min(100% - clamp(32px, 8vw, 128px), 1200px);
  margin-inline: auto;
}

.status-zone {
  padding-bottom: clamp(90px, 12vw, 170px);
}

.status-hero {
  min-height: 270px;
  display: grid;
  align-content: center;
  justify-items: flex-start;
  gap: 14px;
  padding: clamp(30px, 4vw, 64px);
  margin-bottom: 30px;
  border: 1px solid var(--store-line);
  background: var(--store-linen);
}

.status-hero.operational {
  background: linear-gradient(120deg, var(--store-linen), rgba(255, 255, 255, .72));
}

.status-hero span {
  color: var(--store-wine);
  font-family: 'DM Mono', monospace;
  font-size: 12px;
  letter-spacing: .16em;
  text-transform: uppercase;
}

.status-hero strong {
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(36px, 5vw, 66px);
  font-weight: 500;
  line-height: 1;
}

.status-hero small {
  color: var(--store-muted);
}

.status-hero button {
  min-height: 44px;
  padding: 0 20px;
  border: 1px solid var(--store-ink);
  background: transparent;
  font-family: 'DM Mono', monospace;
  font-size: 10px;
  letter-spacing: .08em;
  text-transform: uppercase;
}

.status-hero button:hover {
  color: var(--store-paper);
  background: var(--store-ink);
}

.status-hero button:focus-visible {
  outline: 2px solid var(--store-wine);
  outline-offset: 3px;
}

.service-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 20px;
  margin-bottom: clamp(60px, 8vw, 110px);
}

.service-grid article {
  min-height: 220px;
  padding: 30px;
  border: 1px solid var(--store-line);
  background: rgba(255, 255, 255, .55);
}

.service-grid article.operational .dot {
  background: #4c7a5c;
}

.service-grid article.degraded .dot {
  background: var(--store-wine);
}

.service-grid article.outage .dot,
.service-grid article.maintenance .dot {
  background: var(--store-plum);
}

.service-head {
  display: flex;
  align-items: center;
  gap: 10px;
}

.dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: var(--store-muted);
}

.service-head strong {
  font-family: 'Playfair Display', Georgia, serif;
  font-size: 26px;
  font-weight: 500;
}

.service-grid p {
  min-height: 50px;
  margin: 16px 0 0;
  color: var(--store-muted);
  line-height: 1.6;
}

.service-grid small {
  color: var(--store-ink);
  font-family: 'DM Mono', monospace;
}

.incident-zone {
  display: grid;
  gap: 18px;
}

.incident-zone h2 {
  margin: 0 0 10px;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(30px, 3.6vw, 50px);
  font-weight: 500;
}

.incident-zone article {
  padding: 24px 28px;
  border: 1px solid var(--store-line);
  background: rgba(255, 255, 255, .5);
}

.incident-zone strong {
  font-weight: 500;
}

.incident-zone span {
  display: block;
  margin-top: 6px;
  color: var(--store-wine);
  font-family: 'DM Mono', monospace;
  font-size: 11px;
}

.incident-zone p {
  margin: 14px 0 0;
  color: var(--store-muted);
  line-height: 1.6;
}

.empty {
  padding: 24px;
  border: 1px dashed var(--store-line);
  color: var(--store-muted);
}

@media (max-width: 900px) {
  .service-grid {
    grid-template-columns: 1fr;
  }
}
</style>
