<script setup lang="ts">
definePageMeta({ middleware: ['customer-auth'] })
const route = useRoute()
const orderPath = computed(() => typeof route.query.order_no === 'string' && route.query.order_no.trim()
  ? `/orders/${encodeURIComponent(route.query.order_no.trim())}`
  : '/account/orders')
</script>

<template>
  <StorefrontAvailability section="returns" :to="orderPath" link-label="accountShell.nav.orders.label" />
</template>
