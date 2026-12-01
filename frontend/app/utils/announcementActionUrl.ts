import type { Router } from 'vue-router'

function containsUnsafeCharacters(value: string) {
  for (const character of value) {
    const codePoint = character.charCodeAt(0)
    if (character === '\\' || codePoint <= 0x1F || codePoint === 0x7F) return true
  }
  return false
}

function hasUnsafeDecodedPath(path: string) {
  let decoded = path
  for (let count = 0; count < 3; count += 1) {
    if (containsUnsafeCharacters(decoded) || decoded.startsWith('//')) return true
    try {
      const next = decodeURIComponent(decoded)
      if (next === decoded) return false
      decoded = next
    } catch {
      return true
    }
  }
  return containsUnsafeCharacters(decoded) || decoded.startsWith('//')
}

export function isSafeInternalAnnouncementActionUrl(url: string | null | undefined) {
  if (!url || containsUnsafeCharacters(url) || !url.startsWith('/') || url.startsWith('//')) return false
  const path = url.split(/[?#]/, 1)[0] || '/'
  return !hasUnsafeDecodedPath(path)
}

export function isSafeHttpsAnnouncementActionUrl(url: string | null | undefined) {
  if (!url || containsUnsafeCharacters(url)) return false
  try {
    const parsed = new URL(url)
    return parsed.protocol === 'https:' && Boolean(parsed.hostname) && !parsed.username && !parsed.password &&
      !hasUnsafeDecodedPath(parsed.pathname)
  } catch {
    return false
  }
}

export function isSafeAnnouncementActionUrl(url: string | null | undefined) {
  return isSafeInternalAnnouncementActionUrl(url) || isSafeHttpsAnnouncementActionUrl(url)
}

export function resolveStorefrontPath(router: Pick<Router, 'resolve'>, url: string | null | undefined) {
  if (!url || !isSafeInternalAnnouncementActionUrl(url)) return null

  const path = url.split(/[?#]/, 1)[0]!
  const destination = path.replace(/\/$/, '')
  let target = url
  if (destination === '/account/security') target = '/account/profile' + url.slice(path.length)
  if (destination === '/help/shipping') target = '/shipping-returns' + url.slice(path.length)
  return router.resolve(target).matched.length ? target : null
}

export function resolveStorefrontLink(router: Pick<Router, 'resolve'>, url: string | null | undefined) {
  const path = resolveStorefrontPath(router, url)
  if (path) return { href: path, external: false }
  if (url && isSafeHttpsAnnouncementActionUrl(url)) return { href: url, external: true }
  return null
}
