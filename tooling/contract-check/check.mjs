#!/usr/bin/env node
// Structural contract checks for the phase 1 OpenAPI 3.1 baseline.
// Optional: --routes <json> compares an implementation route inventory against the contract.
// Route inventory JSON shape: ["GET /api/...", ...] or {"routes": ["GET /api/...", ...]}.
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { parse } from 'yaml';

const scriptDir = path.dirname(fileURLToPath(import.meta.url));
const args = process.argv.slice(2);
function argValue(name) {
  const index = args.indexOf(name);
  return index >= 0 ? args[index + 1] : undefined;
}
const contractPath = argValue('--contract') || path.resolve(scriptDir, '../../openapi/equipops-v1.yaml');
const routesPath = argValue('--routes');
const allowMissing = args.includes('--allow-missing');

const doc = parse(fs.readFileSync(contractPath, 'utf8'));
const errors = [];
function check(condition, message) {
  if (!condition) errors.push(message);
}
function refName(node) {
  return node && typeof node.$ref === 'string' ? node.$ref.split('/').pop() : undefined;
}
function resolveSchema(schema) {
  if (schema && schema.$ref) {
    const name = refName(schema);
    return doc.components.schemas[name];
  }
  return schema;
}
function propertiesOf(schemaName) {
  const schema = doc.components.schemas[schemaName];
  const props = {};
  if (!schema) return props;
  if (schema.properties) Object.assign(props, schema.properties);
  for (const part of schema.allOf || []) {
    const resolved = resolveSchema(part);
    if (resolved && resolved.properties) Object.assign(props, resolved.properties);
  }
  return props;
}

const METHODS = ['get', 'post', 'put', 'patch', 'delete'];
const expectedOperations = [
  ['POST', '/api/auth/login', 'login'],
  ['POST', '/api/auth/logout', 'logout'],
  ['GET', '/api/auth/me', 'getCurrentUser'],
  ['GET', '/api/scan/{token}', 'scanQrToken'],
  ['GET', '/api/equipment', 'listEquipment'],
  ['GET', '/api/equipment/{id}', 'getEquipment'],
  ['GET', '/api/fault-types', 'listFaultTypes'],
  ['GET', '/api/users', 'listUsers'],
  ['POST', '/api/work-orders', 'createManualWorkOrder'],
  ['GET', '/api/work-orders', 'listWorkOrders'],
  ['GET', '/api/work-orders/{id}', 'getWorkOrder'],
  ['POST', '/api/work-orders/{id}/dispatch', 'dispatchWorkOrder'],
  ['POST', '/api/work-orders/{id}/accept', 'acceptWorkOrder'],
  ['POST', '/api/work-orders/{id}/safety-confirmations', 'submitSafetyConfirmation'],
  ['POST', '/api/work-orders/{id}/safety-permits/review', 'reviewSafetyPermit'],
  ['GET', '/api/work-orders/{id}/safety-permits', 'listSafetyPermits'],
  ['POST', '/api/work-orders/{id}/start', 'startRepair'],
  ['POST', '/api/work-orders/{id}/pause', 'pauseWorkOrder'],
  ['POST', '/api/work-orders/{id}/continue-repair', 'continueRepair'],
  ['PUT', '/api/work-orders/{id}/repair-record', 'saveRepairRecord'],
  ['POST', '/api/work-orders/{id}/submit-acceptance', 'submitAcceptance'],
  ['POST', '/api/work-orders/{id}/acceptance', 'recordAcceptance'],
  ['POST', '/api/work-orders/{id}/close', 'closeWorkOrder'],
  ['POST', '/api/work-orders/{id}/cancel', 'cancelWorkOrder'],
  ['POST', '/api/integrations/alarms', 'receiveAlarm'],
  ['POST', '/api/integrations/alarms/recovery', 'receiveAlarmRecovery'],
  ['GET', '/api/alarm-episodes', 'listAlarmEpisodes'],
  ['POST', '/api/equipment/{id}/simulated-alarms', 'triggerSimulatedAlarm'],
  ['GET', '/api/source-events', 'listSourceEvents'],
  ['POST', '/api/source-events/{event_row_id}/dedup-review', 'reviewDedupSourceEvent'],
  ['GET', '/api/spare-parts', 'listSpareParts'],
  ['GET', '/api/spare-parts/{id}/movements', 'listStockMovements'],
  ['POST', '/api/spare-parts/{id}/receive', 'receiveSparePart'],
  ['GET', '/api/spare-parts/return-tasks', 'listReturnTasks'],
  ['POST', '/api/work-orders/{id}/reservations', 'createReservation'],
  ['GET', '/api/work-orders/{id}/reservations', 'listWorkOrderReservations'],
  ['POST', '/api/reservations/{id}/issue', 'issueReservation'],
  ['POST', '/api/reservations/{id}/return', 'returnReservation'],
  ['POST', '/api/reservations/{id}/release', 'releaseReservation'],
  ['GET', '/api/audit-logs', 'listAuditLogs'],
  ['GET', '/api/telemetry/latest', 'getLatestTelemetry'],
  ['GET', '/api/equipment/{id}/telemetry', 'listEquipmentTelemetry'],
  ['POST', '/api/work-orders/{id}/advice', 'createWorkOrderAdvice'],
  ['GET', '/api/agent-runs/{id}', 'getAgentRun'],
  ['GET', '/api/reports/sla', 'getSlaReport']
];

check(String(doc.openapi || '').startsWith('3.1.'), 'openapi version must be 3.1.x');

const contractOps = [];
const opByKey = new Map();
for (const [p, item] of Object.entries(doc.paths || {})) {
  for (const method of METHODS) {
    if (item[method]) {
      const key = `${method.toUpperCase()} ${p}`;
      contractOps.push(key);
      opByKey.set(key, item[method]);
    }
  }
}
check(contractOps.length === 45, `expected 45 operations, got ${contractOps.length}`);
const expectedKeys = expectedOperations.map(([m, p]) => `${m} ${p}`);
for (const key of expectedKeys) {
  check(contractOps.includes(key), `missing expected operation ${key}`);
  const [, p] = key.split(' ');
  const method = key.split(' ')[0].toLowerCase();
  const expectedId = expectedOperations.find(([m, pp]) => m === key.split(' ')[0] && pp === p)[2];
  check(opByKey.get(key)?.operationId === expectedId, `operationId mismatch for ${key}`);
}
for (const key of contractOps) {
  check(expectedKeys.includes(key), `unexpected contract operation ${key}`);
}

const deferredPatterns = ['/attachments', '/transfers', '/notifications', '/corrections', '/history'];
for (const p of Object.keys(doc.paths || {})) {
  for (const pattern of deferredPatterns) {
    check(!p.includes(pattern), `deferred path must not be present: ${p}`);
  }
}
for (const forbiddenSchema of ['Attachment', 'WorkOrderTransfer', 'Notification', 'AgentReview', 'Report']) {
  check(!doc.components.schemas[forbiddenSchema], `deferred schema must not be present: ${forbiddenSchema}`);
}

// Security: every operation must resolve to exactly one non-optional scheme.
function hasExactSecurity(security, scheme) {
  if (!Array.isArray(security) || security.length !== 1) return false;
  const requirement = security[0];
  if (!requirement || typeof requirement !== 'object' || Array.isArray(requirement)) return false;
  const keys = Object.keys(requirement);
  return keys.length === 1 && keys[0] === scheme
    && Array.isArray(requirement[scheme]) && requirement[scheme].length === 0;
}
const topSecurity = doc.security;
check(hasExactSecurity(topSecurity, 'cookieAuth'),
  'top-level security must be exactly [{cookieAuth: []}]');
const cookieAuthScheme = doc.components.securitySchemes?.cookieAuth;
check(cookieAuthScheme?.type === 'apiKey' && cookieAuthScheme?.in === 'cookie'
  && cookieAuthScheme?.name === '__Host-equipops_session',
  'cookieAuth must be apiKey in cookie named __Host-equipops_session');
check(!doc.components.securitySchemes?.bearerAuth,
  'bearerAuth scheme must be removed');
const unauthenticatedAuthOperations = ['POST /api/auth/login', 'POST /api/auth/logout'];
for (const key of unauthenticatedAuthOperations) {
  check(Array.isArray(opByKey.get(key).security) && opByKey.get(key).security.length === 0,
    `${key} must override security to []`);
}
const alarmKeyOperations = ['POST /api/integrations/alarms', 'POST /api/integrations/alarms/recovery'];
for (const key of alarmKeyOperations) {
  check(hasExactSecurity(opByKey.get(key).security, 'alarmKey'),
    `${key} must use exactly [{alarmKey: []}] security`);
}
const cookieOperations = contractOps.filter((key) => !unauthenticatedAuthOperations.includes(key)
  && !alarmKeyOperations.includes(key));
check(cookieOperations.length === 41, `expected 41 cookieAuth operations, got ${cookieOperations.length}`);
for (const key of cookieOperations) {
  const effective = opByKey.get(key).security ?? topSecurity;
  check(hasExactSecurity(effective, 'cookieAuth'),
    `${key} effective security must be exactly [{cookieAuth: []}]`);
}

// P1 permission extension: 40 business operations declare one valid permission code;
// login, logout and machine-authenticated alarm operations must not declare one.
const permissionCodePattern = /^[a-z][a-z0-9_]*(?::[a-z][a-z0-9_]*)+$/;
const permissionExtension = 'x-equipops-permission';
for (const key of cookieOperations) {
  const op = opByKey.get(key);
  check(Object.prototype.hasOwnProperty.call(op, permissionExtension),
    `${key} must declare ${permissionExtension}`);
  const permission = op[permissionExtension];
  check(typeof permission === 'string' && permissionCodePattern.test(permission),
    `${key} ${permissionExtension} must be a valid permission code string`);
}
for (const key of [...unauthenticatedAuthOperations, ...alarmKeyOperations]) {
  check(!Object.prototype.hasOwnProperty.call(opByKey.get(key), permissionExtension),
    `${key} must not declare ${permissionExtension}`);
}

// P0 S16: invalid/non-positive IDs and pagination must be declared as 400 on these read operations.
const badRequestReadOperations = [
  'GET /api/equipment',
  'GET /api/equipment/{id}',
  'GET /api/work-orders/{id}',
  'GET /api/work-orders/{id}/safety-permits',
  'GET /api/agent-runs/{id}'
];
for (const key of badRequestReadOperations) {
  check(opByKey.get(key)?.responses?.['400'] !== undefined, `${key} must declare 400 BadRequest`);
}

// Idempotency-Key required on every write except login and alarm receive/recovery.
const idempotentWrites = expectedOperations
  .filter(([m, p]) => ['POST', 'PUT', 'PATCH', 'DELETE'].includes(m))
  .filter(([, p]) => p !== '/api/auth/login' && p !== '/api/auth/logout'
    && !alarmKeyOperations.map((key) => key.split(' ')[1]).includes(p))
  .map(([m, p]) => `${m} ${p}`);
check(idempotentWrites.length === 21, `expected 21 idempotent write operations, got ${idempotentWrites.length}`);
for (const key of idempotentWrites) {
  const params = opByKey.get(key).parameters || [];
  const hasRef = params.some((param) => refName(param) === 'IdempotencyKey');
  check(hasRef, `${key} must require Idempotency-Key`);
}
for (const key of contractOps) {
  if (idempotentWrites.includes(key)) continue;
  const params = opByKey.get(key).parameters || [];
  check(!params.some((param) => refName(param) === 'IdempotencyKey'),
    `${key} must not require Idempotency-Key`);
}
const idemHeader = doc.components.parameters.IdempotencyKey;
check(idemHeader && idemHeader.in === 'header' && idemHeader.required === true
  && idemHeader.schema?.pattern === '^[A-Za-z0-9_-]{8,64}$', 'Idempotency-Key header schema/pattern mismatch');

// CSRF and Actor consistency headers.
const csrfWrites = ['POST /api/auth/login', 'POST /api/auth/logout', ...idempotentWrites];
check(csrfWrites.length === 23, `expected 23 CSRF write operations, got ${csrfWrites.length}`);
for (const key of csrfWrites) {
  const params = opByKey.get(key).parameters || [];
  check(params.some((param) => refName(param) === 'CSRFHeader'), `${key} must require X-XSRF-TOKEN`);
}
for (const key of contractOps) {
  const params = opByKey.get(key).parameters || [];
  if (!csrfWrites.includes(key)) {
    check(!params.some((param) => refName(param) === 'CSRFHeader'),
      `${key} must not require X-XSRF-TOKEN`);
  }
  if (idempotentWrites.includes(key)) {
    check(params.some((param) => refName(param) === 'ActorIdHeader'),
      `${key} must require X-EquipOps-Actor-Id`);
  } else {
    check(!params.some((param) => refName(param) === 'ActorIdHeader'),
      `${key} must not require X-EquipOps-Actor-Id`);
  }
}
const csrfHeader = doc.components.parameters.CSRFHeader;
check(csrfHeader && csrfHeader.in === 'header' && csrfHeader.required === true
  && csrfHeader.name === 'X-XSRF-TOKEN', 'CSRFHeader parameter mismatch');
const actorHeader = doc.components.parameters.ActorIdHeader;
check(actorHeader && actorHeader.in === 'header' && actorHeader.required === true
  && actorHeader.name === 'X-EquipOps-Actor-Id'
  && actorHeader.schema?.pattern === '^[1-9][0-9]{0,18}$', 'ActorIdHeader parameter mismatch');
for (const key of ['POST /api/auth/login', 'POST /api/auth/logout']) {
  const responses = opByKey.get(key).responses || {};
  check(responses['403'] !== undefined, `${key} must declare 403 Forbidden`);
}
check(opByKey.get('POST /api/auth/logout').responses?.['204'] !== undefined,
  'POST /api/auth/logout must declare 204');
check(opByKey.get('POST /api/auth/logout').responses?.['400'] !== undefined,
  'POST /api/auth/logout must declare 400');
const loginResponse = doc.components.schemas.LoginResponse;
check(JSON.stringify(loginResponse?.required) === JSON.stringify(['user'])
  && JSON.stringify(Object.keys(loginResponse?.properties || {})) === JSON.stringify(['user']),
  'LoginResponse must expose only user');

// Pagination and query defaults.
const page = doc.components.parameters.Page?.schema;
const size = doc.components.parameters.Size?.schema;
check(page?.default === 1 && page?.minimum === 1, 'page parameter default/minimum mismatch');
check(size?.default === 20 && size?.minimum === 1 && size?.maximum === 100, 'size parameter default/limits mismatch');
const usersRole = (opByKey.get('GET /api/users').parameters || []).find((p) => p.name === 'role');
check(usersRole && usersRole.required === true && JSON.stringify(usersRole.schema?.enum) === JSON.stringify(['technician']),
  'GET /api/users role query must be required enum [technician]');
const sourceStatus = (opByKey.get('GET /api/source-events').parameters || []).find((p) => p.name === 'dedup_review_status');
check(sourceStatus?.schema?.default === 'pending' && refName(sourceStatus?.schema) === 'DedupReviewStatus',
  'GET /api/source-events dedup_review_status must default to pending');

// Enums and error model.
function enumValues(name) {
  return doc.components.schemas[name]?.enum || [];
}
check(JSON.stringify(enumValues('Role')) === JSON.stringify(['operator', 'technician', 'supervisor', 'storekeeper']), 'Role enum mismatch');
check(enumValues('WorkOrderStatus').length === 10, 'WorkOrderStatus enum should have 10 values');
check(JSON.stringify(enumValues('SlaClass')) === JSON.stringify(['A', 'B', 'C']), 'SlaClass enum mismatch');
check(JSON.stringify(enumValues('PermitResult')) === JSON.stringify(['HOLD', 'APPROVAL_REQUIRED', 'RELEASE']), 'PermitResult enum mismatch');
check(enumValues('PermitCheckCode').length === 7, 'PermitCheckCode enum should have 7 values');
check(JSON.stringify(enumValues('SafetyBlockingCheckCode')) === JSON.stringify([
  'loto', 'energy_isolation', 'technician_qualified', 'work_instruction_approved', 'key_equipment_permit'
]), 'SafetyBlockingCheckCode enum mismatch');
check(JSON.stringify(enumValues('SafetyApprovalCheckCode')) === JSON.stringify([
  'shutdown_window', 'emergency_work_escalation'
]), 'SafetyApprovalCheckCode enum mismatch');
check(refName(doc.components.schemas.SafetyCheckInput?.properties?.check_code) === 'SafetyBlockingCheckCode',
  'SafetyCheckInput.check_code must reference SafetyBlockingCheckCode');
check(refName(doc.components.schemas.SafetyDecisionInput?.properties?.check_code) === 'SafetyApprovalCheckCode',
  'SafetyDecisionInput.check_code must reference SafetyApprovalCheckCode');
check(JSON.stringify(enumValues('ReservationStatus')) === JSON.stringify(['active', 'partially_issued', 'issued', 'released', 'returned']), 'ReservationStatus enum mismatch');
check(JSON.stringify(enumValues('StockMovementType')) === JSON.stringify(['receive', 'issue', 'return']), 'StockMovementType enum mismatch');
check(JSON.stringify(enumValues('DedupReviewStatus')) === JSON.stringify(['none', 'pending', 'resolved_merged', 'resolved_separate']), 'DedupReviewStatus enum mismatch');
const errorCodes = enumValues('ErrorCode');
check(errorCodes.length === 27, `expected 27 error codes, got ${errorCodes.length}`);
for (const code of [
  'AUTH_INVALID_CREDENTIALS', 'AUTH_ACCOUNT_LOCKED', 'AUTH_RATE_LIMITED', 'FORBIDDEN', 'NOT_FOUND',
  'METHOD_NOT_ALLOWED', 'NOT_ACCEPTABLE', 'UNSUPPORTED_MEDIA_TYPE', 'VALIDATION_ERROR',
  'EVENT_TIME_OUT_OF_RANGE', 'FAULT_TYPE_UNKNOWN', 'FAULT_TYPE_AMBIGUOUS',
  'IDEMPOTENCY_KEY_REQUIRED', 'IDEMPOTENCY_KEY_CONFLICT', 'IDEMPOTENCY_IN_PROGRESS', 'IDEMPOTENCY_OWNER_LOST',
  'INVALID_TRANSITION', 'SAFETY_PERMIT_NOT_RELEASED', 'PERMIT_VERSION_CONFLICT', 'INSUFFICIENT_STOCK',
  'STOCK_LIMIT_EXCEEDED', 'RESERVATION_EXCEEDED', 'RETURN_EXCEEDED', 'ACTIVE_RESERVATION_ON_CLOSE',
  'CONTINUE_CONDITION_NOT_MET',
  'SOURCE_EVENT_CONFLICT', 'INTERNAL_ERROR'
]) {
  check(errorCodes.includes(code), `missing phase 1 error code ${code}`);
}
for (const deferredCode of ['ATTACHMENT_OWNER_MISMATCH', 'ATTACHMENT_NOT_AVAILABLE', 'REVIEW_VERSION_CONFLICT']) {
  check(!errorCodes.includes(deferredCode), `deferred error code must not be present: ${deferredCode}`);
}
for (const field of ['code', 'message', 'details', 'trace_id']) {
  check((doc.components.schemas.ErrorResponse.required || []).includes(field), `ErrorResponse must require ${field}`);
}
for (const [responseName, status] of [
  ['MethodNotAllowed', '405'], ['NotAcceptable', '406'], ['InternalError', '500']
]) {
  const response = doc.components.responses?.[responseName];
  check(refName(response?.content?.['application/json']?.schema) === 'ErrorResponse',
    `${responseName} must return ErrorResponse as application/json`);
  for (const key of contractOps) {
    check((opByKey.get(key).responses || {})[status] !== undefined,
      `${key} must declare ${status} ${responseName}`);
  }
}
{
  const response = doc.components.responses?.UnsupportedMediaType;
  check(refName(response?.content?.['application/json']?.schema) === 'ErrorResponse',
    'UnsupportedMediaType must return ErrorResponse as application/json');
}
check((opByKey.get('POST /api/integrations/alarms').responses || {})['404'] !== undefined,
  'POST /api/integrations/alarms must declare 404');
for (const key of contractOps) {
  if (opByKey.get(key).requestBody) {
    check((opByKey.get(key).responses || {})['415'] !== undefined,
      `${key} with requestBody must declare 415`);
  }
}
check(doc.components.schemas.DecimalString?.type === 'string' && doc.components.schemas.DecimalString?.pattern,
  'DecimalString must be a string schema with pattern');
check(doc.components.schemas.DateTime?.format === 'date-time', 'DateTime must use format date-time');

// Role projections (decision #5).
const basicFields = [
  'id', 'order_no', 'equipment_id', 'equipment_asset_code', 'equipment_name', 'workshop', 'equipment_type',
  'status', 'fault_type_code', 'fault_type_name', 'priority', 'title', 'description', 'is_downtime',
  'reporter_id', 'assigned_to', 'assigned_by', 'assigned_at', 'accepted_at', 'start_repair_at',
  'submit_acceptance_at', 'first_submitted_at', 'accepted_acceptance_at', 'closed_at', 'closed_by',
  'cancel_reason', 'sla_class', 'created_at', 'updated_at'
];
const basicFullProps = propertiesOf('WorkOrderBasicFull');
for (const field of basicFields) check(field in basicFullProps, `WorkOrderBasicFull missing ${field}`);
const storekeeperBasicProps = Object.keys(propertiesOf('WorkOrderBasicStorekeeper')).sort();
const expectedStorekeeperFields = ['id', 'order_no', 'equipment_id', 'equipment_asset_code', 'status',
  'fault_type_code', 'assigned_to', 'created_at', 'updated_at'].sort();
check(JSON.stringify(storekeeperBasicProps) === JSON.stringify(expectedStorekeeperFields),
  'WorkOrderBasicStorekeeper fields mismatch decision #5');

check(!('review_comment' in propertiesOf('SafetyPermitCheckTechnician')),
  'SafetyPermitCheckTechnician must not expose review_comment');
check(!('unit_price' in propertiesOf('ReservationTechnician')) && !('currency' in propertiesOf('ReservationTechnician')),
  'ReservationTechnician must not expose unit_price/currency');
const supervisorProps = propertiesOf('WorkOrderDetailSupervisor');
for (const block of ['source_events', 'safety_permits', 'repair_cycles', 'acceptance_records', 'reservations']) {
  check(block in supervisorProps, `supervisor projection missing ${block}`);
}
const operatorProps = propertiesOf('WorkOrderDetailOperator');
check(!('repair_cycles' in operatorProps), 'operator projection must not expose repair_cycles');
check(refName(operatorProps.source_events?.items) === 'SourceEventBrief', 'operator source_events must use SourceEventBrief');
check(refName(operatorProps.safety_permits?.items) === 'SafetyPermitSummary', 'operator safety_permits must use SafetyPermitSummary');
check(refName(operatorProps.reservations?.items) === 'ReservationSummary', 'operator reservations must use ReservationSummary');
const technicianProps = propertiesOf('WorkOrderDetailTechnician');
check(refName(technicianProps.safety_permits?.items) === 'SafetyPermitVersionTechnician',
  'technician safety_permits must use SafetyPermitVersionTechnician');
check(refName(technicianProps.reservations?.items) === 'ReservationTechnician',
  'technician reservations must use ReservationTechnician');
const storekeeperProps = propertiesOf('WorkOrderDetailStorekeeper');
check('reservations' in storekeeperProps, 'storekeeper projection missing reservations');
for (const forbiddenBlock of ['source_events', 'safety_permits', 'repair_cycles', 'acceptance_records']) {
  check(!(forbiddenBlock in storekeeperProps), `storekeeper projection must not expose ${forbiddenBlock}`);
}
const detailVariants = (doc.components.schemas.WorkOrderDetailResponse.anyOf || []).map(refName);
check(JSON.stringify(detailVariants) === JSON.stringify([
  'WorkOrderDetailSupervisor', 'WorkOrderDetailOperator', 'WorkOrderDetailTechnician', 'WorkOrderDetailStorekeeper'
]), 'WorkOrderDetailResponse anyOf projection variants mismatch');
for (const wrapperName of ['WorkOrderListResponse', 'WorkOrderDetailResponse', 'ReservationListResponse']) {
  const wrapper = doc.components.schemas[wrapperName];
  check(!Object.prototype.hasOwnProperty.call(wrapper, 'oneOf'),
    `${wrapperName} must not use oneOf (role variants are not mutually exclusive); use anyOf`);
  check(Array.isArray(wrapper.anyOf) && wrapper.anyOf.length > 1,
    `${wrapperName} must declare anyOf role projection variants`);
}

const forbiddenProperties = [
  'active_dedup_key', 'dedup_key', 'due_response_at', 'due_resolve_at',
  'response_sla_result', 'resolve_sla_result', 'password_hash', 'owner_token'
];
for (const [schemaName, schema] of Object.entries(doc.components.schemas)) {
  for (const forbidden of forbiddenProperties) {
    check(!(forbidden in propertiesOf(schemaName)),
      `schema ${schemaName} must not define forbidden field ${forbidden}`);
  }
  // Also catch properties defined directly in nested allOf objects.
  for (const part of schema.allOf || []) {
    if (part && part.properties) {
      for (const forbidden of forbiddenProperties) {
        check(!(forbidden in part.properties), `schema ${schemaName} must not define forbidden field ${forbidden}`);
      }
    }
  }
}

// Optional implementation route inventory comparison.
const contractRouteKeys = new Set(contractOps);
if (routesPath) {
  const parsed = JSON.parse(fs.readFileSync(path.resolve(routesPath), 'utf8'));
  const raw = Array.isArray(parsed) ? parsed : parsed.routes;
  if (!Array.isArray(raw)) throw new Error('routes JSON must be an array or {routes:[...]}');
  const implemented = new Set(raw.map((entry) => String(entry).trim()));
  const extra = [...implemented].filter((entry) => !contractRouteKeys.has(entry));
  const missing = [...contractRouteKeys].filter((entry) => !implemented.has(entry));
  for (const entry of extra) errors.push(`implemented route not declared in contract: ${entry}`);
  if (allowMissing) {
    console.log(`Route inventory: ${implemented.size} implemented, ${missing.length} contract operations pending.`);
  } else {
    for (const entry of missing) errors.push(`contract operation missing from implementation: ${entry}`);
  }
}

if (errors.length > 0) {
  for (const error of errors) console.error(`ERROR: ${error}`);
  console.error(`Contract check failed with ${errors.length} error(s).`);
  process.exit(1);
}
console.log(`Contract check passed: ${contractOps.length} operations, 23 CSRF writes, 21 idempotent writes, 4 role projections, ${errorCodes.length} error codes.`);
