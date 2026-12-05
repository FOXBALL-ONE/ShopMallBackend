export interface OrderSettings {
  auto_receipt_days: number
  settings_id: string
  version: number
  effective_from: string
  updated_by: number | null
}

export interface OrderSettingsUpdate {
  auto_receipt_days: number
  expected_settings_id: string
  expected_version: number
}
