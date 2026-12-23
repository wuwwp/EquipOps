import { defineStore } from 'pinia'
import { computed, ref } from 'vue'
import { getCurrentUser, login as loginRequest } from '@/api/endpoints'
import type { UserProfile } from '@/api/types'
import { clearStoredToken, getStoredToken, setStoredToken } from '@/utils/session'

export const useAuthStore = defineStore('auth', () => {
  const token = ref<string | null>(getStoredToken())
  const user = ref<UserProfile | null>(null)
  const initialized = ref(false)
  let initializing: Promise<void> | null = null

  const isAuthenticated = computed(() => Boolean(token.value && user.value))
  const role = computed(() => user.value?.role ?? null)

  async function login(username: string, password: string): Promise<UserProfile> {
    const response = await loginRequest({ username, password })
    setStoredToken(response.access_token)
    token.value = response.access_token
    user.value = response.user
    initialized.value = true
    return response.user
  }

  function logout(): void {
    clearStoredToken()
    token.value = null
    user.value = null
    initialized.value = true
  }

  async function fetchMe(): Promise<UserProfile> {
    if (!token.value) throw new Error('尚未登录')
    const profile = await getCurrentUser()
    user.value = profile
    initialized.value = true
    return profile
  }

  async function ensureInitialized(): Promise<void> {
    if (initialized.value) return
    if (!token.value) {
      initialized.value = true
      return
    }
    if (!initializing) {
      initializing = fetchMe()
        .then(() => undefined)
        .catch(() => {
          logout()
        })
        .finally(() => {
          initializing = null
        })
    }
    await initializing
  }

  function hasRole(roles: UserProfile['role'][] | undefined): boolean {
    if (!roles || roles.length === 0) return true
    return Boolean(user.value && roles.includes(user.value.role))
  }

  return {
    token,
    user,
    initialized,
    isAuthenticated,
    role,
    login,
    logout,
    fetchMe,
    ensureInitialized,
    hasRole,
  }
})