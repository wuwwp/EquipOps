<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { getEquipment, listWorkOrders } from '@/api/endpoints'
import { normalizeApiError } from '@/api/client'
import type {
  Equipment,
  IntakeResult,
  WorkOrderBasicFull,
  WorkOrderBasicStorekeeper,
} from '@/api/types'
import SimulatedAlarmDialog from '@/components/SimulatedAlarmDialog.vue'
import StatusPill from '@/components/StatusPill.vue'
import { useAuthStore } from '@/stores/auth'
import { formatDateTime } from '@/utils/format'
import {
  CRITICALITY_LABELS,
  EQUIPMENT_STATUS_LABELS,
  EQUIPMENT_STATUS_TONES,
  PRIORITY_LABELS,
  PRIORITY_TONES,
  WORK_ORDER_STATUS_LABELS,
  WORK_ORDER_STATUS_TONES,
} from '@/utils/labels'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()

const equipment = ref<Equipment | null>(null)
const workOrders = ref<Array<WorkOrderBasicFull | WorkOrderBasicStorekeeper>>([])
const loading = ref(false)
const errorMessage = ref('')
const workOrderError = ref('')

const equipmentId = computed(() => Number(route.params.id))
const isStorekeeperView = computed(() => auth.user?.role === 'storekeeper')
const isSupervisor = computed(() => auth.user?.role === 'supervisor')
const alarmDialogOpen = ref(false)

function handleAlarmCreated(result: IntakeResult): void {
  router.push({ name: 'work-order-detail', params: { id: result.work_order_id } })
}

function isFullOrder(order: WorkOrderBasicFull | WorkOrderBasicStorekeeper): order is WorkOrderBasicFull {
  return 'equipment_name' in order
}

async function load(): Promise<void> {
  if (!Number.isInteger(equipmentId.value) || equipmentId.value <= 0) {
    errorMessage.value = '设备编号无效。'
    return
  }
  loading.value = true
  errorMessage.value = ''
  workOrderError.value = ''
  try {
    equipment.value = await getEquipment(equipmentId.value)
  } catch (error) {
    equipment.value = null
    errorMessage.value = normalizeApiError(error).message
    loading.value = false
    return
  }
  try {
    const response = await listWorkOrders({ equipment_id: equipmentId.value, page: 1, size: 20 })
    workOrders.value = [...response.items]
  } catch (error) {
    workOrders.value = []
    workOrderError.value = normalizeApiError(error).message
  } finally {
    loading.value = false
  }
}

onMounted(load)
watch(equipmentId, load)
</script>

<template>
  <div class="page">
    <div class="page-head">
      <div>
        <div class="breadcrumb-line">
          <el-button text @click="router.push('/equipment')">← 设备台账</el-button>
        </div>
        <h1 class="page-title">{{ equipment ? equipment.name : '设备详情' }}</h1>
        <p v-if="equipment" class="page-subtitle">
          <span class="mono-num">{{ equipment.asset_code }}</span>
          · {{ equipment.equipment_type }} · {{ equipment.workshop }}
        </p>
      </div>
      <div class="page-actions">
        <el-button @click="load">刷新</el-button>
        <el-button v-if="isSupervisor && equipment" type="warning" plain @click="alarmDialogOpen = true">
          模拟告警
        </el-button>
        <el-button v-if="equipment" @click="router.push({ name: 'work-orders', query: { equipment_id: String(equipment.id) } })">
          查看全部工单
        </el-button>
      </div>
    </div>

    <div v-if="errorMessage" class="error-banner" role="alert">
      {{ errorMessage }}
      <el-button text type="primary" @click="router.push('/equipment')">返回设备台账</el-button>
    </div>

    <template v-else>
      <section class="panel" v-loading="loading">
        <div class="panel-head">
          <h2 class="panel-title">设备档案</h2>
          <StatusPill
            v-if="equipment"
            :label="EQUIPMENT_STATUS_LABELS[equipment.status]"
            :tone="EQUIPMENT_STATUS_TONES[equipment.status]"
          />
        </div>
        <div v-if="equipment" class="panel-body">
          <dl class="detail-grid">
            <div>
              <dt>资产编号</dt>
              <dd class="mono-num">{{ equipment.asset_code }}</dd>
            </div>
            <div>
              <dt>设备名称</dt>
              <dd>{{ equipment.name }}</dd>
            </div>
            <div>
              <dt>设备类型</dt>
              <dd>{{ equipment.equipment_type }}</dd>
            </div>
            <div>
              <dt>所属车间</dt>
              <dd>{{ equipment.workshop }}</dd>
            </div>
            <div>
              <dt>安装位置</dt>
              <dd>{{ equipment.location || '未登记' }}</dd>
            </div>
            <div>
              <dt>关键度</dt>
              <dd>{{ CRITICALITY_LABELS[equipment.criticality] }}</dd>
            </div>
            <div>
              <dt>投运日期</dt>
              <dd>{{ equipment.commissioned_on || '未登记' }}</dd>
            </div>
            <div>
              <dt>最近更新</dt>
              <dd>{{ formatDateTime(equipment.updated_at || equipment.created_at) }}</dd>
            </div>
          </dl>
        </div>
      </section>

      <section class="panel">
        <div class="panel-head">
          <h2 class="panel-title">关联工单</h2>
          <span class="panel-meta">最近 20 条</span>
        </div>
        <div v-if="workOrderError" class="error-banner" role="alert">
          {{ workOrderError }}
          <el-button text type="primary" @click="load">重试</el-button>
        </div>
        <div class="panel-body no-pad">
          <div class="table-wrap">
            <table class="eq-table">
              <thead>
                <tr>
                  <th>工单号</th>
                  <th v-if="!isStorekeeperView">故障 / 标题</th>
                  <th>状态</th>
                  <th v-if="!isStorekeeperView">优先级</th>
                  <th>创建时间</th>
                  <th class="col-action">操作</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="order in workOrders" :key="order.id">
                  <td class="mono-num">{{ order.order_no }}</td>
                  <td v-if="!isStorekeeperView && isFullOrder(order)">
                    <div>{{ order.title || order.fault_type_name || order.fault_type_code }}</div>
                    <div v-if="order.description" class="cell-sub">{{ order.description }}</div>
                  </td>
                  <td v-else-if="!isStorekeeperView">
                    <span class="mono-num">{{ order.fault_type_code }}</span>
                  </td>
                  <td>
                    <StatusPill
                      :label="WORK_ORDER_STATUS_LABELS[order.status]"
                      :tone="WORK_ORDER_STATUS_TONES[order.status]"
                    />
                  </td>
                  <td v-if="!isStorekeeperView && isFullOrder(order)">
                    <StatusPill
                      v-if="order.priority"
                      :label="PRIORITY_LABELS[order.priority]"
                      :tone="PRIORITY_TONES[order.priority]"
                    />
                    <span v-else>—</span>
                  </td>
                  <td>{{ formatDateTime(order.created_at) }}</td>
                  <td class="col-action">
                    <el-button
                      text
                      type="primary"
                      @click="router.push({ name: 'work-order-detail', params: { id: order.id } })"
                    >
                      查看工单
                    </el-button>
                  </td>
                </tr>
                <tr v-if="!loading && workOrders.length === 0">
                  <td :colspan="isStorekeeperView ? 5 : 6" class="empty-cell">该设备暂无可查看的关联工单。</td>
                </tr>
              </tbody>
            </table>
          </div>
        </div>
      </section>
    </template>

    <SimulatedAlarmDialog
      v-if="equipment && isSupervisor"
      v-model="alarmDialogOpen"
      :equipment-id="equipment.id"
      :equipment-label="`${equipment.asset_code} · ${equipment.name}`"
      @created="handleAlarmCreated"
    />
  </div>
</template>

<style scoped>
.breadcrumb-line {
  margin: -6px 0 6px -8px;
}

.detail-grid {
  margin: 0;
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 18px 22px;
}

.detail-grid dt {
  color: var(--eq-muted);
  font-size: 11px;
  margin-bottom: 4px;
}

.detail-grid dd {
  margin: 0;
  font-size: 13px;
  font-weight: 600;
  overflow-wrap: anywhere;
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

.col-action {
  width: 110px;
  text-align: right;
}

.cell-sub {
  color: var(--eq-muted);
  font-size: 11px;
  margin-top: 3px;
  max-width: 420px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.empty-cell {
  text-align: center;
  padding: 36px 16px;
  color: var(--eq-muted);
}

@media (max-width: 980px) {
  .detail-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
</style>