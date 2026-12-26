<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { listReturnTasks, listSpareParts, listStockMovements, receiveSparePart } from '@/api/endpoints'
import { normalizeApiError } from '@/api/client'
import type { ReturnTask, SparePartFull, StockMovement, StockMovementType } from '@/api/types'
import StatusPill from '@/components/StatusPill.vue'
import { useIdempotentAction } from '@/composables/useIdempotentAction'
import { useAuthStore } from '@/stores/auth'
import {
  decimalToCents,
  formatDateTime,
  formatQuantity,
  isDecimalString,
  isLowStock,
} from '@/utils/format'
import { MOVEMENT_TYPE_LABELS, MOVEMENT_TYPE_TONES, type StatusTone } from '@/utils/labels'

const router = useRouter()
const auth = useAuthStore()

const parts = ref<SparePartFull[]>([])
const loading = ref(false)
const errorMessage = ref('')
const keyword = ref('')
const lowStockOnly = ref(false)
const page = ref(1)
const pageSize = 20

const isStorekeeper = computed(() => auth.user?.role === 'storekeeper')

const filteredParts = computed(() => {
  const kw = keyword.value.trim().toLowerCase()
  return parts.value.filter((part) => {
    if (lowStockOnly.value && !isLowStock(part.available_quantity, part.safety_stock)) return false
    if (!kw) return true
    return [part.part_code, part.name, part.specification ?? '', part.warehouse ?? ''].some((text) =>
      text.toLowerCase().includes(kw),
    )
  })
})

const pagedParts = computed(() => {
  const start = (page.value - 1) * pageSize
  return filteredParts.value.slice(start, start + pageSize)
})

const lowStockCount = computed(
  () => parts.value.filter((part) => isLowStock(part.available_quantity, part.safety_stock)).length,
)

watch([keyword, lowStockOnly], () => {
  page.value = 1
})

watch(filteredParts, (list) => {
  const maxPage = Math.max(1, Math.ceil(list.length / pageSize))
  if (page.value > maxPage) page.value = maxPage
})

async function loadParts(): Promise<void> {
  loading.value = true
  errorMessage.value = ''
  try {
    const collected: SparePartFull[] = []
    let currentPage = 1
    let total = 0
    do {
      const response = await listSpareParts({ page: currentPage, size: 100 })
      for (const item of response.items) {
        if ('on_hand_quantity' in item) collected.push(item)
      }
      total = response.total
      if (response.items.length === 0) break
      currentPage += 1
    } while (collected.length < total)
    parts.value = collected
  } catch (error) {
    parts.value = []
    errorMessage.value = normalizeApiError(error).message
  } finally {
    loading.value = false
  }
}

/* ---------- 补货入库 ---------- */

const receiveDialogOpen = ref(false)
const receiveTarget = ref<SparePartFull | null>(null)
const receiveQuantity = ref('')
const receiveNote = ref('')
const receiveError = ref('')
const receiveAction = useIdempotentAction()

watch([receiveQuantity, receiveNote], () => receiveAction.resetKey())

function openReceive(part: SparePartFull): void {
  receiveTarget.value = part
  receiveQuantity.value = ''
  receiveNote.value = ''
  receiveError.value = ''
  receiveAction.resetKey()
  receiveDialogOpen.value = true
}

function codePointLength(value: string): number {
  return Array.from(value).length
}

async function submitReceive(): Promise<void> {
  if (receiveAction.pending.value || !receiveTarget.value) return
  receiveError.value = ''
  const raw = receiveQuantity.value.trim()
  if (!isDecimalString(raw)) {
    receiveError.value = '入库数量必须为大于 0 的数字（最多两位小数）'
    return
  }
  if (decimalToCents(raw) > 999999999999n) {
    receiveError.value = '单次入库数量不能超过 9999999999.99'
    return
  }
  const note = receiveNote.value.trim()
  if (codePointLength(note) > 255) {
    receiveError.value = '备注不能超过 255 字'
    return
  }
  const target = receiveTarget.value
  try {
    const result = await receiveAction.run((key) =>
      receiveSparePart(
        target.id,
        { quantity: raw, note: note || null },
        receiveAction.options(key),
      ),
    )
    receiveDialogOpen.value = false
    ElMessage.success(
      `已补货入库，${target.name} 当前现有 ${formatQuantity(result.spare_part.on_hand_quantity)} ${target.unit}`,
    )
    await loadParts()
  } catch (error) {
    const apiError = normalizeApiError(error)
    receiveError.value = apiError.traceId
      ? `${apiError.message}（追踪号 ${apiError.traceId}）`
      : apiError.message
  }
}

/* ---------- 库存流水 ---------- */

const movementsOpen = ref(false)
const movementPart = ref<SparePartFull | null>(null)
const movements = ref<StockMovement[]>([])
const movementsTotal = ref(0)
const movementsPage = ref(1)
const movementsPageSize = 10
const movementsLoading = ref(false)
const movementsError = ref('')

async function loadMovements(): Promise<void> {
  if (!movementPart.value) return
  movementsLoading.value = true
  movementsError.value = ''
  try {
    const response = await listStockMovements(movementPart.value.id, {
      page: movementsPage.value,
      size: movementsPageSize,
    })
    movements.value = response.items
    movementsTotal.value = response.total
  } catch (error) {
    movements.value = []
    movementsTotal.value = 0
    movementsError.value = normalizeApiError(error).message
  } finally {
    movementsLoading.value = false
  }
}

function openMovements(part: SparePartFull): void {
  movementPart.value = part
  movements.value = []
  movementsTotal.value = 0
  movementsPage.value = 1
  movementsError.value = ''
  movementsOpen.value = true
  loadMovements()
}

function changeMovementsPage(next: number): void {
  movementsPage.value = next
  loadMovements()
}

function movementLabel(type: string): string {
  return MOVEMENT_TYPE_LABELS[type as StockMovementType] ?? type
}

function movementTone(type: string): StatusTone {
  return MOVEMENT_TYPE_TONES[type as StockMovementType] ?? 'neutral'
}

/* ---------- 待退库任务 ---------- */

const returnTasks = ref<ReturnTask[]>([])
const returnTasksTotal = ref(0)
const returnTasksPage = ref(1)
const returnTasksPageSize = 10
const returnTasksLoading = ref(false)
const returnTasksError = ref('')

async function loadReturnTasks(): Promise<void> {
  returnTasksLoading.value = true
  returnTasksError.value = ''
  try {
    const response = await listReturnTasks({
      page: returnTasksPage.value,
      size: returnTasksPageSize,
    })
    returnTasks.value = response.items
    returnTasksTotal.value = response.total
  } catch (error) {
    returnTasks.value = []
    returnTasksTotal.value = 0
    returnTasksError.value = normalizeApiError(error).message
  } finally {
    returnTasksLoading.value = false
  }
}

function changeReturnTasksPage(next: number): void {
  returnTasksPage.value = next
  loadReturnTasks()
}

function openReturnTaskWorkOrder(task: ReturnTask): void {
  router.push(`/work-orders/${task.work_order_id}`)
}

function refreshAll(): void {
  loadParts()
  loadReturnTasks()
}

onMounted(() => {
  refreshAll()
})
</script>

<template>
  <div class="page">
    <div class="page-head">
      <div>
        <h1 class="page-title">备件管理</h1>
        <p class="page-subtitle">
          库存台账、待退库任务、补货入库与库存流水。补货与发料/退库由备件员操作，释放预占由主管在工单详情操作。
        </p>
      </div>
      <div class="page-actions">
        <el-button :loading="loading" @click="refreshAll">刷新</el-button>
      </div>
    </div>

    <div class="sp-stats">
      <div class="sp-stat">
        <span>备件种类</span>
        <strong>{{ parts.length }}</strong>
      </div>
      <div class="sp-stat" :class="{ warning: lowStockCount > 0 }">
        <span>低于安全库存</span>
        <strong>{{ lowStockCount }}</strong>
      </div>
      <div class="sp-stat">
        <span>当前筛选结果</span>
        <strong>{{ filteredParts.length }}</strong>
      </div>
    </div>

    <div class="sp-hint">
      <span>
        备件预占由被指派维修工在移动端工单详情发起；发料/退库在工单详情「备件预占」区由备件员操作；释放预占仅主管可操作。
      </span>
      <el-button text type="primary" @click="router.push('/work-orders')">前往工单管理</el-button>
    </div>

    <section class="panel">
      <div class="panel-head">
        <h2 class="panel-title">库存台账</h2>
        <span class="panel-meta">共 {{ filteredParts.length }} 种 · 每页 {{ pageSize }} 条</span>
      </div>
      <div class="panel-body">
        <div class="filter-bar">
          <el-input
            v-model="keyword"
            clearable
            placeholder="搜索备件编码 / 名称 / 规格 / 仓库"
            style="max-width: 340px"
          />
          <el-checkbox v-model="lowStockOnly">仅看低于安全库存</el-checkbox>
        </div>

        <div v-if="errorMessage" class="error-banner" role="alert">
          {{ errorMessage }}
          <el-button text type="primary" @click="loadParts">重试</el-button>
        </div>

        <template v-else>
          <el-table v-loading="loading" :data="pagedParts" row-key="id" empty-text="暂无匹配的备件">
            <el-table-column label="备件" min-width="230">
              <template #default="{ row }">
                <div class="part-name">{{ row.name }}</div>
                <div class="part-sub">
                  <span class="mono-num">{{ row.part_code }}</span>
                  <span v-if="row.specification"> · {{ row.specification }}</span>
                  <span v-if="row.warehouse"> · {{ row.warehouse }}</span>
                </div>
              </template>
            </el-table-column>
            <el-table-column label="单位" prop="unit" width="66" />
            <el-table-column label="现有" width="92" align="right">
              <template #default="{ row }">
                <span class="mono-num">{{ formatQuantity(row.on_hand_quantity) }}</span>
              </template>
            </el-table-column>
            <el-table-column label="预占" width="92" align="right">
              <template #default="{ row }">
                <span class="mono-num">{{ formatQuantity(row.reserved_quantity) }}</span>
              </template>
            </el-table-column>
            <el-table-column label="可用" width="136" align="right">
              <template #default="{ row }">
                <span class="mono-num" :class="{ 'low-stock': isLowStock(row.available_quantity, row.safety_stock) }">
                  {{ formatQuantity(row.available_quantity) }}
                </span>
                <StatusPill
                  v-if="isLowStock(row.available_quantity, row.safety_stock)"
                  label="低库存"
                  tone="danger"
                />
              </template>
            </el-table-column>
            <el-table-column label="安全库存" width="94" align="right">
              <template #default="{ row }">
                <span class="mono-num">{{ formatQuantity(row.safety_stock) }}</span>
              </template>
            </el-table-column>
            <el-table-column label="已发料" width="92" align="right">
              <template #default="{ row }">
                <span class="mono-num">{{ formatQuantity(row.issued_quantity) }}</span>
              </template>
            </el-table-column>
            <el-table-column label="已退库" width="92" align="right">
              <template #default="{ row }">
                <span class="mono-num">{{ formatQuantity(row.returned_quantity) }}</span>
              </template>
            </el-table-column>
            <el-table-column label="操作" width="170" fixed="right">
              <template #default="{ row }">
                <el-button v-if="isStorekeeper" size="small" type="primary" plain @click="openReceive(row)">
                  补货
                </el-button>
                <el-button size="small" @click="openMovements(row)">流水</el-button>
              </template>
            </el-table-column>
          </el-table>

          <div v-if="filteredParts.length > pageSize" class="pager">
            <el-pagination
              v-model:current-page="page"
              :page-size="pageSize"
              :total="filteredParts.length"
              layout="total, prev, pager, next"
            />
          </div>
        </template>
      </div>
    </section>

    <section class="panel">
      <div class="panel-head">
        <h2 class="panel-title">待退库任务</h2>
        <span class="panel-meta">共 {{ returnTasksTotal }} 项 · 仅已取消工单的已发未退备件</span>
      </div>
      <div class="panel-body">
        <div v-if="returnTasksError" class="error-banner" role="alert">
          {{ returnTasksError }}
          <el-button text type="primary" @click="loadReturnTasks">重试</el-button>
        </div>
        <template v-else>
          <el-table
            v-loading="returnTasksLoading"
            :data="returnTasks"
            row-key="reservation_id"
            empty-text="暂无待退库任务"
          >
            <el-table-column label="工单" min-width="190">
              <template #default="{ row }">
                <div class="part-name">{{ row.order_no }}</div>
                <div class="part-sub">
                  <span>#{{ row.work_order_id }} · 取消于 {{ formatDateTime(row.cancelled_at) }}</span>
                </div>
              </template>
            </el-table-column>
            <el-table-column label="备件" min-width="200">
              <template #default="{ row }">
                <div class="part-name">{{ row.part_name }}</div>
                <div class="part-sub">
                  <span class="mono-num">{{ row.part_code }}</span>
                </div>
              </template>
            </el-table-column>
            <el-table-column label="单位" prop="unit" width="66" />
            <el-table-column label="已发" width="92" align="right">
              <template #default="{ row }">
                <span class="mono-num">{{ formatQuantity(row.issued_quantity) }}</span>
              </template>
            </el-table-column>
            <el-table-column label="已退" width="92" align="right">
              <template #default="{ row }">
                <span class="mono-num">{{ formatQuantity(row.returned_quantity) }}</span>
              </template>
            </el-table-column>
            <el-table-column label="待退" width="96" align="right">
              <template #default="{ row }">
                <span class="mono-num low-stock">{{ formatQuantity(row.pending_return_quantity) }}</span>
              </template>
            </el-table-column>
            <el-table-column label="操作" width="130" fixed="right">
              <template #default="{ row }">
                <el-button size="small" type="primary" plain @click="openReturnTaskWorkOrder(row)">
                  去工单处理
                </el-button>
              </template>
            </el-table-column>
          </el-table>

          <div v-if="returnTasksTotal > returnTasksPageSize" class="pager">
            <el-pagination
              :current-page="returnTasksPage"
              :page-size="returnTasksPageSize"
              :total="returnTasksTotal"
              layout="total, prev, pager, next"
              @current-change="changeReturnTasksPage"
            />
          </div>
        </template>
      </div>
    </section>

    <el-dialog
      v-model="receiveDialogOpen"
      title="补货入库"
      width="460px"
      :close-on-click-modal="false"
    >
      <div v-if="receiveTarget" class="dialog-target">
        <strong>{{ receiveTarget.name }}</strong>
        <span class="mono-num">{{ receiveTarget.part_code }} · {{ receiveTarget.unit }}</span>
      </div>
      <p v-if="receiveTarget" class="dialog-hint">
        当前现有 {{ formatQuantity(receiveTarget.on_hand_quantity) }} {{ receiveTarget.unit }}，可用
        {{ formatQuantity(receiveTarget.available_quantity) }} {{ receiveTarget.unit }}。补货只增加现有库存。
      </p>
      <el-form label-position="top" @submit.prevent>
        <el-form-item label="入库数量">
          <el-input
            v-model="receiveQuantity"
            size="large"
            inputmode="decimal"
            :disabled="receiveAction.pending.value"
            placeholder="大于 0，最多两位小数"
          />
        </el-form-item>
        <el-form-item label="备注（可选，最多 255 字）">
          <el-input
            v-model="receiveNote"
            type="textarea"
            :rows="2"
            maxlength="255"
            show-word-limit
            :disabled="receiveAction.pending.value"
            placeholder="例如采购入库单号或说明"
          />
        </el-form-item>
      </el-form>
      <div v-if="receiveError" class="dialog-error" role="alert">{{ receiveError }}</div>
      <template #footer>
        <el-button size="large" :disabled="receiveAction.pending.value" @click="receiveDialogOpen = false">
          取消
        </el-button>
        <el-button
          size="large"
          type="primary"
          :loading="receiveAction.pending.value"
          @click="submitReceive"
        >
          确认入库
        </el-button>
      </template>
    </el-dialog>

    <el-dialog
      v-model="movementsOpen"
      :title="`库存流水 · ${movementPart?.name ?? ''}`"
      width="860px"
    >
      <div class="dialog-target">
        <span class="mono-num">{{ movementPart?.part_code }}</span>
        <span v-if="movementPart">
          现有 {{ formatQuantity(movementPart.on_hand_quantity) }} {{ movementPart.unit }}
        </span>
      </div>
      <div v-if="movementsError" class="error-banner" role="alert">
        {{ movementsError }}
        <el-button text type="primary" @click="loadMovements">重试</el-button>
      </div>
      <template v-else>
        <el-table v-loading="movementsLoading" :data="movements" size="small" empty-text="暂无库存流水">
          <el-table-column label="时间" width="150">
            <template #default="{ row }">{{ formatDateTime(row.created_at) }}</template>
          </el-table-column>
          <el-table-column label="类型" width="84">
            <template #default="{ row }">
              <StatusPill
                :label="movementLabel(String(row.type))"
                :tone="movementTone(String(row.type))"
              />
            </template>
          </el-table-column>
          <el-table-column label="数量" width="88" align="right">
            <template #default="{ row }">
              <span class="mono-num">{{ formatQuantity(row.quantity) }}</span>
            </template>
          </el-table-column>
          <el-table-column label="关联工单" width="90">
            <template #default="{ row }">{{ row.work_order_id ? `#${row.work_order_id}` : '—' }}</template>
          </el-table-column>
          <el-table-column label="预占" width="80">
            <template #default="{ row }">{{ row.reservation_id ? `#${row.reservation_id}` : '—' }}</template>
          </el-table-column>
          <el-table-column label="操作人" width="76">
            <template #default="{ row }">#{{ row.operator_id }}</template>
          </el-table-column>
          <el-table-column label="备注" min-width="140">
            <template #default="{ row }">{{ row.note || '—' }}</template>
          </el-table-column>
        </el-table>
        <div v-if="movementsTotal > movementsPageSize" class="pager">
          <el-pagination
            :current-page="movementsPage"
            :page-size="movementsPageSize"
            :total="movementsTotal"
            layout="total, prev, pager, next"
            @current-change="changeMovementsPage"
          />
        </div>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.sp-stats {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 12px;
  margin-bottom: 14px;
}

.sp-stat {
  border: 1px solid var(--eq-line);
  border-radius: 4px;
  background: #fff;
  padding: 12px 14px;
  display: grid;
  gap: 4px;
}

.sp-stat span {
  color: var(--eq-muted);
  font-size: 11px;
}

.sp-stat strong {
  font-family: var(--eq-font-num);
  font-size: 22px;
  line-height: 1.1;
}

.sp-stat.warning strong {
  color: var(--eq-red);
}

.sp-hint {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  margin-bottom: 14px;
  padding: 9px 12px;
  border-left: 3px solid var(--eq-primary);
  background: var(--eq-paper-warm, #f7f8f6);
  color: var(--eq-ink-soft);
  font-size: 12px;
  line-height: 1.55;
}

.filter-bar {
  display: flex;
  align-items: center;
  gap: 14px;
  flex-wrap: wrap;
  margin-bottom: 12px;
}

.part-name {
  font-weight: 600;
  font-size: 13px;
}

.part-sub {
  margin-top: 2px;
  color: var(--eq-muted);
  font-size: 11px;
  overflow-wrap: anywhere;
}

.low-stock {
  color: var(--eq-red);
  font-weight: 700;
  margin-right: 6px;
}

.pager {
  display: flex;
  justify-content: flex-end;
  margin-top: 12px;
}

.dialog-target {
  display: flex;
  gap: 8px;
  align-items: baseline;
  flex-wrap: wrap;
  margin-bottom: 8px;
  font-size: 13px;
}

.dialog-target span {
  color: var(--eq-muted);
  font-size: 11px;
}

.dialog-hint {
  margin: 0 0 12px;
  color: var(--eq-muted);
  font-size: 12px;
  line-height: 1.6;
}

.dialog-error {
  padding: 8px 10px;
  border-left: 3px solid var(--eq-red);
  background: #fdf2f2;
  color: #9b2c2c;
  font-size: 12px;
  line-height: 1.5;
}

@media (max-width: 900px) {
  .sp-stats {
    grid-template-columns: 1fr;
  }
}
</style>