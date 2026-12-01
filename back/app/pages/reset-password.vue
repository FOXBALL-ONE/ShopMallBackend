<script setup lang="ts">
import { computed, reactive, ref } from 'vue'

interface RequestError {
  data?: { message?: string }
  response?: { _data?: { message?: string } }
  statusMessage?: string
  message?: string
}

const route = useRoute()
const router = useRouter()
const toast = useToast()
const authApi = useCustomerAuthApi()
const form = reactive({ token: '', newPassword: '', confirmPassword: '' })
const showNewPassword = ref(false)
const showConfirmPassword = ref(false)
const isSubmitting = ref(false)
const isComplete = ref(false)
const formError = ref('')

const hasResetToken = computed(() => Boolean(form.token.trim()))

function readToken() {
  const token = Array.isArray(route.query.token) ? route.query.token[0] : route.query.token
  if (typeof token === 'string' && token.trim()) form.token = token.trim()
}

function requestMessage(error: unknown, fallback = 'The password could not be reset.') {
  const value = error as RequestError | null | undefined
  return value?.data?.message ?? value?.response?._data?.message ?? value?.statusMessage ?? value?.message ?? fallback
}

async function submitReset() {
  formError.value = ''
  const token = form.token.trim()
  if (!token) return
  if (form.newPassword.length < 8 || form.newPassword.length > 72) {
    formError.value = 'New password must contain 8 to 72 characters.'
    return
  }
  if (form.newPassword !== form.confirmPassword) {
    formError.value = 'The confirmation password does not match.'
    return
  }

  isSubmitting.value = true
  try {
    const response = await authApi.resetPassword(token, form.newPassword, form.confirmPassword)
    isComplete.value = true
    form.newPassword = ''
    form.confirmPassword = ''
    toast.add({
      title: 'Password updated',
      description: response.data.sessions_revoked ? 'All previous sessions were revoked.' : 'You can now sign in with the new password.',
      color: 'success'
    })
    await router.replace('/login')
  } catch (error: unknown) {
    formError.value = requestMessage(error)
    toast.add({ title: 'Reset failed', description: formError.value, color: 'error' })
  } finally {
    isSubmitting.value = false
  }
}

onMounted(readToken)
</script>

<template>
  <main class="reset-page" :aria-busy="isSubmitting">
    <StoreHeader />
    <section class="store-container reset-shell">
      <article class="reset-panel">
        <p>Password reset</p>
        <h1>Choose a <em>new key</em></h1>
        <p class="reset-copy">Paste the reset token from your email, or open the emailed link and it will be filled automatically.</p>

        <div v-if="!hasResetToken" class="status warning" role="status" aria-live="polite">
          <UIcon name="i-lucide-key-round" />
          <span>No reset token detected. Request a new reset link to continue.</span>
        </div>
        <div v-else-if="formError" class="status error" role="alert"><UIcon name="i-lucide-circle-alert" /><span>{{ formError }}</span></div>

        <form v-if="hasResetToken" @submit.prevent="submitReset">
          <label><span>Reset token</span><input v-model="form.token" type="text" autocomplete="off" spellcheck="false" :disabled="isSubmitting || isComplete" required></label>
          <label><span>New password</span>
            <div class="password-shell"><input v-model="form.newPassword" :type="showNewPassword ? 'text' : 'password'" autocomplete="new-password" minlength="8" maxlength="72" :disabled="isSubmitting || isComplete" required><button type="button" :aria-pressed="showNewPassword" @click="showNewPassword = !showNewPassword"><UIcon :name="showNewPassword ? 'i-lucide-eye-off' : 'i-lucide-eye'" /></button></div>
            <small>8–72 characters.</small>
          </label>
          <label><span>Confirm password</span>
            <div class="password-shell"><input v-model="form.confirmPassword" :type="showConfirmPassword ? 'text' : 'password'" autocomplete="new-password" minlength="8" maxlength="72" :disabled="isSubmitting || isComplete" required><button type="button" :aria-pressed="showConfirmPassword" @click="showConfirmPassword = !showConfirmPassword"><UIcon :name="showConfirmPassword ? 'i-lucide-eye-off' : 'i-lucide-eye'" /></button></div>
          </label>
          <button class="primary-action" type="submit" :disabled="isSubmitting || isComplete">
            <span v-if="isSubmitting" class="ring" aria-hidden="true" />{{ isSubmitting ? 'Updating…' : 'Reset password' }}
          </button>
        </form>
        <NuxtLink v-else class="primary-action link-action" to="/forgot-password">Request a reset link</NuxtLink>
      </article>
      <aside aria-label="Password guidance"><h2>Revoked sessions</h2><p>A successful reset clears existing sessions. Sign in again on every device.</p><div class="reset-mark" aria-hidden="true">P°</div></aside>
    </section>
    <StoreFooter />
  </main>
</template>

<style scoped>
.reset-page { min-height: 100vh; color: var(--store-ink); background: var(--store-paper); }
.reset-shell { display: grid; grid-template-columns: minmax(0, 1fr) minmax(260px, .55fr); gap: clamp(28px, 4vw, 72px); align-items: stretch; padding-top: clamp(64px, 8vw, 122px); padding-bottom: clamp(82px, 10vw, 154px); }
.reset-panel { padding: clamp(28px, 4vw, 54px); border: 1px solid var(--store-line); background: #fffdfb; }
.reset-panel > p, .reset-panel label span { color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 10px; letter-spacing: .1em; text-transform: uppercase; }
.reset-panel h1 { margin: 18px 0 0; font-family: 'Playfair Display', Georgia, serif; font-size: clamp(46px, 5.8vw, 88px); font-weight: 500; letter-spacing: -.045em; line-height: .92; }
.reset-panel h1 em { font-style: italic; }
.reset-copy { max-width: 540px; margin: 22px 0 34px; color: var(--store-muted); font-size: 14px; line-height: 1.75; }
.reset-panel form { display: grid; gap: 22px; }
.reset-panel label { display: grid; gap: 8px; }
.reset-panel label span { color: var(--store-ink); }
.reset-panel input { min-height: 50px; width: 100%; box-sizing: border-box; padding: 0 13px; border: 1px solid var(--store-line); outline: 0; color: inherit; background: var(--store-paper); font-family: 'DM Sans', Arial, sans-serif; font-size: 13px; }
.password-shell { position: relative; }
.password-shell button { position: absolute; top: 6px; right: 6px; width: 38px; height: 38px; display: grid; place-items: center; border: 1px solid transparent; background: transparent; cursor: pointer; }
.password-shell button:hover { border-color: var(--store-line); background: #fff; }
.password-shell button .iconify { width: 15px; height: 15px; color: var(--store-wine); }
.password-shell input { padding-right: 52px; }
.reset-panel small { color: var(--store-muted); font-size: 10px; }
.primary-action { min-height: 52px; display: inline-flex; align-items: center; justify-content: center; gap: 9px; border: 1px solid var(--store-ink); color: #fff; background: var(--store-ink); cursor: pointer; font-family: 'DM Mono', monospace; font-size: 11px; letter-spacing: .08em; text-transform: uppercase; text-decoration: none; }
.primary-action:hover:not(:disabled) { border-color: var(--store-wine); background: var(--store-wine); }
.primary-action:disabled { cursor: wait; opacity: .68; }
.link-action { width: fit-content; margin-top: 30px; padding: 0 22px; }
.status { display: flex; gap: 10px; align-items: flex-start; margin-bottom: 26px; padding: 15px; font-size: 13px; line-height: 1.6; }
.status .iconify { width: 18px; height: 18px; flex: 0 0 auto; margin-top: 1px; }
.status.warning { color: #7b5428; background: #f6ecdb; }
.status.error { color: var(--store-wine-dark); background: #f7e9e7; }
.reset-shell aside { position: relative; overflow: hidden; padding: clamp(28px, 4vw, 48px); color: #fff; background: linear-gradient(135deg, rgba(117,48,67,.92), rgba(36,29,33,.96)); }
.reset-shell aside h2 { margin: 0; font-family: 'Playfair Display', Georgia, serif; font-size: clamp(30px, 3.6vw, 44px); font-weight: 500; }
.reset-shell aside p { margin: 17px 0 0; color: rgba(255,255,255,.75); font-size: 13px; line-height: 1.75; }
.reset-mark { position: absolute; right: 27px; bottom: 21px; color: var(--store-blush); font-family: 'Playfair Display', Georgia, serif; font-size: 44px; }
.ring { width: 14px; height: 14px; border: 2px solid rgba(255,255,255,.3); border-top-color: #fff; border-radius: 50%; animation: reset-spin .75s linear infinite; }
@keyframes reset-spin { to { transform: rotate(360deg); } }
.reset-panel :deep(input:focus-visible), .reset-panel :deep(button:focus-visible), .reset-panel :deep(a:focus-visible) { outline: 2px solid var(--store-wine); outline-offset: 2px; }
@media (max-width: 820px) { .reset-shell { grid-template-columns: 1fr; } }
@media (prefers-reduced-motion: reduce) { .ring { animation: none; } }
</style>
