export type SchemaMap = import('./schema').components['schemas']

export type Role = SchemaMap['Role']
export type WorkOrderStatus = SchemaMap['WorkOrderStatus']
export type WorkOrderPriority = SchemaMap['WorkOrderPriority']
export type WorkOrderSourceType = SchemaMap['WorkOrderSourceType']
export type SlaClass = SchemaMap['SlaClass']
export type PauseReason = SchemaMap['PauseReason']
export type PermitResult = SchemaMap['PermitResult']
export type PermitRiskLevel = SchemaMap['PermitRiskLevel']
export type PermitCheckCode = SchemaMap['PermitCheckCode']
export type PermitCheckType = SchemaMap['PermitCheckType']
export type PermitCheckStatus = SchemaMap['PermitCheckStatus']
export type SafetyCheckDecision = SchemaMap['SafetyCheckDecision']
export type ReservationStatus = SchemaMap['ReservationStatus']
export type StockMovementType = SchemaMap['StockMovementType']
export type EquipmentCriticality = SchemaMap['EquipmentCriticality']
export type EquipmentStatus = SchemaMap['EquipmentStatus']
export type AcceptanceResult = SchemaMap['AcceptanceResult']
export type DedupReviewStatus = SchemaMap['DedupReviewStatus']
export type DedupReviewReason = SchemaMap['DedupReviewReason']
export type DedupReviewDecision = SchemaMap['DedupReviewDecision']
export type ErrorCode = SchemaMap['ErrorCode']
export type SafetyBlockingCheckCode = SchemaMap['SafetyBlockingCheckCode']
export type SafetyApprovalCheckCode = SchemaMap['SafetyApprovalCheckCode']

export type UserProfile = SchemaMap['UserProfile']
export type LoginRequest = SchemaMap['LoginRequest']
export type LoginResponse = SchemaMap['LoginResponse']
export type FaultType = SchemaMap['FaultType']
export type UserSummary = SchemaMap['UserSummary']
export type Equipment = SchemaMap['Equipment']
export type PageMeta = SchemaMap['PageMeta']
export type ScanResponse = SchemaMap['ScanResponse']
export type CreateWorkOrderRequest = SchemaMap['CreateWorkOrderRequest']
export type SimulatedAlarmRequest = SchemaMap['SimulatedAlarmRequest']
export type IntakeResult = SchemaMap['IntakeResult']
export type SourceEventFull = SchemaMap['SourceEventFull']
export type SourceEventBrief = SchemaMap['SourceEventBrief']
export type DedupReviewRequest = SchemaMap['DedupReviewRequest']
export type SourceEventReviewResponse = SchemaMap['SourceEventReviewResponse']
export type WorkOrderBasicFull = SchemaMap['WorkOrderBasicFull']
export type WorkOrderBasicStorekeeper = SchemaMap['WorkOrderBasicStorekeeper']
export type SafetyPermitCheckFull = SchemaMap['SafetyPermitCheckFull']
export type SafetyPermitCheckTechnician = SchemaMap['SafetyPermitCheckTechnician']
export type SafetyPermitVersionFull = SchemaMap['SafetyPermitVersionFull']
export type SafetyPermitVersionTechnician = SchemaMap['SafetyPermitVersionTechnician']
export type SafetyPermitSummary = SchemaMap['SafetyPermitSummary']
export type RepairRecord = SchemaMap['RepairRecord']
export type RepairCycle = SchemaMap['RepairCycle']
export type AcceptanceRecord = SchemaMap['AcceptanceRecord']
export type ReservationFull = SchemaMap['ReservationFull']
export type ReservationTechnician = SchemaMap['ReservationTechnician']
export type ReservationSummary = SchemaMap['ReservationSummary']
export type StockMovement = SchemaMap['StockMovement']
export type ReturnTask = SchemaMap['ReturnTask']
export type ReturnTaskListResponse = SchemaMap['ReturnTaskListResponse']
export type WorkOrderPause = SchemaMap['WorkOrderPause']
export type WorkOrderPausePart = SchemaMap['WorkOrderPausePart']
export type SparePartFull = SchemaMap['SparePartFull']
export type SparePartCatalog = SchemaMap['SparePartCatalog']
export type AuditLog = SchemaMap['AuditLog']
export type WorkOrderActionResult = SchemaMap['WorkOrderActionResult']
export type ErrorResponse = SchemaMap['ErrorResponse']

export type DispatchRequest = SchemaMap['DispatchRequest']
export type SafetyConfirmationRequest = SchemaMap['SafetyConfirmationRequest']
export type SafetyReviewRequest = SchemaMap['SafetyReviewRequest']
export type SafetyCheckInput = SchemaMap['SafetyCheckInput']
export type SafetyDecisionInput = SchemaMap['SafetyDecisionInput']
export type StartRequest = SchemaMap['StartRequest']
export type PauseRequest = SchemaMap['PauseRequest']
export type PausePart = SchemaMap['PausePart']
export type PauseWorkOrderResponse = SchemaMap['PauseWorkOrderResponse']
export type ContinueRepairRequest = SchemaMap['ContinueRepairRequest']
export type RepairRecordRequest = SchemaMap['RepairRecordRequest']
export type AcceptanceRequest = SchemaMap['AcceptanceRequest']
export type CancelRequest = SchemaMap['CancelRequest']
export type CancelWorkOrderResponse = SchemaMap['CancelWorkOrderResponse']
export type ReceiveRequest = SchemaMap['ReceiveRequest']
export type StockMutationResponse = SchemaMap['StockMutationResponse']
export type ReservationCreateRequest = SchemaMap['ReservationCreateRequest']
export type IssueRequest = SchemaMap['IssueRequest']
export type ReturnRequest = SchemaMap['ReturnRequest']
export type ReservationMutationResponse = SchemaMap['ReservationMutationResponse']

export type EquipmentListResponse = SchemaMap['EquipmentListResponse']
export type FaultTypeListResponse = SchemaMap['FaultTypeListResponse']
export type UserListResponse = SchemaMap['UserListResponse']
export type SourceEventListResponse = SchemaMap['SourceEventListResponse']
export type WorkOrderListResponse = SchemaMap['WorkOrderListResponse']
export type WorkOrderDetailResponse = SchemaMap['WorkOrderDetailResponse']
export type SafetyPermitResponse = SchemaMap['SafetyPermitResponse']
export type ReservationListResponse = SchemaMap['ReservationListResponse']
export type StockMovementListResponse = SchemaMap['StockMovementListResponse']
export type SparePartListResponse = SchemaMap['SparePartListResponse']
export type AuditLogListResponse = SchemaMap['AuditLogListResponse']
export type SlaReportResponse = SchemaMap['SlaReportResponse']
export type SlaCounts = SchemaMap['SlaCounts']

export type TelemetryRunStatus = SchemaMap['TelemetryRunStatus']
export type TelemetryItem = SchemaMap['TelemetryItem']
export type TelemetryLatestResponse = SchemaMap['TelemetryLatestResponse']
export type TelemetryHistoryItem = SchemaMap['TelemetryHistoryItem']
export type TelemetryHistoryResponse = SchemaMap['TelemetryHistoryResponse']
export type TelemetryAlarmPush = SchemaMap['TelemetryAlarmPush']

export type AgentAdviceRequest = SchemaMap['AgentAdviceRequest']
export type AgentAdviceResponse = SchemaMap['AgentAdviceResponse']
export type AgentRunView = SchemaMap['AgentRunView']
export type AgentRunStatus = SchemaMap['AgentRunStatus']
export type AgentEvidenceLabel = SchemaMap['AgentEvidenceLabel']
export type AgentDisplayReason = SchemaMap['AgentDisplayReason']
export type AgentContextSummary = SchemaMap['AgentContextSummary']
export type AgentCitation = SchemaMap['AgentCitation']
export type AgentLocalExcerpt = SchemaMap['AgentLocalExcerpt']

export interface WorkOrderDetailView extends WorkOrderBasicFull {
  source_events?: Array<SourceEventFull | SourceEventBrief>
  safety_permits?:
    | Array<SafetyPermitVersionFull | SafetyPermitVersionTechnician>
    | Array<SafetyPermitSummary>
  repair_cycles?: RepairCycle[]
  acceptance_records?: AcceptanceRecord[]
  reservations?: Array<ReservationFull | ReservationTechnician | ReservationSummary>
  pause?: WorkOrderPause | null
}

export interface PageQuery {
  page?: number
  size?: number
}

export interface WorkOrderQuery extends PageQuery {
  status?: WorkOrderStatus
  equipment_id?: number
  assigned_to?: number
  fault_type_code?: string
  sla_class?: SlaClass
}

export interface AuditLogQuery extends PageQuery {
  object_type?: string
  object_id?: number
  actor_id?: number
  action?: string
  from?: string
  to?: string
}

export interface SourceEventQuery extends PageQuery {
  dedup_review_status?: DedupReviewStatus
}

export interface ReservationListFullView {
  reservations: ReservationFull[]
  movements: StockMovement[]
}

export interface ReservationListTechView {
  reservations: ReservationTechnician[]
  movements: StockMovement[]
}

export interface ReservationListSummaryView {
  reservations: ReservationSummary[]
}