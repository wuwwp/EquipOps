<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { getSlaReport, listAllEquipment, listSpareParts, listWorkOrders } from '@/api/endpoints'
import { normalizeApiError } from '@/api/client'
import type {
  Equipment,
  EquipmentStatus,
  SlaReportResponse,
  SparePartFull,
  WorkOrderBasicFull,
  WorkOrderBasicStorekeeper,
  WorkOrderStatus,
} from '@/api/types'
import EChart from '@/components/EChart.vue'
import StatusPill from '@/components/StatusPill.vue'
import {
  decimalToCents,
  formatDateTimeWithSeconds,
  formatQuantity,
  isLowStock,
} from '@/utils/format'
import {
  EQUIPMENT_STATUS_LABELS,
  EQUIPMENT_STATUS_TONES,
  WORK_ORDER_STATUS_LABELS,
  WORK_ORDER_STATUS_TONES,
} from '@/utils/labels'
import type { EChartsOption } from 'echarts'

type WorkOrderBrief = WorkOrderBasicFull | WorkOrderBasicStorekeeper

const WORK_ORDER_STATUS_ORDER: WorkOrderStatus[] = [
  'pending_dispatch',
  'assigned',
  'accepted',
  'in_progress',
  'paused',
  'pending_acceptance',
  'returned',
  'pending_close',
  'completed',
  'cancelled',
]

const WORK_ORDER_STATUS_COLORS: Record<WorkOrderStatus, string> = {
  pending_dispatch: '#d88a00',
  assigned: '#4b7fa8',
  accepted: '#4b7fa8',
  in_progress: '#17646b',
  paused: '#b7791f',
  pending_acceptance: '#7c5cbf',
  returned: '#c0392b',
  pending_close: '#2f7d5b',
  completed: '#6b7a76',
  cancelled: '#9aa3a0',
}

const EQUIPMENT_STATUS_COLORS: Record<EquipmentStatus, string> = {
  running: '#2f7d5b',
  down: '#c0392b',
  maintenance: '#d88a00',
  retired: '#8a9693',
}

const equipment = ref<Equipment[]>([])
const workOrders = ref<WorkOrderBrief[]>([])
const spareParts = ref<SparePartFull[]>([])
const loading = ref(false)
const loadedAt = ref<Date | null>(null)
const errors = reactive({
  equipment: '',
  workOrders: '',
  spareParts: '',
  sla: '',
})
const slaReport = ref<SlaReportResponse | null>(null)
const slaFrom = ref('')
const slaTo = ref('')
const slaLoading = ref(false)

function formatLocalMinute(date: Date): string {
  const pad = (value: number) => String(value).padStart(2, '0')
  return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}T${pad(date.getHours())}:${pad(date.getMinutes())}`
}

function toShanghaiIso(value: string): string {
  return value.length === 16 ? `${value}:00+08:00` : `${value}+08:00`
}

function formatRate(rate: number | null): string {
  if (rate === null) return '—'
  return `${(rate * 100).toFixed(2)}%`
}

function initSlaRange(): void {
  if (slaFrom.value && slaTo.value) return
  const now = new Date()
  const from = new Date(now.getTime() - 30 * 24 * 60 * 60 * 1000)
  slaFrom.value = formatLocalMinute(from)
  slaTo.value = formatLocalMinute(now)
}

async function loadSlaSection(): Promise<void> {
  if (!slaFrom.value || !slaTo.value) return
  slaLoading.value = true
  try {
    slaReport.value = await getSlaReport({
      from: toShanghaiIso(slaFrom.value),
      to: toShanghaiIso(slaTo.value),
    })
    errors.sla = ''
  } catch (error) {
    slaReport.value = null
    errors.sla = normalizeApiError(error).message
  } finally {
    slaLoading.value = false
  }
}

const openOrderCount = computed(
  () => workOrders.value.filter((order) => order.status !== 'completed' && order.status !== 'cancelled').length,
)

const equipmentStatusEntries = computed(() =>
  (Object.keys(EQUIPMENT_STATUS_LABELS) as EquipmentStatus[])
    .map((status) => ({
      status,
      label: EQUIPMENT_STATUS_LABELS[status],
      count: equipment.value.filter((item) => item.status === status).length,
    }))
    .filter((entry) => entry.count > 0),
)

const workOrderStatusEntries = computed(() =>
  WORK_ORDER_STATUS_ORDER.map((status) => ({
    status,
    label: WORK_ORDER_STATUS_LABELS[status],
    count: workOrders.value.filter((order) => order.status === status).length,
  })).filter((entry) => entry.count > 0),
)

const faultTypeEntries = computed(() => {
  const counts = new Map<string, number>()
  for (const order of workOrders.value) {
    const name =
      'fault_type_name' in order && order.fault_type_name
        ? order.fault_type_name
        : order.fault_type_code
    counts.set(name, (counts.get(name) ?? 0) + 1)
  }
  return Array.from(counts.entries())
    .sort((a, b) => b[1] - a[1] || a[0].localeCompare(b[0]))
    .slice(0, 8)
    .map(([name, count]) => ({ name, count }))
})

const lowStockParts = computed(() =>
  spareParts.value.filter((part) => isLowStock(part.available_quantity, part.safety_stock)),
)

const reservedPartCount = computed(
  () => spareParts.value.filter((part) => decimalToCents(part.reserved_quantity) > 0n).length,
)

const equipmentOption = computed<EChartsOption>(() => ({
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
      radius: ['50%', '72%'],
      center: ['50%', '43%'],
      label: { show: false },
      labelLine: { show: false },
      data: equipmentStatusEntries.value.map((entry) => ({
        name: entry.label,
        value: entry.count,
        itemStyle: { color: EQUIPMENT_STATUS_COLORS[entry.status] },
      })),
    },
  ],
}))

const workOrderStatusOption = computed<EChartsOption>(() => ({
  grid: { left: 92, right: 24, top: 8, bottom: 24 },
  tooltip: { trigger: 'axis', axisPointer: { type: 'shadow' } },
  xAxis: {
    type: 'value',
    minInterval: 1,
    splitLine: { lineStyle: { color: '#e3e8e4' } },
    axisLabel: { fontSize: 11, color: '#5c6b67' },
  },
  yAxis: {
    type: 'category',
    inverse: true,
    data: workOrderStatusEntries.value.map((entry) => entry.label),
    axisTick: { show: false },
    axisLine: { show: false },
    axisLabel: { fontSize: 11, color: '#33413e' },
  },
  series: [
    {
      name: '工单数',
      type: 'bar',
      barMaxWidth: 14,
      data: workOrderStatusEntries.value.map((entry) => ({
        value: entry.count,
        itemStyle: { color: WORK_ORDER_STATUS_COLORS[entry.status] },
      })),
    },
  ],
}))

const faultTypeOption = computed<EChartsOption>(() => ({
  grid: { left: 128, right: 24, top: 8, bottom: 24 },
  tooltip: { trigger: 'axis', axisPointer: { type: 'shadow' } },
  xAxis: {
    type: 'value',
    minInterval: 1,
    splitLine: { lineStyle: { color: '#e3e8e4' } },
    axisLabel: { fontSize: 11, color: '#5c6b67' },
  },
  yAxis: {
    type: 'category',
    inverse: true,
    data: faultTypeEntries.value.map((entry) => entry.name),
    axisTick: { show: false },
    axisLine: { show: false },
    axisLabel: { fontSize: 11, color: '#33413e', width: 110, overflow: 'truncate' },
  },
  series: [
    {
      name: '工单数',
      type: 'bar',
      barMaxWidth: 14,
      data: faultTypeEntries.value.map((entry) => entry.count),
      itemStyle: { color: '#17646b' },
    },
  ],
}))

async function loadEquipmentSection(): Promise<void> {
  try {
    equipment.value = await listAllEquipment()
    errors.equipment = ''
  } catch (error) {
    equipment.value = []
    errors.equipment = normalizeApiError(error).message
  }
}

async function loadWorkOrderSection(): Promise<void> {
  try {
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
    workOrders.value = collected
    errors.workOrders = ''
  } catch (error) {
    workOrders.value = []
    errors.workOrders = normalizeApiError(error).message
  }
}

async function loadSparePartSection(): Promise<void> {
  try {
    const collected: SparePartFull[] = []
    let page = 1
    let total = 0
    do {
      const response = await listSpareParts({ page, size: 100 })
      for (const item of response.items) {
        if ('on_hand_quantity' in item) collected.push(item)
      }
      total = response.total
      if (response.items.length === 0) break
      page += 1
    } while (collected.length < total)
    spareParts.value = collected
    errors.spareParts = ''
  } catch (error) {
    spareParts.value = []
    errors.spareParts = normalizeApiError(error).message
  }
}

async function load(): Promise<void> {
  loading.value = true
  initSlaRange()
  await Promise.all([loadEquipmentSection(), loadWorkOrderSection(), loadSparePartSection(), loadSlaSection()])
  loadedAt.value = new Date()
  loading.value = false
}

onMounted(load)
</script>

<template>
  <div class="page analytics-page">
    <div class="page-head">
      <div>
        <h1 class="page-title">运维分析</h1>
        <p class="page-subtitle">
          基于当前接口可见数据的设备、工单与备件基础汇总，以及后端正式 SLA 超时率报表；其余未接入指标明确标注待接入，不用分页列表伪造全量指标。
        </p>
      </div>
      <div class="page-actions">
        <span v-if="loadedAt" class="loaded-at mono-num">
          更新于 {{ formatDateTimeWithSeconds(loadedAt.toISOString()) }}
        </span>
        <el-button :loading="loading" @click="load">刷新数据</el-button>
      </div>
    </div>

    <section class="summary-strip">
      <div class="summary-card">
        <span>设备总数</span>
        <strong class="mono-num">{{ errors.equipment ? '—' : equipment.length }}</strong>
      </div>
      <div class="summary-card">
        <span>工单总数</span>
        <strong class="mono-num">{{ errors.workOrders ? '—' : workOrders.length }}</strong>
      </div>
      <div class="summary-card">
        <span>开放工单</span>
        <strong class="mono-num">{{ errors.workOrders ? '—' : openOrderCount }}</strong>
      </div>
      <div class="summary-card">
        <span>备件种类</span>
        <strong class="mono-num">{{ errors.spareParts ? '—' : spareParts.length }}</strong>
      </div>
    </section>

    <div class="analytics-grid">
      <section class="panel">
        <div class="panel-head">
          <h2 class="panel-title">设备状态分布</h2>
          <span class="panel-meta">来自设备台账</span>
        </div>
        <div class="panel-body">
          <div v-if="errors.equipment" class="error-banner" role="alert">
            {{ errors.equipment }}
            <el-button text type="primary" @click="load">重新加载</el-button>
          </div>
          <div v-else-if="equipment.length === 0" class="empty-inline">暂无可统计的设备。</div>
          <EChart v-else :option="equipmentOption" height="280px" />
        </div>
      </section>

      <section class="panel">
        <div class="panel-head">
          <h2 class="panel-title">工单状态分布</h2>
          <span class="panel-meta">共 {{ workOrders.length }} 张工单</span>
        </div>
        <div class="panel-body">
          <div v-if="errors.workOrders" class="error-banner" role="alert">
            {{ errors.workOrders }}
            <el-button text type="primary" @click="load">重新加载</el-button>
          </div>
          <div v-else-if="workOrders.length === 0" class="empty-inline">暂无可统计的工单。</div>
          <EChart v-else :option="workOrderStatusOption" height="280px" />
        </div>
      </section>

      <section class="panel">
        <div class="panel-head">
          <h2 class="panel-title">故障类型分布</h2>
          <span class="panel-meta">按工单故障类型计数 · 显示前 8</span>
        </div>
        <div class="panel-body">
          <div v-if="errors.workOrders" class="error-banner" role="alert">
            {{ errors.workOrders }}
            <el-button text type="primary" @click="load">重新加载</el-button>
          </div>
          <div v-else-if="faultTypeEntries.length === 0" class="empty-inline">暂无可统计的故障类型。</div>
          <EChart v-else :option="faultTypeOption" height="300px" />
        </div>
      </section>

      <section class="panel">
        <div class="panel-head">
          <h2 class="panel-title">备件库存概况</h2>
          <span class="panel-meta">来自备件台账（主管视图）</span>
        </div>
        <div class="panel-body">
          <div v-if="errors.spareParts" class="error-banner" role="alert">
            {{ errors.spareParts }}
            <el-button text type="primary" @click="load">重新加载</el-button>
          </div>
          <template v-else>
            <div class="spare-summary">
              <div class="spare-stat">
                <span>备件种类</span>
                <strong class="mono-num">{{ spareParts.length }}</strong>
              </div>
              <div class="spare-stat" :class="{ danger: lowStockParts.length > 0 }">
                <span>低于安全库存</span>
                <strong class="mono-num">{{ lowStockParts.length }}</strong>
              </div>
              <div class="spare-stat">
                <span>存在预占的备件</span>
                <strong class="mono-num">{{ reservedPartCount }}</strong>
              </div>
            </div>

            <div v-if="spareParts.length === 0" class="empty-inline">暂无备件数据。</div>
            <div v-else-if="lowStockParts.length === 0" class="empty-inline">
              当前没有低于安全库存的备件。
            </div>
            <div v-else class="low-stock-list">
              <div class="low-stock-title">低库存清单</div>
              <article v-for="part in lowStockParts" :key="part.id" class="low-stock-row">
                <div>
                  <strong>{{ part.name }}</strong>
                  <span class="mono-num part-code">{{ part.part_code }}</span>
                </div>
                <div class="low-stock-nums">
                  <span>
                    可用
                    <strong class="mono-num danger-text">{{ formatQuantity(part.available_quantity) }}</strong>
                    {{ part.unit }}
                  </span>
                  <span>
                    安全库存
                    <strong class="mono-num">{{ formatQuantity(part.safety_stock) }}</strong>
                    {{ part.unit }}
                  </span>
                </div>
              </article>
            </div>
          </template>
        </div>
      </section>
    </div>

    <section class="panel" style="margin-bottom: 16px">
      <div class="panel-head">
        <h2 class="panel-title">SLA 超时率</h2>
        <span class="panel-meta">{{ slaReport?.timezone || 'Asia/Shanghai' }} · 创建时间区间 [from, to)</span>
      </div>
      <div class="panel-body">
        <div class="scope-note" style="display: flex; flex-wrap: wrap; gap: 8px; align-items: center; margin-bottom: 12px">
          <label>
            开始
            <el-date-picker
              v-model="slaFrom"
              type="datetime"
              value-format="YYYY-MM-DDTHH:mm"
              format="YYYY-MM-DD HH:mm"
              size="small"
              :clearable="false"
            />
          </label>
          <label>
            结束
            <el-date-picker
              v-model="slaTo"
              type="datetime"
              value-format="YYYY-MM-DDTHH:mm"
              format="YYYY-MM-DD HH:mm"
              size="small"
              :clearable="false"
            />
          </label>
          <el-button size="small" :loading="slaLoading" @click="loadSlaSection">查询 SLA</el-button>
          <span class="panel-meta">区间最长 366 天；无有效样本显示 —</span>
        </div>
        <div v-if="errors.sla" class="error-banner" role="alert">
          {{ errors.sla }}
          <el-button text type="primary" @click="loadSlaSection">重新加载</el-button>
        </div>
        <div v-else class="summary-strip" style="margin-bottom: 0">
          <div class="summary-card">
            <span>响应超时率</span>
            <strong class="mono-num">{{ slaReport ? formatRate(slaReport.response.overdueRate) : '—' }}</strong>
            <span v-if="slaReport" class="mono-num">
              超时 {{ slaReport.response.breachedCount }} / 有效 {{ slaReport.response.validCount }}
            </span>
          </div>
          <div class="summary-card">
            <span>首次提交验收超时率</span>
            <strong class="mono-num">{{ slaReport ? formatRate(slaReport.resolve.overdueRate) : '—' }}</strong>
            <span v-if="slaReport" class="mono-num">
              超时 {{ slaReport.resolve.breachedCount }} / 有效 {{ slaReport.resolve.validCount }}
            </span>
          </div>
        </div>
        <p v-if="slaReport" class="scope-note" style="margin-top: 10px">{{ slaReport.definition }}</p>
      </div>
    </section>

    <section class="panel pending-panel">
      <div class="panel-head">
        <h2 class="panel-title">正式指标（待接入）</h2>
        <span class="panel-meta">其余正式指标待后续接口接入后按 docs/operations-rules.md 口径展示</span>
      </div>
      <div class="panel-body">
        <div class="pending-grid">
          <article v-for="item in [
            { name: '故障排行', desc: '按设备 / 故障类型统计高频故障 TOP N' },
            { name: 'MTTR', desc: '平均修复时长，需按维修周期与停机区间汇总' },
            { name: '停机时长 / 停机率', desc: '需停机事件与统计时间范围汇总接口' },
            { name: '备件消耗', desc: '按工单或维修周期统计已发料消耗' },
          ]" :key="item.name" class="pending-item">
            <div class="pending-head">
              <strong>{{ item.name }}</strong>
              <StatusPill label="待接入" tone="neutral" />
            </div>
            <p>{{ item.desc }}</p>
          </article>
        </div>
        <p class="scope-note">
          当前页面只展示现有接口可直接获得的基础分布与库存概况，不计算或展示未经后端确认的正式指标。
        </p>
      </div>
    </section>
  </div>
</template>

<style scoped>
.loaded-at {
  color: var(--eq-muted);
  font-size: 11px;
}

.summary-strip {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 12px;
  margin-bottom: 16px;
}

.summary-card {
  border: 1px solid var(--eq-line);
  border-radius: 4px;
  background: #fff;
  padding: 12px 14px;
  display: grid;
  gap: 4px;
}

.summary-card span {
  color: var(--eq-muted);
  font-size: 11px;
}

.summary-card strong {
  font-size: 24px;
  line-height: 1.1;
}

.analytics-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 16px;
  margin-bottom: 16px;
}

.spare-summary {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 8px;
  margin-bottom: 12px;
}

.spare-stat {
  border: 1px solid var(--eq-line);
  border-radius: 4px;
  padding: 8px 10px;
  display: grid;
  gap: 2px;
  background: #fbfcfb;
}

.spare-stat span {
  color: var(--eq-muted);
  font-size: 10px;
}

.spare-stat strong {
  font-size: 18px;
}

.spare-stat.danger strong {
  color: var(--eq-red);
}

.low-stock-title {
  font-size: 12px;
  font-weight: 600;
  margin-bottom: 6px;
}

.low-stock-list {
  max-height: 190px;
  overflow-y: auto;
}

.low-stock-row {
  display: flex;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
  padding: 7px 0;
  border-top: 1px dashed var(--eq-line);
  font-size: 12px;
}

.part-code {
  margin-left: 7px;
  color: var(--eq-muted);
  font-size: 11px;
}

.low-stock-nums {
  display: flex;
  gap: 12px;
  color: var(--eq-muted);
  font-size: 11px;
}

.low-stock-nums strong {
  font-weight: 700;
  color: var(--eq-ink);
}

.low-stock-nums .danger-text,
.danger-text {
  color: var(--eq-red);
}

.pending-grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(210px, 1fr));
  gap: 10px;
}

.pending-item {
  border: 1px solid var(--eq-line);
  border-radius: 4px;
  background: #fbfcfb;
  padding: 10px 12px;
}

.pending-head {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 8px;
  font-size: 13px;
}

.pending-item p {
  margin: 6px 0 0;
  color: var(--eq-muted);
  font-size: 11px;
  line-height: 1.55;
}

.scope-note {
  margin: 12px 0 0;
  color: var(--eq-muted);
  font-size: 11px;
  line-height: 1.6;
}

@media (max-width: 1120px) {
  .analytics-grid {
    grid-template-columns: 1fr;
  }

  .summary-strip {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
</style>