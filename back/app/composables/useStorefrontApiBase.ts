export function useStorefrontApiBase(): string {
  const config = useRuntimeConfig()
  if (import.meta.server) {
    return config.apiServerBase || config.public.apiBase || 'http://127.0.0.1:8080/api'
  }

  if (config.public.apiBase) return config.public.apiBase

  const url = new URL('/api', window.location.origin)
  url.port = '8080'
  return url.href
}
