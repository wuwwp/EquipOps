<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { getWorkOrder } from '@/api/endpoints'
import { normalizeApiError } from '@/api/client'
import type {
  ReservationFull,
  ReservationSummary,
  ReservationTechnician,
  SafetyPermitSummary,
  SafetyPermitVersionFull,
  SafetyPermitVersionTechnician,
  SourceEventBrief,
  SourceEventFull,
  WorkOrderBasicFull,
  WorkOrderDetailView,
} from '@/api/types'
import AcceptanceHistory from '@/components/AcceptanceHistory.vue'
import AgentAdviceCard from '@/components/AgentAdviceCard.vue'
import PermitHistory from '@/components/PermitHistory.vue'
import RepairHistory from '@/components/RepairHistory.vue'
import ReservationHistory from '@/components/ReservationHistory.vue'
import SourceEventsPanel from '@/components/SourceEventsPanel.vue'
import SupervisorActions from '@/components/SupervisorActions.vue'
import StatusPill from '@/components/StatusPill.vue'
import WorkOrderTimeline from '@/components/WorkOrderTimeline.vue'
import { useAuthStore } from '@/stores/auth'
import { formatDateTime } from '@/utils/format'
import {
  PRIORITY_LABELS,
  PRIORITY_TONES,
  SLA_CLASS_LABELS,
  WORK_ORDER_STATUS_LABELS,
  WORK_ORDER_STATUS_TONES,
} from '@/utils/labels'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()

const detail = ref<WorkOrderDetailView | null>(null)
const loading = ref(false)
const errorMessage = ref('')

const workOrderId = computed(() => Number(route.params.id))
const role = computed(() => auth.user?.role)

const showSafety = computed(() => role.value !== 'storekeeper')
const showRepair = computed(() => role.value === 'supervisor' || role.value === 'technician')
const showAcceptance = computed(() => role.value !== 'storekeeper')
const showSources = computed(() => role.value !== 'storekeeper')
const canUseAgent = computed(() =>
  role.value === 'technician' &&
  detail.value?.status === 'in_progress' &&
  !!auth.user &&
  auth.user.id === basicFull.value?.assigned_to,
)

const basicFull = computed<WorkOrderBasicFull | null>(() => {
  if (!detail.value) return null
  return 'equipment_name' in detail.value ? (detail.value as WorkOrderBasicFull) : null
})

const permits = computed<Array<SafetyPermitVersionFull | SafetyPermitVersionTechnician | SafetyPermitSummary>>(() =>
  Array.isArray(detail.value?.safety_permits) ? detail.value.safety_permits as Array<SafetyPermitVersionFull | SafetyPermitVersionTechnician | SafetyPermitSummary> : [],
)
const repairCycles = computed(() => detail.value?.repair_cycles ?? [])
const acceptances = computed(() => detail.value?.acceptance_records ?? [])
const sourceEvents = computed<Array<SourceEventFull | SourceEventBrief>>(() =>
  Array.isArray(detail.value?.source_events) ? detail.value.source_events as Array<SourceEventFull | SourceEventBrief> : [],
)
const reservations = computed<Array<ReservationFull | ReservationTechnician | ReservationSummary>>(() =>
  Array.isArray(detail.value?.reservations) ? detail.value.reservations as Array<ReservationFull | ReservationTechnician | ReservationSummary> : [],
)

const displayTitle = computed(() => {
  if (!detail.value) return '工单详情'
  const basic = basicFull.value
  return basic?.title || basic?.fault_type_name || detail.value.fault_type_code || '工单详情'
})

async function load(): Promise<void> {
  if (!Number.isInteger(workOrderId.value) || workOrderId.value <= 0) {
    errorMessage.value = '工单编号无效。'
    return
  }
  loading.value = true
  errorMessage.value = ''
  try {
    const response = await getWorkOrder(workOrderId.value)
    detail.value = response as unknown as WorkOrderDetailView
  } catch (error) {
    detail.value = null
    errorMessage.value = normalizeApiError(error).message
  } finally {
    loading.value = false
  }
}

function goBack(): void {
  router.push('/work-orders')
}

onMounted(load)
watch(workOrderId, load)
</script>

<template>
  <div class="page">
    <div class="page-head">
      <div>
        <div class="breadcrumb-line">
          <el-button text @click="goBack">← 工单管理</el-button>
        </div>
        <div class="title-line">
          <h1 class="page-title">{{ detail ? detail.order_no : '工单详情' }}</h1>
          <StatusPill
            v-if="detail"
            :label="WORK_ORDER_STATUS_LABELS[detail.status]"
            :tone="WORK_ORDER_STATUS_TONES[detail.status]"
          />
        </div>
        <p v-if="detail" class="page-subtitle">{{ displayTitle }}</p>
      </div>
      <div class="page-actions">
        <el-button @click="load">刷新</el-button>
        <el-button
          v-if="detail"
          @click="router.push({ name: 'equipment-detail', params: { id: detail.equipment_id } })"
        >
          查看设备
        </el-button>
      </div>
    </div>

    <div v-if="errorMessage" class="error-banner" role="alert">
      {{ errorMessage }}
      <el-button v-if="workOrderId > 0" text type="primary" @click="load">重试</el-button>
      <el-button text type="primary" @click="goBack">返回工单列表</el-button>
    </div>

    <div v-else-if="loading && !detail" class="empty-block"><strong>正在加载工单</strong>请稍候…</div>

    <template v-else-if="detail">
      <section class="panel wo-hero">
        <div class="panel-body">
          <div class="wo-top">
            <div>
              <h2 class="wo-title">{{ displayTitle }}</h2>
              <p v-if="basicFull?.description" class="wo-desc">{{ basicFull.description }}</p>
            </div>
            <div class="wo-badges">
              <StatusPill
                v-if="basicFull?.priority"
                :label="PRIORITY_LABELS[basicFull.priority]"
                :tone="PRIORITY_TONES[basicFull.priority]"
              />
              <StatusPill v-if="basicFull?.is_downtime" label="停机中" tone="danger" />
              <StatusPill
                v-if="basicFull?.sla_class"
                :label="`SLA ${SLA_CLASS_LABELS[basicFull.sla_class]}`"
                tone="neutral"
              />
            </div>
          </div>

          <dl class="wo-meta-grid">
            <div>
              <dt>设备</dt>
              <dd>
                <span class="mono-num">{{ detail.equipment_asset_code }}</span>
                <span v-if="basicFull?.equipment_name"> · {{ basicFull.equipment_name }}</span>
                <span v-if="basicFull?.workshop" class="sub"> · {{ basicFull.workshop }}</span>
              </dd>
            </div>
            <div>
              <dt>故障类型</dt>
              <dd>
                {{ basicFull?.fault_type_name || detail.fault_type_code }}
                <span class="sub mono-num"> · {{ detail.fault_type_code }}</span>
              </dd>
            </div>
            <div>
              <dt>创建时间</dt>
              <dd>{{ formatDateTime(detail.created_at) }}</dd>
            </div>
            <div>
              <dt>最近更新</dt>
              <dd>{{ formatDateTime(detail.updated_at) }}</dd>
            </div>
            <div v-if="basicFull">
              <dt>报修人</dt>
              <dd>{{ basicFull.reporter_id ? `#${basicFull.reporter_id}` : '系统/告警来源' }}</dd>
            </div>
            <div v-if="basicFull">
              <dt>维修工</dt>
              <dd>{{ basicFull.assigned_to ? `#${basicFull.assigned_to}` : '待派单' }}</dd>
            </div>
            <div v-if="basicFull?.assigned_at">
              <dt>派单时间</dt>
              <dd>{{ formatDateTime(basicFull.assigned_at) }}</dd>
            </div>
            <div v-if="basicFull?.closed_at">
              <dt>关单时间</dt>
              <dd>{{ formatDateTime(basicFull.closed_at) }}</dd>
            </div>
            <div v-if="detail.status === 'cancelled' && detail.cancel_reason" class="meta-wide">
              <dt>取消原因</dt>
              <dd class="danger-text">{{ detail.cancel_reason }}</dd>
            </div>
          </dl>
        </div>
      </section>

      <SupervisorActions
        v-if="role === 'supervisor'"
        :detail="detail"
        @refreshed="load"
      />

      <div class="wo-layout">
        <div class="wo-main">
          <section v-if="showSafety" class="panel">
            <div class="panel-head">
              <h2 class="panel-title">安全许可</h2>
              <span class="panel-meta">按版本留存</span>
            </div>
            <div class="panel-body">
              <PermitHistory :permits="permits" />
            </div>
          </section>

          <section v-if="showRepair" class="panel">
            <div class="panel-head">
              <h2 class="panel-title">维修记录</h2>
              <span class="panel-meta">{{ repairCycles.length }} 个周期</span>
            </div>
            <div class="panel-body">
              <RepairHistory :cycles="repairCycles" />
            </div>
          </section>

          <AgentAdviceCard v-if="canUseAgent" :work-order-id="workOrderId" />

          <section v-if="showAcceptance" class="panel">
            <div class="panel-head">
              <h2 class="panel-title">验收记录</h2>
              <span class="panel-meta">{{ acceptances.length }} 条</span>
            </div>
            <div class="panel-body">
              <AcceptanceHistory :records="acceptances" />
            </div>
          </section>

          <section class="panel">
            <div class="panel-head">
              <h2 class="panel-title">备件预占</h2>
              <span class="panel-meta">{{ reservations.length }} 条</span>
            </div>
            <div class="panel-body">
              <ReservationHistory
                :reservations="reservations"
                :actions="role === 'storekeeper' || role === 'supervisor'"
                :work-order-id="workOrderId"
                @refresh="load"
              />
            </div>
          </section>
        </div>

        <aside class="wo-side">
          <section class="panel">
            <div class="panel-head">
              <h2 class="panel-title">处理时间线</h2>
            </div>
            <div class="panel-body">
              <WorkOrderTimeline :detail="detail" />
            </div>
          </section>

          <section v-if="showSources" class="panel">
            <div class="panel-head">
              <h2 class="panel-title">来源事件</h2>
              <span class="panel-meta">{{ sourceEvents.length }} 条</span>
            </div>
            <div class="panel-body">
              <SourceEventsPanel :events="sourceEvents" />
            </div>
          </section>
        </aside>
      </div>
    </template>
  </div>
</template>

<style scoped>
.breadcrumb-line {
  margin: -6px 0 6px -8px;
}

.title-line {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
}

.wo-hero {
  margin-bottom: 16px;
}

.wo-top {
  display: flex;
  justify-content: space-between;
  gap: 16px;
  align-items: flex-start;
  flex-wrap: wrap;
}

.wo-title {
  font-size: 18px;
  margin-bottom: 4px;
}

.wo-desc {
  margin: 0;
  color: var(--eq-ink-soft);
  font-size: 13px;
  line-height: 1.65;
  white-space: pre-wrap;
  max-width: 820px;
}

.wo-badges {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}

.wo-meta-grid {
  margin: 16px 0 0;
  padding-top: 14px;
  border-top: 1px solid var(--eq-line);
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 14px 18px;
}

.wo-meta-grid dt {
  color: var(--eq-muted);
  font-size: 11px;
  margin-bottom: 3px;
}

.wo-meta-grid dd {
  margin: 0;
  font-size: 13px;
  font-weight: 600;
  overflow-wrap: anywhere;
}

.meta-wide {
  grid-column: 1 / -1;
}

.sub {
  color: var(--eq-muted);
  font-weight: 400;
  font-size: 12px;
}

.danger-text {
  color: var(--eq-red);
}

.wo-layout {
  display: grid;
  grid-template-columns: minmax(0, 1.55fr) minmax(320px, 0.9fr);
  gap: 16px;
  align-items: start;
}

.wo-main,
.wo-side {
  display: grid;
  gap: 16px;
}

.panel-meta {
  color: var(--eq-muted);
  font-size: 12px;
}

@media (max-width: 1120px) {
  .wo-layout {
    grid-template-columns: 1fr;
  }

  .wo-meta-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
</style>