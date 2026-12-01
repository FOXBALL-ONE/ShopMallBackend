<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import type { CustomerAddress, CustomerAddressInput, CustomerProfile, CustomerProfileUpdateInput } from '~/types/customer-account'
import { customerRequestMessage, useCustomerAccountApi } from '~/composables/useCustomerAccountApi'
import { customerInitials, formatAddressLine } from '~/utils/customer-display'
import { getIsoCountryOptions, isIsoCountryCode } from '~/utils/iso-countries'
import { isStorefrontLocale, STOREFRONT_LOCALE_OPTIONS, useStorefrontI18n } from '~/composables/useStorefrontI18n'

definePageMeta({ middleware: ['customer-auth'] })

const { currentLocale, formatDate, setStorefrontLocale, t } = useStorefrontI18n()
const api = useCustomerAccountApi()
const authApi = useCustomerAuthApi()
const session = useCustomerSession()
const toast = useToast()

const profile = ref<CustomerProfile | null>(null)
const addresses = ref<CustomerAddress[]>([])
const isLoading = ref(true)
const isSavingProfile = ref(false)
const isSavingAddress = ref(false)
const deletingAddressId = ref<string | null>(null)
const profileError = ref('')
const addressError = ref('')
const addressFormOpen = ref(false)
const editingAddressId = ref<string | null>(null)
const isSendingEmailCode = ref(false)
const isVerifyingEmail = ref(false)
const emailVerificationSent = ref(false)
const emailVerificationCode = ref('')
const emailVerificationError = ref('')
const emailCodeCooldown = ref(0)
const emailCodeInput = ref<HTMLInputElement | null>(null)
let emailCodeCooldownTimer: ReturnType<typeof setInterval> | null = null

const displayName = computed(() => {
  const fullName = [profile.value?.first_name, profile.value?.last_name].filter(Boolean).join(' ').trim()
  return fullName || profile.value?.username || 'Member'
})
const initials = computed(() => customerInitials(profile.value?.first_name, profile.value?.last_name, 'P'))
const editingLabel = computed(() => editingAddressId.value ? 'Edit address' : 'Add address')
const countryOptions = computed(() => getIsoCountryOptions(currentLocale.value))
const countryCodeModel = computed({
  get: () => addressForm.countryCode,
  set: (value: string) => {
    addressForm.countryCode = value.replace(/[^a-z]/gi, '').slice(0, 2).toUpperCase()
  }
})
const filteredCountryOptions = computed(() => {
  const query = countryCodeModel.value.trim()
  return query ? countryOptions.value.filter(country => country.code.startsWith(query)) : countryOptions.value
})
const isEmailCodeComplete = computed(() => /^\d{6}$/.test(emailVerificationCode.value.trim()))
const emailCodeButtonLabel = computed(() => {
  if (isSendingEmailCode.value) return 'Sending…'
  if (emailCodeCooldown.value > 0) return `Resend in ${emailCodeCooldown.value}s`
  return emailVerificationSent.value ? 'Send again' : 'Send code'
})

const profileForm = reactive({ firstName: '', lastName: '', phone: '', birthday: '', locale: 'en-US', currency: 'USD', avatar: '', marketingConsent: false })
const addressForm = reactive({
  label: '', name: '', phone: '', company: '', countryCode: 'US', stateOrProvince: '', city: '', district: '',
  postalCode: '', addressLine1: '', addressLine2: '', isDefault: false, deliveryInstructions: ''
})

function syncProfileForm(value: CustomerProfile) {
  profileForm.firstName = value.first_name || ''
  profileForm.lastName = value.last_name || ''
  profileForm.phone = value.phone || ''
  profileForm.birthday = value.birthday || ''
  profileForm.locale = isStorefrontLocale(value.locale) ? value.locale : 'en-US'
  profileForm.currency = value.currency || 'USD'
  profileForm.avatar = value.avatar || ''
  profileForm.marketingConsent = Boolean(value.marketing_consent)
}

function resetAddressForm() {
  Object.assign(addressForm, {
    label: '', name: `${profile.value?.first_name || ''} ${profile.value?.last_name || ''}`.trim(),
    phone: profile.value?.phone || '', company: '', countryCode: 'US', stateOrProvince: '', city: '', district: '',
    postalCode: '', addressLine1: '', addressLine2: '', isDefault: addresses.value.length === 0, deliveryInstructions: ''
  })
}

function openNewAddress() {
  editingAddressId.value = null
  resetAddressForm()
  addressError.value = ''
  addressFormOpen.value = true
}

function openEditAddress(address: CustomerAddress) {
  editingAddressId.value = address.id
  Object.assign(addressForm, {
    label: address.label || '', name: address.name, phone: address.phone, company: address.company || '',
    countryCode: address.country_code, stateOrProvince: address.state_or_province || '', city: address.city,
    district: address.district || '', postalCode: address.postal_code || '', addressLine1: address.address_line1,
    addressLine2: address.address_line2 || '', isDefault: address.is_default, deliveryInstructions: address.delivery_instructions || ''
  })
  addressError.value = ''
  addressFormOpen.value = true
}

function closeAddressForm() {
  if (isSavingAddress.value) return
  addressFormOpen.value = false
  editingAddressId.value = null
  resetAddressForm()
}

function buildProfileInput(current: CustomerProfile): CustomerProfileUpdateInput {
  const currentLocale = isStorefrontLocale(current.locale) ? current.locale : 'en-US'
  return {
    first_name: profileForm.firstName === current.first_name ? undefined : profileForm.firstName.trim(),
    last_name: profileForm.lastName === current.last_name ? undefined : profileForm.lastName.trim(),
    phone: profileForm.phone === (current.phone ?? '') ? undefined : profileForm.phone.trim(),
    avatar: profileForm.avatar === (current.avatar ?? '') ? undefined : profileForm.avatar.trim(),
    locale: profileForm.locale === currentLocale ? undefined : profileForm.locale,
    currency: profileForm.currency === (current.currency || 'USD') ? undefined : profileForm.currency,
    birthday: profileForm.birthday === (current.birthday ?? '') ? undefined : profileForm.birthday,
    marketing_consent: profileForm.marketingConsent === current.marketing_consent ? undefined : profileForm.marketingConsent
  }
}

function validateProfile(input: CustomerProfileUpdateInput) {
  if ((input.first_name?.length ?? 0) > 50 || (input.last_name?.length ?? 0) > 50) {
    return 'Each name may contain at most 50 characters.'
  }
  if (input.phone && !/^\+[1-9]\d{7,14}$/.test(input.phone)) {
    return 'Phone must use E.164 format, for example +12025550123.'
  }
  return ''
}

async function saveProfile() {
  const userId = session.userId.value
  if (!userId || !profile.value) return
  const input = buildProfileInput(profile.value)
  profileError.value = validateProfile(input)
  if (profileError.value) return

  isSavingProfile.value = true
  try {
    const updated = await api.updateProfile(userId, input)
    if (profile.value) {
      profile.value = { ...profile.value, ...updated, marketing_consent: updated.marketing_consent }
    }
    if (input.locale && isStorefrontLocale(updated.locale)) await setStorefrontLocale(updated.locale)
    toast.add({ title: 'Profile saved', description: 'Your details are up to date.', color: 'success' })
  } catch (error: unknown) {
    profileError.value = customerRequestMessage(error, 'Profile could not be saved.')
    toast.add({ title: 'Save failed', description: profileError.value, color: 'error' })
  } finally {
    isSavingProfile.value = false
  }
}

function startEmailCodeCooldown() {
  if (emailCodeCooldownTimer) clearInterval(emailCodeCooldownTimer)
  emailCodeCooldown.value = 60
  emailCodeCooldownTimer = setInterval(() => {
    emailCodeCooldown.value -= 1
    if (emailCodeCooldown.value <= 0 && emailCodeCooldownTimer) {
      clearInterval(emailCodeCooldownTimer)
      emailCodeCooldownTimer = null
    }
  }, 1000)
}

function completeEmailVerification() {
  if (profile.value) profile.value.email_verified = true
  emailVerificationCode.value = ''
  emailVerificationSent.value = false
  emailVerificationError.value = ''
  emailCodeCooldown.value = 0
  if (emailCodeCooldownTimer) {
    clearInterval(emailCodeCooldownTimer)
    emailCodeCooldownTimer = null
  }
}

function updateEmailVerificationCode(event: Event) {
  const input = event.target as HTMLInputElement
  const normalized = input.value.replace(/\D/g, '').slice(0, 6)
  input.value = normalized
  emailVerificationCode.value = normalized
  emailVerificationError.value = ''
}

async function sendEmailVerificationCode() {
  if (isSendingEmailCode.value || emailCodeCooldown.value > 0 || profile.value?.email_verified) return
  emailVerificationError.value = ''
  isSendingEmailCode.value = true
  try {
    const response = await authApi.sendEmailVerificationCode()
    if (response.data.email_verified) {
      completeEmailVerification()
      toast.add({ title: 'Email verified', description: 'Your account email is confirmed.', color: 'success' })
      return
    }
    emailVerificationSent.value = true
    startEmailCodeCooldown()
    await nextTick()
    emailCodeInput.value?.focus()
    toast.add({ title: 'Verification code sent', description: `Check ${profile.value?.email || 'your inbox'}.`, color: 'success' })
  } catch (error: unknown) {
    emailVerificationError.value = customerRequestMessage(error, 'The verification email could not be sent.')
    toast.add({ title: 'Code not sent', description: emailVerificationError.value, color: 'error' })
  } finally {
    isSendingEmailCode.value = false
  }
}

async function verifyEmail() {
  if (!isEmailCodeComplete.value) {
    emailVerificationError.value = 'Enter the complete six-digit code.'
    return
  }
  if (isVerifyingEmail.value || profile.value?.email_verified) return
  emailVerificationError.value = ''
  isVerifyingEmail.value = true
  try {
    await authApi.verifyEmail(emailVerificationCode.value.trim())
    completeEmailVerification()
    toast.add({ title: 'Email verified', description: 'Your account email is confirmed.', color: 'success' })
  } catch (error: unknown) {
    emailVerificationError.value = customerRequestMessage(error, 'Email verification failed.')
    toast.add({ title: 'Not verified', description: emailVerificationError.value, color: 'error' })
  } finally {
    isVerifyingEmail.value = false
  }
}

function buildAddressInput(): CustomerAddressInput {
  return {
    label: addressForm.label.trim() || undefined,
    name: addressForm.name.trim(),
    phone: addressForm.phone.trim(),
    company: addressForm.company.trim() || undefined,
    country_code: addressForm.countryCode.trim().toUpperCase(),
    state_or_province: addressForm.stateOrProvince.trim() || undefined,
    city: addressForm.city.trim(),
    district: addressForm.district.trim() || undefined,
    postal_code: addressForm.postalCode.trim() || undefined,
    address_line1: addressForm.addressLine1.trim(),
    address_line2: addressForm.addressLine2.trim() || undefined,
    is_default: addressForm.isDefault,
    delivery_instructions: addressForm.deliveryInstructions.trim() || undefined
  }
}

function validateAddress() {
  if (!addressForm.name.trim() || !addressForm.city.trim() || !addressForm.addressLine1.trim()) {
    addressError.value = 'Recipient name, city and address line 1 are required.'
    return false
  }
  if (!/^\+[1-9]\d{7,14}$/.test(addressForm.phone.trim())) {
    addressError.value = 'Phone must use E.164 format, for example +441632960123.'
    return false
  }
  if (!isIsoCountryCode(addressForm.countryCode.trim().toUpperCase())) {
    addressError.value = 'Country code must be a valid ISO 3166-1 alpha-2 code.'
    return false
  }
  return true
}

async function saveAddress() {
  addressError.value = ''
  if (!validateAddress()) return
  isSavingAddress.value = true
  try {
    const input = buildAddressInput()
    if (editingAddressId.value) await api.updateAddress(editingAddressId.value, input)
    else await api.createAddress(input)
    addresses.value = (await api.getAddresses()).list || []
    closeAddressForm()
    toast.add({ title: 'Address saved', description: 'Delivery details are updated.', color: 'success' })
  } catch (error: unknown) {
    addressError.value = customerRequestMessage(error, 'The address could not be saved.')
    toast.add({ title: 'Address failed', description: addressError.value, color: 'error' })
  } finally {
    isSavingAddress.value = false
  }
}

async function removeAddress(address: CustomerAddress) {
  if (deletingAddressId.value) return
  if (import.meta.client && !window.confirm(`Remove ${address.label || 'this saved address'}?`)) return
  deletingAddressId.value = address.id
  addressError.value = ''
  try {
    await api.deleteAddress(address.id)
    addresses.value = addresses.value.filter(item => item.id !== address.id)
    toast.add({ title: 'Address removed', description: 'The saved delivery address was deleted.', color: 'success' })
  } catch (error: unknown) {
    addressError.value = customerRequestMessage(error, 'The address could not be removed.')
    toast.add({ title: 'Remove failed', description: addressError.value, color: 'error' })
  } finally {
    deletingAddressId.value = null
  }
}

async function loadProfilePage() {
  const userId = await session.requireSignIn('/account/profile')
  if (!userId) {
    isLoading.value = false
    return
  }
  isLoading.value = true
  profileError.value = ''
  addressError.value = ''
  try {
    const [profileResult, addressResult] = await Promise.all([api.getProfile(userId), api.getAddresses()])
    profile.value = profileResult
    syncProfileForm(profileResult)
    addresses.value = addressResult.list || []
  } catch (error: unknown) {
    profileError.value = customerRequestMessage(error, 'Account details are temporarily unavailable.')
  } finally {
    isLoading.value = false
  }
}

onMounted(() => void loadProfilePage())
onBeforeUnmount(() => {
  if (emailCodeCooldownTimer) clearInterval(emailCodeCooldownTimer)
})
</script>

<template>
  <CustomerAccountShell
    eyebrow="Account identity"
    title="Your private record"
    intro="Keep personal details, delivery addresses and consent settings accurate."
    :profile="profile"
  >
    <div v-if="isLoading" class="loading-block" aria-live="polite">
      <div class="skeleton wide" />
      <div class="skeleton-grid"><div v-for="index in 4" :key="index" class="skeleton" /></div>
      <div class="skeleton panel" />
    </div>

    <template v-else>
      <div v-if="profileError" class="account-notice" role="status">
        <UIcon name="i-lucide-info" /><span>{{ profileError }}</span>
        <button type="button" @click="loadProfilePage">Refresh</button>
      </div>

      <section v-if="profile" class="identity-panel">
        <div class="identity-avatar">
          <img v-if="profile.avatar" :src="profile.avatar" :alt="displayName">
          <span v-else>{{ initials }}</span>
        </div>
        <div>
          <p class="kicker">Identity</p>
          <h2>{{ displayName }}</h2>
          <p>Member since {{ profile.created_at ? formatDate(profile.created_at) : 'today' }} · {{ profile.username }}</p>
        </div>
        <div class="email-block">
          <span>Email</span><strong>{{ profile.email }}</strong>
          <small :class="profile.email_verified ? 'verified' : 'unverified'">
            <UIcon :name="profile.email_verified ? 'i-lucide-badge-check' : 'i-lucide-circle-alert'" />
            {{ profile.email_verified ? 'Verified' : 'Unverified' }}
          </small>
          <div v-if="!profile.email_verified" class="email-verification">
            <input
              ref="emailCodeInput"
              :value="emailVerificationCode"
              type="text" inputmode="numeric" autocomplete="one-time-code" maxlength="6"
              placeholder="000000" aria-label="Email verification code" :aria-invalid="Boolean(emailVerificationError)"
              @input="updateEmailVerificationCode" @keyup.enter="verifyEmail"
            >
            <button type="button" :disabled="isSendingEmailCode || emailCodeCooldown > 0" @click="sendEmailVerificationCode">{{ emailCodeButtonLabel }}</button>
            <button type="button" class="verify" :disabled="isVerifyingEmail || isSendingEmailCode || !isEmailCodeComplete" @click="verifyEmail">Verify</button>
            <span aria-live="polite">{{ emailVerificationError || 'A six-digit code confirms this address.' }}</span>
          </div>
        </div>
      </section>

      <section v-if="profile" class="account-panel">
        <div class="panel-heading"><div><p class="kicker">Personal details</p><h2>Edit your record</h2></div><span class="panel-index">01</span></div>
        <form class="record-form" @submit.prevent="saveProfile">
          <label><span>First name</span><input v-model="profileForm.firstName" type="text" maxlength="50" autocomplete="given-name"></label>
          <label><span>Last name</span><input v-model="profileForm.lastName" type="text" maxlength="50" autocomplete="family-name"></label>
          <label class="span-two"><span>Email</span><input :value="profile?.email || ''" type="email" readonly aria-readonly="true"></label>
          <label><span>Username</span><input :value="profile?.username || ''" type="text" readonly aria-readonly="true"></label>
          <label><span>Phone</span><input v-model="profileForm.phone" type="tel" maxlength="16" autocomplete="tel" placeholder="+12025550147"></label>
          <label><span>Birthday</span><input v-model="profileForm.birthday" type="date" autocomplete="bday"></label>
          <label><span>Language</span><select v-model="profileForm.locale"><option v-for="option in STOREFRONT_LOCALE_OPTIONS" :key="option.code" :value="option.code">{{ option.label }}</option></select></label>
          <label><span>Currency</span><select v-model="profileForm.currency"><option value="USD">USD · $</option><option value="CNY">CNY · ¥</option><option value="EUR">EUR · €</option><option value="GBP">GBP · £</option></select></label>
          <label class="span-two"><span>Avatar URL <small>Optional</small></span><input v-model="profileForm.avatar" type="url" maxlength="512" placeholder="https://…"></label>
          <label class="choice span-two"><input v-model="profileForm.marketingConsent" type="checkbox"><span class="check"><UIcon name="i-lucide-check" /></span><span><strong>Collection notes</strong><small>Receive occasional private previews.</small></span></label>
          <div v-if="profileError" class="inline-error" role="alert"><UIcon name="i-lucide-circle-alert" />{{ profileError }}</div>
          <div class="form-actions"><span>Changes apply immediately after saving.</span><button class="primary-action" type="submit" :disabled="isSavingProfile">{{ isSavingProfile ? 'Saving…' : 'Save details' }}</button></div>
        </form>
      </section>

      <section v-if="profile" id="addresses" class="account-panel">
        <div class="panel-heading"><div><p class="kicker">Delivery</p><h2>Saved addresses</h2></div><button class="outline-action" type="button" @click="addressFormOpen ? closeAddressForm() : openNewAddress()">{{ addressFormOpen ? 'Close' : 'Add address' }}</button></div>
        <div v-if="addressError && !addressFormOpen" class="inline-error" role="alert"><UIcon name="i-lucide-circle-alert" />{{ addressError }}</div>

        <div v-if="addressFormOpen" class="address-editor">
          <div class="editor-heading"><div><p class="kicker">{{ editingAddressId ? 'Editing address' : 'New address' }}</p><h3>{{ editingLabel }}</h3></div><span aria-hidden="true">P°</span></div>
          <form class="record-form address-form" @submit.prevent="saveAddress">
            <label><span>Label <small>Optional</small></span><input v-model="addressForm.label" type="text" maxlength="30"></label>
            <label><span>Recipient name</span><input v-model="addressForm.name" type="text" maxlength="100" autocomplete="name" required></label>
            <label><span>Phone <small>E.164</small></span><input v-model="addressForm.phone" type="tel" maxlength="16" autocomplete="tel" placeholder="+12025550147" required></label>
            <label><span>Company <small>Optional</small></span><input v-model="addressForm.company" type="text" maxlength="100" autocomplete="organization"></label>
            <div class="field country-field"><label for="country-code"><span>Country code <small>ISO 3166-1</small></span></label>
              <UInputMenu id="country-code" v-model="countryCodeModel" mode="autocomplete" :items="filteredCountryOptions" value-key="code" label-key="label" ignore-filter open-on-click open-on-focus autocomplete="country" maxlength="2" placeholder="US" required variant="none" class="country-menu" />
            </div>
            <label><span>State / province</span><input v-model="addressForm.stateOrProvince" type="text" maxlength="100" autocomplete="address-level1"></label>
            <label><span>City</span><input v-model="addressForm.city" type="text" maxlength="100" autocomplete="address-level2" required></label>
            <label><span>District <small>Optional</small></span><input v-model="addressForm.district" type="text" maxlength="100"></label>
            <label><span>Postal code <small>Optional</small></span><input v-model="addressForm.postalCode" type="text" maxlength="20" autocomplete="postal-code"></label>
            <label class="span-two"><span>Address line 1</span><input v-model="addressForm.addressLine1" type="text" maxlength="255" autocomplete="address-line1" required></label>
            <label class="span-two"><span>Address line 2 <small>Optional</small></span><input v-model="addressForm.addressLine2" type="text" maxlength="255" autocomplete="address-line2"></label>
            <label class="span-two"><span>Delivery instructions <small>Optional</small></span><textarea v-model="addressForm.deliveryInstructions" maxlength="500" rows="2" /></label>
            <label class="choice span-two"><input v-model="addressForm.isDefault" type="checkbox"><span class="check"><UIcon name="i-lucide-check" /></span><span><strong>Default address</strong><small>Used as the preferred delivery destination.</small></span></label>
            <div v-if="addressError" class="inline-error span-two" role="alert"><UIcon name="i-lucide-circle-alert" />{{ addressError }}</div>
            <div class="form-actions span-two"><button class="ghost-action" type="button" :disabled="isSavingAddress" @click="closeAddressForm">Cancel</button><button class="primary-action" type="submit" :disabled="isSavingAddress">{{ isSavingAddress ? 'Saving…' : editingAddressId ? 'Update address' : 'Save address' }}</button></div>
          </form>
        </div>

        <div v-if="addresses.length" class="address-grid">
          <article v-for="address in addresses" :key="address.id" class="address-card" :class="{ default: address.is_default }">
            <div class="card-top"><span>{{ address.label || 'Saved address' }}</span><span v-if="address.is_default">Default</span></div>
            <h3>{{ address.name }}</h3><p>{{ address.phone }}</p><p class="address-line">{{ formatAddressLine(address) }}</p>
            <p v-if="address.delivery_instructions" class="note"><UIcon name="i-lucide-message-circle" />{{ address.delivery_instructions }}</p>
            <div class="card-actions">
              <button type="button" class="text-action" @click="openEditAddress(address)"><UIcon name="i-lucide-pencil" /> Edit</button>
              <button type="button" class="text-action danger" :disabled="deletingAddressId === address.id" @click="removeAddress(address)"><UIcon :name="deletingAddressId === address.id ? 'i-lucide-loader-circle' : 'i-lucide-trash-2'" :class="{ spin: deletingAddressId === address.id }" /> Remove</button>
            </div>
          </article>
        </div>
        <div v-else-if="!addressFormOpen" class="empty-state">
          <span aria-hidden="true">02</span><div><h3>No saved addresses</h3><p>Add a delivery address to complete checkout faster.</p></div>
          <button class="outline-action" type="button" @click="openNewAddress"><UIcon name="i-lucide-plus" /> Add first address</button>
        </div>
      </section>
    </template>
  </CustomerAccountShell>
</template>

<style scoped>
.loading-block { display: flex; flex-direction: column; gap: 18px; }
.skeleton { position: relative; min-height: 84px; overflow: hidden; background: rgba(255,255,255,.55); }
.skeleton.wide { min-height: 122px; }
.skeleton.panel { min-height: 420px; }
.skeleton-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 18px; }
.skeleton::after { position: absolute; inset: 0; background: linear-gradient(90deg, transparent, rgba(255,255,255,.62), transparent); content: ''; animation: shimmer 1.5s infinite; }
@keyframes shimmer { from { transform: translateX(-100%); } to { transform: translateX(100%); } }
.account-notice { display: flex; align-items: center; gap: 10px; margin-bottom: 20px; padding: 12px 14px; color: var(--store-wine-dark); background: #f7e9e7; font-size: 12px; }
.account-notice > .iconify { width: 16px; height: 16px; color: var(--store-wine); }
.account-notice span { flex: 1; }
.account-notice button { border: 0; color: inherit; background: none; cursor: pointer; font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .08em; text-transform: uppercase; }
.identity-panel { min-height: 113px; display: grid; grid-template-columns: auto minmax(0, 1fr) auto; align-items: center; gap: 17px; margin-bottom: 20px; padding: 20px 22px; border: 1px solid var(--store-line); background: rgba(255,255,255,.64); }
.identity-avatar { width: 68px; height: 68px; display: grid; place-items: center; overflow: hidden; border-radius: 50%; color: #fff; background: var(--store-wine); font-family: 'Playfair Display', Georgia, serif; font-size: 25px; }
.identity-avatar img { width: 100%; height: 100%; object-fit: cover; }
.identity-panel h2 { margin: 0; font-family: 'Playfair Display', Georgia, serif; font-size: 29px; font-weight: 500; letter-spacing: -.03em; line-height: 1; }
.identity-panel p:not(.kicker) { margin: 8px 0 0; color: var(--store-muted); font-size: 11px; }
.kicker { margin: 0; color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .1em; text-transform: uppercase; }
.email-block { min-width: 220px; padding-left: 20px; border-left: 1px solid var(--store-line); }
.email-block > span, .email-block > small { display: block; color: var(--store-muted); font-family: 'DM Mono', monospace; font-size: 8px; letter-spacing: .08em; text-transform: uppercase; }
.email-block strong { display: block; overflow: hidden; margin: 8px 0; text-overflow: ellipsis; font-size: 12px; font-weight: 600; }
.email-block small { display: inline-flex; align-items: center; gap: 5px; }
.email-block small .iconify { width: 12px; height: 12px; }
.verified { color: #66816a; }
.unverified { color: var(--store-wine); }
.email-verification { width: min(350px, 100%); display: grid; grid-template-columns: minmax(84px, .7fr) minmax(120px, 1.3fr); gap: 7px; margin-top: 13px; padding-top: 12px; border-top: 1px solid var(--store-line); }
.email-verification input { min-height: 36px; width: 100%; box-sizing: border-box; padding: 0 9px; border: 1px solid var(--store-line); outline: 0; color: var(--store-ink); background: rgba(251,247,245,.82); font-family: 'DM Mono', monospace; font-size: 11px; }
.email-verification button { min-height: 36px; border: 1px solid var(--store-wine); color: var(--store-wine); background: transparent; cursor: pointer; font-family: 'DM Mono', monospace; font-size: 8px; text-transform: uppercase; }
.email-verification button.verify { grid-column: 1 / -1; color: #fff; background: var(--store-wine); }
.email-verification button:disabled { cursor: not-allowed; opacity: .55; }
.email-verification > span { grid-column: 1 / -1; min-height: 15px; color: var(--store-wine); font-size: 9px; }
.account-panel { margin-bottom: 20px; padding: 26px 27px 28px; border: 1px solid var(--store-line); background: rgba(255,255,255,.66); }
.panel-heading { display: flex; align-items: flex-start; justify-content: space-between; gap: 20px; margin-bottom: 26px; }
.panel-heading h2, .editor-heading h3 { margin: 0; font-family: 'Playfair Display', Georgia, serif; font-size: clamp(28px, 3vw, 38px); font-weight: 500; letter-spacing: -.035em; line-height: 1; }
.panel-index { color: var(--store-muted); font-family: 'DM Mono', monospace; font-size: 8px; letter-spacing: .1em; text-transform: uppercase; }
.record-form { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 18px 16px; }
.record-form label:not(.choice), .record-form .field { min-width: 0; display: flex; flex-direction: column; gap: 8px; color: var(--store-ink); font-size: 11px; font-weight: 600; }
.record-form label > span, .record-form .field span { display: flex; align-items: baseline; justify-content: space-between; gap: 10px; }
.record-form small { color: var(--store-muted); font-family: 'DM Mono', monospace; font-size: 7px; font-weight: 400; letter-spacing: .05em; text-transform: uppercase; }
.record-form input:not([type='checkbox']), .record-form select, .record-form textarea { width: 100%; min-height: 43px; box-sizing: border-box; padding: 0 12px; border: 1px solid var(--store-line); outline: 0; color: var(--store-ink); background: rgba(251,247,245,.82); font-size: 12px; transition: border-color .2s ease, box-shadow .2s ease; }
.record-form textarea { min-height: 74px; padding: 11px 12px; resize: vertical; line-height: 1.5; }
.record-form input:focus:not([type='checkbox']), .record-form select:focus, .record-form textarea:focus { border-color: var(--store-wine); box-shadow: 0 0 0 3px rgba(154,64,85,.1); background: #fff; }
.record-form input[readonly] { color: var(--store-muted); background: rgba(232,224,224,.48); cursor: not-allowed; }
.span-two { grid-column: span 2; }
.choice { display: flex; align-items: flex-start; gap: 10px; cursor: pointer; }
.choice input { position: absolute; width: 1px; height: 1px; opacity: 0; pointer-events: none; }
.check { width: 18px; height: 18px; flex: 0 0 auto; display: grid; place-items: center; border: 1px solid var(--store-muted); color: transparent; }
.choice input:checked + .check { color: #fff; background: var(--store-wine); border-color: var(--store-wine); }
.choice > span:last-child { display: flex; flex-direction: column; gap: 3px; }
.choice strong { font-size: 11px; }
.choice small { font-size: 10px; text-transform: none; letter-spacing: 0; font-family: inherit; line-height: 1.5; }
.form-actions { display: flex; align-items: center; justify-content: space-between; gap: 14px; margin-top: 3px; padding-top: 18px; border-top: 1px solid var(--store-line); }
.form-actions span { color: var(--store-muted); font-size: 10px; }
.primary-action { min-height: 42px; min-width: 150px; border: 1px solid var(--store-ink); color: #fff; background: var(--store-ink); cursor: pointer; font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .06em; text-transform: uppercase; }
.primary-action:hover:not(:disabled) { color: var(--store-ink); background: transparent; }
.primary-action:disabled, .outline-action:disabled, .text-action:disabled, .ghost-action:disabled { cursor: wait; opacity: .55; }
.outline-action { min-height: 40px; display: inline-flex; align-items: center; gap: 7px; padding: 0 13px; border: 1px solid var(--store-ink); color: var(--store-ink); background: transparent; cursor: pointer; font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .06em; text-transform: uppercase; }
.outline-action:hover:not(:disabled) { color: #fff; background: var(--store-ink); }
.outline-action .iconify, .text-action .iconify { width: 14px; height: 14px; }
.text-action { display: inline-flex; align-items: center; gap: 7px; border: 0; color: var(--store-muted); background: none; cursor: pointer; font-family: 'DM Mono', monospace; font-size: 9px; letter-spacing: .06em; text-transform: uppercase; }
.text-action:hover:not(:disabled) { color: var(--store-wine); }
.text-action.danger:hover:not(:disabled) { color: #a33e4a; }
.ghost-action { border: 0; color: var(--store-muted); background: none; cursor: pointer; font-family: 'DM Mono', monospace; font-size: 9px; text-transform: uppercase; }
.ghost-action:hover:not(:disabled) { color: var(--store-wine); }
.inline-error { display: flex; align-items: flex-start; gap: 7px; color: #9a4055; font-size: 11px; }
.inline-error .iconify { width: 15px; height: 15px; flex: 0 0 auto; }
.country-field { position: relative; }
.country-menu { width: 100%; }
.address-editor { margin-bottom: 25px; padding: 21px 20px 22px; border: 1px solid rgba(154,64,85,.35); background: rgba(241,232,231,.46); }
.editor-heading { display: flex; align-items: flex-start; justify-content: space-between; gap: 15px; margin-bottom: 22px; }
.editor-heading span { color: var(--store-wine); font-family: 'Playfair Display', Georgia, serif; font-size: 32px; }
.address-form { gap: 15px; }
.country-menu :deep(input) { width: 100%; min-height: 43px; box-sizing: border-box; padding: 0 12px; border: 1px solid var(--store-line); outline: 0; background: rgba(251,247,245,.82); box-shadow: none; font: inherit; font-size: 12px; font-weight: 400; text-transform: uppercase; }
.country-menu :deep(input:focus) { border-color: var(--store-wine); background: #fff; box-shadow: 0 0 0 3px rgba(154,64,85,.1); }
.address-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 15px; }
.address-card { min-height: 208px; display: flex; flex-direction: column; padding: 19px 19px 16px; border: 1px solid var(--store-line); background: rgba(255,255,255,.58); }
.address-card.default { border-color: rgba(154,64,85,.65); }
.card-top { display: flex; justify-content: space-between; gap: 10px; color: var(--store-wine); font-family: 'DM Mono', monospace; font-size: 8px; letter-spacing: .1em; text-transform: uppercase; }
.address-card h3 { margin: 17px 0 5px; font-family: 'Playfair Display', Georgia, serif; font-size: 24px; font-weight: 500; line-height: 1; }
.address-card > p { margin: 0; color: var(--store-muted); font-size: 11px; }
.address-line { max-width: 340px; margin-top: 13px !important; color: var(--store-ink) !important; line-height: 1.55; }
.note { display: flex; gap: 6px; align-items: flex-start; margin-top: 11px !important; font-style: italic; }
.note .iconify { width: 13px; height: 13px; color: var(--store-wine); flex: 0 0 auto; }
.card-actions { display: flex; gap: 16px; margin-top: auto; padding-top: 17px; }
.empty-state { min-height: 125px; display: flex; align-items: center; gap: 18px; padding: 20px; border: 1px dashed var(--store-line); background: rgba(241,232,231,.3); }
.empty-state span { color: var(--store-blush); font-family: 'Playfair Display', Georgia, serif; font-size: 44px; }
.empty-state h3 { margin: 0; font-family: 'Playfair Display', Georgia, serif; font-size: 24px; font-weight: 500; }
.empty-state p { max-width: 390px; margin: 7px 0 0; color: var(--store-muted); font-size: 11px; }
.empty-state .outline-action { margin-left: auto; }
.spin { animation: spin .8s linear infinite; }
@keyframes spin { to { transform: rotate(360deg); } }
.account-panel :deep(input:focus-visible), .account-panel :deep(button:focus-visible), .account-panel :deep(a:focus-visible), .identity-panel :deep(button:focus-visible), .identity-panel :deep(input:focus-visible) { outline: 2px solid var(--store-wine); outline-offset: 2px; }
@media (max-width: 760px) { .identity-panel { grid-template-columns: auto minmax(0, 1fr); } .email-block { grid-column: 1 / -1; padding: 14px 0 0; border-top: 1px solid var(--store-line); border-left: 0; } .account-panel { padding: 22px 18px 23px; } .panel-heading { flex-direction: column; } .address-grid { grid-template-columns: 1fr; } }
@media (max-width: 520px) { .skeleton-grid, .record-form { grid-template-columns: 1fr; } .span-two, .form-actions, .inline-error { grid-column: 1; } .identity-avatar { width: 54px; height: 54px; font-size: 21px; } .email-verification { grid-template-columns: 1fr; } .form-actions { align-items: stretch; flex-direction: column; } .form-actions .primary-action { width: 100%; } }
@media (prefers-reduced-motion: reduce) { .skeleton::after, .spin { animation: none; } }
</style>
