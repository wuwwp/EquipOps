package com.equipops.repair;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import com.equipops.catalog.CatalogRepository;
import com.equipops.catalog.CatalogRepository.EquipmentRecord;
import com.equipops.downtime.DowntimeRepository;
import com.equipops.downtime.EquipmentStatusRules;
import com.equipops.inventory.InventoryRepository;
import com.equipops.inventory.InventoryRepository.SparePartRecord;
import com.equipops.inventory.InventoryRepository.StockMovementRecord;
import com.equipops.inventory.StockLimits;
import com.equipops.permit.PermitGateException;
import com.equipops.permit.PermitRepository.PermitRecord;
import com.equipops.permit.SafetyPermitService;
import com.equipops.repair.RepairRepository.PausePartRecord;
import com.equipops.repair.RepairRepository.PauseRecord;
import com.equipops.repair.RepairRepository.RepairCycleRecord;
import com.equipops.repair.RepairRepository.RepairRecordRecord;
import com.equipops.shared.audit.AuditEntry;
import com.equipops.shared.audit.AuditRecorder;
import com.equipops.shared.time.TimeIntervals;
import com.equipops.shared.security.WorkOrderAccessPolicy;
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
    private static final int MAX_PAUSE_PARTS = 20;
    private static final BigDecimal MAX_LABOR_HOURS = new BigDecimal("9999.99");

    private final WorkOrderRepository workOrderRepository;
    private final CatalogRepository catalogRepository;
    private final DowntimeRepository downtimeRepository;
    private final SafetyPermitService safetyPermitService;
    private final RepairRepository repairRepository;
    private final InventoryRepository inventoryRepository;
    private final AuditRecorder auditRecorder;
    private final Clock clock;

    public WorkOrderProgressService(WorkOrderRepository workOrderRepository,
                                    CatalogRepository catalogRepository,
                                    DowntimeRepository downtimeRepository,
                                    SafetyPermitService safetyPermitService,
                                    RepairRepository repairRepository,
                                    InventoryRepository inventoryRepository,
                                    AuditRecorder auditRecorder,
                                    Clock clock) {
        this.workOrderRepository = workOrderRepository;
        this.catalogRepository = catalogRepository;
        this.downtimeRepository = downtimeRepository;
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

        WorkOrderRecord preLock = workOrderRepository.findById(workOrderId)
                .orElseThrow(() -> ApiException.notFound("工单不存在"));
        EquipmentRecord lockedEquipment = catalogRepository.lockEquipmentById(preLock.equipmentId())
                .orElseThrow(() -> ApiException.notFound("设备不存在"));
        WorkOrderActionState state = workOrderRepository.findByIdForUpdate(workOrderId)
                .orElseThrow(() -> ApiException.notFound("工单不存在"));
        requireAssignedTechnician(actor, state);
        if (!STATUS_ACCEPTED.equals(state.status()) && !STATUS_RETURNED.equals(state.status())) {
            throw new InvalidTransitionException(
                    workOrderId, state.status(), ACTION_START, EXPECTED_START_STATES,
                    "工单当前状态不允许开工");
        }
        Instant now = currentTime();
        PermitRecord permit;
        try {
            permit = safetyPermitService.requireReleased(workOrderId, expectedPermitVersion, now);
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
        EquipmentStatusRules.applyStartMaintenance(catalogRepository, downtimeRepository,
                preLock.equipmentId(), lockedEquipment.status(), workOrderId, now);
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
        Map<Long, SparePartRecord> lockedParts = lockPauseParts(request.parts());
        Instant now = currentTime();
        long issueBaselineMovementId = inventoryRepository.findLatestIssueMovementId(workOrderId);
        long pauseId = repairRepository.insertPause(
                workOrderId, fromStatus, PAUSE_REASON_WAITING_PARTS, request.note(), now, now,
                issueBaselineMovementId);
        List<PausePartResult> pauseParts = new ArrayList<>();
        for (ValidatedPausePart part : request.parts()) {
            repairRepository.insertPausePart(pauseId, part.partId(), part.quantity(), now);
            SparePartRecord sparePart = lockedParts.get(part.partId());
            pauseParts.add(new PausePartResult(
                    sparePart.id(), sparePart.partCode(), sparePart.name(),
                    sparePart.unit(), part.quantity()));
        }
        int updated = workOrderRepository.updatePaused(
                workOrderId, fromStatus, PAUSE_REASON_WAITING_PARTS, request.note(), now, now);
        if (updated != 1) {
            throw new InvalidTransitionException(
                    workOrderId, fromStatus, ACTION_PAUSE, EXPECTED_PAUSE_STATES,
                    "工单当前状态不允许暂停");
        }
        if (STATUS_IN_PROGRESS.equals(fromStatus)) {
            EquipmentStatusRules.recalculateAfterLeavingInProgress(
                    catalogRepository, downtimeRepository, preLock.equipmentId(),
                    lockedEquipment.status(), workOrderId, now);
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
        List<Map<String, Object>> auditParts = new ArrayList<>();
        for (PausePartResult part : pauseParts) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("part_id", part.partId());
            entry.put("part_code", part.partCode());
            entry.put("part_name", part.partName());
            entry.put("unit", part.unit());
            entry.put("required_quantity", part.requiredQuantity());
            auditParts.add(entry);
        }
        after.put("parts", auditParts);
        auditRecorder.record(new AuditEntry(
                actor.userId(), actor.role(),
                "work_order.paused", "work_order", workOrderId,
                before, after, TraceIdFilter.currentTraceId(), ip, now));
        return new PauseResult(workOrderId, state.orderNo(), STATUS_PAUSED, now, pauseId, pauseParts);
    }

    public ContinueResult continueRepair(long workOrderId, String rawBody, WorkOrderActor actor, String ip) {
        requireTechnicianOrSupervisor(actor);
        if (workOrderId < 1) {
            throw ApiException.badRequest("工单 ID 不合法");
        }
        ValidatedContinue continueRequest = parseContinueRepairRequest(rawBody);
        int expectedPermitVersion = continueRequest.expectedPermitVersion();
        long expectedPauseId = continueRequest.expectedPauseId();

        WorkOrderRecord preLock = workOrderRepository.findById(workOrderId)
                .orElseThrow(() -> ApiException.notFound("工单不存在"));
        EquipmentRecord lockedEquipment = catalogRepository.lockEquipmentById(preLock.equipmentId())
                .orElseThrow(() -> ApiException.notFound("设备不存在"));
        WorkOrderActionState state = workOrderRepository.findByIdForUpdate(workOrderId)
                .orElseThrow(() -> ApiException.notFound("工单不存在"));
        requireOwnershipForTechnician(actor, state);
        if (!STATUS_PAUSED.equals(state.status())) {
            throw new InvalidTransitionException(
                    workOrderId, state.status(), ACTION_CONTINUE_REPAIR, EXPECTED_CONTINUE_STATES,
                    "工单当前状态不允许恢复维修");
        }
        Instant now = currentTime();
        PermitRecord permit = safetyPermitService.requireReleased(workOrderId, expectedPermitVersion, now);
        PauseRecord openPause = repairRepository.findOpenPauseForUpdate(workOrderId)
                .orElseThrow(() -> new ApiException(
                        HttpStatus.CONFLICT, "INVALID_TRANSITION",
                        "工单缺少打开的暂停区间", Map.of(), null));
        if (openPause.id() != expectedPauseId) {
            throw new ApiException(HttpStatus.CONFLICT, "INVALID_TRANSITION",
                    "暂停已变化，请刷新后重试", Map.of(), null);
        }
        List<PausePartRecord> pauseParts = repairRepository.findPauseParts(openPause.id());
        List<Map<String, Object>> partsFulfilled = new ArrayList<>();
        if (pauseParts.isEmpty()) {
            if (inventoryRepository.findLatestIssueMovementId(workOrderId)
                    <= openPause.issueBaselineMovementId()) {
                throw new ApiException(
                        HttpStatus.CONFLICT, "CONTINUE_CONDITION_NOT_MET",
                        "自本次暂停以来尚无发料记录，不能恢复维修", Map.of(), null);
            }
        } else {
            List<StockMovementRecord> movements =
                    inventoryRepository.findMovementsByWorkOrderId(workOrderId);
            List<Map<String, Object>> missingParts = new ArrayList<>();
            for (PausePartRecord pausePart : pauseParts) {
                SparePartRecord part = inventoryRepository.findSparePartById(pausePart.partId())
                        .orElseThrow(() -> new IllegalStateException(
                                "Pause part disappeared: part_id=" + pausePart.partId()));
                BigDecimal issued = issuedAfterBaseline(
                        movements, pausePart.partId(), openPause.issueBaselineMovementId());
                Map<String, Object> fulfilled = new LinkedHashMap<>();
                fulfilled.put("part_id", part.id());
                fulfilled.put("part_code", part.partCode());
                fulfilled.put("required_quantity", pausePart.requiredQuantity());
                fulfilled.put("issued_quantity", issued);
                partsFulfilled.add(fulfilled);
                if (issued.compareTo(pausePart.requiredQuantity()) < 0) {
                    Map<String, Object> missing = new LinkedHashMap<>();
                    missing.put("part_id", part.id());
                    missing.put("part_code", part.partCode());
                    missing.put("required_quantity", pausePart.requiredQuantity());
                    missing.put("issued_quantity", issued);
                    missing.put("shortage", pausePart.requiredQuantity().subtract(issued));
                    missingParts.add(missing);
                }
            }
            if (!missingParts.isEmpty()) {
                Map<String, Object> details = new LinkedHashMap<>();
                details.put("pause_id", openPause.id());
                details.put("missing_parts", missingParts);
                throw new ApiException(
                        HttpStatus.CONFLICT, "CONTINUE_CONDITION_NOT_MET",
                        "暂停等待的备件尚未满足，不能恢复维修", details, null);
            }
        }
        long durationSeconds = TimeIntervals.durationSeconds(
                openPause.startedAt(), now,
                "work_order_pause id=" + openPause.id() + " work_order_id=" + workOrderId);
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
        EquipmentStatusRules.applyStartMaintenance(catalogRepository, downtimeRepository,
                preLock.equipmentId(), lockedEquipment.status(), workOrderId, now);
        workOrderRepository.closeCurrentStatusHistory(workOrderId, now);
        workOrderRepository.insertStatusHistory(
                workOrderId, STATUS_PAUSED, STATUS_IN_PROGRESS, actor.userId(), now);

        Map<String, Object> before = new LinkedHashMap<>();
        before.put("status", STATUS_PAUSED);
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("status", STATUS_IN_PROGRESS);
        after.put("pause_id", openPause.id());
        after.put("confirmed_by", actor.userId());
        after.put("conditions_unchanged", true);
        after.put("permit_version", permit.version());
        after.put("pause_ended_at", now);
        after.put("cycle_no", cycle.cycleNo());
        after.put("pause_seconds", cycle.pauseSeconds());
        after.put("start_repair_at", now);
        if (!pauseParts.isEmpty()) {
            after.put("parts_fulfilled", partsFulfilled);
        }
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

        WorkOrderActionState state = workOrderRepository.findByIdForUpdate(workOrderId)
                .orElseThrow(() -> ApiException.notFound("工单不存在"));
        requireAssignedTechnician(actor, state);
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
        Instant now = currentTime();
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
        parseContinueRepairRequest(rawBody);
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

    private ValidatedContinue parseContinueRepairRequest(String rawBody) {
        ContinueRepairRequest request = StrictJson.bind(rawBody, ContinueRepairRequest.class);
        int expectedPermitVersion = request.expected_permit_version();
        if (expectedPermitVersion < 0) {
            throw ApiException.badRequest("expected_permit_version 不合法");
        }
        Long expectedPauseId = request.expected_pause_id();
        if (expectedPauseId == null || expectedPauseId < 1) {
            throw ApiException.badRequest("expected_pause_id 不合法");
        }
        if (!Boolean.TRUE.equals(request.conditions_unchanged())) {
            throw ApiException.badRequest("conditions_unchanged 必须为 true");
        }
        return new ValidatedContinue(expectedPermitVersion, expectedPauseId);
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
        List<PausePartRequest> rawParts = request.parts();
        if (rawParts == null || rawParts.isEmpty()) {
            throw ApiException.badRequest("parts 至少包含一项缺料备件");
        }
        if (rawParts.size() > MAX_PAUSE_PARTS) {
            throw ApiException.badRequest("parts 最多包含 20 项缺料备件");
        }
        Set<Long> seenPartIds = new HashSet<>();
        List<ValidatedPausePart> parts = new ArrayList<>();
        for (PausePartRequest rawPart : rawParts) {
            Long partId = rawPart.part_id();
            if (partId == null || partId < 1) {
                throw ApiException.badRequest("part_id 不合法");
            }
            if (!seenPartIds.add(partId)) {
                throw ApiException.badRequest("parts 中存在重复备件");
            }
            parts.add(new ValidatedPausePart(partId, normalizePausePartQuantity(rawPart.quantity())));
        }
        return new ValidatedPause(note, List.copyOf(parts));
    }

    private Map<Long, SparePartRecord> lockPauseParts(List<ValidatedPausePart> parts) {
        List<Long> partIds = parts.stream()
                .map(ValidatedPausePart::partId)
                .sorted()
                .toList();
        Map<Long, SparePartRecord> locked = new LinkedHashMap<>();
        for (Long partId : partIds) {
            SparePartRecord part = inventoryRepository.lockSparePartById(partId)
                    .orElseThrow(() -> ApiException.badRequest("备件不存在: part_id=" + partId));
            locked.put(partId, part);
        }
        return locked;
    }

    private static BigDecimal normalizePausePartQuantity(BigDecimal value) {
        if (value == null) {
            throw ApiException.badRequest("quantity 必须为十进制字符串");
        }
        if (value.signum() <= 0) {
            throw ApiException.badRequest("quantity 必须大于 0");
        }
        if (value.compareTo(StockLimits.MAX_QUANTITY) > 0) {
            throw ApiException.badRequest("quantity 超出范围");
        }
        if (value.stripTrailingZeros().scale() > 2) {
            throw ApiException.badRequest("quantity 最多两位小数");
        }
        return value.setScale(2, RoundingMode.UNNECESSARY);
    }

    private static BigDecimal issuedAfterBaseline(List<StockMovementRecord> movements, long partId,
                                                  long baselineMovementId) {
        BigDecimal total = new BigDecimal("0.00");
        for (StockMovementRecord movement : movements) {
            if (movement.partId() == partId
                    && "issue".equals(movement.type())
                    && movement.id() > baselineMovementId) {
                total = total.add(movement.quantity());
            }
        }
        return total.setScale(2, RoundingMode.UNNECESSARY);
    }

    private static void requireTechnicianOrSupervisor(WorkOrderActor actor) {
        if (actor == null || !("technician".equals(actor.role()) || "supervisor".equals(actor.role()))) {
            throw ApiException.forbidden("无权限执行该操作");
        }
    }

    private static void requireAssignedTechnician(WorkOrderActor actor, WorkOrderActionState state) {
        if (!WorkOrderAccessPolicy.isAssignedTo(actor.userId(), state.assignedTo())) {
            throw ApiException.outOfScope("工单不存在");
        }
    }

    private static void requireOwnershipForTechnician(WorkOrderActor actor, WorkOrderActionState state) {
        if ("technician".equals(actor.role())) {
            requireAssignedTechnician(actor, state);
        }
    }

    private Instant currentTime() {
        return clock.instant().truncatedTo(ChronoUnit.MILLIS);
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
            long pauseId,
            List<PausePartResult> parts) {
    }

    public record PausePartResult(
            long partId,
            String partCode,
            String partName,
            String unit,
            BigDecimal requiredQuantity) {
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

    private record ValidatedPause(String note, List<ValidatedPausePart> parts) {
    }

    private record ValidatedPausePart(long partId, BigDecimal quantity) {
    }

    private record ValidatedContinue(int expectedPermitVersion, long expectedPauseId) {
    }
}
