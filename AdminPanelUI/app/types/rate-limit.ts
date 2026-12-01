export type RateLimitSettingsSource = 'DEFAULT' | 'REDIS'

export interface RateLimitSettings {
  enabled: boolean
  window_seconds: number
  authenticated_requests_per_minute: number
  anonymous_requests_per_minute: number
  excluded_paths: string[]
  version: number
  settings_id: string
  source: RateLimitSettingsSource
  updated_at: string | null
  updated_by: number | null
}

export interface RateLimitPolicy {
  enabled: boolean
  authenticated_requests_per_minute: number
  anonymous_requests_per_minute: number
  excluded_paths: string[]
}

export interface RateLimitSettingsUpdate extends RateLimitPolicy {
  expected_version: number
  expected_settings_id: string
}
