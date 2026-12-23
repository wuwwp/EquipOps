package com.equipops.intake;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import com.equipops.catalog.CatalogRepository;
import com.equipops.catalog.CatalogRepository.EquipmentRecord;
import com.equipops.catalog.CatalogRepository.FaultTypeDetailRecord;
import com.equipops.intake.IntakeRepository.AlarmEpisodeRecord;
import com.equipops.intake.IntakeRepository.ExistingEquipmentEvent;
import com.equipops.intake.IntakeRepository.NewEquipmentEvent;
import com.equipops.shared.audit.AuditEntry;
import com.equipops.shared.audit.AuditRecorder;
import com.equipops.shared.canonical.CanonicalizationException;
import com.equipops.shared.canonical.HashService;
import com.equipops.shared.web.ApiException;
import com.equipops.shared.web.StrictJson;
import com.equipops.shared.web.TraceIdFilter;
import com.equipops.workorder.WorkOrderRepository;
import com.equipops.workorder.WorkOrderRepository.WorkOrderRecord;

import tools.jackson.databind.json.JsonMapper;

/**
 * Alarm episode recovery and read-side queries. Recovery closes the active
 * episode only; it never closes work orders or changes equipment status.
 */
@Service
public class AlarmEpisodeService {

    private static final Duration EARLIEST_OFFSET = Duration.ofHours(24);
    private static final Duration LATEST_OFFSET = Duration.ofMinutes(5);
    private static final int MAX_PAGE_SIZE = 100;
    private static final Pattern UUID_PATTERN = Pattern.compile(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");
    private static final JsonMapper PAYLOAD_JSON_MAPPER = JsonMapper.builder().build();

    private final CatalogRepository catalogRepository;
    private final IntakeRepository intakeRepository;
    private final WorkOrderRepository workOrderRepository;
    private final AuditRecorder auditRecorder;
    private final java.time.Clock clock;

    public AlarmEpisodeService(CatalogRepository catalogRepository,
                               IntakeRepository intakeRepository,
                               WorkOrderRepository workOrderRepository,
                               AuditRecorder auditRecorder,
                               java.time.Clock clock) {
        this.catalogRepository = catalogRepository;
        this.intakeRepository = intakeRepository;
        this.workOrderRepository = workOrderRepository;
        this.auditRecorder = auditRecorder;
        this.clock = clock;
    }

    public AlarmRecoveryResult recover(String rawBody, String ip) {
        AlarmRecoveryRequest request = StrictJson.bind(rawBody, AlarmRecoveryRequest.class);
        if (request.equipment_code() == null || request.equipment_code().isBlank()) {
            throw ApiException.badRequest("equipment_code 必填");
        }
        if (request.fault_type_code() == null || request.fault_type_code().isBlank()) {
            throw ApiException.badRequest("fault_type_code 必填");
        }
        String sourceEventId = normalizeUuid(request.source_event_id());
        Instant occurredAt = parseOccurredAt(request.occurred_at());
        Instant requestReceivedAt = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        validateEventTimeWindow(requestReceivedAt, occurredAt);

        EquipmentRecord equipment = catalogRepository
                .lockEquipmentByAssetCode(request.equipment_code())
                .orElseThrow(() -> ApiException.notFound("设备不存在"));
        Instant lockNow = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        validateEventTimeWindow(lockNow, occurredAt);
        String payloadJson = buildRecoveryPayloadJson(
                equipment.assetCode(), request.fault_type_code(), request.occurred_at());
        String payloadHash = hashPayload(payloadJson);

        Optional<ExistingEquipmentEvent> existing = intakeRepository.findEquipmentEvent(
                IntakeService.SOURCE_TYPE_ALARM, sourceEventId);
        if (existing.isPresent()) {
            return resolveRecoveryDuplicate(
                    existing.get(), payloadHash, equipment.assetCode(), request.fault_type_code());
        }

        FaultTypeDetailRecord faultType = catalogRepository
                .findActiveFaultTypeByCode(request.fault_type_code())
                .orElseThrow(() -> new ApiException(
                        HttpStatus.BAD_REQUEST, "FAULT_TYPE_UNKNOWN",
                        "故障类型不存在或未启用", Map.of(), null));
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        Optional<AlarmEpisodeRecord> activeEpisode = intakeRepository.lockActiveAlarmEpisode(
                equipment.id(), faultType.code());
        if (activeEpisode.isPresent()) {
            return recoverActiveEpisode(
                    equipment, faultType, activeEpisode.get(), sourceEventId,
                    occurredAt, request.occurred_at(), payloadJson, payloadHash, now, ip);
        }

        intakeRepository.insertEquipmentEvent(new NewEquipmentEvent(
                equipment.id(), IntakeService.SOURCE_TYPE_ALARM, sourceEventId,
                IntakeService.EVENT_TYPE_RECOVERY, occurredAt, payloadJson, payloadHash,
                now, now, null, null, false));
        return new AlarmRecoveryResult(
                equipment.assetCode(), faultType.code(), null, null, null, false, false);
    }

    /**
     * MQTT threshold recovery entry. Caller already holds the equipment row lock
     * and generated a fresh recovery source_event_id. Returns null without
     * writing an orphan recovery event when no active episode exists for the
     * equipment/fault pair (normal telemetry must not flood equipment_event).
     */
    public AlarmRecoveryResult recoverFromTelemetry(EquipmentRecord equipment,
                                                    String faultTypeCode,
                                                    Instant occurredAt,
                                                    String sourceEventId,
                                                    String ip) {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        validateEventTimeWindow(now, occurredAt);
        FaultTypeDetailRecord faultType = catalogRepository
                .findActiveFaultTypeByCode(faultTypeCode)
                .orElseThrow(() -> new ApiException(
                        HttpStatus.BAD_REQUEST, "FAULT_TYPE_UNKNOWN",
                        "故障类型不存在或未启用", Map.of(), null));
        Optional<AlarmEpisodeRecord> activeEpisode = intakeRepository.lockActiveAlarmEpisode(
                equipment.id(), faultType.code());
        if (activeEpisode.isEmpty()) {
            return null;
        }
        String occurredAtLiteral = occurredAt.toString();
        String payloadJson = buildRecoveryPayloadJson(
                equipment.assetCode(), faultType.code(), occurredAtLiteral);
        String payloadHash = hashPayload(payloadJson);
        return recoverActiveEpisode(
                equipment, faultType, activeEpisode.get(), sourceEventId,
                occurredAt, occurredAtLiteral, payloadJson, payloadHash, now, ip);
    }

    private AlarmRecoveryResult recoverActiveEpisode(EquipmentRecord equipment,
                                                     FaultTypeDetailRecord faultType,
                                                     AlarmEpisodeRecord episode,
                                                     String sourceEventId,
                                                     Instant occurredAt,
                                                     String occurredAtLiteral,
                                                     String payloadJson,
                                                     String payloadHash,
                                                     Instant now,
                                                     String ip) {
        String recoveryPayloadJson = payloadJson != null
                ? payloadJson
                : buildRecoveryPayloadJson(equipment.assetCode(), faultType.code(), occurredAtLiteral);
        String recoveryPayloadHash = payloadHash != null ? payloadHash : hashPayload(recoveryPayloadJson);
        intakeRepository.insertEquipmentEvent(new NewEquipmentEvent(
                equipment.id(), IntakeService.SOURCE_TYPE_ALARM, sourceEventId,
                IntakeService.EVENT_TYPE_RECOVERY, occurredAt, recoveryPayloadJson, recoveryPayloadHash,
                now, now, episode.id(), episode.workOrderId(), false));
        int recovered = intakeRepository.recoverAlarmEpisode(
                episode.id(), now, sourceEventId, now);
        if (recovered != 1) {
            throw new ApiException(HttpStatus.CONFLICT, "INVALID_TRANSITION",
                    "告警周期状态已变化", Map.of(), null);
        }
        Map<String, Object> before = new LinkedHashMap<>();
        before.put("status", episode.status());
        before.put("work_order_id", episode.workOrderId());
        before.put("occurrence_count", episode.occurrenceCount());
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("episode_id", episode.id());
        after.put("equipment_id", equipment.id());
        after.put("fault_type_code", faultType.code());
        after.put("work_order_id", episode.workOrderId());
        after.put("occurrence_count", episode.occurrenceCount());
        long durationSeconds = Math.max(0L,
                Duration.between(episode.startedAt(), now).getSeconds());
        after.put("duration_seconds", durationSeconds);
        after.put("started_at", episode.startedAt());
        after.put("recovered_at", now);
        after.put("recovery_event_id", sourceEventId);
        after.put("source_event_id", sourceEventId);
        auditRecorder.record(new AuditEntry(
                null, null, "alarm.recovered", "alarm_episode", episode.id(),
                before, after, TraceIdFilter.currentTraceId(), ip, now));
        return new AlarmRecoveryResult(
                equipment.assetCode(), faultType.code(), episode.id(),
                "recovered", now, true, false);
    }

    public AlarmEpisodePage list(String status, Long equipmentId, int page, int size) {
        if (status != null && !"active".equals(status) && !"recovered".equals(status)) {
            throw ApiException.badRequest("status 不合法");
        }
        if (equipmentId != null && equipmentId < 1) {
            throw ApiException.badRequest("equipment_id 不合法");
        }
        if (page < 1 || size < 1 || size > MAX_PAGE_SIZE) {
            throw ApiException.badRequest("分页参数不合法");
        }
        long total = intakeRepository.countAlarmEpisodes(status, equipmentId);
        long offset = (long) (page - 1) * size;
        List<AlarmEpisodeRecord> rows = offset >= total
                ? List.of()
                : intakeRepository.findAlarmEpisodes(status, equipmentId, page, size);
        List<AlarmEpisodeView> items = rows.stream().map(this::toView).toList();
        return new AlarmEpisodePage(items, page, size, total);
    }

    private AlarmEpisodeView toView(AlarmEpisodeRecord episode) {
        String assetCode = catalogRepository.findEquipmentById(episode.equipmentId())
                .map(EquipmentRecord::assetCode)
                .orElse("");
        String faultTypeName = catalogRepository.findActiveFaultTypeByCode(episode.faultTypeCode())
                .map(FaultTypeDetailRecord::name)
                .orElse(episode.faultTypeCode());
        String orderNo = workOrderRepository.findById(episode.workOrderId())
                .map(WorkOrderRecord::orderNo)
                .orElse("");
        return new AlarmEpisodeView(
                episode.id(), episode.equipmentId(), assetCode, episode.faultTypeCode(),
                faultTypeName, episode.workOrderId(), orderNo, episode.status(),
                episode.startedAt(), episode.lastSeenAt(), episode.recoveredAt(),
                episode.occurrenceCount(), episode.windowStartedAt(), episode.windowCount());
    }

    private AlarmRecoveryResult resolveRecoveryDuplicate(ExistingEquipmentEvent existing,
                                                          String payloadHash,
                                                          String equipmentCode,
                                                          String faultTypeCode) {
        if (!existing.payloadHash().equals(payloadHash)) {
            throw new ApiException(
                    HttpStatus.CONFLICT, "SOURCE_EVENT_CONFLICT",
                    "相同来源事件 ID 的内容不一致", Map.of(), null);
        }
        if (existing.alarmEpisodeId() == null) {
            return new AlarmRecoveryResult(
                    equipmentCode, faultTypeCode, null, null, null, false, true);
        }
        AlarmEpisodeRecord episode = intakeRepository
                .findAlarmEpisodeById(existing.alarmEpisodeId())
                .orElseThrow(() -> new IllegalStateException(
                        "Alarm episode missing for recovery event: id=" + existing.alarmEpisodeId()));
        boolean recovered = "recovered".equals(episode.status());
        return new AlarmRecoveryResult(
                equipmentCode, faultTypeCode, episode.id(), episode.status(),
                episode.recoveredAt(), recovered, true);
    }

    private String buildRecoveryPayloadJson(String equipmentCode, String faultTypeCode,
                                            String occurredAtLiteral) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("equipment_code", equipmentCode);
        payload.put("fault_type_code", faultTypeCode);
        payload.put("occurred_at", occurredAtLiteral);
        return PAYLOAD_JSON_MAPPER.writeValueAsString(payload);
    }

    private static String hashPayload(String payloadJson) {
        try {
            return HashService.payloadHash(payloadJson);
        } catch (CanonicalizationException exception) {
            throw ApiException.badRequest("请求参数不合法");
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
            return UUID.fromString(raw).toString();
        } catch (IllegalArgumentException exception) {
            throw ApiException.badRequest("source_event_id 必须为 UUID");
        }
    }

    private static Instant parseOccurredAt(String value) {
        if (value == null || value.isBlank()) {
            throw ApiException.badRequest("occurred_at 必填");
        }
        try {
            return OffsetDateTime.parse(value, DateTimeFormatter.ISO_OFFSET_DATE_TIME).toInstant();
        } catch (DateTimeParseException exception) {
            throw ApiException.badRequest("occurred_at 必须为带偏移的 ISO-8601 时间");
        }
    }

    private static void validateEventTimeWindow(Instant now, Instant occurredAt) {
        Instant earliest = now.minus(EARLIEST_OFFSET);
        Instant latest = now.plus(LATEST_OFFSET);
        if (occurredAt.isBefore(earliest) || occurredAt.isAfter(latest)) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST, "EVENT_TIME_OUT_OF_RANGE",
                    "事件时间不在允许范围内", Map.of(), null);
        }
    }

    public record AlarmEpisodeView(
            long id,
            long equipmentId,
            String assetCode,
            String faultTypeCode,
            String faultTypeName,
            long workOrderId,
            String orderNo,
            String status,
            Instant startedAt,
            Instant lastSeenAt,
            Instant recoveredAt,
            int occurrenceCount,
            Instant windowStartedAt,
            int windowCount) {
    }

    public record AlarmEpisodePage(List<AlarmEpisodeView> items, int page, int size, long total) {
    }
}