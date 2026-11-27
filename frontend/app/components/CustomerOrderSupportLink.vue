<script setup lang="ts">
defineProps<{ orderNo: string }>()
</script>

<template>
  <NuxtLink
    class="customer-order-support-link"
    :to="{ path: '/account/support-tickets', query: { create: '1', order_no: orderNo } }"
  >
    <slot />
  </NuxtLink>
</template>

<style scoped>
.customer-order-support-link {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 8px;
  min-height: 44px;
  margin-top: 4px;
  padding: 6px 10px;
  border: 1px solid var(--store-wine);
  color: var(--store-wine);
  background: rgba(154, 64, 85, .06);
  text-align: center;
  font-family: 'DM Mono', monospace;
  font-size: 10px;
  text-decoration: none;
  text-transform: uppercase;
}

.customer-order-support-link:hover {
  color: #fff;
  background: var(--store-wine);
}
</style>
