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

const navItems = computed(() => {
  const role = auth.user?.role
  const items = [
    { to: '/dashboard', label: '监控大屏', code: '01', roles: ['operator', 'technician', 'supervisor', 'storekeeper'] },
    { to: '/equipment', label: '设备台账', code: '02', roles: ['operator', 'technician', 'supervisor', 'storekeeper'] },
    { to: '/work-orders', label: '工单管理', code: '03', roles: ['operator', 'technician', 'supervisor', 'storekeeper'] },
    { to: '/spare-parts', label: '备件管理', code: '04', roles: ['supervisor', 'storekeeper'] },
    { to: '/analytics', label: '运维分析', code: '05', roles: ['supervisor'] },
    { to: '/audit-logs', label: '审计日志', code: '06', roles: ['supervisor'] },
  ]
  return items.filter((item) => !role || item.roles.includes(role))
})

const pageTitle = computed(() => String(route.meta.title || '设备运维工作台'))
const roleLabel = computed(() => (auth.user ? ROLE_LABELS[auth.user.role] : ''))
const facilityLabel = computed(() => (auth.user?.workshop ? `车间 ${auth.user.workshop}` : '全厂视图'))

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
  <div class="desktop-shell">
    <aside class="desktop-aside">
      <div class="brand-block">
        <div class="brand-mark">
          <span class="brand-badge">EQ</span>
          <div>
            <div class="brand-name">EQUIP OPS</div>
            <div class="brand-sub">设备故障应急台</div>
          </div>
        </div>
      </div>

      <nav class="aside-nav" aria-label="主导航">
        <div class="aside-nav-label">工作区</div>
        <router-link v-for="item in navItems" :key="item.to" class="nav-item" :to="item.to">
          <span class="nav-icon mono-num" aria-hidden="true">{{ item.code }}</span>
          <span>{{ item.label }}</span>
        </router-link>
      </nav>

      <div class="aside-foot">
        <strong>{{ facilityLabel }}</strong>
        <span>核心闭环 · 第一阶段</span>
      </div>
    </aside>

    <div class="desktop-main">
      <header class="desktop-topbar">
        <div class="topbar-title">
          <strong>{{ pageTitle }}</strong>
          <span>设备运维工作台 / {{ facilityLabel }}</span>
        </div>
        <div class="topbar-right">
          <div v-if="auth.user" class="user-chip">
            <div>
              <div class="user-name">{{ auth.user.display_name }}</div>
              <div class="user-role">{{ roleLabel }} · {{ auth.user.username }}</div>
            </div>
          </div>
          <el-button text size="small" @click="logout">退出</el-button>
        </div>
      </header>
      <main class="desktop-content">
        <router-view />
      </main>
    </div>
  </div>
</template>