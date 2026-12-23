import { createRouter, createWebHistory } from 'vue-router'
import { useAuthStore } from '@/stores/auth'
import { ROLE_HOME } from '@/utils/labels'
import DesktopLayout from '@/layouts/DesktopLayout.vue'
import MobileLayout from '@/layouts/MobileLayout.vue'
import LoginPage from '@/pages/auth/LoginPage.vue'
import ForbiddenPage from '@/pages/auth/ForbiddenPage.vue'
import NotFoundPage from '@/pages/auth/NotFoundPage.vue'
import HomeRedirect from '@/pages/HomeRedirect.vue'
import DashboardPage from '@/pages/desktop/DashboardPage.vue'
import EquipmentListPage from '@/pages/desktop/EquipmentListPage.vue'
import EquipmentDetailPage from '@/pages/desktop/EquipmentDetailPage.vue'
import WorkOrderListPage from '@/pages/desktop/WorkOrderListPage.vue'
import WorkOrderDetailPage from '@/pages/desktop/WorkOrderDetailPage.vue'
import SparePartsPage from '@/pages/desktop/SparePartsPage.vue'
import AnalyticsPage from '@/pages/desktop/AnalyticsPage.vue'
import AuditLogsPage from '@/pages/desktop/AuditLogsPage.vue'
import MobileHomePage from '@/pages/mobile/MobileHomePage.vue'
import MobileWorkOrderListPage from '@/pages/mobile/MobileWorkOrderListPage.vue'
import MobileWorkOrderDetailPage from '@/pages/mobile/MobileWorkOrderDetailPage.vue'
import MobileReportPage from '@/pages/mobile/MobileReportPage.vue'
import MobileAcceptancePage from '@/pages/mobile/MobileAcceptancePage.vue'
import ScanPage from '@/pages/ScanPage.vue'

const router = createRouter({
  history: createWebHistory(),
  scrollBehavior: () => ({ top: 0 }),
  routes: [
    {
      path: '/login',
      name: 'login',
      component: LoginPage,
      meta: { title: '登录', requiresAuth: false },
    },
    {
      path: '/',
      component: DesktopLayout,
      meta: { requiresAuth: true },
      children: [
        { path: '', name: 'home', component: HomeRedirect, meta: { title: '工作区' } },
        { path: 'dashboard', name: 'dashboard', component: DashboardPage, meta: { title: '工厂设备监控大屏' } },
        { path: 'equipment', name: 'equipment-list', component: EquipmentListPage, meta: { title: '设备台账' } },
        { path: 'equipment/:id', name: 'equipment-detail', component: EquipmentDetailPage, meta: { title: '设备详情' } },
        { path: 'work-orders', name: 'work-orders', component: WorkOrderListPage, meta: { title: '工单管理' } },
        { path: 'work-orders/:id', name: 'work-order-detail', component: WorkOrderDetailPage, meta: { title: '工单详情' } },
        { path: 'spare-parts', name: 'spare-parts', component: SparePartsPage, meta: { title: '备件管理', roles: ['storekeeper', 'supervisor'] } },
        { path: 'analytics', name: 'analytics', component: AnalyticsPage, meta: { title: '运维分析', roles: ['supervisor'] } },
        { path: 'audit-logs', name: 'audit-logs', component: AuditLogsPage, meta: { title: '审计日志', roles: ['supervisor'] } },
      ],
    },
    {
      path: '/m',
      component: MobileLayout,
      meta: { requiresAuth: true, roles: ['operator', 'technician'] },
      children: [
        { path: '', redirect: '/m/home' },
        { path: 'home', name: 'mobile-home', component: MobileHomePage, meta: { title: '现场工作台' } },
        { path: 'work-orders', name: 'mobile-work-orders', component: MobileWorkOrderListPage, meta: { title: '我的工单' } },
        { path: 'work-orders/:id', name: 'mobile-work-order-detail', component: MobileWorkOrderDetailPage, meta: { title: '工单详情' } },
        { path: 'report', name: 'mobile-report', component: MobileReportPage, meta: { title: '设备报修' } },
        { path: 'repair', redirect: '/m/home' },
        { path: 'acceptance/:id', name: 'mobile-acceptance', component: MobileWorkOrderDetailPage, meta: { title: '验收操作' } },
      ],
    },
    {
      path: '/scan/:token',
      name: 'scan',
      component: ScanPage,
      meta: { requiresAuth: true, title: '扫码解析' },
    },
    {
      path: '/forbidden',
      name: 'forbidden',
      component: ForbiddenPage,
      meta: { title: '无权限', requiresAuth: true },
    },
    {
      path: '/:pathMatch(.*)*',
      name: 'not-found',
      component: NotFoundPage,
      meta: { title: '页面不存在', requiresAuth: false },
    },
  ],
})

router.beforeEach(async (to) => {
  const auth = useAuthStore()
  const requiresAuth = to.meta.requiresAuth !== false

  if (requiresAuth) {
    if (!auth.token) {
      return { path: '/login', query: { redirect: to.fullPath } }
    }
    await auth.ensureInitialized()
    if (!auth.user) {
      return { path: '/login', query: { redirect: to.fullPath } }
    }
    const roles = to.meta.roles
    if (roles && roles.length > 0 && !roles.includes(auth.user.role)) {
      return '/forbidden'
    }
  }

  if (to.path === '/login' && auth.token) {
    await auth.ensureInitialized()
    if (auth.user) return ROLE_HOME[auth.user.role]
  }

  return true
})

export default router