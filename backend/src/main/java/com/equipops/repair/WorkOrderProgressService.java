package com.equipops.repair;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import com.equipops.catalog.CatalogRepository;
import com.equipops.catalog.CatalogRepository.EquipmentRecord;
import com.equipops.inventory.InventoryRepository;
import com.equipops.permit.PermitGateException;
import com.equipops.permit.PermitRepository.PermitRecord;
import com.equipops.permit.SafetyPermitService;
import com.equipops.repair.RepairRepository.PauseRecord;
import com.equipops.repair.RepairRepository.RepairCycleRecord;
import com.equipops.repair.RepairRepository.RepairRecordRecord;
import com.equipops.shared.audit.AuditEntry;
import com.equipops.shared.audit.AuditRecorder;
import com.equipops.shared.web.ApiException;
import com.equipops.shared.web.StrictJson;
import com.equipops.shared.web.TraceIdFilter;
import com.equipops.workorder.InvalidTransitionException;
import com.equipops.workorder.WorkOrderActor;
import com.equipops.workorder.WorkOrderRepository;
import com.equipops.workorder.WorkOrderRepository.WorkOrderActionState;
import com.equipops.workorder.WorkOrderRepository.WorkOrderRecord;

/**
 * Start/rework transitions and in-progress repair record upsert. Start locks
 * equipment then work_order and reuses SafetyPermitService for the shared
 * permit version/release gate.
 */
@Service
public class WorkOrderProgressService {

    public static final String STATUS_ACCEPTED = "accepted";
    public static final String STATUS_RETURNED = "returned";
    public static final String STATUS_IN_PROGRESS = "in_progress";
    public static final String STATUS_PAUSED = "paused";
    public static final String ACTION_START = "start";
    public static final String ACTION_REPAIR_RECORD = "repair_record";
    public static final String ACTION_PAUSE = "pause";
    public static final String ACTION_CONTINUE_REPAIR = "continue_repair";
    public static final String EXPECTED_START_STATES = "accepted/returned";
    public static final String EXPECTED_PAUSE_STATES = "accepted/in_progress";
    public static final String EXPECTED_CONTINUE_STATES = "paused";
    public static final String PAUSE_REASON_WAITING_PARTS = "waiting_parts";
    private static final int MAX_AUDIT_TEXT_LENGTH = 500;
    private static final int MAX_TEXT_UTF8_BYTES = 65535;
    private static final int MAX_PAUSE_NOTE_CODE_POINTS = 200;
    private static final BigDecimal MAX_LABOR_HOURS = new BigDecimal("9999.99");

    private final WorkOrderRepository workOrderRepository;
    private final CatalogRepository catalogRepository;
    private final SafetyPermitService safetyPermitService;
    private final RepairRepository repairRepository;
    private final InventoryRepository inventoryRepository;
    private final AuditRecorder auditRecorder;
    private final Clock clock;

    public WorkOrderProgressService(WorkOrderRepository workOrderRepository,
                                    CatalogRepository catalogRepository,
                                    SafetyPermitService safetyPermitService,
                                    RepairRepository repairRepository,
                                    InventoryRepository inventoryRepository,
                                    AuditRecorder auditRecorder,
                                    Clock clock) {
        this.workOrderRepository = workOrderRepository;
        this.catalogRepository = catalogRepository;
        this.safetyPermitService = safetyPermitService;
        this.repairRepository = repairRepository;
        this.inventoryRepository = inventoryRepository;
        this.auditRecorder = auditRecorder;
        this.clock = clock;
    }

    public StartResult start(long workOrderId, String rawBody, WorkOrderActor actor, String ip) {
        if (actor == null || !"technician".equals(actor.role())) {
            throw ApiException.forbidden("无权限执行该操作");
        }
        if (workOrderId < 1) {
            throw ApiException.badRequest("工单 ID 不合法");
        }
        int expectedPermitVersion = parseExpectedPermitVersion(rawBody);
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);

        WorkOrderRecord preLock = workOrderRepository.findById(workOrderId)
                .orElseThrow(() -> ApiException.notFound("工单不存在"));
        catalogRepository.lockEquipmentById(preLock.equipmentId())
                .orElseThrow(() -> ApiException.notFound("设备不存在"));
        WorkOrderActionState state = workOrderRepository.findByIdForUpdate(workOrderId)
                .orElseThrow(() -> ApiException.notFound("工单不存在"));
        if (state.assignedTo() == null || !state.assignedTo().equals(actor.userId())) {
            throw ApiException.notFound("工单不存在");
        }
        if (!STATUS_ACCEPTED.equals(state.status()) && !STATUS_RETURNED.equals(state.status())) {
            throw new InvalidTransitionException(
                    workOrderId, state.status(), ACTION_START, EXPECTED_START_STATES,
                    "工单当前状态不允许开工");
        }
        PermitRecord permit;
        try {
            permit = safetyPermitService.requireReleased(workOrderId, expectedPermitVersion);
        } catch (PermitGateException exception) {
            throw new StartRejectedException(workOrderId, state.status(), exception);
        }

        boolean rework = STATUS_RETURNED.equals(state.status());
        int cycleNo;
        if (rework) {
            int maxCycleNo = repairRepository.findLatestCycle(workOrderId)
                    .map(RepairCycleRecord::cycleNo)
                    .orElse(0);
            cycleNo = maxCycleNo + 1;
        } else {
            cycleNo = 1;
        }
        long cycleId = repairRepository.insertCycle(workOrderId, cycleNo, now, rework, now);
        RepairCycleRecord cycle = new RepairCycleRecord(
                cycleId, workOrderId, cycleNo, now, null, 0L, rework, now);

        int updated = workOrderRepository.updateStarted(workOrderId, state.status(), now, now);
        if (updated != 1) {
            throw new InvalidTransitionException(
                    workOrderId, state.status(), ACTION_START, EXPECTED_START_STATES,
                    "工单当前状态不允许开工");
        }
        if (catalogRepository.hasActiveDowntimeLinkedToWorkOrder(preLock.equipmentId(), workOrderId)) {
            catalogRepository.updateEquipmentStatus(preLock.equipmentId(), "maintenance", now);
        }
        workOrderRepository.closeCurrentStatusHistory(workOrderId, now);
        workOrderRepository.insertStatusHistory(
                workOrderId, state.status(), STATUS_IN_PROGRESS, actor.userId(), now);

        Map<String, Object> before = new LinkedHashMap<>();
        before.put("status", state.status());
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("status", STATUS_IN_PROGRESS);
        after.put("repair_cycle_id", cycleId);
        after.put("cycle_no", cycleNo);
        after.put("is_rework", rework);
        after.put("permit_version", permit.version());
        after.put("start_repair_at", now);
        auditRecorder.record(new AuditEntry(
                actor.userId(), actor.role(),
                "work_order.started", "work_order", workOrderId,
                before, after, TraceIdFilter.currentTraceId(), ip, now));
        return new StartResult(workOrderId, state.orderNo(), STATUS_IN_PROGRESS, now, cycle);
    }

    public void recordStartRejected(StartRejectedException exception, WorkOrderActor actor, String ip) {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        Map<String, Object> before = new LinkedHashMap<>();
        before.put("status", exception.currentStatus());
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("attempted_action", ACTION_START);
        after.put("expected_from", EXPECTED_START_STATES);
        after.put("to_status", null);
        after.put("error_code", exception.code());
        after.put("expected_permit_version", exception.expectedPermitVersion());
        after.put("latest_permit_version", exception.latestPermitVersion());
        after.put("permit_result", exception.permitResult());
        auditRecorder.record(new AuditEntry(
                actor.userId(), actor.role(),
                "work_order.start_rejected", "work_order", exception.workOrderId(),
                before, after, TraceIdFilter.currentTraceId(), ip, now));
    }

    public PauseResult pause(long workOrderId, String rawBody, WorkOrderActor actor, String ip) {
        requireTechnicianOrSupervisor(actor);
        if (workOrderId < 1) {
            throw ApiException.badRequest("工单 ID 不合法");
        }
        ValidatedPause request = parsePauseRequest(rawBody);
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);

        WorkOrderRecord preLock = workOrderRepository.findById(workOrderId)
                .orElseThrow(() -> ApiException.notFound("工单不存在"));
        EquipmentRecord lockedEquipment = catalogRepository.lockEquipmentById(preLock.equipmentId())
                .orElseThrow(() -> ApiException.notFound("设备不存在"));
        WorkOrderActionState state = workOrderRepository.findByIdForUpdate(workOrderId)
                .orElseThrow(() -> ApiException.notFound("工单不存在"));
        requireOwnershipForTechnician(actor, state);
        String fromStatus = state.status();
        if (!STATUS_ACCEPTED.equals(fromStatus) && !STATUS_IN_PROGRESS.equals(fromStatus)) {
            throw new InvalidTransitionException(
                    workOrderId, fromStatus, ACTION_PAUSE, EXPECTED_PAUSE_STATES,
                    "工单当前状态不允许暂停");
        }
        if (STATUS_ACCEPTED.equals(fromStatus)) {
            safetyPermitService.requireLatestReleased(workOrderId);
        }
        long pauseId = repairRepository.insertPause(
                workOrderId, fromStatus, PAUSE_REASON_WAITING_PARTS, request.note(), now, now);
        int updated = workOrderRepository.updatePaused(
                workOrderId, fromStatus, PAUSE_REASON_WAITING_PARTS, request.note(), now, now);
        if (updated != 1) {
            throw new InvalidTransitionException(
                    workOrderId, fromStatus, ACTION_PAUSE, EXPECTED_PAUSE_STATES,
                    "工单当前状态不允许暂停");
        }
        if (STATUS_IN_PROGRESS.equals(fromStatus)) {
            updateEquipmentStatusAfterLeavingInProgress(
                    preLock.equipmentId(), workOrderId, lockedEquipment.status(), now);
        }
        workOrderRepository.closeCurrentStatusHistory(workOrderId, now);
        workOrderRepository.insertStatusHistory(
                workOrderId, fromStatus, STATUS_PAUSED, actor.userId(), now);

        Map<String, Object> before = new LinkedHashMap<>();
        before.put("status", fromStatus);
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("status", STATUS_PAUSED);
        after.put("paused_from_status", fromStatus);
        after.put("pause_reason", PAUSE_REASON_WAITING_PARTS);
        after.put("pause_note", request.note());
        after.put("pause_started_at", now);
        after.put("pause_id", pauseId);
        auditRecorder.record(new AuditEntry(
                actor.userId(), actor.role(),
                "work_order.paused", "work_order", workOrderId,
                before, after, TraceIdFilter.currentTraceId(), ip, now));
        return new PauseResult(workOrderId, state.orderNo(), STATUS_PAUSED, now, pauseId);
    }

    public ContinueResult continueRepair(long workOrderId, String rawBody, WorkOrderActor actor, String ip) {
        requireTechnicianOrSupervisor(actor);
        if (workOrderId < 1) {
            throw ApiException.badRequest("工单 ID 不合法");
        }
        int expectedPermitVersion = parseExpectedPermitVersion(rawBody);
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);

        WorkOrderRecord preLock = workOrderRepository.findById(workOrderId)
                .orElseThrow(() -> ApiException.notFound("工单不存在"));
        catalogRepository.lockEquipmentById(preLock.equipmentId())
                .orElseThrow(() -> ApiException.notFound("设备不存在"));
        WorkOrderActionState state = workOrderRepository.findByIdForUpdate(workOrderId)
                .orElseThrow(() -> ApiException.notFound("工单不存在"));
        requireOwnershipForTechnician(actor, state);
        if (!STATUS_PAUSED.equals(state.status())) {
            throw new InvalidTransitionException(
                    workOrderId, state.status(), ACTION_CONTINUE_REPAIR, EXPECTED_CONTINUE_STATES,
                    "工单当前状态不允许恢复维修");
        }
        safetyPermitService.requireReleased(workOrderId, expectedPermitVersion);
        PauseRecord openPause = repairRepository.findOpenPauseForUpdate(workOrderId)
                .orElseThrow(() -> new ApiException(
                        HttpStatus.CONFLICT, "INVALID_TRANSITION",
                        "工单缺少打开的暂停区间", Map.of(), null));
        if (!inventoryRepository.existsIssueMovementSince(workOrderId, openPause.startedAt())) {
            throw new ApiException(
                    HttpStatus.CONFLICT, "CONTINUE_CONDITION_NOT_MET",
                    "自本次暂停以来尚无发料记录，不能恢复维修", Map.of(), null);
        }
        long durationSeconds = Math.max(0L, Duration.between(openPause.startedAt(), now).getSeconds());
        int closed = repairRepository.closePause(openPause.id(), now, durationSeconds);
        if (closed != 1) {
            throw new ApiException(HttpStatus.CONFLICT, "INVALID_TRANSITION",
                    "暂停区间已闭合", Map.of(), null);
        }
        Optional<RepairCycleRecord> latestCycle = repairRepository.findLatestCycle(workOrderId);
        RepairCycleRecord cycle;
        if (latestCycle.isEmpty()) {
            long cycleId = repairRepository.insertCycle(workOrderId, 1, now, false, now);
            cycle = new RepairCycleRecord(cycleId, workOrderId, 1, now, null, 0L, false, now);
        } else {
            RepairCycleRecord existing = latestCycle.get();
            if (existing.endedAt() != null) {
                throw new ApiException(HttpStatus.CONFLICT, "INVALID_TRANSITION",
                        "当前维修周期已结束", Map.of(), null);
            }
            repairRepository.accumulatePauseSeconds(existing.id(), durationSeconds);
            cycle = new RepairCycleRecord(
                    existing.id(), existing.workOrderId(), existing.cycleNo(),
                    existing.startedAt(), existing.endedAt(),
                    existing.pauseSeconds() + durationSeconds,
                    existing.isRework(), existing.createdAt());
        }
        int updated = workOrderRepository.updateResumed(workOrderId, now, now, now);
        if (updated != 1) {
            throw new InvalidTransitionException(
                    workOrderId, state.status(), ACTION_CONTINUE_REPAIR, EXPECTED_CONTINUE_STATES,
                    "工单当前状态不允许恢复维修");
        }
        if (catalogRepository.hasActiveDowntimeLinkedToWorkOrder(preLock.equipmentId(), workOrderId)) {
            catalogRepository.updateEquipmentStatus(preLock.equipmentId(), "maintenance", now);
        }
        workOrderRepository.closeCurrentStatusHistory(workOrderId, now);
        workOrderRepository.insertStatusHistory(
                workOrderId, STATUS_PAUSED, STATUS_IN_PROGRESS, actor.userId(), now);

        Map<String, Object> before = new LinkedHashMap<>();
        before.put("status", STATUS_PAUSED);
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("status", STATUS_IN_PROGRESS);
        after.put("pause_ended_at", now);
        after.put("cycle_no", cycle.cycleNo());
        after.put("pause_seconds", cycle.pauseSeconds());
        after.put("start_repair_at", now);
        auditRecorder.record(new AuditEntry(
                actor.userId(), actor.role(),
                "work_order.resumed", "work_order", workOrderId,
                before, after, TraceIdFilter.currentTraceId(), ip, now));
        return new ContinueResult(workOrderId, state.orderNo(), STATUS_IN_PROGRESS, now, cycle);
    }

    public RepairRecordResult saveRepairRecord(long workOrderId, String rawBody,
                                               WorkOrderActor actor, String ip) {
        if (actor == null || !"technician".equals(actor.role())) {
            throw ApiException.forbidden("无权限执行该操作");
        }
        if (workOrderId < 1) {
            throw ApiException.badRequest("工单 ID 不合法");
        }
        ValidatedRepairRecord request = parseRepairRecordRequest(rawBody);
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);

        WorkOrderActionState state = workOrderRepository.findByIdForUpdate(workOrderId)
                .orElseThrow(() -> ApiException.notFound("工单不存在"));
        if (state.assignedTo() == null || !state.assignedTo().equals(actor.userId())) {
            throw ApiException.notFound("工单不存在");
        }
        if (!STATUS_IN_PROGRESS.equals(state.status())) {
            throw new InvalidTransitionException(
                    workOrderId, state.status(), ACTION_REPAIR_RECORD, STATUS_IN_PROGRESS,
                    "工单当前状态不允许保存维修记录");
        }
        RepairCycleRecord cycle = repairRepository.findLatestCycle(workOrderId).orElse(null);
        if (cycle == null || cycle.endedAt() != null) {
            throw new ApiException(HttpStatus.CONFLICT, "INVALID_TRANSITION",
                    "当前维修周期不可写维修记录", Map.of(), null);
        }
        RepairRecordRecord existing = repairRepository.findRepairRecordByCycle(cycle.id()).orElse(null);
        RepairRecordRecord record;
        Map<String, Object> before = null;
        if (existing == null) {
            long recordId = repairRepository.insertRepairRecord(
                    workOrderId, cycle.id(), request.cause(), request.measures(),
                    request.testResult(), request.laborHours(), actor.userId(), now, now, now);
            record = new RepairRecordRecord(
                    recordId, workOrderId, cycle.id(), request.cause(), request.measures(),
                    request.testResult(), request.laborHours(), actor.userId(), now, now, now);
        } else {
            before = recordAuditMap(existing, cycle.cycleNo());
            repairRepository.updateRepairRecord(
                    existing.id(), request.cause(), request.measures(), request.testResult(),
                    request.laborHours(), actor.userId(), now, now);
            record = new RepairRecordRecord(
                    existing.id(), workOrderId, cycle.id(), request.cause(), request.measures(),
                    request.testResult(), request.laborHours(), actor.userId(), now,
                    existing.createdAt(), now);
        }
        Map<String, Object> after = recordAuditMap(record, cycle.cycleNo());
        auditRecorder.record(new AuditEntry(
                actor.userId(), actor.role(),
                "work_order.repair_record_saved", "work_order", workOrderId,
                before, after, TraceIdFilter.currentTraceId(), ip, now));
        return new RepairRecordResult(
                workOrderId, state.orderNo(), STATUS_IN_PROGRESS, now, record);
    }

    public void validateStartRequest(long workOrderId, String rawBody) {
        requirePositiveWorkOrderId(workOrderId);
        parseExpectedPermitVersion(rawBody);
    }

    public void validatePauseRequest(long workOrderId, String rawBody) {
        requirePositiveWorkOrderId(workOrderId);
        parsePauseRequest(rawBody);
    }

    public void validateContinueRepairRequest(long workOrderId, String rawBody) {
        requirePositiveWorkOrderId(workOrderId);
        parseExpectedPermitVersion(rawBody);
    }

    public void validateRepairRecordRequest(long workOrderId, String rawBody) {
        requirePositiveWorkOrderId(workOrderId);
        parseRepairRecordRequest(rawBody);
    }

    private static void requirePositiveWorkOrderId(long workOrderId) {
        if (workOrderId < 1) {
            throw ApiException.badRequest("工单 ID 不合法");
        }
    }

    private int parseExpectedPermitVersion(String rawBody) {
        ExpectedPermitVersionRequest request = StrictJson.bind(rawBody, ExpectedPermitVersionRequest.class);
        int value = request.expected_permit_version();
        if (value < 0) {
            throw ApiException.badRequest("expected_permit_version 不合法");
        }
        return value;
    }

    private ValidatedPause parsePauseRequest(String rawBody) {
        PauseRequest request = StrictJson.bind(rawBody, PauseRequest.class);
        if (!PAUSE_REASON_WAITING_PARTS.equals(request.reason())) {
            throw ApiException.badRequest("reason 不合法");
        }
        String note = request.note();
        if (note != null && note.codePointCount(0, note.length()) > MAX_PAUSE_NOTE_CODE_POINTS) {
            throw ApiException.badRequest("note 超过最大长度");
        }
        return new ValidatedPause(note);
    }

    private static void requireTechnicianOrSupervisor(WorkOrderActor actor) {
        if (actor == null || !("technician".equals(actor.role()) || "supervisor".equals(actor.role()))) {
            throw ApiException.forbidden("无权限执行该操作");
        }
    }

    private static void requireOwnershipForTechnician(WorkOrderActor actor, WorkOrderActionState state) {
        if ("technician".equals(actor.role())
                && (state.assignedTo() == null || !state.assignedTo().equals(actor.userId()))) {
            throw ApiException.notFound("工单不存在");
        }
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

    private ValidatedRepairRecord parseRepairRecordRequest(String rawBody) {
        RepairRecordRequest request = StrictJson.bind(rawBody, RepairRecordRequest.class);
        String cause = requireTextField(request.cause(), "cause");
        String measures = requireTextField(request.measures(), "measures");
        String testResult = requireTextField(request.test_result(), "test_result");
        BigDecimal laborHours = normalizeLaborHours(request.labor_hours());
        return new ValidatedRepairRecord(cause, measures, testResult, laborHours);
    }

    private static String requireTextField(String value, String fieldName) {
        if (value == null || value.isBlank()) {
            throw ApiException.badRequest(fieldName + " 必填");
        }
        if (value.getBytes(StandardCharsets.UTF_8).length > MAX_TEXT_UTF8_BYTES) {
            throw ApiException.badRequest(fieldName + " 超过最大长度");
        }
        return value;
    }

    private static Map<String, Object> recordAuditMap(RepairRecordRecord record, int cycleNo) {
        List<String> truncatedFields = new ArrayList<>();
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("repair_record_id", record.id());
        map.put("repair_cycle_id", record.repairCycleId());
        map.put("cycle_no", cycleNo);
        map.put("cause", truncateForAudit(record.cause(), "cause", truncatedFields));
        map.put("measures", truncateForAudit(record.measures(), "measures", truncatedFields));
        map.put("test_result", truncateForAudit(record.testResult(), "test_result", truncatedFields));
        map.put("labor_hours", record.laborHours());
        if (!truncatedFields.isEmpty()) {
            map.put("truncated_fields", List.copyOf(truncatedFields));
        }
        return map;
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

    private static BigDecimal normalizeLaborHours(BigDecimal laborHours) {
        if (laborHours.signum() < 0) {
            throw ApiException.badRequest("labor_hours 不能为负");
        }
        if (laborHours.compareTo(MAX_LABOR_HOURS) > 0) {
            throw ApiException.badRequest("labor_hours 超出范围");
        }
        if (laborHours.stripTrailingZeros().scale() > 2) {
            throw ApiException.badRequest("labor_hours 最多两位小数");
        }
        return laborHours.setScale(2, RoundingMode.UNNECESSARY);
    }

    public record StartResult(
            long workOrderId,
            String orderNo,
            String status,
            Instant updatedAt,
            RepairCycleRecord cycle) {
    }

    public record RepairRecordResult(
            long workOrderId,
            String orderNo,
            String status,
            Instant updatedAt,
            RepairRecordRecord record) {
    }

    public record PauseResult(
            long workOrderId,
            String orderNo,
            String status,
            Instant updatedAt,
            long pauseId) {
    }

    public record ContinueResult(
            long workOrderId,
            String orderNo,
            String status,
            Instant updatedAt,
            RepairCycleRecord cycle) {
    }

    private record ValidatedRepairRecord(
            String cause,
            String measures,
            String testResult,
            BigDecimal laborHours) {
    }

    private record ValidatedPause(String note) {
    }
}
