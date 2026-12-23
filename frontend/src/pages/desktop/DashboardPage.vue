<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { listAllEquipment, listSourceEvents, listWorkOrders } from '@/api/endpoints'
import { normalizeApiError } from '@/api/client'
import type {
  Equipment,
  SourceEventFull,
  WorkOrderBasicFull,
  WorkOrderBasicStorekeeper,
} from '@/api/types'
import EChart from '@/components/EChart.vue'
import StatusPill from '@/components/StatusPill.vue'
import { useAuthStore } from '@/stores/auth'
import { formatDateTime, formatDateTimeWithSeconds } from '@/utils/format'
import {
  CRITICALITY_LABELS,
  EQUIPMENT_STATUS_LABELS,
  EQUIPMENT_STATUS_TONES,
  PRIORITY_LABELS,
  ROLE_LABELS,
  SOURCE_TYPE_LABELS,
  WORK_ORDER_STATUS_LABELS,
  WORK_ORDER_STATUS_TONES,
} from '@/utils/labels'
import type { EChartsOption } from 'echarts'

type WorkOrderBrief = WorkOrderBasicFull | WorkOrderBasicStorekeeper
const CLOSED_STATUSES = new Set(['completed', 'cancelled'])

const router = useRouter()
const auth = useAuthStore()

const equipment = ref<Equipment[]>([])
const workOrders = ref<WorkOrderBrief[]>([])
const loading = ref(false)
const errorMessage = ref('')
const lastLoadedAt = ref<Date | null>(null)

const sourceEvents = ref<SourceEventFull[]>([])
const sourceTotal = ref(0)
const sourceLoading = ref(false)
const sourceError = ref('')

const now = ref(new Date())
let clockTimer: number | undefined

const roleLabel = computed(() => (auth.user ? ROLE_LABELS[auth.user.role] : '未登录'))
const isSupervisor = computed(() => auth.user?.role === 'supervisor')

const openWorkOrders = computed(() =>
  workOrders.value.filter((order) => !CLOSED_STATUSES.has(order.status)),
)
const pausedOrders = computed(
  () => openWorkOrders.value.filter((order) => order.status === 'paused').length,
)

const runningCount = computed(
  () => equipment.value.filter((item) => item.status === 'running').length,
)
const downCount = computed(
  () => equipment.value.filter((item) => item.status === 'down').length,
)
const maintenanceCount = computed(
  () => equipment.value.filter((item) => item.status === 'maintenance').length,
)

const metrics = computed(() => [
  { label: '设备总数', value: equipment.value.length, hint: '可见设备台账', tone: 'neutral' },
  { label: '运行', value: runningCount.value, hint: '状态正常', tone: 'success' },
  { label: '停机', value: downCount.value, hint: '待排查恢复', tone: 'danger' },
  { label: '维修中', value: maintenanceCount.value, hint: '现场处理中', tone: 'warning' },
  { label: '开放工单', value: openWorkOrders.value.length, hint: '未完成/未取消', tone: 'info' },
  { label: '暂停等备件', value: pausedOrders.value, hint: '缺件等待中', tone: 'warning' },
])

const workshopGroups = computed(() => {
  const groups = new Map<string, Equipment[]>()
  for (const item of equipment.value) {
    const key = item.workshop || '未分配车间'
    const list = groups.get(key) ?? []
    list.push(item)
    groups.set(key, list)
  }
  return Array.from(groups.entries())
    .map(([workshop, items]) => ({
      workshop,
      equipment: [...items].sort((a, b) => a.asset_code.localeCompare(b.asset_code)),
    }))
    .sort((a, b) => a.workshop.localeCompare(b.workshop))
})

const openOrdersByEquipment = computed(() => {
  const map = new Map<number, WorkOrderBrief[]>()
  for (const order of openWorkOrders.value) {
    const list = map.get(order.equipment_id) ?? []
    list.push(order)
    map.set(order.equipment_id, list)
  }
  for (const list of map.values()) {
    list.sort((a, b) => new Date(b.updated_at).getTime() - new Date(a.updated_at).getTime())
  }
  return map
})

const recentOpenOrders = computed(() =>
  [...openWorkOrders.value]
    .sort((a, b) => new Date(b.updated_at).getTime() - new Date(a.updated_at).getTime())
    .slice(0, 10),
)

const equipmentDonutOption = computed<EChartsOption>(() => {
  const data = [
    { name: EQUIPMENT_STATUS_LABELS.running, value: runningCount.value, itemStyle: { color: '#2f7d5b' } },
    { name: EQUIPMENT_STATUS_LABELS.down, value: downCount.value, itemStyle: { color: '#c0392b' } },
    {
      name: EQUIPMENT_STATUS_LABELS.maintenance,
      value: maintenanceCount.value,
      itemStyle: { color: '#d88a00' },
    },
    {
      name: EQUIPMENT_STATUS_LABELS.retired,
      value: equipment.value.filter((item) => item.status === 'retired').length,
      itemStyle: { color: '#8a9693' },
    },
  ].filter((entry) => entry.value > 0)
  return {
    tooltip: { trigger: 'item', formatter: '{b}: {c} 台（{d}%）' },
    legend: {
      bottom: 0,
      icon: 'circle',
      itemWidth: 8,
      itemHeight: 8,
      textStyle: { fontSize: 11, color: '#5c6b67' },
    },
    series: [
      {
        name: '设备状态',
        type: 'pie',
        radius: ['52%', '74%'],
        center: ['50%', '42%'],
        avoidLabelOverlap: true,
        label: { show: false },
        labelLine: { show: false },
        data,
      },
    ],
  }
})

function orderTitle(order: WorkOrderBrief): string {
  if ('title' in order && order.title) return order.title
  if ('fault_type_name' in order && order.fault_type_name) return order.fault_type_name
  return order.fault_type_code
}

function orderPriorityLabel(order: WorkOrderBrief): string {
  if (!('priority' in order) || !order.priority) return ''
  return PRIORITY_LABELS[order.priority] ?? order.priority
}

function goEquipment(id: number): void {
  router.push({ name: 'equipment-detail', params: { id } })
}

function goWorkOrder(id: number): void {
  if (!id) return
  router.push({ name: 'work-order-detail', params: { id } })
}

async function loadAllWorkOrders(): Promise<WorkOrderBrief[]> {
  const collected: WorkOrderBrief[] = []
  let page = 1
  let total = 0
  do {
    const response = await listWorkOrders({ page, size: 100 })
    collected.push(...response.items)
    total = response.total
    if (response.items.length === 0) break
    page += 1
  } while (collected.length < total)
  return collected
}

async function loadSourceEvents(): Promise<void> {
  if (!isSupervisor.value) return
  sourceLoading.value = true
  sourceError.value = ''
  try {
    const response = await listSourceEvents({ dedup_review_status: 'pending', page: 1, size: 5 })
    sourceEvents.value = response.items
    sourceTotal.value = response.total
  } catch (error) {
    sourceEvents.value = []
    sourceTotal.value = 0
    sourceError.value = normalizeApiError(error).message
  } finally {
    sourceLoading.value = false
  }
}

async function load(): Promise<void> {
  loading.value = true
  errorMessage.value = ''
  try {
    const [equipmentList, orders] = await Promise.all([listAllEquipment(), loadAllWorkOrders()])
    equipment.value = equipmentList
    workOrders.value = orders
    lastLoadedAt.value = new Date()
  } catch (error) {
    errorMessage.value = normalizeApiError(error).message
  } finally {
    loading.value = false
  }
  await loadSourceEvents()
}

onMounted(() => {
  load()
  clockTimer = window.setInterval(() => {
    now.value = new Date()
  }, 1000)
})

onBeforeUnmount(() => {
  if (clockTimer !== undefined) window.clearInterval(clockTimer)
})
</script>

<template>
  <div class="page dash-page">
    <section class="dash-head">
      <div>
        <div class="dash-eyebrow mono-num">EQUIP OPS / PHASE 1</div>
        <h1 class="page-title">工厂设备监控大屏</h1>
        <p class="page-subtitle">
          设备状态、开放工单与现场处理进度总览；实时遥测与告警流待第二阶段接入。
        </p>
      </div>
      <div class="dash-control">
        <div class="dash-control-item">
          <span>当前时间</span>
          <strong class="mono-num">{{ formatDateTimeWithSeconds(now.toISOString()) }}</strong>
        </div>
        <div class="dash-control-item">
          <span>当前值班</span>
          <strong>{{ auth.user?.display_name || '未登录' }} · {{ roleLabel }}</strong>
        </div>
        <el-button type="primary" :loading="loading" @click="load">刷新数据</el-button>
      </div>
    </section>

    <div v-if="errorMessage" class="error-banner" role="alert">
      {{ errorMessage }}
      <el-button text type="primary" @click="load">重试</el-button>
    </div>

    <template v-else>
      <section class="dash-metrics" aria-label="关键指标">
        <div v-for="metric in metrics" :key="metric.label" class="metric-card" :data-tone="metric.tone">
          <span class="metric-label">{{ metric.label }}</span>
          <strong class="metric-value mono-num">{{ metric.value }}</strong>
          <span class="metric-hint">{{ metric.hint }}</span>
        </div>
      </section>

      <div class="dash-grid">
        <div class="dash-main">
          <section class="panel">
            <div class="panel-head">
              <h2 class="panel-title">车间设备分布</h2>
              <span class="panel-meta">{{ equipment.length }} 台设备 · {{ workshopGroups.length }} 个车间</span>
            </div>
            <div class="panel-body">
              <div v-if="loading && equipment.length === 0" class="empty-block">
                <strong>正在加载设备与工单</strong>请稍候…
              </div>
              <div v-else-if="equipment.length === 0" class="empty-block">
                <strong>暂无设备</strong>当前账号可见范围内没有设备台账。
              </div>
              <div v-else class="workshop-list">
                <section v-for="group in workshopGroups" :key="group.workshop" class="workshop-block">
                  <header>
                    <strong>{{ group.workshop }}</strong>
                    <span>{{ group.equipment.length }} 台</span>
                  </header>
                  <div class="equipment-grid">
                    <button
                      v-for="item in group.equipment"
                      :key="item.id"
                      type="button"
                      class="equipment-card"
                      @click="goEquipment(item.id)"
                    >
                      <div class="eq-top">
                        <span class="mono-num eq-code">{{ item.asset_code }}</span>
                        <StatusPill
                          :label="EQUIPMENT_STATUS_LABELS[item.status]"
                          :tone="EQUIPMENT_STATUS_TONES[item.status]"
                        />
                      </div>
                      <strong class="eq-name">{{ item.name }}</strong>
                      <div class="eq-meta">
                        <span>{{ CRITICALITY_LABELS[item.criticality] }}</span>
                        <span>{{ item.equipment_type }}</span>
                      </div>
                      <div class="eq-orders">
                        <template v-if="(openOrdersByEquipment.get(item.id) ?? []).length > 0">
                          <span class="order-count">
                            {{ (openOrdersByEquipment.get(item.id) ?? []).length }} 张开放工单
                          </span>
                          <span class="order-first">
                            {{
                              WORK_ORDER_STATUS_LABELS[
                                (openOrdersByEquipment.get(item.id) ?? [])[0].status
                              ]
                            }}
                            ·
                            {{ (openOrdersByEquipment.get(item.id) ?? [])[0].order_no }}
                          </span>
                        </template>
                        <span v-else class="no-order">无开放工单</span>
                      </div>
                    </button>
                  </div>
                </section>
              </div>
            </div>
          </section>
        </div>

        <aside class="dash-side">
          <section class="panel">
            <div class="panel-head">
              <h2 class="panel-title">设备状态总览</h2>
              <span class="panel-meta">共 {{ equipment.length }} 台</span>
            </div>
            <div class="panel-body">
              <EChart v-if="equipment.length > 0" :option="equipmentDonutOption" height="230px" />
              <div v-else class="empty-inline">暂无可统计的设备。</div>
            </div>
          </section>

          <section class="panel">
            <div class="panel-head">
              <h2 class="panel-title">开放工单摘要</h2>
              <span class="panel-meta">显示最近 {{ recentOpenOrders.length }} / 共 {{ openWorkOrders.length }} 张</span>
            </div>
            <div class="panel-body order-list">
              <div v-if="recentOpenOrders.length === 0" class="empty-inline">当前没有开放工单。</div>
              <button
                v-for="order in recentOpenOrders"
                :key="order.id"
                type="button"
                class="order-row"
                @click="goWorkOrder(order.id)"
              >
                <div class="order-row-top">
                  <span class="mono-num">{{ order.order_no }}</span>
                  <StatusPill
                    :label="WORK_ORDER_STATUS_LABELS[order.status]"
                    :tone="WORK_ORDER_STATUS_TONES[order.status]"
                  />
                </div>
                <div class="order-row-title">{{ orderTitle(order) }}</div>
                <div class="order-row-meta">
                  <span class="mono-num">{{ order.equipment_asset_code }}</span>
                  <span v-if="orderPriorityLabel(order)">{{ orderPriorityLabel(order) }}</span>
                  <span>{{ formatDateTime(order.updated_at) }}</span>
                </div>
              </button>
            </div>
          </section>

          <section class="panel">
            <div class="panel-head">
              <h2 class="panel-title">来源事件 / 告警入口</h2>
              <span class="panel-meta">{{ isSupervisor ? '待复核队列' : '仅主管可见' }}</span>
            </div>
            <div class="panel-body">
              <template v-if="isSupervisor">
                <div v-if="sourceError" class="error-banner" role="alert">
                  {{ sourceError }}
                  <el-button text type="primary" @click="loadSourceEvents">重试</el-button>
                </div>
                <div v-else-if="sourceLoading" class="empty-inline">正在加载待复核来源事件…</div>
                <div v-else-if="sourceEvents.length === 0" class="empty-inline">
                  当前没有待复核的疑似重复来源事件。
                </div>
                <template v-else>
                  <button
                    v-for="event in sourceEvents"
                    :key="event.event_row_id"
                    type="button"
                    class="event-row"
                    @click="goWorkOrder(event.work_order_id)"
                  >
                    <div class="event-row-top">
                      <strong>{{ SOURCE_TYPE_LABELS[event.source_type] ?? event.source_type }}</strong>
                      <span class="mono-num">{{ event.work_order_id ? `#${event.work_order_id}` : '—' }}</span>
                    </div>
                    <div class="event-row-meta">
                      <span>{{ event.source_fault_code || event.event_type || '来源事件' }}</span>
                      <span>{{ formatDateTime(event.event_time) }}</span>
                    </div>
                  </button>
                  <el-button text type="primary" size="small" @click="router.push('/work-orders')">
                    前往工单页处理复核队列（共 {{ sourceTotal }} 条）
                  </el-button>
                </template>
              </template>
              <p v-else class="empty-inline">来源事件与疑似重复复核队列仅维修主管可查看。</p>

              <div class="telemetry-note">
                <strong>实时遥测待接入</strong>
                <span>
                  当前阶段不展示温度、压力、振动等实时曲线；第二阶段接入 MQTT / WebSocket 后显示遥测曲线、告警流与连接状态。
                </span>
              </div>
            </div>
          </section>
        </aside>
      </div>

      <div v-if="lastLoadedAt" class="dash-foot">
        数据更新于 {{ formatDateTimeWithSeconds(lastLoadedAt.toISOString()) }} · 当前为手动刷新
      </div>
    </template>
  </div>
</template>

<style scoped>
.dash-page {
  display: grid;
  gap: 16px;
}

.dash-head {
  display: flex;
  justify-content: space-between;
  gap: 18px;
  flex-wrap: wrap;
  align-items: flex-end;
  padding: 18px 20px;
  border: 1px solid #1c2a2d;
  border-radius: 4px;
  background:
    linear-gradient(105deg, rgba(216, 138, 0, 0.12), transparent 42%),
    var(--eq-ink, #142124);
  color: #eef3f0;
}

.dash-eyebrow {
  color: var(--eq-amber);
  font-size: 11px;
  letter-spacing: 0.14em;
  margin-bottom: 6px;
}

.dash-head .page-title {
  color: #ffffff;
  margin: 0;
}

.dash-head .page-subtitle {
  color: #b9c8c4;
  margin: 5px 0 0;
}

.dash-control {
  display: flex;
  align-items: stretch;
  gap: 12px;
  flex-wrap: wrap;
}

.dash-control-item {
  display: grid;
  gap: 3px;
  padding: 7px 11px;
  border: 1px solid rgba(255, 255, 255, 0.15);
  border-radius: 3px;
  background: rgba(255, 255, 255, 0.05);
}

.dash-control-item span {
  color: #9eb0ac;
  font-size: 10px;
}

.dash-control-item strong {
  font-size: 13px;
  font-weight: 600;
}

.dash-metrics {
  display: grid;
  grid-template-columns: repeat(6, minmax(0, 1fr));
  gap: 12px;
}

.metric-card {
  border: 1px solid var(--eq-line);
  border-left: 3px solid var(--eq-muted);
  border-radius: 4px;
  background: #fff;
  padding: 12px 14px;
  display: grid;
  gap: 3px;
}

.metric-card[data-tone='success'] {
  border-left-color: #2f7d5b;
}

.metric-card[data-tone='danger'] {
  border-left-color: #c0392b;
}

.metric-card[data-tone='warning'] {
  border-left-color: #d88a00;
}

.metric-card[data-tone='info'] {
  border-left-color: var(--eq-primary);
}

.metric-label {
  color: var(--eq-muted);
  font-size: 11px;
}

.metric-value {
  font-size: 28px;
  line-height: 1.1;
  font-weight: 700;
}

.metric-hint {
  color: var(--eq-muted);
  font-size: 10px;
}

.dash-grid {
  display: grid;
  grid-template-columns: minmax(0, 1.5fr) minmax(320px, 0.9fr);
  gap: 16px;
  align-items: start;
}

.dash-main,
.dash-side {
  display: grid;
  gap: 16px;
}

.workshop-list {
  display: grid;
  gap: 18px;
}

.workshop-block > header {
  display: flex;
  justify-content: space-between;
  align-items: baseline;
  padding-bottom: 8px;
  margin-bottom: 10px;
  border-bottom: 1px solid var(--eq-line);
  font-size: 13px;
}

.workshop-block > header span {
  color: var(--eq-muted);
  font-size: 11px;
}

.equipment-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(220px, 1fr));
  gap: 10px;
}

.equipment-card {
  display: grid;
  gap: 6px;
  text-align: left;
  padding: 11px 12px;
  border: 1px solid var(--eq-line);
  border-radius: 4px;
  background: #fbfcfb;
  cursor: pointer;
  transition: border-color 140ms ease, box-shadow 140ms ease;
}

.equipment-card:hover {
  border-color: var(--eq-primary);
  box-shadow: 0 3px 10px rgba(23, 100, 107, 0.08);
}

.eq-top {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
}

.eq-code {
  font-size: 11px;
  font-weight: 700;
  color: var(--eq-primary);
}

.eq-name {
  font-size: 13px;
}

.eq-meta {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
  color: var(--eq-muted);
  font-size: 11px;
}

.eq-orders {
  margin-top: 2px;
  padding-top: 7px;
  border-top: 1px dashed var(--eq-line);
  display: grid;
  gap: 2px;
  font-size: 11px;
}

.order-count {
  color: #8a5a00;
  font-weight: 600;
}

.order-first {
  color: var(--eq-ink-soft);
  overflow-wrap: anywhere;
}

.no-order {
  color: var(--eq-muted);
}

.order-list {
  display: grid;
  gap: 8px;
}

.order-row,
.event-row {
  display: grid;
  gap: 4px;
  text-align: left;
  width: 100%;
  padding: 9px 10px;
  border: 1px solid var(--eq-line);
  border-radius: 4px;
  background: #fbfcfb;
  cursor: pointer;
}

.order-row:hover,
.event-row:hover {
  border-color: var(--eq-primary);
}

.order-row-top,
.event-row-top {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  font-size: 12px;
}

.order-row-title {
  font-size: 13px;
  font-weight: 600;
}

.order-row-meta,
.event-row-meta {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
  color: var(--eq-muted);
  font-size: 11px;
}

.telemetry-note {
  margin-top: 12px;
  padding: 10px 12px;
  border-left: 3px solid var(--eq-amber);
  background: #fdf6e8;
  display: grid;
  gap: 4px;
  color: #6d4700;
  font-size: 11px;
  line-height: 1.55;
}

.telemetry-note strong {
  font-size: 12px;
}

.dash-foot {
  color: var(--eq-muted);
  font-size: 11px;
  text-align: right;
}

@media (max-width: 1250px) {
  .dash-metrics {
    grid-template-columns: repeat(3, minmax(0, 1fr));
  }
}

@media (max-width: 1120px) {
  .dash-grid {
    grid-template-columns: 1fr;
  }
}
</style>