<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { customerRequestMessage, useCustomerAccountApi } from '~/composables/useCustomerAccountApi'
import { useCustomerSession } from '~/composables/useCustomerSession'

definePageMeta({ middleware: ['customer-auth'] })

const accountApi = useCustomerAccountApi()
const session = useCustomerSession()

useHead(() => ({
  title: 'Security · Atelier',
  meta: [{ name: 'description', content: 'Change password, two-step status and account recovery guidance.' }]
}))

const status = ref<TwoStepStatus | null>(null)
const isLoading = ref(true)
const isSendingCode = ref(false)
const isSaving = ref(false)
const codeSent = ref(false)
const requestError = ref('')
const actionMessage = ref('')
const passwordError = ref('')
const twoStepError = ref('')
const form = reactive({ currentPassword: '', newPassword: '', confirmPassword: '', verificationCode: '' })
const recoveryForm = reactive({ email: '', enabled: true })
const score = computed(() => {
  const value = form.newPassword
  let points = 0
  if (value.length >= 8) points += 1
  if (value.length >= 12) points += 1
  if (/[A-Z]/.test(value)) points += 1
  if (/\d/.test(value)) points += 1
  if (/[^A-Za-z0-9]/.test(value)) points += 1
  return Math.min(5, points)
})

type TwoStepStatus = {
  enabled: boolean
  method: string
  recovery_email: string | null
  updated_at: string
}

async function loadSecurity() {
  isLoading.value = true
  requestError.value = ''
  const userId = await session.requireSignIn('/account/security')
  if (!userId) return
  try {
    const result = await accountApi.request<TwoStepStatus>('/users/me/two-step-verification')
    status.value = result
    recoveryForm.enabled = Boolean(result.enabled)
    recoveryForm.email = result.recovery_email || ''
  } catch (error: unknown) {
    requestError.value = customerRequestMessage(error, 'Security status could not be loaded.')
  } finally {
    isLoading.value = false
  }
}

async function sendCode() {
  if (isSendingCode.value) return
  isSendingCode.value = true
  try {
    await accountApi.postRaw('/auth/password-code')
    codeSent.value = true
    actionMessage.value = 'Verification code sent. Check your account inbox.'
  } catch (error: unknown) {
    passwordError.value = customerRequestMessage(error, 'Verification code could not be sent.')
  } finally {
    isSendingCode.value = false
  }
}

async function changePassword() {
  if (isSaving.value) return
  const code = form.verificationCode.trim()
  if (form.newPassword !== form.confirmPassword) {
    passwordError.value = 'New password and confirmation must match.'
    return
  }
  if (form.newPassword.length < 8 || form.newPassword.length > 72) {
    passwordError.value = 'New password must contain 8 to 72 characters.'
    return
  }
  if (!/^\d{6}$/.test(code)) {
    passwordError.value = 'Verification code must be exactly six digits.'
    return
  }
  isSaving.value = true
  passwordError.value = ''
  try {
    const response = await accountApi.postRaw<{ password_changed?: boolean, sessions_revoked?: boolean }>('/auth/change-password', {
      current_password: form.currentPassword,
      new_password: form.newPassword,
      verification_code: code
    }, { payloadMode: 'json' })
    if (response.sessions_revoked) {
      await session.clear()
      return
    }
    Object.assign(form, { currentPassword: '', newPassword: '', confirmPassword: '', verificationCode: '' })
    codeSent.value = false
    actionMessage.value = 'Password changed.'
  } catch (error: unknown) {
    passwordError.value = customerRequestMessage(error, 'Password could not be changed.')
  } finally {
    isSaving.value = false
  }
}

async function saveTwoStep() {
  if (!recoveryForm.email.trim()) {
    twoStepError.value = 'Recovery email is required to enable two-step verification.'
    return
  }
  try {
    const response = await accountApi.putRaw<TwoStepStatus>('/users/me/two-step-verification', {
      enabled: recoveryForm.enabled,
      recovery_email: recoveryForm.email.trim()
    }, { payloadMode: 'json' })
    status.value = response
    twoStepError.value = ''
    actionMessage.value = 'Two-step verification settings saved.'
  } catch (error: unknown) {
    twoStepError.value = customerRequestMessage(error, 'Two-step settings could not be saved.')
  }
}

onMounted(() => { void loadSecurity() })
</script>

<template>
  <CustomerAccountShell
    eyebrow="Account protection"
    title="Security"
    intro="Change your password and keep a verified recovery route."
  >
    <section class="security-page" :aria-busy="isLoading">
      <div class="page-heading"><span>Protection index</span><h2>Two gates, one account</h2></div>
      <div v-if="isLoading" class="columns" aria-live="polite"><div v-for="index in 2" :key="index" class="skeleton" /></div>
      <div v-else aria-live="polite">
        <div v-if="requestError" class="notice error" role="alert"><UIcon name="i-lucide-triangle-alert" /><span>{{ requestError }}</span><button type="button" @click="loadSecurity">Retry</button></div>
        <div v-if="actionMessage" class="notice" role="status">{{ actionMessage }}</div>
        <div class="columns">
          <section class="panel">
            <header><h3>Password</h3><p>Requires your current password and a six-digit email verification code. 8 to 72 characters.</p></header>
            <form class="form" @submit.prevent="changePassword">
              <label><span>Current password</span><input v-model="form.currentPassword" type="password" autocomplete="current-password" required></label>
              <label><span>New password</span><input v-model="form.newPassword" type="password" autocomplete="new-password" required></label>
              <div class="meter" aria-live="polite"><span class="bar" :style="{ width: `${(score / 5) * 100}%` }" /><small>{{ ['Too short', 'Weak', 'Fair', 'Good', 'Strong', 'Strong'][score] }}</small></div>
              <label><span>Confirm password</span><input v-model="form.confirmPassword" type="password" autocomplete="new-password" required></label>
              <div class="code-row">
                <label><span>Verification code</span><input v-model="form.verificationCode" inputmode="numeric" maxlength="6"></label>
                <button class="outline" type="button" :disabled="isSendingCode" @click="sendCode">{{ codeSent ? 'Send again' : 'Send code' }}</button>
              </div>
              <p v-if="passwordError" class="inline-error" role="alert">{{ passwordError }}</p>
              <button class="solid" type="submit" :disabled="isSaving">{{ isSaving ? 'Saving…' : 'Change password' }}</button>
            </form>
          </section>
          <section class="panel">
            <header><h3>Two-step verification</h3><p>{{ status?.enabled ? `Enabled by ${status.method || 'email verification'}.` : 'Add a verified recovery email before enabling two steps.' }}</p></header>
            <form class="form" @submit.prevent="saveTwoStep">
              <label class="toggle"><input v-model="recoveryForm.enabled" type="checkbox"><span class="toggle-copy">{{ recoveryForm.enabled ? 'Enabled' : 'Disabled' }}</span></label>
              <label><span>Recovery email</span><input v-model="recoveryForm.email" type="email" maxlength="120" required></label>
              <p v-if="twoStepError" class="inline-error" role="alert">{{ twoStepError }}</p>
              <button class="solid" type="submit">Save security setting</button>
            </form>
          </section>
        </div>
      </div>
    </section>
  </CustomerAccountShell>
</template>

<style scoped>
.security-page { display: grid; gap: 24px; }
.page-heading { display: grid; gap: 8px; }
.page-heading span { color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .18em; text-transform: uppercase; }
.page-heading h2 { margin: 0; font-family: 'Playfair Display', Georgia, serif; font-size: 34px; font-weight: 500; letter-spacing: -.03em; }
.columns { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 24px; align-items: start; }
.panel { padding: 26px; border: 1px solid var(--store-line); background: rgba(255,255,255,.72); }
.panel header h3 { margin: 0; font-family: 'Playfair Display', Georgia, serif; font-size: 26px; font-weight: 500; }
.panel header p { max-width: 430px; margin: 9px 0 22px; color: var(--store-muted); font-size: 12px; line-height: 1.7; }
.form { display: grid; gap: 16px; }
label { display: grid; gap: 7px; }
label span { color: var(--store-plum); font-family: 'DM Mono', monospace; font-size: 8px; letter-spacing: .12em; text-transform: uppercase; }
input { min-height: 42px; border: 1px solid var(--store-line); background: var(--store-paper); padding: 0 12px; font-size: 13px; }
.meter { display: grid; gap: 6px; }
.bar { height: 4px; background: var(--store-wine); transition: width .25s ease; }
.meter small { color: var(--store-plum); font-family: 'DM Mono', monospace; font-size: 8px; letter-spacing: .1em; text-transform: uppercase; }
.code-row { display: grid; grid-template-columns: minmax(0, 1fr) auto; gap: 10px; align-items: end; }
.outline { min-height: 42px; padding: 0 14px; border: 1px solid var(--store-ink); color: var(--store-ink); background: transparent; cursor: pointer; font-family: 'DM Mono', monospace; font-size: 9px; text-transform: uppercase; }
.solid { min-height: 46px; padding: 0 18px; border: 1px solid var(--store-ink); color: #fff; background: var(--store-ink); cursor: pointer; font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .1em; text-transform: uppercase; }
.solid:disabled, .outline:disabled { opacity: .55; cursor: wait; }
.toggle { display: flex; align-items: center; gap: 12px; }
.toggle input { width: 18px; height: 18px; accent-color: var(--store-wine); }
.toggle-copy { color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .1em; text-transform: uppercase; }
.inline-error { margin: 0; color: var(--store-wine); font-size: 11px; }
.notice { display: flex; align-items: center; gap: 9px; padding: 12px 15px; border: 1px solid var(--store-line); background: rgba(255,255,255,.78); font-size: 12px; }
.notice.error { border-color: rgba(154,64,85,.5); color: var(--store-wine); }
.notice button { margin-left: auto; border: 1px solid currentColor; background: transparent; padding: 6px 10px; }
.skeleton { min-height: 300px; background: linear-gradient(90deg, var(--store-linen), rgba(255,255,255,.8), var(--store-linen)); animation: shimmer 1.3s ease infinite; }
.security-page :deep(a:focus-visible), .security-page :deep(button:focus-visible), .security-page :deep(input:focus-visible) { outline: 2px solid var(--store-wine); outline-offset: 3px; }
@media (max-width: 760px) { .columns, .code-row { grid-template-columns: 1fr; } }
@media (prefers-reduced-motion: reduce) { .skeleton { animation: none; } }
@keyframes shimmer { 50% { opacity: .7; } }
</style>
