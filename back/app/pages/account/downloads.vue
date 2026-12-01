<script setup lang="ts">
definePageMeta({ middleware: ['customer-auth'] })
useHead({ title: 'Digital downloads · Atelier' })
</script>

<template>
  <CustomerAccountUnavailable
    eyebrow="Private library"
    title="Digital downloads"
    status="Digital downloads are not available yet"
    detail="For care guides or other materials related to a purchase, find your order or contact customer support."
  >
    <NuxtLink class="store-button" to="/account/orders">View orders</NuxtLink>
    <NuxtLink class="store-button secondary-action" to="/account/support-tickets">Contact support</NuxtLink>
  </CustomerAccountUnavailable>
</template>
