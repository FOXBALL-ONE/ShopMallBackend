import type { RateLimitPolicy, RateLimitSettings, RateLimitSettingsUpdate } from '~/types/rate-limit'

export const useRateLimitApi = () => {
  const runtimeConfig = useRuntimeConfig()
  const adminApiBase = (runtimeConfig.public.adminApiBase as string) || 'http://127.0.0.1:8080/admin/api'
  const { get, put } = useHttp(adminApiBase)

  function policyParams(payload: RateLimitPolicy): Record<string, unknown> {
    return {
      enabled: payload.enabled,
      authenticated_requests_per_minute: payload.authenticated_requests_per_minute,
      anonymous_requests_per_minute: payload.anonymous_requests_per_minute,
      ...(payload.excluded_paths.length > 0 ? { excluded_path: payload.excluded_paths } : {}),
    }
  }

  return {
    getSettings() {
      return get<RateLimitSettings>('/rate-limit-settings')
    },

    updateSettings(payload: RateLimitSettingsUpdate) {
      return put<RateLimitSettings>('/rate-limit-settings', {
        ...policyParams(payload),
        expected_version: payload.expected_version,
        expected_settings_id: payload.expected_settings_id,
      })
    },

    recoverSettings(payload: RateLimitPolicy) {
      return put<RateLimitSettings>('/rate-limit-settings/recover', {
        ...policyParams(payload),
        confirm_replacement: true,
      }, { retry: 0 })
    },

    updateEnabled(enabled: boolean, expectedVersion: number, expectedSettingsId: string) {
      return put<RateLimitSettings, Record<string, unknown>>('/rate-limit-settings/enabled', {
        enabled,
        expected_version: expectedVersion,
        expected_settings_id: expectedSettingsId,
      })
    },
  }
}
