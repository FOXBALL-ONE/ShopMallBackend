<script setup lang="ts">
const props = defineProps<{ section: string; to: string; linkLabel: string }>()
const { t } = useStorefrontI18n()
const title = computed(() => t(`storeAvailability.${props.section}.title`))
const description = computed(() => t(`storeAvailability.${props.section}.description`))
useHead(() => ({ title: title.value, meta: [{ name: 'description', content: description.value }] }))
</script>

<template>
  <div class="store-page">
    <StoreHeader />
    <main class="store-container availability">
      <h1>{{ title }}</h1>
      <p>{{ description }}</p>
      <NuxtLink class="store-button" :to="to">{{ t(linkLabel) }}</NuxtLink>
    </main>
    <StoreFooter />
  </div>
</template>

<style scoped>
.availability { padding-block: clamp(56px, 9vw, 128px); }
.availability h1 { margin: 0; font: 500 clamp(36px, 5vw, 64px)/1.12 var(--store-serif, Georgia, serif); }
.availability p { margin: 20px 0 28px; color: var(--store-muted); }
</style>
