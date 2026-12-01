<script setup lang="ts">
import { computed, reactive, ref } from 'vue'
import { customerRequestMessage } from '~/composables/useCustomerAccountApi'

definePageMeta({ middleware: ['customer-auth'] })
const { t } = useStorefrontI18n()
useHead(() => ({ title: t('auth.security.title') }))

const authApi = useCustomerAuthApi()
const router = useRouter()
const toast = useToast()
const isSendingCode = ref(false)
const isSaving = ref(false)
const codeSent = ref(false)
const actionMessage = ref('')
const passwordError = ref('')
const form = reactive({ currentPassword: '', newPassword: '', confirmPassword: '', verificationCode: '' })
const score = computed(() => {
  const value = form.newPassword
  if (value.length < 8) return 0
  let points = 1
  if (value.length >= 12) points += 1
  if (/[A-Z]/.test(value)) points += 1
  if (/\d/.test(value)) points += 1
  if (/[^A-Za-z0-9]/.test(value)) points += 1
  return Math.min(5, points)
})

async function sendCode() {
  if (isSendingCode.value || isSaving.value) return
  isSendingCode.value = true
  passwordError.value = ''
  actionMessage.value = ''
  try {
    await authApi.sendPasswordChangeCode()
    codeSent.value = true
    actionMessage.value = t('accountProfile.emailVerification.sentHint')
  } catch (error: unknown) {
    passwordError.value = customerRequestMessage(error, t('auth.register.codeSendFailed'))
  } finally {
    isSendingCode.value = false
  }
}

async function changePassword() {
  if (isSaving.value || isSendingCode.value) return
  const code = form.verificationCode.trim()
  if (form.newPassword !== form.confirmPassword) {
    passwordError.value = t('auth.passwordReset.passwordMismatch')
    return
  }
  if (form.newPassword.length < 8 || form.newPassword.length > 72) {
    passwordError.value = t('auth.passwordReset.passwordLength')
    return
  }
  if (!/^\d{6}$/.test(code)) {
    passwordError.value = t('auth.register.validation.code')
    return
  }

  isSaving.value = true
  passwordError.value = ''
  actionMessage.value = ''
  try {
    const response = await authApi.changePassword(form.currentPassword, form.newPassword, code)
    if (!response.password_changed) throw new Error(t('auth.security.unconfirmed'))
    Object.assign(form, { currentPassword: '', newPassword: '', confirmPassword: '', verificationCode: '' })
    codeSent.value = false
    if (response.sessions_revoked) {
      await authApi.logout().catch(() => {})
      toast.add({ title: t('auth.security.changed'), description: t('auth.security.signInAgain'), color: 'success' })
      await router.replace('/login')
    } else {
      actionMessage.value = t('auth.security.changed')
    }
  } catch (error: unknown) {
    passwordError.value = customerRequestMessage(error, t('auth.security.failed'))
  } finally {
    isSaving.value = false
  }
}
</script>

<template>
  <CustomerAccountShell :eyebrow="t('auth.security.eyebrow')" :title="t('auth.security.title')">
    <section class="security-page" :aria-busy="isSendingCode || isSaving">
      <div v-if="actionMessage" class="notice" role="status">{{ actionMessage }}</div>
      <div class="columns">
        <section class="panel">
          <header><h3>{{ t('auth.login.password') }}</h3><p>{{ t('auth.security.instructions') }}</p></header>
          <form class="form" @submit.prevent="changePassword">
            <label><span>{{ t('auth.security.currentPassword') }}</span><input v-model="form.currentPassword" type="password" autocomplete="current-password" required></label>
            <label><span>{{ t('auth.passwordReset.newPassword') }}</span><input v-model="form.newPassword" type="password" autocomplete="new-password" required></label>
            <div class="meter" aria-live="polite"><span class="bar" :style="{ width: `${(score / 5) * 100}%` }" /><small>{{ t('auth.register.strength.' + ['tooShort', 'weak', 'fair', 'good', 'strong', 'strong'][score]) }}</small></div>
            <label><span>{{ t('auth.passwordReset.confirmPassword') }}</span><input v-model="form.confirmPassword" type="password" autocomplete="new-password" required></label>
            <div class="code-row">
              <label><span>{{ t('auth.register.verificationCode') }}</span><input v-model="form.verificationCode" autocomplete="one-time-code" inputmode="numeric" maxlength="6" required></label>
              <button class="outline" type="button" :disabled="isSendingCode || isSaving" @click="sendCode">{{ t(isSendingCode ? 'auth.register.sending' : codeSent ? 'auth.register.sendAgain' : 'auth.register.sendCode') }}</button>
            </div>
            <p v-if="passwordError" class="inline-error" role="alert">{{ passwordError }}</p>
            <button class="solid" type="submit" :disabled="isSaving || isSendingCode">{{ t(isSaving ? 'accountProfile.saving' : 'auth.security.change') }}</button>
          </form>
        </section>
        <section class="panel">
          <header><h3>{{ t('auth.security.twoStep') }}</h3><p>{{ t('auth.security.twoStepUnavailable') }}</p></header>
        </section>
      </div>
    </section>
  </CustomerAccountShell>
</template>

<style scoped>
.security-page { display: grid; gap: 24px; }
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
.inline-error { margin: 0; color: var(--store-wine); font-size: 11px; }
.notice { display: flex; align-items: center; gap: 9px; padding: 12px 15px; border: 1px solid var(--store-line); background: rgba(255,255,255,.78); font-size: 12px; }
.security-page :deep(a:focus-visible), .security-page :deep(button:focus-visible), .security-page :deep(input:focus-visible) { outline: 2px solid var(--store-wine); outline-offset: 3px; }
@media (max-width: 760px) { .columns, .code-row { grid-template-columns: 1fr; } }
</style>
