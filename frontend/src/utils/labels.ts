import type {
  AcceptanceResult,
  DedupReviewReason,
  DedupReviewStatus,
  EquipmentCriticality,
  EquipmentStatus,
  ErrorCode,
  PermitCheckCode,
  PermitCheckStatus,
  PermitResult,
  Role,
  SafetyApprovalCheckCode,
  SafetyBlockingCheckCode,
  SlaClass,
  StockMovementType,
  WorkOrderPriority,
  WorkOrderStatus,
} from '@/api/types'

export const ROLE_LABELS: Record<Role, string> = {
  operator: '操作工',
  technician: '维修工',
  supervisor: '维修主管',
  storekeeper: '备件员',
}

export const ROLE_HOME: Record<Role, string> = {
  operator: '/m/home',
  technician: '/m/home',
  supervisor: '/dashboard',
  storekeeper: '/spare-parts',
}

export const WORK_ORDER_STATUS_LABELS: Record<WorkOrderStatus, string> = {
  pending_dispatch: '待派单',
  assigned: '已派单',
  accepted: '已接单',
  in_progress: '维修中',
  paused: '暂停等备件',
  pending_acceptance: '待验收',
  returned: '退回返工',
  pending_close: '待关单',
  completed: '已完成',
  cancelled: '已取消',
}

export const WORK_ORDER_STATUS_TONES: Record<WorkOrderStatus, StatusTone> = {
  pending_dispatch: 'warning',
  assigned: 'info',
  accepted: 'info',
  in_progress: 'active',
  paused: 'warning',
  pending_acceptance: 'info',
  returned: 'danger',
  pending_close: 'success',
  completed: 'neutral',
  cancelled: 'neutral',
}

export const PRIORITY_LABELS: Record<WorkOrderPriority, string> = {
  urgent: '紧急',
  high: '高',
  medium: '中',
  low: '低',
}

export const PRIORITY_TONES: Record<WorkOrderPriority, StatusTone> = {
  urgent: 'danger',
  high: 'warning',
  medium: 'info',
  low: 'neutral',
}

export const EQUIPMENT_STATUS_LABELS: Record<EquipmentStatus, string> = {
  running: '运行',
  down: '停机',
  maintenance: '维修中',
  retired: '停用',
}

export const EQUIPMENT_STATUS_TONES: Record<EquipmentStatus, StatusTone> = {
  running: 'success',
  down: 'danger',
  maintenance: 'warning',
  retired: 'neutral',
}

export const CRITICALITY_LABELS: Record<EquipmentCriticality, string> = {
  A: 'A 类关键',
  B: 'B 类重要',
  C: 'C 类一般',
}

export const SLA_CLASS_LABELS: Record<SlaClass, string> = {
  A: 'A 级',
  B: 'B 级',
  C: 'C 级',
}

export const PERMIT_RESULT_LABELS: Record<PermitResult, string> = {
  HOLD: '阻断',
  APPROVAL_REQUIRED: '待审批',
  RELEASE: '已放行',
}

export const PERMIT_RESULT_TONES: Record<PermitResult, StatusTone> = {
  HOLD: 'danger',
  APPROVAL_REQUIRED: 'warning',
  RELEASE: 'success',
}

export const PERMIT_CHECK_STATUS_LABELS: Record<PermitCheckStatus, string> = {
  pending: '待处理',
  satisfied: '已满足',
  failed: '未满足',
  approved: '已批准',
  rejected: '已拒绝',
}

export const PERMIT_CHECK_TYPE_LABELS = {
  blocking: '阻断项',
  approval: '审批项',
} as const

export const PERMIT_CHECK_LABELS: Record<PermitCheckCode, string> = {
  loto: '上锁挂牌',
  energy_isolation: '能源隔离验证',
  technician_qualified: '维修工资质',
  work_instruction_approved: '批准版作业指导书',
  key_equipment_permit: '关键设备安全作业许可',
  shutdown_window: '停机窗口',
  emergency_work_escalation: '紧急作业升级',
}

export const BLOCKING_CHECK_CODES: SafetyBlockingCheckCode[] = [
  'loto',
  'energy_isolation',
  'technician_qualified',
  'work_instruction_approved',
  'key_equipment_permit',
]

export const APPROVAL_CHECK_CODES: SafetyApprovalCheckCode[] = [
  'shutdown_window',
  'emergency_work_escalation',
]

export const RESERVATION_STATUS_LABELS: Record<string, string> = {
  active: '生效中',
  partially_issued: '部分发料',
  issued: '已发料',
  released: '已释放',
  returned: '已退库',
}

export const RESERVATION_STATUS_TONES: Record<string, StatusTone> = {
  active: 'info',
  partially_issued: 'warning',
  issued: 'success',
  released: 'neutral',
  returned: 'neutral',
}

export const MOVEMENT_TYPE_LABELS: Record<StockMovementType, string> = {
  receive: '补货入库',
  issue: '发料',
  return: '退库',
}

export const MOVEMENT_TYPE_TONES: Record<StockMovementType, StatusTone> = {
  receive: 'success',
  issue: 'warning',
  return: 'info',
}

export const ACCEPTANCE_RESULT_LABELS: Record<AcceptanceResult, string> = {
  passed: '验收通过',
  rejected: '退回返工',
}

export const DEDUP_REVIEW_STATUS_LABELS: Record<DedupReviewStatus, string> = {
  none: '无需复核',
  pending: '待复核',
  resolved_merged: '已确认并入',
  resolved_separate: '判定为不同问题',
}

export const DEDUP_REVIEW_REASON_LABELS: Record<DedupReviewReason, string> = {
  over_300s: '超过 300 秒',
  content_conflict: '内容冲突',
}

export const DEDUP_REVIEW_DECISION_LABELS = {
  resolved_merged: '确认并入原工单',
  resolved_separate: '判定为不同问题',
} as const

export const SOURCE_TYPE_LABELS = {
  alarm: '设备告警',
  manual_report: '人工报修',
} as const

export const ERROR_CODE_LABELS: Partial<Record<ErrorCode, string>> = {
  AUTH_INVALID_CREDENTIALS: '用户名或密码错误',
  AUTH_ACCOUNT_LOCKED: '账号已暂时锁定，请稍后再试',
  AUTH_RATE_LIMITED: '操作过于频繁，请稍后再试',
  FORBIDDEN: '当前角色无权执行该操作',
  NOT_FOUND: '记录不存在或不在可见范围内',
  VALIDATION_ERROR: '提交内容不符合要求',
  EVENT_TIME_OUT_OF_RANGE: '事件时间必须在当前时间的 24 小时前到 5 分钟后之间',
  FAULT_TYPE_UNKNOWN: '无法识别该故障类型',
  FAULT_TYPE_AMBIGUOUS: '故障类型匹配不唯一，请重新选择',
  IDEMPOTENCY_KEY_REQUIRED: '缺少幂等键，请重试',
  IDEMPOTENCY_KEY_CONFLICT: '相同操作编号对应了不同内容，请刷新后重新提交',
  IDEMPOTENCY_IN_PROGRESS: '上一次请求仍在处理中，请稍后再试',
  IDEMPOTENCY_OWNER_LOST: '请求执行超时，请刷新后确认结果',
  INVALID_TRANSITION: '当前工单状态不允许该操作，请刷新最新状态',
  SAFETY_PERMIT_NOT_RELEASED: '安全许可尚未放行，不能开始或恢复维修',
  PERMIT_VERSION_CONFLICT: '安全许可版本已变化，请刷新后重新确认',
  INSUFFICIENT_STOCK: '可用备件库存不足',
  STOCK_LIMIT_EXCEEDED: '库存数量超过系统累计上限',
  RESERVATION_EXCEEDED: '发料数量超过当前预占剩余',
  RETURN_EXCEEDED: '退库数量超过已发料数量',
  ACTIVE_RESERVATION_ON_CLOSE: '仍有活跃预占，需先完成或释放后才能关单',
  CONTINUE_CONDITION_NOT_MET: '尚未满足恢复维修条件，请确认缺料备件已发料',
  SOURCE_EVENT_CONFLICT: '同一来源事件的内容不一致',
  INTERNAL_ERROR: '服务暂时不可用，请稍后重试',
}

export type StatusTone = 'neutral' | 'info' | 'success' | 'warning' | 'danger' | 'active'

export const AGENT_EVIDENCE_LABELS: Record<string, string> = {
  sufficient: '依据充分',
  limited: '依据有限',
  manual_review_required: '需要人工复核',
  no_evidence: '未找到相关依据',
}

export const AGENT_DISPLAY_REASON_LABELS: Record<string, string> = {
  OK: '本次建议基于已校验的资料生成。',
  REVIEW_REQUIRED: '建议人工判断/复核。',
  NO_EVIDENCE: '未找到足够依据，建议人工处理。',
  EVIDENCE_CONFLICT: '依据存在冲突，建议人工核对。',
  VALIDATION_FAILED: '资料校验失败，本次不展示诊断内容。',
  MODEL_NOT_CONFIGURED: 'AI 模型未配置，仅展示本地资料。',
  MODEL_FAILED: 'AI 建议暂不可用，以下为本地手册原文。',
  SERVICE_UNAVAILABLE: '诊断服务不可用，未完成检索。',
  STALE_SNAPSHOT: '工单状态已变化，此结果基于旧状态，请重新诊断。',
}

export function labelOf<T extends string>(
  map: Record<T, string>,
  value: T | null | undefined,
  fallback = '—',
): string {
  if (!value) return fallback
  return map[value] ?? value
}