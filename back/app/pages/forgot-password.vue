<script setup lang="ts">
import { reactive, ref } from 'vue'

interface RequestError {
  data?: { message?: string }
  response?: { _data?: { message?: string } }
  statusMessage?: string
  message?: string
}

const toast = useToast()
const authApi = useCustomerAuthApi()
const form = reactive({ email: '' })
const isSubmitting = ref(false)
const requestSent = ref(false)
const formError = ref('')

async function submitRequest() {
  formError.value = ''
  const email = form.email.trim()
  if (!/^[^\s@]+@[^\s@]+\.[^\s@]+$/.test(email)) {
    formError.value = 'Enter a valid email address.'
    return
  }
  isSubmitting.value = true
  try {
    const message = await authApi.requestPasswordReset(email)
    requestSent.value = true
    toast.add({ title: 'Reset instructions sent', description: message || 'Check the inbox for your reset link.', color: 'success' })
  } catch (error: unknown) {
    const value = error as RequestError | null | undefined
    formError.value = value?.data?.message ?? value?.response?._data?.message ?? value?.statusMessage ?? value?.message ?? 'The reset request could not be sent.'
    toast.add({ title: 'Request failed', description: formError.value, color: 'error' })
  } finally {
    isSubmitting.value = false
  }
}
</script>

<template>
  <main class="recovery-page" :aria-busy="isSubmitting">
    <StoreHeader />
    <section class="store-container recovery-shell">
      <div class="recovery-panel">
        <p>Account recovery</p>
        <h1>Request a <em>reset link</em></h1>
        <p class="recovery-copy">Enter the email linked to your account. We send one reset link with a time-limited token.</p>

        <div v-if="requestSent" class="status success" role="status" aria-live="polite">
          <UIcon name="i-lucide-mail-check" />
          <span>If the address exists, reset instructions are on their way. The link expires after use or time limit.</span>
        </div>
        <div v-else-if="formError" class="status error" role="alert"><UIcon name="i-lucide-circle-alert" /><span>{{ formError }}</span></div>

        <form v-if="!requestSent" @submit.prevent="submitRequest">
          <label for="recovery-email"><span>Email address</span>
            <input id="recovery-email" v-model="form.email" type="email" name="email" autocomplete="email" placeholder="you@example.com" :disabled="isSubmitting" required>
          </label>
          <button class="primary-action" type="submit" :disabled="isSubmitting">
            <span v-if="isSubmitting" class="ring" aria-hidden="true" />{{ isSubmitting ? 'Sending…' : 'Send reset link' }}
          </button>
        </form>

        <div class="recovery-links">
          <NuxtLink to="/login"><UIcon name="i-lucide-arrow-left" /> Back to sign in</NuxtLink>
          <NuxtLink v-if="requestSent" to="/reset-password">Open reset form <UIcon name="i-lucide-arrow-up-right" /></NuxtLink>
        </div>
      </div>
      <aside aria-label="Recovery guidance">
        <h2>Only one active path</h2>
        <p>Resetting a password revokes existing sessions, so a stolen token cannot keep an old session alive.</p>
        <ol><li><span>01</span>Submit your registered email.</li><li><span>02</span>Open the emailed link.</li><li><span>03</span>Set a new password.</li></ol>
      </aside>
    </section>
    <StoreFooter />
  </main>
</template>

<style scoped>
.recovery-page { min-height: 100vh; color: var(--store-ink); background: var(--store-paper); }
.recovery-shell { display: grid; grid-template-columns: minmax(0, 1fr) minmax(280px, .62fr); gap: clamp(28px, 4vw, 72px); align-items: start; padding-top: clamp(62px, 8vw, 118px); padding-bottom: clamp(80px, 10vw, 150px); }
.recovery-panel { padding: clamp(28px, 4vw, 54px); border: 1px solid var(--store-line); background: #fffdfb; }
.recovery-panel > p, .recovery-links a, .recovery-panel label span { color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 10px; letter-spacing: .1em; text-transform: uppercase; }
.recovery-panel h1 { margin: 18px 0 0; font-family: 'Playfair Display', Georgia, serif; font-size: clamp(46px, 5.8vw, 88px); font-weight: 500; letter-spacing: -.045em; line-height: .92; }
.recovery-panel h1 em { font-style: italic; }
.recovery-copy { max-width: 520px; margin: 24px 0 34px; color: var(--store-muted); font-size: 14px; line-height: 1.75; }
.recovery-panel form { display: grid; gap: 22px; }
.recovery-panel label { display: grid; gap: 9px; }
.recovery-panel label span { color: var(--store-ink); }
.recovery-panel input { min-height: 52px; width: 100%; box-sizing: border-box; padding: 0 14px; border: 1px solid var(--store-line); outline: 0; color: inherit; background: var(--store-paper); font-size: 14px; }
.primary-action { min-height: 53px; display: inline-flex; align-items: center; justify-content: center; gap: 10px; border: 1px solid var(--store-ink); color: #fff; background: var(--store-ink); cursor: pointer; font-family: 'DM Mono', monospace; font-size: 11px; letter-spacing: .08em; text-transform: uppercase; }
.primary-action:hover:not(:disabled) { border-color: var(--store-wine); background: var(--store-wine); }
.primary-action:disabled { opacity: .68; cursor: wait; }
.status { display: flex; align-items: flex-start; gap: 10px; margin-bottom: 24px; padding: 15px; font-size: 13px; line-height: 1.6; }
.status .iconify { flex: 0 0 auto; width: 18px; height: 18px; margin-top: 1px; }
.status.success { color: #49654d; background: #edf2e9; }
.status.error { color: var(--store-wine-dark); background: #f7e9e7; }
.recovery-links { display: flex; justify-content: space-between; gap: 14px; margin-top: 36px; padding-top: 22px; border-top: 1px solid var(--store-line); }
.recovery-links a { display: inline-flex; align-items: center; gap: 7px; color: var(--store-muted); text-decoration: none; }
.recovery-links a:hover { color: var(--store-wine); }
.recovery-links .iconify { width: 14px; height: 14px; }
.recovery-shell aside { padding: clamp(28px, 4vw, 48px); color: #fff; background: var(--store-ink); }
.recovery-shell aside h2 { margin: 0; font-family: 'Playfair Display', Georgia, serif; font-size: clamp(30px, 3.6vw, 44px); font-weight: 500; }
.recovery-shell aside > p { margin: 17px 0 30px; color: rgba(255,255,255,.72); font-size: 13px; line-height: 1.7; }
.recovery-shell ol { display: grid; gap: 18px; margin: 0; padding: 0; list-style: none; }
.recovery-shell li { display: grid; grid-template-columns: 34px minmax(0, 1fr); gap: 12px; padding-bottom: 17px; border-bottom: 1px solid rgba(255,255,255,.15); color: rgba(255,255,255,.78); font-size: 12px; line-height: 1.6; }
.recovery-shell li span { color: var(--store-blush); font-family: 'DM Mono', monospace; font-size: 9px; }
.ring { width: 14px; height: 14px; border: 2px solid rgba(255,255,255,.3); border-top-color: #fff; border-radius: 50%; animation: recovery-spin .75s linear infinite; }
@keyframes recovery-spin { to { transform: rotate(360deg); } }
.recovery-panel :deep(input:focus-visible), .recovery-panel :deep(a:focus-visible), .primary-action:focus-visible { outline: 2px solid var(--store-wine); outline-offset: 2px; }
@media (max-width: 860px) { .recovery-shell { grid-template-columns: 1fr; } }
@media (max-width: 520px) { .recovery-links { flex-wrap: wrap; } }
@media (prefers-reduced-motion: reduce) { .ring { animation: none; } }
</style>
