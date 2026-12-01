<script setup lang="ts">
definePageMeta({ middleware: ['customer-auth'] })
useHead({ title: 'Payment methods · Atelier' })
</script>

<template>
  <CustomerAccountUnavailable
    eyebrow="Secure checkout"
    title="Payment methods"
    status="Saved payment methods are not available yet"
    detail="Choose a payment method when paying for an order."
  >
    <NuxtLink class="store-button" to="/account/orders">View orders</NuxtLink>
  </CustomerAccountUnavailable>
</template>
