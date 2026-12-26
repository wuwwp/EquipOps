const LEGACY_TOKEN_KEY = 'equipops.token'

/**
 * 仅在启动时清理旧版 JWT 留下的 sessionStorage/localStorage 凭证；
 * 不改动扫码等业务存储键（例如二维码 token）。
 */
export function clearLegacyAuthArtifacts(): void {
  try {
    window.sessionStorage.removeItem(LEGACY_TOKEN_KEY)
  } catch {
    // storage may be unavailable in private/embedded contexts
  }
  try {
    window.localStorage.removeItem(LEGACY_TOKEN_KEY)
  } catch {
    // ignore
  }
}