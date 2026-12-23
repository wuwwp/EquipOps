<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { scanQrToken } from '@/api/endpoints'
import { normalizeApiError } from '@/api/client'
import type { ScanResponse } from '@/api/types'
import StatusPill from '@/components/StatusPill.vue'
import { useAuthStore } from '@/stores/auth'
import { formatDateTime } from '@/utils/format'
import {
  CRITICALITY_LABELS,
  EQUIPMENT_STATUS_LABELS,
  EQUIPMENT_STATUS_TONES,
  ROLE_HOME,
  WORK_ORDER_STATUS_LABELS,
  WORK_ORDER_STATUS_TONES,
} from '@/utils/labels'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()

const result = ref<ScanResponse | null>(null)
const loading = ref(false)
const errorMessage = ref('')
const tokenInput = ref('')

const token = computed(() => String(route.params.token || '').trim())
const isMobileRole = computed(() => auth.user?.role === 'operator' || auth.user?.role === 'technician')

async function load(): Promise<void> {
  if (!token.value) {
    errorMessage.value = '缺少设备二维码令牌。'
    return
  }
  loading.value = true
  errorMessage.value = ''
  result.value = null
  try {
    result.value = await scanQrToken(token.value)
  } catch (error) {
    errorMessage.value = normalizeApiError(error).message
  } finally {
    loading.value = false
  }
}

async function submitToken(): Promise<void> {
  const next = tokenInput.value.trim()
  if (!next) return
  router.push({ name: 'scan', params: { token: next } })
}

function workOrderLink(id: number): string {
  return isMobileRole.value ? `/m/work-orders/${id}` : `/work-orders/${id}`
}

function goHome(): void {
  if (auth.user) router.push(ROLE_HOME[auth.user.role])
}

watch(token, load, { immediate: true })
</script>

<template>
  <div class="scan-page">
    <header class="scan-topbar">
      <button type="button" class="scan-back" @click="goHome">← 返回工作区</button>
      <span class="mono-num">SCAN</span>
    </header>

    <main class="scan-main">
      <div v-if="loading" class="scan-state panel">正在解析设备二维码…</div>

      <div v-else-if="errorMessage" class="scan-state panel">
        <div class="scan-error-title">无法读取该设备二维码</div>
        <p>{{ errorMessage }}</p>
        <div class="scan-token-form">
          <el-input v-model="tokenInput" placeholder="重新输入设备二维码令牌" clearable @keyup.enter="submitToken" />
          <el-button type="primary" @click="submitToken">重新查询</el-button>
        </div>
      </div>

      <template v-else-if="result">
        <section class="scan-hero panel">
          <div class="scan-hero-top">
            <div>
              <div class="scan-asset mono-num">{{ result.equipment.asset_code }}</div>
              <h1>{{ result.equipment.name }}</h1>
              <p>{{ result.equipment.equipment_type }} · {{ result.equipment.workshop }}</p>
            </div>
            <StatusPill
              :label="EQUIPMENT_STATUS_LABELS[result.equipment.status]"
              :tone="EQUIPMENT_STATUS_TONES[result.equipment.status]"
            />
          </div>
          <div class="scan-hero-meta">
            <span>关键度：{{ CRITICALITY_LABELS[result.equipment.criticality] }}</span>
            <span>位置：{{ result.equipment.location || '未登记' }}</span>
          </div>
          <div v-if="result.active_downtime" class="scan-downtime">
            <strong>当前停机</strong>
            <span>开始于 {{ formatDateTime(result.active_downtime.started_at) }}</span>
            <span v-if="result.active_downtime.reason">原因：{{ result.active_downtime.reason }}</span>
          </div>
        </section>

        <section class="panel">
          <div class="panel-head">
            <h2 class="panel-title">未关闭工单</h2>
            <span class="panel-meta">{{ result.open_work_orders.length }} 条</span>
          </div>
          <div class="panel-body scan-orders">
            <div v-if="result.open_work_orders.length === 0" class="scan-empty">该设备当前没有未关闭工单。</div>
            <router-link
              v-for="order in result.open_work_orders"
              :key="order.id"
              class="scan-order"
              :to="workOrderLink(order.id)"
            >
              <div>
                <div class="mono-num order-no">{{ order.order_no }}</div>
                <div class="order-fault">{{ order.fault_type_code }}</div>
              </div>
              <StatusPill
                :label="WORK_ORDER_STATUS_LABELS[order.status]"
                :tone="WORK_ORDER_STATUS_TONES[order.status]"
              />
            </router-link>
          </div>
        </section>

        <div class="scan-actions">
          <el-button
            v-if="auth.user?.role === 'operator'"
            type="primary"
            size="large"
            @click="router.push({ name: 'mobile-report', query: { equipment_id: String(result.equipment.id) } })"
          >
            为这台设备报修
          </el-button>
          <el-button
            v-if="!isMobileRole"
            size="large"
            @click="router.push({ name: 'equipment-detail', params: { id: result.equipment.id } })"
          >
            查看设备详情
          </el-button>
          <el-button
            v-if="auth.user?.role === 'technician' && result.open_work_orders.length > 0"
            type="primary"
            size="large"
            @click="router.push(workOrderLink(result.open_work_orders[0].id))"
          >
            处理未关闭工单
          </el-button>
        </div>
      </template>
    </main>
  </div>
</template>

<style scoped>
.scan-page {
  min-height: 100vh;
  background: var(--eq-paper);
}

.scan-topbar {
  height: 52px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 0 18px;
  background: var(--eq-ink);
  color: #eef4f1;
  letter-spacing: 0.06em;
  font-size: 12px;
}

.scan-back {
  border: 0;
  background: transparent;
  color: #eef4f1;
  font-size: 13px;
  cursor: pointer;
}

.scan-main {
  width: min(100%, 680px);
  margin: 0 auto;
  padding: 18px 14px 40px;
  display: grid;
  gap: 14px;
}

.scan-state {
  padding: 22px;
  color: var(--eq-muted);
}

.scan-error-title {
  color: var(--eq-red);
  font-weight: 700;
  margin-bottom: 8px;
}

.scan-token-form {
  display: flex;
  gap: 8px;
  margin-top: 14px;
}

.scan-hero {
  padding: 20px;
}

.scan-hero-top {
  display: flex;
  justify-content: space-between;
  gap: 14px;
  align-items: flex-start;
}

.scan-asset {
  color: var(--eq-primary);
  font-size: 12px;
  font-weight: 700;
  margin-bottom: 6px;
}

.scan-hero h1 {
  font-size: 22px;
  margin-bottom: 4px;
}

.scan-hero p {
  color: var(--eq-muted);
  font-size: 13px;
}

.scan-hero-meta {
  display: flex;
  gap: 14px;
  flex-wrap: wrap;
  margin-top: 16px;
  padding-top: 12px;
  border-top: 1px solid var(--eq-line);
  color: var(--eq-ink-soft);
  font-size: 12px;
}

.scan-downtime {
  margin-top: 12px;
  padding: 10px 12px;
  border-left: 3px solid var(--eq-red);
  background: var(--eq-red-soft);
  color: var(--eq-red);
  display: flex;
  flex-wrap: wrap;
  gap: 4px 12px;
  font-size: 12px;
}

.panel-meta {
  color: var(--eq-muted);
  font-size: 12px;
}

.scan-orders {
  display: grid;
  gap: 0;
  padding: 0;
}

.scan-order {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 12px;
  padding: 13px 16px;
  border-bottom: 1px solid var(--eq-line);
  color: inherit;
  text-decoration: none;
}

.scan-order:last-child {
  border-bottom: 0;
}

.order-no {
  font-size: 12px;
  font-weight: 700;
  color: var(--eq-ink);
}

.order-fault {
  color: var(--eq-muted);
  font-size: 12px;
  margin-top: 2px;
}

.scan-empty {
  padding: 22px 16px;
  color: var(--eq-muted);
  font-size: 13px;
}

.scan-actions {
  display: flex;
  gap: 10px;
  flex-wrap: wrap;
}

.scan-actions .el-button {
  margin-left: 0;
  flex: 1;
}
</style>