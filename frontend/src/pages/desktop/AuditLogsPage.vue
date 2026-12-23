<script setup lang="ts">
import { onMounted, reactive, ref } from 'vue'
import { listAuditLogs } from '@/api/endpoints'
import { normalizeApiError } from '@/api/client'
import type { AuditLog, Role } from '@/api/types'
import { formatDateTimeWithSeconds, stringifyJson, toOffsetIsoString } from '@/utils/format'
import { ROLE_LABELS } from '@/utils/labels'

const logs = ref<AuditLog[]>([])
const total = ref(0)
const page = ref(1)
const pageSize = 20
const loading = ref(false)
const errorMessage = ref('')

const filters = reactive({
  object_type: '',
  object_id: '',
  actor_id: '',
  action: '',
  fromLocal: '',
  toLocal: '',
})

const detailDialogOpen = ref(false)
const selectedLog = ref<AuditLog | null>(null)

async function load(): Promise<void> {
  loading.value = true
  errorMessage.value = ''
  try {
    const objectId = filters.object_id.trim() ? Number(filters.object_id) : undefined
    const actorId = filters.actor_id.trim() ? Number(filters.actor_id) : undefined
    if (objectId !== undefined && (!Number.isInteger(objectId) || objectId <= 0)) {
      errorMessage.value = '对象 ID 必须为正整数'
      loading.value = false
      return
    }
    if (actorId !== undefined && (!Number.isInteger(actorId) || actorId <= 0)) {
      errorMessage.value = '操作人 ID 必须为正整数'
      loading.value = false
      return
    }
    const response = await listAuditLogs({
      page: page.value,
      size: pageSize,
      object_type: filters.object_type.trim() || undefined,
      object_id: objectId,
      actor_id: actorId,
      action: filters.action.trim() || undefined,
      from: filters.fromLocal ? toOffsetIsoString(filters.fromLocal) : undefined,
      to: filters.toLocal ? toOffsetIsoString(filters.toLocal) : undefined,
    })
    logs.value = response.items
    total.value = response.total
  } catch (error) {
    logs.value = []
    total.value = 0
    errorMessage.value = normalizeApiError(error).message
  } finally {
    loading.value = false
  }
}

function search(): void {
  page.value = 1
  load()
}

function resetFilters(): void {
  filters.object_type = ''
  filters.object_id = ''
  filters.actor_id = ''
  filters.action = ''
  filters.fromLocal = ''
  filters.toLocal = ''
  page.value = 1
  load()
}

function changePage(next: number): void {
  page.value = next
  load()
}

function roleLabel(value: string | null | undefined): string {
  if (!value) return '—'
  return ROLE_LABELS[value as Role] ?? value
}

function openDetail(log: AuditLog): void {
  selectedLog.value = log
  detailDialogOpen.value = true
}

onMounted(load)
</script>

<template>
  <div class="page">
    <div class="page-head">
      <div>
        <h1 class="page-title">审计日志</h1>
        <p class="page-subtitle">按对象、操作人、动作和时间范围查看关键业务操作留痕，前后快照以只读 JSON 展示。</p>
      </div>
      <div class="page-actions">
        <el-button @click="load">刷新</el-button>
      </div>
    </div>

    <section class="panel">
      <div class="panel-head panel-head-wrap">
        <form class="filter-row" @submit.prevent="search">
          <el-input v-model="filters.object_type" placeholder="对象类型，如 work_order" clearable style="width: 190px" />
          <el-input v-model="filters.object_id" placeholder="对象 ID" clearable style="width: 110px" />
          <el-input v-model="filters.actor_id" placeholder="操作人 ID" clearable style="width: 110px" />
          <el-input v-model="filters.action" placeholder="动作，如 dispatch" clearable style="width: 170px" />
          <el-date-picker
            v-model="filters.fromLocal"
            type="datetime"
            value-format="YYYY-MM-DDTHH:mm:ss"
            placeholder="开始时间"
            style="width: 190px"
          />
          <el-date-picker
            v-model="filters.toLocal"
            type="datetime"
            value-format="YYYY-MM-DDTHH:mm:ss"
            placeholder="结束时间"
            style="width: 190px"
          />
          <el-button type="primary" native-type="submit">查询</el-button>
          <el-button text @click="resetFilters">清空</el-button>
        </form>
        <div class="panel-meta">共 {{ total }} 条</div>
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
                <th>时间</th>
                <th>操作人</th>
                <th>动作</th>
                <th>对象</th>
                <th>追踪号 / IP</th>
                <th class="col-action">快照</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="log in logs" :key="log.id">
                <td class="mono-num nowrap">{{ formatDateTimeWithSeconds(log.created_at) }}</td>
                <td>
                  <div>{{ log.actor_id ? `#${log.actor_id}` : '系统' }}</div>
                  <div class="cell-sub">{{ roleLabel(log.actor_role) }}</div>
                </td>
                <td class="mono-num">{{ log.action }}</td>
                <td>
                  <span class="mono-num">{{ log.object_type }}</span>
                  <span v-if="log.object_id" class="cell-sub"> #{{ log.object_id }}</span>
                </td>
                <td>
                  <div v-if="log.trace_id" class="mono-num trace">{{ log.trace_id }}</div>
                  <div class="cell-sub">{{ log.ip || '无 IP 记录' }}</div>
                </td>
                <td class="col-action">
                  <el-button text type="primary" @click="openDetail(log)">查看</el-button>
                </td>
              </tr>
              <tr v-if="!loading && logs.length === 0">
                <td colspan="6" class="empty-cell">没有符合条件的审计日志。</td>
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

    <el-dialog v-model="detailDialogOpen" title="审计记录详情" width="760px">
      <template v-if="selectedLog">
        <dl class="audit-meta">
          <div>
            <dt>日志编号</dt>
            <dd class="mono-num">#{{ selectedLog.id }}</dd>
          </div>
          <div>
            <dt>时间</dt>
            <dd>{{ formatDateTimeWithSeconds(selectedLog.created_at) }}</dd>
          </div>
          <div>
            <dt>动作</dt>
            <dd class="mono-num">{{ selectedLog.action }}</dd>
          </div>
          <div>
            <dt>对象</dt>
            <dd class="mono-num">{{ selectedLog.object_type }} #{{ selectedLog.object_id ?? '—' }}</dd>
          </div>
          <div>
            <dt>操作人</dt>
            <dd>{{ selectedLog.actor_id ? `#${selectedLog.actor_id}` : '系统' }} · {{ roleLabel(selectedLog.actor_role) }}</dd>
          </div>
          <div>
            <dt>追踪号</dt>
            <dd class="mono-num">{{ selectedLog.trace_id || '—' }}</dd>
          </div>
        </dl>
        <div class="snapshot-grid">
          <div>
            <h3>变更前（before）</h3>
            <pre class="snapshot">{{ stringifyJson(selectedLog.before) }}</pre>
          </div>
          <div>
            <h3>变更后（after）</h3>
            <pre class="snapshot">{{ stringifyJson(selectedLog.after) }}</pre>
          </div>
        </div>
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
  gap: 8px;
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
  padding: 11px 14px;
  border-bottom: 1px solid var(--eq-line);
  vertical-align: top;
}

.nowrap {
  white-space: nowrap;
}

.cell-sub {
  color: var(--eq-muted);
  font-size: 11px;
  margin-top: 2px;
}

.trace {
  font-size: 11px;
  max-width: 180px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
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

.audit-meta {
  margin: 0;
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 10px 16px;
}

.audit-meta dt {
  color: var(--eq-muted);
  font-size: 11px;
  margin-bottom: 2px;
}

.audit-meta dd {
  margin: 0;
  font-size: 12px;
  overflow-wrap: anywhere;
}

.snapshot-grid {
  margin-top: 16px;
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 12px;
}

.snapshot-grid h3 {
  font-size: 12px;
  margin-bottom: 6px;
}

.snapshot {
  margin: 0;
  padding: 10px;
  max-height: 280px;
  overflow: auto;
  background: var(--eq-ink);
  color: #dbe8e3;
  border-radius: 4px;
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 11px;
  line-height: 1.55;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}

@media (max-width: 760px) {
  .snapshot-grid,
  .audit-meta {
    grid-template-columns: 1fr;
  }
}
</style>