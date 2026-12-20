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
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import com.equipops.catalog.CatalogRepository;
import com.equipops.permit.PermitGateException;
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
import com.equipops.workorder.WorkOrderRepository.WorkOrderActionState;
import com.equipops.workorder.WorkOrderRepository.WorkOrderRecord;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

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
    public static final String ACTION_START = "start";
    public static final String ACTION_REPAIR_RECORD = "repair_record";
    public static final String EXPECTED_START_STATES = "accepted/returned";
    private static final int MAX_AUDIT_TEXT_LENGTH = 500;
    private static final int MAX_TEXT_UTF8_BYTES = 65535;
    private static final BigDecimal MAX_LABOR_HOURS = new BigDecimal("9999.99");
    private static final Pattern DECIMAL_PATTERN = Pattern.compile("^-?\\d+(\\.\\d+)?$");
    private static final Set<String> START_FIELDS = Set.of("expected_permit_version");
    private static final Set<String> REPAIR_RECORD_FIELDS = Set.of(
            "cause", "measures", "test_result", "labor_hours");

    private final WorkOrderRepository workOrderRepository;
    private final CatalogRepository catalogRepository;
    private final SafetyPermitService safetyPermitService;
    private final RepairRepository repairRepository;
    private final AuditRecorder auditRecorder;
    private final JsonMapper jsonMapper;
    private final Clock clock;

    public WorkOrderProgressService(WorkOrderRepository workOrderRepository,
                                    CatalogRepository catalogRepository,
                                    SafetyPermitService safetyPermitService,
                                    RepairRepository repairRepository,
                                    AuditRecorder auditRecorder,
                                    JsonMapper jsonMapper,
                                    Clock clock) {
        this.workOrderRepository = workOrderRepository;
        this.catalogRepository = catalogRepository;
        this.safetyPermitService = safetyPermitService;
        this.repairRepository = repairRepository;
        this.auditRecorder = auditRecorder;
        this.jsonMapper = jsonMapper;
        this.clock = clock;
    }

    public StartResult start(long workOrderId, String rawBody, WorkOrderActor actor, String ip) {
        if (actor == null || !"technician".equals(actor.role())) {
            throw ApiException.forbidden("无权限执行该操作");
        }
        if (workOrderId < 1) {
            throw ApiException.badRequest("工单 ID 不合法");
        }
        int expectedPermitVersion = parseStartRequest(rawBody);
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

    private int parseStartRequest(String rawBody) {
        JsonNode root = parseObject(rawBody);
        if (root.size() != 1 || !fieldNames(root).equals(START_FIELDS)) {
            throw ApiException.badRequest("请求参数不合法");
        }
        JsonNode valueNode = root.get("expected_permit_version");
        if (valueNode == null || !valueNode.isIntegralNumber() || !valueNode.canConvertToInt()) {
            throw ApiException.badRequest("expected_permit_version 必须为整数");
        }
        int value = valueNode.intValue();
        if (value < 0) {
            throw ApiException.badRequest("expected_permit_version 不合法");
        }
        return value;
    }

    private ValidatedRepairRecord parseRepairRecordRequest(String rawBody) {
        JsonNode root = parseObject(rawBody);
        if (!fieldNames(root).equals(REPAIR_RECORD_FIELDS)) {
            throw ApiException.badRequest("请求参数不合法");
        }
        String cause = requireTextField(root.get("cause"), "cause");
        String measures = requireTextField(root.get("measures"), "measures");
        String testResult = requireTextField(root.get("test_result"), "test_result");
        JsonNode laborNode = root.get("labor_hours");
        if (laborNode == null || !laborNode.isString()) {
            throw ApiException.badRequest("labor_hours 必须为十进制字符串");
        }
        String laborText = laborNode.stringValue();
        if (!DECIMAL_PATTERN.matcher(laborText).matches()) {
            throw ApiException.badRequest("labor_hours 必须为十进制字符串");
        }
        BigDecimal laborHours;
        try {
            laborHours = normalizeLaborHours(new BigDecimal(laborText));
        } catch (NumberFormatException exception) {
            throw ApiException.badRequest("labor_hours 必须为十进制字符串");
        }
        return new ValidatedRepairRecord(cause, measures, testResult, laborHours);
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

    private static String requireTextField(JsonNode node, String fieldName) {
        if (node == null || !node.isString()) {
            throw ApiException.badRequest(fieldName + " 必须为字符串");
        }
        String value = node.stringValue();
        if (value.isBlank()) {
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

    private record ValidatedRepairRecord(
            String cause,
            String measures,
            String testResult,
            BigDecimal laborHours) {
    }
}
