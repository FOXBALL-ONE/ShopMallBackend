<script setup lang="ts">
useHead(() => ({
  title: 'Redirecting to secure payment',
  meta: [{ name: 'robots', content: 'noindex' }]
}))
</script>

<template>
  <main class="redirect-page" aria-live="polite">
    <NuxtLink class="redirect-brand" to="/account">ATELIER<i>°</i></NuxtLink>
    <div class="redirect-status">
      <span class="redirect-icon"><UIcon name="i-lucide-loader-circle" /></span>
      <p>Secure payment</p>
      <h1>Opening your provider</h1>
    </div>
    <span class="redirect-secure"><UIcon name="i-lucide-shield-check" /> Encrypted checkout</span>
  </main>
</template>

<style scoped>
.redirect-page { min-height: 100vh; display: grid; grid-template-rows: auto 1fr auto; place-items: center; box-sizing: border-box; padding: 34px; color: #241d21; background: #fbf7f5; }
.redirect-brand { color: #241d21; font-size: 22px; font-weight: 700; text-decoration: none; }
.redirect-brand i { color: #6b1721; font-family: Georgia, serif; font-style: normal; }
.redirect-status { display: flex; align-items: center; flex-direction: column; text-align: center; }
.redirect-icon { width: 50px; height: 50px; display: grid; place-items: center; margin-bottom: 22px; color: #fff; background: #2d5d50; }
.redirect-icon .iconify { width: 23px; height: 23px; animation: spin .8s linear infinite; }
.redirect-status p { margin: 0 0 9px; color: #6b1721; font-size: 11px; letter-spacing: .14em; text-transform: uppercase; }
.redirect-status h1 { margin: 0; font-family: 'Playfair Display', Georgia, serif; font-size: 38px; font-weight: 500; }
.redirect-secure { display: inline-flex; align-items: center; gap: 7px; color: #6d6459; font-size: 11px; letter-spacing: .1em; text-transform: uppercase; }
.redirect-secure .iconify { width: 14px; height: 14px; color: #2d5d50; }
@keyframes spin { to { transform: rotate(360deg); } }
button:focus-visible, a:focus-visible { outline: 2px solid #6b1721; outline-offset: 2px; }
</style>
