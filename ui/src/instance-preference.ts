const cookieName = 'qsl-management-instance'

function rememberedInstanceId() {
  try {
    const prefix = `${cookieName}=`
    const cookie = document.cookie
      .split(';')
      .map((entry) => entry.trimStart())
      .find((entry) => entry.startsWith(prefix))
    return cookie ? decodeURIComponent(cookie.slice(prefix.length)) : undefined
  } catch {
    // A blocked or malformed cookie must not prevent using the instance picker.
    return undefined
  }
}

export function preferredInstanceId(ids: readonly string[]) {
  if (ids.length === 1) return ids[0]
  const remembered = rememberedInstanceId()
  return remembered && ids.includes(remembered) ? remembered : undefined
}

export function rememberInstanceId(id: string) {
  try {
    if (rememberedInstanceId() === id) return
    const secure = globalThis.location?.protocol === 'https:' ? '; Secure' : ''
    document.cookie = `${cookieName}=${encodeURIComponent(id)}; Path=/console; Max-Age=31536000; SameSite=Lax${secure}`
  } catch {
    // The URL still carries the selection when cookies are unavailable.
  }
}
