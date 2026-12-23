<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { listEquipment } from '@/api/endpoints'
import { normalizeApiError } from '@/api/client'
import type { Equipment, EquipmentStatus } from '@/api/types'
import StatusPill from '@/components/StatusPill.vue'
import {
  CRITICALITY_LABELS,
  EQUIPMENT_STATUS_LABELS,
  EQUIPMENT_STATUS_TONES,
} from '@/utils/labels'

const router = useRouter()

const allItems = ref<Equipment[]>([])
const loading = ref(false)
const errorMessage = ref('')
const keyword = ref('')
const statusFilter = ref<EquipmentStatus | ''>('')
const page = ref(1)
const pageSize = 12

const scanDialogOpen = ref(false)
const scanToken = ref('')

const filteredItems = computed(() => {
  const kw = keyword.value.trim().toLowerCase()
  return allItems.value.filter((item) => {
    if (statusFilter.value && item.status !== statusFilter.value) return false
    if (!kw) return true
    return [item.asset_code, item.name, item.equipment_type, item.workshop, item.location || '']
      .some((field) => field.toLowerCase().includes(kw))
  })
})

const pagedItems = computed(() => {
  const start = (page.value - 1) * pageSize
  return filteredItems.value.slice(start, start + pageSize)
})

watch([keyword, statusFilter], () => {
  page.value = 1
})

async function load(): Promise<void> {
  loading.value = true
  errorMessage.value = ''
  try {
    const collected: Equipment[] = []
    let current = 1
    let total = 0
    do {
      const response = await listEquipment({ page: current, size: 100 })
      collected.push(...response.items)
      total = response.total
      if (response.items.length === 0) break
      current += 1
    } while (collected.length < total)
    allItems.value = collected
  } catch (error) {
    errorMessage.value = normalizeApiError(error).message
  } finally {
    loading.value = false
  }
}

function openScanDialog(): void {
  scanToken.value = ''
  scanDialogOpen.value = true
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

function openDetail(item: Equipment): void {
  router.push({ name: 'equipment-detail', params: { id: item.id } })
}

onMounted(load)
</script>

<template>
  <div class="page">
    <div class="page-head">
      <div>
        <h1 class="page-title">设备台账</h1>
        <p class="page-subtitle">按资产编号、名称、类型和位置查找设备，查看设备当前状态与关联工单。</p>
      </div>
      <div class="page-actions">
        <el-button @click="load">刷新</el-button>
        <el-button type="primary" @click="openScanDialog">扫码查询</el-button>
      </div>
    </div>

    <section class="panel">
      <div class="panel-head panel-head-wrap">
        <div class="filter-row">
          <el-input
            v-model="keyword"
            placeholder="搜索资产编号 / 名称 / 类型 / 位置"
            clearable
            style="width: 300px"
          />
          <el-select v-model="statusFilter" placeholder="全部状态" clearable style="width: 140px">
            <el-option
              v-for="(label, value) in EQUIPMENT_STATUS_LABELS"
              :key="value"
              :label="label"
              :value="value"
            />
          </el-select>
        </div>
        <div class="panel-meta">共 {{ filteredItems.length }} 台设备</div>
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
                <th>资产编号</th>
                <th>设备名称</th>
                <th>类型</th>
                <th>车间 / 位置</th>
                <th>关键度</th>
                <th>状态</th>
                <th class="col-action">操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="item in pagedItems" :key="item.id" @click="openDetail(item)">
                <td class="mono-num">{{ item.asset_code }}</td>
                <td>
                  <strong>{{ item.name }}</strong>
                </td>
                <td>{{ item.equipment_type }}</td>
                <td>
                  <div>{{ item.workshop }}</div>
                  <div v-if="item.location" class="cell-sub">{{ item.location }}</div>
                </td>
                <td>{{ CRITICALITY_LABELS[item.criticality] }}</td>
                <td>
                  <StatusPill
                    :label="EQUIPMENT_STATUS_LABELS[item.status]"
                    :tone="EQUIPMENT_STATUS_TONES[item.status]"
                  />
                </td>
                <td class="col-action">
                  <el-button text type="primary" @click.stop="openDetail(item)">查看详情</el-button>
                </td>
              </tr>
              <tr v-if="!loading && pagedItems.length === 0">
                <td colspan="7" class="empty-cell">
                  {{ allItems.length === 0 ? '当前没有可见的设备档案。' : '没有符合筛选条件的设备。' }}
                </td>
              </tr>
            </tbody>
          </table>
        </div>

        <div v-if="filteredItems.length > pageSize" class="pagination-row">
          <el-pagination
            v-model:current-page="page"
            layout="prev, pager, next, total"
            :page-size="pageSize"
            :total="filteredItems.length"
            background
          />
        </div>
      </div>
    </section>

    <el-dialog v-model="scanDialogOpen" title="扫码查询" width="420px">
      <p class="dialog-hint">输入设备二维码上的令牌，查看设备当前状态和未关闭工单。</p>
      <el-input
        v-model="scanToken"
        placeholder="设备二维码令牌"
        clearable
        @keyup.enter="submitScan"
      />
      <template #footer>
        <el-button @click="scanDialogOpen = false">取消</el-button>
        <el-button type="primary" @click="submitScan">查询</el-button>
      </template>
    </el-dialog>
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
  letter-spacing: 0.03em;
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

.col-action {
  width: 120px;
  text-align: right;
}

.cell-sub {
  color: var(--eq-muted);
  font-size: 11px;
  margin-top: 2px;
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

.dialog-hint {
  margin: 0 0 12px;
  color: var(--eq-muted);
  font-size: 13px;
  line-height: 1.6;
}
</style>