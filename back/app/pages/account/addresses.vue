<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import type { CustomerAddress, CustomerAddressInput } from '~/types/customer-account'
import { customerRequestMessage, useCustomerAccountApi } from '~/composables/useCustomerAccountApi'
import { formatAddressLine } from '~/utils/customer-display'
import { getIsoCountryOptions, isIsoCountryCode } from '~/utils/iso-countries'
import { useCustomerSession } from '~/composables/useCustomerSession'

definePageMeta({ middleware: ['customer-auth'] })

const api = useCustomerAccountApi()
const session = useCustomerSession()

useHead(() => ({
  title: 'Delivery addresses · Atelier',
  meta: [{ name: 'description', content: 'Manage delivery addresses with verified international formats.' }]
}))

const addresses = ref<CustomerAddress[]>([])
const isLoading = ref(true)
const isSaving = ref(false)
const deletingAddressId = ref<string | null>(null)
const requestError = ref('')
const addressError = ref('')
const editorOpen = ref(false)
const editingAddressId = ref<string | null>(null)

const form = reactive({
  label: '', name: '', phone: '', company: '', countryCode: 'US', stateOrProvince: '',
  city: '', district: '', postalCode: '', addressLine1: '', addressLine2: '', isDefault: false, deliveryInstructions: ''
})

const countryOptions = computed(() => getIsoCountryOptions('en-US'))
const filteredCountryOptions = computed(() => {
  const query = form.countryCode.trim()
  return query ? countryOptions.value.filter(country => country.code.startsWith(query) || country.name.toLowerCase().includes(query.toLowerCase())) : countryOptions.value
})

function resetForm() {
  Object.assign(form, {
    label: '', name: '', phone: '', company: '', countryCode: 'US', stateOrProvince: '', city: '',
    district: '', postalCode: '', addressLine1: '', addressLine2: '', isDefault: addresses.value.length === 0, deliveryInstructions: ''
  })
}

function openNew() {
  editingAddressId.value = null
  resetForm()
  addressError.value = ''
  editorOpen.value = true
}

function openEdit(address: CustomerAddress) {
  editingAddressId.value = address.id
  Object.assign(form, {
    label: address.label || '', name: address.name, phone: address.phone, company: address.company || '',
    countryCode: address.country_code, stateOrProvince: address.state_or_province || '', city: address.city,
    district: address.district || '', postalCode: address.postal_code || '', addressLine1: address.address_line1,
    addressLine2: address.address_line2 || '', isDefault: address.is_default, deliveryInstructions: address.delivery_instructions || ''
  })
  addressError.value = ''
  editorOpen.value = true
}

function closeEditor() {
  if (isSaving.value) return
  editorOpen.value = false
  editingAddressId.value = null
  resetForm()
}

function buildInput(): CustomerAddressInput {
  const text = (value: string) => value.trim() || undefined
  return {
    label: text(form.label), name: form.name.trim(), phone: form.phone.trim(), company: text(form.company),
    country_code: form.countryCode.trim().toUpperCase(), state_or_province: text(form.stateOrProvince),
    city: form.city.trim(), district: text(form.district), postal_code: text(form.postalCode),
    address_line1: form.addressLine1.trim(), address_line2: text(form.addressLine2),
    is_default: form.isDefault, delivery_instructions: text(form.deliveryInstructions)
  }
}

function validate() {
  if (!form.name.trim()) return 'Recipient name is required.'
  if (!/^\+[1-9]\d{7,14}$/.test(form.phone.trim())) return 'Phone must use E.164 format, for example +12025550123.'
  if (!isIsoCountryCode(form.countryCode.trim())) return 'Country code must be two uppercase ISO letters, for example US or GB.'
  if (!form.city.trim()) return 'City is required.'
  if (!form.addressLine1.trim()) return 'Address line 1 is required.'
  return ''
}

async function loadAddresses() {
  isLoading.value = true
  requestError.value = ''
  const userId = await session.requireSignIn('/account/addresses')
  if (!userId) return
  try {
    const result = await api.getAddresses()
    addresses.value = result.list || []
  } catch (error: unknown) {
    requestError.value = customerRequestMessage(error, 'Delivery addresses could not be loaded.')
  } finally {
    isLoading.value = false
  }
}

async function saveAddress() {
  addressError.value = validate()
  if (addressError.value || isSaving.value) return
  isSaving.value = true
  try {
    const input = buildInput()
    if (editingAddressId.value) await api.updateAddress(editingAddressId.value, input)
    else await api.createAddress(input)
    editorOpen.value = false
    editingAddressId.value = null
    resetForm()
    await loadAddresses()
  } catch (error: unknown) {
    addressError.value = customerRequestMessage(error, 'Address could not be saved.')
  } finally {
    isSaving.value = false
  }
}

async function removeAddress(id: string) {
  if (deletingAddressId.value) return
  deletingAddressId.value = id
  addressError.value = ''
  try {
    await api.deleteAddress(id)
    await loadAddresses()
  } catch (error: unknown) {
    addressError.value = customerRequestMessage(error, 'Address could not be removed.')
  } finally {
    deletingAddressId.value = null
  }
}

onMounted(() => { void loadAddresses() })
</script>

<template>
  <CustomerAccountShell
    eyebrow="Global delivery"
    title="Address book"
    intro="Precise addresses, customs-ready details and one deliberate default."
  >
    <section class="address-page" :aria-busy="isLoading">
      <div class="page-heading"><span>Delivery index</span><h2>Where we send</h2></div>
      <div v-if="isLoading" class="address-grid" aria-live="polite"><div v-for="index in 3" :key="index" class="skeleton" /></div>
      <div v-else aria-live="polite">
        <div v-if="requestError" class="notice error" role="alert"><UIcon name="i-lucide-triangle-alert" /><span>{{ requestError }}</span><button type="button" @click="loadAddresses">Retry</button></div>
        <div v-else-if="!addresses.length" class="empty">
          <span>No. 01</span><h3>No delivery address yet</h3><p>Add an international address with a two-letter ISO country code and E.164 phone number.</p>
          <button class="solid" type="button" @click="openNew">Add address</button>
        </div>
        <div v-else class="address-grid">
          <article v-for="address in addresses" :key="address.id" class="address-card" :class="{ primary: address.is_default }">
            <div class="card-top"><span>{{ address.label || 'Address' }}</span><span v-if="address.is_default">Default</span></div>
            <h3>{{ address.name }}</h3>
            <p>{{ address.phone }} · {{ address.country_code }}</p>
            <p class="address-line">{{ formatAddressLine(address) }}</p>
            <div class="card-actions"><button class="text" type="button" @click="openEdit(address)">Edit</button><button class="text danger" type="button" :disabled="deletingAddressId === address.id" @click="removeAddress(address.id)">{{ deletingAddressId === address.id ? 'Removing…' : 'Remove' }}</button></div>
          </article>
        </div>
        <div v-if="addressError" class="notice error" role="alert">{{ addressError }}</div>
        <div v-if="editorOpen" class="address-editor">
          <header><h3>{{ editingAddressId ? 'Edit address' : 'New address' }}</h3><button class="quiet" type="button" @click="closeEditor">Close</button></header>
          <form class="form-grid" @submit.prevent="saveAddress">
            <label><span>Address label</span><input v-model="form.label" maxlength="40"></label>
            <label><span>Recipient name</span><input v-model="form.name" maxlength="60" required></label>
            <label><span>Phone E.164</span><input v-model="form.phone" inputmode="tel" placeholder="+12025550123"></label>
            <label><span>Company</span><input v-model="form.company" maxlength="80"></label>
            <label><span>Country code</span><input v-model="form.countryCode" maxlength="20" list="country-list" required><datalist id="country-list"><option v-for="country in filteredCountryOptions" :key="country.code" :value="country.code">{{ country.name }}</option></datalist></label>
            <label><span>State / province</span><input v-model="form.stateOrProvince" maxlength="60"></label>
            <label><span>City</span><input v-model="form.city" maxlength="60" required></label>
            <label><span>District</span><input v-model="form.district" maxlength="60"></label>
            <label><span>Postal code</span><input v-model="form.postalCode" maxlength="18"></label>
            <label><span>Address line 1</span><input v-model="form.addressLine1" maxlength="120" required></label>
            <label><span>Address line 2</span><input v-model="form.addressLine2" maxlength="120"></label>
            <label><span>Delivery instructions</span><textarea v-model="form.deliveryInstructions" maxlength="240" rows="3" /></label>
            <label class="default-row"><input v-model="form.isDefault" type="checkbox"><span>Set as default delivery address</span></label>
            <div class="form-actions"><button class="solid" type="submit" :disabled="isSaving">{{ isSaving ? 'Saving…' : 'Save address' }}</button><button class="quiet" type="button" @click="closeEditor">Cancel</button></div>
          </form>
        </div>
        <button v-else class="solid add" type="button" @click="openNew">Add delivery address</button>
      </div>
    </section>
  </CustomerAccountShell>
</template>

<style scoped>
.address-page { display: grid; gap: 24px; }
.page-heading { display: grid; gap: 8px; }
.page-heading span { color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .18em; text-transform: uppercase; }
.page-heading h2 { margin: 0; font-family: 'Playfair Display', Georgia, serif; font-size: 34px; font-weight: 500; letter-spacing: -.03em; }
.address-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(250px, 1fr)); gap: 20px; }
.address-card { min-height: 218px; display: flex; flex-direction: column; padding: 20px; border: 1px solid var(--store-line); background: rgba(255,255,255,.72); }
.address-card.primary { border-color: rgba(154,64,85,.7); background: var(--store-linen); }
.card-top { display: flex; justify-content: space-between; color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 8px; letter-spacing: .13em; text-transform: uppercase; }
.address-card h3 { margin: 17px 0 6px; font-family: 'Playfair Display', Georgia, serif; font-size: 25px; font-weight: 500; }
.address-card p { margin: 0; color: var(--store-muted); font-size: 11px; line-height: 1.65; }
.address-line { max-width: 340px; margin-top: 12px; color: var(--store-ink); }
.card-actions { display: flex; gap: 16px; margin-top: auto; padding-top: 18px; }
.text { border: 0; padding: 0; color: var(--store-wine); background: none; cursor: pointer; font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .1em; text-transform: uppercase; }
.text.danger:hover { color: #a33e4a; }
.text:disabled { opacity: .55; cursor: wait; }
.solid { min-height: 44px; display: inline-flex; align-items: center; justify-content: center; padding: 0 18px; border: 1px solid var(--store-ink); color: #fff; background: var(--store-ink); cursor: pointer; font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .1em; text-transform: uppercase; }
.solid:disabled { opacity: .55; cursor: wait; }
.solid.add { margin-top: 4px; width: fit-content; }
.quiet { min-height: 42px; border: 0; padding: 0 10px; color: var(--store-muted); background: none; cursor: pointer; font-family: 'DM Mono', monospace; font-size: 9px; text-transform: uppercase; }
.address-editor { margin-top: 6px; padding: 24px; border: 1px solid rgba(154,64,85,.4); background: rgba(241,232,231,.46); }
.address-editor header { display: flex; align-items: center; justify-content: space-between; margin-bottom: 18px; }
.address-editor h3 { margin: 0; font-family: 'Playfair Display', Georgia, serif; font-size: 28px; font-weight: 500; }
.form-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 16px; }
label { display: grid; gap: 7px; }
label span { color: var(--store-plum); font-family: 'DM Mono', monospace; font-size: 8px; letter-spacing: .12em; text-transform: uppercase; }
input, textarea { width: 100%; min-height: 42px; box-sizing: border-box; border: 1px solid var(--store-line); background: var(--store-paper); padding: 9px 12px; font-size: 13px; }
textarea { resize: vertical; }
.default-row { grid-column: 1 / -1; display: flex; align-items: center; gap: 10px; }
.default-row input { width: 18px; height: 18px; accent-color: var(--store-wine); }
.default-row span { color: var(--store-ink); font-size: 12px; text-transform: none; letter-spacing: normal; }
.form-actions { grid-column: 1 / -1; display: flex; align-items: center; gap: 12px; }
.notice { display: flex; align-items: center; gap: 9px; padding: 12px 15px; border: 1px solid var(--store-line); background: rgba(255,255,255,.78); font-size: 12px; }
.notice.error { border-color: rgba(154,64,85,.5); color: var(--store-wine); }
.notice button { margin-left: auto; border: 1px solid currentColor; background: transparent; padding: 6px 10px; }
.empty { max-width: 540px; }
.empty span { color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .18em; }
.empty h3 { margin: 8px 0 0; font-family: 'Playfair Display', Georgia, serif; font-size: 28px; font-weight: 500; }
.empty p { margin: 9px 0 18px; color: var(--store-muted); font-size: 12px; line-height: 1.7; }
.skeleton { min-height: 218px; background: linear-gradient(90deg, var(--store-linen), rgba(255,255,255,.8), var(--store-linen)); animation: shimmer 1.3s ease infinite; }
.address-page :deep(a:focus-visible), .address-page :deep(button:focus-visible), .address-page :deep(input:focus-visible), .address-page :deep(textarea:focus-visible) { outline: 2px solid var(--store-wine); outline-offset: 3px; }
@media (max-width: 760px) { .address-grid, .form-grid { grid-template-columns: 1fr; } .form-actions { align-items: stretch; flex-direction: column; } }
@media (prefers-reduced-motion: reduce) { .skeleton { animation: none; } }
@keyframes shimmer { 50% { opacity: .7; } }
</style>
