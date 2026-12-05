import type { OrderSettings, OrderSettingsUpdate } from '~/types/order-settings'

export function useOrderSettingsApi() {
  const runtimeConfig = useRuntimeConfig()
  const adminApiBase = (runtimeConfig.public.adminApiBase as string) || 'http://127.0.0.1:8080/admin/api'
  const { get, put } = useHttp(adminApiBase)

  return {
    getSettings() {
      return get<OrderSettings>('/order-settings', undefined, { cache: 'no-store' })
    },

    updateSettings(payload: OrderSettingsUpdate) {
      return put<OrderSettings, OrderSettingsUpdate>('/order-settings', payload, { payloadMode: 'query', retry: 0 })
    },
  }
}
