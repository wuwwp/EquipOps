import { createApp } from 'vue'
import { createPinia } from 'pinia'
import ElementPlus, { ElMessage } from 'element-plus'
import zhCn from 'element-plus/es/locale/lang/zh-cn'
import Vant from 'vant'
import 'element-plus/dist/index.css'
import 'vant/lib/index.css'
import './styles/tokens.css'
import './styles/base.css'
import './styles/layout.css'
import App from './App.vue'
import router from './router'
import {
  normalizeApiError,
  setActorIdProvider,
  setCsrfInvalidHandler,
  setUnauthorizedHandler,
} from './api/client'
import { useAuthStore } from './stores/auth'
import { clearLegacyAuthArtifacts } from './utils/session'

clearLegacyAuthArtifacts()

const app = createApp(App)
const pinia = createPinia()

app.use(pinia)
app.use(router)
app.use(ElementPlus, { locale: zhCn })
app.use(Vant)

const auth = useAuthStore(pinia)

setActorIdProvider(() => auth.captureActorId())

setUnauthorizedHandler(() => {
  auth.invalidateLocal()
  const current = router.currentRoute.value
  if (current.path !== '/login') {
    router.replace({ path: '/login', query: { redirect: current.fullPath } })
  }
})

setCsrfInvalidHandler(() => {
  void auth.refreshIdentity(true)
  ElMessage.warning('页面安全令牌已刷新，请重试本次操作')
})

function recheckIdentityOnForeground(): void {
  if (document.visibilityState === 'hidden') return
  if (!auth.user) return
  void auth.refreshIdentity(true).then(() => {
    if (!auth.user) {
      const current = router.currentRoute.value
      if (current.path !== '/login') {
        router.replace({ path: '/login', query: { redirect: current.fullPath } })
      }
    }
  })
}

window.addEventListener('focus', recheckIdentityOnForeground)
document.addEventListener('visibilitychange', () => {
  if (document.visibilityState === 'visible') recheckIdentityOnForeground()
})

// 兜底：若全局 401 处理漏掉（例如并发请求中先有 401），统一提示后跳转
window.addEventListener('unhandledrejection', (event) => {
  const normalized = normalizeApiError(event.reason)
  if (normalized.status === 401 && router.currentRoute.value.path !== '/login') {
    event.preventDefault()
    auth.invalidateLocal()
    const current = router.currentRoute.value
    router.replace({ path: '/login', query: { redirect: current.fullPath } })
  }
})

app.mount('#app')