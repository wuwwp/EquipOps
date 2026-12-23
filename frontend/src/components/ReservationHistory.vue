<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  issueReservation,
  releaseReservation,
  returnReservation,
} from '@/api/endpoints'
import { normalizeApiError } from '@/api/client'
import type {
  ReservationFull,
  ReservationSummary,
  ReservationTechnician,
} from '@/api/types'
import StatusPill from '@/components/StatusPill.vue'
import { useIdempotentAction } from '@/composables/useIdempotentAction'
import { useAuthStore } from '@/stores/auth'
import {
  centsToDecimalString,
  decimalToCents,
  formatDateTime,
  formatQuantity,
  isDecimalString,
} from '@/utils/format'
import {
  RESERVATION_STATUS_LABELS,
  RESERVATION_STATUS_TONES,
} from '@/utils/labels'

type ReservationItem = ReservationFull | ReservationTechnician | ReservationSummary

const props = defineProps<{
  reservations: ReservationItem[]
  actions?: boolean
  workOrderId?: number
}>()

const emit = defineEmits<{
  (e: 'refresh'): void
}>()

const auth = useAuthStore()
const isStorekeeper = computed(() => auth.user?.role === 'storekeeper')
const isSupervisor = computed(() => auth.user?.role === 'supervisor')
const canManage = computed(
  () =>
    props.actions === true &&
    typeof props.workOrderId === 'number' &&
    props.workOrderId > 0 &&
    (isStorekeeper.value || isSupervisor.value),
)

function remainingCents(item: ReservationItem): bigint {
  return (
    decimalToCents(item.quantity) -
    decimalToCents(item.issued_quantity) -
    decimalToCents(item.released_quantity)
  )
}

function returnableCents(item: ReservationItem): bigint {
  return decimalToCents(item.issued_quantity) - decimalToCents(item.returned_quantity)
}

function quantityText(cents: bigint): string {
  return formatQuantity(centsToDecimalString(cents))
}

function canIssue(item: ReservationItem): boolean {
  return (
    canManage.value &&
    isStorekeeper.value &&
    (item.status === 'active' || item.status === 'partially_issued') &&
    remainingCents(item) > 0n
  )
}

function canReturn(item: ReservationItem): boolean {
  return (
    canManage.value &&
    isStorekeeper.value &&
    (item.status === 'issued' ||
      item.status === 'partially_issued' ||
      item.status === 'released') &&
    returnableCents(item) > 0n
  )
}

function canRelease(item: ReservationItem): boolean {
  return (
    canManage.value &&
    isSupervisor.value &&
    (item.status === 'active' || item.status === 'partially_issued') &&
    remainingCents(item) > 0n
  )
}

const dialogMode = ref<'issue' | 'return' | null>(null)
const dialogTarget = ref<ReservationItem | null>(null)
const dialogQuantity = ref('')
const dialogError = ref('')

const issueAction = useIdempotentAction()
const returnAction = useIdempotentAction()
const releaseAction = useIdempotentAction()
const releaseTargetId = ref<number | null>(null)

watch(dialogQuantity, () => {
  issueAction.resetKey()
  returnAction.resetKey()
})

const dialogPending = computed(() =>
  dialogMode.value === 'issue' ? issueAction.pending.value : returnAction.pending.value,
)

const dialogVisible = computed({
  get: () => dialogMode.value !== null,
  set: (value: boolean) => {
    if (!value && !dialogPending.value) {
      dialogMode.value = null
      dialogTarget.value = null
    }
  },
})

function openIssue(item: ReservationItem): void {
  dialogMode.value = 'issue'
  dialogTarget.value = item
  dialogQuantity.value = quantityText(remainingCents(item))
  dialogError.value = ''
  issueAction.resetKey()
}

function openReturn(item: ReservationItem): void {
  dialogMode.value = 'return'
  dialogTarget.value = item
  dialogQuantity.value = quantityText(returnableCents(item))
  dialogError.value = ''
  returnAction.resetKey()
}

async function submitDialog(): Promise<void> {
  if (!dialogMode.value || !dialogTarget.value || dialogPending.value) return
  dialogError.value = ''
  const target = dialogTarget.value
  const mode = dialogMode.value
  const raw = dialogQuantity.value.trim()
  if (!isDecimalString(raw)) {
    dialogError.value = '数量必须为大于 0 的数字（最多两位小数）'
    return
  }
  const inputCents = decimalToCents(raw)
  const maxCents = mode === 'issue' ? remainingCents(target) : returnableCents(target)
  if (inputCents > maxCents) {
    dialogError.value =
      mode === 'issue'
        ? `发料数量不能超过预占剩余 ${quantityText(maxCents)} ${target.unit}`
        : `退库数量不能超过已发料未退数量 ${quantityText(maxCents)} ${target.unit}`
    return
  }
  const action = mode === 'issue' ? issueAction : returnAction
  try {
    await action.run((key) =>
      mode === 'issue'
        ? issueReservation(target.id, { quantity: raw }, { idempotencyKey: key })
        : returnReservation(target.id, { quantity: raw }, { idempotencyKey: key }),
    )
    ElMessage.success(mode === 'issue' ? '已发料' : '已退库')
    dialogMode.value = null
    dialogTarget.value = null
    emit('refresh')
  } catch (error) {
    const apiError = normalizeApiError(error)
    dialogError.value = apiError.traceId
      ? `${apiError.message}（追踪号 ${apiError.traceId}）`
      : apiError.message
  }
}

async function release(item: ReservationItem): Promise<void> {
  if (releaseAction.pending.value) return
  if (releaseTargetId.value !== item.id) {
    releaseAction.resetKey()
    releaseTargetId.value = item.id
  }
  const remaining = remainingCents(item)
  if (remaining <= 0n) return
  try {
    await ElMessageBox.confirm(
      `将释放该预占剩余 ${quantityText(remaining)} ${item.unit}，释放后不可再发料。确认释放？`,
      '释放预占',
      { confirmButtonText: '确认释放', cancelButtonText: '取消', type: 'warning' },
    )
  } catch {
    return
  }
  try {
    await releaseAction.run((key) => releaseReservation(item.id, { idempotencyKey: key }))
    ElMessage.success('预占已释放')
    emit('refresh')
  } catch (error) {
    const apiError = normalizeApiError(error)
    ElMessage.error(
      apiError.traceId ? `${apiError.message}（追踪号 ${apiError.traceId}）` : apiError.message,
    )
  }
}
</script>

<template>
  <div v-if="reservations.length === 0" class="empty-inline">该工单暂无备件预占记录。</div>
  <div v-else class="reserve-list">
    <article v-for="item in reservations" :key="item.id" class="reserve-card">
      <header>
        <div>
          <strong>{{ item.name }}</strong>
          <span class="mono-num part-code">{{ item.part_code }}</span>
        </div>
        <StatusPill
          :label="RESERVATION_STATUS_LABELS[item.status] ?? item.status"
          :tone="RESERVATION_STATUS_TONES[item.status] ?? 'neutral'"
        />
      </header>
      <dl class="reserve-grid">
        <div>
          <dt>预占</dt>
          <dd>{{ formatQuantity(item.quantity) }} {{ item.unit }}</dd>
        </div>
        <div>
          <dt>已发料</dt>
          <dd>{{ formatQuantity(item.issued_quantity) }} {{ item.unit }}</dd>
        </div>
        <div>
          <dt>已释放</dt>
          <dd>{{ formatQuantity(item.released_quantity) }} {{ item.unit }}</dd>
        </div>
        <div>
          <dt>已退库</dt>
          <dd>{{ formatQuantity(item.returned_quantity) }} {{ item.unit }}</dd>
        </div>
      </dl>
      <div v-if="'created_at' in item" class="reserve-meta">
        创建于 {{ formatDateTime(item.created_at) }}
      </div>

      <div
        v-if="canManage && (canIssue(item) || canReturn(item) || canRelease(item))"
        class="reserve-actions"
      >
        <span class="reserve-remaining">
          剩余可发/可释放 {{ quantityText(remainingCents(item)) }} {{ item.unit }}；可退库
          {{ quantityText(returnableCents(item)) }} {{ item.unit }}
        </span>
        <div class="reserve-action-buttons">
          <el-button v-if="canIssue(item)" size="small" type="primary" plain @click="openIssue(item)">
            发料
          </el-button>
          <el-button v-if="canReturn(item)" size="small" @click="openReturn(item)">
            退库
          </el-button>
          <el-button
            v-if="canRelease(item)"
            size="small"
            type="danger"
            plain
            :loading="releaseAction.pending.value && releaseTargetId === item.id"
            @click="release(item)"
          >
            释放预占
          </el-button>
        </div>
      </div>
    </article>
  </div>

  <el-dialog
    v-model="dialogVisible"
    :title="dialogMode === 'issue' ? '发放备件' : '退回备件'"
    width="440px"
    :close-on-click-modal="false"
  >
    <div v-if="dialogTarget" class="dialog-target">
      <strong>{{ dialogTarget.name }}</strong>
      <span class="mono-num">{{ dialogTarget.part_code }}</span>
    </div>
    <el-form v-if="dialogTarget" label-position="top" @submit.prevent>
      <el-form-item
        :label="
          dialogMode === 'issue'
            ? `发料数量（${dialogTarget.unit}，最多 ${quantityText(remainingCents(dialogTarget))}）`
            : `退库数量（${dialogTarget.unit}，最多 ${quantityText(returnableCents(dialogTarget))}）`
        "
      >
        <el-input
          v-model="dialogQuantity"
          size="large"
          inputmode="decimal"
          :disabled="dialogPending"
          placeholder="输入数量，最多两位小数"
        />
      </el-form-item>
    </el-form>
    <p class="dialog-hint">
      {{
        dialogMode === 'issue'
          ? '发料会扣减现有库存和预占量，并写入库存流水；请核对实物后再提交。'
          : '退库会增加现有库存并减少已发料未退数量，同时写入库存流水。'
      }}
    </p>
    <div v-if="dialogError" class="dialog-error" role="alert">{{ dialogError }}</div>
    <template #footer>
      <el-button size="large" :disabled="dialogPending" @click="dialogVisible = false">取消</el-button>
      <el-button
        size="large"
        :type="dialogMode === 'issue' ? 'primary' : 'default'"
        :loading="dialogPending"
        @click="submitDialog"
      >
        {{ dialogMode === 'issue' ? '确认发料' : '确认退库' }}
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.reserve-list {
  display: grid;
  gap: 10px;
}

.reserve-card {
  border: 1px solid var(--eq-line);
  border-radius: 4px;
  background: #fbfcfb;
  padding: 11px 13px;
}

.reserve-card header {
  display: flex;
  justify-content: space-between;
  gap: 10px;
  align-items: center;
  flex-wrap: wrap;
}

.part-code {
  margin-left: 8px;
  color: var(--eq-muted);
  font-size: 11px;
}

.reserve-grid {
  margin: 10px 0 0;
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 8px;
}

.reserve-grid dt {
  color: var(--eq-muted);
  font-size: 11px;
  margin-bottom: 2px;
}

.reserve-grid dd {
  margin: 0;
  font-size: 13px;
  font-weight: 600;
  font-family: var(--eq-font-num);
}

.reserve-meta {
  margin-top: 8px;
  color: var(--eq-muted);
  font-size: 11px;
}

.reserve-remaining {
  color: var(--eq-muted);
  font-size: 11px;
  line-height: 1.5;
}

.reserve-actions {
  margin-top: 10px;
  padding-top: 9px;
  border-top: 1px dashed var(--eq-line);
  display: flex;
  justify-content: space-between;
  gap: 10px;
  align-items: center;
  flex-wrap: wrap;
}

.reserve-action-buttons {
  display: flex;
  gap: 6px;
  flex-wrap: wrap;
}

.reserve-action-buttons .el-button {
  margin-left: 0;
}

.empty-inline {
  margin: 0;
  color: var(--eq-muted);
  font-size: 12px;
  padding: 4px 0;
}

.dialog-target {
  display: flex;
  gap: 8px;
  align-items: baseline;
  margin-bottom: 12px;
  font-size: 13px;
}

.dialog-target span {
  color: var(--eq-muted);
  font-size: 11px;
}

.dialog-hint {
  margin: 0 0 10px;
  color: var(--eq-muted);
  font-size: 12px;
  line-height: 1.6;
}

.dialog-error {
  margin-top: 8px;
  padding: 8px 10px;
  border-left: 3px solid var(--eq-red);
  background: #fdf2f2;
  color: #9b2c2c;
  font-size: 12px;
  line-height: 1.5;
}

@media (max-width: 700px) {
  .reserve-grid {
    grid-template-columns: repeat(2, minmax(0, 1fr));
  }
}
</style>