<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { listWorkOrders } from '@/api/endpoints'
import { normalizeApiError } from '@/api/client'
import type {
  WorkOrderBasicFull,
  WorkOrderBasicStorekeeper,
  WorkOrderStatus,
} from '@/api/types'
import StatusPill from '@/components/StatusPill.vue'
import { useAuthStore } from '@/stores/auth'
import { formatDateTime } from '@/utils/format'
import {
  ROLE_LABELS,
  WORK_ORDER_STATUS_LABELS,
  WORK_ORDER_STATUS_TONES,
} from '@/utils/labels'

const router = useRouter()
const auth = useAuthStore()

const orders = ref<Array<WorkOrderBasicFull | WorkOrderBasicStorekeeper>>([])
const total = ref(0)
const loading = ref(false)
const errorMessage = ref('')
const scanDialogOpen = ref(false)
const scanToken = ref('')

const isOperator = computed(() => auth.user?.role === 'operator')
const isTechnician = computed(() => auth.user?.role === 'technician')

function isFullOrder(order: WorkOrderBasicFull | WorkOrderBasicStorekeeper): order is WorkOrderBasicFull {
  return 'equipment_name' in order
}

function countStatus(status: WorkOrderStatus): number {
  return orders.value.filter((order) => order.status === status).length
}

const openCount = computed(
  () => orders.value.filter((order) => order.status !== 'completed' && order.status !== 'cancelled').length,
)

const statCards = computed(() => {
  if (isOperator.value) {
    return [
      { label: '待派单', value: countStatus('pending_dispatch'), tone: 'warning' as const },
      { label: '处理中', value: countStatus('in_progress'), tone: 'active' as const },
      { label: '待验收', value: countStatus('pending_acceptance'), tone: 'info' as const },
      { label: '退回返工', value: countStatus('returned'), tone: 'danger' as const },
    ]
  }
  return [
    { label: '待接单', value: countStatus('assigned'), tone: 'info' as const },
    { label: '维修中', value: countStatus('in_progress'), tone: 'active' as const },
    { label: '暂停等备件', value: countStatus('paused'), tone: 'warning' as const },
    { label: '退回返工', value: countStatus('returned'), tone: 'danger' as const },
  ]
})

const priorityRank: Record<WorkOrderStatus, number> = {
  returned: 1,
  assigned: 2,
  paused: 3,
  in_progress: 4,
  pending_acceptance: 5,
  accepted: 6,
  pending_dispatch: 7,
  pending_close: 8,
  completed: 9,
  cancelled: 10,
}

const featuredOrders = computed(() =>
  [...orders.value]
    .sort((a, b) => priorityRank[a.status] - priorityRank[b.status])
    .slice(0, 5),
)

async function load(): Promise<void> {
  loading.value = true
  errorMessage.value = ''
  try {
    const response = await listWorkOrders({ page: 1, size: 50 })
    orders.value = [...response.items]
    total.value = response.total
  } catch (error) {
    errorMessage.value = normalizeApiError(error).message
  } finally {
    loading.value = false
  }
}

function submitScan(): void {
  const token = scanToken.value.trim()
  if (!token) {
    ElMessage.warning('请输入设备二维码令牌')
    return
  }
  scanDialogOpen.value = false
  router.push({ name: 'scan', params: { token } })
}

onMounted(load)
</script>

<template>
  <div class="mobile-page">
    <section class="home-hero">
      <div class="hero-kicker">{{ isOperator ? 'OPERATOR DESK' : 'MAINTENANCE DESK' }}</div>
      <h1>{{ auth.user?.display_name || '现场人员' }}，{{ isOperator ? '今天要报修什么？' : '准备处理哪张工单？' }}</h1>
      <p>
        {{ auth.user ? ROLE_LABELS[auth.user.role] : '' }}
        <template v-if="auth.user?.workshop"> · {{ auth.user.workshop }}</template>
        · 当前可见开放工单 {{ openCount }} 张
      </p>
    </section>

    <div v-if="errorMessage" class="mobile-error" role="alert">
      {{ errorMessage }}
      <el-button text type="primary" @click="load">重试</el-button>
    </div>

    <template v-if="isOperator">
      <div class="quick-grid">
        <button type="button" class="quick-action quick-scan" @click="scanDialogOpen = true">
          <span class="quick-code">SCAN</span>
          <strong>扫码报修</strong>
          <span>输入设备二维码令牌，查看设备并报修</span>
        </button>
        <router-link class="quick-action" :to="{ name: 'mobile-report' }">
          <span class="quick-code">NEW</span>
          <strong>手工报修</strong>
          <span>选择设备和标准故障类型提交工单</span>
        </router-link>
      </div>
    </template>

    <template v-else-if="isTechnician">
      <router-link class="tech-banner" :to="{ name: 'mobile-work-orders' }">
        <div>
          <strong>进入我的工单队列</strong>
          <span>按状态查看已派单、维修中、暂停与返工工单</span>
        </div>
        <span class="arrow" aria-hidden="true">→</span>
      </router-link>
    </template>

    <section class="stat-grid" aria-label="工单状态概览">
      <div v-for="card in statCards" :key="card.label" class="stat-card" :data-tone="card.tone">
        <span>{{ card.label }}</span>
        <strong class="mono-num">{{ card.value }}</strong>
      </div>
    </section>

    <section class="mobile-card">
      <div class="mobile-card-head">
        <h2>{{ isOperator ? '最近工单进度' : '优先处理' }}</h2>
        <div class="head-right">
          <span class="meta">共 {{ total }} 张</span>
          <button type="button" class="text-btn" :disabled="loading" @click="load">刷新</button>
        </div>
      </div>
      <div v-loading="loading" class="order-list">
        <router-link
          v-for="order in featuredOrders"
          :key="order.id"
          class="order-row"
          :to="{ name: 'mobile-work-order-detail', params: { id: order.id } }"
        >
          <div class="order-main">
            <div class="order-top">
              <span class="mono-num order-no">{{ order.order_no }}</span>
              <StatusPill
                :label="WORK_ORDER_STATUS_LABELS[order.status]"
                :tone="WORK_ORDER_STATUS_TONES[order.status]"
              />
            </div>
            <div class="order-title">
              {{ isFullOrder(order) ? (order.title || order.fault_type_name || order.fault_type_code) : order.fault_type_code }}
            </div>
            <div class="order-meta">
              <span class="mono-num">{{ order.equipment_asset_code }}</span>
              <template v-if="isFullOrder(order) && order.equipment_name">
                <span> · {{ order.equipment_name }}</span>
              </template>
              <span> · {{ formatDateTime(order.created_at) }}</span>
            </div>
          </div>
        </router-link>
        <div v-if="!loading && featuredOrders.length === 0" class="mobile-empty">
          {{ isOperator ? '当前没有可见工单，点击上方入口发起报修。' : '当前没有分配给你的工单。' }}
        </div>
      </div>
    </section>

    <p v-if="total > 50" class="mobile-hint">统计基于最近 50 条工单；完整列表请进入「我的工单」。</p>

    <el-dialog v-model="scanDialogOpen" title="扫码报修" width="90%">
      <p class="mobile-hint" style="margin-bottom: 10px">
        输入设备铭牌或二维码上的令牌，系统会解析设备并带你进入报修页。
      </p>
      <el-input
        v-model="scanToken"
        size="large"
        placeholder="设备二维码令牌"
        clearable
        @keyup.enter="submitScan"
      />
      <template #footer>
        <el-button size="large" @click="scanDialogOpen = false">取消</el-button>
        <el-button size="large" type="primary" @click="submitScan">查询设备</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.home-hero {
  padding: 18px 16px;
  border-radius: var(--eq-radius);
  background:
    linear-gradient(120deg, rgba(216, 138, 0, 0.16), transparent 55%),
    var(--eq-ink);
  color: #f5faf8;
}

.hero-kicker {
  font-family: var(--eq-font-num);
  font-size: 11px;
  letter-spacing: 0.14em;
  color: var(--eq-amber);
  margin-bottom: 8px;
}

.home-hero h1 {
  font-size: 20px;
  line-height: 1.35;
  letter-spacing: -0.01em;
}

.home-hero p {
  margin-top: 8px;
  color: #c4d2cf;
  font-size: 12px;
}

.quick-grid {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 10px;
}

.quick-action {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 14px 12px;
  border: 1px solid var(--eq-line);
  border-radius: var(--eq-radius);
  background: var(--eq-panel);
  box-shadow: var(--eq-shadow-soft);
  color: var(--eq-ink);
  text-align: left;
  cursor: pointer;
}

.quick-action strong {
  font-size: 15px;
}

.quick-action > span:last-child {
  color: var(--eq-muted);
  font-size: 11px;
  line-height: 1.5;
}

.quick-code {
  font-family: var(--eq-font-num);
  font-size: 11px;
  font-weight: 700;
  color: var(--eq-primary);
  letter-spacing: 0.08em;
}

.quick-scan {
  border-color: #b8d5d7;
  background: #eef6f5;
}

.quick-scan .quick-code {
  color: var(--eq-amber);
}

.tech-banner {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 14px;
  border-radius: var(--eq-radius);
  background: var(--eq-primary);
  color: #f6fbfa;
}

.tech-banner strong {
  display: block;
  font-size: 15px;
}

.tech-banner span {
  display: block;
  margin-top: 2px;
  font-size: 11px;
  color: #d4e7e5;
}

.tech-banner .arrow {
  font-size: 20px;
  color: var(--eq-amber);
}

.stat-grid {
  display: grid;
  grid-template-columns: repeat(4, 1fr);
  gap: 8px;
}

.stat-card {
  padding: 10px 9px;
  border: 1px solid var(--eq-line);
  border-radius: var(--eq-radius);
  background: var(--eq-panel);
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.stat-card span {
  font-size: 11px;
  color: var(--eq-muted);
  line-height: 1.3;
}

.stat-card strong {
  font-size: 22px;
  line-height: 1;
}

.stat-card[data-tone='warning'] strong { color: #9a6300; }
.stat-card[data-tone='active'] strong { color: var(--eq-primary); }
.stat-card[data-tone='info'] strong { color: var(--eq-blue); }
.stat-card[data-tone='danger'] strong { color: var(--eq-red); }

.head-right {
  display: flex;
  align-items: center;
  gap: 8px;
}

.text-btn {
  border: 0;
  background: transparent;
  color: var(--eq-primary);
  font-size: 12px;
  cursor: pointer;
}

.order-list {
  min-height: 60px;
}

.order-row {
  display: block;
  padding: 12px 14px;
  border-bottom: 1px solid var(--eq-line);
}

.order-row:last-child {
  border-bottom: 0;
}

.order-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.order-no {
  font-size: 12px;
  font-weight: 700;
  color: var(--eq-primary);
}

.order-title {
  margin-top: 5px;
  font-size: 14px;
  font-weight: 600;
}

.order-meta {
  margin-top: 4px;
  color: var(--eq-muted);
  font-size: 11px;
  overflow-wrap: anywhere;
}

@media (max-width: 360px) {
  .stat-grid {
    grid-template-columns: repeat(2, 1fr);
  }
}
</style>