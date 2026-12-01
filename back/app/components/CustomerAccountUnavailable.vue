<script setup lang="ts">
defineProps<{
  eyebrow: string
  title: string
  status: string
  detail: string
}>()
</script>

<template>
  <CustomerAccountShell :eyebrow="eyebrow" :title="title">
    <section class="availability-panel" aria-labelledby="account-availability-heading">
      <h2 id="account-availability-heading">{{ status }}</h2>
      <p>{{ detail }}</p>
      <div class="availability-actions"><slot /></div>
    </section>
  </CustomerAccountShell>
</template>

<style scoped>
.availability-panel { padding: clamp(20px, 4vw, 32px); border: 1px solid var(--store-line); background: rgba(255, 255, 255, .72); }
.availability-panel h2 { margin: 0; font-family: 'Playfair Display', Georgia, serif; font-size: 28px; font-weight: 500; }
.availability-panel p { max-width: 56ch; margin: 12px 0 0; color: var(--store-muted); line-height: 1.65; }
.availability-actions { display: flex; flex-wrap: wrap; gap: 12px; margin-top: 22px; }
.availability-actions :deep(.secondary-action) { color: var(--store-ink); background: transparent; }
.availability-actions :deep(.secondary-action:hover) { color: white; background: var(--store-ink); }
.availability-actions :deep(a:focus-visible) { outline: 2px solid var(--store-wine); outline-offset: 3px; }
</style>
