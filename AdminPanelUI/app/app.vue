<script setup lang="ts">
import { NConfigProvider, dateZhCN, zhCN } from 'naive-ui'
</script>

<template>
  <NConfigProvider abstract :locale="zhCN" :date-locale="dateZhCN">
    <NuxtLayout>
      <NuxtPage />
    </NuxtLayout>
  </NConfigProvider>
</template>
