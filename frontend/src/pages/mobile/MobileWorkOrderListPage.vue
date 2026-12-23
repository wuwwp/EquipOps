<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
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
  PRIORITY_LABELS,
  PRIORITY_TONES,
  WORK_ORDER_STATUS_LABELS,
  WORK_ORDER_STATUS_TONES,
} from '@/utils/labels'
import { useRouter } from 'vue-router'

interface StatusTab {
  value: '' | WorkOrderStatus
  label: string
}

const router = useRouter()
const auth = useAuthStore()

const orders = ref<Array<WorkOrderBasicFull | WorkOrderBasicStorekeeper>>([])
const total = ref(0)
const page = ref(1)
const pageSize = 15
const loading = ref(false)
const errorMessage = ref('')
const activeStatus = ref<'' | WorkOrderStatus>('')

const isTechnician = computed(() => auth.user?.role === 'technician')

const tabs = computed<StatusTab[]>(() => {
  if (isTechnician.value) {
    return [
      { value: '', label: '全部' },
      { value: 'assigned', label: '已派单' },
      { value: 'accepted', label: '已接单' },
      { value: 'in_progress', label: '维修中' },
      { value: 'paused', label: '暂停' },
      { value: 'pending_acceptance', label: '待验收' },
      { value: 'returned', label: '退回返工' },
    ]
  }
  return [
    { value: '', label: '全部' },
    { value: 'pending_dispatch', label: '待派单' },
    { value: 'assigned', label: '已派单' },
    { value: 'accepted', label: '已接单' },
    { value: 'in_progress', label: '维修中' },
    { value: 'paused', label: '暂停' },
    { value: 'pending_acceptance', label: '待验收' },
    { value: 'returned', label: '退回返工' },
    { value: 'pending_close', label: '待关单' },
    { value: 'completed', label: '已完成' },
    { value: 'cancelled', label: '已取消' },
  ]
})

function isFullOrder(order: WorkOrderBasicFull | WorkOrderBasicStorekeeper): order is WorkOrderBasicFull {
  return 'equipment_name' in order
}

async function fetchPage(reset: boolean): Promise<void> {
  if (loading.value) return
  loading.value = true
  errorMessage.value = ''
  if (reset) {
    page.value = 1
    orders.value = []
  }
  try {
    const response = await listWorkOrders({
      page: page.value,
      size: pageSize,
      status: activeStatus.value || undefined,
    })
    total.value = response.total
    orders.value = reset ? [...response.items] : [...orders.value, ...response.items]
  } catch (error) {
    errorMessage.value = normalizeApiError(error).message
  } finally {
    loading.value = false
  }
}

function selectTab(value: '' | WorkOrderStatus): void {
  if (activeStatus.value === value && orders.value.length > 0) return
  activeStatus.value = value
  void fetchPage(true)
}

function loadMore(): void {
  page.value += 1
  void fetchPage(false)
}

function openOrder(order: WorkOrderBasicFull | WorkOrderBasicStorekeeper): void {
  router.push({ name: 'mobile-work-order-detail', params: { id: order.id } })
}

onMounted(() => fetchPage(true))
</script>

<template>
  <div class="mobile-page list-page">
    <div class="status-tabs" role="tablist" aria-label="按状态筛选工单">
      <button
        v-for="tab in tabs"
        :key="tab.value || 'all'"
        type="button"
        role="tab"
        class="status-tab"
        :class="{ active: activeStatus === tab.value }"
        :aria-selected="activeStatus === tab.value"
        @click="selectTab(tab.value)"
      >
        {{ tab.label }}
      </button>
    </div>

    <div class="list-meta">
      <span>共 {{ total }} 张工单</span>
      <button type="button" class="text-btn" :disabled="loading" @click="fetchPage(true)">刷新</button>
    </div>

    <div v-if="errorMessage" class="mobile-error" role="alert">
      {{ errorMessage }}
      <el-button text type="primary" @click="fetchPage(orders.length === 0)">重试</el-button>
    </div>

    <div v-loading="loading && orders.length === 0" class="order-cards">
      <button
        v-for="order in orders"
        :key="order.id"
        type="button"
        class="order-card mobile-card"
        @click="openOrder(order)"
      >
        <div class="card-top">
          <span class="mono-num order-no">{{ order.order_no }}</span>
          <StatusPill
            :label="WORK_ORDER_STATUS_LABELS[order.status]"
            :tone="WORK_ORDER_STATUS_TONES[order.status]"
          />
        </div>
        <div class="card-title">
          {{ isFullOrder(order) ? (order.title || order.fault_type_name || order.fault_type_code) : order.fault_type_code }}
        </div>
        <div class="card-meta">
          <span class="mono-num">{{ order.equipment_asset_code }}</span>
          <template v-if="isFullOrder(order) && order.equipment_name">
            <span> · {{ order.equipment_name }}</span>
          </template>
        </div>
        <div class="card-foot">
          <div class="badges">
            <StatusPill
              v-if="isFullOrder(order) && order.priority"
              :label="PRIORITY_LABELS[order.priority]"
              :tone="PRIORITY_TONES[order.priority]"
            />
            <StatusPill v-if="isFullOrder(order) && order.is_downtime" label="停机" tone="danger" />
          </div>
          <span class="time">{{ formatDateTime(order.created_at) }}</span>
        </div>
      </button>

      <div v-if="!loading && orders.length === 0" class="mobile-card mobile-empty">
        {{ activeStatus ? `没有「${WORK_ORDER_STATUS_LABELS[activeStatus]}」状态的工单。` : '当前没有可见工单。' }}
      </div>
    </div>

    <div v-if="orders.length < total" class="load-more">
      <el-button size="large" :loading="loading" @click="loadMore">加载更多（{{ orders.length }} / {{ total }}）</el-button>
    </div>
  </div>
</template>

<style scoped>
.list-page {
  padding-top: 0;
  gap: 10px;
}

.status-tabs {
  position: sticky;
  top: 50px;
  z-index: 10;
  display: flex;
  gap: 6px;
  overflow-x: auto;
  margin: 0 -12px;
  padding: 10px 12px;
  background: rgba(241, 244, 240, 0.96);
  backdrop-filter: blur(6px);
  scrollbar-width: none;
}

.status-tabs::-webkit-scrollbar {
  display: none;
}

.status-tab {
  flex-shrink: 0;
  min-height: 32px;
  padding: 5px 12px;
  border: 1px solid var(--eq-line);
  border-radius: 16px;
  background: var(--eq-panel);
  color: var(--eq-ink-soft);
  font-size: 12px;
  cursor: pointer;
}

.status-tab.active {
  background: var(--eq-primary);
  border-color: var(--eq-primary);
  color: #ffffff;
  font-weight: 600;
}

.list-meta {
  display: flex;
  justify-content: space-between;
  align-items: center;
  color: var(--eq-muted);
  font-size: 12px;
  padding: 0 2px;
}

.text-btn {
  border: 0;
  background: transparent;
  color: var(--eq-primary);
  font-size: 12px;
  cursor: pointer;
}

.order-cards {
  display: grid;
  gap: 10px;
  min-height: 80px;
}

.order-card {
  display: block;
  width: 100%;
  padding: 13px 14px;
  text-align: left;
  color: inherit;
  cursor: pointer;
  border-left: 3px solid var(--eq-primary);
}

.card-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}

.order-no {
  font-size: 12px;
  font-weight: 700;
  color: var(--eq-primary);
}

.card-title {
  margin-top: 7px;
  font-size: 15px;
  font-weight: 600;
  line-height: 1.4;
}

.card-meta {
  margin-top: 4px;
  color: var(--eq-muted);
  font-size: 12px;
}

.card-foot {
  margin-top: 9px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}

.badges {
  display: flex;
  gap: 6px;
  flex-wrap: wrap;
}

.time {
  color: var(--eq-muted);
  font-size: 11px;
  white-space: nowrap;
}

.load-more {
  display: flex;
  justify-content: center;
  padding-top: 4px;
}

.load-more .el-button {
  width: 100%;
}
</style>