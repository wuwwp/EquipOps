export function createIdempotencyKey(): string {
  if (typeof globalThis.crypto?.randomUUID === 'function') {
    return globalThis.crypto.randomUUID()
  }
  const random = Math.random().toString(36).slice(2, 12)
  return `eq-${Date.now().toString(36)}-${random}`
}

export function isValidIdempotencyKey(value: string): boolean {
  return /^[A-Za-z0-9_-]{8,64}$/.test(value)
}