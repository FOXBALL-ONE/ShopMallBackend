<script setup lang="ts">
definePageMeta({ middleware: ['customer-auth'] })
useHead({ title: 'Notification preferences · Atelier' })
</script>

<template>
  <CustomerAccountUnavailable
    eyebrow="Communication"
    title="Notification preferences"
    status="Notification controls are not available yet"
    detail="You can manage your marketing email consent in your profile."
  >
    <NuxtLink class="store-button" to="/account/profile">Manage profile</NuxtLink>
  </CustomerAccountUnavailable>
</template>
