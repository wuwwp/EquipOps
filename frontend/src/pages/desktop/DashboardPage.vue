<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import {
  getLatestTelemetry,
  listAllEquipment,
  listEquipmentTelemetry,
  listSourceEvents,
  listWorkOrders,
} from '@/api/endpoints'
import { normalizeApiError } from '@/api/client'
import {
  createTelemetrySocket,
  type TelemetrySocket,
  type TelemetrySocketStatus,
} from '@/api/realtime/telemetrySocket'
import type {
  Equipment,
  SourceEventFull,
  TelemetryAlarmPush,
  TelemetryHistoryItem,
  TelemetryItem,
  TelemetryLatestResponse,
  TelemetryRunStatus,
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

const METRIC_OPTIONS = [
  { key: 'temperature_c', label: '排气温度', unit: '℃' },
  { key: 'discharge_pressure_mpa', label: '排气压力', unit: 'MPa' },
  { key: 'vibration_mm_s', label: '振动', unit: 'mm/s' },
  { key: 'current_a', label: '电流', unit: 'A' },
] as const
type MetricKey = (typeof METRIC_OPTIONS)[number]['key']

type TelemetryPoint = Pick<
  TelemetryHistoryItem,
  'occurred_at' | 'temperature_c' | 'discharge_pressure_mpa' | 'vibration_mm_s' | 'current_a'
>
type AlarmStreamEntry = TelemetryAlarmPush & { received_at: string }

const RUN_STATUS_LABELS: Record<TelemetryRunStatus, string> = {
  running: '运行',
  idle: '待机',
  fault: '故障',
  stopped: '停机',
}
const ALARM_ACTION_LABELS: Record<string, string> = {
  triggered: '告警触发',
  aggregated: '持续聚合',
  recovered: '告警恢复',
}
const ALARM_ACTION_TONES: Record<string, 'danger' | 'warning' | 'success'> = {
  triggered: 'danger',
  aggregated: 'warning',
  recovered: 'success',
}
const SOCKET_STATUS_LABELS: Record<TelemetrySocketStatus, string> = {
  connecting: '实时推送连接中',
  connected: '实时推送已连接',
  reconnecting: '实时推送重连中',
  disconnected: '实时推送已断开',
}
const SOCKET_STATUS_TONES: Record<TelemetrySocketStatus, string> = {
  connecting: 'warning',
  connected: 'success',
  reconnecting: 'warning',
  disconnected: 'danger',
}
const HISTORY_LIMIT = 60
const ALARM_STREAM_LIMIT = 20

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

const telemetryByEquipment = ref<Record<number, TelemetryItem>>({})
const telemetryServerTime = ref<string | null>(null)
const staleAfterSeconds = ref(30)
const telemetryError = ref('')
const selectedEquipmentId = ref<number | null>(null)
const selectedMetric = ref<MetricKey>('temperature_c')
const historyPoints = ref<TelemetryPoint[]>([])
const historyLoading = ref(false)
const historyError = ref('')
const socketStatus = ref<TelemetrySocketStatus>('disconnected')
const lastFrameAt = ref<string | null>(null)
const alarmStream = ref<AlarmStreamEntry[]>([])

const now = ref(new Date())
let clockTimer: number | undefined
let refreshTimer: number | undefined
let historySeq = 0
let telemetrySocket: TelemetrySocket | null = null

const roleLabel = computed(() => (auth.user ? ROLE_LABELS[auth.user.role] : '未登录'))
const isSupervisor = computed(() => auth.user?.role === 'supervisor')

const openWorkOrders = computed(() =>
  workOrders.value.filter((order) => !CLOSED_STATUSES.has(order.status)),
)
const pausedOrders = computed(
  () => openWorkOrders.value.filter((order) => order.status === 'paused').length,
)
const telemetryOnlineCount = computed(
  () => Object.values(telemetryByEquipment.value).filter((item) => item.online).length,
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
  {
    label: '遥测在线',
    value: telemetryOnlineCount.value,
    hint: '模拟设备遥测（MQTT）',
    tone: telemetryOnlineCount.value > 0 ? 'success' : 'info',
  },
])

const socketStatusLabel = computed(() => SOCKET_STATUS_LABELS[socketStatus.value])
const socketStatusTone = computed(() => SOCKET_STATUS_TONES[socketStatus.value])
const socketInterrupted = computed(
  () => socketStatus.value !== 'connected' && socketStatus.value !== 'connecting',
)

const selectedEquipment = computed(
  () => equipment.value.find((item) => item.id === selectedEquipmentId.value) ?? null,
)
const selectedTelemetry = computed(() => {
  if (selectedEquipmentId.value === null) return null
  return telemetryByEquipment.value[selectedEquipmentId.value] ?? null
})
const selectedMetricOption = computed(
  () => METRIC_OPTIONS.find((option) => option.key === selectedMetric.value) ?? METRIC_OPTIONS[0],
)
const chartPoints = computed(() =>
  historyPoints.value.map((point) => ({
    occurred_at: point.occurred_at,
    value: point[selectedMetric.value],
  })),
)
const currentMetricTiles = computed(() => {
  const item = selectedTelemetry.value
  return METRIC_OPTIONS.map((option) => ({
    key: option.key,
    label: option.label,
    unit: option.unit,
    value: item ? item[option.key] ?? null : null,
    warn: isMetricWarn(option.key, item ? item[option.key] ?? null : null),
  }))
})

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

const telemetryLineOption = computed<EChartsOption>(() => {
  const metric = selectedMetricOption.value
  const points = chartPoints.value.filter((point) => point.value !== null)
  return {
    grid: { left: 52, right: 18, top: 26, bottom: 28 },
    tooltip: { trigger: 'axis' },
    xAxis: {
      type: 'category',
      data: points.map((point) => formatClockTime(point.occurred_at)),
      axisLabel: { color: '#5c6b67', fontSize: 10 },
      axisLine: { lineStyle: { color: '#d8e0dc' } },
    },
    yAxis: {
      type: 'value',
      name: metric.unit,
      scale: true,
      nameTextStyle: { color: '#5c6b67', fontSize: 10 },
      axisLabel: { color: '#5c6b67', fontSize: 10 },
      splitLine: { lineStyle: { color: '#edf1ef' } },
    },
    series: [
      {
        name: metric.label,
        type: 'line',
        smooth: true,
        symbol: 'circle',
        symbolSize: 4,
        showSymbol: false,
        lineStyle: { color: '#17707a', width: 2 },
        itemStyle: { color: '#17707a' },
        areaStyle: { color: 'rgba(23, 112, 122, 0.10)' },
        data: points.map((point) => point.value),
      },
    ],
  }
})

function isMetricWarn(key: MetricKey, value: number | null): boolean {
  if (value === null) return false
  if (key === 'temperature_c') return value >= 100
  if (key === 'discharge_pressure_mpa') return value <= 0.55
  if (key === 'vibration_mm_s') return value >= 7.1
  return false
}

function formatMetric(value: number | null | undefined, fallback = '—'): string {
  if (value === null || value === undefined || Number.isNaN(Number(value))) return fallback
  return Number(value).toFixed(2)
}

function formatClockTime(value: string | null | undefined): string {
  if (!value) return '—'
  const date = new Date(value)
  if (Number.isNaN(date.getTime())) return '—'
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${pad(date.getHours())}:${pad(date.getMinutes())}:${pad(date.getSeconds())}`
}

function telemetryOf(equipmentId: number): TelemetryItem | undefined {
  return telemetryByEquipment.value[equipmentId]
}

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
    const response = await listWorkOrders({ page, size: 100 }, { passive: true })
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
    const response = await listSourceEvents(
      { dedup_review_status: 'pending', page: 1, size: 5 },
      { passive: true },
    )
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

async function loadHistory(equipmentId: number): Promise<void> {
  const seq = ++historySeq
  historyLoading.value = true
  historyError.value = ''
  try {
    const response = await listEquipmentTelemetry(equipmentId, HISTORY_LIMIT, { passive: true })
    if (seq !== historySeq || selectedEquipmentId.value !== equipmentId) return
    historyPoints.value = response.items.map((item) => ({
      occurred_at: item.occurred_at,
      temperature_c: item.temperature_c,
      discharge_pressure_mpa: item.discharge_pressure_mpa,
      vibration_mm_s: item.vibration_mm_s,
      current_a: item.current_a,
    }))
  } catch (error) {
    if (seq !== historySeq) return
    historyError.value = normalizeApiError(error).message
  } finally {
    if (seq === historySeq) historyLoading.value = false
  }
}

function appendLivePoint(item: TelemetryItem, frameSentAt: string): void {
  const {
    temperature_c: temperatureC,
    discharge_pressure_mpa: dischargePressureMpa,
    vibration_mm_s: vibrationMmS,
    current_a: currentA,
  } = item
  if (
    temperatureC === null ||
    temperatureC === undefined ||
    dischargePressureMpa === null ||
    dischargePressureMpa === undefined ||
    vibrationMmS === null ||
    vibrationMmS === undefined ||
    currentA === null ||
    currentA === undefined
  ) {
    return
  }
  const occurredAt = item.occurred_at ?? item.last_seen_at ?? frameSentAt
  const numericPoint: TelemetryPoint = {
    occurred_at: occurredAt,
    temperature_c: temperatureC,
    discharge_pressure_mpa: dischargePressureMpa,
    vibration_mm_s: vibrationMmS,
    current_a: currentA,
  }
  const existing = historyPoints.value.filter((entry) => entry.occurred_at !== occurredAt)
  existing.push(numericPoint)
  existing.sort((a, b) => new Date(a.occurred_at).getTime() - new Date(b.occurred_at).getTime())
  historyPoints.value = existing.slice(-HISTORY_LIMIT)
}

function pickDefaultEquipment(snapshot: TelemetryLatestResponse): number | null {
  const withTelemetry = snapshot.items.find((item) => Boolean(item.last_seen_at))
  return (
    withTelemetry?.equipment_id ??
    snapshot.items[0]?.equipment_id ??
    equipment.value[0]?.id ??
    null
  )
}

function applyLatestSnapshot(snapshot: TelemetryLatestResponse, reloadHistory: boolean): void {
  telemetryError.value = ''
  telemetryServerTime.value = snapshot.server_time
  staleAfterSeconds.value = snapshot.stale_after_seconds
  const map: Record<number, TelemetryItem> = {}
  for (const item of snapshot.items) map[item.equipment_id] = item
  telemetryByEquipment.value = map
  if (selectedEquipmentId.value === null) {
    selectedEquipmentId.value = pickDefaultEquipment(snapshot)
  } else if (!snapshot.items.some((item) => item.equipment_id === selectedEquipmentId.value)) {
    selectedEquipmentId.value = pickDefaultEquipment(snapshot)
  }
  if (reloadHistory && selectedEquipmentId.value !== null) {
    void loadHistory(selectedEquipmentId.value)
  }
}

async function loadTelemetryLatest(): Promise<void> {
  telemetryError.value = ''
  try {
    const snapshot = await getLatestTelemetry({ passive: true })
    applyLatestSnapshot(snapshot, true)
  } catch (error) {
    telemetryError.value = normalizeApiError(error).message
  }
}

async function refreshSummaries(): Promise<void> {
  try {
    const [equipmentList, orders] = await Promise.all([
      listAllEquipment({ passive: true }),
      loadAllWorkOrders(),
    ])
    equipment.value = equipmentList
    workOrders.value = orders
    lastLoadedAt.value = new Date()
    if (isSupervisor.value) void loadSourceEvents()
  } catch {
    // 保留上一份摘要，下一次告警或手动刷新会重试
  }
}

function scheduleSummaryRefresh(): void {
  if (refreshTimer !== undefined) window.clearTimeout(refreshTimer)
  refreshTimer = window.setTimeout(() => {
    refreshTimer = undefined
    void refreshSummaries()
  }, 400)
}

function handleAlarm(frame: { sent_at: string; data: TelemetryAlarmPush }): void {
  lastFrameAt.value = frame.sent_at
  alarmStream.value = [
    { ...frame.data, received_at: frame.sent_at },
    ...alarmStream.value,
  ].slice(0, ALARM_STREAM_LIMIT)
  scheduleSummaryRefresh()
}

function connectTelemetry(): void {
  if (!telemetrySocket) return
  telemetrySocket.connect()
}

async function load(): Promise<void> {
  loading.value = true
  errorMessage.value = ''
  try {
    const [equipmentList, orders] = await Promise.all([
      listAllEquipment({ passive: true }),
      loadAllWorkOrders(),
      loadTelemetryLatest(),
    ])
    equipment.value = equipmentList
    workOrders.value = orders
    lastLoadedAt.value = new Date()
    if (selectedEquipmentId.value === null && equipmentList.length > 0) {
      selectedEquipmentId.value = equipmentList[0].id
    }
  } catch (error) {
    errorMessage.value = normalizeApiError(error).message
  } finally {
    loading.value = false
  }
  await loadSourceEvents()
}

watch(selectedEquipmentId, (equipmentId) => {
  if (equipmentId !== null) {
    historyPoints.value = []
    void loadHistory(equipmentId)
  }
})

watch(
  () => auth.user?.id ?? null,
  (userId, previous) => {
    telemetrySocket?.close()
    if (userId !== null) {
      connectTelemetry()
      if (previous !== undefined && previous !== null && previous !== userId) {
        void load()
      }
    }
  },
)

onMounted(() => {
  telemetrySocket = createTelemetrySocket({
    onStatus: (status) => {
      socketStatus.value = status
    },
    onSnapshot: (frame) => {
      lastFrameAt.value = frame.sent_at
      applyLatestSnapshot(frame.data, true)
    },
    onTelemetry: (frame) => {
      lastFrameAt.value = frame.sent_at
      telemetryByEquipment.value = {
        ...telemetryByEquipment.value,
        [frame.data.equipment_id]: frame.data,
      }
      if (frame.data.equipment_id === selectedEquipmentId.value) {
        appendLivePoint(frame.data, frame.sent_at)
      }
    },
    onAlarm: handleAlarm,
  })
  connectTelemetry()
  load()
  clockTimer = window.setInterval(() => {
    now.value = new Date()
  }, 1000)
})

onBeforeUnmount(() => {
  if (clockTimer !== undefined) window.clearInterval(clockTimer)
  if (refreshTimer !== undefined) window.clearTimeout(refreshTimer)
  telemetrySocket?.close()
  telemetrySocket = null
})
</script>

<template>
  <div class="page dash-page">
    <section class="dash-head">
      <div>
        <div class="dash-eyebrow mono-num">EQUIP OPS / PHASE 2</div>
        <h1 class="page-title">工厂设备监控大屏</h1>
        <p class="page-subtitle">
          设备状态、开放工单与实时遥测总览；模拟空压机经 MQTT 上报，后端阈值判定与 WebSocket 实时推送。
        </p>
      </div>
      <div class="dash-control">
        <div
          class="dash-control-item telemetry-connection"
          :data-status="socketStatus"
          data-testid="telemetry-connection"
        >
          <span>实时推送</span>
          <strong>
            <i class="connection-dot" :data-tone="socketStatusTone" />
            {{ socketStatusLabel }}
          </strong>
          <em class="mono-num connection-last">
            {{ lastFrameAt ? `最后帧 ${formatClockTime(lastFrameAt)}` : '尚未收到实时帧' }}
          </em>
        </div>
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
          <section class="panel telemetry-panel" data-testid="telemetry-panel">
            <div class="panel-head telemetry-panel-head">
              <div class="telemetry-panel-title">
                <h2 class="panel-title">实时遥测 · 模拟空压机</h2>
                <span class="simulated-badge">模拟设备遥测（MQTT）</span>
              </div>
              <div class="telemetry-selector">
                <span>设备</span>
                <el-select
                  v-model="selectedEquipmentId"
                  size="small"
                  placeholder="选择设备"
                  style="width: 230px"
                  data-testid="telemetry-equipment-select"
                >
                  <el-option
                    v-for="item in equipment"
                    :key="item.id"
                    :label="`${item.asset_code} · ${item.name}`"
                    :value="item.id"
                  />
                </el-select>
              </div>
            </div>
            <div class="panel-body">
              <div v-if="telemetryError" class="error-banner" role="alert">
                遥测快照加载失败：{{ telemetryError }}
                <el-button text type="primary" @click="loadTelemetryLatest">重试</el-button>
              </div>
              <div v-if="selectedEquipmentId === null" class="empty-block">
                <strong>暂无设备</strong>当前账号可见范围内没有设备台账。
              </div>
              <template v-else>
                <div class="telemetry-status-row">
                  <div>
                    <strong class="mono-num">{{ selectedEquipment?.asset_code || '—' }}</strong>
                    <span>{{ selectedEquipment?.name || '未选择设备' }}</span>
                    <span v-if="selectedTelemetry?.run_status" class="run-status-tag">
                      工况：{{ RUN_STATUS_LABELS[selectedTelemetry.run_status] || selectedTelemetry.run_status }}
                    </span>
                  </div>
                  <div class="telemetry-status-meta">
                    <StatusPill
                      v-if="selectedTelemetry?.last_seen_at"
                      :label="selectedTelemetry.online ? '遥测在线' : '遥测离线'"
                      :tone="selectedTelemetry.online ? 'success' : 'warning'"
                    />
                    <span v-else class="no-telemetry-tag">暂无遥测</span>
                    <span>最后上报 {{ formatDateTimeWithSeconds(selectedTelemetry?.last_seen_at) }}</span>
                    <span v-if="selectedTelemetry">
                      活跃告警 {{ selectedTelemetry.active_alarm_count }} 条
                    </span>
                  </div>
                </div>

                <div class="telemetry-tiles">
                  <div
                    v-for="tile in currentMetricTiles"
                    :key="tile.key"
                    class="telemetry-tile"
                    :data-warn="tile.warn ? 'true' : 'false'"
                  >
                    <span class="telemetry-tile-label">{{ tile.label }}</span>
                    <strong class="mono-num">{{ formatMetric(tile.value) }}</strong>
                    <span class="telemetry-tile-unit">{{ tile.unit }}</span>
                  </div>
                </div>

                <div
                  v-if="socketInterrupted"
                  class="offline-warning"
                  role="status"
                  data-testid="telemetry-offline-hint"
                >
                  {{ socketStatusLabel }}，当前保留最近一次遥测值（最后帧
                  {{ lastFrameAt ? formatClockTime(lastFrameAt) : '—' }}），不代表实时状态。
                </div>

                <div class="telemetry-chart-head">
                  <div class="metric-switch" role="group" aria-label="遥测指标切换">
                    <button
                      v-for="option in METRIC_OPTIONS"
                      :key="option.key"
                      type="button"
                      class="metric-switch-btn"
                      :data-active="selectedMetric === option.key ? 'true' : 'false'"
                      @click="selectedMetric = option.key"
                    >
                      {{ option.label }}
                    </button>
                  </div>
                  <span class="panel-meta">
                    {{ selectedMetricOption.label }}（{{ selectedMetricOption.unit }}）· 最近
                    {{ chartPoints.length }} / {{ HISTORY_LIMIT }} 点
                  </span>
                </div>

                <div v-if="historyError" class="error-banner" role="alert">
                  遥测历史加载失败：{{ historyError }}
                  <el-button text type="primary" @click="selectedEquipmentId !== null && loadHistory(selectedEquipmentId)">
                    重试
                  </el-button>
                </div>
                <div v-else-if="historyLoading && chartPoints.length === 0" class="empty-inline">
                  正在加载该设备最近 {{ HISTORY_LIMIT }} 条遥测…
                </div>
                <div v-else-if="chartPoints.length === 0" class="empty-inline">
                  该设备暂无遥测数据。启动模拟空压机（MQTT）后，实时参数与曲线会显示在这里。
                </div>
                <EChart v-else :option="telemetryLineOption" height="230px" />
              </template>
            </div>
          </section>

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
                      <div
                        v-if="telemetryOf(item.id)?.last_seen_at"
                        class="eq-telemetry"
                        :data-online="telemetryOf(item.id)?.online ? 'true' : 'false'"
                      >
                        <span class="eq-tel-status">
                          <i class="connection-dot" :data-tone="telemetryOf(item.id)?.online ? 'success' : 'warning'" />
                          {{ telemetryOf(item.id)?.online ? '遥测在线' : '遥测离线' }}
                        </span>
                        <span class="mono-num">{{ formatMetric(telemetryOf(item.id)?.temperature_c) }}℃</span>
                        <span class="mono-num">{{ formatMetric(telemetryOf(item.id)?.discharge_pressure_mpa) }}MPa</span>
                        <span class="mono-num">{{ formatMetric(telemetryOf(item.id)?.vibration_mm_s) }}mm/s</span>
                      </div>
                      <div v-else class="eq-telemetry" data-online="false">
                        <span class="eq-tel-status">暂无遥测</span>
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
          <section class="panel" data-testid="alarm-stream">
            <div class="panel-head">
              <h2 class="panel-title">实时告警流</h2>
              <span class="panel-meta">最新 {{ alarmStream.length }} / {{ ALARM_STREAM_LIMIT }} 条 · 模拟遥测</span>
            </div>
            <div class="panel-body alarm-list">
              <div v-if="alarmStream.length === 0" class="empty-inline">
                尚无实时告警事件。模拟空压机越过阈值后，触发、聚合与恢复事件会实时出现在这里。
              </div>
              <button
                v-for="(event, index) in alarmStream"
                :key="`${event.received_at}-${index}`"
                type="button"
                class="alarm-row"
                :data-action="event.action"
                :disabled="!event.work_order_id"
                @click="goWorkOrder(event.work_order_id ?? 0)"
              >
                <div class="alarm-row-top">
                  <StatusPill
                    :label="ALARM_ACTION_LABELS[event.action] || event.action"
                    :tone="ALARM_ACTION_TONES[event.action] || 'info'"
                  />
                  <span class="mono-num">{{ event.asset_code }}</span>
                </div>
                <div class="alarm-row-title">
                  {{ event.fault_type_name || event.fault_type_code }}
                  <span v-if="event.order_no" class="mono-num">· {{ event.order_no }}</span>
                </div>
                <div class="alarm-row-meta">
                  <span v-if="event.occurrence_count != null">持续 {{ event.occurrence_count }} 次</span>
                  <span>{{ formatDateTimeWithSeconds(event.received_at) }}</span>
                  <span v-if="event.work_order_id">查看工单 →</span>
                </div>
              </button>
              <div v-if="socketInterrupted && alarmStream.length > 0" class="offline-inline">
                {{ socketStatusLabel }}，告警流暂停更新；保留最近 {{ alarmStream.length }} 条。
              </div>
            </div>
          </section>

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
            </div>
          </section>
        </aside>
      </div>

      <div class="dash-foot">
        <span v-if="lastLoadedAt">
          摘要更新于 {{ formatDateTimeWithSeconds(lastLoadedAt.toISOString()) }} · 手动刷新
        </span>
        <span v-if="lastFrameAt">
          · 最后实时帧 {{ formatDateTimeWithSeconds(lastFrameAt) }}
        </span>
        · 遥测为模拟设备数据（MQTT），阈值 {{ staleAfterSeconds }}s 离线判定，非真实工厂采集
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
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;
  font-weight: 600;
}

.connection-last {
  color: #9eb0ac;
  font-size: 10px;
  font-style: normal;
}

.connection-dot {
  display: inline-block;
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: #8a9693;
  flex: none;
}

.connection-dot[data-tone='success'] {
  background: #46b37f;
  box-shadow: 0 0 0 2px rgba(70, 179, 127, 0.2);
}

.connection-dot[data-tone='warning'] {
  background: #e0a52a;
  box-shadow: 0 0 0 2px rgba(224, 165, 42, 0.22);
}

.connection-dot[data-tone='danger'] {
  background: #e06456;
  box-shadow: 0 0 0 2px rgba(224, 100, 86, 0.22);
}

.dash-metrics {
  display: grid;
  grid-template-columns: repeat(7, minmax(0, 1fr));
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

.telemetry-panel-head {
  gap: 12px;
  flex-wrap: wrap;
}

.telemetry-panel-title {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.simulated-badge {
  padding: 2px 7px;
  border: 1px solid #e0b25c;
  border-radius: 2px;
  background: #fdf6e8;
  color: #7a5200;
  font-size: 10px;
  font-weight: 600;
  letter-spacing: 0.02em;
}

.telemetry-selector {
  display: flex;
  align-items: center;
  gap: 7px;
  color: var(--eq-muted);
  font-size: 11px;
}

.telemetry-status-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  margin-bottom: 10px;
  font-size: 12px;
}

.telemetry-status-row > div {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.telemetry-status-row .mono-num {
  color: var(--eq-primary);
  font-weight: 700;
}

.telemetry-status-meta {
  color: var(--eq-muted);
  font-size: 11px;
}

.run-status-tag,
.no-telemetry-tag {
  padding: 1px 6px;
  border-radius: 2px;
  background: #eef3f1;
  color: var(--eq-ink-soft);
  font-size: 11px;
}

.telemetry-tiles {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 10px;
  margin-bottom: 12px;
}

.telemetry-tile {
  display: grid;
  grid-template-columns: auto 1fr;
  align-items: baseline;
  column-gap: 5px;
  row-gap: 2px;
  padding: 9px 11px;
  border: 1px solid var(--eq-line);
  border-left: 3px solid var(--eq-primary);
  border-radius: 4px;
  background: #fbfcfb;
}

.telemetry-tile[data-warn='true'] {
  border-left-color: #c0392b;
  background: #fdf3f1;
}

.telemetry-tile-label {
  grid-column: 1 / -1;
  color: var(--eq-muted);
  font-size: 11px;
}

.telemetry-tile strong {
  font-size: 22px;
  line-height: 1.1;
}

.telemetry-tile[data-warn='true'] strong {
  color: #a92f23;
}

.telemetry-tile-unit {
  color: var(--eq-muted);
  font-size: 11px;
}

.offline-warning,
.offline-inline {
  padding: 8px 10px;
  border-left: 3px solid #d88a00;
  background: #fdf6e8;
  color: #6d4700;
  font-size: 11px;
  line-height: 1.5;
}

.offline-warning {
  margin-bottom: 10px;
}

.telemetry-chart-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
  margin: 4px 0 6px;
}

.metric-switch {
  display: inline-flex;
  border: 1px solid var(--eq-line);
  border-radius: 3px;
  overflow: hidden;
}

.metric-switch-btn {
  padding: 4px 10px;
  border: 0;
  border-right: 1px solid var(--eq-line);
  background: #fff;
  color: var(--eq-ink-soft);
  font-size: 11px;
  cursor: pointer;
}

.metric-switch-btn:last-child {
  border-right: 0;
}

.metric-switch-btn[data-active='true'] {
  background: var(--eq-primary);
  color: #fff;
  font-weight: 600;
}

.alarm-list {
  display: grid;
  gap: 8px;
  max-height: 360px;
  overflow-y: auto;
}

.alarm-row {
  display: grid;
  gap: 4px;
  width: 100%;
  text-align: left;
  padding: 9px 10px;
  border: 1px solid var(--eq-line);
  border-left: 3px solid #c0392b;
  border-radius: 4px;
  background: #fbfcfb;
  cursor: pointer;
}

.alarm-row[data-action='aggregated'] {
  border-left-color: #d88a00;
}

.alarm-row[data-action='recovered'] {
  border-left-color: #2f7d5b;
}

.alarm-row:disabled {
  cursor: default;
  opacity: 1;
}

.alarm-row:not(:disabled):hover {
  border-color: var(--eq-primary);
}

.alarm-row-top {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  font-size: 12px;
}

.alarm-row-title {
  font-size: 12px;
  font-weight: 600;
}

.alarm-row-meta {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
  color: var(--eq-muted);
  font-size: 11px;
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

.eq-telemetry {
  display: flex;
  align-items: center;
  gap: 7px;
  flex-wrap: wrap;
  padding: 4px 6px;
  border-radius: 3px;
  background: #eef5f2;
  color: var(--eq-ink-soft);
  font-size: 10px;
}

.eq-telemetry[data-online='false'] {
  background: #f3f1ec;
  color: var(--eq-muted);
}

.eq-tel-status {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-weight: 600;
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

.dash-foot {
  color: var(--eq-muted);
  font-size: 11px;
  text-align: right;
  display: flex;
  justify-content: flex-end;
  gap: 6px;
  flex-wrap: wrap;
}

@media (max-width: 1250px) {
  .dash-metrics {
    grid-template-columns: repeat(4, minmax(0, 1fr));
  }
}

@media (max-width: 1120px) {
  .dash-grid {
    grid-template-columns: 1fr;
  }
}

@media (max-width: 760px) {
  .dash-metrics {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }

  .telemetry-tiles {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
</style>