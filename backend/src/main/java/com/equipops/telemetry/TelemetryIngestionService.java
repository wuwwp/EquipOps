package com.equipops.telemetry;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.stereotype.Service;

import com.equipops.catalog.CatalogRepository;
import com.equipops.catalog.CatalogRepository.EquipmentRecord;
import com.equipops.intake.AlarmEpisodeService;
import com.equipops.intake.AlarmRecoveryResult;
import com.equipops.intake.DuplicateSourceEventException;
import com.equipops.intake.IntakeRepository;
import com.equipops.intake.IntakeRepository.AlarmEpisodeRecord;
import com.equipops.intake.IntakeRepository.ExistingEquipmentEvent;
import com.equipops.intake.IntakeRepository.NewEquipmentEvent;
import com.equipops.intake.IntakeResult;
import com.equipops.intake.IntakeService;
import com.equipops.shared.canonical.CanonicalizationException;
import com.equipops.shared.canonical.HashService;
import com.equipops.shared.idempotency.IdempotencyTransactionRunner;
import com.equipops.shared.idempotency.TransactionLockRetry;
import com.equipops.telemetry.TelemetryThresholdEvaluator.RuleEvaluation;
import com.equipops.telemetry.web.TelemetryAlarmPushResponse;
import com.equipops.telemetry.web.TelemetryItemResponse;
import com.equipops.telemetry.ws.TelemetryWebSocketHub;
import com.equipops.workorder.WorkOrderRepository;
import com.equipops.workorder.WorkOrderRepository.WorkOrderRecord;

import tools.jackson.databind.json.JsonMapper;

/**
 * MQTT telemetry ingestion pipeline:
 * strict parse -> single transaction (equipment -> active episode -> work order)
 * -> persist telemetry event with duplicate detection -> evaluate demo
 * thresholds -> reuse alarm intake / recover active episodes -> publish
 * WebSocket frames after commit.
 */
@Service
public class TelemetryIngestionService {

    public static final String SOURCE_TYPE_TELEMETRY = "telemetry";
    public static final String EVENT_TYPE_TELEMETRY = "telemetry";

    private static final JsonMapper PAYLOAD_MAPPER = JsonMapper.builder().build();

    private final CatalogRepository catalogRepository;
    private final IntakeRepository intakeRepository;
    private final WorkOrderRepository workOrderRepository;
    private final IntakeService intakeService;
    private final AlarmEpisodeService alarmEpisodeService;
    private final TelemetryThresholdEvaluator thresholdEvaluator;
    private final IdempotencyTransactionRunner transactionRunner;
    private final TelemetryWebSocketHub webSocketHub;
    private final java.time.Clock clock;

    public TelemetryIngestionService(CatalogRepository catalogRepository,
                                     IntakeRepository intakeRepository,
                                     WorkOrderRepository workOrderRepository,
                                     IntakeService intakeService,
                                     AlarmEpisodeService alarmEpisodeService,
                                     TelemetryThresholdEvaluator thresholdEvaluator,
                                     IdempotencyTransactionRunner transactionRunner,
                                     TelemetryWebSocketHub webSocketHub,
                                     java.time.Clock clock) {
        this.catalogRepository = catalogRepository;
        this.intakeRepository = intakeRepository;
        this.workOrderRepository = workOrderRepository;
        this.intakeService = intakeService;
        this.alarmEpisodeService = alarmEpisodeService;
        this.thresholdEvaluator = thresholdEvaluator;
        this.transactionRunner = transactionRunner;
        this.webSocketHub = webSocketHub;
        this.clock = clock;
    }

    public TelemetryIngestOutcome ingest(String rawJson, String ip) {
        TelemetryPayload payload = TelemetryPayloadParser.parse(rawJson);
        TransactionOutcome outcome = TransactionLockRetry.inReadCommittedWithRetry(
                transactionRunner,
                () -> ingestInTransaction(payload, ip),
                "MQTT telemetry " + payload.sourceEventId());
        if (outcome.stored()) {
            webSocketHub.publishTelemetry(outcome.telemetry());
            outcome.alarms().forEach(webSocketHub::publishAlarm);
        }
        return new TelemetryIngestOutcome(
                outcome.stored(), outcome.duplicate(), outcome.telemetry(), outcome.alarms());
    }

    private TransactionOutcome ingestInTransaction(TelemetryPayload payload, String ip) {
        EquipmentRecord equipment = catalogRepository.lockEquipmentByAssetCode(payload.deviceCode())
                .orElseThrow(() -> new TelemetryValidationException("设备不存在: " + payload.deviceCode()));
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        validateEventTimeWindow(now, payload.occurredAt());

        String payloadJson = normalizedPayloadJson(equipment.assetCode(), payload);
        String payloadHash = hashPayload(payloadJson);

        Optional<ExistingEquipmentEvent> existing = intakeRepository.findEquipmentEvent(
                SOURCE_TYPE_TELEMETRY, payload.sourceEventId());
        if (existing.isPresent()) {
            return handleDuplicateOrConflict(existing.get(), payloadHash);
        }

        try {
            intakeRepository.insertEquipmentEvent(new NewEquipmentEvent(
                    equipment.id(), SOURCE_TYPE_TELEMETRY, payload.sourceEventId(),
                    EVENT_TYPE_TELEMETRY, payload.occurredAt(), payloadJson, payloadHash,
                    now, now));
        } catch (DuplicateSourceEventException raced) {
            ExistingEquipmentEvent concurrent = intakeRepository
                    .findEquipmentEvent(SOURCE_TYPE_TELEMETRY, payload.sourceEventId())
                    .orElseThrow(() -> new IllegalStateException("Telemetry duplicate disappeared", raced));
            return handleDuplicateOrConflict(concurrent, payloadHash);
        }

        List<TelemetryAlarmPushResponse> alarms = new ArrayList<>();
        for (RuleEvaluation evaluation : thresholdEvaluator.evaluate(payload)) {
            if (evaluation.triggered()) {
                alarms.add(triggerAlarm(equipment, payload, evaluation, ip));
            } else if (evaluation.recovered()) {
                TelemetryAlarmPushResponse recovered = recoverActiveEpisode(equipment, payload, evaluation, ip);
                if (recovered != null) {
                    alarms.add(recovered);
                }
            }
        }

        EquipmentRecord refreshedEquipment = catalogRepository.findEquipmentById(equipment.id())
                .orElse(equipment);
        long activeAlarms = intakeRepository.countActiveAlarmEpisodes(equipment.id());
        TelemetryItemResponse item = new TelemetryItemResponse(
                refreshedEquipment.id(), refreshedEquipment.assetCode(), refreshedEquipment.name(),
                refreshedEquipment.status(), true, now, payload.occurredAt(),
                payload.temperatureC(), payload.dischargePressureMpa(), payload.vibrationMmS(),
                payload.currentA(), payload.runStatus(), activeAlarms, true);
        return new TransactionOutcome(true, false, item, List.copyOf(alarms));
    }

    private TransactionOutcome handleDuplicateOrConflict(ExistingEquipmentEvent existing, String payloadHash) {
        if (!existing.payloadHash().equals(payloadHash)) {
            throw new TelemetryValidationException("SOURCE_EVENT_CONFLICT: 相同 source_event_id 的遥测内容不一致");
        }
        return new TransactionOutcome(false, true, null, List.of());
    }

    private TelemetryAlarmPushResponse triggerAlarm(EquipmentRecord equipment,
                                                    TelemetryPayload payload,
                                                    RuleEvaluation evaluation,
                                                    String ip) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("equipment_code", equipment.assetCode());
        body.put("source_event_id", UUID.randomUUID().toString());
        body.put("occurred_at", payload.occurredAt().toString());
        body.put("fault_type_code", evaluation.faultTypeCode());
        body.put("raw_fault_text", rawFaultText(evaluation));
        body.put("temperature_c", payload.temperatureC().toPlainString());
        body.put("vibration_mm_s", payload.vibrationMmS().toPlainString());
        body.put("current_a", payload.currentA().toPlainString());
        body.put("is_downtime", payload.downtime());
        String rawBody = PAYLOAD_MAPPER.writeValueAsString(body);
        IntakeResult result = intakeService.handleIntegrationAlarm(rawBody, ip);
        int occurrenceCount = 1;
        if (result.alarmEpisodeId() != null) {
            occurrenceCount = intakeRepository.findAlarmEpisodeById(result.alarmEpisodeId())
                    .map(AlarmEpisodeRecord::occurrenceCount)
                    .orElse(1);
        }
        return new TelemetryAlarmPushResponse(
                result.aggregated() ? "aggregated" : "triggered",
                equipment.id(), equipment.assetCode(), evaluation.faultTypeCode(),
                evaluation.faultTypeName(), result.alarmEpisodeId(), result.workOrderId(),
                result.orderNo(), occurrenceCount, null, payload.occurredAt());
    }

    private TelemetryAlarmPushResponse recoverActiveEpisode(EquipmentRecord equipment,
                                                            TelemetryPayload payload,
                                                            RuleEvaluation evaluation,
                                                            String ip) {
        Optional<AlarmEpisodeRecord> active = intakeRepository.lockActiveAlarmEpisode(
                equipment.id(), evaluation.faultTypeCode());
        if (active.isEmpty()) {
            return null;
        }
        String recoveryEventId = UUID.randomUUID().toString();
        AlarmRecoveryResult result = alarmEpisodeService.recoverFromTelemetry(
                equipment, evaluation.faultTypeCode(), payload.occurredAt(), recoveryEventId, ip);
        if (result == null || !result.recovered()) {
            return null;
        }
        AlarmEpisodeRecord episode = active.get();
        String orderNo = workOrderRepository.findById(episode.workOrderId())
                .map(WorkOrderRecord::orderNo)
                .orElse(null);
        return new TelemetryAlarmPushResponse(
                "recovered", equipment.id(), equipment.assetCode(), evaluation.faultTypeCode(),
                evaluation.faultTypeName(), episode.id(), episode.workOrderId(), orderNo,
                episode.occurrenceCount(), result.recoveredAt(), payload.occurredAt());
    }

    private static String rawFaultText(RuleEvaluation evaluation) {
        String operator = evaluation.lowerIsBad() ? "≤" : "≥";
        return "模拟遥测阈值触发：" + evaluation.metricLabel() + "="
                + evaluation.displayValue() + evaluation.unit() + "（阈值 " + operator
                + evaluation.displayThreshold(evaluation.trigger()) + evaluation.unit() + "）";
    }

    private static String normalizedPayloadJson(String equipmentCode, TelemetryPayload payload) {
        Map<String, Object> normalized = new LinkedHashMap<>();
        normalized.put("equipment_code", equipmentCode);
        normalized.put("occurred_at", payload.occurredAt().toString());
        normalized.put("temperature_c", payload.temperatureC());
        normalized.put("discharge_pressure_mpa", payload.dischargePressureMpa());
        normalized.put("vibration_mm_s", payload.vibrationMmS());
        normalized.put("current_a", payload.currentA());
        normalized.put("run_status", payload.runStatus());
        return PAYLOAD_MAPPER.writeValueAsString(normalized);
    }

    private static String hashPayload(String payloadJson) {
        try {
            return HashService.payloadHash(payloadJson);
        } catch (CanonicalizationException exception) {
            throw new TelemetryValidationException("遥测内容无法规范化哈希");
        }
    }

    private static void validateEventTimeWindow(Instant now, Instant occurredAt) {
        Instant earliest = now.minus(24, ChronoUnit.HOURS);
        Instant latest = now.plus(5, ChronoUnit.MINUTES);
        if (occurredAt.isBefore(earliest) || occurredAt.isAfter(latest)) {
            throw new TelemetryValidationException("EVENT_TIME_OUT_OF_RANGE: 遥测时间不在允许范围内");
        }
    }

    private record TransactionOutcome(
            boolean stored,
            boolean duplicate,
            TelemetryItemResponse telemetry,
            List<TelemetryAlarmPushResponse> alarms) {
    }
}