<script setup lang="ts">
import { computed, ref } from 'vue'

type GiftCardDesign = {
  design_id: number
  code: string
  name: string
  description: string
  image_url: string
}

type GiftCardResponse = {
  list: GiftCardDesign[]
  predefined_amounts: string[]
}

const http = useHttp()
const { formatMoney } = useStorefrontI18n()
const predefinedAmounts = ['50.00', '75.00', '100.00', '150.00', '250.00']
const selectedAmount = ref('100.00')
const customAmount = ref('')
const recipientName = ref('')
const recipientEmail = ref('')
const message = ref('')
const consent = ref(false)
const submitting = ref(false)
const submitted = ref(false)
const submitError = ref('')
const emailPattern = /^[^\s@]+@[^\s@]+\.[^\s@]+$/

const amount = computed(() => {
  const customValue = Number(customAmount.value.trim())
  return Number.isFinite(customValue) && customValue > 0 ? customValue : Number(selectedAmount.value)
})

const amountValid = computed(() => amount.value >= 50 && amount.value <= 500)
const emailValid = computed(() => emailPattern.test(recipientEmail.value.trim()))
const formValid = computed(() => amountValid.value && recipientName.value.trim().length > 0 && emailValid.value && consent.value)

const {
  data: designs,
  status,
  error,
  refresh,
} = await useAsyncData<GiftCardDesign[]>(
  'other-gift-card-designs',
  async () => {
    const response = await http.get<GiftCardResponse>('/gift-cards/designs')
    return response.list ?? []
  },
  { default: () => [] },
)

async function submitGiftCard() {
  if (!formValid.value || submitting.value) return
  submitting.value = true
  submitted.value = false
  submitError.value = ''
  try {
    await http.post('/gift-cards', {
      design_id: designs.value[0]?.design_id ?? null,
      amount: amount.value.toFixed(2),
      currency: 'USD',
      recipient_name: recipientName.value.trim(),
      recipient_email: recipientEmail.value.trim(),
      message: message.value.trim() || undefined,
    })
    submitted.value = true
    recipientName.value = ''
    recipientEmail.value = ''
    message.value = ''
    consent.value = false
  } catch {
    submitError.value = 'The gift card request could not be sent. Please try again.'
  } finally {
    submitting.value = false
  }
}

useHead(() => ({
  title: 'Gift Cards — Pelissa',
  meta: [{ name: 'description', content: 'Choose a considered amount and send it to someone who prefers to choose their own layers.' }],
}))
</script>

<template>
  <div class="editorial-page">
    <StoreHeader />
    <main :aria-busy="status === 'pending' || submitting">
      <section class="page-masthead">
        <p class="masthead-kicker">Operations / Gifting</p>
        <h1>The amount<br>is theirs to choose.</h1>
        <p class="masthead-lede">A quiet gift card, delivered by email, valid across the current collection.</p>
      </section>

      <section class="workbench">
        <div class="design-panel" aria-live="polite" :aria-busy="status === 'pending'">
          <div v-if="status === 'pending'" class="panel-state" role="status" aria-busy="true">
            <p>Loading designs…</p>
          </div>
          <div v-else-if="error" class="panel-state" role="alert" aria-live="assertive">
            <UIcon name="i-lucide-cloud-alert" />
            <h2>Designs unavailable</h2>
            <p>The gift card service did not respond. You may still use the form with the default design.</p>
            <button type="button" @click="refresh()">Retry</button>
          </div>
          <template v-else-if="designs.length">
            <article v-for="design in designs" :key="design.design_id" class="design-card">
              <img :src="design.image_url" :alt="design.name" loading="lazy">
              <strong>{{ design.name }}</strong>
              <p>{{ design.description }}</p>
            </article>
          </template>
          <div v-else class="panel-state" aria-live="polite">
            <UIcon name="i-lucide-image-off" />
            <h2>No designs configured</h2>
            <p>The service returned no designs. The neutral paper design will be used when supported.</p>
          </div>
        </div>

        <form class="gift-form" novalidate @submit.prevent="submitGiftCard">
          <fieldset>
            <legend>Amount</legend>
            <div class="amount-row">
              <button
                v-for="preset in predefinedAmounts"
                :key="preset"
                type="button"
                :class="{ active: !customAmount.trim() && preset === selectedAmount }"
                @click="selectedAmount = preset; customAmount = ''"
              >
                {{ formatMoney(Number(preset)) }}
              </button>
            </div>
            <label>
              <span>Custom amount (USD 50–500)</span>
              <input v-model="customAmount" type="number" min="50" max="500" step="0.01" inputmode="decimal">
            </label>
            <p class="field-note">Between 50 and 500 US dollars, two decimal places allowed.</p>
          </fieldset>

          <fieldset>
            <legend>Recipient</legend>
            <label>
              <span>Name</span>
              <input v-model="recipientName" type="text" maxlength="80" autocomplete="off">
            </label>
            <label>
              <span>Email</span>
              <input v-model="recipientEmail" type="email" maxlength="160" autocomplete="off">
            </label>
            <label>
              <span>Message (optional)</span>
              <textarea v-model="message" rows="3" maxlength="300" />
            </label>
            <label class="checkbox-line">
              <input v-model="consent" type="checkbox">
              <span>I have the recipient's permission to share their email.</span>
            </label>
          </fieldset>

          <div class="form-status" aria-live="assertive">
            <p v-if="!amountValid" class="field-error">Enter an amount between USD 50.00 and USD 500.00.</p>
            <p v-else-if="recipientName.trim() && !emailValid" class="field-error">Enter an email such as name@example.com.</p>
            <p v-else-if="submitError" class="field-error">{{ submitError }}</p>
            <p v-else-if="submitted" class="success">Request accepted. Delivery timing follows the gift card service.</p>
          </div>

          <button class="submit-button" type="submit" :disabled="submitting || !formValid">
            <span v-if="submitting">Sending…</span>
            <span v-else>Request gift card — {{ formatMoney(amount) }}</span>
          </button>
          <small class="service-note">The endpoint is provisioned in the operations contract. Until connected, the page keeps its input state and reports errors without inventing success.</small>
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
  padding: clamp(72px, 11vw, 140px) 0 clamp(48px, 7vw, 90px);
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
  font-size: clamp(54px, 7.6vw, 110px);
  font-weight: 500;
  letter-spacing: -.03em;
  line-height: .97;
}

.masthead-lede {
  max-width: 460px;
  margin: 28px 0 0;
  color: var(--store-muted);
  font-size: 18px;
  line-height: 1.7;
}

.workbench {
  width: min(100% - clamp(32px, 8vw, 128px), 1200px);
  margin-inline: auto;
  display: grid;
  grid-template-columns: minmax(0, .8fr) minmax(0, 1fr);
  gap: clamp(24px, 4vw, 64px);
  padding-bottom: clamp(90px, 12vw, 170px);
}

.design-panel {
  display: grid;
  gap: 20px;
}

.design-card,
.panel-state {
  border: 1px solid var(--store-line);
  background: var(--store-linen);
}

.design-card {
  padding: 20px;
}

.design-card img {
  width: 100%;
  aspect-ratio: 4 / 3;
  display: block;
  object-fit: cover;
  background: #e5d7d4;
}

.design-card strong {
  display: block;
  margin-top: 16px;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: 24px;
  font-weight: 500;
}

.design-card p {
  margin: 8px 0 0;
  color: var(--store-muted);
  line-height: 1.6;
}

.panel-state {
  min-height: 240px;
  display: grid;
  align-content: center;
  gap: 10px;
  padding: 32px;
  text-align: center;
}

.panel-state .iconify {
  justify-self: center;
  width: 24px;
  height: 24px;
  color: var(--store-wine);
}

.panel-state h2 {
  margin: 0;
  font-family: 'Playfair Display', Georgia, serif;
  font-size: clamp(24px, 2.6vw, 36px);
  font-weight: 500;
}

.panel-state p {
  margin: 0;
  color: var(--store-muted);
}

.panel-state button {
  justify-self: center;
  min-height: 42px;
  padding: 0 18px;
  border: 1px solid var(--store-ink);
  background: transparent;
  font-family: 'DM Mono', monospace;
  font-size: 10px;
  letter-spacing: .08em;
  text-transform: uppercase;
}

.gift-form {
  padding: clamp(24px, 3vw, 52px);
  border: 1px solid var(--store-line);
  background: rgba(255, 255, 255, .58);
}

fieldset {
  min-width: 0;
  margin: 0 0 34px;
  padding: 0;
  border: 0;
}

legend {
  margin-bottom: 18px;
  color: var(--store-wine);
  font-family: 'DM Mono', monospace;
  font-size: 10px;
  letter-spacing: .16em;
  text-transform: uppercase;
}

.amount-row {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 10px;
}

.amount-row button {
  min-height: 48px;
  border: 1px solid var(--store-line);
  background: transparent;
  font-family: 'DM Mono', monospace;
  font-size: 12px;
}

.amount-row button.active {
  color: var(--store-paper);
  border-color: var(--store-wine);
  background: var(--store-wine);
}

label {
  display: block;
  margin-top: 18px;
}

label > span {
  display: block;
  margin-bottom: 8px;
  color: var(--store-ink);
  font-size: 14px;
}

input,
textarea {
  width: 100%;
  min-height: 48px;
  padding: 12px 16px;
  border: 1px solid var(--store-line);
  color: var(--store-ink);
  background: var(--store-paper);
  box-sizing: border-box;
}

textarea {
  min-height: 110px;
  resize: vertical;
}

.checkbox-line {
  display: flex;
  align-items: flex-start;
  gap: 12px;
}

.checkbox-line input {
  width: 18px;
  min-height: 18px;
  height: 18px;
  margin-top: 2px;
  padding: 0;
  flex: 0 0 auto;
  accent-color: var(--store-wine);
}

.field-note {
  margin: 8px 0 0;
  color: var(--store-muted);
  font-size: 13px;
}

.field-error {
  margin: 0;
  color: #8f2f38;
  font-size: 14px;
}

.success {
  margin: 0;
  color: var(--store-wine);
}

.form-status {
  min-height: 22px;
  margin-bottom: 18px;
}

.submit-button {
  width: 100%;
  min-height: 54px;
  border: 1px solid var(--store-ink);
  color: var(--store-paper);
  background: var(--store-ink);
  font-family: 'DM Mono', monospace;
  font-size: 11px;
  letter-spacing: .08em;
  text-transform: uppercase;
}

.submit-button:disabled {
  opacity: .62;
}

.service-note {
  display: block;
  margin-top: 16px;
  color: var(--store-muted);
}

button:hover:not(:disabled) {
  color: var(--store-paper);
  background: var(--store-wine);
  border-color: var(--store-wine);
}

button:focus-visible,
input:focus-visible,
textarea:focus-visible {
  outline: 2px solid var(--store-wine);
  outline-offset: 3px;
}

@media (max-width: 920px) {
  .workbench {
    grid-template-columns: 1fr;
  }

  .amount-row {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
</style>
