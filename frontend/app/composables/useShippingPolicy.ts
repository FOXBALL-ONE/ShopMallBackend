import { computed } from 'vue'

export type ShippingCountryPolicy = {
  country_code: string
  currency: 'USD'
  method: 'standard'
  fee: number
  free_shipping_threshold: number
  min_business_days: number
  max_business_days: number
}

export type ShippingPolicyStatus = 'configured' | 'missing'

export type ShippingPolicyResponse = {
  eligible_destinations: string[]
  missing_destinations: string[]
  policies: Record<string, ShippingCountryPolicy>
}

type RawShippingPolicy = Record<string, unknown>

function finiteNonNegative(value: unknown) {
  if (typeof value !== 'number' && (typeof value !== 'string' || !value.trim())) return null
  const number = Number(value)
  return Number.isFinite(number) && number >= 0 ? number : null
}

function normalizeCountryCode(value: unknown) {
  if (typeof value !== 'string') return null
  const countryCode = value.trim().toUpperCase()
  return /^[A-Z]{2}$/.test(countryCode) ? countryCode : null
}

function normalizeDestinations(value: unknown) {
  if (!Array.isArray(value)) return []
  return [...new Set(value.map(normalizeCountryCode).filter((country): country is string => country !== null))]
}

export function normalizeShippingPolicy(value: unknown, countryCode?: string): ShippingCountryPolicy | null {
  if (!value || typeof value !== 'object' || Array.isArray(value)) return null
  const raw = value as RawShippingPolicy
  const code = normalizeCountryCode(countryCode ?? raw.country_code)
  const fee = finiteNonNegative(raw.fee)
  const threshold = finiteNonNegative(raw.free_shipping_threshold)
  const minBusinessDays = finiteNonNegative(raw.min_business_days)
  const maxBusinessDays = finiteNonNegative(raw.max_business_days)

  if (!code || raw.currency !== 'USD' || raw.method !== 'standard' || fee === null || threshold === null
    || minBusinessDays === null || maxBusinessDays === null || !Number.isSafeInteger(minBusinessDays)
    || !Number.isSafeInteger(maxBusinessDays) || minBusinessDays < 1 || maxBusinessDays < minBusinessDays) {
    return null
  }

  return {
    country_code: code,
    currency: 'USD',
    method: 'standard',
    fee,
    free_shipping_threshold: threshold,
    min_business_days: minBusinessDays,
    max_business_days: maxBusinessDays,
  }
}

export function normalizeShippingPolicyResponse(value: unknown): ShippingPolicyResponse | null {
  if (!value || typeof value !== 'object' || Array.isArray(value)) return null
  const raw = value as RawShippingPolicy
  const rawPolicies = raw.policies
  if (!Array.isArray(raw.eligible_destinations) || !Array.isArray(raw.missing_destinations)
    || !rawPolicies || typeof rawPolicies !== 'object' || Array.isArray(rawPolicies)) {
    return null
  }
  const eligibleDestinations = normalizeDestinations(raw.eligible_destinations)
  const missingDestinations = normalizeDestinations(raw.missing_destinations)
  const policies: Record<string, ShippingCountryPolicy> = {}
  for (const countryCode of eligibleDestinations) {
    const policy = normalizeShippingPolicy((rawPolicies as Record<string, unknown>)[countryCode], countryCode)
    if (!policy || missingDestinations.includes(countryCode)) return null
    policies[countryCode] = policy
  }
  return {
    eligible_destinations: eligibleDestinations,
    missing_destinations: missingDestinations,
    policies,
  }
}

export function isShippingDestinationEligible(
  policy: ShippingCountryPolicy | null | undefined,
  countryCode: string | null | undefined,
) {
  const normalizedCountry = normalizeCountryCode(countryCode)
  return Boolean(policy && normalizedCountry && policy.country_code === normalizedCountry)
}

export function shippingFeeForSubtotal(policy: ShippingCountryPolicy | null | undefined, subtotal: number) {
  if (!policy) return null
  const normalizedSubtotal = Number(subtotal)
  if (!Number.isFinite(normalizedSubtotal) || normalizedSubtotal < 0) return null
  return normalizedSubtotal >= policy.free_shipping_threshold ? 0 : policy.fee
}

export function shippingPolicyForDestination(
  policies: Record<string, ShippingCountryPolicy> | null | undefined,
  countryCode: string | null | undefined,
) {
  const normalizedCountry = normalizeCountryCode(countryCode)
  return normalizedCountry ? policies?.[normalizedCountry] ?? null : null
}

export function useShippingPolicy() {
  const http = useHttp()
  const { data, pending, error, refresh } = useAsyncData<ShippingPolicyResponse | null>(
    'shipping-policy',
    async () => normalizeShippingPolicyResponse(await http.get<unknown>('/shipping/policy')),
    { default: () => null, dedupe: 'defer' },
  )
  const policies = computed(() => data.value?.policies ?? {})
  const status = computed<ShippingPolicyStatus | 'loading' | 'unavailable'>(() => {
    if (pending.value) return 'loading'
    if (error.value || !data.value) return 'unavailable'
    return Object.keys(data.value.policies).length ? 'configured' : 'missing'
  })
  const missingDestinations = computed(() => data.value?.missing_destinations ?? [])
  const policyForDestination = (countryCode: string | null | undefined) => status.value === 'configured'
    ? shippingPolicyForDestination(policies.value, countryCode)
    : null

  return {
    policies,
    pending,
    error,
    status,
    missingDestinations,
    refresh,
    policyForDestination,
    isDestinationEligible: (countryCode: string | null | undefined) =>
      isShippingDestinationEligible(policyForDestination(countryCode), countryCode),
  }
}
