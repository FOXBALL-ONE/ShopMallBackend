<script setup lang="ts">
import { computed, ref } from 'vue'

type NewsletterResponse = {
  subscriber_id: number
  email: string
  status: string
  preferences: string[]
  confirmed_at: string | null
}

const http = useHttp()
const session = useCustomerSession()

const preferenceOptions = [
  { code: 'NEW_ARRIVALS', label: 'New arrivals' },
  { code: 'FIT_EDITORIAL', label: 'Fit editorial' },
  { code: 'OFFERS', label: 'Offers' },
]
const selectedPreferences = ref<string[]>(['NEW_ARRIVALS'])
const marketingEmail = ref('')
const consent = ref(false)
const submitting = ref(false)
const saved = ref(false)
const submitError = ref('')
const loadError = ref(false)
const loading = ref(false)
const emailPattern = /^[^\s@]+@[^\s@]+\.[^\s@]+$/

const emailValue = computed({
  get: () => session.isAuthenticated.value ? marketingEmail.value : marketingEmail.value,
  set: (value: string) => {
    marketingEmail.value = value
  },
})
const emailValid = computed(() => emailPattern.test(emailValue.value.trim()))
const canSubmit = computed(() => emailValid.value && selectedPreferences.value.length > 0 && consent.value)

async function loadSubscription() {
  if (!session.isAuthenticated.value) return
  loading.value = true
  loadError.value = false
  try {
    const response = await http.get<NewsletterResponse>('/newsletter/me')
    saved.value = response.status === 'SUBSCRIBED'
    selectedPreferences.value = response.preferences.length > 0 ? response.preferences : ['NEW_ARRIVALS']
  } catch {
    loadError.value = true
  } finally {
    loading.value = false
  }
}

async function submitNewsletter() {
  if (!canSubmit.value || submitting.value) return
  submitting.value = true
  submitError.value = ''
  try {
    await http.post('/newsletter/subscribe', {
      email: emailValue.value.trim(),
      preferences: selectedPreferences.value,
      marketing_consent: consent.value,
    })
    saved.value = true
  } catch {
    submitError.value = 'The subscription request could not be completed. Please try again.'
  } finally {
    submitting.value = false
  }
}

useHead(() => ({
  title: 'Newsletter — Pelissa',
  meta: [{ name: 'description', content: 'Subscribe to measured updates: new layers, fit notes, and occasional offers.' }],
}))
</script>

<template>
  <div class="editorial-page">
    <StoreHeader />
    <main :aria-busy="loading || submitting">
      <section class="page-masthead">
        <p class="masthead-kicker">Operations / Updates</p>
        <h1>Only the<br>necessary.</h1>
        <p class="masthead-lede">Choose what you want to hear about. Unsubscribe at any time.</p>
      </section>

      <section class="subscription-zone">
        <div class="promise-card">
          <span>A quiet cadence</span>
          <h2>Letters, not noise.</h2>
          <p>We send considered product updates and useful fit guidance. No unrelated third-party promotions.</p>
        </div>

        <form class="subscribe-form" novalidate @submit.prevent="submitNewsletter">
          <label>
            <span>Email</span>
            <input v-model="emailValue" type="email" maxlength="160" autocomplete="email">
          </label>
          <fieldset>
            <legend>Preferences</legend>
            <div class="preference-grid">
              <label v-for="option in preferenceOptions" :key="option.code" class="choice">
                <input v-model="selectedPreferences" type="checkbox" :value="option.code">
                <span>{{ option.label }}</span>
              </label>
            </div>
          </fieldset>
          <label class="consent">
            <input v-model="consent" type="checkbox">
            <span>I agree to receive the selected marketing emails.</span>
          </label>
          <div class="form-status" aria-live="assertive">
            <p v-if="emailValue.trim() && !emailValid" class="field-error">Enter an email such as name@example.com.</p>
            <p v-else-if="selectedPreferences.length === 0" class="field-error">Select at least one preference.</p>
            <p v-else-if="!consent" class="field-error">Consent is required before subscribing.</p>
            <p v-else-if="submitError" class="field-error">{{ submitError }}</p>
            <p v-else-if="saved" class="success">Preference saved.</p>
            <p v-else-if="loadError && session.isAuthenticated.value" class="field-error">Existing preferences could not be loaded.</p>
          </div>
          <button class="submit-button" type="submit" :disabled="submitting || !canSubmit">
            <span v-if="submitting">Saving…</span>
            <span v-else>Save subscription</span>
          </button>
          <button
            v-if="session.isAuthenticated.value"
            class="secondary-button"
            type="button"
            :disabled="loading"
            @click="loadSubscription()"
          >
            {{ loading ? 'Loading…' : 'Load saved preferences' }}
          </button>
        </form>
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
  max-width: 700px;
  margin: 28px 0 0;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(58px, 8vw, 118px);
  font-weight: 500;
  letter-spacing: -.03em;
  line-height: .96;
}

.masthead-lede {
  max-width: 440px;
  margin: 28px 0 0;
  color: var(--store-muted);
  font-size: 18px;
  line-height: 1.7;
}

.subscription-zone {
  width: min(100% - clamp(32px, 8vw, 128px), 1200px);
  margin-inline: auto;
  display: grid;
  grid-template-columns: minmax(0, .75fr) minmax(0, 1fr);
  gap: clamp(24px, 4vw, 60px);
  padding-bottom: clamp(90px, 12vw, 170px);
}

.promise-card,
.subscribe-form {
  padding: clamp(28px, 4vw, 58px);
  border: 1px solid var(--store-line);
}

.promise-card {
  background: var(--store-linen);
}

.promise-card span {
  color: var(--store-wine);
  font-family: 'DM Mono', monospace;
  font-size: 10px;
  letter-spacing: .18em;
  text-transform: uppercase;
}

.promise-card h2 {
  margin: 22px 0 0;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(34px, 4vw, 56px);
  font-weight: 500;
  line-height: 1.02;
}

.promise-card p {
  max-width: 380px;
  margin: 20px 0 0;
  color: var(--store-muted);
  line-height: 1.7;
}

.subscribe-form {
  background: rgba(255, 255, 255, .58);
}

label,
fieldset {
  display: block;
  min-width: 0;
}

label {
  margin-bottom: 22px;
}

label > span,
legend {
  display: block;
  margin-bottom: 8px;
  font-size: 14px;
}

legend {
  margin-bottom: 16px;
  color: var(--store-wine);
  font-family: 'DM Mono', monospace;
  font-size: 10px;
  letter-spacing: .16em;
  text-transform: uppercase;
}

fieldset {
  margin: 0 0 22px;
  padding: 0;
  border: 0;
}

input,
textarea {
  width: 100%;
  min-height: 48px;
  padding: 12px 16px;
  border: 1px solid var(--store-line);
  background: var(--store-paper);
  box-sizing: border-box;
}

.preference-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 12px;
}

.choice {
  min-height: 52px;
  margin: 0;
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 0 16px;
  border: 1px solid var(--store-line);
}

.choice input {
  width: 18px;
  min-height: 18px;
  height: 18px;
  margin: 0;
  padding: 0;
  accent-color: var(--store-wine);
}

.consent {
  display: flex;
  align-items: flex-start;
  gap: 12px;
}

.consent input {
  width: 18px;
  min-height: 18px;
  height: 18px;
  margin: 2px 0 0;
  padding: 0;
  flex: 0 0 auto;
  accent-color: var(--store-wine);
}

.form-status {
  min-height: 24px;
  margin-bottom: 18px;
}

.field-error {
  margin: 0;
  color: #8f2f38;
}

.success {
  margin: 0;
  color: var(--store-wine);
}

.submit-button,
.secondary-button {
  width: 100%;
  min-height: 48px;
  border: 1px solid var(--store-ink);
  font-family: 'DM Mono', monospace;
  font-size: 11px;
  letter-spacing: .08em;
  text-transform: uppercase;
}

.submit-button {
  min-height: 54px;
  color: var(--store-paper);
  background: var(--store-ink);
}

.secondary-button {
  margin-top: 12px;
  color: var(--store-ink);
  background: transparent;
}

.submit-button:disabled {
  opacity: .62;
}

input:focus-visible,
textarea:focus-visible,
.submit-button:focus-visible,
.secondary-button:focus-visible {
  outline: 2px solid var(--store-wine);
  outline-offset: 3px;
}

@media (max-width: 920px) {
  .subscription-zone {
    grid-template-columns: 1fr;
  }

  .preference-grid {
    grid-template-columns: 1fr;
  }
}
</style>
