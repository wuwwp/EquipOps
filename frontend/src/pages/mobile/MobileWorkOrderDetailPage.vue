<script setup lang="ts">
import { computed, onMounted, onUnmounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  acceptWorkOrder,
  continueRepair,
  createReservation,
  getWorkOrder,
  listSpareParts,
  pauseWorkOrder,
  recordAcceptance,
  saveRepairRecord,
  startRepair,
  submitAcceptance,
  submitSafetyConfirmation,
} from '@/api/endpoints'
import { normalizeApiError } from '@/api/client'
import type {
  ReservationFull,
  ReservationSummary,
  ReservationTechnician,
  SafetyBlockingCheckCode,
  SafetyCheckInput,
  SafetyPermitSummary,
  SafetyPermitVersionFull,
  SafetyPermitVersionTechnician,
  SourceEventBrief,
  SourceEventFull,
  SparePartCatalog,
  SparePartFull,
  WorkOrderDetailView,
} from '@/api/types'
import AcceptanceHistory from '@/components/AcceptanceHistory.vue'
import AgentAdviceCard from '@/components/AgentAdviceCard.vue'
import PermitHistory from '@/components/PermitHistory.vue'
import RepairHistory from '@/components/RepairHistory.vue'
import ReservationHistory from '@/components/ReservationHistory.vue'
import SourceEventsPanel from '@/components/SourceEventsPanel.vue'
import StatusPill from '@/components/StatusPill.vue'
import WorkOrderTimeline from '@/components/WorkOrderTimeline.vue'
import { useIdempotentAction } from '@/composables/useIdempotentAction'
import { useAuthStore } from '@/stores/auth'
import { decimalToCents, formatDateTime, formatQuantity, isDecimalString } from '@/utils/format'
import {
  BLOCKING_CHECK_CODES,
  PERMIT_CHECK_LABELS,
  PERMIT_RESULT_LABELS,
  PERMIT_RESULT_TONES,
  PRIORITY_LABELS,
  PRIORITY_TONES,
  SLA_CLASS_LABELS,
  WORK_ORDER_STATUS_LABELS,
  WORK_ORDER_STATUS_TONES,
} from '@/utils/labels'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()

const detail = ref<WorkOrderDetailView | null>(null)
const loading = ref(false)
const errorMessage = ref('')
const actionError = ref('')

const acceptAction = useIdempotentAction()
const safetyAction = useIdempotentAction()
const startAction = useIdempotentAction()
const pauseAction = useIdempotentAction()
const continueAction = useIdempotentAction()
const recordAction = useIdempotentAction()
const submitAcceptanceAction = useIdempotentAction()
const reservationAction = useIdempotentAction()
const acceptanceAction = useIdempotentAction()

const workOrderId = computed(() => Number(route.params.id))
const role = computed(() => auth.user?.role)
const isTechnician = computed(() => role.value === 'technician')
const isOperator = computed(() => role.value === 'operator')
const status = computed(() => detail.value?.status ?? null)
const canUseAgent = computed(() =>
  isTechnician.value &&
  status.value === 'in_progress' &&
  !!auth.user &&
  auth.user.id === detail.value?.assigned_to,
)

const basic = computed(() => detail.value)
const displayTitle = computed(() => {
  if (!detail.value) return '工单详情'
  return detail.value.title || detail.value.fault_type_name || detail.value.fault_type_code || '工单详情'
})

const permits = computed<Array<SafetyPermitVersionFull | SafetyPermitVersionTechnician | SafetyPermitSummary>>(() =>
  Array.isArray(detail.value?.safety_permits)
    ? detail.value.safety_permits as Array<SafetyPermitVersionFull | SafetyPermitVersionTechnician | SafetyPermitSummary>
    : [],
)

const latestPermit = computed<SafetyPermitVersionTechnician | null>(() => {
  const list = permits.value.filter(
    (permit): permit is SafetyPermitVersionTechnician => 'checks' in permit,
  )
  return [...list].sort((a, b) => b.version - a.version)[0] ?? null
})
const latestPermitResult = computed(() => latestPermit.value?.result ?? null)
const latestPermitVersion = computed(() => latestPermit.value?.version ?? 0)
const latestPermitValidUntil = computed(() => latestPermit.value?.valid_until ?? null)
const clockNow = ref(Date.now())
const permitExpired = computed(
  () =>
    latestPermitResult.value === 'RELEASE' &&
    (!latestPermitValidUntil.value || Date.parse(latestPermitValidUntil.value) <= clockNow.value),
)
const safetyFormOpen = ref(false)
const safetyEditableStatus = computed(() =>
  ['accepted', 'returned', 'paused', 'in_progress'].includes(status.value ?? ''),
)
let clockTimer: number | undefined
onMounted(() => {
  clockTimer = window.setInterval(() => {
    clockNow.value = Date.now()
  }, 15000)
})
onUnmounted(() => {
  if (clockTimer) window.clearInterval(clockTimer)
})

const repairCycles = computed(() => detail.value?.repair_cycles ?? [])
const currentCycle = computed(() => {
  const cycles = repairCycles.value
  return [...cycles].sort((a, b) => b.cycle_no - a.cycle_no)[0] ?? null
})
const acceptances = computed(() => detail.value?.acceptance_records ?? [])
const sourceEvents = computed<Array<SourceEventFull | SourceEventBrief>>(() =>
  Array.isArray(detail.value?.source_events)
    ? detail.value.source_events as Array<SourceEventFull | SourceEventBrief>
    : [],
)
const reservations = computed<Array<ReservationFull | ReservationTechnician | ReservationSummary>>(() =>
  Array.isArray(detail.value?.reservations)
    ? detail.value.reservations as Array<ReservationFull | ReservationTechnician | ReservationSummary>
    : [],
)

/* ---------- 安全确认 ---------- */

const requiredSafetyChecks = computed<SafetyBlockingCheckCode[]>(() => {
  const sla = detail.value?.sla_class
  return sla === 'C' ? ['loto'] : BLOCKING_CHECK_CODES
})

const safetyRejected = computed(
  () =>
    latestPermit.value?.checks.some(
      (check) => check.check_type === 'approval' && check.status === 'rejected',
    ) ?? false,
)

const showSafetyForm = computed(
  () =>
    isTechnician.value &&
    safetyEditableStatus.value &&
    (((status.value === 'accepted' || status.value === 'returned') &&
      (latestPermitResult.value === null ||
        latestPermitResult.value === 'HOLD' ||
        safetyRejected.value ||
        permitExpired.value)) ||
      ((status.value === 'paused' || status.value === 'in_progress') &&
        (safetyFormOpen.value ||
          permitExpired.value ||
          latestPermitResult.value === 'HOLD' ||
          safetyRejected.value))),
)

const canResubmitSafety = computed(
  () =>
    isTechnician.value &&
    safetyEditableStatus.value &&
    !showSafetyForm.value &&
    (permitExpired.value ||
      latestPermitResult.value === 'APPROVAL_REQUIRED' ||
      latestPermitResult.value === 'HOLD' ||
      safetyRejected.value),
)

function openSafetyForm(): void {
  safetyFormOpen.value = true
}

const waitingSafetyApproval = computed(
  () =>
    isTechnician.value &&
    safetyEditableStatus.value &&
    latestPermitResult.value === 'APPROVAL_REQUIRED',
)

const canStartRepair = computed(
  () =>
    isTechnician.value &&
    (status.value === 'accepted' || status.value === 'returned') &&
    latestPermitResult.value === 'RELEASE' &&
    !permitExpired.value &&
    latestPermitVersion.value > 0,
)

const safetyForm = reactive<Record<string, { satisfied: boolean; evidence: string }>>({})

function resetSafetyForm(): void {
  for (const key of Object.keys(safetyForm)) delete safetyForm[key]
  const checks = latestPermit.value && 'checks' in latestPermit.value ? latestPermit.value.checks : []
  for (const code of requiredSafetyChecks.value) {
    const existing = checks.find((check) => check.check_code === code)
    safetyForm[code] = {
      satisfied: existing?.status === 'satisfied' || existing?.status === 'approved',
      evidence: existing?.evidence ?? '',
    }
  }
  safetyAction.resetKey()
}

watch(
  () => [
    requiredSafetyChecks.value.join(','),
    latestPermit.value?.id ?? 0,
    latestPermitResult.value ?? '',
  ],
  resetSafetyForm,
  { immediate: true },
)

watch(safetyForm, () => safetyAction.resetKey(), { deep: true })

/* ---------- 维修记录 ---------- */

const repairForm = reactive({
  cause: '',
  measures: '',
  test_result: '',
  labor_hours: '',
})

function resetRepairForm(): void {
  const record = currentCycle.value?.repair_record
  if (record) {
    repairForm.cause = record.cause
    repairForm.measures = record.measures
    repairForm.test_result = record.test_result
    repairForm.labor_hours = record.labor_hours
  } else {
    repairForm.cause = ''
    repairForm.measures = ''
    repairForm.test_result = ''
    repairForm.labor_hours = ''
  }
  recordAction.resetKey()
}

watch(
  () => [currentCycle.value?.id ?? 0, currentCycle.value?.repair_record?.id ?? 0, status.value ?? ''],
  resetRepairForm,
  { immediate: true },
)

watch(repairForm, () => recordAction.resetKey(), { deep: true })

const repairRecordSavedForCycle = computed(() => Boolean(currentCycle.value?.repair_record))
const canSubmitAcceptance = computed(() => isTechnician.value && status.value === 'in_progress')
const canContinue = computed(
  () =>
    isTechnician.value &&
    status.value === 'paused' &&
    latestPermitResult.value === 'RELEASE' &&
    !permitExpired.value &&
    latestPermitVersion.value > 0,
)
const canPause = computed(
  () =>
    isTechnician.value &&
    (status.value === 'in_progress' ||
      (status.value === 'accepted' && latestPermitResult.value === 'RELEASE')),
)
const canAcceptOrder = computed(() => isTechnician.value && status.value === 'assigned')
const canApplyParts = computed(
  () =>
    isTechnician.value &&
    status.value !== null &&
    ['accepted', 'in_progress', 'paused', 'returned'].includes(status.value),
)

/* ---------- 备件目录与申请预占 ---------- */

interface SparePartOption {
  id: number
  part_code: string
  name: string
  unit: string
  available_quantity: string
}

const partOptions = ref<SparePartOption[]>([])
const partsLoading = ref(false)
const partsError = ref('')
const reservationPartId = ref<number | undefined>(undefined)
const reservationQuantity = ref('')

watch([reservationPartId, reservationQuantity], () => reservationAction.resetKey())

async function loadParts(): Promise<void> {
  if (!isTechnician.value) return
  partsLoading.value = true
  partsError.value = ''
  try {
    const collected: Array<SparePartFull | SparePartCatalog> = []
    let page = 1
    let total = 0
    do {
      const response = await listSpareParts({ page, size: 100 })
      collected.push(...response.items)
      total = response.total
      if (response.items.length === 0) break
      page += 1
    } while (collected.length < total)
    partOptions.value = collected.map((item) => ({
      id: item.id,
      part_code: item.part_code,
      name: item.name,
      unit: item.unit,
      available_quantity: item.available_quantity,
    }))
  } catch (error) {
    partsError.value = normalizeApiError(error).message
  } finally {
    partsLoading.value = false
  }
}

/* ---------- 弹窗状态 ---------- */

const pauseDialogOpen = ref(false)
const pauseNote = ref('')
const pauseParts = ref<Array<{ part_id?: number; quantity: string }>>([])
const pauseDialogError = ref('')

const acceptanceDialogOpen = ref(false)
const acceptanceResult = ref<'passed' | 'rejected'>('passed')
const acceptanceComment = ref('')
const acceptanceReworkReason = ref('')
const acceptanceError = ref('')

watch([pauseNote, pauseParts], () => pauseAction.resetKey(), { deep: true })
watch([acceptanceComment, acceptanceReworkReason, acceptanceResult], () => acceptanceAction.resetKey())

const canOperatorAcceptance = computed(() => isOperator.value && status.value === 'pending_acceptance')

const hasDock = computed(() => {
  if (isTechnician.value) {
    return (
      canAcceptOrder.value ||
      canPause.value ||
      canContinue.value ||
      canStartRepair.value ||
      showSafetyForm.value ||
      canSubmitAcceptance.value
    )
  }
  return canOperatorAcceptance.value
})

/* ---------- 加载与错误处理 ---------- */

function setError(error: unknown): void {
  const apiError = normalizeApiError(error)
  let message = apiError.message
  if (apiError.code === 'CONTINUE_CONDITION_NOT_MET') {
    const details = apiError.details as
      | { missing_parts?: Array<{ part_code?: string; required_quantity?: string; issued_quantity?: string; shortage?: string }> }
      | undefined
    const missing = details?.missing_parts ?? []
    if (missing.length > 0) {
      message = `仍缺备件：${missing
        .map((item) =>
          `${item.part_code ?? '未知备件'} 需 ${formatQuantity(item.required_quantity ?? '0')}、已发 ${formatQuantity(item.issued_quantity ?? '0')}（缺 ${formatQuantity(item.shortage ?? '0')}）`,
        )
        .join('；')}`
    }
  } else if (apiError.traceId) {
    message += `（追踪号 ${apiError.traceId}）`
  }
  const staleCodes = [
    'INVALID_TRANSITION',
    'PERMIT_VERSION_CONFLICT',
    'CONTINUE_CONDITION_NOT_MET',
    'SAFETY_PERMIT_NOT_RELEASED',
  ]
  if (apiError.code && staleCodes.includes(apiError.code) && !message.startsWith('仍缺备件：')) {
    message += '；请刷新工单获取最新状态后重试'
  }
  actionError.value = message
}

async function load(): Promise<void> {
  if (!Number.isInteger(workOrderId.value) || workOrderId.value <= 0) {
    errorMessage.value = '工单编号无效。'
    return
  }
  loading.value = true
  errorMessage.value = ''
  actionError.value = ''
  try {
    const response = await getWorkOrder(workOrderId.value)
    detail.value = response as unknown as WorkOrderDetailView
    clockNow.value = Date.now()
    safetyFormOpen.value = false
  } catch (error) {
    detail.value = null
    errorMessage.value = normalizeApiError(error).message
  } finally {
    loading.value = false
  }
}

/* ---------- 维修工操作 ---------- */

async function acceptOrder(): Promise<void> {
  if (acceptAction.pending.value) return
  actionError.value = ''
  try {
    await ElMessageBox.confirm('确认接受这张工单？接单后需按安全许可要求逐项确认。', '确认接单', {
      confirmButtonText: '确认接单',
      cancelButtonText: '再看看',
      type: 'info',
    })
  } catch {
    return
  }
  try {
    await acceptAction.run((key) => acceptWorkOrder(workOrderId.value, acceptAction.options(key)))
    ElMessage.success('已接单')
    await load()
  } catch (error) {
    setError(error)
  }
}

async function submitSafety(): Promise<void> {
  if (safetyAction.pending.value) return
  actionError.value = ''
  const checks: SafetyCheckInput[] = []
  for (const code of requiredSafetyChecks.value) {
    const input = safetyForm[code]
    if (!input) continue
    const evidence = input.evidence.trim()
    if (input.satisfied && !evidence) {
      actionError.value = `「${PERMIT_CHECK_LABELS[code] ?? code}」勾选已满足时必须填写凭证或说明`
      return
    }
    checks.push({
      check_code: code,
      satisfied: input.satisfied,
      evidence: evidence || null,
    })
  }
  try {
    const result = await safetyAction.run((key) =>
      submitSafetyConfirmation(
        workOrderId.value,
        { expected_version: latestPermitVersion.value, checks },
        safetyAction.options(key),
      ),
    )
    const permitResult = result.permit?.result
    if (permitResult === 'RELEASE') {
      ElMessage.success('安全确认通过，许可已放行')
    } else if (permitResult === 'APPROVAL_REQUIRED') {
      ElMessage.success('安全确认已提交，等待维修主管审批')
    } else {
      ElMessage.warning('安全确认已提交，但仍有阻断项未满足，请补充后重新提交')
    }
    safetyFormOpen.value = false
    await load()
  } catch (error) {
    setError(error)
  }
}

async function start(): Promise<void> {
  if (startAction.pending.value) return
  actionError.value = ''
  try {
    await startAction.run((key) =>
      startRepair(
        workOrderId.value,
        { expected_permit_version: latestPermitVersion.value },
        startAction.options(key),
      ),
    )
    ElMessage.success(status.value === 'returned' ? '已返工开工' : '已开始维修')
    await load()
  } catch (error) {
    setError(error)
  }
}

function openPauseDialog(): void {
  pauseNote.value = ''
  pauseParts.value = [{ part_id: undefined, quantity: '' }]
  pauseDialogError.value = ''
  pauseAction.resetKey()
  pauseDialogOpen.value = true
  if (partOptions.value.length === 0 && !partsLoading.value) void loadParts()
}

function addPausePartRow(): void {
  if (pauseParts.value.length >= 20) return
  pauseParts.value.push({ part_id: undefined, quantity: '' })
}

function removePausePartRow(index: number): void {
  if (pauseParts.value.length <= 1) return
  pauseParts.value.splice(index, 1)
}

async function submitPause(): Promise<void> {
  if (pauseAction.pending.value) return
  pauseDialogError.value = ''
  const note = pauseNote.value.trim()
  if (labelLength(note) > 200) {
    pauseDialogError.value = '备注不能超过 200 字'
    return
  }
  const rows = pauseParts.value
  if (rows.length < 1 || rows.length > 20) {
    pauseDialogError.value = '缺料备件需填写 1–20 项'
    return
  }
  const seen = new Set<number>()
  const parts: Array<{ part_id: number; quantity: string }> = []
  for (const row of rows) {
    if (!row.part_id) {
      pauseDialogError.value = '请选择每一项缺料备件'
      return
    }
    if (seen.has(row.part_id)) {
      pauseDialogError.value = '同一备件不能重复填写'
      return
    }
    seen.add(row.part_id)
    const quantity = row.quantity.trim()
    if (!isDecimalString(quantity)) {
      pauseDialogError.value = '缺料数量必须为大于 0 的数字（最多两位小数）'
      return
    }
    if (decimalToCents(quantity) > 999999999999n) {
      pauseDialogError.value = '单项缺料数量不能超过 9999999999.99'
      return
    }
    parts.push({ part_id: row.part_id, quantity })
  }
  try {
    await pauseAction.run((key) =>
      pauseWorkOrder(
        workOrderId.value,
        { reason: 'waiting_parts', note: note || null, parts },
        pauseAction.options(key),
      ),
    )
    pauseDialogOpen.value = false
    ElMessage.success('工单已暂停，等待备件')
    await load()
  } catch (error) {
    pauseDialogError.value = normalizeApiError(error).message
  }
}

async function continueWork(): Promise<void> {
  if (continueAction.pending.value) return
  actionError.value = ''
  const pauseId = detail.value?.pause?.pause_id
  if (!pauseId) {
    actionError.value = '缺少当前暂停编号，请刷新工单后重试'
    return
  }
  try {
    await ElMessageBox.confirm(
      '请确认自安全确认以来现场作业条件未发生变化，且当前安全许可仍在有效期内。恢复后将继续使用原维修周期。',
      '恢复维修确认',
      { confirmButtonText: '确认恢复', cancelButtonText: '取消', type: 'warning' },
    )
  } catch {
    return
  }
  try {
    await continueAction.run((key) =>
      continueRepair(
        workOrderId.value,
        {
          expected_permit_version: latestPermitVersion.value,
          expected_pause_id: pauseId,
          conditions_unchanged: true,
        },
        continueAction.options(key),
      ),
    )
    ElMessage.success('已恢复维修')
    await load()
  } catch (error) {
    setError(error)
  }
}

async function saveRecord(): Promise<void> {
  if (recordAction.pending.value) return
  actionError.value = ''
  const cause = repairForm.cause.trim()
  const measures = repairForm.measures.trim()
  const testResult = repairForm.test_result.trim()
  const laborHours = repairForm.labor_hours.trim()
  if (!cause || !measures || !testResult) {
    actionError.value = '故障原因、维修措施、测试结果均不能为空'
    return
  }
  if (!isDecimalString(laborHours)) {
    actionError.value = '工时必须为大于 0 的数字（最多两位小数）'
    return
  }
  if (Number(laborHours) > 9999.99) {
    actionError.value = '工时不能超过 9999.99 小时'
    return
  }
  try {
    await recordAction.run((key) =>
      saveRepairRecord(
        workOrderId.value,
        { cause, measures, test_result: testResult, labor_hours: laborHours },
        recordAction.options(key),
      ),
    )
    ElMessage.success('维修记录已保存')
    await load()
  } catch (error) {
    setError(error)
  }
}

async function requestAcceptance(): Promise<void> {
  if (submitAcceptanceAction.pending.value) return
  actionError.value = ''
  if (!repairRecordSavedForCycle.value) {
    actionError.value = '请先保存当前维修周期的维修记录，再提交验收'
    return
  }
  try {
    await ElMessageBox.confirm(
      '提交验收后工单进入「待验收」，操作工验收前不能继续修改维修记录。确认提交？',
      '提交验收',
      { confirmButtonText: '提交验收', cancelButtonText: '再检查一下', type: 'warning' },
    )
  } catch {
    return
  }
  try {
    await submitAcceptanceAction.run((key) =>
      submitAcceptance(workOrderId.value, submitAcceptanceAction.options(key)),
    )
    ElMessage.success('已提交验收')
    await load()
  } catch (error) {
    setError(error)
  }
}

async function applyReservation(): Promise<void> {
  if (reservationAction.pending.value) return
  actionError.value = ''
  if (!reservationPartId.value) {
    actionError.value = '请选择要申请的备件'
    return
  }
  const quantity = reservationQuantity.value.trim()
  if (!isDecimalString(quantity)) {
    actionError.value = '申请数量必须为大于 0 的数字（最多两位小数）'
    return
  }
  const selected = partOptions.value.find((part) => part.id === reservationPartId.value)
  if (selected && Number(quantity) > Number(selected.available_quantity)) {
    actionError.value = `可用库存不足（当前可用 ${formatQuantity(selected.available_quantity)} ${selected.unit}）`
    return
  }
  try {
    await reservationAction.run((key) =>
      createReservation(
        workOrderId.value,
        { part_id: reservationPartId.value as number, quantity },
        reservationAction.options(key),
      ),
    )
    ElMessage.success('备件预占已创建，等待备件员发料')
    reservationQuantity.value = ''
    reservationPartId.value = undefined
    await load()
  } catch (error) {
    setError(error)
  }
}

/* ---------- 操作工验收 ---------- */

function openAcceptanceDialog(result: 'passed' | 'rejected'): void {
  acceptanceResult.value = result
  acceptanceComment.value = ''
  acceptanceReworkReason.value = ''
  acceptanceError.value = ''
  acceptanceAction.resetKey()
  acceptanceDialogOpen.value = true
}

async function submitAcceptanceResult(): Promise<void> {
  if (acceptanceAction.pending.value) return
  acceptanceError.value = ''
  const reworkReason = acceptanceReworkReason.value.trim()
  if (acceptanceResult.value === 'rejected' && !reworkReason) {
    acceptanceError.value = '退回返工时必须填写返工原因'
    return
  }
  if (labelLength(reworkReason) > 500 || labelLength(acceptanceComment.value.trim()) > 500) {
    acceptanceError.value = '验收意见或返工原因不能超过 500 字'
    return
  }
  try {
    await acceptanceAction.run((key) =>
      recordAcceptance(
        workOrderId.value,
        {
          result: acceptanceResult.value,
          comment: acceptanceComment.value.trim() || null,
          rework_reason: acceptanceResult.value === 'rejected' ? reworkReason : null,
        },
        acceptanceAction.options(key),
      ),
    )
    acceptanceDialogOpen.value = false
    ElMessage.success(acceptanceResult.value === 'passed' ? '验收已通过' : '已退回返工')
    await load()
  } catch (error) {
    acceptanceError.value = normalizeApiError(error).message
  }
}

function labelLength(value: string): number {
  return Array.from(value).length
}

onMounted(async () => {
  await load()
  await loadParts()
})

watch(workOrderId, async () => {
  await load()
  await loadParts()
})
</script>

<template>
  <div class="mobile-page detail-page" :class="{ 'has-dock': hasDock }">
    <div v-if="errorMessage" class="mobile-error" role="alert">
      {{ errorMessage }}
      <el-button text type="primary" @click="load">重试</el-button>
    </div>

    <div v-else-if="loading && !detail" class="mobile-card mobile-empty">正在加载工单…</div>

    <template v-else-if="detail && basic">
      <section class="mobile-card detail-hero">
        <div class="hero-top">
          <span class="mono-num order-no">{{ detail.order_no }}</span>
          <StatusPill
            :label="WORK_ORDER_STATUS_LABELS[detail.status]"
            :tone="WORK_ORDER_STATUS_TONES[detail.status]"
          />
        </div>
        <h1>{{ displayTitle }}</h1>
        <p v-if="detail.description" class="hero-desc">{{ detail.description }}</p>
        <div class="hero-badges">
          <StatusPill
            v-if="detail.priority"
            :label="PRIORITY_LABELS[detail.priority]"
            :tone="PRIORITY_TONES[detail.priority]"
          />
          <StatusPill v-if="detail.is_downtime" label="停机中" tone="danger" />
          <StatusPill
            v-if="detail.sla_class"
            :label="`SLA ${SLA_CLASS_LABELS[detail.sla_class]}`"
            tone="neutral"
          />
        </div>
        <dl class="hero-meta">
          <div>
            <dt>设备</dt>
            <dd>
              <span class="mono-num">{{ detail.equipment_asset_code }}</span>
              <span v-if="detail.equipment_name"> · {{ detail.equipment_name }}</span>
            </dd>
          </div>
          <div>
            <dt>故障类型</dt>
            <dd>{{ detail.fault_type_name || detail.fault_type_code }}</dd>
          </div>
          <div>
            <dt>创建时间</dt>
            <dd>{{ formatDateTime(detail.created_at) }}</dd>
          </div>
          <div v-if="detail.assigned_at">
            <dt>派单时间</dt>
            <dd>{{ formatDateTime(detail.assigned_at) }}</dd>
          </div>
          <div v-if="detail.status === 'cancelled' && detail.cancel_reason" class="wide">
            <dt>取消原因</dt>
            <dd class="danger-text">{{ detail.cancel_reason }}</dd>
          </div>
        </dl>
      </section>

      <div v-if="actionError" class="mobile-error" role="alert">
        <div>{{ actionError }}</div>
        <el-button size="small" @click="load">刷新工单状态</el-button>
      </div>

      <div v-if="isTechnician && detail.status === 'assigned'" class="guide-card">
        <strong>工单已派给你</strong>
        <span>点击底部「确认接单」后，再逐项完成安全确认并开始维修。</span>
      </div>

      <!-- 安全许可 -->
      <section class="mobile-card">
        <div class="mobile-card-head">
          <h2>安全许可</h2>
          <span v-if="latestPermitResult" class="meta">
            v{{ latestPermitVersion }} · {{ PERMIT_RESULT_LABELS[latestPermitResult] }}
          </span>
        </div>
        <div class="mobile-card-pad">
          <div v-if="latestPermitResult === 'RELEASE' && permitExpired" class="guide-inline wait" style="margin-bottom: 10px">
            <strong>安全许可已失效</strong>
            <span>
              当前许可已不在有效班次内，请停止施工并重新确认安全检查；重新提交后由主管审批放行，放行前不能开工或继续维修。
            </span>
          </div>
          <div v-if="showSafetyForm" class="safety-form">
            <div class="form-intro">
              <strong>提交安全确认</strong>
              <p>
                本工单 SLA 等级 {{ detail.sla_class || '未标注' }}，需确认 {{ requiredSafetyChecks.length }} 个阻断项。
                提交会以 v{{ latestPermitVersion }} 为预期版本生成新的许可版本；未勾选视为未满足。
              </p>
            </div>
            <div v-if="safetyRejected" class="guide-inline wait" style="margin-bottom: 10px">
              <strong>主管已拒绝部分审批项</strong>
              <span>请重新确认阻断项并提交安全确认，系统会生成新版本重新进入审批。</span>
            </div>
            <div v-for="code in requiredSafetyChecks" :key="code" class="safety-row">
              <el-checkbox v-model="safetyForm[code].satisfied" :disabled="safetyAction.pending.value">
                {{ PERMIT_CHECK_LABELS[code] ?? code }}
              </el-checkbox>
              <el-input
                v-model="safetyForm[code].evidence"
                size="large"
                :disabled="safetyAction.pending.value"
                placeholder="填写凭证或说明（勾选满足时必填）"
              />
            </div>
          </div>

          <div v-else-if="waitingSafetyApproval" class="guide-inline wait">
            <strong>等待维修主管审批</strong>
            <span>
              当前许可状态为「待审批」，主管审批后刷新工单，放行即可开工。
              若审批跨班，需先重新确认安全检查，再由主管重新审批。
            </span>
          </div>
          <div v-else-if="canStartRepair" class="guide-inline ok">
            <strong>安全许可已放行</strong>
            <span>
              许可版本 v{{ latestPermitVersion }}<template v-if="latestPermitValidUntil">，有效期至 {{ formatDateTime(latestPermitValidUntil) }}</template>，
              可点击底部「{{ detail.status === 'returned' ? '返工开工' : '开始维修' }}」。
            </span>
          </div>
          <div v-if="canResubmitSafety" class="safety-form" style="margin-top: 10px">
            <el-button
              size="large"
              type="primary"
              plain
              :disabled="safetyAction.pending.value"
              @click="openSafetyForm"
            >
              重新确认安全检查
            </el-button>
          </div>

          <div :class="{ 'permit-history-gap': showSafetyForm || waitingSafetyApproval || canStartRepair || canResubmitSafety }">
            <PermitHistory :permits="permits" />
          </div>
        </div>
      </section>

      <!-- 维修记录 -->
      <section v-if="isTechnician" class="mobile-card">
        <div class="mobile-card-head">
          <h2>维修记录</h2>
          <span class="meta">{{ repairCycles.length }} 个周期</span>
        </div>
        <div class="mobile-card-pad">
          <div v-if="detail.status === 'in_progress'" class="repair-form">
            <div v-if="permitExpired" class="guide-inline wait" style="margin-bottom: 10px">
              <strong>许可已失效</strong>
              <span>本班次许可有效期已结束，请停止施工并在上方重新确认安全许可，主管审批放行后再继续维修。</span>
            </div>
            <div class="mobile-field">
              <label for="repair-cause">故障原因</label>
              <el-input
                id="repair-cause"
                v-model="repairForm.cause"
                type="textarea"
                :rows="2"
                :disabled="recordAction.pending.value"
                placeholder="填写已确认的故障原因"
              />
            </div>
            <div class="mobile-field">
              <label for="repair-measures">维修措施</label>
              <el-input
                id="repair-measures"
                v-model="repairForm.measures"
                type="textarea"
                :rows="3"
                :disabled="recordAction.pending.value"
                placeholder="填写维修、更换、调试等处理过程"
              />
            </div>
            <div class="mobile-field">
              <label for="repair-test">测试结果</label>
              <el-input
                id="repair-test"
                v-model="repairForm.test_result"
                type="textarea"
                :rows="2"
                :disabled="recordAction.pending.value"
                placeholder="填写试运行、检测结果"
              />
            </div>
            <div class="mobile-field">
              <label for="repair-labor">工时（小时）</label>
              <el-input
                id="repair-labor"
                v-model="repairForm.labor_hours"
                size="large"
                inputmode="decimal"
                :disabled="recordAction.pending.value"
                placeholder="例如 1.5（最多两位小数）"
              />
            </div>
            <div class="form-actions">
              <el-button
                size="large"
                type="primary"
                plain
                :loading="recordAction.pending.value"
                @click="saveRecord"
              >
                保存维修记录
              </el-button>
              <span class="mobile-hint">
                {{ repairRecordSavedForCycle ? '当前周期记录已保存。' : '需先保存当前周期维修记录，才能提交验收。' }}
              </span>
            </div>
          </div>

          <div v-else-if="detail.status === 'paused'" class="guide-inline wait">
            <strong>暂停等备件中</strong>
            <span>
              恢复维修需要同时满足：安全许可最新版本为已放行且在当班有效期内，且本次暂停缺少的备件均已足量发料。
              请等待备件员按缺料明细发料；若许可已失效，请先在上方重新确认安全许可并由主管审批。
            </span>
            <div v-if="detail.pause?.parts?.length" class="pause-parts">
              <div v-for="part in detail.pause.parts" :key="part.part_id" class="pause-part-row">
                <span>{{ part.part_code }} · {{ part.part_name }}</span>
                <span class="mono-num">
                  需 {{ formatQuantity(part.required_quantity) }} {{ part.unit }}，已发
                  {{ formatQuantity(part.issued_quantity) }} {{ part.unit }}
                </span>
                <StatusPill :label="part.satisfied ? '已满足' : '缺料'" :tone="part.satisfied ? 'success' : 'warning'" />
              </div>
            </div>
          </div>

          <div :class="{ 'record-history-gap': detail.status === 'in_progress' || detail.status === 'paused' }">
            <RepairHistory :cycles="repairCycles" />
          </div>
        </div>
      </section>

      <!-- AI 辅助诊断（只读参考） -->
      <AgentAdviceCard v-if="canUseAgent" :work-order-id="workOrderId" class="mobile-agent-card" />

      <!-- 验收记录 -->
      <section class="mobile-card">
        <div class="mobile-card-head">
          <h2>验收记录</h2>
          <span class="meta">{{ acceptances.length }} 条</span>
        </div>
        <div class="mobile-card-pad">
          <div v-if="isOperator && detail.status === 'pending_acceptance'" class="guide-inline ok">
            <strong>等待你验收</strong>
            <span>请核对设备状态和维修结果，在底部选择「验收通过」或「退回返工」。</span>
          </div>
          <AcceptanceHistory :records="acceptances" />
        </div>
      </section>

      <!-- 备件预占 -->
      <section class="mobile-card">
        <div class="mobile-card-head">
          <h2>备件预占</h2>
          <span class="meta">{{ reservations.length }} 条</span>
        </div>
        <div class="mobile-card-pad">
          <ReservationHistory :reservations="reservations" />

          <div v-if="canApplyParts" class="reserve-form">
            <div class="reserve-form-title">申请备件</div>
            <div v-if="partsError" class="mobile-error">
              {{ partsError }}
              <el-button text type="primary" @click="loadParts">重试</el-button>
            </div>
            <div class="mobile-field">
              <label for="reserve-part">备件</label>
              <el-select
                id="reserve-part"
                v-model="reservationPartId"
                size="large"
                filterable
                :loading="partsLoading"
                placeholder="选择备件"
              >
                <el-option
                  v-for="part in partOptions"
                  :key="part.id"
                  :label="`${part.part_code} · ${part.name}（可用 ${formatQuantity(part.available_quantity)} ${part.unit}）`"
                  :value="part.id"
                />
              </el-select>
            </div>
            <div class="mobile-field">
              <label for="reserve-qty">申请数量{{ reservationPartId ? `（${partOptions.find((p) => p.id === reservationPartId)?.unit || ''}）` : '' }}</label>
              <el-input
                id="reserve-qty"
                v-model="reservationQuantity"
                size="large"
                inputmode="decimal"
                :disabled="reservationAction.pending.value"
                placeholder="输入数量，例如 2"
              />
            </div>
            <el-button
              size="large"
              type="primary"
              :loading="reservationAction.pending.value"
              :disabled="!partOptions.length"
              @click="applyReservation"
            >
              申请预占
            </el-button>
            <p class="mobile-hint">申请后由备件员发料；发料完成才可用于恢复维修或更换。</p>
          </div>
        </div>
      </section>

      <!-- 来源事件 -->
      <section v-if="sourceEvents.length > 0" class="mobile-card">
        <div class="mobile-card-head">
          <h2>来源事件</h2>
          <span class="meta">{{ sourceEvents.length }} 条</span>
        </div>
        <div class="mobile-card-pad">
          <SourceEventsPanel :events="sourceEvents" />
        </div>
      </section>

      <!-- 处理时间线 -->
      <section class="mobile-card">
        <div class="mobile-card-head">
          <h2>处理时间线</h2>
        </div>
        <div class="mobile-card-pad">
          <WorkOrderTimeline :detail="detail" />
        </div>
      </section>
    </template>

    <div v-if="hasDock" class="mobile-dock">
      <template v-if="isTechnician">
        <el-button
          v-if="canAcceptOrder"
          size="large"
          type="primary"
          :loading="acceptAction.pending.value"
          @click="acceptOrder"
        >
          确认接单
        </el-button>
        <el-button
          v-if="canPause"
          size="large"
          plain
          :loading="pauseAction.pending.value"
          @click="openPauseDialog"
        >
          暂停等备件
        </el-button>
        <el-button
          v-if="showSafetyForm"
          size="large"
          type="primary"
          :loading="safetyAction.pending.value"
          @click="submitSafety"
        >
          提交安全确认
        </el-button>
        <el-button
          v-if="canStartRepair"
          size="large"
          type="primary"
          :loading="startAction.pending.value"
          @click="start"
        >
          {{ detail?.status === 'returned' ? '返工开工' : '开始维修' }}
        </el-button>
        <el-button
          v-if="canContinue"
          size="large"
          type="primary"
          :loading="continueAction.pending.value"
          @click="continueWork"
        >
          继续维修
        </el-button>
        <el-button
          v-if="canSubmitAcceptance"
          size="large"
          type="primary"
          :disabled="!repairRecordSavedForCycle"
          :loading="submitAcceptanceAction.pending.value"
          @click="requestAcceptance"
        >
          提交验收
        </el-button>
      </template>
      <template v-if="isOperator">
        <el-button v-if="canOperatorAcceptance" size="large" type="danger" plain @click="openAcceptanceDialog('rejected')">
          退回返工
        </el-button>
        <el-button v-if="canOperatorAcceptance" size="large" type="primary" @click="openAcceptanceDialog('passed')">
          验收通过
        </el-button>
      </template>
    </div>

    <el-dialog v-model="pauseDialogOpen" title="暂停等备件" width="92%">
      <p class="mobile-hint" style="margin-bottom: 10px">
        暂停原因固定为「等待备件」。请选择本次缺少的备件并填写数量（至少 1 项、最多 20 项，同一备件不可重复）；
        备件员逐项足量发料后才能恢复维修。
      </p>
      <div class="mobile-field">
        <label>缺料备件与数量</label>
        <div v-if="partsError" class="mobile-error" style="margin-bottom: 8px">
          {{ partsError }}
          <el-button text type="primary" @click="loadParts">重试</el-button>
        </div>
        <div v-for="(row, index) in pauseParts" :key="index" class="pause-part-edit">
          <el-select
            v-model="row.part_id"
            size="large"
            filterable
            :loading="partsLoading"
            placeholder="选择缺料备件"
            :disabled="pauseAction.pending.value"
          >
            <el-option
              v-for="part in partOptions"
              :key="part.id"
              :label="`${part.part_code} · ${part.name}（${part.unit}）`"
              :value="part.id"
            />
          </el-select>
          <el-input
            v-model="row.quantity"
            size="large"
            inputmode="decimal"
            placeholder="数量"
            :disabled="pauseAction.pending.value"
          />
          <el-button
            v-if="pauseParts.length > 1"
            text
            type="danger"
            :disabled="pauseAction.pending.value"
            @click="removePausePartRow(index)"
          >
            移除
          </el-button>
        </div>
        <el-button
          v-if="pauseParts.length < 20"
          text
          type="primary"
          :disabled="pauseAction.pending.value"
          @click="addPausePartRow"
        >
          + 添加缺料备件
        </el-button>
      </div>
      <el-input
        v-model="pauseNote"
        type="textarea"
        :rows="3"
        maxlength="200"
        show-word-limit
        placeholder="缺件说明（可选，最多 200 字）"
        :disabled="pauseAction.pending.value"
      />
      <div v-if="pauseDialogError" class="mobile-error" style="margin-top: 10px">{{ pauseDialogError }}</div>
      <template #footer>
        <el-button size="large" :disabled="pauseAction.pending.value" @click="pauseDialogOpen = false">返回</el-button>
        <el-button size="large" type="primary" :loading="pauseAction.pending.value" @click="submitPause">
          确认暂停
        </el-button>
      </template>
    </el-dialog>

    <el-dialog
      v-model="acceptanceDialogOpen"
      :title="acceptanceResult === 'passed' ? '验收通过' : '退回返工'"
      width="92%"
    >
      <div v-if="acceptanceResult === 'rejected'" class="mobile-field">
        <label for="rework-reason">返工原因（必填）</label>
        <el-input
          id="rework-reason"
          v-model="acceptanceReworkReason"
          type="textarea"
          :rows="3"
          maxlength="500"
          show-word-limit
          :disabled="acceptanceAction.pending.value"
          placeholder="说明需要返工的具体问题"
        />
      </div>
      <div class="mobile-field">
        <label for="acceptance-comment">验收意见（可选）</label>
        <el-input
          id="acceptance-comment"
          v-model="acceptanceComment"
          type="textarea"
          :rows="2"
          maxlength="500"
          :disabled="acceptanceAction.pending.value"
          placeholder="补充验收说明"
        />
      </div>
      <p v-if="acceptanceResult === 'rejected'" class="mobile-hint">
        退回后工单进入「退回返工」，安全许可会重置，维修工需要重新确认安全后才能返工开工。
      </p>
      <div v-if="acceptanceError" class="mobile-error" style="margin-top: 10px">{{ acceptanceError }}</div>
      <template #footer>
        <el-button size="large" :disabled="acceptanceAction.pending.value" @click="acceptanceDialogOpen = false">返回</el-button>
        <el-button
          size="large"
          :type="acceptanceResult === 'passed' ? 'primary' : 'danger'"
          :loading="acceptanceAction.pending.value"
          @click="submitAcceptanceResult"
        >
          {{ acceptanceResult === 'passed' ? '确认通过' : '确认退回返工' }}
        </el-button>
      </template>
    </el-dialog>
  </div>
</template>

<style scoped>
.detail-page {
  padding-top: 10px;
}

.detail-hero {
  padding: 15px 14px;
}

.hero-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}

.order-no {
  font-size: 12px;
  font-weight: 700;
  color: var(--eq-primary);
}

.detail-hero h1 {
  margin-top: 7px;
  font-size: 19px;
  line-height: 1.35;
}

.hero-desc {
  margin-top: 7px;
  color: var(--eq-ink-soft);
  font-size: 13px;
  line-height: 1.6;
  white-space: pre-wrap;
  overflow-wrap: anywhere;
}

.hero-badges {
  display: flex;
  gap: 6px;
  flex-wrap: wrap;
  margin-top: 10px;
}

.hero-meta {
  margin: 12px 0 0;
  padding-top: 10px;
  border-top: 1px solid var(--eq-line);
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 8px 12px;
}

.hero-meta .wide {
  grid-column: 1 / -1;
}

.hero-meta dt {
  color: var(--eq-muted);
  font-size: 11px;
  margin-bottom: 2px;
}

.hero-meta dd {
  margin: 0;
  font-size: 13px;
  font-weight: 600;
  overflow-wrap: anywhere;
}

.danger-text {
  color: var(--eq-red);
}

.guide-card {
  display: grid;
  gap: 3px;
  padding: 12px 14px;
  border-left: 3px solid var(--eq-amber);
  border-radius: 4px;
  background: #fdf6e8;
  color: #6d4700;
  font-size: 12px;
  line-height: 1.55;
}

.guide-card strong {
  font-size: 13px;
}

.guide-inline {
  display: grid;
  gap: 3px;
  padding: 10px 12px;
  margin-bottom: 12px;
  border-radius: 4px;
  font-size: 12px;
  line-height: 1.55;
}

.guide-inline strong {
  font-size: 13px;
}

.guide-inline.wait {
  background: #fdf6e8;
  border-left: 3px solid var(--eq-amber);
  color: #6d4700;
}

.guide-inline.ok {
  background: var(--eq-green-soft);
  border-left: 3px solid var(--eq-green);
  color: #1d573d;
}

.form-intro {
  margin-bottom: 12px;
}

.form-intro strong {
  display: block;
  font-size: 13px;
  margin-bottom: 4px;
}

.form-intro p {
  margin: 0;
  color: var(--eq-muted);
  font-size: 12px;
  line-height: 1.6;
}

.safety-row {
  display: grid;
  gap: 8px;
  padding: 10px 0;
  border-top: 1px dashed var(--eq-line);
}

.permit-history-gap,
.record-history-gap {
  margin-top: 14px;
  padding-top: 12px;
  border-top: 1px solid var(--eq-line);
}

.repair-form .form-actions {
  display: grid;
  gap: 6px;
}

.form-actions .el-button {
  width: 100%;
  margin-left: 0;
}

.reserve-form {
  margin-top: 14px;
  padding-top: 12px;
  border-top: 1px dashed var(--eq-line);
  display: grid;
  gap: 4px;
}

.reserve-form-title {
  font-size: 13px;
  font-weight: 700;
  margin-bottom: 6px;
}

.reserve-form .el-button {
  width: 100%;
  margin-left: 0;
  margin-top: 2px;
}

.pause-parts {
  display: grid;
  gap: 6px;
  margin-top: 8px;
  padding-top: 8px;
  border-top: 1px dashed rgba(183, 121, 31, 0.35);
}

.pause-part-row {
  display: grid;
  gap: 2px;
  font-size: 12px;
}

.pause-part-edit {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 8px;
}

.pause-part-edit .el-select {
  flex: 1.4;
  min-width: 0;
}

.pause-part-edit .el-input {
  flex: 1;
  min-width: 0;
}
</style>