import { createIdempotencyKey } from '@/utils/idempotency'
import { http, type IdempotencyOptions } from './client'
import type {
  AcceptanceRequest,
  AgentAdviceRequest,
  AgentAdviceResponse,
  AgentRunView,
  AuditLogListResponse,
  AuditLogQuery,
  CancelRequest,
  CancelWorkOrderResponse,
  ContinueRepairRequest,
  CreateWorkOrderRequest,
  DedupReviewRequest,
  DispatchRequest,
  Equipment,
  EquipmentListResponse,
  FaultTypeListResponse,
  IntakeResult,
  IssueRequest,
  LoginRequest,
  LoginResponse,
  PageQuery,
  PauseRequest,
  PauseWorkOrderResponse,
  ReceiveRequest,
  RepairRecordRequest,
  ReservationCreateRequest,
  ReservationListResponse,
  ReservationMutationResponse,
  ReservationTechnician,
  ReturnTaskListResponse,
  ReturnRequest,
  SafetyConfirmationRequest,
  SafetyPermitResponse,
  SafetyReviewRequest,
  ScanResponse,
  SimulatedAlarmRequest,
  SlaReportResponse,
  SourceEventListResponse,
  SourceEventQuery,
  SourceEventReviewResponse,
  SparePartListResponse,
  StartRequest,
  StockMutationResponse,
  StockMovementListResponse,
  TelemetryHistoryResponse,
  TelemetryLatestResponse,
  UserListResponse,
  UserProfile,
  WorkOrderActionResult,
  WorkOrderDetailResponse,
  WorkOrderListResponse,
  WorkOrderQuery,
} from './types'

function compactParams(params: object): Record<string, unknown> {
  const result: Record<string, unknown> = {}
  for (const [key, value] of Object.entries(params)) {
    if (value !== undefined && value !== null && value !== '') result[key] = value
  }
  return result
}

export interface RequestOptions {
  passive?: boolean
}

function passiveConfig(options?: RequestOptions): { passive?: boolean } {
  return options?.passive ? { passive: true } : {}
}

function idemHeaders(options?: IdempotencyOptions): Record<string, string> {
  const headers: Record<string, string> = {
    'Idempotency-Key': options?.idempotencyKey ?? createIdempotencyKey(),
  }
  if (options?.expectedActorId !== undefined && options?.expectedActorId !== null) {
    headers['X-EquipOps-Actor-Id'] = String(options.expectedActorId)
  }
  return headers
}

export async function login(payload: LoginRequest): Promise<LoginResponse> {
  const { data } = await http.post<LoginResponse>('/api/auth/login', payload)
  return data
}

export async function logout(): Promise<void> {
  await http.post('/api/auth/logout')
}

export async function getCurrentUser(options?: RequestOptions): Promise<UserProfile> {
  const { data } = await http.get<UserProfile>('/api/auth/me', passiveConfig(options))
  return data
}

export async function scanQrToken(token: string): Promise<ScanResponse> {
  const { data } = await http.get<ScanResponse>(`/api/scan/${encodeURIComponent(token)}`)
  return data
}

export async function listEquipment(
  params: PageQuery = {},
  options?: RequestOptions,
): Promise<EquipmentListResponse> {
  const { data } = await http.get<EquipmentListResponse>('/api/equipment', {
    params: compactParams(params),
    ...passiveConfig(options),
  })
  return data
}

export async function getEquipment(id: number): Promise<Equipment> {
  const { data } = await http.get<Equipment>(`/api/equipment/${id}`)
  return data
}

export async function listFaultTypes(): Promise<FaultTypeListResponse> {
  const { data } = await http.get<FaultTypeListResponse>('/api/fault-types')
  return data
}

export async function listUsers(role: 'technician' = 'technician'): Promise<UserListResponse> {
  const { data } = await http.get<UserListResponse>('/api/users', { params: { role } })
  return data
}

export async function createManualWorkOrder(
  payload: CreateWorkOrderRequest,
  options?: IdempotencyOptions,
): Promise<IntakeResult> {
  const { data } = await http.post<IntakeResult>('/api/work-orders', payload, {
    headers: idemHeaders(options),
  })
  return data
}

export async function listWorkOrders(
  params: WorkOrderQuery = {},
  options?: RequestOptions,
): Promise<WorkOrderListResponse> {
  const { data } = await http.get<WorkOrderListResponse>('/api/work-orders', {
    params: compactParams(params),
    ...passiveConfig(options),
  })
  return data
}

export async function getWorkOrder(id: number): Promise<WorkOrderDetailResponse> {
  const { data } = await http.get<WorkOrderDetailResponse>(`/api/work-orders/${id}`)
  return data
}

export async function dispatchWorkOrder(
  id: number,
  payload: DispatchRequest,
  options?: IdempotencyOptions,
): Promise<WorkOrderActionResult> {
  const { data } = await http.post<WorkOrderActionResult>(`/api/work-orders/${id}/dispatch`, payload, {
    headers: idemHeaders(options),
  })
  return data
}

export async function acceptWorkOrder(
  id: number,
  options?: IdempotencyOptions,
): Promise<WorkOrderActionResult> {
  const { data } = await http.post<WorkOrderActionResult>(
    `/api/work-orders/${id}/accept`,
    undefined,
    { headers: idemHeaders(options) },
  )
  return data
}

export async function submitSafetyConfirmation(
  id: number,
  payload: SafetyConfirmationRequest,
  options?: IdempotencyOptions,
): Promise<WorkOrderActionResult> {
  const { data } = await http.post<WorkOrderActionResult>(
    `/api/work-orders/${id}/safety-confirmations`,
    payload,
    { headers: idemHeaders(options) },
  )
  return data
}

export async function reviewSafetyPermit(
  id: number,
  payload: SafetyReviewRequest,
  options?: IdempotencyOptions,
): Promise<WorkOrderActionResult> {
  const { data } = await http.post<WorkOrderActionResult>(
    `/api/work-orders/${id}/safety-permits/review`,
    payload,
    { headers: idemHeaders(options) },
  )
  return data
}

export async function listSafetyPermits(id: number): Promise<SafetyPermitResponse> {
  const { data } = await http.get<SafetyPermitResponse>(`/api/work-orders/${id}/safety-permits`)
  return data
}

export async function startRepair(
  id: number,
  payload: StartRequest,
  options?: IdempotencyOptions,
): Promise<WorkOrderActionResult> {
  const { data } = await http.post<WorkOrderActionResult>(`/api/work-orders/${id}/start`, payload, {
    headers: idemHeaders(options),
  })
  return data
}

export async function pauseWorkOrder(
  id: number,
  payload: PauseRequest,
  options?: IdempotencyOptions,
): Promise<PauseWorkOrderResponse> {
  const { data } = await http.post<PauseWorkOrderResponse>(`/api/work-orders/${id}/pause`, payload, {
    headers: idemHeaders(options),
  })
  return data
}

export async function continueRepair(
  id: number,
  payload: ContinueRepairRequest,
  options?: IdempotencyOptions,
): Promise<WorkOrderActionResult> {
  const { data } = await http.post<WorkOrderActionResult>(
    `/api/work-orders/${id}/continue-repair`,
    payload,
    { headers: idemHeaders(options) },
  )
  return data
}

export async function saveRepairRecord(
  id: number,
  payload: RepairRecordRequest,
  options?: IdempotencyOptions,
): Promise<WorkOrderActionResult> {
  const { data } = await http.put<WorkOrderActionResult>(
    `/api/work-orders/${id}/repair-record`,
    payload,
    { headers: idemHeaders(options) },
  )
  return data
}

export async function submitAcceptance(
  id: number,
  options?: IdempotencyOptions,
): Promise<WorkOrderActionResult> {
  const { data } = await http.post<WorkOrderActionResult>(
    `/api/work-orders/${id}/submit-acceptance`,
    undefined,
    { headers: idemHeaders(options) },
  )
  return data
}

export async function recordAcceptance(
  id: number,
  payload: AcceptanceRequest,
  options?: IdempotencyOptions,
): Promise<WorkOrderActionResult> {
  const { data } = await http.post<WorkOrderActionResult>(
    `/api/work-orders/${id}/acceptance`,
    payload,
    { headers: idemHeaders(options) },
  )
  return data
}

export async function closeWorkOrder(
  id: number,
  options?: IdempotencyOptions,
): Promise<WorkOrderActionResult> {
  const { data } = await http.post<WorkOrderActionResult>(
    `/api/work-orders/${id}/close`,
    undefined,
    { headers: idemHeaders(options) },
  )
  return data
}

export async function cancelWorkOrder(
  id: number,
  payload: CancelRequest,
  options?: IdempotencyOptions,
): Promise<CancelWorkOrderResponse> {
  const { data } = await http.post<CancelWorkOrderResponse>(`/api/work-orders/${id}/cancel`, payload, {
    headers: idemHeaders(options),
  })
  return data
}

export async function triggerSimulatedAlarm(
  equipmentId: number,
  payload: SimulatedAlarmRequest,
  options?: IdempotencyOptions,
): Promise<IntakeResult> {
  const { data } = await http.post<IntakeResult>(
    `/api/equipment/${equipmentId}/simulated-alarms`,
    payload,
    { headers: idemHeaders(options) },
  )
  return data
}

export async function listSourceEvents(
  params: SourceEventQuery = {},
  options?: RequestOptions,
): Promise<SourceEventListResponse> {
  const { data } = await http.get<SourceEventListResponse>('/api/source-events', {
    params: compactParams(params),
    ...passiveConfig(options),
  })
  return data
}

export async function reviewDedupSourceEvent(
  eventRowId: number,
  payload: DedupReviewRequest,
  options?: IdempotencyOptions,
): Promise<SourceEventReviewResponse> {
  const { data } = await http.post<SourceEventReviewResponse>(
    `/api/source-events/${eventRowId}/dedup-review`,
    payload,
    { headers: idemHeaders(options) },
  )
  return data
}

export async function listSpareParts(params: PageQuery = {}): Promise<SparePartListResponse> {
  const { data } = await http.get<SparePartListResponse>('/api/spare-parts', {
    params: compactParams(params),
  })
  return data
}

export async function listReturnTasks(params: PageQuery = {}): Promise<ReturnTaskListResponse> {
  const { data } = await http.get<ReturnTaskListResponse>('/api/spare-parts/return-tasks', {
    params: compactParams(params),
  })
  return data
}

export async function listStockMovements(
  partId: number,
  params: PageQuery = {},
): Promise<StockMovementListResponse> {
  const { data } = await http.get<StockMovementListResponse>(
    `/api/spare-parts/${partId}/movements`,
    { params: compactParams(params) },
  )
  return data
}

export async function receiveSparePart(
  partId: number,
  payload: ReceiveRequest,
  options?: IdempotencyOptions,
): Promise<StockMutationResponse> {
  const { data } = await http.post<StockMutationResponse>(
    `/api/spare-parts/${partId}/receive`,
    payload,
    { headers: idemHeaders(options) },
  )
  return data
}

export async function listWorkOrderReservations(
  workOrderId: number,
): Promise<ReservationListResponse> {
  const { data } = await http.get<ReservationListResponse>(
    `/api/work-orders/${workOrderId}/reservations`,
  )
  return data
}

export async function createReservation(
  workOrderId: number,
  payload: ReservationCreateRequest,
  options?: IdempotencyOptions,
): Promise<ReservationTechnician> {
  const { data } = await http.post<ReservationTechnician>(
    `/api/work-orders/${workOrderId}/reservations`,
    payload,
    { headers: idemHeaders(options) },
  )
  return data
}

export async function issueReservation(
  reservationId: number,
  payload: IssueRequest,
  options?: IdempotencyOptions,
): Promise<ReservationMutationResponse> {
  const { data } = await http.post<ReservationMutationResponse>(
    `/api/reservations/${reservationId}/issue`,
    payload,
    { headers: idemHeaders(options) },
  )
  return data
}

export async function returnReservation(
  reservationId: number,
  payload: ReturnRequest,
  options?: IdempotencyOptions,
): Promise<ReservationMutationResponse> {
  const { data } = await http.post<ReservationMutationResponse>(
    `/api/reservations/${reservationId}/return`,
    payload,
    { headers: idemHeaders(options) },
  )
  return data
}

export async function releaseReservation(
  reservationId: number,
  options?: IdempotencyOptions,
): Promise<ReservationMutationResponse> {
  const { data } = await http.post<ReservationMutationResponse>(
    `/api/reservations/${reservationId}/release`,
    undefined,
    { headers: idemHeaders(options) },
  )
  return data
}

export async function listAuditLogs(params: AuditLogQuery = {}): Promise<AuditLogListResponse> {
  const { data } = await http.get<AuditLogListResponse>('/api/audit-logs', {
    params: compactParams(params),
  })
  return data
}

export async function getLatestTelemetry(
  options?: RequestOptions,
): Promise<TelemetryLatestResponse> {
  const { data } = await http.get<TelemetryLatestResponse>(
    '/api/telemetry/latest',
    passiveConfig(options),
  )
  return data
}

export async function listEquipmentTelemetry(
  equipmentId: number,
  limit = 60,
  options?: RequestOptions,
): Promise<TelemetryHistoryResponse> {
  const { data } = await http.get<TelemetryHistoryResponse>(`/api/equipment/${equipmentId}/telemetry`, {
    params: { limit },
    ...passiveConfig(options),
  })
  return data
}

export interface AgentAdviceCallResult {
  data: AgentAdviceResponse
  replay: boolean
}

export async function createWorkOrderAdvice(
  workOrderId: number,
  payload: AgentAdviceRequest = {},
  options?: IdempotencyOptions,
): Promise<AgentAdviceCallResult> {
  const response = await http.post<AgentAdviceResponse>(
    `/api/work-orders/${workOrderId}/advice`,
    payload,
    {
      headers: idemHeaders(options),
      timeout: 140000,
    },
  )
  const replay = String(response.headers?.['idempotent-replay'] ?? '').toLowerCase() === 'true'
  return { data: response.data, replay }
}

export async function getAgentRun(runId: number): Promise<AgentRunView> {
  const { data } = await http.get<AgentRunView>(`/api/agent-runs/${runId}`)
  return data
}

export async function getSlaReport(params: {
  from: string
  to: string
}): Promise<SlaReportResponse> {
  const { data } = await http.get<SlaReportResponse>('/api/reports/sla', { params })
  return data
}

export async function listAllEquipment(options?: RequestOptions): Promise<Equipment[]> {
  const collected: Equipment[] = []
  let page = 1
  let total = 0
  do {
    const response = await listEquipment({ page, size: 100 }, options)
    collected.push(...response.items)
    total = response.total
    if (response.items.length === 0) break
    page += 1
  } while (collected.length < total)
  return collected
}