<script setup lang="ts">
import { computed, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { useAuthStore } from '@/stores/auth'
import { ROLE_LABELS } from '@/utils/labels'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()
const loggingOut = ref(false)

const pageTitle = computed(() => String(route.meta.title || '现场工作台'))
const roleLabel = computed(() => (auth.user ? ROLE_LABELS[auth.user.role] : ''))
const tabs = computed(() => {
  if (auth.user?.role === 'operator') {
    return [
      { to: '/m/home', label: '现场首页', glyph: '⌂' },
      { to: '/m/report', label: '设备报修', glyph: '＋' },
      { to: '/m/work-orders', label: '我的工单', glyph: '≡' },
    ]
  }
  return [
    { to: '/m/home', label: '维修台', glyph: '⌂' },
    { to: '/m/work-orders', label: '我的工单', glyph: '≡' },
  ]
})

async function logout(): Promise<void> {
  if (loggingOut.value) return
  loggingOut.value = true
  try {
    await auth.logoutServer()
  } catch {
    ElMessage.warning('退出请求失败，已清理本地登录状态，请重新登录')
  } finally {
    loggingOut.value = false
    await router.replace('/login')
  }
}
</script>

<template>
  <div class="mobile-shell">
    <header class="mobile-topbar">
      <div class="mobile-topbar-title">{{ pageTitle }}</div>
      <div class="mobile-topbar-meta">
        <span v-if="auth.user">{{ auth.user.display_name }} · {{ roleLabel }}</span>
        <button class="mobile-topbar-link" type="button" @click="logout">退出</button>
      </div>
    </header>
    <main>
      <router-view />
    </main>
    <nav class="mobile-tabbar" aria-label="现场端导航">
      <router-link v-for="tab in tabs" :key="tab.to" :to="tab.to" class="mobile-tab">
        <span class="tab-glyph" aria-hidden="true">{{ tab.glyph }}</span>
        <span>{{ tab.label }}</span>
      </router-link>
    </nav>
  </div>
</template>