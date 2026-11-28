<script setup lang="ts">
import { computed, reactive, ref } from 'vue'
import type { ApiResult } from '~/types/http'
import { useCustomerSession } from '~/composables/useCustomerSession'
import { useStorefrontI18n } from '~/composables/useStorefrontI18n'

interface ContactSubmitResponse {
  reference: string
  status: string
}

const session = useCustomerSession()
const { currentLocale } = useStorefrontI18n()
const form = reactive({ name: '', email: '', topic: 'order', message: '' })
const isSubmitting = ref(false)
const submitted = ref(false)
const reference = ref('')
const formError = ref('')
const SUPPORT_EMAIL = 'support@pelissa.com'

const mailtoHref = computed(() => {
  const subject = encodeURIComponent(`Pelissa website inquiry: ${form.topic}`)
  const body = encodeURIComponent(`Name: ${form.name}\nEmail: ${form.email}\nTopic: ${form.topic}\n\n${form.message}`)
  return `mailto:${SUPPORT_EMAIL}?subject=${subject}&body=${body}`
})

async function submitContact() {
  formError.value = ''
  const name = form.name.trim()
  const email = form.email.trim()
  const message = form.message.trim()
  if (!name || !email || !message) {
    formError.value = 'Name, email and message are required.'
    submitted.value = false
    return
  }
  if (!/^\S+@\S+\.\S+$/.test(email)) {
    formError.value = 'Enter a valid email address.'
    submitted.value = false
    return
  }
  if (message.length > 5000) {
    formError.value = 'Message may contain at most 5000 characters.'
    submitted.value = false
    return
  }

  isSubmitting.value = true
  try {
    const response = await $fetch<ApiResult<ContactSubmitResponse>>('/support/inquiries', {
      method: 'POST',
      baseURL: useStorefrontApiBase(),
      body: { name, email, topic: form.topic, message, locale: currentLocale.value },
      headers: { 'Accept-Language': currentLocale.value }
    })
    reference.value = response.data.reference
    submitted.value = true
    form.message = ''
  } catch (error: unknown) {
    const payload = (error as { data?: ApiResult<unknown> })?.data
    formError.value = payload?.message || 'The inquiry could not be sent. Please try again.'
  } finally {
    isSubmitting.value = false
  }
}

useHead(() => ({ title: 'Contact us | Pelissa', meta: [{ name: 'description', content: 'Ask about fit, delivery, returns or private support before placing an order.' }] }))
</script>

<template>
  <main class="store-page contact-page">
    <HelpCenterShell eyebrow="Concierge" title="A quiet conversation" intro="Ask before you order, or continue an existing request with the care team." index="03">
      <div class="contact-layout">
        <section class="contact-form-card">
          <p class="store-eyebrow">Public inquiry</p>
          <h2>Send a message</h2>
          <p class="contact-copy">We answer fit, delivery and return questions using the inquiry desk.</p>
          <form class="contact-form" @submit.prevent="submitContact">
            <div class="field-row">
              <label><span>Name</span><input v-model="form.name" type="text" autocomplete="name" maxlength="100"></label>
              <label><span>Email</span><input v-model="form.email" type="email" autocomplete="email" maxlength="254"></label>
            </div>
            <label><span>Topic</span><select v-model="form.topic"><option value="order">Order or delivery</option><option value="returns">Returns and exchanges</option><option value="fit">Fit guidance</option><option value="product">Product information</option><option value="other">Something else</option></select></label>
            <label><span>Message <small>{{ form.message.trim().length }}/5000</small></span><textarea v-model="form.message" rows="6" maxlength="5000" placeholder="Tell us what you need…" /></label>
            <p v-if="formError" class="form-error" role="alert"><UIcon name="i-lucide-circle-alert" />{{ formError }}</p>
            <div v-if="submitted" class="form-success" role="status" aria-live="polite"><UIcon name="i-lucide-check-circle-2" /><span>Thank you. Your reference is <strong>{{ reference || 'pending' }}</strong>.</span><a :href="mailtoHref">Open email fallback</a></div>
            <button v-else class="store-button" type="submit" :disabled="isSubmitting"><UIcon :name="isSubmitting ? 'i-lucide-loader-circle' : 'i-lucide-send'" :class="{ 'is-spinning': isSubmitting }" />{{ isSubmitting ? 'Sending…' : 'Send inquiry' }}</button>
          </form>
        </section>

        <aside class="contact-details">
          <p class="store-eyebrow">Direct channels</p>
          <div class="contact-detail"><UIcon name="i-lucide-mail" /><div><strong>Email</strong><a :href="`mailto:${SUPPORT_EMAIL}`">{{ SUPPORT_EMAIL }}</a></div></div>
          <div class="contact-detail"><UIcon name="i-lucide-clock-3" /><div><strong>Hours</strong><span>Monday–Friday, 09:00–18:00 CET</span></div></div>
          <div class="contact-detail"><UIcon name="i-lucide-message-circle" /><div><strong>Private requests</strong><span>Order-specific support is handled in your account.</span></div></div>
          <NuxtLink v-if="session.isAuthenticated.value" class="contact-account-link" to="/account/support-tickets">Open support <UIcon name="i-lucide-arrow-up-right" /></NuxtLink>
          <NuxtLink v-else class="contact-account-link" to="/login">Sign in for support <UIcon name="i-lucide-arrow-up-right" /></NuxtLink>
        </aside>
      </div>
    </HelpCenterShell>
  </main>
</template>

<style scoped>
.contact-layout { display: grid; grid-template-columns: minmax(0, 1.25fr) minmax(255px, .75fr); gap: 14px; }
.contact-form-card { padding: 35px; border: 1px solid var(--store-line); background: #fffdfb; }
.contact-form-card h2 { margin: 0; font-family: 'Playfair Display', Georgia, serif; font-size: clamp(35px, 4vw, 54px); font-weight: 500; letter-spacing: -.04em; line-height: 1; }
.contact-copy { max-width: 540px; margin: 15px 0 28px; color: var(--store-muted); font-size: 13px; line-height: 1.65; }
.contact-form { display: grid; gap: 16px; }
.field-row { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; }
.contact-form label { display: grid; gap: 7px; color: var(--store-ink); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .07em; text-transform: uppercase; }
.contact-form label small { color: var(--store-muted); text-transform: none; letter-spacing: 0; }
.contact-form input, .contact-form select, .contact-form textarea { width: 100%; box-sizing: border-box; padding: 12px; border: 1px solid var(--store-line); color: var(--store-ink); background: var(--store-paper); font-family: 'DM Sans', Arial, sans-serif; font-size: 12px; }
.contact-form textarea { resize: vertical; line-height: 1.55; }
.contact-form input:focus, .contact-form select:focus, .contact-form textarea:focus { outline: 0; border-color: var(--store-wine); box-shadow: 0 0 0 3px rgba(154,64,85,.1); }
.form-error { display: flex; align-items: center; gap: 7px; margin: -4px 0 0; color: #9d3f4b; font-family: 'DM Sans', Arial, sans-serif; font-size: 11px; }
.form-error .iconify, .form-success .iconify { width: 15px; height: 15px; flex: 0 0 auto; }
.form-success { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; padding: 13px; color: #49654d; background: #edf2e9; font-family: 'DM Sans', Arial, sans-serif; font-size: 11px; }
.form-success a { color: #49654d; font-weight: 600; }
.store-button { min-height: 44px; display: inline-flex; align-items: center; justify-content: center; gap: 8px; width: fit-content; padding: 0 17px; border: 1px solid var(--store-ink); color: #fff; background: var(--store-ink); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .06em; text-decoration: none; text-transform: uppercase; }
.store-button:hover:not(:disabled) { color: var(--store-ink); background: transparent; }
.store-button:disabled { cursor: wait; opacity: .65; }
.store-button .iconify { width: 14px; height: 14px; }
.is-spinning { animation: contact-spin .8s linear infinite; }
@keyframes contact-spin { to { transform: rotate(360deg); } }
.contact-details { padding: 34px 28px; color: #fff; background: var(--store-ink); }
.contact-details > .store-eyebrow { color: var(--store-blush); }
.contact-detail { display: flex; gap: 12px; padding: 19px 0; border-bottom: 1px solid rgba(255,255,255,.18); }
.contact-detail > .iconify { width: 18px; height: 18px; flex: 0 0 auto; color: var(--store-blush); }
.contact-detail div { display: flex; flex-direction: column; gap: 5px; }
.contact-detail strong { font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .07em; text-transform: uppercase; }
.contact-detail span, .contact-detail a { color: #c9bfc2; font-size: 11px; line-height: 1.5; text-decoration: none; }
.contact-detail a:hover { color: #fff; }
.contact-account-link { display: inline-flex; align-items: center; gap: 6px; margin-top: 28px; color: var(--store-blush); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .05em; text-decoration: none; text-transform: uppercase; }
.contact-account-link .iconify { width: 13px; height: 13px; }
.contact-page :deep(a:focus-visible), .contact-page :deep(button:focus-visible), .contact-page :deep(input:focus-visible), .contact-page :deep(select:focus-visible), .contact-page :deep(textarea:focus-visible) { outline: 2px solid var(--store-wine); outline-offset: 2px; }
@media (max-width: 760px) { .contact-layout, .field-row { grid-template-columns: 1fr; } .contact-form-card { padding: 25px 20px; } }
@media (prefers-reduced-motion: reduce) { .is-spinning { animation: none; } }
</style>
