import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { useAuthStore } from '@/stores/auth'
import { clearLegacyAuthArtifacts } from '@/utils/session'
import type { UserProfile } from '@/api/types'

const mocks = vi.hoisted(() => ({
  getCurrentUser: vi.fn(),
  login: vi.fn(),
  logout: vi.fn(),
}))

vi.mock('@/api/endpoints', () => ({
  getCurrentUser: mocks.getCurrentUser,
  login: mocks.login,
  logout: mocks.logout,
}))

function user(id: number, username: string, role: UserProfile['role'] = 'operator', workshop = 'workshop-a'): UserProfile {
  return {
    id,
    username,
    display_name: `${username}-display`,
    role,
    workshop,
    enabled: true,
  } as UserProfile
}

function deferred<T>() {
  let resolve!: (value: T) => void
  let reject!: (reason?: unknown) => void
  const promise = new Promise<T>((res, rej) => {
    resolve = res
    reject = rej
  })
  return { promise, resolve, reject }
}

async function flush(): Promise<void> {
  await Promise.resolve()
  await Promise.resolve()
  await Promise.resolve()
}

describe('auth store 会话生命周期', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    mocks.getCurrentUser.mockReset()
    mocks.login.mockReset()
    mocks.logout.mockReset()
    window.sessionStorage.clear()
    window.localStorage.clear()
  })

  afterEach(() => {
    useAuthStore().disposeChannel()
  })

  it('不保存 token 字段；清理旧 equipops.token 且保留扫码等业务存储', () => {
    window.sessionStorage.setItem('equipops.token', 'legacy-jwt')
    window.localStorage.setItem('equipops.token', 'legacy-jwt')
    window.sessionStorage.setItem('equipops.qr_token', 'qr-123')
    clearLegacyAuthArtifacts()
    expect(window.sessionStorage.getItem('equipops.token')).toBeNull()
    expect(window.localStorage.getItem('equipops.token')).toBeNull()
    expect(window.sessionStorage.getItem('equipops.qr_token')).toBe('qr-123')

    const auth = useAuthStore()
    expect('token' in auth).toBe(false)
    expect(auth.user).toBeNull()
    expect(auth.isAuthenticated).toBe(false)
  })

  it('ensureInitialized 始终调用 /me，并发去重；成功后写 user/initialized/authEpoch', async () => {
    const pending = deferred<UserProfile>()
    mocks.getCurrentUser.mockReturnValueOnce(pending.promise)
    const auth = useAuthStore()
    const first = auth.ensureInitialized()
    const second = auth.ensureInitialized()
    expect(mocks.getCurrentUser).toHaveBeenCalledTimes(1)
    pending.resolve(user(1, 'operator1'))
    await Promise.all([first, second])
    expect(auth.user?.id).toBe(1)
    expect(auth.initialized).toBe(true)
    const epochAfterFirst = auth.authEpoch
    expect(epochAfterFirst).toBeGreaterThan(0)

    mocks.getCurrentUser.mockResolvedValueOnce(user(1, 'operator1'))
    await auth.ensureInitialized()
    expect(mocks.getCurrentUser).toHaveBeenCalledTimes(2)
    expect(auth.authEpoch).toBe(epochAfterFirst)
  })

  it('/me 401 保持未登录并标记 initialized；网络失败也标记 initialized 且保留已有身份', async () => {
    mocks.getCurrentUser.mockRejectedValueOnce({ response: { status: 401 } })
    const auth = useAuthStore()
    await expect(auth.ensureInitialized()).resolves.toBeUndefined()
    expect(auth.user).toBeNull()
    expect(auth.initialized).toBe(true)

    mocks.getCurrentUser.mockResolvedValueOnce(user(2, 'technician1', 'technician'))
    await auth.ensureInitialized()
    expect(auth.user?.id).toBe(2)
    mocks.getCurrentUser.mockRejectedValueOnce(new Error('network down'))
    await auth.ensureInitialized()
    expect(auth.user?.id).toBe(2)
  })

  it('登录写 user 并递增 authEpoch，不写任何 token 存储', async () => {
    mocks.login.mockResolvedValueOnce({ user: user(3, 'supervisor1', 'supervisor') })
    const auth = useAuthStore()
    const before = auth.authEpoch
    const loggedIn = await auth.login('supervisor1', 'password123')
    expect(loggedIn.id).toBe(3)
    expect(auth.user?.id).toBe(3)
    expect(auth.authEpoch).toBe(before + 1)
    expect(window.sessionStorage.length).toBe(0)
    expect(window.localStorage.length).toBe(0)
  })

  it('登录响应早于旧 /me 迟到响应时，旧响应不得覆盖新身份', async () => {
    const slowMe = deferred<UserProfile>()
    mocks.getCurrentUser.mockReturnValueOnce(slowMe.promise)
    mocks.login.mockResolvedValueOnce({ user: user(4, 'storekeeper1', 'storekeeper') })
    const auth = useAuthStore()
    const initPromise = auth.ensureInitialized()
    await flush()
    await auth.login('storekeeper1', 'password123')
    expect(auth.user?.id).toBe(4)
    slowMe.resolve(user(1, 'operator1'))
    await initPromise
    expect(auth.user?.id).toBe(4)
  })

  it('logoutServer 先调服务端登出，成功后清本地；失败也清本地并抛出错误', async () => {
    mocks.getCurrentUser.mockResolvedValueOnce(user(5, 'operator1'))
    const auth = useAuthStore()
    await auth.ensureInitialized()
    mocks.logout.mockResolvedValueOnce(undefined)
    await auth.logoutServer()
    expect(mocks.logout).toHaveBeenCalledTimes(1)
    expect(auth.user).toBeNull()
    expect(auth.initialized).toBe(true)

    mocks.getCurrentUser.mockResolvedValueOnce(user(6, 'operator1'))
    await auth.ensureInitialized()
    mocks.logout.mockRejectedValueOnce(new Error('logout failed'))
    await expect(auth.logoutServer()).rejects.toThrow('logout failed')
    expect(auth.user).toBeNull()
  })

  it('invalidateLocal 只清本地且递增 epoch，不调用服务端登出', async () => {
    mocks.getCurrentUser.mockResolvedValueOnce(user(7, 'operator1'))
    const auth = useAuthStore()
    await auth.ensureInitialized()
    const epochBefore = auth.authEpoch
    auth.invalidateLocal()
    expect(auth.user).toBeNull()
    expect(auth.authEpoch).toBe(epochBefore + 1)
    expect(mocks.logout).not.toHaveBeenCalled()
  })
})