package com.equipops.intake;

import java.math.BigDecimal;
import java.text.Normalizer;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import com.equipops.catalog.CatalogRepository;
import com.equipops.catalog.CatalogRepository.EquipmentRecord;
import com.equipops.catalog.CatalogRepository.FaultTypeDetailRecord;
import com.equipops.downtime.DowntimeService;
import com.equipops.downtime.DowntimeService.IntakeDowntimeAttachment;
import com.equipops.intake.IntakeRepository.AlarmEpisodeRecord;
import com.equipops.intake.IntakeRepository.ExistingEquipmentEvent;
import com.equipops.intake.IntakeRepository.NewEquipmentEvent;
import com.equipops.intake.IntakeRepository.NewSourceEvent;
import com.equipops.intake.IntakeRepository.SourceEventRecord;
import com.equipops.shared.audit.AuditEntry;
import com.equipops.shared.audit.AuditRecorder;
import com.equipops.shared.canonical.CanonicalizationException;
import com.equipops.shared.canonical.HashService;
import com.equipops.shared.security.WorkOrderAccessPolicy;
import com.equipops.shared.web.ApiException;
import com.equipops.shared.web.StrictJson;
import com.equipops.shared.web.TraceIdFilter;
import com.equipops.sla.SlaProperties;
import com.equipops.workorder.DuplicateDedupKeyException;
import com.equipops.workorder.OrderNoAllocator;
import com.equipops.workorder.WorkOrderRepository;
import com.equipops.workorder.WorkOrderRepository.NewWorkOrder;
import com.equipops.workorder.WorkOrderRepository.WorkOrderRecord;

import tools.jackson.databind.json.JsonMapper;

/**
 * Intake transaction script shared by manual reports and alarms: validates the
 * event time window, locks the equipment row, resolves fault types, writes
 * equipment_event + work_order_source_event + work_order (new or merged),
 * attaches downtime and records audit in one transaction.
 */
@Service
public class IntakeService {

    public static final String SOURCE_TYPE_MANUAL_REPORT = "manual_report";
    public static final String SOURCE_TYPE_ALARM = "alarm";
    public static final String EVENT_TYPE_REPORT = "report";
    public static final String EVENT_TYPE_ALARM = "alarm";
    public static final String EVENT_TYPE_RECOVERY = "recovery";
    public static final String STATUS_PENDING_DISPATCH = "pending_dispatch";
    public static final String DEDUP_NONE = "none";
    public static final String DEDUP_PENDING = "pending";
    public static final String REASON_OVER_300S = "over_300s";
    public static final String REASON_CONTENT_CONFLICT = "content_conflict";

    private static final Set<String> ALLOWED_ROLES = Set.of("operator", "technician", "supervisor");
    private static final Set<String> ALLOWED_PRIORITIES = Set.of("urgent", "high", "medium", "low");
    private static final int MAX_DESCRIPTION_LENGTH = 500;
    private static final int MAX_RAW_FAULT_TEXT_LENGTH = 500;
    private static final int MAX_TITLE_LENGTH = 255;
    private static final int MAX_ALARM_CODE_LENGTH = 64;
    private static final Duration EARLIEST_OFFSET = Duration.ofHours(24);
    private static final Duration LATEST_OFFSET = Duration.ofMinutes(5);
    private static final Duration DEDUP_WINDOW = Duration.ofSeconds(300);
    private static final Pattern UUID_PATTERN = Pattern.compile(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");
    private static final JsonMapper PAYLOAD_JSON_MAPPER = JsonMapper.builder().build();

    private final CatalogRepository catalogRepository;
    private final IntakeRepository intakeRepository;
    private final WorkOrderRepository workOrderRepository;
    private final OrderNoAllocator orderNoAllocator;
    private final DowntimeService downtimeService;
    private final AuditRecorder auditRecorder;
    private final JsonMapper jsonMapper;
    private final java.time.Clock clock;
    private final Duration aggregationWindow;
    private final SlaProperties slaProperties;

    public IntakeService(CatalogRepository catalogRepository,
                         IntakeRepository intakeRepository,
                         WorkOrderRepository workOrderRepository,
                         OrderNoAllocator orderNoAllocator,
                         DowntimeService downtimeService,
                         AuditRecorder auditRecorder,
                         JsonMapper jsonMapper,
                         java.time.Clock clock) {
        this(catalogRepository, intakeRepository, workOrderRepository, orderNoAllocator,
                downtimeService, auditRecorder, jsonMapper, clock, Duration.ofMinutes(5),
                new SlaProperties());
    }

    @Autowired
    public IntakeService(CatalogRepository catalogRepository,
                         IntakeRepository intakeRepository,
                         WorkOrderRepository workOrderRepository,
                         OrderNoAllocator orderNoAllocator,
                         DowntimeService downtimeService,
                         AuditRecorder auditRecorder,
                         JsonMapper jsonMapper,
                         java.time.Clock clock,
                         @Value("${equipops.alarm.aggregation-window:PT5M}") Duration aggregationWindow,
                         SlaProperties slaProperties) {
        this.catalogRepository = catalogRepository;
        this.intakeRepository = intakeRepository;
        this.workOrderRepository = workOrderRepository;
        this.orderNoAllocator = orderNoAllocator;
        this.downtimeService = downtimeService;
        this.auditRecorder = auditRecorder;
        this.jsonMapper = jsonMapper;
        this.clock = clock;
        this.aggregationWindow = aggregationWindow == null || aggregationWindow.isNegative()
                || aggregationWindow.isZero() ? Duration.ofMinutes(5) : aggregationWindow;
        this.slaProperties = slaProperties == null ? new SlaProperties() : slaProperties;
    }

    public IntakeResult handleManualReport(IntakeActor actor, String rawBody, String ip) {
        if (actor == null || !ALLOWED_ROLES.contains(actor.role())) {
            throw ApiException.forbidden("无权限执行该操作");
        }
        CreateWorkOrderRequest request = parseRaw(rawBody, CreateWorkOrderRequest.class);
        ValidatedReport report = validateReport(request);
        Instant requestReceivedAt = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        if (report.occurredAt() != null) {
            validateEventTimeWindow(requestReceivedAt, report.occurredAt());
        }

        EquipmentRecord equipment = catalogRepository.lockEquipmentById(report.equipmentId())
                .orElseThrow(() -> ApiException.notFound("设备不存在"));
        requireEquipmentScope(actor, equipment);
        Instant lockNow = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        if (report.occurredAt() != null) {
            validateEventTimeWindow(lockNow, report.occurredAt());
        }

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

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("equipment_id", equipment.id());
        payload.put("fault_type_code", faultType.code());
        payload.put("description", report.description());
        payload.put("is_downtime", isDowntime);
        payload.put("reporter_id", actor.userId());
        String payloadJson = jsonMapper.writeValueAsString(payload);
        String payloadHash = hashPayload(payloadJson);

        EventContext context = new EventContext(
                SOURCE_TYPE_MANUAL_REPORT,
                EVENT_TYPE_REPORT,
                UUID.randomUUID().toString(),
                equipment,
                faultType,
                activeFaultTypes,
                priority,
                title,
                report.description(),
                null,
                actor.userId(),
                isDowntime,
                true,
                List.of(report.description()),
                report.occurredAt(),
                null,
                null,
                payloadJson,
                payloadHash,
                actor,
                ip);
        return processEvent(context);
    }

    public void validateManualReportRequest(String rawBody) {
        validateReport(parseRaw(rawBody, CreateWorkOrderRequest.class));
    }

    public void validateSimulatedAlarmRequest(long equipmentId, String rawBody) {
        if (equipmentId < 1) {
            throw ApiException.badRequest("设备 ID 不合法");
        }
        validateSimulatedAlarmRequest(rawBody);
    }

    public void validateSimulatedAlarmRequest(String rawBody) {
        SimulatedAlarmRequest request = parseRaw(rawBody, SimulatedAlarmRequest.class);
        validateAlarm(
                request.occurred_at(),
                request.alarm_code(),
                request.fault_type_code(),
                request.raw_fault_text(),
                request.temperature_c(),
                request.vibration_mm_s(),
                request.current_a(),
                request.is_downtime(),
                request.priority(),
                request.title());
    }

    public IntakeResult handleIntegrationAlarm(String rawBody, String ip) {
        AlarmEventRequest request = parseRaw(rawBody, AlarmEventRequest.class);
        if (request.equipment_code() == null || request.equipment_code().isBlank()) {
            throw ApiException.badRequest("equipment_code 必填");
        }
        String sourceEventId = normalizeUuid(request.source_event_id());
        ValidatedAlarm alarm = validateAlarm(
                request.occurred_at(),
                request.alarm_code(),
                request.fault_type_code(),
                request.raw_fault_text(),
                request.temperature_c(),
                request.vibration_mm_s(),
                request.current_a(),
                request.is_downtime(),
                request.priority(),
                request.title());
        Instant requestReceivedAt = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        validateEventTimeWindow(requestReceivedAt, alarm.occurredAt());

        EquipmentRecord equipment = catalogRepository.lockEquipmentByAssetCode(request.equipment_code())
                .orElseThrow(() -> ApiException.notFound("设备不存在"));
        Instant lockNow = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        validateEventTimeWindow(lockNow, alarm.occurredAt());
        String payloadJson = buildAlarmPayloadJson(equipment.assetCode(), alarm);
        String payloadHash = hashPayload(payloadJson);

        Optional<ExistingEquipmentEvent> existing = intakeRepository.findEquipmentEvent(
                SOURCE_TYPE_ALARM, sourceEventId);
        if (existing.isPresent()) {
            return resolveDuplicateSourceEvent(SOURCE_TYPE_ALARM, existing.get(), payloadHash, sourceEventId);
        }

        List<FaultTypeDetailRecord> activeFaultTypes = catalogRepository.findActiveFaultTypeDetails();
        FaultTypeDetailRecord faultType = resolveAlarmFaultType(alarm, activeFaultTypes);
        String priority = alarm.priority() == null ? faultType.defaultPriority() : alarm.priority();
        String title = alarm.title() == null
                ? equipment.assetCode() + " " + faultType.name() + "告警"
                : alarm.title();
        EventContext context = new EventContext(
                SOURCE_TYPE_ALARM,
                EVENT_TYPE_ALARM,
                sourceEventId,
                equipment,
                faultType,
                activeFaultTypes,
                priority,
                title,
                null,
                alarm.alarmCode(),
                null,
                alarm.isDowntime(),
                alarm.faultTypeCode() != null,
                conflictTexts(alarm.rawFaultText(), alarm.alarmCode()),
                alarm.occurredAt(),
                null,
                null,
                payloadJson,
                payloadHash,
                null,
                ip);
        return processEvent(context);
    }

    public IntakeResult handleSimulatedAlarm(long equipmentId, IntakeActor actor, String rawBody, String ip) {
        if (actor == null || !"supervisor".equals(actor.role())) {
            throw ApiException.forbidden("无权限执行该操作");
        }
        if (equipmentId < 1) {
            throw ApiException.badRequest("设备 ID 不合法");
        }
        SimulatedAlarmRequest request = parseRaw(rawBody, SimulatedAlarmRequest.class);
        ValidatedAlarm alarm = validateAlarm(
                request.occurred_at(),
                request.alarm_code(),
                request.fault_type_code(),
                request.raw_fault_text(),
                request.temperature_c(),
                request.vibration_mm_s(),
                request.current_a(),
                request.is_downtime(),
                request.priority(),
                request.title());
        Instant requestReceivedAt = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        validateEventTimeWindow(requestReceivedAt, alarm.occurredAt());

        EquipmentRecord equipment = catalogRepository.lockEquipmentById(equipmentId)
                .orElseThrow(() -> ApiException.notFound("设备不存在"));
        Instant lockNow = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        validateEventTimeWindow(lockNow, alarm.occurredAt());
        String payloadJson = buildAlarmPayloadJson(equipment.assetCode(), alarm);
        String payloadHash = hashPayload(payloadJson);
        String sourceEventId = UUID.randomUUID().toString();

        List<FaultTypeDetailRecord> activeFaultTypes = catalogRepository.findActiveFaultTypeDetails();
        FaultTypeDetailRecord faultType = resolveAlarmFaultType(alarm, activeFaultTypes);
        String priority = alarm.priority() == null ? faultType.defaultPriority() : alarm.priority();
        String title = alarm.title() == null
                ? equipment.assetCode() + " " + faultType.name() + "告警"
                : alarm.title();
        EventContext context = new EventContext(
                SOURCE_TYPE_ALARM,
                EVENT_TYPE_ALARM,
                sourceEventId,
                equipment,
                faultType,
                activeFaultTypes,
                priority,
                title,
                null,
                alarm.alarmCode(),
                null,
                alarm.isDowntime(),
                alarm.faultTypeCode() != null,
                conflictTexts(alarm.rawFaultText(), alarm.alarmCode()),
                alarm.occurredAt(),
                null,
                null,
                payloadJson,
                payloadHash,
                actor,
                ip);
        return processEvent(context);
    }

    private IntakeResult processEvent(EventContext context) {
        if (EVENT_TYPE_ALARM.equals(context.eventType())) {
            return processAlarmEvent(context);
        }
        Optional<ExistingEquipmentEvent> existing = intakeRepository.findEquipmentEvent(
                context.sourceType(), context.sourceEventId());
        if (existing.isPresent()) {
            return resolveDuplicateSourceEvent(
                    context.sourceType(), existing.get(), context.payloadHash(), context.sourceEventId());
        }

        // Lock order stays equipment -> work_order: the open work order row lock
        // (when present) is the last relevant lock before the final operation time
        // is taken and the event window is rechecked.
        Optional<WorkOrderRecord> open = workOrderRepository.findOpenByDedupKeyForUpdate(
                context.equipment().id(), context.faultType().code());
        EventContext finalized = finalizeAfterLocks(context);

        long equipmentEventId;
        try {
            equipmentEventId = intakeRepository.insertEquipmentEvent(new NewEquipmentEvent(
                    finalized.equipment().id(),
                    finalized.sourceType(),
                    finalized.sourceEventId(),
                    finalized.eventType(),
                    finalized.occurredAt(),
                    finalized.payloadJson(),
                    finalized.payloadHash(),
                    finalized.now(),
                    finalized.now()));
        } catch (DuplicateSourceEventException exception) {
            ExistingEquipmentEvent raced = intakeRepository
                    .findEquipmentEvent(finalized.sourceType(), finalized.sourceEventId())
                    .orElseThrow(() -> new IllegalStateException("Existing source event disappeared", exception));
            return resolveDuplicateSourceEvent(
                    finalized.sourceType(), raced, finalized.payloadHash(), finalized.sourceEventId());
        }

        if (open.isPresent()) {
            return mergeInto(finalized, open.get(), equipmentEventId);
        }
        return createNew(finalized, equipmentEventId);
    }

    private IntakeResult processAlarmEvent(EventContext context) {
        Optional<ExistingEquipmentEvent> existing = intakeRepository.findEquipmentEvent(
                EVENT_TYPE_ALARM, context.sourceEventId());
        if (existing.isPresent()) {
            return resolveDuplicateSourceEvent(
                    EVENT_TYPE_ALARM, existing.get(), context.payloadHash(), context.sourceEventId());
        }
        Optional<AlarmEpisodeRecord> activeEpisode = intakeRepository.lockActiveAlarmEpisode(
                context.equipment().id(), context.faultType().code());
        Optional<WorkOrderRecord> open = workOrderRepository.findOpenByDedupKeyForUpdate(
                context.equipment().id(), context.faultType().code());
        EventContext finalized = finalizeAfterLocks(context);
        if (activeEpisode.isPresent()) {
            return processActiveEpisode(finalized, activeEpisode.get(), open);
        }
        return processEpisodeStart(finalized, open);
    }

    private IntakeResult processEpisodeStart(EventContext context, Optional<WorkOrderRecord> open) {
        EventInsertOutcome inserted = insertAlarmEquipmentEvent(context, null, null, false);
        if (inserted.duplicateResult() != null) {
            return inserted.duplicateResult();
        }
        long equipmentEventId = inserted.eventId();
        IntakeResult base = open.isPresent()
                ? mergeInto(context, open.get(), equipmentEventId)
                : createNew(context, equipmentEventId);
        long episodeId;
        try {
            episodeId = intakeRepository.insertAlarmEpisode(
                    context.equipment().id(), context.faultType().code(), base.workOrderId(),
                    context.now(), context.now(), context.now(), 1, 1, context.now(), context.now());
        } catch (DuplicateAlarmEpisodeException exception) {
            AlarmEpisodeRecord raced = intakeRepository
                    .lockActiveAlarmEpisode(context.equipment().id(), context.faultType().code())
                    .orElseThrow(() -> new IllegalStateException(
                            "Active alarm episode not found after active_key conflict", exception));
            intakeRepository.updateEquipmentEventEpisode(equipmentEventId, raced.id(), base.workOrderId(), false);
            return withEpisode(base, raced.id(), false);
        }
        intakeRepository.updateEquipmentEventEpisode(equipmentEventId, episodeId, base.workOrderId(), false);

        Map<String, Object> after = new LinkedHashMap<>();
        after.put("episode_id", episodeId);
        after.put("equipment_id", context.equipment().id());
        after.put("fault_type_code", context.faultType().code());
        after.put("work_order_id", base.workOrderId());
        after.put("order_no", base.orderNo());
        after.put("started_at", context.now());
        after.put("source_event_id", context.sourceEventId());
        auditRecorder.record(new AuditEntry(
                actorId(context.actor()), actorRole(context.actor()),
                "alarm.episode_started", "alarm_episode", episodeId,
                null, after, TraceIdFilter.currentTraceId(), context.ip(), context.now()));
        return withEpisode(base, episodeId, false);
    }

    private IntakeResult processActiveEpisode(EventContext context, AlarmEpisodeRecord episode,
                                              Optional<WorkOrderRecord> open) {
        if (open.isEmpty()) {
            return createNewOrderInActiveEpisode(context, episode);
        }
        WorkOrderRecord target = open.get();
        if (target.id() != episode.workOrderId()) {
            return relinkActiveEpisodeToOpenOrder(context, episode, target);
        }
        return repeatInActiveEpisode(context, episode, target);
    }

    private IntakeResult repeatInActiveEpisode(EventContext context, AlarmEpisodeRecord episode,
                                               WorkOrderRecord target) {
        boolean conflict = hasContentConflict(context);
        boolean windowElapsed = !context.now().isBefore(
                episode.windowStartedAt().plus(aggregationWindow));
        int newOccurrence = episode.occurrenceCount() + 1;
        Instant newWindowStart = windowElapsed ? context.now() : episode.windowStartedAt();
        int newWindowCount = windowElapsed ? 1 : episode.windowCount() + 1;

        EventInsertOutcome inserted = insertAlarmEquipmentEvent(
                context, episode.id(), target.id(), !conflict);
        if (inserted.duplicateResult() != null) {
            return inserted.duplicateResult();
        }
        long equipmentEventId = inserted.eventId();
        String dedupStatus = DEDUP_NONE;
        String dedupReason = null;
        if (conflict) {
            dedupStatus = DEDUP_PENDING;
            dedupReason = REASON_CONTENT_CONFLICT;
            intakeRepository.insertSourceEvent(new NewSourceEvent(
                    target.id(), equipmentEventId, context.sourceType(), context.sourceEventId(),
                    context.eventType(), context.occurredAt(), context.payloadHash(),
                    dedupStatus, dedupReason, context.now()));
            recordMergedAudit(context, target, dedupStatus, dedupReason);
        } else if (windowElapsed) {
            intakeRepository.insertSourceEvent(new NewSourceEvent(
                    target.id(), equipmentEventId, context.sourceType(), context.sourceEventId(),
                    context.eventType(), context.occurredAt(), context.payloadHash(),
                    DEDUP_NONE, null, context.now()));
            recordWindowAggregatedAudit(context, episode, target, newOccurrence, newWindowStart, newWindowCount);
        }
        downtimeService.attachOnIntake(
                context.equipment().id(), target.id(), context.sourceType(),
                context.faultType().name(), context.occurredAt(), context.isDowntime(), context.now());
        int updated = intakeRepository.updateAlarmEpisodeProgress(
                episode.id(), target.id(), context.now(), newWindowStart, newWindowCount,
                newOccurrence, context.now());
        if (updated != 1) {
            throw new IllegalStateException("Active alarm episode was not updated: id=" + episode.id());
        }
        return new IntakeResult(
                200, target.id(), target.orderNo(), target.status(), context.sourceEventId(),
                true, false, dedupStatus, dedupReason, episode.id(), !conflict);
    }

    private IntakeResult relinkActiveEpisodeToOpenOrder(EventContext context, AlarmEpisodeRecord episode,
                                                        WorkOrderRecord target) {
        EventInsertOutcome inserted = insertAlarmEquipmentEvent(context, episode.id(), target.id(), false);
        if (inserted.duplicateResult() != null) {
            return inserted.duplicateResult();
        }
        long equipmentEventId = inserted.eventId();
        intakeRepository.insertSourceEvent(new NewSourceEvent(
                target.id(), equipmentEventId, context.sourceType(), context.sourceEventId(),
                context.eventType(), context.occurredAt(), context.payloadHash(),
                DEDUP_NONE, null, context.now()));
        recordMergedAudit(context, target, DEDUP_NONE, null);
        downtimeService.attachOnIntake(
                context.equipment().id(), target.id(), context.sourceType(),
                context.faultType().name(), context.occurredAt(), context.isDowntime(), context.now());
        boolean windowElapsed = !context.now().isBefore(
                episode.windowStartedAt().plus(aggregationWindow));
        int newOccurrence = episode.occurrenceCount() + 1;
        Instant newWindowStart = windowElapsed ? context.now() : episode.windowStartedAt();
        int newWindowCount = windowElapsed ? 1 : episode.windowCount() + 1;
        if (windowElapsed) {
            recordWindowAggregatedAudit(context, episode, target, newOccurrence, newWindowStart, newWindowCount);
        }
        int updated = intakeRepository.updateAlarmEpisodeProgress(
                episode.id(), target.id(), context.now(), newWindowStart, newWindowCount,
                newOccurrence, context.now());
        if (updated != 1) {
            throw new IllegalStateException("Active alarm episode was not updated: id=" + episode.id());
        }
        return new IntakeResult(
                200, target.id(), target.orderNo(), target.status(), context.sourceEventId(),
                true, false, DEDUP_NONE, null, episode.id(), false);
    }

    private IntakeResult createNewOrderInActiveEpisode(EventContext context, AlarmEpisodeRecord episode) {
        EventInsertOutcome inserted = insertAlarmEquipmentEvent(context, episode.id(), null, false);
        if (inserted.duplicateResult() != null) {
            return inserted.duplicateResult();
        }
        long equipmentEventId = inserted.eventId();
        IntakeResult base = createNew(context, equipmentEventId);
        intakeRepository.updateEquipmentEventEpisode(equipmentEventId, episode.id(), base.workOrderId(), false);
        int updated = intakeRepository.updateAlarmEpisodeProgress(
                episode.id(), base.workOrderId(), context.now(), context.now(), 1,
                episode.occurrenceCount() + 1, context.now());
        if (updated != 1) {
            throw new IllegalStateException("Active alarm episode was not updated: id=" + episode.id());
        }
        return withEpisode(base, episode.id(), false);
    }

    private EventInsertOutcome insertAlarmEquipmentEvent(EventContext context, Long episodeId,
                                                         Long resultWorkOrderId, boolean aggregated) {
        try {
            long eventId = intakeRepository.insertEquipmentEvent(new NewEquipmentEvent(
                    context.equipment().id(),
                    context.sourceType(),
                    context.sourceEventId(),
                    context.eventType(),
                    context.occurredAt(),
                    context.payloadJson(),
                    context.payloadHash(),
                    context.now(),
                    context.now(),
                    episodeId,
                    resultWorkOrderId,
                    aggregated));
            return new EventInsertOutcome(eventId, null);
        } catch (DuplicateSourceEventException exception) {
            ExistingEquipmentEvent raced = intakeRepository
                    .findEquipmentEvent(context.sourceType(), context.sourceEventId())
                    .orElseThrow(() -> new IllegalStateException("Existing source event disappeared", exception));
            IntakeResult duplicate = resolveDuplicateSourceEvent(
                    context.sourceType(), raced, context.payloadHash(), context.sourceEventId());
            return new EventInsertOutcome(-1L, duplicate);
        }
    }

    private static boolean hasContentConflict(EventContext context) {
        return context.explicitFaultTypeCode()
                && hasOtherFaultAlias(context.conflictTexts(), context.faultType().code(),
                context.activeFaultTypes());
    }

    private void recordMergedAudit(EventContext context, WorkOrderRecord target,
                                   String dedupStatus, String dedupReason) {
        Map<String, Object> before = new LinkedHashMap<>();
        before.put("work_order_id", target.id());
        before.put("status", target.status());
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("order_no", target.orderNo());
        after.put("source_event_id", context.sourceEventId());
        after.put("source_type", context.sourceType());
        after.put("dedup_review_status", dedupStatus);
        after.put("dedup_review_reason", dedupReason);
        auditRecorder.record(new AuditEntry(
                actorId(context.actor()), actorRole(context.actor()),
                "work_order.merged", "work_order", target.id(),
                before, after, TraceIdFilter.currentTraceId(), context.ip(), context.now()));
    }

    private void recordWindowAggregatedAudit(EventContext context, AlarmEpisodeRecord episode,
                                             WorkOrderRecord target, int newOccurrence,
                                             Instant newWindowStart, int newWindowCount) {
        Map<String, Object> before = new LinkedHashMap<>();
        before.put("episode_id", episode.id());
        before.put("window_started_at", episode.windowStartedAt());
        before.put("window_count", episode.windowCount());
        before.put("occurrence_count", episode.occurrenceCount());
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("episode_id", episode.id());
        after.put("equipment_id", context.equipment().id());
        after.put("fault_type_code", context.faultType().code());
        after.put("work_order_id", target.id());
        after.put("window_started_at", episode.windowStartedAt());
        after.put("window_count", episode.windowCount());
        after.put("occurrence_count", newOccurrence);
        after.put("source_event_id", context.sourceEventId());
        after.put("new_window_started_at", newWindowStart);
        after.put("new_window_count", newWindowCount);
        auditRecorder.record(new AuditEntry(
                actorId(context.actor()), actorRole(context.actor()),
                "alarm.window_aggregated", "alarm_episode", episode.id(),
                before, after, TraceIdFilter.currentTraceId(), context.ip(), context.now()));
    }

    private static IntakeResult withEpisode(IntakeResult base, long episodeId, boolean aggregated) {
        return new IntakeResult(
                base.status(), base.workOrderId(), base.orderNo(), base.workOrderStatus(),
                base.sourceEventId(), base.merged(), base.duplicate(),
                base.dedupReviewStatus(), base.dedupReviewReason(), episodeId, aggregated);
    }

    private record EventInsertOutcome(long eventId, IntakeResult duplicateResult) {
    }

    private EventContext finalizeAfterLocks(EventContext context) {
        Instant finalNow = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        Instant effectiveOccurredAt = context.rawOccurredAt() == null
                ? finalNow
                : context.rawOccurredAt().truncatedTo(ChronoUnit.MILLIS);
        validateEventTimeWindow(finalNow, effectiveOccurredAt);
        return context.withFinalTime(effectiveOccurredAt, finalNow);
    }

    private IntakeResult createNew(EventContext context, long equipmentEventId) {
        String orderNo = orderNoAllocator.next(context.now());
        String dedupKey = context.equipment().id() + ":" + context.faultType().code();
        String slaClass = context.equipment().criticality();
        Instant createdAt = context.now();
        Instant dueResponseAt = createdAt.plus(slaProperties.responseDuration(slaClass));
        Instant dueResolveAt = createdAt.plus(slaProperties.resolveDuration(slaClass));
        long workOrderId;
        try {
            workOrderId = workOrderRepository.insert(new NewWorkOrder(
                    orderNo,
                    context.equipment().id(),
                    context.equipment().equipmentType(),
                    slaClass,
                    context.sourceType(),
                    context.faultType().code(),
                    context.sourceFaultCode(),
                    context.priority(),
                    STATUS_PENDING_DISPATCH,
                    context.title(),
                    context.description(),
                    context.isDowntime(),
                    context.reporterId(),
                    dedupKey,
                    dueResponseAt,
                    dueResolveAt,
                    createdAt,
                    createdAt));
        } catch (DuplicateDedupKeyException exception) {
            WorkOrderRecord existing = workOrderRepository
                    .findOpenByDedupKeyForUpdate(context.equipment().id(), context.faultType().code())
                    .orElseThrow(() -> new IllegalStateException(
                            "Open work order not found after active_dedup_key conflict", exception));
            EventContext rechecked = finalizeAfterLocks(context);
            // The equipment_event row was written before this final work_order
            // lock and time check; align all of its timestamps with the single
            // final post-lock operation time used by the merge rows below.
            intakeRepository.updateEquipmentEventTimes(
                    equipmentEventId, rechecked.occurredAt(), rechecked.now(), rechecked.now());
            return mergeInto(rechecked, existing, equipmentEventId);
        }

        workOrderRepository.insertInitialStatusHistory(
                workOrderId, STATUS_PENDING_DISPATCH, context.reporterId(), context.now());
        IntakeDowntimeAttachment downtime = downtimeService.attachOnIntake(
                context.equipment().id(), workOrderId, context.sourceType(),
                context.faultType().name(), context.occurredAt(), context.isDowntime(), context.now());
        intakeRepository.insertSourceEvent(new NewSourceEvent(
                workOrderId,
                equipmentEventId,
                context.sourceType(),
                context.sourceEventId(),
                context.eventType(),
                context.occurredAt(),
                context.payloadHash(),
                DEDUP_NONE,
                null,
                context.now()));

        Map<String, Object> after = new LinkedHashMap<>();
        after.put("order_no", orderNo);
        after.put("status", STATUS_PENDING_DISPATCH);
        after.put("equipment_id", context.equipment().id());
        after.put("fault_type_code", context.faultType().code());
        after.put("source_type", context.sourceType());
        after.put("reporter_id", context.reporterId());
        after.put("priority", context.priority());
        after.put("is_downtime", context.isDowntime());
        after.put("downtime_id", downtime.downtimeId());
        after.put("downtime_role", downtime.relationType());
        auditRecorder.record(new AuditEntry(
                actorId(context.actor()), actorRole(context.actor()),
                "work_order.created", "work_order", workOrderId,
                null, after, TraceIdFilter.currentTraceId(), context.ip(), context.now()));

        return new IntakeResult(
                201, workOrderId, orderNo, STATUS_PENDING_DISPATCH, context.sourceEventId(),
                false, false, DEDUP_NONE, null, null, false);
    }

    private IntakeResult mergeInto(EventContext context, WorkOrderRecord target, long equipmentEventId) {
        String dedupReason = determineDedupReason(
                target,
                context.occurredAt(),
                context.faultType().code(),
                context.explicitFaultTypeCode(),
                context.conflictTexts(),
                context.activeFaultTypes());
        String dedupStatus = dedupReason == null ? DEDUP_NONE : DEDUP_PENDING;
        intakeRepository.insertSourceEvent(new NewSourceEvent(
                target.id(),
                equipmentEventId,
                context.sourceType(),
                context.sourceEventId(),
                context.eventType(),
                context.occurredAt(),
                context.payloadHash(),
                dedupStatus,
                dedupReason,
                context.now()));
        downtimeService.attachOnIntake(
                context.equipment().id(), target.id(), context.sourceType(),
                context.faultType().name(), context.occurredAt(), context.isDowntime(), context.now());

        Map<String, Object> before = new LinkedHashMap<>();
        before.put("work_order_id", target.id());
        before.put("status", target.status());
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("order_no", target.orderNo());
        after.put("source_event_id", context.sourceEventId());
        after.put("source_type", context.sourceType());
        after.put("dedup_review_status", dedupStatus);
        after.put("dedup_review_reason", dedupReason);
        auditRecorder.record(new AuditEntry(
                actorId(context.actor()), actorRole(context.actor()),
                "work_order.merged", "work_order", target.id(),
                before, after, TraceIdFilter.currentTraceId(), context.ip(), context.now()));

        return new IntakeResult(
                200, target.id(), target.orderNo(), target.status(), context.sourceEventId(),
                true, false, dedupStatus, dedupReason, null, false);
    }

    private IntakeResult resolveDuplicateSourceEvent(String sourceType,
                                                     ExistingEquipmentEvent existing,
                                                     String payloadHash,
                                                     String sourceEventId) {
        if (!existing.payloadHash().equals(payloadHash)) {
            throw new ApiException(
                    HttpStatus.CONFLICT,
                    "SOURCE_EVENT_CONFLICT",
                    "相同来源事件 ID 的内容不一致",
                    Map.of(),
                    null);
        }
        SourceEventRecord sourceEvent = intakeRepository
                .findSourceEvent(sourceType, sourceEventId)
                .orElse(null);
        Long resultWorkOrderId = existing.resultWorkOrderId() != null
                ? existing.resultWorkOrderId()
                : sourceEvent == null ? null : sourceEvent.workOrderId();
        if (resultWorkOrderId == null) {
            throw new IllegalStateException("Source event link missing for duplicate event");
        }
        WorkOrderRecord workOrder = workOrderRepository.findById(resultWorkOrderId)
                .orElseThrow(() -> new IllegalStateException("Work order missing for duplicate source event"));
        return new IntakeResult(
                200,
                workOrder.id(),
                workOrder.orderNo(),
                workOrder.status(),
                sourceEventId,
                false,
                true,
                sourceEvent == null ? DEDUP_NONE : sourceEvent.dedupReviewStatus(),
                sourceEvent == null ? null : sourceEvent.dedupReviewReason(),
                existing.alarmEpisodeId(),
                existing.aggregated());
    }

    private FaultTypeDetailRecord resolveAlarmFaultType(ValidatedAlarm alarm,
                                                        List<FaultTypeDetailRecord> activeFaultTypes) {
        if (alarm.faultTypeCode() != null) {
            return activeFaultTypes.stream()
                    .filter(candidate -> candidate.code().equals(alarm.faultTypeCode()))
                    .findFirst()
                    .orElseThrow(() -> unknownFaultType());
        }
        if (alarm.alarmCode() != null && !alarm.alarmCode().isBlank()) {
            String normalizedCode = normalizeForAliasMatch(alarm.alarmCode()).trim();
            List<FaultTypeDetailRecord> matches = activeFaultTypes.stream()
                    .filter(candidate -> candidate.aliases().stream()
                            .anyMatch(alias -> normalizeForAliasMatch(alias).trim().equals(normalizedCode)))
                    .toList();
            if (matches.size() == 1) {
                return matches.getFirst();
            }
            if (matches.size() > 1) {
                throw ambiguousFaultType(matches);
            }
        }
        if (alarm.rawFaultText() != null && !alarm.rawFaultText().isBlank()) {
            String normalizedText = normalizeForAliasMatch(alarm.rawFaultText());
            List<FaultTypeDetailRecord> matches = activeFaultTypes.stream()
                    .filter(candidate -> candidate.aliases().stream().anyMatch(alias -> {
                        String normalizedAlias = normalizeForAliasMatch(alias).trim();
                        return !normalizedAlias.isEmpty() && normalizedText.contains(normalizedAlias);
                    }))
                    .toList();
            if (matches.size() == 1) {
                return matches.getFirst();
            }
            if (matches.size() > 1) {
                throw ambiguousFaultType(matches);
            }
        }
        throw unknownFaultType();
    }

    private static String determineDedupReason(WorkOrderRecord target,
                                               Instant occurredAt,
                                               String faultTypeCode,
                                               boolean explicitFaultTypeCode,
                                               List<String> conflictTexts,
                                               List<FaultTypeDetailRecord> activeFaultTypes) {
        Instant windowStart = target.createdAt();
        Instant windowEnd = windowStart.plus(DEDUP_WINDOW);
        if (occurredAt.isBefore(windowStart) || occurredAt.isAfter(windowEnd)) {
            return REASON_OVER_300S;
        }
        if (explicitFaultTypeCode && hasOtherFaultAlias(conflictTexts, faultTypeCode, activeFaultTypes)) {
            return REASON_CONTENT_CONFLICT;
        }
        return null;
    }

    private static boolean hasOtherFaultAlias(List<String> texts,
                                              String selectedCode,
                                              List<FaultTypeDetailRecord> activeFaultTypes) {
        for (String text : texts) {
            if (text == null || text.isEmpty()) {
                continue;
            }
            String normalizedText = normalizeForAliasMatch(text);
            for (FaultTypeDetailRecord candidate : activeFaultTypes) {
                if (candidate.code().equals(selectedCode)) {
                    continue;
                }
                for (String alias : candidate.aliases()) {
                    if (alias == null || alias.isBlank()) {
                        continue;
                    }
                    String normalizedAlias = normalizeForAliasMatch(alias).trim();
                    if (!normalizedAlias.isEmpty() && normalizedText.contains(normalizedAlias)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private String buildAlarmPayloadJson(String equipmentCode, ValidatedAlarm alarm) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("equipment_code", equipmentCode);
        payload.put("occurred_at", alarm.occurredAtLiteral());
        if (alarm.alarmCode() != null) {
            payload.put("alarm_code", alarm.alarmCode());
        }
        if (alarm.faultTypeCode() != null) {
            payload.put("fault_type_code", alarm.faultTypeCode());
        }
        if (alarm.rawFaultText() != null) {
            payload.put("raw_fault_text", alarm.rawFaultText());
        }
        if (alarm.temperatureC() != null) {
            payload.put("temperature_c", alarm.temperatureC());
        }
        if (alarm.vibrationMmS() != null) {
            payload.put("vibration_mm_s", alarm.vibrationMmS());
        }
        if (alarm.currentA() != null) {
            payload.put("current_a", alarm.currentA());
        }
        payload.put("is_downtime", alarm.isDowntime());
        if (alarm.priority() != null) {
            payload.put("priority", alarm.priority());
        }
        if (alarm.title() != null) {
            payload.put("title", alarm.title());
        }
        return PAYLOAD_JSON_MAPPER.writeValueAsString(payload);
    }

    private static String hashPayload(String payloadJson) {
        try {
            return HashService.payloadHash(payloadJson);
        } catch (CanonicalizationException exception) {
            throw ApiException.badRequest("请求参数不合法");
        }
    }

    private <T> T parseRaw(String rawBody, Class<T> type) {
        return StrictJson.bind(rawBody, type);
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
            occurredAt = parseOccurredAt(request.occurred_at());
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

    private static ValidatedAlarm validateAlarm(String occurredAtRaw,
                                                String alarmCode,
                                                String faultTypeCode,
                                                String rawFaultText,
                                                BigDecimal temperatureC,
                                                BigDecimal vibrationMmS,
                                                BigDecimal currentA,
                                                Boolean isDowntime,
                                                String priority,
                                                String title) {
        if (occurredAtRaw == null || occurredAtRaw.isBlank()) {
            throw ApiException.badRequest("occurred_at 必填");
        }
        Instant occurredAt = parseOccurredAt(occurredAtRaw);
        if (alarmCode != null && codePointLength(alarmCode) > MAX_ALARM_CODE_LENGTH) {
            throw ApiException.badRequest("alarm_code 超过最大长度");
        }
        if (rawFaultText != null && codePointLength(rawFaultText) > MAX_RAW_FAULT_TEXT_LENGTH) {
            throw ApiException.badRequest("raw_fault_text 超过最大长度");
        }
        if (title != null && codePointLength(title) > MAX_TITLE_LENGTH) {
            throw ApiException.badRequest("title 超过最大长度");
        }
        if (priority != null && !ALLOWED_PRIORITIES.contains(priority)) {
            throw ApiException.badRequest("priority 不合法");
        }
        String explicitCode = faultTypeCode == null || faultTypeCode.isBlank() ? null : faultTypeCode;
        return new ValidatedAlarm(
                occurredAtRaw,
                occurredAt,
                alarmCode,
                explicitCode,
                rawFaultText,
                temperatureC,
                vibrationMmS,
                currentA,
                Boolean.TRUE.equals(isDowntime),
                priority,
                title);
    }

    private static Instant parseOccurredAt(String value) {
        try {
            return OffsetDateTime.parse(value, DateTimeFormatter.ISO_OFFSET_DATE_TIME).toInstant();
        } catch (DateTimeParseException exception) {
            throw ApiException.badRequest("occurred_at 必须为带偏移的 ISO-8601 时间");
        }
    }

    private static String normalizeUuid(String raw) {
        if (raw == null || raw.isBlank()) {
            throw ApiException.badRequest("source_event_id 必填");
        }
        if (!UUID_PATTERN.matcher(raw).matches()) {
            throw ApiException.badRequest("source_event_id 必须为 UUID");
        }
        try {
            UUID parsed = UUID.fromString(raw);
            return parsed.toString();
        } catch (IllegalArgumentException exception) {
            throw ApiException.badRequest("source_event_id 必须为 UUID");
        }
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
        if ("operator".equals(actor.role())
                && !WorkOrderAccessPolicy.sameWorkshop(actor.workshop(), equipment.workshop())) {
            throw ApiException.outOfScope("设备不存在");
        }
    }

    private static List<String> conflictTexts(String... texts) {
        List<String> result = new ArrayList<>();
        for (String text : texts) {
            if (text != null && !text.isEmpty()) {
                result.add(text);
            }
        }
        return List.copyOf(result);
    }

    private static String normalizeForAliasMatch(String text) {
        return Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
    }

    private static Long actorId(IntakeActor actor) {
        return actor == null ? null : actor.userId();
    }

    private static String actorRole(IntakeActor actor) {
        return actor == null ? null : actor.role();
    }

    private static ApiException unknownFaultType() {
        return new ApiException(
                HttpStatus.BAD_REQUEST,
                "FAULT_TYPE_UNKNOWN",
                "故障类型不存在或未启用",
                Map.of(),
                null);
    }

    private static ApiException ambiguousFaultType(List<FaultTypeDetailRecord> matches) {
        List<String> candidates = matches.stream().map(FaultTypeDetailRecord::code).toList();
        return new ApiException(
                HttpStatus.BAD_REQUEST,
                "FAULT_TYPE_AMBIGUOUS",
                "故障类型映射不唯一",
                Map.of("candidates", candidates),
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

    private record ValidatedAlarm(
            String occurredAtLiteral,
            Instant occurredAt,
            String alarmCode,
            String faultTypeCode,
            String rawFaultText,
            BigDecimal temperatureC,
            BigDecimal vibrationMmS,
            BigDecimal currentA,
            boolean isDowntime,
            String priority,
            String title) {
    }

    private record EventContext(
            String sourceType,
            String eventType,
            String sourceEventId,
            EquipmentRecord equipment,
            FaultTypeDetailRecord faultType,
            List<FaultTypeDetailRecord> activeFaultTypes,
            String priority,
            String title,
            String description,
            String sourceFaultCode,
            Long reporterId,
            boolean isDowntime,
            boolean explicitFaultTypeCode,
            List<String> conflictTexts,
            Instant rawOccurredAt,
            Instant occurredAt,
            Instant now,
            String payloadJson,
            String payloadHash,
            IntakeActor actor,
            String ip) {

        EventContext withFinalTime(Instant finalizedOccurredAt, Instant finalizedNow) {
            return new EventContext(
                    sourceType, eventType, sourceEventId, equipment, faultType, activeFaultTypes,
                    priority, title, description, sourceFaultCode, reporterId, isDowntime,
                    explicitFaultTypeCode, conflictTexts, rawOccurredAt,
                    finalizedOccurredAt, finalizedNow, payloadJson, payloadHash, actor, ip);
        }
    }
}
