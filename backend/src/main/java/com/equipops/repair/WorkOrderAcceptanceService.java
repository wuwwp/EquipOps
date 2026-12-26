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

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import com.equipops.catalog.CatalogRepository;
import com.equipops.catalog.CatalogRepository.EquipmentRecord;
import com.equipops.downtime.DowntimeRepository;
import com.equipops.downtime.DowntimeRepository.DowntimeRecord;
import com.equipops.downtime.EquipmentStatusRules;
import com.equipops.inventory.InventoryRepository;
import com.equipops.permit.PermitRepository.PermitRecord;
import com.equipops.permit.SafetyPermitService;
import com.equipops.repair.RepairRepository.RepairCycleRecord;
import com.equipops.repair.RepairRepository.RepairRecordRecord;
import com.equipops.shared.audit.AuditEntry;
import com.equipops.shared.audit.AuditRecorder;
import com.equipops.shared.time.TimeIntervals;
import com.equipops.shared.security.WorkOrderAccessPolicy;
import com.equipops.shared.web.ApiException;
import com.equipops.shared.web.StrictJson;
import com.equipops.shared.web.StrictRequestBody;
import com.equipops.shared.web.TraceIdFilter;
import com.equipops.sla.SlaService;
import com.equipops.workorder.InvalidTransitionException;
import com.equipops.workorder.WorkOrderActor;
import com.equipops.workorder.WorkOrderRepository;
import com.equipops.workorder.WorkOrderRepository.WorkOrderLifecycleState;
import com.equipops.workorder.WorkOrderRepository.WorkOrderRecord;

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

    private final WorkOrderRepository workOrderRepository;
    private final CatalogRepository catalogRepository;
    private final RepairRepository repairRepository;
    private final SafetyPermitService safetyPermitService;
    private final InventoryRepository inventoryRepository;
    private final DowntimeRepository downtimeRepository;
    private final AuditRecorder auditRecorder;
    private final Clock clock;
    private final SlaService slaService;

    public WorkOrderAcceptanceService(WorkOrderRepository workOrderRepository,
                                      CatalogRepository catalogRepository,
                                      RepairRepository repairRepository,
                                      SafetyPermitService safetyPermitService,
                                      InventoryRepository inventoryRepository,
                                      DowntimeRepository downtimeRepository,
                                      AuditRecorder auditRecorder,
                                      Clock clock) {
        this(workOrderRepository, catalogRepository, repairRepository, safetyPermitService,
                inventoryRepository, downtimeRepository, auditRecorder, clock, null);
    }

    @Autowired
    public WorkOrderAcceptanceService(WorkOrderRepository workOrderRepository,
                                      CatalogRepository catalogRepository,
                                      RepairRepository repairRepository,
                                      SafetyPermitService safetyPermitService,
                                      InventoryRepository inventoryRepository,
                                      DowntimeRepository downtimeRepository,
                                      AuditRecorder auditRecorder,
                                      Clock clock,
                                      SlaService slaService) {
        this.workOrderRepository = workOrderRepository;
        this.catalogRepository = catalogRepository;
        this.repairRepository = repairRepository;
        this.safetyPermitService = safetyPermitService;
        this.inventoryRepository = inventoryRepository;
        this.downtimeRepository = downtimeRepository;
        this.auditRecorder = auditRecorder;
        this.clock = clock;
        this.slaService = slaService;
    }

    public SubmitAcceptanceResult submitAcceptance(long workOrderId, String rawBody,
                                                   WorkOrderActor actor, String ip) {
        requireRole(actor == null ? null : actor.role(), "technician");
        if (workOrderId < 1) {
            throw ApiException.badRequest("工单 ID 不合法");
        }

        WorkOrderRecord preLock = workOrderRepository.findById(workOrderId)
                .orElseThrow(() -> ApiException.notFound("工单不存在"));
        EquipmentRecord lockedEquipment = catalogRepository.lockEquipmentById(preLock.equipmentId())
                .orElseThrow(() -> ApiException.notFound("设备不存在"));
        WorkOrderLifecycleState state = workOrderRepository.findLifecycleForUpdate(workOrderId)
                .orElseThrow(() -> ApiException.notFound("工单不存在"));
        requireAssignedTechnician(actor, state);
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
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        TimeIntervals.requireOrdered(cycle.startedAt(), now,
                "repair_cycle id=" + cycle.id() + " work_order_id=" + workOrderId);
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
        if (slaService != null) {
            slaService.recordResolveAtFirstSubmission(workOrderId);
        }
        EquipmentStatusRules.recalculateAfterLeavingInProgress(catalogRepository, downtimeRepository,
                preLock.equipmentId(), lockedEquipment.status(), workOrderId, now);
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
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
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
            boolean linkedToActiveDowntime = false;
            var activeDowntime = downtimeRepository.findActiveByEquipmentIdForUpdate(state.equipmentId());
            if (activeDowntime.isPresent()) {
                DowntimeRecord downtime = activeDowntime.get();
                boolean linked = downtimeRepository.existsLink(downtime.id(), workOrderId);
                linkedToActiveDowntime = linked;
                if (linked && !downtimeRepository.hasOtherActiveWorkOrder(downtime.id(), workOrderId)) {
                    TimeIntervals.requireOrdered(downtime.startedAt(), now,
                            "downtime id=" + downtime.id() + " work_order_id=" + workOrderId);
                    int ended = downtimeRepository.endActiveDowntime(downtime.id(), now);
                    if (ended == 1) {
                        downtimeEnded = true;
                    }
                }
            }
            String equipmentStatus = linkedToActiveDowntime
                    ? EquipmentStatusRules.recalculate(
                            catalogRepository, downtimeRepository, equipment.id(), equipment.status(),
                            workOrderId, now)
                    : equipment.status();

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
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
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

    public void validateSubmitAcceptanceRequest(long workOrderId, String rawBody) {
        requirePositiveWorkOrderId(workOrderId);
        StrictRequestBody.requireEmpty(rawBody);
    }

    public void validateAcceptanceRequest(long workOrderId, String rawBody) {
        requirePositiveWorkOrderId(workOrderId);
        parseAcceptanceRequest(rawBody);
    }

    public void validateCloseRequest(long workOrderId, String rawBody) {
        requirePositiveWorkOrderId(workOrderId);
        StrictRequestBody.requireEmpty(rawBody);
    }

    private static void requirePositiveWorkOrderId(long workOrderId) {
        if (workOrderId < 1) {
            throw ApiException.badRequest("工单 ID 不合法");
        }
    }

    private ValidatedAcceptance parseAcceptanceRequest(String rawBody) {
        AcceptanceRequest request = StrictJson.bind(rawBody, AcceptanceRequest.class);
        String result = request.result();
        if (!RESULT_PASSED.equals(result) && !RESULT_REJECTED.equals(result)) {
            throw ApiException.badRequest("result 不合法");
        }
        String comment = optionalText(request.comment(), "comment");
        String reworkReason = optionalText(request.rework_reason(), "rework_reason");
        if (RESULT_REJECTED.equals(result) && (reworkReason == null || reworkReason.isBlank())) {
            throw ApiException.badRequest("rework_reason 必填");
        }
        return new ValidatedAcceptance(result, comment, reworkReason);
    }

    private static String optionalText(String value, String fieldName) {
        if (value == null) {
            return null;
        }
        if (value.getBytes(StandardCharsets.UTF_8).length > MAX_TEXT_UTF8_BYTES) {
            throw ApiException.badRequest(fieldName + " 超过最大长度");
        }
        return value;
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

    private static void requireAssignedTechnician(WorkOrderActor actor, WorkOrderLifecycleState state) {
        if (!WorkOrderAccessPolicy.isAssignedTo(actor.userId(), state.assignedTo())) {
            throw ApiException.outOfScope("工单不存在");
        }
    }

    private static void requireOperatorScope(AcceptanceActor actor, EquipmentRecord equipment,
                                             WorkOrderLifecycleState state) {
        boolean sameWorkshop = WorkOrderAccessPolicy.sameWorkshop(
                actor.workshop(), equipment.workshop());
        boolean reporter = WorkOrderAccessPolicy.isReporter(actor.userId(), state.reporterId());
        if (!sameWorkshop && !reporter) {
            throw ApiException.outOfScope("工单不存在");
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
