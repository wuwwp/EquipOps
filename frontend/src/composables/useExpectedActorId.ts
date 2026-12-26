import { getActivePinia } from 'pinia'
import { useAuthStore } from '@/stores/auth'

/**
 * 在页面/组件初始化时捕获预期登录用户 ID，并透传到业务写请求的 X-EquipOps-Actor-Id。
 * 页面持有旧身份而 Cookie 已切换时，服务端会以 ACTOR_MISMATCH 拒绝。
 */
export function useExpectedActorId(): number | null {
  if (!getActivePinia()) return null
  try {
    const auth = useAuthStore()
    return auth.captureActorId()
  } catch {
    return null
  }
}