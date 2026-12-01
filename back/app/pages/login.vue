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
const session = useCustomerSession()
const { t } = useStorefrontI18n()
useHead(() => ({ title: t('auth.seo.loginTitle') }))

const loginForm = reactive({ identifier: '', password: '' })
const showPassword = ref(false)
const isSubmitting = ref(false)
const formError = ref('')

const isAuthenticated = computed(() => session.isAuthenticated.value)

const redirectTarget = computed(() => {
  const redirect = Array.isArray(route.query.redirect) ? route.query.redirect[0] : route.query.redirect
  return typeof redirect === 'string' && redirect.startsWith('/') && !redirect.startsWith('//')
    ? redirect
    : '/account'
})

function requestMessage(error: unknown, fallback: string) {
  const value = error as RequestError | null | undefined
  return value?.data?.message ?? value?.response?._data?.message ?? value?.statusMessage ?? value?.message ?? fallback
}

async function submitLogin() {
  formError.value = ''
  const identifier = loginForm.identifier.trim()
  if (!identifier || !loginForm.password) {
    formError.value = t('auth.login.required')
    return
  }

  isSubmitting.value = true
  try {
    const response = await authApi.login(identifier, loginForm.password)
    loginForm.password = ''
    const displayName = response.user_info.first_name.trim() || response.user_info.username
    toast.add({
      title: t('auth.login.welcome', { name: displayName }),
      description: t('auth.login.ready'),
      color: 'success'
    })
    await router.replace(redirectTarget.value)
  } catch (error: unknown) {
    formError.value = requestMessage(error, t('auth.login.failed'))
    toast.add({ title: t('auth.login.failed'), description: formError.value, color: 'error' })
  } finally {
    isSubmitting.value = false
  }
}
</script>

<template>
  <main class="auth-page" :aria-busy="isSubmitting">
    <StoreHeader />
    <section class="auth-shell store-container">
      <aside class="editorial-panel" :aria-label="t('auth.navigation.signInLabel')">
        <p class="editorial-index">{{ t('auth.login.eyebrow') }}</p>
        <h1>{{ t('auth.story.loginTitleStart') }}<br><em>{{ t('auth.story.loginTitleEmphasis') }}</em></h1>
        <p class="editorial-copy">{{ t('auth.story.loginCopy') }}</p>
        <div class="editorial-marks" aria-hidden="true">
          <span>{{ t('auth.story.editTitle') }}</span>
          <span>{{ t('auth.navigation.secureAccount') }}</span>
        </div>
      </aside>

      <section class="form-panel" aria-labelledby="login-heading">
        <p class="form-index">{{ t('auth.mode.signIn') }}</p>
        <h2 id="login-heading">{{ t('auth.login.titleStart') }} {{ t('auth.login.titleEmphasis') }}</h2>
        <p class="form-copy">{{ t('auth.login.intro') }}</p>

        <div v-if="isAuthenticated" class="status-note" role="status">
          <UIcon name="i-lucide-circle-check-big" />
          <span>{{ t('auth.login.alreadySignedIn') }}</span>
        </div>

        <div v-if="formError" class="status-note status-error" role="alert">
          <UIcon name="i-lucide-circle-alert" />
          <span>{{ formError }}</span>
        </div>

        <form class="auth-form" novalidate @submit.prevent="submitLogin">
          <label for="login-identifier">
            <span>{{ t('auth.login.identifier') }}</span>
            <div class="input-shell">
              <UIcon name="i-lucide-user-round" />
              <input
                id="login-identifier"
                v-model="loginForm.identifier"
                type="text"
                name="identifier"
                autocomplete="username"
                placeholder="you@example.com"
                :disabled="isSubmitting"
                required
              >
            </div>
          </label>

          <label for="login-password">
            <span class="label-row">{{ t('auth.login.password') }} <NuxtLink to="/forgot-password">{{ t('auth.login.forgotPassword') }}</NuxtLink></span>
            <div class="input-shell">
              <UIcon name="i-lucide-lock-keyhole" />
              <input
                id="login-password"
                v-model="loginForm.password"
                :type="showPassword ? 'text' : 'password'"
                name="password"
                autocomplete="current-password"
                placeholder="••••••••"
                :disabled="isSubmitting"
                required
              >
              <button type="button" class="ghost-action" :aria-pressed="showPassword" @click="showPassword = !showPassword">
                <UIcon :name="showPassword ? 'i-lucide-eye-off' : 'i-lucide-eye'" />
                <span>{{ t(showPassword ? 'auth.password.hide' : 'auth.password.show') }}</span>
              </button>
            </div>
          </label>

          <button class="primary-action" type="submit" :disabled="isSubmitting">
            <span v-if="isSubmitting" class="loading-ring" aria-hidden="true" />
            {{ t(isSubmitting ? 'auth.login.submitting' : 'auth.login.submit') }}
            <UIcon v-if="!isSubmitting" name="i-lucide-arrow-up-right" />
          </button>
        </form>

        <p class="form-switch">{{ t('auth.login.newMember') }} <NuxtLink to="/register">{{ t('auth.login.createAccount') }}</NuxtLink></p>
      </section>
    </section>
    <StoreFooter />
  </main>
</template>

<style scoped>
.auth-page { min-height: 100vh; color: var(--store-ink); background: var(--store-paper); }
.auth-shell { display: grid; grid-template-columns: minmax(0, .78fr) minmax(0, 1fr); gap: clamp(38px, 5vw, 96px); align-items: start; padding-top: clamp(52px, 7vw, 110px); padding-bottom: clamp(72px, 9vw, 140px); }
.editorial-panel { position: sticky; top: 28px; padding: clamp(30px, 4vw, 52px); overflow: hidden; color: #fff; background: linear-gradient(128deg, rgba(117, 48, 67, .94), rgba(36, 29, 33, .96)); }
.editorial-index, .form-index { margin: 0; color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 10px; letter-spacing: .14em; text-transform: uppercase; }
.editorial-index { color: var(--store-blush); }
.editorial-panel h1 { margin: 22px 0 0; font-family: 'Playfair Display', Georgia, serif; font-size: clamp(44px, 5.2vw, 78px); font-weight: 500; letter-spacing: -.045em; line-height: .92; }
.editorial-panel h1 em { font-style: italic; }
.editorial-copy { max-width: 430px; margin: 24px 0 0; color: rgba(255, 255, 255, .74); font-size: 14px; line-height: 1.75; }
.editorial-marks { display: flex; flex-wrap: wrap; gap: 10px; margin-top: 44px; }
.editorial-marks span { padding: 8px 12px; border: 1px solid rgba(255, 255, 255, .22); color: rgba(255, 255, 255, .72); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .08em; text-transform: uppercase; }
.form-panel { min-height: 570px; padding: clamp(28px, 4vw, 52px); border: 1px solid var(--store-line); background: #fffdfb; }
.form-panel h2 { margin: 22px 0 0; font-family: 'Playfair Display', Georgia, serif; font-size: clamp(36px, 4.4vw, 60px); font-weight: 500; letter-spacing: -.04em; line-height: .96; }
.form-copy { max-width: 500px; margin: 16px 0 34px; color: var(--store-muted); font-size: 13px; line-height: 1.7; }
.auth-form { display: grid; gap: 24px; }
.auth-form label { display: grid; gap: 9px; }
.auth-form label > span, .input-shell button span { color: var(--store-ink); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .09em; text-transform: uppercase; }
.label-row { display: flex; justify-content: space-between; gap: 12px; }
.label-row a { color: var(--store-wine); font-size: 9px; text-decoration: none; }
.label-row a:hover { text-decoration: underline; text-underline-offset: 3px; }
.input-shell { position: relative; display: flex; align-items: center; min-height: 54px; border: 1px solid var(--store-line); background: var(--store-paper); }
.input-shell > .iconify { position: absolute; left: 15px; width: 16px; height: 16px; color: var(--store-wine); }
.input-shell input { min-width: 0; width: 100%; height: 52px; padding: 0 14px 0 42px; border: 0; outline: 0; color: inherit; background: transparent; font-family: 'DM Sans', Arial, sans-serif; font-size: 14px; }
.input-shell button { position: absolute; right: 7px; height: 38px; display: inline-flex; align-items: center; gap: 7px; padding: 0 10px; border: 1px solid transparent; color: var(--store-muted); background: transparent; cursor: pointer; }
.input-shell button:hover { color: var(--store-wine); border-color: var(--store-line); background: #fff; }
.input-shell button .iconify { width: 14px; height: 14px; }
.status-note { display: flex; align-items: flex-start; gap: 9px; margin-bottom: 24px; padding: 13px 14px; color: var(--store-wine-dark); background: #f7e9e7; font-size: 12px; line-height: 1.55; }
.status-note:not(.status-error) { color: #49654d; background: #edf2e9; }
.status-note .iconify { flex: 0 0 auto; width: 17px; height: 17px; margin-top: 1px; }
.primary-action { min-height: 55px; display: inline-flex; align-items: center; justify-content: center; gap: 10px; border: 1px solid var(--store-ink); color: #fff; background: var(--store-ink); cursor: pointer; font-family: 'DM Mono', monospace; font-size: 11px; letter-spacing: .09em; text-transform: uppercase; transition: background .2s ease, border-color .2s ease; }
.primary-action:hover:not(:disabled) { border-color: var(--store-wine); background: var(--store-wine); }
.primary-action:disabled { cursor: wait; opacity: .68; }
.primary-action .iconify { width: 14px; height: 14px; }
.form-switch { margin: 32px 0 0; color: var(--store-muted); font-size: 13px; }
.form-switch a { color: var(--store-wine); font-weight: 600; text-underline-offset: 3px; }
.loading-ring { width: 15px; height: 15px; border: 2px solid rgba(255, 255, 255, .3); border-top-color: #fff; border-radius: 50%; animation: auth-spin .75s linear infinite; }
@keyframes auth-spin { to { transform: rotate(360deg); } }
.auth-form :deep(input:focus-visible), .form-panel :deep(a:focus-visible), .form-panel :deep(button:focus-visible), .primary-action:focus-visible { outline: 2px solid var(--store-wine); outline-offset: 2px; }
@media (max-width: 880px) { .auth-shell { grid-template-columns: 1fr; } .editorial-panel { position: static; } }
@media (max-width: 520px) { .form-panel { padding: 24px 18px; } .input-shell button span { display: none; } }
@media (prefers-reduced-motion: reduce) { .loading-ring { animation: none; } }
</style>
