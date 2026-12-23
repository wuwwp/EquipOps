package com.equipops.telemetry;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import org.springframework.stereotype.Service;

import com.equipops.catalog.CatalogRepository;
import com.equipops.catalog.CatalogRepository.EquipmentRecord;
import com.equipops.intake.IntakeRepository;
import com.equipops.shared.web.ApiException;
import com.equipops.telemetry.TelemetryRepository.TelemetryEventRecord;
import com.equipops.telemetry.web.TelemetryHistoryItemResponse;
import com.equipops.telemetry.web.TelemetryHistoryResponse;
import com.equipops.telemetry.web.TelemetryItemResponse;
import com.equipops.telemetry.web.TelemetryLatestResponse;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Service
public class TelemetryQueryService {

    private static final int MAX_PAGE_SIZE = 100;
    private static final int MAX_HISTORY_LIMIT = 200;
    private static final JsonMapper PAYLOAD_MAPPER = JsonMapper.builder().build();

    private final CatalogRepository catalogRepository;
    private final TelemetryRepository telemetryRepository;
    private final IntakeRepository intakeRepository;
    private final TelemetryProperties properties;
    private final Clock clock;

    public TelemetryQueryService(CatalogRepository catalogRepository,
                                 TelemetryRepository telemetryRepository,
                                 IntakeRepository intakeRepository,
                                 TelemetryProperties properties,
                                 Clock clock) {
        this.catalogRepository = catalogRepository;
        this.telemetryRepository = telemetryRepository;
        this.intakeRepository = intakeRepository;
        this.properties = properties;
        this.clock = clock;
    }

    public TelemetryLatestResponse latest() {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        Duration staleAfter = properties.staleAfter();
        List<EquipmentRecord> equipment = allEquipment();
        List<TelemetryItemResponse> items = new ArrayList<>(equipment.size());
        for (EquipmentRecord item : equipment) {
            items.add(snapshotFor(item, now, staleAfter));
        }
        return new TelemetryLatestResponse(now, staleAfter.getSeconds(), items);
    }

    public TelemetryItemResponse snapshotFor(EquipmentRecord equipment, Instant now, Duration staleAfter) {
        TelemetryEventRecord latest = telemetryRepository.findLatestByEquipment(equipment.id()).orElse(null);
        long activeAlarms = intakeRepository.countActiveAlarmEpisodes(equipment.id());
        if (latest == null) {
            return new TelemetryItemResponse(
                    equipment.id(), equipment.assetCode(), equipment.name(), equipment.status(),
                    false, null, null, null, null, null, null, null, activeAlarms, true);
        }
        ParsedSample sample = parseSample(latest.payloadJson());
        boolean online = !latest.receivedAt().plus(staleAfter).isBefore(now);
        return new TelemetryItemResponse(
                equipment.id(), equipment.assetCode(), equipment.name(), equipment.status(),
                online, latest.receivedAt(), latest.occurredAt(),
                sample.temperatureC(), sample.dischargePressureMpa(), sample.vibrationMmS(),
                sample.currentA(), sample.runStatus(), activeAlarms, true);
    }

    public TelemetryHistoryResponse history(long equipmentId, int limit) {
        if (limit < 1 || limit > MAX_HISTORY_LIMIT) {
            throw ApiException.badRequest("limit 必须在 1 到 200 之间");
        }
        if (equipmentId < 1) {
            throw ApiException.badRequest("设备 ID 不合法");
        }
        EquipmentRecord equipment = catalogRepository.findEquipmentById(equipmentId)
                .orElseThrow(() -> ApiException.notFound("设备不存在"));
        List<TelemetryEventRecord> rows = new ArrayList<>(
                telemetryRepository.findRecentByEquipment(equipmentId, limit));
        Collections.reverse(rows);
        List<TelemetryHistoryItemResponse> items = rows.stream().map(row -> {
            ParsedSample sample = parseSample(row.payloadJson());
            return new TelemetryHistoryItemResponse(
                    row.sourceEventId(), row.occurredAt(), row.receivedAt(),
                    sample.temperatureC(), sample.dischargePressureMpa(), sample.vibrationMmS(),
                    sample.currentA(), sample.runStatus());
        }).toList();
        return new TelemetryHistoryResponse(equipment.id(), equipment.assetCode(), limit, items);
    }

    private List<EquipmentRecord> allEquipment() {
        List<EquipmentRecord> all = new ArrayList<>();
        int page = 1;
        while (true) {
            List<EquipmentRecord> batch = catalogRepository.findEquipment(page, MAX_PAGE_SIZE);
            all.addAll(batch);
            if (batch.size() < MAX_PAGE_SIZE) {
                return all;
            }
            page += 1;
        }
    }

    private static ParsedSample parseSample(String payloadJson) {
        try {
            JsonNode root = PAYLOAD_MAPPER.readTree(payloadJson);
            return new ParsedSample(
                    decimal(root, "temperature_c"),
                    decimal(root, "discharge_pressure_mpa"),
                    decimal(root, "vibration_mm_s"),
                    decimal(root, "current_a"),
                    text(root, "run_status"));
        } catch (JacksonException exception) {
            throw new IllegalStateException("Invalid telemetry payload JSON", exception);
        }
    }

    private static BigDecimal decimal(JsonNode root, String field) {
        JsonNode node = root.get(field);
        if (node == null || node.isNull()) {
            return null;
        }
        return node.decimalValue();
    }

    private static String text(JsonNode root, String field) {
        JsonNode node = root.get(field);
        return node == null || node.isNull() ? null : node.stringValue();
    }

    private record ParsedSample(
            BigDecimal temperatureC,
            BigDecimal dischargePressureMpa,
            BigDecimal vibrationMmS,
            BigDecimal currentA,
            String runStatus) {
    }
}