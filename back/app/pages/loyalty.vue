<script setup lang="ts">
import { computed } from 'vue'

type LoyaltyStatus = {
  tier_code: string
  tier_name: string
  points_available: number
  points_pending: number
  lifetime_value: string
  next_tier_name: string | null
  points_to_next_tier: number
}

const http = useHttp()
const session = useCustomerSession()
const { formatMoney } = useStorefrontI18n()

const {
  data: membership,
  status,
  error,
  refresh,
} = await useAsyncData<LoyaltyStatus | null>(
  'other-loyalty-membership',
  async () => {
    if (!session.isAuthenticated.value) return null
    return await http.get<LoyaltyStatus>('/loyalty/me')
  },
  {
    default: () => null,
    watch: [() => session.isAuthenticated.value],
  },
)

const progress = computed(() => {
  const remaining = membership.value?.points_to_next_tier ?? 0
  const lifetime = Number(membership.value?.lifetime_value ?? 0)
  if (remaining <= 0 || lifetime <= 0) return 100
  return Math.min(100, Math.max(4, Math.round((lifetime / (lifetime + remaining)) * 100)))
})

const rewardOptions = [
  { name: 'Free standard delivery', cost: 200 },
  { name: 'USD 25 fitting credit', cost: 400 },
  { name: 'Private early access', cost: 750 },
]

const benefits = [
  { title: 'Fit notes', copy: 'Fit history stays with your profile, so replacements move faster.' },
  { title: 'Early access', copy: 'Eligible members see new layers before public launch.' },
  { title: 'Care support', copy: 'Extended support for wear and care questions.' },
]

useHead(() => ({
  title: 'Loyalty — Pelissa',
  meta: [{ name: 'description', content: 'Membership tiers, points, and quiet rewards supported by the storefront loyalty API.' }],
}))
</script>

<template>
  <div class="editorial-page">
    <StoreHeader />
    <main :aria-busy="status === 'pending'">
      <section class="page-masthead">
        <p class="masthead-kicker">Operations / Membership</p>
        <h1>Wear over<br>transactions.</h1>
        <p class="masthead-lede">Rewards follow considered fit, repeat care, and time with the collection—not noise.</p>
      </section>

      <section class="membership-zone">
        <div v-if="status === 'pending'" class="membership-card" role="status" aria-live="polite" aria-busy="true">
          <p>Loading membership…</p>
        </div>
        <div v-else-if="error" class="membership-card" role="alert" aria-live="assertive">
          <UIcon name="i-lucide-cloud-alert" />
          <h2>Membership unavailable</h2>
          <p>The loyalty service did not respond. Your account remains signed in.</p>
          <button type="button" @click="refresh()">Retry</button>
        </div>
        <div v-else-if="!membership" class="membership-card" aria-live="polite">
          <UIcon name="i-lucide-user-round" />
          <h2>Sign in to view points</h2>
          <p>Membership details are tied to your customer account.</p>
          <NuxtLink to="/login">Sign in</NuxtLink>
        </div>
        <article v-else class="membership-card loaded">
          <span>{{ membership.tier_code }}</span>
          <h2>{{ membership.tier_name }}</h2>
          <dl>
            <div><dt>Points available</dt><dd>{{ membership.points_available }}</dd></div>
            <div><dt>Points pending</dt><dd>{{ membership.points_pending }}</dd></div>
            <div><dt>Lifetime value</dt><dd>{{ formatMoney(Number(membership.lifetime_value)) }}</dd></div>
          </dl>
          <div class="progress-wrap" aria-live="polite">
            <div class="progress" :style="{ width: `${progress}%` }" />
          </div>
          <p v-if="membership.next_tier_name && membership.points_to_next_tier > 0">
            {{ membership.points_to_next_tier }} points to {{ membership.next_tier_name }}.
          </p>
          <p v-else>The highest configured tier has been reached.</p>
        </article>
      </section>

      <section class="benefit-zone">
        <div class="section-head">
          <p>Benefits</p>
          <h2>Small privileges,<br>quietly useful.</h2>
        </div>
        <div class="benefit-grid">
          <article v-for="benefit in benefits" :key="benefit.title">
            <h3>{{ benefit.title }}</h3>
            <p>{{ benefit.copy }}</p>
          </article>
        </div>
      </section>

      <section class="reward-zone">
        <div class="section-head">
          <p>Redemption</p>
          <h2>Use points for ease.</h2>
        </div>
        <div v-if="error || !membership" class="reward-state" aria-live="polite">
          <p>Reward redemption appears when membership can be loaded.</p>
        </div>
        <div v-else class="reward-grid">
          <article v-for="reward in rewardOptions" :key="reward.name" :class="{ ready: membership.points_available >= reward.cost }">
            <strong>{{ reward.name }}</strong>
            <small>{{ reward.cost }} points</small>
            <p v-if="membership.points_available >= reward.cost">Eligible with current points.</p>
            <p v-else>{{ reward.cost - membership.points_available }} points still needed.</p>
          </article>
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
  max-width: 740px;
  margin: 28px 0 0;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(56px, 8vw, 116px);
  font-weight: 500;
  letter-spacing: -.03em;
  line-height: .96;
}

.masthead-lede {
  max-width: 460px;
  margin: 28px 0 0;
  color: var(--store-muted);
  font-size: 18px;
  line-height: 1.7;
}

.membership-zone,
.benefit-zone,
.reward-zone {
  width: min(100% - clamp(32px, 8vw, 128px), 1200px);
  margin-inline: auto;
}

.membership-zone {
  padding-bottom: clamp(76px, 10vw, 130px);
}

.membership-card {
  min-height: 360px;
  display: grid;
  align-content: center;
  gap: 22px;
  padding: clamp(28px, 4vw, 60px);
  border: 1px solid var(--store-line);
  background: linear-gradient(120deg, rgba(255, 255, 255, .72), var(--store-linen));
}

.membership-card span {
  color: var(--store-wine);
  font-family: 'DM Mono', monospace;
  font-size: 10px;
  letter-spacing: .2em;
  text-transform: uppercase;
}

.membership-card h2 {
  margin: 0;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(40px, 5vw, 68px);
  font-weight: 500;
  line-height: 1;
}

.membership-card .iconify {
  width: 26px;
  height: 26px;
  color: var(--store-wine);
}

.membership-card p {
  max-width: 520px;
  margin: 0;
  color: var(--store-muted);
  line-height: 1.65;
}

.membership-card button,
.membership-card a {
  justify-self: flex-start;
  min-height: 46px;
  display: inline-flex;
  align-items: center;
  padding: 0 20px;
  border: 1px solid var(--store-ink);
  background: transparent;
  color: var(--store-ink);
  font-family: 'DM Mono', monospace;
  font-size: 10px;
  letter-spacing: .08em;
  text-decoration: none;
  text-transform: uppercase;
}

.membership-card button:hover,
.membership-card a:hover {
  color: var(--store-paper);
  background: var(--store-ink);
}

.membership-card button:focus-visible,
.membership-card a:focus-visible {
  outline: 2px solid var(--store-wine);
  outline-offset: 3px;
}

dl {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 20px;
  margin: 0;
}

dt {
  color: var(--store-muted);
  font-size: 13px;
}

dd {
  margin: 6px 0 0;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: 28px;
}

.progress-wrap {
  width: 100%;
  height: 4px;
  background: rgba(36, 29, 33, .12);
}

.progress {
  height: 100%;
  background: var(--store-wine);
  transition: width .35s ease;
}

.section-head {
  display: grid;
  grid-template-columns: minmax(0, 1fr) minmax(0, 1fr);
  gap: 24px;
  margin-bottom: 40px;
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
  font-size: clamp(34px, 4.4vw, 60px);
  font-weight: 500;
  line-height: 1.02;
}

.benefit-zone {
  padding-bottom: clamp(76px, 10vw, 130px);
}

.benefit-grid,
.reward-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 20px;
}

.benefit-grid article,
.reward-grid article,
.reward-state {
  min-height: 220px;
  padding: 30px;
  border: 1px solid var(--store-line);
  background: rgba(255, 255, 255, .55);
}

.benefit-grid h3 {
  margin: 0 0 14px;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: 28px;
  font-weight: 500;
}

.benefit-grid p,
.reward-grid p,
.reward-state p {
  margin: 0;
  color: var(--store-muted);
  line-height: 1.65;
}

.reward-zone {
  padding-bottom: clamp(90px, 12vw, 170px);
}

.reward-grid article {
  display: grid;
  align-content: space-between;
}

.reward-grid strong {
  font-family: 'Playfair Display', Georgia, serif;
  font-size: 26px;
  font-weight: 500;
}

.reward-grid small {
  margin-top: 8px;
  color: var(--store-wine);
  font-family: 'DM Mono', monospace;
}

.reward-grid article.ready {
  border-color: rgba(154, 64, 85, .45);
  background: var(--store-linen);
}

.reward-state {
  display: grid;
  align-content: center;
}

@media (max-width: 900px) {
  dl,
  .benefit-grid,
  .reward-grid,
  .section-head {
    grid-template-columns: 1fr;
  }
}
</style>
