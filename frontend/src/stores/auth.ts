import { defineStore } from 'pinia'
import { computed, ref } from 'vue'
import { getCurrentUser, login as loginRequest, logout as logoutRequest } from '@/api/endpoints'
import type { UserProfile } from '@/api/types'
import { clearLegacyAuthArtifacts } from '@/utils/session'

const AUTH_CHANNEL_NAME = 'equipops.auth'
const TAB_ID = `${Date.now()}-${Math.random().toString(36).slice(2)}`

type AuthChannelMessage =
  | { source: string; type: 'login' }
  | { source: string; type: 'logout' }
  | { source: string; type: 'identity' }

function errorStatus(error: unknown): number | undefined {
  return (error as { response?: { status?: number } } | null | undefined)?.response?.status
}

function sameUser(a: UserProfile | null, b: UserProfile | null): boolean {
  if (a === b) return true
  if (!a || !b) return false
  return JSON.stringify(a) === JSON.stringify(b)
}

export const useAuthStore = defineStore('auth', () => {
  const user = ref<UserProfile | null>(null)
  const initialized = ref(false)
  const authEpoch = ref(0)

  let initializing: Promise<void> | null = null
  let operationQueue: Promise<unknown> = Promise.resolve()
  let channel: BroadcastChannel | null = null

  const isAuthenticated = computed(() => Boolean(user.value))
  const role = computed(() => user.value?.role ?? null)

  function broadcast(message: Omit<AuthChannelMessage, 'source'>): void {
    try {
      channel?.postMessage({ ...message, source: TAB_ID })
    } catch {
      // BroadcastChannel 不可用或已被关闭时忽略，仅影响其它标签页的即时同步
    }
  }

  function setupChannel(): void {
    if (channel || typeof BroadcastChannel === 'undefined') return
    channel = new BroadcastChannel(AUTH_CHANNEL_NAME)
    channel.onmessage = (event: MessageEvent<AuthChannelMessage>) => {
      const message = event.data
      if (!message || message.source === TAB_ID) return
      if (message.type === 'logout') {
        invalidateLocal({ broadcast: false })
      } else if (message.type === 'login' || message.type === 'identity') {
        // 收到其它标签页的登录/身份变更：被动重新拉取 /me，以服务端 Cookie 会话为准
        void refreshIdentity(true, true)
      }
    }
  }

  function resetInitializing(): void {
    initializing = null
  }

  function serialize<T>(operation: () => Promise<T>): Promise<T> {
    const next = operationQueue.then(operation, operation)
    operationQueue = next.then(
      () => undefined,
      () => undefined,
    )
    return next
  }

  function captureActorId(): number | null {
    return user.value?.id ?? null
  }

  function invalidateLocal(options?: { broadcast?: boolean }): void {
    const hadIdentity = user.value !== null
    user.value = null
    initialized.value = true
    authEpoch.value += 1
    resetInitializing()
    clearLegacyAuthArtifacts()
    if (hadIdentity && options?.broadcast !== false) {
      broadcast({ type: 'logout' })
    }
  }

  async function performIdentityFetch(passive: boolean, fromBroadcast: boolean): Promise<void> {
    const epochAtStart = authEpoch.value
    const hadUser = user.value !== null
    try {
      const profile = await getCurrentUser({ passive })
      // 过期响应不得写入 user / initialized / authEpoch
      if (epochAtStart !== authEpoch.value) return
      const changed = !sameUser(user.value, profile)
      user.value = profile
      initialized.value = true
      if (changed) {
        authEpoch.value += 1
        if (!fromBroadcast) broadcast({ type: 'identity' })
      }
    } catch (error) {
      if (epochAtStart !== authEpoch.value) return
      if (errorStatus(error) === 401) {
        user.value = null
        initialized.value = true
        if (hadUser) {
          authEpoch.value += 1
          if (!fromBroadcast) broadcast({ type: 'logout' })
        }
      } else {
        // 网络错误/服务端 5xx：保留已确认身份，仅结束初始化避免路由卡死
        initialized.value = true
      }
    }
  }

  function refreshIdentity(passive = true, fromBroadcast = false): Promise<void> {
    if (!initializing) {
      const promise = performIdentityFetch(passive, fromBroadcast).finally(() => {
        if (initializing === promise) initializing = null
      })
      initializing = promise
    }
    return initializing
  }

  async function ensureInitialized(): Promise<void> {
    setupChannel()
    await refreshIdentity(false)
  }

  async function login(username: string, password: string): Promise<UserProfile> {
    setupChannel()
    return serialize(async () => {
      const response = await loginRequest({ username, password })
      const nextUser = response.user
      user.value = nextUser
      initialized.value = true
      authEpoch.value += 1
      resetInitializing()
      broadcast({ type: 'login' })
      return nextUser
    })
  }

  async function logoutServer(): Promise<void> {
    setupChannel()
    return serialize(async () => {
      let failure: unknown = null
      try {
        await logoutRequest()
      } catch (error) {
        failure = error
      } finally {
        invalidateLocal({ broadcast: false })
        broadcast({ type: 'logout' })
      }
      if (failure) throw failure
    })
  }

  async function fetchMe(): Promise<UserProfile> {
    await refreshIdentity(false)
    if (!user.value) throw new Error('尚未登录')
    return user.value
  }

  function hasRole(roles: UserProfile['role'][] | undefined): boolean {
    if (!roles || roles.length === 0) return true
    return Boolean(user.value && roles.includes(user.value.role))
  }

  function disposeChannel(): void {
    channel?.close()
    channel = null
  }

  return {
    user,
    initialized,
    authEpoch,
    isAuthenticated,
    role,
    login,
    logoutServer,
    invalidateLocal,
    fetchMe,
    ensureInitialized,
    refreshIdentity,
    captureActorId,
    hasRole,
    disposeChannel,
  }
})