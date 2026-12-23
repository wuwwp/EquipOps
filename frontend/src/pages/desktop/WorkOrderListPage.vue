<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { listAllEquipment, listUsers, listWorkOrders } from '@/api/endpoints'
import { normalizeApiError } from '@/api/client'
import type {
  Equipment,
  IntakeResult,
  SlaClass,
  UserSummary,
  WorkOrderBasicFull,
  WorkOrderBasicStorekeeper,
  WorkOrderStatus,
} from '@/api/types'
import ManualWorkOrderDialog from '@/components/ManualWorkOrderDialog.vue'
import SourceDedupQueue from '@/components/SourceDedupQueue.vue'
import StatusPill from '@/components/StatusPill.vue'
import { useAuthStore } from '@/stores/auth'
import { useDictionaryStore } from '@/stores/dictionary'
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
const dictionary = useDictionaryStore()

const items = ref<Array<WorkOrderBasicFull | WorkOrderBasicStorekeeper>>([])
const total = ref(0)
const page = ref(1)
const pageSize = 15
const loading = ref(false)
const errorMessage = ref('')

const equipmentOptions = ref<Equipment[]>([])
const technicianOptions = ref<UserSummary[]>([])
const statusFilter = ref<WorkOrderStatus | ''>('')
const equipmentId = ref<number | undefined>(undefined)
const assignedTo = ref<number | undefined>(undefined)
const faultTypeCode = ref('')
const slaClass = ref<SlaClass | ''>('')
const reportDialogOpen = ref(false)

const isStorekeeperView = computed(() => auth.user?.role === 'storekeeper')
const isSupervisor = computed(() => auth.user?.role === 'supervisor')

function isFullOrder(order: WorkOrderBasicFull | WorkOrderBasicStorekeeper): order is WorkOrderBasicFull {
  return 'equipment_name' in order
}

async function load(): Promise<void> {
  loading.value = true
  errorMessage.value = ''
  try {
    const response = await listWorkOrders({
      page: page.value,
      size: pageSize,
      status: statusFilter.value || undefined,
      equipment_id: equipmentId.value || undefined,
      assigned_to: assignedTo.value || undefined,
      fault_type_code: faultTypeCode.value || undefined,
      sla_class: slaClass.value || undefined,
    })
    items.value = [...response.items]
    total.value = response.total
  } catch (error) {
    items.value = []
    total.value = 0
    errorMessage.value = normalizeApiError(error).message
  } finally {
    loading.value = false
  }
}

async function loadOptions(): Promise<void> {
  try {
    const [equipment] = await Promise.all([
      listAllEquipment(),
      dictionary.loadFaultTypes(),
      isSupervisor.value ? listUsers('technician').then((response) => {
        technicianOptions.value = response.items
      }) : Promise.resolve(),
    ])
    equipmentOptions.value = equipment
  } catch {
    // 筛选选项加载失败不阻塞工单列表；用户仍可按状态查看。
  }
}

function resetFilters(): void {
  statusFilter.value = ''
  equipmentId.value = undefined
  assignedTo.value = undefined
  faultTypeCode.value = ''
  slaClass.value = ''
  page.value = 1
  router.replace({ name: 'work-orders' })
  load()
}

function handleCreated(result: IntakeResult): void {
  if (result.work_order_id) {
    router.push({ name: 'work-order-detail', params: { id: result.work_order_id } })
  }
}

function changePage(next: number): void {
  page.value = next
  load()
}

watch([statusFilter, equipmentId, assignedTo, faultTypeCode, slaClass], () => {
  page.value = 1
  load()
})

onMounted(async () => {
  const queryEquipment = Number(route.query.equipment_id)
  if (Number.isInteger(queryEquipment) && queryEquipment > 0) {
    equipmentId.value = queryEquipment
  }
  await Promise.all([load(), loadOptions()])
})
</script>

<template>
  <div class="page">
    <div class="page-head">
      <div>
        <h1 class="page-title">工单管理</h1>
        <p class="page-subtitle">按状态、设备、故障类型和 SLA 等级筛选工单，进入详情处理全流程。</p>
      </div>
      <div class="page-actions">
        <el-button @click="load">刷新</el-button>
        <el-button v-if="isSupervisor" type="primary" @click="reportDialogOpen = true">
          新建报修
        </el-button>
      </div>
    </div>

    <section class="panel">
      <div class="panel-head panel-head-wrap">
        <div class="filter-row">
          <el-select v-model="statusFilter" placeholder="全部状态" clearable style="width: 150px">
            <el-option
              v-for="(label, value) in WORK_ORDER_STATUS_LABELS"
              :key="value"
              :label="label"
              :value="value"
            />
          </el-select>
          <el-select v-model="equipmentId" placeholder="全部设备" clearable filterable style="width: 220px">
            <el-option
              v-for="item in equipmentOptions"
              :key="item.id"
              :label="`${item.asset_code} · ${item.name}`"
              :value="item.id"
            />
          </el-select>
          <el-select v-model="faultTypeCode" placeholder="全部故障类型" clearable filterable style="width: 170px">
            <el-option
              v-for="item in dictionary.faultTypes"
              :key="item.code"
              :label="item.name"
              :value="item.code"
            />
          </el-select>
          <el-select
            v-if="isSupervisor"
            v-model="assignedTo"
            placeholder="全部维修工"
            clearable
            filterable
            style="width: 170px"
          >
            <el-option
              v-for="tech in technicianOptions"
              :key="tech.id"
              :label="tech.workshop ? `${tech.display_name}（${tech.workshop}）` : tech.display_name"
              :value="tech.id"
            />
          </el-select>
          <el-select v-model="slaClass" placeholder="全部 SLA 等级" clearable style="width: 150px">
            <el-option
              v-for="(label, value) in SLA_CLASS_LABELS"
              :key="value"
              :label="label"
              :value="value"
            />
          </el-select>
          <el-button text @click="resetFilters">清空筛选</el-button>
        </div>
        <div class="panel-meta">共 {{ total }} 条工单</div>
      </div>

      <div v-if="errorMessage" class="error-banner" role="alert">
        {{ errorMessage }}
        <el-button text type="primary" @click="load">重试</el-button>
      </div>

      <div class="panel-body no-pad">
        <div class="table-wrap" v-loading="loading">
          <table class="eq-table">
            <thead>
              <tr>
                <th>工单号 / 故障</th>
                <th>设备</th>
                <th>状态</th>
                <th v-if="!isStorekeeperView">优先级 / SLA</th>
                <th v-if="!isStorekeeperView">维修工</th>
                <th>创建时间</th>
                <th class="col-action">操作</th>
              </tr>
            </thead>
            <tbody>
              <tr
                v-for="order in items"
                :key="order.id"
                @click="router.push({ name: 'work-order-detail', params: { id: order.id } })"
              >
                <td>
                  <div class="mono-num order-no">{{ order.order_no }}</div>
                  <div class="cell-sub">
                    {{ isFullOrder(order) ? (order.title || order.fault_type_name || order.fault_type_code) : order.fault_type_code }}
                  </div>
                </td>
                <td>
                  <div class="mono-num">{{ order.equipment_asset_code }}</div>
                  <div v-if="isFullOrder(order) && order.equipment_name" class="cell-sub">
                    {{ order.equipment_name }}<span v-if="order.workshop"> · {{ order.workshop }}</span>
                  </div>
                </td>
                <td>
                  <StatusPill
                    :label="WORK_ORDER_STATUS_LABELS[order.status]"
                    :tone="WORK_ORDER_STATUS_TONES[order.status]"
                  />
                </td>
                <td v-if="!isStorekeeperView && isFullOrder(order)">
                  <div class="pill-stack">
                    <StatusPill
                      v-if="order.priority"
                      :label="PRIORITY_LABELS[order.priority]"
                      :tone="PRIORITY_TONES[order.priority]"
                    />
                    <span v-if="order.sla_class" class="sla-tag">{{ SLA_CLASS_LABELS[order.sla_class] }}</span>
                  </div>
                </td>
                <td v-if="!isStorekeeperView && isFullOrder(order)">
                  {{ order.assigned_to ? `#${order.assigned_to}` : '待派单' }}
                </td>
                <td>{{ formatDateTime(order.created_at) }}</td>
                <td class="col-action">
                  <el-button
                    text
                    type="primary"
                    @click.stop="router.push({ name: 'work-order-detail', params: { id: order.id } })"
                  >
                    查看
                  </el-button>
                </td>
              </tr>
              <tr v-if="!loading && items.length === 0">
                <td :colspan="isStorekeeperView ? 5 : 7" class="empty-cell">没有符合条件的工单。</td>
              </tr>
            </tbody>
          </table>
        </div>

        <div v-if="total > pageSize" class="pagination-row">
          <el-pagination
            :current-page="page"
            layout="prev, pager, next, total"
            :page-size="pageSize"
            :total="total"
            background
            @current-change="changePage"
          />
        </div>
      </div>
    </section>

    <SourceDedupQueue v-if="isSupervisor" />

    <ManualWorkOrderDialog v-model="reportDialogOpen" @created="handleCreated" />
  </div>
</template>

<style scoped>
.panel-head-wrap {
  flex-wrap: wrap;
  gap: 12px;
}

.filter-row {
  display: flex;
  gap: 10px;
  flex-wrap: wrap;
  align-items: center;
}

.panel-meta {
  color: var(--eq-muted);
  font-size: 12px;
}

.no-pad {
  padding: 0;
}

.table-wrap {
  overflow-x: auto;
}

.eq-table {
  width: 100%;
  border-collapse: collapse;
  font-size: 13px;
}

.eq-table th {
  text-align: left;
  padding: 11px 14px;
  background: var(--eq-panel-muted);
  color: var(--eq-muted);
  font-size: 11px;
  font-weight: 600;
  white-space: nowrap;
  border-bottom: 1px solid var(--eq-line);
}

.eq-table td {
  padding: 12px 14px;
  border-bottom: 1px solid var(--eq-line);
  vertical-align: middle;
}

.eq-table tbody tr {
  cursor: pointer;
}

.eq-table tbody tr:hover {
  background: #f8faf8;
}

.order-no {
  font-weight: 700;
  font-size: 12px;
}

.cell-sub {
  color: var(--eq-muted);
  font-size: 11px;
  margin-top: 2px;
}

.pill-stack {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
}

.sla-tag {
  font-family: var(--eq-font-num);
  font-size: 11px;
  color: var(--eq-ink-soft);
  border: 1px solid var(--eq-line);
  border-radius: 3px;
  padding: 2px 6px;
}

.col-action {
  width: 80px;
  text-align: right;
}

.empty-cell {
  text-align: center;
  padding: 36px 16px;
  color: var(--eq-muted);
}

.pagination-row {
  display: flex;
  justify-content: flex-end;
  padding: 14px;
  border-top: 1px solid var(--eq-line);
}
</style>