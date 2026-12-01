<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import type { ApiResult } from '~/types/http'
import { resolveStorefrontPath } from '~/utils/announcementActionUrl'

interface ErrorShape {
  data?: ApiResult<unknown>
  response?: { _data?: ApiResult<unknown> }
  statusMessage?: string
  message?: string
}

const { t } = useStorefrontI18n()

useHead(() => ({
  title: t('auth.seo.registerTitle'),
  meta: [{
    name: 'description',
    content: t('auth.seo.registerDescription')
  }]
}))

const route = useRoute()
const router = useRouter()
const toast = useToast()
const authApi = useCustomerAuthApi()

const isSubmitting = ref(false)
const formReady = ref(false)
onMounted(() => { formReady.value = true })
const isSendingCode = ref(false)
const showPassword = ref(false)
const showConfirmPassword = ref(false)
const formError = ref('')
const verificationSent = ref(false)
const codeCooldown = ref(0)
const passwordStrength = ref(0)

const registerForm = reactive({
  firstName: '',
  lastName: '',
  email: '',
  username: '',
  password: '',
  confirmPassword: '',
  verificationCode: '',
  marketingConsent: false,
  acceptedTerms: false
})

const redirectTarget = computed(() => {
  const redirect = Array.isArray(route.query.redirect) ? route.query.redirect[0] : route.query.redirect

  return resolveStorefrontPath(router, redirect) ?? '/'
})

const codeButtonLabel = computed(() => {
  if (isSendingCode.value) return t('auth.register.sending')
  if (codeCooldown.value > 0) return t('auth.register.resendIn', { seconds: codeCooldown.value })
  return verificationSent.value ? t('auth.register.sendAgain') : t('auth.register.sendCode')
})

const emailPattern = /^[^\s@]+@[^\s@]+\.[^\s@]+$/
const maxEmailLength = 100
let cooldownTimer: ReturnType<typeof setInterval> | null = null

function getErrorMessage(error: unknown): string {
  const value = error as ErrorShape

  return value.data?.message
    ?? value.response?._data?.message
    ?? value.statusMessage
    ?? value.message
    ?? t('auth.genericError')
}

function showRequestError(title: string, error: unknown) {
  const message = getErrorMessage(error)
  formError.value = message
  toast.add({ title, description: message, color: 'error' })
}

function startCodeCooldown() {
  if (cooldownTimer) clearInterval(cooldownTimer)

  codeCooldown.value = 60
  cooldownTimer = setInterval(() => {
    codeCooldown.value -= 1
    if (codeCooldown.value <= 0 && cooldownTimer) {
      clearInterval(cooldownTimer)
      cooldownTimer = null
    }
  }, 1000)
}

function evaluateStrength(password: string): number {
  if (!password) return 0
  let score = 0
  if (password.length >= 8) score += 1
  if (password.length >= 12) score += 1
  if (/[a-z]/.test(password) && /[A-Z]/.test(password)) score += 1
  if (/\d/.test(password)) score += 1
  if (/[^A-Za-z0-9]/.test(password)) score += 1
  return Math.min(score, 4)
}

const strengthLabel = computed(() => {
  const labels = [
    t('auth.register.strength.tooShort'),
    t('auth.register.strength.weak'),
    t('auth.register.strength.fair'),
    t('auth.register.strength.good'),
    t('auth.register.strength.strong')
  ]
  return labels[passwordStrength.value] ?? ''
})

watch(() => registerForm.password, (value) => {
  passwordStrength.value = evaluateStrength(value)
}, { immediate: true })

async function sendVerificationCode() {
  const email = registerForm.email.trim()
  formError.value = ''

  if (email.length > maxEmailLength) {
    formError.value = t('auth.register.validation.emailLength')
    return
  }
  if (!emailPattern.test(email)) {
    formError.value = t('auth.register.validation.validEmailForCode')
    return
  }
  if (isSendingCode.value || codeCooldown.value > 0) return

  isSendingCode.value = true
  try {
    const message = await authApi.sendRegistrationCode(email)
    verificationSent.value = true
    startCodeCooldown()
    toast.add({
      title: t('auth.register.codeSentTitle'),
      description: message || t('auth.register.codeSentDescription'),
      color: 'success'
    })
  } catch (error: unknown) {
    showRequestError(t('auth.register.codeSendFailed'), error)
  } finally {
    isSendingCode.value = false
  }
}

async function submitRegistration() {
  formError.value = ''
  const email = registerForm.email.trim()
  const username = registerForm.username.trim()
  const firstName = registerForm.firstName.trim()
  const lastName = registerForm.lastName.trim()

  if (email.length > maxEmailLength) formError.value = t('auth.register.validation.emailLength')
  else if (!emailPattern.test(email)) formError.value = t('auth.register.validation.validEmail')
  else if (username.includes('@')) formError.value = t('auth.register.validation.usernameNoAt')
  else if (username.length < 3 || username.length > 50) formError.value = t('auth.register.validation.usernameLength')
  else if (registerForm.password.length < 8 || registerForm.password.length > 72) formError.value = t('auth.register.validation.passwordLength')
  else if (registerForm.password !== registerForm.confirmPassword) formError.value = t('auth.register.validation.passwordMismatch')
  else if (!/^\d{6}$/.test(registerForm.verificationCode.trim())) formError.value = t('auth.register.validation.code')
  else if (firstName.length > 50 || lastName.length > 50) formError.value = t('auth.register.validation.nameLength')
  else if (!registerForm.acceptedTerms) formError.value = t('auth.register.validation.terms')
  if (formError.value) return

  isSubmitting.value = true
  try {
    const registered = await authApi.registerAccount({
      email,
      username,
      password: registerForm.password,
      verificationCode: registerForm.verificationCode,
      firstName: firstName || undefined,
      lastName: lastName || undefined,
      marketingConsent: registerForm.marketingConsent
    })
    try {
      const session = await authApi.login(registered.email, registerForm.password)
      const displayName = session.user_info.first_name.trim() || session.user_info.username
      toast.add({
        title: t('auth.register.welcome', { name: displayName }),
        description: t('auth.register.sessionStarted'),
        color: 'success'
      })
      await router.replace(redirectTarget.value)
    } catch (error: unknown) {
      formError.value = t('auth.register.automaticSignInFailed', { message: getErrorMessage(error) })
      toast.add({
        title: t('auth.register.accountCreated'),
        description: t('auth.register.accountCreatedDescription'),
        color: 'warning'
      })
      await router.replace({ path: '/login', query: { redirect: redirectTarget.value } })
    }
  } catch (error: unknown) {
    showRequestError(t('auth.register.creationFailed'), error)
  } finally {
    isSubmitting.value = false
  }
}

onBeforeUnmount(() => {
  if (cooldownTimer) clearInterval(cooldownTimer)
})
</script>

<template>
  <main class="auth-page">
    <header class="auth-header">
      <NuxtLink class="back-link" to="/" :aria-label="t('auth.navigation.home')">
        <UIcon name="i-lucide-arrow-left" />
        <span>{{ t('auth.navigation.shop') }}</span>
      </NuxtLink>

      <NuxtLink class="brand" to="/" :aria-label="t('auth.navigation.pelissaHome')">
        <span>PELISSA</span><i>°</i>
      </NuxtLink>

      <NuxtLink class="secure-note" to="/login" :aria-label="t('auth.navigation.signInLabel')">
        <UIcon name="i-lucide-log-in" />
        <span>{{ t('auth.navigation.signIn') }}</span>
      </NuxtLink>
    </header>

    <section class="auth-layout">
      <aside class="story-panel" :aria-label="t('auth.story.label')">
        <div class="story-shade" />
        <div class="story-number">R / 02</div>

        <div class="story-content">
          <p class="eyebrow">{{ t('auth.story.join') }}</p>
          <h1>{{ t('auth.story.registerTitleStart') }}<br><em>{{ t('auth.story.registerTitleEmphasis') }}</em></h1>
          <p class="story-copy">{{ t('auth.story.registerCopy') }}</p>

          <div class="story-benefits">
            <div>
              <span>01</span>
              <p><strong>{{ t('auth.story.editTitle') }}</strong>{{ t('auth.story.editCopy') }}</p>
            </div>
            <div>
              <span>02</span>
              <p><strong>{{ t('auth.story.returnsTitle') }}</strong>{{ t('auth.story.returnsCopy') }}</p>
            </div>
            <div>
              <span>03</span>
              <p><strong>{{ t('auth.story.accessTitle') }}</strong>{{ t('auth.story.accessCopy') }}</p>
            </div>
          </div>
        </div>
      </aside>

      <div class="form-panel">
        <div class="form-frame">
          <div class="form-heading compact">
            <p class="eyebrow">{{ t('auth.register.eyebrow') }}</p>
            <h2>{{ t('auth.register.titleStart') }}<br><em>{{ t('auth.register.titleEmphasis') }}</em></h2>
            <p>{{ t('auth.register.intro') }}</p>
          </div>

          <form class="auth-form register-form" method="post" :inert="!formReady" @submit.prevent="submitRegistration">
            <div v-if="formError" class="error-banner" role="alert">
              <UIcon name="i-lucide-circle-alert" />
              <span>{{ formError }}</span>
            </div>

            <div class="field-row">
              <label class="field">
                <span>{{ t('auth.register.firstName') }} <small>{{ t('auth.register.optional') }}</small></span>
                <div class="field-control">
                  <input
                    v-model="registerForm.firstName"
                    type="text"
                    name="first_name"
                    autocomplete="given-name"
                    maxlength="50"
                    placeholder="Ada"
                    :disabled="isSubmitting"
                  >
                </div>
              </label>

              <label class="field">
                <span>{{ t('auth.register.lastName') }} <small>{{ t('auth.register.optional') }}</small></span>
                <div class="field-control">
                  <input
                    v-model="registerForm.lastName"
                    type="text"
                    name="last_name"
                    autocomplete="family-name"
                    maxlength="50"
                    placeholder="Lovelace"
                    :disabled="isSubmitting"
                  >
                </div>
              </label>
            </div>

            <label class="field">
              <span>{{ t('auth.register.email') }}</span>
              <div class="field-control">
                <UIcon name="i-lucide-mail" />
                <input
                  v-model="registerForm.email"
                  type="email"
                  name="email"
                  autocomplete="email"
                  placeholder="you@example.com"
                  :disabled="isSubmitting"
                  required
                >
              </div>
            </label>

            <label class="field">
              <span>{{ t('auth.register.username') }}</span>
              <div class="field-control">
                <UIcon name="i-lucide-at-sign" />
                <input
                  v-model="registerForm.username"
                  type="text"
                  name="username"
                  autocomplete="username"
                  minlength="3"
                  maxlength="50"
                  :placeholder="t('auth.register.usernamePlaceholder')"
                  :disabled="isSubmitting"
                  required
                >
              </div>
            </label>

            <div class="field-row">
              <label class="field">
                <span>{{ t('auth.register.password') }}</span>
                <div class="field-control">
                  <input
                    v-model="registerForm.password"
                    :type="showPassword ? 'text' : 'password'"
                    name="new_password"
                    autocomplete="new-password"
                    minlength="8"
                    maxlength="72"
                    :placeholder="t('auth.register.passwordPlaceholder')"
                    :disabled="isSubmitting"
                    required
                  >
                  <button
                    class="password-toggle"
                    type="button"
                    :aria-label="showPassword ? t('auth.password.hide') : t('auth.password.show')"
                    @click="showPassword = !showPassword"
                  >
                    <UIcon :name="showPassword ? 'i-lucide-eye-off' : 'i-lucide-eye'" />
                  </button>
                </div>
                <div v-if="registerForm.password" class="strength-meter" :aria-label="t('auth.register.strength.label', { strength: strengthLabel })">
                  <span
                    v-for="index in 4"
                    :key="index"
                    :class="['strength-bar', { filled: index <= passwordStrength }]"
                  />
                  <small>{{ strengthLabel }}</small>
                </div>
              </label>

              <label class="field">
                <span>{{ t('auth.register.confirmPassword') }}</span>
                <div class="field-control">
                  <input
                    v-model="registerForm.confirmPassword"
                    :type="showConfirmPassword ? 'text' : 'password'"
                    name="confirm_password"
                    autocomplete="new-password"
                    minlength="8"
                    maxlength="72"
                    :placeholder="t('auth.register.confirmPasswordPlaceholder')"
                    :disabled="isSubmitting"
                    required
                  >
                  <button
                    class="password-toggle"
                    type="button"
                    :aria-label="showConfirmPassword ? t('auth.password.hide') : t('auth.password.show')"
                    @click="showConfirmPassword = !showConfirmPassword"
                  >
                    <UIcon :name="showConfirmPassword ? 'i-lucide-eye-off' : 'i-lucide-eye'" />
                  </button>
                </div>
              </label>
            </div>

            <label class="field">
              <span>{{ t('auth.register.verificationCode') }}</span>
              <div class="field-control code-control">
                <UIcon name="i-lucide-badge-check" />
                <input
                  v-model="registerForm.verificationCode"
                  type="text"
                  name="verification_code"
                  autocomplete="one-time-code"
                  inputmode="numeric"
                  maxlength="6"
                  pattern="[0-9]{6}"
                  :placeholder="t('auth.register.verificationCodePlaceholder')"
                  :disabled="isSubmitting"
                  required
                >
                <button
                  class="code-button"
                  type="button"
                  :disabled="isSendingCode || codeCooldown > 0 || isSubmitting"
                  @click="sendVerificationCode"
                >
                  {{ codeButtonLabel }}
                </button>
              </div>
              <small class="field-hint">{{ t('auth.register.codeHint') }}</small>
            </label>

            <label class="choice-row required-choice">
              <input v-model="registerForm.acceptedTerms" type="checkbox" :disabled="isSubmitting">
              <span class="choice-box"><UIcon name="i-lucide-check" /></span>
              <span>
                {{ t('auth.register.termsBefore') }}
                <NuxtLink to="/terms-of-service">{{ t('auth.register.termsOfUse') }}</NuxtLink>
                {{ t('auth.register.termsAnd') }}
                <NuxtLink to="/privacy-policy">{{ t('auth.register.privacyPolicy') }}</NuxtLink>.
              </span>
            </label>

            <label class="choice-row">
              <input v-model="registerForm.marketingConsent" type="checkbox" :disabled="isSubmitting">
              <span class="choice-box"><UIcon name="i-lucide-check" /></span>
              <span>{{ t('auth.register.marketing') }} <small>{{ t('auth.register.optional') }}</small></span>
            </label>

            <button class="submit-button" type="submit" :disabled="!formReady || isSubmitting">
              <span v-if="isSubmitting" class="spinner" aria-hidden="true" />
              <span>{{ isSubmitting ? t('auth.register.submitting') : t('auth.register.submit') }}</span>
              <UIcon v-if="!isSubmitting" name="i-lucide-arrow-up-right" />
            </button>

            <p class="mode-prompt">
              {{ t('auth.register.existingMember') }}
              <NuxtLink :to="{ path: '/login', query: route.query.redirect ? { redirect: redirectTarget } : {} }">{{ t('auth.mode.signIn') }}</NuxtLink>
            </p>
          </form>

          <div class="form-footer">
            <span><UIcon name="i-lucide-lock-keyhole" /> {{ t('auth.footer.encrypted') }}</span>
            <span>{{ t('auth.footer.help') }}</span>
          </div>
        </div>
      </div>
    </section>
  </main>
</template>

<style scoped>
@import url('https://fonts.googleapis.com/css2?family=DM+Mono:wght@400;500&family=DM+Sans:opsz,wght@9..40,400;9..40,500;9..40,600;9..40,700&family=Playfair+Display:ital,wght@0,500;0,600;1,500;1,600&display=swap');

:global(*) { box-sizing: border-box; }
:global(body) { margin: 0; background: #fbf7f5; color: #241d21; font-family: 'DM Sans', Arial, sans-serif; }
:global(button), :global(input) { font: inherit; }
:global(button) { color: inherit; }

.auth-page {
  --ink: #241d21;
  --off-white: #fbf7f5;
  --linen: #f1e8e7;
  --coral: #9a4055;
  --coral-dark: #753043;
  --sea: #75636a;
  --line: rgba(36, 29, 33, .18);
  min-width: 320px;
  min-height: 100svh;
  overflow: hidden;
  background: var(--off-white);
  color: var(--ink);
}

.auth-header {
  position: relative;
  z-index: 5;
  height: 82px;
  display: grid;
  grid-template-columns: 1fr auto 1fr;
  align-items: center;
  padding: 0 clamp(20px, 4vw, 64px);
  border-bottom: 1px solid var(--line);
  background: var(--off-white);
}

.brand {
  display: inline-flex;
  align-items: flex-start;
  color: var(--ink);
  font-size: 28px;
  font-weight: 700;
  letter-spacing: .09em;
  line-height: 1;
  text-decoration: none;
}

.brand i {
  margin: -3px 0 0 3px;
  color: var(--coral);
  font-family: Georgia, serif;
  font-size: 21px;
  font-style: normal;
}

.back-link,
.secure-note {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  color: var(--sea);
  font-family: 'DM Mono', monospace;
  font-size: 10px;
  font-weight: 500;
  letter-spacing: .07em;
  text-transform: uppercase;
  text-decoration: none;
}

.back-link { width: fit-content; color: var(--ink); }
.back-link .iconify, .secure-note .iconify { width: 16px; height: 16px; stroke-width: 1.5; }
.secure-note { justify-self: end; }

.auth-layout {
  min-height: calc(100svh - 118px);
  display: grid;
  grid-template-columns: minmax(420px, 1.04fr) minmax(540px, .96fr);
}

.story-panel {
  position: relative;
  z-index: 0;
  min-height: 720px;
  overflow: hidden;
  display: flex;
  align-items: flex-end;
  padding: clamp(38px, 5vw, 76px);
  isolation: isolate;
  background: #513942 url('/lingerie/hero-lace.jpg') center 42% / cover no-repeat;
  color: #fff;
}

.story-panel::after {
  position: absolute;
  inset: 22px;
  z-index: -1;
  border: 1px solid rgba(255, 255, 255, .34);
  content: '';
  pointer-events: none;
}

.story-shade {
  position: absolute;
  inset: 0;
  z-index: -2;
  background:
    linear-gradient(180deg, rgba(35, 19, 25, .05) 18%, rgba(31, 15, 22, .74) 100%),
    linear-gradient(90deg, rgba(30, 15, 22, .38), transparent 66%);
}

.story-number {
  position: absolute;
  top: 47px;
  right: 48px;
  font-family: 'DM Mono', monospace;
  font-size: 10px;
  letter-spacing: .12em;
}

.story-content { width: min(100%, 650px); }

.eyebrow {
  margin: 0 0 14px;
  color: var(--coral);
  font-family: 'DM Mono', monospace;
  font-size: 10px;
  font-weight: 500;
  letter-spacing: .14em;
  line-height: 1.3;
  text-transform: uppercase;
}

.story-content > .eyebrow { color: #f2d5da; }

.story-content h1,
.form-heading h2 {
  margin: 0;
  font-family: 'Playfair Display', Georgia, serif;
  font-weight: 500;
  letter-spacing: -.025em;
}

.story-content h1 { font-size: clamp(48px, 5vw, 76px); line-height: .98; }
.story-content h1 em, .form-heading h2 em { font-weight: 500; }

.story-copy {
  max-width: 530px;
  margin: 25px 0 34px;
  color: rgba(255, 255, 255, .82);
  font-size: 14px;
  line-height: 1.75;
}

.story-benefits {
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  border-top: 1px solid rgba(255, 255, 255, .32);
}

.story-benefits > div {
  min-height: 104px;
  display: grid;
  grid-template-columns: auto 1fr;
  gap: 13px;
  padding: 19px 18px 10px 0;
}

.story-benefits > div + div { padding-left: 18px; border-left: 1px solid rgba(255, 255, 255, .24); }
.story-benefits span { color: #f2d5da; font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .08em; }

.story-benefits p {
  margin: 0;
  color: rgba(255, 255, 255, .7);
  font-size: 11px;
  line-height: 1.55;
}

.story-benefits strong {
  display: block;
  margin-bottom: 4px;
  color: #fff;
  font-size: 11px;
  font-weight: 600;
  letter-spacing: .02em;
}

.form-panel {
  display: flex;
  align-items: center;
  justify-content: center;
  padding: clamp(46px, 5vw, 82px) clamp(30px, 6vw, 96px);
  background:
    linear-gradient(rgba(36, 29, 33, .045) 1px, transparent 1px),
    linear-gradient(90deg, rgba(36, 29, 33, .045) 1px, transparent 1px),
    var(--off-white);
  background-size: 32px 32px;
}

.form-frame { width: min(100%, 570px); }

.form-heading { margin-bottom: 8px; }
.form-heading.compact { margin-bottom: 2px; }
.form-heading h2 { font-size: clamp(42px, 4vw, 59px); line-height: 1; }
.form-heading.compact h2 { font-size: clamp(39px, 3.4vw, 52px); }

.form-heading > p:last-child {
  max-width: 470px;
  margin: 19px 0 0;
  color: var(--sea);
  font-size: 13px;
  line-height: 1.65;
}

.error-banner {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  padding: 12px 14px;
  border-left: 2px solid var(--coral);
  background: rgba(154, 64, 85, .08);
  color: var(--coral-dark);
  font-size: 12px;
  line-height: 1.5;
}

.error-banner .iconify { flex: 0 0 auto; width: 16px; height: 16px; margin-top: 1px; }
.field-row { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 14px; }
.field { display: grid; gap: 8px; }

.field > span {
  display: flex;
  align-items: center;
  justify-content: space-between;
  color: var(--ink);
  font-family: 'DM Mono', monospace;
  font-size: 9px;
  font-weight: 500;
  letter-spacing: .08em;
  text-transform: uppercase;
}

.field > span small, .choice-row small {
  color: var(--sea);
  font-size: 8px;
  font-weight: 400;
  letter-spacing: .06em;
  text-transform: uppercase;
}

.field-control {
  min-height: 51px;
  display: flex;
  align-items: center;
  gap: 11px;
  padding: 0 15px;
  border: 1px solid var(--line);
  background: rgba(255, 255, 255, .7);
  transition: border-color .18s ease, box-shadow .18s ease, background .18s ease;
}

.field-control:focus-within {
  border-color: var(--ink);
  background: #fff;
  box-shadow: 4px 4px 0 rgba(154, 64, 85, .12);
}

.field-control > .iconify {
  flex: 0 0 auto;
  width: 17px;
  height: 17px;
  color: var(--sea);
  stroke-width: 1.5;
}

.field-control input {
  width: 100%;
  min-width: 0;
  height: 49px;
  padding: 0;
  border: 0;
  outline: 0;
  background: transparent;
  color: var(--ink);
  font-size: 13px;
}

.field-control input::placeholder { color: #a3979c; }
.field-control input:disabled { cursor: not-allowed; opacity: .65; }

.password-toggle {
  flex: 0 0 auto;
  display: grid;
  place-items: center;
  width: 31px;
  height: 31px;
  padding: 0;
  border: 0;
  background: transparent;
  color: var(--sea);
  cursor: pointer;
}

.password-toggle .iconify { width: 16px; height: 16px; stroke-width: 1.5; }
.code-control { padding-right: 7px; }

.code-button {
  flex: 0 0 auto;
  min-width: 105px;
  min-height: 37px;
  padding: 0 12px;
  border: 0;
  background: var(--linen);
  color: var(--coral-dark);
  cursor: pointer;
  font-family: 'DM Mono', monospace;
  font-size: 8px;
  font-weight: 500;
  letter-spacing: .05em;
  text-transform: uppercase;
}

.code-button:hover:not(:disabled) { color: #fff; background: var(--coral); }
.code-button:disabled { cursor: not-allowed; opacity: .55; }
.field-hint { color: var(--sea); font-size: 10px; line-height: 1.45; }

.strength-meter {
  display: flex;
  align-items: center;
  gap: 6px;
}

.strength-bar {
  flex: 1 1 0;
  height: 3px;
  background: var(--line);
  transition: background .2s ease;
}

.strength-bar.filled { background: var(--coral); }
.strength-meter small {
  color: var(--sea);
  font-family: 'DM Mono', monospace;
  font-size: 8px;
  letter-spacing: .06em;
  text-transform: uppercase;
}

.choice-row {
  position: relative;
  display: grid;
  grid-template-columns: 17px 1fr;
  align-items: start;
  gap: 9px;
  color: var(--sea);
  cursor: pointer;
  font-size: 10px;
  line-height: 1.5;
}

.choice-row input { position: absolute; width: 1px; height: 1px; opacity: 0; }

.choice-box {
  width: 17px;
  height: 17px;
  display: grid;
  place-items: center;
  margin-top: 1px;
  border: 1px solid var(--line);
  background: rgba(255, 255, 255, .7);
}

.choice-box .iconify { width: 12px; height: 12px; opacity: 0; }
.choice-row input:checked + .choice-box { border-color: var(--coral); background: var(--coral); color: #fff; }
.choice-row input:checked + .choice-box .iconify { opacity: 1; }
.choice-row input:focus-visible + .choice-box { outline: 2px solid var(--coral); outline-offset: 2px; }
.required-choice { margin-top: 2px; }

.submit-button {
  min-height: 52px;
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 11px;
  margin-top: 2px;
  padding: 0 20px;
  border: 1px solid var(--ink);
  background: var(--ink);
  color: #fff;
  cursor: pointer;
  font-family: 'DM Mono', monospace;
  font-size: 10px;
  font-weight: 500;
  letter-spacing: .07em;
  text-transform: uppercase;
  transition: .2s ease;
}

.submit-button:hover:not(:disabled) { color: var(--ink); background: transparent; }
.submit-button:disabled { cursor: wait; opacity: .72; }
.submit-button .iconify { width: 15px; height: 15px; }

.spinner {
  width: 15px;
  height: 15px;
  border: 1px solid rgba(255, 255, 255, .45);
  border-top-color: #fff;
  border-radius: 50%;
  animation: spin .7s linear infinite;
}

.mode-prompt { margin: 1px 0 0; color: var(--sea); font-size: 11px; text-align: center; }

.mode-prompt a {
  padding: 0;
  border-bottom: 1px solid currentColor;
  color: var(--coral-dark);
  text-decoration: none;
}

.form-footer {
  display: flex;
  justify-content: space-between;
  gap: 18px;
  margin-top: 40px;
  padding-top: 16px;
  border-top: 1px solid var(--line);
  color: var(--sea);
  font-family: 'DM Mono', monospace;
  font-size: 8px;
  letter-spacing: .04em;
  text-transform: uppercase;
}

.form-footer span { display: inline-flex; align-items: center; gap: 6px; }
.form-footer .iconify { width: 12px; height: 12px; }

.auth-form { display: grid; gap: 20px; }
.register-form { gap: 16px; }

@keyframes spin { to { transform: rotate(360deg); } }

@media (max-width: 1080px) {
  .auth-layout { grid-template-columns: minmax(360px, .86fr) minmax(500px, 1.14fr); }
  .story-benefits { grid-template-columns: 1fr; }
  .story-benefits > div { min-height: auto; padding: 12px 0; }
  .story-benefits > div + div { padding-left: 0; border-top: 1px solid rgba(255, 255, 255, .2); border-left: 0; }
  .form-panel { padding-inline: clamp(28px, 5vw, 62px); }
}

@media (max-width: 860px) {
  .auth-layout { display: flex; flex-direction: column; }
  .story-panel { min-height: 430px; padding: 54px 40px 42px; background-position: center 38%; }
  .story-content { width: min(100%, 650px); }
  .story-content h1 { font-size: 56px; }
  .story-copy { margin-bottom: 0; }
  .story-benefits { display: none; }
  .form-panel { padding: 58px 32px 68px; }
}

@media (max-width: 560px) {
  .auth-header { height: 68px; padding: 0 17px; }
  .brand { font-size: 21px; letter-spacing: .07em; }
  .brand i { font-size: 17px; }
  .back-link span, .secure-note span { display: none; }
  .back-link .iconify, .secure-note .iconify { width: 18px; height: 18px; }
  .story-panel { min-height: 355px; padding: 43px 25px 34px; }
  .story-panel::after { inset: 12px; }
  .story-number { top: 29px; right: 29px; }
  .story-content h1 { font-size: clamp(43px, 13vw, 57px); }
  .story-copy { max-width: 410px; font-size: 12px; line-height: 1.65; }
  .form-panel { padding: 46px 18px 54px; background-size: 24px 24px; }
  .form-heading h2, .form-heading.compact h2 { font-size: 42px; }
  .field-row { grid-template-columns: 1fr; }
  .auth-form, .register-form { gap: 17px; }
  .form-footer { align-items: flex-start; flex-direction: column; margin-top: 32px; }
}

@media (max-width: 390px) {
  .story-panel { min-height: 330px; }
  .story-copy { max-width: 300px; }
  .code-control { display: grid; grid-template-columns: auto minmax(0, 1fr); height: auto; padding: 0 7px 7px 15px; }
  .code-control > .iconify, .code-control input { grid-row: 1; }
  .code-button { grid-column: 1 / -1; width: 100%; }
}

@media (prefers-reduced-motion: reduce) {
  .submit-button, .field-control { transition: none; }
  .spinner { animation-duration: 1.4s; }
}
</style>
