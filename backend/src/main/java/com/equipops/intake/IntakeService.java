package com.equipops.intake;

import java.text.Normalizer;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import com.equipops.catalog.CatalogRepository;
import com.equipops.catalog.CatalogRepository.EquipmentRecord;
import com.equipops.catalog.CatalogRepository.FaultTypeDetailRecord;
import com.equipops.downtime.DowntimeService;
import com.equipops.downtime.DowntimeService.IntakeDowntimeAttachment;
import com.equipops.intake.IntakeRepository.NewEquipmentEvent;
import com.equipops.intake.IntakeRepository.NewSourceEvent;
import com.equipops.intake.IntakeRepository.SourceEventRecord;
import com.equipops.shared.audit.AuditEntry;
import com.equipops.shared.audit.AuditRecorder;
import com.equipops.shared.canonical.HashService;
import com.equipops.shared.web.ApiException;
import com.equipops.shared.web.TraceIdFilter;
import com.equipops.workorder.DuplicateDedupKeyException;
import com.equipops.workorder.OrderNoAllocator;
import com.equipops.workorder.WorkOrderRepository;
import com.equipops.workorder.WorkOrderRepository.NewWorkOrder;
import com.equipops.workorder.WorkOrderRepository.WorkOrderRecord;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Manual report intake transaction script: validates the event time window,
 * locks the equipment, writes equipment_event + work_order_source_event +
 * work_order (new or merged), attaches downtime and records audit.
 */
@Service
public class IntakeService {

    public static final String SOURCE_TYPE_MANUAL_REPORT = "manual_report";
    public static final String EVENT_TYPE_REPORT = "report";
    public static final String STATUS_PENDING_DISPATCH = "pending_dispatch";
    public static final String DEDUP_NONE = "none";
    public static final String DEDUP_PENDING = "pending";
    public static final String REASON_OVER_300S = "over_300s";
    public static final String REASON_CONTENT_CONFLICT = "content_conflict";

    private static final Set<String> ALLOWED_ROLES = Set.of("operator", "technician", "supervisor");
    private static final Set<String> ALLOWED_PRIORITIES = Set.of("urgent", "high", "medium", "low");
    private static final int MAX_DESCRIPTION_LENGTH = 500;
    private static final int MAX_TITLE_LENGTH = 255;
    private static final Duration EARLIEST_OFFSET = Duration.ofHours(24);
    private static final Duration LATEST_OFFSET = Duration.ofMinutes(5);
    private static final Duration DEDUP_WINDOW = Duration.ofSeconds(300);

    private final CatalogRepository catalogRepository;
    private final IntakeRepository intakeRepository;
    private final WorkOrderRepository workOrderRepository;
    private final OrderNoAllocator orderNoAllocator;
    private final DowntimeService downtimeService;
    private final AuditRecorder auditRecorder;
    private final JsonMapper jsonMapper;
    private final java.time.Clock clock;

    public IntakeService(CatalogRepository catalogRepository,
                         IntakeRepository intakeRepository,
                         WorkOrderRepository workOrderRepository,
                         OrderNoAllocator orderNoAllocator,
                         DowntimeService downtimeService,
                         AuditRecorder auditRecorder,
                         JsonMapper jsonMapper,
                         java.time.Clock clock) {
        this.catalogRepository = catalogRepository;
        this.intakeRepository = intakeRepository;
        this.workOrderRepository = workOrderRepository;
        this.orderNoAllocator = orderNoAllocator;
        this.downtimeService = downtimeService;
        this.auditRecorder = auditRecorder;
        this.jsonMapper = jsonMapper;
        this.clock = clock;
    }

    public IntakeResult handleManualReport(IntakeActor actor, String rawBody, String ip) {
        if (actor == null || !ALLOWED_ROLES.contains(actor.role())) {
            throw ApiException.forbidden("无权限执行该操作");
        }
        CreateWorkOrderRequest request = parseRequest(rawBody);
        ValidatedReport report = validateReport(request);
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        Instant rawOccurredAt = report.occurredAt() == null ? now : report.occurredAt();
        validateEventTimeWindow(now, rawOccurredAt);
        Instant occurredAt = rawOccurredAt.truncatedTo(ChronoUnit.MILLIS);

        EquipmentRecord equipment = catalogRepository.lockEquipmentById(report.equipmentId())
                .orElseThrow(() -> ApiException.notFound("设备不存在"));
        requireEquipmentScope(actor, equipment);

        List<FaultTypeDetailRecord> activeFaultTypes = catalogRepository.findActiveFaultTypeDetails();
        FaultTypeDetailRecord faultType = activeFaultTypes.stream()
                .filter(candidate -> candidate.code().equals(report.faultTypeCode()))
                .findFirst()
                .orElseThrow(() -> unknownFaultType());
        String priority = report.priority() == null ? faultType.defaultPriority() : report.priority();
        String title = report.title() == null
                ? equipment.assetCode() + " " + faultType.name()
                : report.title();
        boolean isDowntime = Boolean.TRUE.equals(report.isDowntime());
        String sourceEventId = UUID.randomUUID().toString();

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("equipment_id", equipment.id());
        payload.put("fault_type_code", faultType.code());
        payload.put("description", report.description());
        payload.put("is_downtime", isDowntime);
        payload.put("reporter_id", actor.userId());
        String payloadJson = jsonMapper.writeValueAsString(payload);
        String payloadHash = HashService.payloadHash(payloadJson);

        long equipmentEventId;
        try {
            equipmentEventId = intakeRepository.insertEquipmentEvent(new NewEquipmentEvent(
                    equipment.id(),
                    SOURCE_TYPE_MANUAL_REPORT,
                    sourceEventId,
                    EVENT_TYPE_REPORT,
                    occurredAt,
                    payloadJson,
                    payloadHash,
                    now,
                    now));
        } catch (DuplicateSourceEventException exception) {
            return resolveDuplicateSourceEvent(sourceEventId, payloadHash);
        }

        return workOrderRepository.findOpenByDedupKeyForUpdate(equipment.id(), faultType.code())
                .map(existing -> mergeInto(
                        existing, equipment, faultType, activeFaultTypes, report.description(), isDowntime,
                        occurredAt, now, equipmentEventId, sourceEventId, payloadHash, actor, ip))
                .orElseGet(() -> createNew(
                        equipment, faultType, activeFaultTypes, priority, title, report.description(), isDowntime,
                        occurredAt, now, equipmentEventId, sourceEventId, payloadHash, actor, ip));
    }

    private IntakeResult createNew(EquipmentRecord equipment,
                                   FaultTypeDetailRecord faultType,
                                   List<FaultTypeDetailRecord> activeFaultTypes,
                                   String priority,
                                   String title,
                                   String description,
                                   boolean isDowntime,
                                   Instant occurredAt,
                                   Instant now,
                                   long equipmentEventId,
                                   String sourceEventId,
                                   String payloadHash,
                                   IntakeActor actor,
                                   String ip) {
        String orderNo = orderNoAllocator.next(now);
        String dedupKey = equipment.id() + ":" + faultType.code();
        long workOrderId;
        try {
            workOrderId = workOrderRepository.insert(new NewWorkOrder(
                    orderNo,
                    equipment.id(),
                    equipment.equipmentType(),
                    equipment.criticality(),
                    SOURCE_TYPE_MANUAL_REPORT,
                    faultType.code(),
                    priority,
                    STATUS_PENDING_DISPATCH,
                    title,
                    description,
                    isDowntime,
                    actor.userId(),
                    dedupKey,
                    now,
                    now));
        } catch (DuplicateDedupKeyException exception) {
            WorkOrderRecord existing = workOrderRepository
                    .findOpenByDedupKeyForUpdate(equipment.id(), faultType.code())
                    .orElseThrow(() -> new IllegalStateException(
                            "Open work order not found after active_dedup_key conflict", exception));
            return mergeInto(existing, equipment, faultType, activeFaultTypes, description, isDowntime,
                    occurredAt, now, equipmentEventId, sourceEventId, payloadHash, actor, ip);
        }

        workOrderRepository.insertInitialStatusHistory(
                workOrderId, STATUS_PENDING_DISPATCH, actor.userId(), now);
        IntakeDowntimeAttachment downtime = downtimeService.attachOnIntake(
                equipment.id(), workOrderId, faultType.name(), occurredAt, isDowntime, now);
        intakeRepository.insertSourceEvent(new NewSourceEvent(
                workOrderId,
                equipmentEventId,
                SOURCE_TYPE_MANUAL_REPORT,
                sourceEventId,
                EVENT_TYPE_REPORT,
                occurredAt,
                payloadHash,
                DEDUP_NONE,
                null,
                now));

        Map<String, Object> after = new LinkedHashMap<>();
        after.put("order_no", orderNo);
        after.put("status", STATUS_PENDING_DISPATCH);
        after.put("equipment_id", equipment.id());
        after.put("fault_type_code", faultType.code());
        after.put("source_type", SOURCE_TYPE_MANUAL_REPORT);
        after.put("reporter_id", actor.userId());
        after.put("priority", priority);
        after.put("is_downtime", isDowntime);
        after.put("downtime_id", downtime.downtimeId());
        after.put("downtime_role", downtime.relationType());
        auditRecorder.record(new AuditEntry(
                actor.userId(), actor.role(), "work_order.created", "work_order", workOrderId,
                null, after, TraceIdFilter.currentTraceId(), ip, now));

        return new IntakeResult(
                201, workOrderId, orderNo, STATUS_PENDING_DISPATCH, sourceEventId,
                false, false, DEDUP_NONE, null);
    }

    private IntakeResult mergeInto(WorkOrderRecord target,
                                   EquipmentRecord equipment,
                                   FaultTypeDetailRecord faultType,
                                   List<FaultTypeDetailRecord> activeFaultTypes,
                                   String description,
                                   boolean isDowntime,
                                   Instant occurredAt,
                                   Instant now,
                                   long equipmentEventId,
                                   String sourceEventId,
                                   String payloadHash,
                                   IntakeActor actor,
                                   String ip) {
        String dedupReason = determineDedupReason(
                target, occurredAt, description, faultType.code(), activeFaultTypes);
        String dedupStatus = dedupReason == null ? DEDUP_NONE : DEDUP_PENDING;
        intakeRepository.insertSourceEvent(new NewSourceEvent(
                target.id(),
                equipmentEventId,
                SOURCE_TYPE_MANUAL_REPORT,
                sourceEventId,
                EVENT_TYPE_REPORT,
                occurredAt,
                payloadHash,
                dedupStatus,
                dedupReason,
                now));
        downtimeService.attachOnIntake(
                equipment.id(), target.id(), faultType.name(), occurredAt, isDowntime, now);

        Map<String, Object> before = new LinkedHashMap<>();
        before.put("work_order_id", target.id());
        before.put("status", target.status());
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("order_no", target.orderNo());
        after.put("source_event_id", sourceEventId);
        after.put("source_type", SOURCE_TYPE_MANUAL_REPORT);
        after.put("dedup_review_status", dedupStatus);
        after.put("dedup_review_reason", dedupReason);
        auditRecorder.record(new AuditEntry(
                actor.userId(), actor.role(), "work_order.merged", "work_order", target.id(),
                before, after, TraceIdFilter.currentTraceId(), ip, now));

        return new IntakeResult(
                200, target.id(), target.orderNo(), target.status(), sourceEventId,
                true, false, dedupStatus, dedupReason);
    }

    private IntakeResult resolveDuplicateSourceEvent(String sourceEventId, String payloadHash) {
        IntakeRepository.ExistingEquipmentEvent existing = intakeRepository
                .findEquipmentEvent(SOURCE_TYPE_MANUAL_REPORT, sourceEventId)
                .orElseThrow(() -> new IllegalStateException("Existing source event disappeared"));
        if (!existing.payloadHash().equals(payloadHash)) {
            throw new ApiException(
                    HttpStatus.CONFLICT,
                    "SOURCE_EVENT_CONFLICT",
                    "相同来源事件 ID 的内容不一致",
                    Map.of(),
                    null);
        }
        SourceEventRecord sourceEvent = intakeRepository
                .findSourceEvent(SOURCE_TYPE_MANUAL_REPORT, sourceEventId)
                .orElseThrow(() -> new IllegalStateException("Source event link missing for duplicate event"));
        WorkOrderRecord workOrder = workOrderRepository.findById(sourceEvent.workOrderId())
                .orElseThrow(() -> new IllegalStateException("Work order missing for duplicate source event"));
        return new IntakeResult(
                200,
                workOrder.id(),
                workOrder.orderNo(),
                workOrder.status(),
                sourceEventId,
                false,
                true,
                sourceEvent.dedupReviewStatus(),
                sourceEvent.dedupReviewReason());
    }

    private static String determineDedupReason(WorkOrderRecord target,
                                               Instant occurredAt,
                                               String description,
                                               String faultTypeCode,
                                               List<FaultTypeDetailRecord> activeFaultTypes) {
        Instant windowStart = target.createdAt();
        Instant windowEnd = windowStart.plus(DEDUP_WINDOW);
        if (occurredAt.isBefore(windowStart) || occurredAt.isAfter(windowEnd)) {
            return REASON_OVER_300S;
        }
        if (hasOtherFaultAlias(description, faultTypeCode, activeFaultTypes)) {
            return REASON_CONTENT_CONFLICT;
        }
        return null;
    }

    private static boolean hasOtherFaultAlias(String description,
                                              String selectedCode,
                                              List<FaultTypeDetailRecord> activeFaultTypes) {
        if (description == null || description.isEmpty()) {
            return false;
        }
        String normalizedDescription = normalizeForAliasMatch(description);
        for (FaultTypeDetailRecord candidate : activeFaultTypes) {
            if (candidate.code().equals(selectedCode)) {
                continue;
            }
            for (String alias : candidate.aliases()) {
                if (alias == null || alias.isBlank()) {
                    continue;
                }
                String normalizedAlias = normalizeForAliasMatch(alias).trim();
                if (!normalizedAlias.isEmpty() && normalizedDescription.contains(normalizedAlias)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String normalizeForAliasMatch(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
    }

    private CreateWorkOrderRequest parseRequest(String rawBody) {
        if (rawBody == null || rawBody.isBlank()) {
            throw ApiException.badRequest("请求参数不合法");
        }
        try {
            CreateWorkOrderRequest request = jsonMapper.readValue(rawBody, CreateWorkOrderRequest.class);
            if (request == null) {
                throw ApiException.badRequest("请求参数不合法");
            }
            return request;
        } catch (JacksonException exception) {
            throw ApiException.badRequest("请求参数不合法");
        }
    }

    private static ValidatedReport validateReport(CreateWorkOrderRequest request) {
        if (request.equipment_id() == null || request.equipment_id() < 1) {
            throw ApiException.badRequest("equipment_id 不合法");
        }
        if (request.fault_type_code() == null || request.fault_type_code().isBlank()) {
            throw ApiException.badRequest("fault_type_code 必填");
        }
        if (request.description() == null) {
            throw ApiException.badRequest("description 必填");
        }
        if (codePointLength(request.description()) > MAX_DESCRIPTION_LENGTH) {
            throw ApiException.badRequest("description 超过最大长度");
        }
        if (request.title() != null && codePointLength(request.title()) > MAX_TITLE_LENGTH) {
            throw ApiException.badRequest("title 超过最大长度");
        }
        if (request.priority() != null && !ALLOWED_PRIORITIES.contains(request.priority())) {
            throw ApiException.badRequest("priority 不合法");
        }
        Instant occurredAt = null;
        if (request.occurred_at() != null) {
            try {
                occurredAt = OffsetDateTime.parse(request.occurred_at(), DateTimeFormatter.ISO_OFFSET_DATE_TIME)
                        .toInstant();
            } catch (DateTimeParseException exception) {
                throw ApiException.badRequest("occurred_at 必须为带偏移的 ISO-8601 时间");
            }
        }
        return new ValidatedReport(
                request.equipment_id(),
                request.fault_type_code(),
                request.description(),
                request.is_downtime(),
                occurredAt,
                request.priority(),
                request.title());
    }

    private static void validateEventTimeWindow(Instant now, Instant occurredAt) {
        Instant earliest = now.minus(EARLIEST_OFFSET);
        Instant latest = now.plus(LATEST_OFFSET);
        if (occurredAt.isBefore(earliest) || occurredAt.isAfter(latest)) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "EVENT_TIME_OUT_OF_RANGE",
                    "事件时间不在允许范围内",
                    Map.of(),
                    null);
        }
    }

    private static void requireEquipmentScope(IntakeActor actor, EquipmentRecord equipment) {
        if ("operator".equals(actor.role())) {
            if (actor.workshop() == null || !actor.workshop().equals(equipment.workshop())) {
                throw ApiException.notFound("设备不存在");
            }
        }
    }

    private static ApiException unknownFaultType() {
        return new ApiException(
                HttpStatus.BAD_REQUEST,
                "FAULT_TYPE_UNKNOWN",
                "故障类型不存在或未启用",
                Map.of(),
                null);
    }

    private static int codePointLength(String value) {
        return value.codePointCount(0, value.length());
    }

    private record ValidatedReport(
            long equipmentId,
            String faultTypeCode,
            String description,
            Boolean isDowntime,
            Instant occurredAt,
            String priority,
            String title) {
    }
}
