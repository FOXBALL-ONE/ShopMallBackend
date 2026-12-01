<script setup lang="ts">
import { onBeforeUnmount, reactive, ref } from 'vue'

interface RequestError {
  data?: { message?: string }
  response?: { _data?: { message?: string } }
  statusMessage?: string
  message?: string
}

const router = useRouter()
const toast = useToast()
const authApi = useCustomerAuthApi()

const form = reactive({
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
const showPassword = ref(false)
const showConfirmPassword = ref(false)
const isSubmitting = ref(false)
const isSendingCode = ref(false)
const codeSent = ref(false)
const codeCooldown = ref(0)
const formError = ref('')
let cooldownTimer: ReturnType<typeof setInterval> | null = null

const emailPattern = /^[^\s@]+@[^\s@]+\.[^\s@]+$/
const maxEmailLength = 100
const emailLengthError = 'Email address may contain at most 100 characters.'
const codeButtonLabel = computed(() => {
  if (isSendingCode.value) return 'Sending…'
  if (codeCooldown.value > 0) return `Resend in ${codeCooldown.value}s`
  return codeSent.value ? 'Send again' : 'Send code'
})

function requestMessage(error: unknown, fallback = 'Registration is temporarily unavailable.') {
  const value = error as RequestError | null | undefined
  return value?.data?.message ?? value?.response?._data?.message ?? value?.statusMessage ?? value?.message ?? fallback
}

function startCooldown() {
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

async function sendVerificationCode() {
  const email = form.email.trim()
  formError.value = ''
  if (email.length > maxEmailLength) {
    formError.value = emailLengthError
    return
  }
  if (!emailPattern.test(email)) {
    formError.value = 'Enter a valid email address before requesting a code.'
    return
  }
  if (isSendingCode.value || codeCooldown.value > 0) return

  isSendingCode.value = true
  try {
    const message = await authApi.sendRegistrationCode(email)
    codeSent.value = true
    startCooldown()
    toast.add({ title: 'Verification code sent', description: message || 'Check your inbox for the six-digit code.', color: 'success' })
  } catch (error: unknown) {
    formError.value = requestMessage(error, 'The verification code could not be sent.')
    toast.add({ title: 'Code not sent', description: formError.value, color: 'error' })
  } finally {
    isSendingCode.value = false
  }
}

function validate() {
  const email = form.email.trim()
  const username = form.username.trim()
  if (email.length > maxEmailLength) return emailLengthError
  if (!emailPattern.test(email)) return 'Enter a valid email address.'
  if (username.includes('@')) return 'Username cannot contain the @ character.'
  if (username.length < 3 || username.length > 50) return 'Username must contain 3 to 50 characters.'
  if (form.password.length < 8 || form.password.length > 72) return 'Password must contain 8 to 72 characters.'
  if (form.password !== form.confirmPassword) return 'The confirmation password does not match.'
  if (!/^\d{6}$/.test(form.verificationCode.trim())) return 'Enter the six-digit email verification code.'
  if (form.firstName.trim().length > 50 || form.lastName.trim().length > 50) return 'Each name may contain at most 50 characters.'
  if (!form.acceptedTerms) return 'Accept the terms and privacy policy to continue.'
  return ''
}

async function submitRegistration() {
  formError.value = validate()
  if (formError.value) return

  isSubmitting.value = true
  try {
    const registered = await authApi.registerAccount({
      email: form.email.trim(),
      username: form.username.trim(),
      password: form.password,
      verificationCode: form.verificationCode.trim(),
      firstName: form.firstName.trim() || undefined,
      lastName: form.lastName.trim() || undefined,
      marketingConsent: form.marketingConsent
    })
    const session = await authApi.login(registered.email, form.password)
    form.password = ''
    form.confirmPassword = ''
    const displayName = session.user_info.first_name.trim() || session.user_info.username
    toast.add({ title: `Welcome, ${displayName}`, description: 'Your account has been created.', color: 'success' })
    await router.replace('/account')
  } catch (error: unknown) {
    formError.value = requestMessage(error)
    toast.add({ title: 'Registration failed', description: formError.value, color: 'error' })
  } finally {
    isSubmitting.value = false
  }
}

onBeforeUnmount(() => {
  if (cooldownTimer) clearInterval(cooldownTimer)
})
</script>

<template>
  <main class="register-page" :aria-busy="isSubmitting || isSendingCode">
    <StoreHeader />
    <section class="store-container register-shell">
      <header class="register-heading">
        <p>02 / Membership</p>
        <h1>Create your <em>personal record</em></h1>
        <p class="heading-copy">Registration verifies your email, then signs you in automatically.</p>
      </header>

      <div class="register-grid">
        <form class="register-form" novalidate @submit.prevent="submitRegistration">
          <div v-if="formError" class="status-error" role="alert">
            <UIcon name="i-lucide-circle-alert" /><span>{{ formError }}</span>
          </div>

          <div class="field-grid">
            <label><span>First name <small>Optional</small></span><input v-model="form.firstName" type="text" name="given-name" autocomplete="given-name" maxlength="50" :disabled="isSubmitting"></label>
            <label><span>Last name <small>Optional</small></span><input v-model="form.lastName" type="text" name="family-name" autocomplete="family-name" maxlength="50" :disabled="isSubmitting"></label>
          </div>

          <label><span>Email address</span><input v-model="form.email" type="email" name="email" autocomplete="email" placeholder="you@example.com" :disabled="isSubmitting" required></label>
          <label><span>Username</span><input v-model="form.username" type="text" name="username" autocomplete="username" minlength="3" maxlength="50" :disabled="isSubmitting" required></label>

          <div class="field-grid">
            <label><span>Password</span>
              <div class="input-shell">
                <input v-model="form.password" :type="showPassword ? 'text' : 'password'" name="new-password" autocomplete="new-password" minlength="8" maxlength="72" :disabled="isSubmitting" required>
                <button type="button" :aria-pressed="showPassword" aria-label="Toggle password visibility" @click="showPassword = !showPassword"><UIcon :name="showPassword ? 'i-lucide-eye-off' : 'i-lucide-eye'" /></button>
              </div>
            </label>
            <label><span>Confirm password</span>
              <div class="input-shell">
                <input v-model="form.confirmPassword" :type="showConfirmPassword ? 'text' : 'password'" name="confirm-password" autocomplete="new-password" minlength="8" maxlength="72" :disabled="isSubmitting" required>
                <button type="button" :aria-pressed="showConfirmPassword" aria-label="Toggle confirmation visibility" @click="showConfirmPassword = !showConfirmPassword"><UIcon :name="showConfirmPassword ? 'i-lucide-eye-off' : 'i-lucide-eye'" /></button>
              </div>
            </label>
          </div>

          <label><span>Email verification code</span>
            <div class="code-shell">
              <input v-model="form.verificationCode" type="text" inputmode="numeric" autocomplete="one-time-code" maxlength="6" pattern="[0-9]{6}" :disabled="isSubmitting" required>
              <button type="button" :disabled="isSendingCode || codeCooldown > 0 || isSubmitting" @click="sendVerificationCode">{{ codeButtonLabel }}</button>
            </div>
            <small>Six digits. Codes are sent to the email address above.</small>
          </label>

          <label class="choice"><input v-model="form.acceptedTerms" type="checkbox" :disabled="isSubmitting"><span class="check"><UIcon name="i-lucide-check" /></span><span>I accept the <NuxtLink to="/terms-of-service">Terms of Service</NuxtLink> and <NuxtLink to="/privacy-policy">Privacy Policy</NuxtLink>.</span></label>
          <label class="choice"><input v-model="form.marketingConsent" type="checkbox" :disabled="isSubmitting"><span class="check"><UIcon name="i-lucide-check" /></span><span>Send occasional collection notes and private previews.</span></label>

          <button class="primary-action" type="submit" :disabled="isSubmitting">
            <span v-if="isSubmitting" class="loading-ring" aria-hidden="true" /> {{ isSubmitting ? 'Creating account…' : 'Create account' }}
          </button>
          <p class="switch-copy">Already a member? <NuxtLink to="/login">Sign in</NuxtLink></p>
        </form>

        <aside class="register-aside">
          <div><span class="aside-index">01</span><h2>Verified from the first step</h2><p>Email verification protects saved measurements and delivery records.</p></div>
          <div><span class="aside-index">02</span><h2>Secure by default</h2><p>Passwords are 8–72 characters and sessions revoke after reset.</p></div>
          <div><span class="aside-index">03</span><h2>Preferences, preserved</h2><p>Your language, currency and consent choices stay editable.</p></div>
        </aside>
      </div>
    </section>
    <StoreFooter />
  </main>
</template>

<style scoped>
.register-page { min-height: 100vh; color: var(--store-ink); background: var(--store-paper); }
.register-shell { padding-top: clamp(58px, 7vw, 108px); padding-bottom: clamp(75px, 9vw, 145px); }
.register-heading > p, .register-aside .aside-index { margin: 0; color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 10px; letter-spacing: .12em; text-transform: uppercase; }
.register-heading h1 { margin: 18px 0 0; font-family: 'Playfair Display', Georgia, serif; font-size: clamp(52px, 7vw, 106px); font-weight: 500; letter-spacing: -.045em; line-height: .9; }
.register-heading h1 em { font-style: italic; }
.heading-copy { width: min(100%, 620px); margin: 26px 0 44px; color: var(--store-muted); font-size: 15px; line-height: 1.7; }
.register-grid { display: grid; grid-template-columns: minmax(0, 1.15fr) minmax(280px, .65fr); gap: clamp(24px, 4vw, 66px); align-items: start; }
.register-form { padding: clamp(26px, 4vw, 45px); border: 1px solid var(--store-line); background: #fffdfb; display: grid; gap: 22px; }
.field-grid { display: grid; grid-template-columns: 1fr 1fr; gap: 18px; }
.register-form label { display: grid; gap: 8px; }
.register-form label > span, .code-shell button, .input-shell button { color: var(--store-ink); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .08em; text-transform: uppercase; }
.register-form label > span small { color: var(--store-muted); }
.register-form input:not([type='checkbox']) { min-height: 48px; width: 100%; box-sizing: border-box; padding: 0 13px; border: 1px solid var(--store-line); outline: 0; color: inherit; background: var(--store-paper); font-family: 'DM Sans', Arial, sans-serif; font-size: 13px; }
.input-shell { position: relative; display: block; }
.input-shell button { position: absolute; top: 6px; right: 6px; width: 36px; height: 36px; display: grid; place-items: center; border: 1px solid transparent; background: transparent; cursor: pointer; }
.input-shell button:hover { border-color: var(--store-line); background: #fff; }
.input-shell button .iconify { width: 15px; height: 15px; color: var(--store-wine); }
.input-shell input { padding-right: 52px; }
.code-shell { display: flex; gap: 9px; }
.code-shell input { flex: 1; min-width: 0; font-family: 'DM Mono', monospace; letter-spacing: .18em; }
.code-shell button { min-width: 115px; padding: 0 12px; border: 1px solid var(--store-ink); color: #fff; background: var(--store-ink); cursor: pointer; }
.code-shell button:disabled { opacity: .55; cursor: wait; }
.register-form label > small { color: var(--store-muted); font-size: 10px; line-height: 1.5; }
.choice { grid-template-columns: 20px minmax(0, 1fr); align-items: start; gap: 11px; }
.choice input { position: absolute; width: 1px; height: 1px; overflow: hidden; clip: rect(0, 0, 0, 0); }
.check { width: 20px; height: 20px; display: grid; place-items: center; border: 1px solid var(--store-muted); color: transparent; background: transparent; }
.check .iconify { width: 13px; height: 13px; }
.choice input:checked + .check { color: #fff; background: var(--store-wine); border-color: var(--store-wine); }
.choice input:focus-visible + .check { outline: 2px solid var(--store-wine); outline-offset: 2px; }
.choice span:last-child { font-size: 12px; line-height: 1.6; }
.choice a { color: var(--store-wine); text-underline-offset: 3px; }
.status-error { display: flex; gap: 9px; align-items: flex-start; padding: 13px; color: var(--store-wine-dark); background: #f7e9e7; font-size: 12px; line-height: 1.55; }
.status-error .iconify { width: 16px; height: 16px; margin-top: 1px; flex: 0 0 auto; }
.primary-action { min-height: 53px; border: 1px solid var(--store-ink); color: #fff; background: var(--store-ink); cursor: pointer; font-family: 'DM Mono', monospace; font-size: 11px; letter-spacing: .08em; text-transform: uppercase; display: inline-flex; align-items: center; justify-content: center; gap: 9px; }
.primary-action:hover:not(:disabled) { border-color: var(--store-wine); background: var(--store-wine); }
.primary-action:disabled { cursor: wait; opacity: .68; }
.switch-copy { margin: 0; color: var(--store-muted); font-size: 12px; }
.switch-copy a { color: var(--store-wine); font-weight: 600; }
.register-aside { display: grid; gap: 1px; background: var(--store-line); }
.register-aside > div { padding: 29px; background: var(--store-linen); }
.register-aside h2 { margin: 15px 0 10px; font-family: 'Playfair Display', Georgia, serif; font-size: 26px; font-weight: 500; }
.register-aside p { margin: 0; color: var(--store-muted); font-size: 12px; line-height: 1.7; }
.loading-ring { width: 14px; height: 14px; border: 2px solid rgba(255,255,255,.3); border-top-color: #fff; border-radius: 50%; animation: register-spin .75s linear infinite; }
@keyframes register-spin { to { transform: rotate(360deg); } }
.register-form :deep(input:focus-visible), .register-form :deep(a:focus-visible), .register-form :deep(button:focus-visible), .primary-action:focus-visible { outline: 2px solid var(--store-wine); outline-offset: 2px; }
@media (max-width: 920px) { .register-grid { grid-template-columns: 1fr; } }
@media (max-width: 620px) { .field-grid { grid-template-columns: 1fr; } .code-shell { flex-direction: column; } .code-shell button { min-height: 46px; } }
@media (prefers-reduced-motion: reduce) { .loading-ring { animation: none; } }
</style>
