<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { customerRequestMessage, useCustomerAccountApi } from '~/composables/useCustomerAccountApi'
import { useCustomerSession } from '~/composables/useCustomerSession'

definePageMeta({ middleware: ['customer-auth'] })

const accountApi = useCustomerAccountApi()
const session = useCustomerSession()

useHead(() => ({
  title: 'Digital downloads · Atelier',
  meta: [{ name: 'description', content: 'Care guides and digital assets from eligible purchases.' }]
}))

const downloads = ref<Download[]>([])
const isLoading = ref(true)
const requestError = ref('')
const actionMessage = ref('')
const preparingId = ref<string | null>(null)

type Download = {
  id: string
  title: string
  description: string | null
  format: string
  file_size: string | null
  expires_at: string | null
  download_url: string | null
  remaining_downloads: number | null
}

const availableCount = computed(() => downloads.value.filter(item => item.download_url || item.remaining_downloads === null || item.remaining_downloads > 0).length)

async function loadDownloads() {
  isLoading.value = true
  requestError.value = ''
  const userId = await session.requireSignIn('/account/downloads')
  if (!userId) return
  try {
    const result = await accountApi.request<{ downloads: Download[] }>('/users/me/digital-downloads')
    downloads.value = Array.isArray(result.downloads) ? result.downloads : []
  } catch (error: unknown) {
    requestError.value = customerRequestMessage(error, 'Downloads could not be loaded.')
  } finally {
    isLoading.value = false
  }
}

async function startDownload(item: Download) {
  if (preparingId.value) return
  preparingId.value = item.id
  actionMessage.value = ''
  try {
    const result = item.download_url
      ? { url: item.download_url }
      : await accountApi.post<{ url: string }>(`/users/me/digital-downloads/${encodeURIComponent(item.id)}/link`)
    if (!result.url) throw new Error('No secure download link was returned.')
    actionMessage.value = `Preparing ${item.title}.`
  } catch (error: unknown) {
    actionMessage.value = customerRequestMessage(error, 'Download link could not be prepared.')
  } finally {
    preparingId.value = null
  }
}

onMounted(() => { void loadDownloads() })
</script>

<template>
  <CustomerAccountShell
    eyebrow="Private library"
    title="Digital downloads"
    intro="Care guides and studio assets tied to eligible purchases."
  >
    <section class="download-page" :aria-busy="isLoading">
      <div class="page-heading"><span>Library index</span><h2>Kept files</h2><p aria-live="polite">{{ availableCount }} available</p></div>
      <div v-if="isLoading" class="grid" aria-live="polite"><div v-for="index in 3" :key="index" class="skeleton" /></div>
      <div v-else aria-live="polite">
        <div v-if="requestError" class="notice error" role="alert"><UIcon name="i-lucide-triangle-alert" /><span>{{ requestError }}</span><button type="button" @click="loadDownloads">Retry</button></div>
        <div v-else-if="!downloads.length" class="empty"><span>No. 01</span><h3>No digital files yet</h3><p>Eligible orders add care guides and digital pieces here.</p></div>
        <div v-else class="grid">
          <article v-for="item in downloads" :key="item.id" class="file-card">
            <span class="format">{{ item.format || 'File' }}</span>
            <h3>{{ item.title }}</h3>
            <p>{{ item.description || 'Prepared by the atelier.' }}</p>
            <small>{{ item.file_size || 'Size on request' }} · {{ item.remaining_downloads === null ? 'Downloads available' : `${item.remaining_downloads} remaining` }}</small>
            <button class="solid" type="button" :disabled="Boolean(preparingId)" @click="startDownload(item)">{{ preparingId === item.id ? 'Preparing…' : 'Get download link' }}</button>
          </article>
        </div>
        <div v-if="actionMessage" class="notice" role="status">{{ actionMessage }}</div>
      </div>
    </section>
  </CustomerAccountShell>
</template>

<style scoped>
.download-page { display: grid; gap: 22px; }
.page-heading { display: grid; gap: 8px; }
.page-heading span { color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .18em; text-transform: uppercase; }
.page-heading h2 { margin: 0; font-family: 'Playfair Display', Georgia, serif; font-size: 34px; font-weight: 500; letter-spacing: -.03em; }
.page-heading p { margin: 0; color: var(--store-plum); font-size: 11px; }
.grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(260px, 1fr)); gap: 20px; }
.file-card { display: grid; align-content: start; gap: 9px; padding: 22px; border: 1px solid var(--store-line); background: rgba(255,255,255,.72); }
.format { width: fit-content; padding: 5px 8px; color: var(--store-wine); border: 1px solid rgba(154,64,85,.4); background: rgba(154,64,85,.08); font-family: 'DM Mono', monospace; font-size: 8px; letter-spacing: .13em; text-transform: uppercase; }
.file-card h3 { margin: 8px 0 0; font-family: 'Playfair Display', Georgia, serif; font-size: 25px; font-weight: 500; }
.file-card p { margin: 0; color: var(--store-muted); font-size: 12px; line-height: 1.7; }
.file-card small { color: var(--store-plum); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .07em; text-transform: uppercase; }
.solid { margin-top: 10px; min-height: 44px; padding: 0 16px; border: 1px solid var(--store-ink); color: #fff; background: var(--store-ink); cursor: pointer; font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .1em; text-transform: uppercase; }
.solid:disabled { opacity: .55; cursor: wait; }
.notice { display: flex; align-items: center; gap: 9px; padding: 12px 15px; border: 1px solid var(--store-line); background: rgba(255,255,255,.78); font-size: 12px; }
.notice.error { border-color: rgba(154,64,85,.5); color: var(--store-wine); }
.notice button { margin-left: auto; border: 1px solid currentColor; background: transparent; padding: 6px 10px; }
.empty { max-width: 520px; }
.empty span { color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .18em; }
.empty h3 { margin: 8px 0 0; font-family: 'Playfair Display', Georgia, serif; font-size: 28px; font-weight: 500; }
.empty p { margin: 9px 0 0; color: var(--store-muted); font-size: 12px; }
.skeleton { min-height: 210px; background: linear-gradient(90deg, var(--store-linen), rgba(255,255,255,.8), var(--store-linen)); animation: shimmer 1.3s ease infinite; }
.download-page :deep(a:focus-visible), .download-page :deep(button:focus-visible) { outline: 2px solid var(--store-wine); outline-offset: 3px; }
@media (max-width: 760px) { .grid { grid-template-columns: 1fr; } }
@media (prefers-reduced-motion: reduce) { .skeleton { animation: none; } }
@keyframes shimmer { 50% { opacity: .7; } }
</style>
