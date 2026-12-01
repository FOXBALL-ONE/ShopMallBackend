<script setup lang="ts">
definePageMeta({ middleware: ['customer-auth'] })
useHead({ title: 'Signed-in sessions · Atelier' })
</script>

<template>
  <CustomerAccountUnavailable
    eyebrow="Trusted devices"
    title="Signed-in sessions"
    status="Device management is not available yet"
    detail="You can sign out of this browser from the account menu. Changing your password ends all existing sessions."
  >
    <NuxtLink class="store-button" to="/account/security">Manage password</NuxtLink>
  </CustomerAccountUnavailable>
</template>
