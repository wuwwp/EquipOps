<script setup lang="ts">
import { computed, reactive, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  cancelWorkOrder,
  closeWorkOrder,
  dispatchWorkOrder,
  listUsers,
  reviewSafetyPermit,
} from '@/api/endpoints'
import { normalizeApiError } from '@/api/client'
import type {
  SafetyApprovalCheckCode,
  SafetyCheckDecision,
  SafetyDecisionInput,
  SafetyPermitVersionFull,
  UserSummary,
  WorkOrderDetailView,
} from '@/api/types'
import { useIdempotentAction } from '@/composables/useIdempotentAction'
import {
  PERMIT_CHECK_LABELS,
  WORK_ORDER_STATUS_LABELS,
} from '@/utils/labels'
import StatusPill from '@/components/StatusPill.vue'

const props = defineProps<{ detail: WorkOrderDetailView }>()
const emit = defineEmits<{ refreshed: [] }>()

const dispatchAction = useIdempotentAction()
const reviewAction = useIdempotentAction()
const closeAction = useIdempotentAction()
const cancelAction = useIdempotentAction()

const technicians = ref<UserSummary[]>([])
const technicianId = ref<number | undefined>(undefined)
const actionError = ref('')
const cancelError = ref('')
const cancelDialogOpen = ref(false)
const cancelReason = ref('')

const latestPermit = computed<SafetyPermitVersionFull | null>(() => {
  const list = Array.isArray(props.detail.safety_permits) ? props.detail.safety_permits : []
  const full = list
    .filter((permit): permit is SafetyPermitVersionFull => 'checks' in permit)
    .sort((a, b) => b.version - a.version)
  return full[0] ?? null
})

const pendingApprovalChecks = computed(() =>
  (latestPermit.value?.checks ?? []).filter(
    (check) => check.check_type === 'approval' && check.status === 'pending',
  ),
)

const canDispatch = computed(() => props.detail.status === 'pending_dispatch')
const canClose = computed(() => props.detail.status === 'pending_close')
const canCancel = computed(() =>
  ['pending_dispatch', 'assigned', 'accepted', 'paused'].includes(props.detail.status),
)
const canReviewSafety = computed(
  () => latestPermit.value?.result === 'APPROVAL_REQUIRED' && pendingApprovalChecks.value.length > 0,
)
const hasRejectedApproval = computed(
  () =>
    pendingApprovalChecks.value.length === 0 &&
    latestPermit.value?.result === 'APPROVAL_REQUIRED' &&
    (latestPermit.value?.checks.some(
      (check) => check.check_type === 'approval' && check.status === 'rejected',
    ) ?? false),
)
const hasActions = computed(
  () => canDispatch.value || canClose.value || canCancel.value || canReviewSafety.value || hasRejectedApproval.value,
)

interface ApprovalInput {
  decision: '' | SafetyCheckDecision
  comment: string
}

const approvalInputs = reactive<Record<string, ApprovalInput>>({})

function resetApprovalInputs(): void {
  for (const key of Object.keys(approvalInputs)) delete approvalInputs[key]
  for (const check of pendingApprovalChecks.value) {
    approvalInputs[check.check_code] = { decision: '', comment: '' }
  }
  reviewAction.resetKey()
}

watch(
  () => pendingApprovalChecks.value.map((check) => `${check.id}:${check.check_code}`).join(','),
  resetApprovalInputs,
  { immediate: true },
)

watch(technicianId, () => dispatchAction.resetKey())
watch(cancelReason, () => cancelAction.resetKey())
watch(
  approvalInputs,
  () => reviewAction.resetKey(),
  { deep: true },
)

async function loadTechnicians(): Promise<void> {
  if (!canDispatch.value || technicians.value.length > 0) return
  try {
    const response = await listUsers('technician')
    technicians.value = response.items
  } catch (error) {
    actionError.value = normalizeApiError(error).message
  }
}

watch(canDispatch, loadTechnicians, { immediate: true })

function showActionError(error: unknown, target: typeof actionError | typeof cancelError = actionError): void {
  const apiError = normalizeApiError(error)
  const trace = apiError.traceId ? `（追踪号 ${apiError.traceId}）` : ''
  target.value = `${apiError.message}${trace}`
}

async function submitDispatch(): Promise<void> {
  if (dispatchAction.pending.value) return
  actionError.value = ''
  if (!technicianId.value) {
    actionError.value = '请先选择维修工'
    return
  }
  const selectedId = technicianId.value
  try {
    await dispatchAction.run((key) =>
      dispatchWorkOrder(props.detail.id, { technician_id: selectedId }, dispatchAction.options(key)),
    )
    ElMessage.success('派单成功')
    technicianId.value = undefined
    emit('refreshed')
  } catch (error) {
    showActionError(error)
  }
}

async function submitSafetyReview(): Promise<void> {
  if (reviewAction.pending.value) return
  actionError.value = ''
  const permit = latestPermit.value
  if (!permit) return
  const decisions: SafetyDecisionInput[] = []
  for (const check of pendingApprovalChecks.value) {
    const input = approvalInputs[check.check_code]
    if (!input || !input.decision) {
      actionError.value = `请为「${PERMIT_CHECK_LABELS[check.check_code] ?? check.check_code}」选择批准或拒绝`
      return
    }
    decisions.push({
      check_code: check.check_code as SafetyApprovalCheckCode,
      decision: input.decision,
      comment: input.comment.trim() || null,
    })
  }
  try {
    await reviewAction.run((key) =>
      reviewSafetyPermit(
        props.detail.id,
        { expected_version: permit.version, decisions },
        reviewAction.options(key),
      ),
    )
    ElMessage.success('安全审批已提交')
    emit('refreshed')
  } catch (error) {
    showActionError(error)
  }
}

async function submitClose(): Promise<void> {
  if (closeAction.pending.value) return
  actionError.value = ''
  try {
    await ElMessageBox.confirm(
      '关单后工单进入「已完成」状态，将不能继续修改维修记录或新增预占。确认关单？',
      '确认关单',
      { type: 'warning', confirmButtonText: '确认关单', cancelButtonText: '再检查一下' },
    )
  } catch {
    return
  }
  try {
    await closeAction.run((key) => closeWorkOrder(props.detail.id, closeAction.options(key)))
    ElMessage.success('工单已关闭')
    emit('refreshed')
  } catch (error) {
    showActionError(error)
  }
}

function openCancelDialog(): void {
  cancelError.value = ''
  cancelReason.value = ''
  cancelAction.resetKey()
  cancelDialogOpen.value = true
}

async function submitCancel(): Promise<void> {
  if (cancelAction.pending.value) return
  cancelError.value = ''
  const reason = cancelReason.value.trim()
  if (!reason) {
    cancelError.value = '请填写取消原因'
    return
  }
  try {
    const result = await cancelAction.run((key) =>
      cancelWorkOrder(props.detail.id, { reason }, cancelAction.options(key)),
    )
    cancelDialogOpen.value = false
    ElMessage.success(
      result.pending_returns.length > 0
        ? `工单已取消，${result.pending_returns.length} 项已发备件待退库`
        : '工单已取消',
    )
    emit('refreshed')
  } catch (error) {
    showActionError(error, cancelError)
  }
}
</script>

<template>
  <section v-if="hasActions || actionError" class="panel action-panel">
    <div class="panel-head">
      <h2 class="panel-title">主管操作</h2>
      <StatusPill :label="WORK_ORDER_STATUS_LABELS[detail.status]" tone="neutral" />
    </div>
    <div class="panel-body action-body">
      <div v-if="actionError" class="error-banner" role="alert">
        <span>{{ actionError }}</span>
        <el-button text type="primary" @click="emit('refreshed')">刷新最新状态</el-button>
      </div>

      <div v-if="canDispatch" class="action-block">
        <div class="action-label">派单</div>
        <p class="action-hint">选择一名维修工，将待派单工单指派给他。</p>
        <form class="inline-form" @submit.prevent="submitDispatch">
          <el-select v-model="technicianId" placeholder="选择维修工" filterable style="width: 260px">
            <el-option
              v-for="tech in technicians"
              :key="tech.id"
              :label="tech.workshop ? `${tech.display_name}（${tech.workshop}）` : tech.display_name"
              :value="tech.id"
            />
          </el-select>
          <el-button type="primary" native-type="submit" :loading="dispatchAction.pending.value">
            确认派单
          </el-button>
        </form>
      </div>

      <div v-if="hasRejectedApproval" class="action-block">
        <div class="action-label">安全许可等待重新提交</div>
        <p class="action-hint">
          最新版本的审批项已被拒绝，工单不能开工。需要维修工重新提交安全确认并生成新版本后，再由主管审批。
        </p>
      </div>

      <div v-if="canReviewSafety && latestPermit" class="action-block">
        <div class="action-label">安全许可审批</div>
        <p class="action-hint">
          当前版本 v{{ latestPermit.version }}，阻断项已通过，以下审批项需要主管明确结论。本次审批携带版本号 v{{ latestPermit.version }}。
        </p>
        <div v-for="check in pendingApprovalChecks" :key="check.id" class="approval-item">
          <div class="approval-title">{{ PERMIT_CHECK_LABELS[check.check_code] ?? check.check_code }}</div>
          <el-radio-group v-model="approvalInputs[check.check_code].decision" :disabled="reviewAction.pending.value">
            <el-radio value="approve">批准</el-radio>
            <el-radio value="reject">拒绝</el-radio>
          </el-radio-group>
          <el-input
            v-model="approvalInputs[check.check_code].comment"
            placeholder="审批意见（可选；拒绝时建议说明原因）"
            maxlength="200"
            :disabled="reviewAction.pending.value"
          />
        </div>
        <div class="action-row">
          <el-button type="primary" :loading="reviewAction.pending.value" @click="submitSafetyReview">
            提交安全审批
          </el-button>
        </div>
      </div>

      <div v-if="canClose" class="action-block action-row">
        <div>
          <div class="action-label">关单</div>
          <p class="action-hint">验收已通过且无活跃预占后，可关闭工单。</p>
        </div>
        <el-button type="primary" :loading="closeAction.pending.value" @click="submitClose">
          确认关单
        </el-button>
      </div>

      <div v-if="canCancel" class="action-block action-row">
        <div>
          <div class="action-label">取消工单</div>
          <p class="action-hint">取消后工单不可恢复，已发料备件不会自动退回仓库。</p>
        </div>
        <el-button type="danger" plain @click="openCancelDialog">取消工单</el-button>
      </div>
    </div>

    <el-dialog v-model="cancelDialogOpen" title="取消工单" width="460px">
      <p class="action-hint">请填写取消原因（最多 500 字），原因会写入工单并显示给相关角色。</p>
      <el-input
        v-model="cancelReason"
        type="textarea"
        :rows="3"
        maxlength="500"
        show-word-limit
        placeholder="取消原因"
        :disabled="cancelAction.pending.value"
      />
      <div v-if="cancelError" class="error-banner dialog-error" role="alert">{{ cancelError }}</div>
      <template #footer>
        <el-button :disabled="cancelAction.pending.value" @click="cancelDialogOpen = false">返回</el-button>
        <el-button type="danger" :loading="cancelAction.pending.value" @click="submitCancel">
          确认取消
        </el-button>
      </template>
    </el-dialog>
  </section>
</template>

<style scoped>
.action-panel {
  margin-bottom: 16px;
}

.action-body {
  display: grid;
  gap: 16px;
}

.action-block {
  padding-top: 14px;
  border-top: 1px dashed var(--eq-line);
}

.action-block:first-of-type {
  padding-top: 0;
  border-top: 0;
}

.action-label {
  font-size: 13px;
  font-weight: 700;
  margin-bottom: 4px;
}

.action-hint {
  margin: 0 0 10px;
  color: var(--eq-muted);
  font-size: 12px;
  line-height: 1.6;
}

.inline-form {
  display: flex;
  gap: 10px;
  flex-wrap: wrap;
  align-items: center;
}

.approval-item {
  display: grid;
  gap: 8px;
  padding: 10px 12px;
  margin-bottom: 10px;
  border: 1px solid var(--eq-line);
  border-radius: 4px;
  background: #fbfcfb;
}

.approval-title {
  font-size: 13px;
  font-weight: 600;
}

.action-row {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 12px;
  flex-wrap: wrap;
}

.dialog-error {
  margin-top: 10px;
}
</style>