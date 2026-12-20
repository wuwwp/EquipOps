package com.equipops.repair;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import com.equipops.catalog.CatalogRepository;
import com.equipops.catalog.CatalogRepository.EquipmentRecord;
import com.equipops.downtime.DowntimeRepository;
import com.equipops.downtime.DowntimeRepository.DowntimeRecord;
import com.equipops.inventory.InventoryRepository;
import com.equipops.permit.PermitRepository.PermitRecord;
import com.equipops.permit.SafetyPermitService;
import com.equipops.repair.RepairRepository.RepairCycleRecord;
import com.equipops.repair.RepairRepository.RepairRecordRecord;
import com.equipops.shared.audit.AuditEntry;
import com.equipops.shared.audit.AuditRecorder;
import com.equipops.shared.web.ApiException;
import com.equipops.shared.web.TraceIdFilter;
import com.equipops.workorder.InvalidTransitionException;
import com.equipops.workorder.WorkOrderActor;
import com.equipops.workorder.WorkOrderRepository;
import com.equipops.workorder.WorkOrderRepository.WorkOrderLifecycleState;
import com.equipops.workorder.WorkOrderRepository.WorkOrderRecord;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Submit-acceptance, operator acceptance and supervisor close transitions.
 * Every write path locks rows in the frozen order (equipment before work_order
 * where equipment status or downtime may change), applies conditional status
 * updates, and writes status history and audit rows in the same transaction.
 */
@Service
public class WorkOrderAcceptanceService {

    public static final String STATUS_IN_PROGRESS = "in_progress";
    public static final String STATUS_PENDING_ACCEPTANCE = "pending_acceptance";
    public static final String STATUS_PENDING_CLOSE = "pending_close";
    public static final String STATUS_RETURNED = "returned";
    public static final String STATUS_COMPLETED = "completed";
    public static final String RESULT_PASSED = "passed";
    public static final String RESULT_REJECTED = "rejected";
    public static final String ACTION_SUBMIT_ACCEPTANCE = "submit_acceptance";
    public static final String ACTION_ACCEPTANCE = "acceptance";
    public static final String ACTION_CLOSE = "close";
    public static final String EXPECTED_SUBMIT = STATUS_IN_PROGRESS;
    public static final String EXPECTED_ACCEPTANCE = STATUS_PENDING_ACCEPTANCE;
    public static final String EXPECTED_CLOSE = STATUS_PENDING_CLOSE;

    private static final int MAX_AUDIT_TEXT_LENGTH = 500;
    private static final int MAX_TEXT_UTF8_BYTES = 65535;
    private static final Set<String> ACCEPTANCE_FIELDS = Set.of("result", "comment", "rework_reason");

    private final WorkOrderRepository workOrderRepository;
    private final CatalogRepository catalogRepository;
    private final RepairRepository repairRepository;
    private final SafetyPermitService safetyPermitService;
    private final InventoryRepository inventoryRepository;
    private final DowntimeRepository downtimeRepository;
    private final AuditRecorder auditRecorder;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    public WorkOrderAcceptanceService(WorkOrderRepository workOrderRepository,
                                      CatalogRepository catalogRepository,
                                      RepairRepository repairRepository,
                                      SafetyPermitService safetyPermitService,
                                      InventoryRepository inventoryRepository,
                                      DowntimeRepository downtimeRepository,
                                      AuditRecorder auditRecorder,
                                      JsonMapper jsonMapper,
                                      Clock clock) {
        this.workOrderRepository = workOrderRepository;
        this.catalogRepository = catalogRepository;
        this.repairRepository = repairRepository;
        this.safetyPermitService = safetyPermitService;
        this.inventoryRepository = inventoryRepository;
        this.downtimeRepository = downtimeRepository;
        this.auditRecorder = auditRecorder;
        this.jsonMapper = jsonMapper;
        this.clock = clock;
    }

    public SubmitAcceptanceResult submitAcceptance(long workOrderId, String rawBody,
                                                   WorkOrderActor actor, String ip) {
        requireRole(actor == null ? null : actor.role(), "technician");
        if (workOrderId < 1) {
            throw ApiException.badRequest("工单 ID 不合法");
        }
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);

        WorkOrderRecord preLock = workOrderRepository.findById(workOrderId)
                .orElseThrow(() -> ApiException.notFound("工单不存在"));
        EquipmentRecord lockedEquipment = catalogRepository.lockEquipmentById(preLock.equipmentId())
                .orElseThrow(() -> ApiException.notFound("设备不存在"));
        WorkOrderLifecycleState state = workOrderRepository.findLifecycleForUpdate(workOrderId)
                .orElseThrow(() -> ApiException.notFound("工单不存在"));
        if (state.assignedTo() == null || !state.assignedTo().equals(actor.userId())) {
            throw ApiException.notFound("工单不存在");
        }
        if (!STATUS_IN_PROGRESS.equals(state.status())) {
            throw new InvalidTransitionException(
                    workOrderId, state.status(), ACTION_SUBMIT_ACCEPTANCE, EXPECTED_SUBMIT,
                    "工单当前状态不允许提交验收");
        }
        RepairCycleRecord cycle = repairRepository.findLatestCycle(workOrderId)
                .orElseThrow(() -> new ApiException(
                        HttpStatus.CONFLICT, "INVALID_TRANSITION",
                        "当前维修周期不可提交验收", Map.of(), null));
        if (cycle.endedAt() != null) {
            throw new ApiException(HttpStatus.CONFLICT, "INVALID_TRANSITION",
                    "当前维修周期已结束", Map.of(), null);
        }
        RepairRecordRecord repairRecord = repairRepository.findRepairRecordByCycle(cycle.id())
                .orElseThrow(() -> new ApiException(
                        HttpStatus.CONFLICT, "INVALID_TRANSITION",
                        "当前维修周期维修记录不完整，不能提交验收", Map.of(), null));
        if (!isRepairRecordComplete(repairRecord)) {
            throw new ApiException(HttpStatus.CONFLICT, "INVALID_TRANSITION",
                    "当前维修周期维修记录不完整，不能提交验收", Map.of(), null);
        }
        int ended = repairRepository.endCycle(cycle.id(), now);
        if (ended != 1) {
            throw new ApiException(HttpStatus.CONFLICT, "INVALID_TRANSITION",
                    "当前维修周期已结束", Map.of(), null);
        }
        int updated = workOrderRepository.updateSubmittedForAcceptance(workOrderId, now, now);
        if (updated != 1) {
            throw new InvalidTransitionException(
                    workOrderId, state.status(), ACTION_SUBMIT_ACCEPTANCE, EXPECTED_SUBMIT,
                    "工单当前状态不允许提交验收");
        }
        updateEquipmentStatusAfterLeavingInProgress(
                preLock.equipmentId(), workOrderId, lockedEquipment.status(), now);
        workOrderRepository.closeCurrentStatusHistory(workOrderId, now);
        workOrderRepository.insertStatusHistory(
                workOrderId, STATUS_IN_PROGRESS, STATUS_PENDING_ACCEPTANCE, actor.userId(), now);

        Instant firstSubmittedAt = state.firstSubmittedAt() == null ? now : state.firstSubmittedAt();
        Map<String, Object> before = new LinkedHashMap<>();
        before.put("status", STATUS_IN_PROGRESS);
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("status", STATUS_PENDING_ACCEPTANCE);
        after.put("repair_cycle_id", cycle.id());
        after.put("submit_acceptance_at", now);
        after.put("first_submitted_at", firstSubmittedAt);
        auditRecorder.record(new AuditEntry(
                actor.userId(), actor.role(),
                "work_order.submitted_for_acceptance", "work_order", workOrderId,
                before, after, TraceIdFilter.currentTraceId(), ip, now));

        RepairCycleRecord endedCycle = new RepairCycleRecord(
                cycle.id(), cycle.workOrderId(), cycle.cycleNo(), cycle.startedAt(), now,
                cycle.pauseSeconds(), cycle.isRework(), cycle.createdAt());
        return new SubmitAcceptanceResult(
                workOrderId, state.orderNo(), STATUS_PENDING_ACCEPTANCE, now, endedCycle, repairRecord);
    }

    public AcceptanceResult recordAcceptance(long workOrderId, String rawBody,
                                             AcceptanceActor actor, String ip) {
        requireRole(actor == null ? null : actor.role(), "operator");
        if (workOrderId < 1) {
            throw ApiException.badRequest("工单 ID 不合法");
        }
        ValidatedAcceptance request = parseAcceptanceRequest(rawBody);
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        boolean passed = RESULT_PASSED.equals(request.result());

        WorkOrderRecord preLock = workOrderRepository.findById(workOrderId)
                .orElseThrow(() -> ApiException.notFound("工单不存在"));
        EquipmentRecord equipment = passed
                ? catalogRepository.lockEquipmentById(preLock.equipmentId())
                        .orElseThrow(() -> ApiException.notFound("设备不存在"))
                : catalogRepository.findEquipmentById(preLock.equipmentId())
                        .orElseThrow(() -> ApiException.notFound("设备不存在"));
        WorkOrderLifecycleState state = workOrderRepository.findLifecycleForUpdate(workOrderId)
                .orElseThrow(() -> ApiException.notFound("工单不存在"));
        requireOperatorScope(actor, equipment, state);
        if (!STATUS_PENDING_ACCEPTANCE.equals(state.status())) {
            throw new InvalidTransitionException(
                    workOrderId, state.status(), ACTION_ACCEPTANCE, EXPECTED_ACCEPTANCE,
                    "工单当前状态不允许验收");
        }
        RepairCycleRecord cycle = repairRepository.findLatestCycle(workOrderId)
                .orElseThrow(() -> new ApiException(
                        HttpStatus.CONFLICT, "INVALID_TRANSITION",
                        "工单缺少维修周期，不能验收", Map.of(), null));
        if (cycle.endedAt() == null) {
            throw new ApiException(HttpStatus.CONFLICT, "INVALID_TRANSITION",
                    "维修周期尚未结束，不能验收", Map.of(), null);
        }
        long acceptanceRecordId = repairRepository.insertAcceptanceRecord(
                workOrderId, cycle.id(), request.result(), request.comment(),
                request.reworkReason(), actor.userId(), now, now);

        List<String> truncatedFields = new ArrayList<>();
        if (passed) {
            int updated = workOrderRepository.updateAcceptancePassed(workOrderId, now, now);
            if (updated != 1) {
                throw new InvalidTransitionException(
                        workOrderId, state.status(), ACTION_ACCEPTANCE, EXPECTED_ACCEPTANCE,
                        "工单当前状态不允许验收");
            }
            workOrderRepository.closeCurrentStatusHistory(workOrderId, now);
            workOrderRepository.insertStatusHistory(
                    workOrderId, STATUS_PENDING_ACCEPTANCE, STATUS_PENDING_CLOSE, actor.userId(), now);

            boolean downtimeEnded = false;
            String equipmentStatus = equipment.status();
            var activeDowntime = downtimeRepository.findActiveByEquipmentIdForUpdate(state.equipmentId());
            if (activeDowntime.isPresent()) {
                DowntimeRecord downtime = activeDowntime.get();
                boolean linked = downtimeRepository.existsLink(downtime.id(), workOrderId);
                if (linked && !downtimeRepository.hasOtherActiveWorkOrder(downtime.id(), workOrderId)) {
                    int ended = downtimeRepository.endActiveDowntime(downtime.id(), now);
                    if (ended == 1) {
                        downtimeEnded = true;
                        if (!"retired".equals(equipment.status())) {
                            if (!"running".equals(equipment.status())) {
                                catalogRepository.updateEquipmentStatus(equipment.id(), "running", now);
                            }
                            equipmentStatus = "running";
                        }
                    }
                }
            }

            Map<String, Object> before = new LinkedHashMap<>();
            before.put("status", STATUS_PENDING_ACCEPTANCE);
            Map<String, Object> after = new LinkedHashMap<>();
            after.put("status", STATUS_PENDING_CLOSE);
            after.put("acceptance_record_id", acceptanceRecordId);
            after.put("result", RESULT_PASSED);
            after.put("comment", truncateForAudit(request.comment(), "comment", truncatedFields));
            after.put("accepted_acceptance_at", now);
            after.put("downtime_ended", downtimeEnded);
            after.put("equipment_status", equipmentStatus);
            if (!truncatedFields.isEmpty()) {
                after.put("truncated_fields", List.copyOf(truncatedFields));
            }
            auditRecorder.record(new AuditEntry(
                    actor.userId(), actor.role(),
                    "work_order.acceptance_passed", "work_order", workOrderId,
                    before, after, TraceIdFilter.currentTraceId(), ip, now));
            return new AcceptanceResult(
                    workOrderId, state.orderNo(), STATUS_PENDING_CLOSE, now, acceptanceRecordId);
        }

        int updated = workOrderRepository.updateAcceptanceRejected(workOrderId, now, now);
        if (updated != 1) {
            throw new InvalidTransitionException(
                    workOrderId, state.status(), ACTION_ACCEPTANCE, EXPECTED_ACCEPTANCE,
                    "工单当前状态不允许验收");
        }
        PermitRecord newPermit = safetyPermitService.resetToHold(
                workOrderId, state.slaClass(), actor.userId(), now);
        workOrderRepository.closeCurrentStatusHistory(workOrderId, now);
        workOrderRepository.insertStatusHistory(
                workOrderId, STATUS_PENDING_ACCEPTANCE, STATUS_RETURNED, actor.userId(), now);

        Map<String, Object> before = new LinkedHashMap<>();
        before.put("status", STATUS_PENDING_ACCEPTANCE);
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("status", STATUS_RETURNED);
        after.put("acceptance_record_id", acceptanceRecordId);
        after.put("result", RESULT_REJECTED);
        after.put("comment", truncateForAudit(request.comment(), "comment", truncatedFields));
        after.put("rework_reason",
                truncateForAudit(request.reworkReason(), "rework_reason", truncatedFields));
        after.put("new_permit_version", newPermit.version());
        after.put("accepted_acceptance_at", now);
        after.put("equipment_status", equipment.status());
        if (!truncatedFields.isEmpty()) {
            after.put("truncated_fields", List.copyOf(truncatedFields));
        }
        auditRecorder.record(new AuditEntry(
                actor.userId(), actor.role(),
                "work_order.acceptance_rejected", "work_order", workOrderId,
                before, after, TraceIdFilter.currentTraceId(), ip, now));
        return new AcceptanceResult(
                workOrderId, state.orderNo(), STATUS_RETURNED, now, acceptanceRecordId);
    }

    public CloseResult close(long workOrderId, String rawBody, WorkOrderActor actor, String ip) {
        requireRole(actor == null ? null : actor.role(), "supervisor");
        if (workOrderId < 1) {
            throw ApiException.badRequest("工单 ID 不合法");
        }
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);

        WorkOrderLifecycleState state = workOrderRepository.findLifecycleForUpdate(workOrderId)
                .orElseThrow(() -> ApiException.notFound("工单不存在"));
        if (!STATUS_PENDING_CLOSE.equals(state.status())) {
            throw new InvalidTransitionException(
                    workOrderId, state.status(), ACTION_CLOSE, EXPECTED_CLOSE,
                    "工单当前状态不允许关单");
        }
        if (inventoryRepository.hasActiveReservationForWorkOrder(workOrderId)) {
            throw new ApiException(HttpStatus.CONFLICT, "ACTIVE_RESERVATION_ON_CLOSE",
                    "工单存在未发剩余预占，不能关单", Map.of(), null);
        }
        int updated = workOrderRepository.updateClosed(workOrderId, actor.userId(), now, now);
        if (updated != 1) {
            throw new InvalidTransitionException(
                    workOrderId, state.status(), ACTION_CLOSE, EXPECTED_CLOSE,
                    "工单当前状态不允许关单");
        }
        workOrderRepository.closeCurrentStatusHistory(workOrderId, now);
        workOrderRepository.insertStatusHistory(
                workOrderId, STATUS_PENDING_CLOSE, STATUS_COMPLETED, actor.userId(), now);

        Map<String, Object> before = new LinkedHashMap<>();
        before.put("status", STATUS_PENDING_CLOSE);
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("status", STATUS_COMPLETED);
        after.put("closed_at", now);
        after.put("closed_by", actor.userId());
        auditRecorder.record(new AuditEntry(
                actor.userId(), actor.role(),
                "work_order.closed", "work_order", workOrderId,
                before, after, TraceIdFilter.currentTraceId(), ip, now));
        return new CloseResult(workOrderId, state.orderNo(), STATUS_COMPLETED, now, now, actor.userId());
    }

    public void validateSubmitAcceptanceRequest(String rawBody) {
        // No request body is defined for this endpoint; strict UTF-8 decoding
        // already happens in the controller before idempotency claim/replay.
    }

    public void validateAcceptanceRequest(String rawBody) {
        parseAcceptanceRequest(rawBody);
    }

    public void validateCloseRequest(String rawBody) {
        // No request body is defined for this endpoint; strict UTF-8 decoding
        // already happens in the controller before idempotency claim/replay.
    }

    private ValidatedAcceptance parseAcceptanceRequest(String rawBody) {
        JsonNode root = parseObject(rawBody);
        Set<String> names = fieldNames(root);
        if (!ACCEPTANCE_FIELDS.containsAll(names) || !names.contains("result")) {
            throw ApiException.badRequest("请求参数不合法");
        }
        JsonNode resultNode = root.get("result");
        if (resultNode == null || !resultNode.isString()) {
            throw ApiException.badRequest("result 不合法");
        }
        String result = resultNode.stringValue();
        if (!RESULT_PASSED.equals(result) && !RESULT_REJECTED.equals(result)) {
            throw ApiException.badRequest("result 不合法");
        }
        String comment = optionalText(root.get("comment"), "comment");
        String reworkReason = optionalText(root.get("rework_reason"), "rework_reason");
        if (RESULT_REJECTED.equals(result) && (reworkReason == null || reworkReason.isBlank())) {
            throw ApiException.badRequest("rework_reason 必填");
        }
        return new ValidatedAcceptance(result, comment, reworkReason);
    }

    private static String optionalText(JsonNode node, String fieldName) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isString()) {
            throw ApiException.badRequest(fieldName + " 必须为字符串");
        }
        String value = node.stringValue();
        if (value.getBytes(StandardCharsets.UTF_8).length > MAX_TEXT_UTF8_BYTES) {
            throw ApiException.badRequest(fieldName + " 超过最大长度");
        }
        return value;
    }

    private JsonNode parseObject(String rawBody) {
        if (rawBody == null || rawBody.isBlank()) {
            throw ApiException.badRequest("请求参数不合法");
        }
        try {
            JsonNode root = jsonMapper.readTree(rawBody);
            if (root == null || !root.isObject()) {
                throw ApiException.badRequest("请求参数不合法");
            }
            return root;
        } catch (JacksonException exception) {
            throw ApiException.badRequest("请求参数不合法");
        }
    }

    private static Set<String> fieldNames(JsonNode root) {
        Set<String> names = new HashSet<>();
        for (String name : root.propertyNames()) {
            names.add(name);
        }
        return names;
    }

    private void updateEquipmentStatusAfterLeavingInProgress(long equipmentId, long workOrderId,
                                                             String currentEquipmentStatus, Instant now) {
        boolean activeDowntime = catalogRepository.findActiveDowntime(equipmentId).isPresent();
        String targetStatus;
        if (activeDowntime) {
            targetStatus = workOrderRepository.existsOtherInProgressForEquipment(equipmentId, workOrderId)
                    ? "maintenance" : "down";
        } else {
            targetStatus = "running";
        }
        if (!"retired".equals(currentEquipmentStatus) && !targetStatus.equals(currentEquipmentStatus)) {
            catalogRepository.updateEquipmentStatus(equipmentId, targetStatus, now);
        }
    }

    private static boolean isRepairRecordComplete(RepairRecordRecord record) {
        return record.cause() != null && !record.cause().isBlank()
                && record.measures() != null && !record.measures().isBlank()
                && record.testResult() != null && !record.testResult().isBlank()
                && record.laborHours() != null && record.laborHours().signum() >= 0;
    }

    private static void requireRole(String actorRole, String expectedRole) {
        if (!expectedRole.equals(actorRole)) {
            throw ApiException.forbidden("无权限执行该操作");
        }
    }

    private static void requireOperatorScope(AcceptanceActor actor, EquipmentRecord equipment,
                                             WorkOrderLifecycleState state) {
        boolean sameWorkshop = actor.workshop() != null && actor.workshop().equals(equipment.workshop());
        boolean reporter = state.reporterId() != null && state.reporterId().equals(actor.userId());
        if (!sameWorkshop && !reporter) {
            throw ApiException.notFound("工单不存在");
        }
    }

    private static String truncateForAudit(String value, String fieldName, List<String> truncatedFields) {
        if (value == null) {
            return null;
        }
        if (value.codePointCount(0, value.length()) <= MAX_AUDIT_TEXT_LENGTH) {
            return value;
        }
        truncatedFields.add(fieldName);
        int endIndex = value.offsetByCodePoints(0, MAX_AUDIT_TEXT_LENGTH);
        return value.substring(0, endIndex);
    }

    public record SubmitAcceptanceResult(
            long workOrderId,
            String orderNo,
            String status,
            Instant updatedAt,
            RepairCycleRecord cycle,
            RepairRecordRecord repairRecord) {
    }

    public record AcceptanceResult(
            long workOrderId,
            String orderNo,
            String status,
            Instant updatedAt,
            long acceptanceRecordId) {
    }

    public record CloseResult(
            long workOrderId,
            String orderNo,
            String status,
            Instant updatedAt,
            Instant closedAt,
            long closedBy) {
    }

    private record ValidatedAcceptance(String result, String comment, String reworkReason) {
    }
}
