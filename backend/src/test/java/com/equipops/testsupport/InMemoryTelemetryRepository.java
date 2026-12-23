package com.equipops.testsupport;

import java.util.Comparator;
import java.util.List;
import java.util.Optional;

import com.equipops.intake.IntakeRepository;
import com.equipops.telemetry.TelemetryRepository;
import com.equipops.testsupport.InMemoryIntakeRepository.StoredEquipmentEvent;

/**
 * Reads telemetry rows from the shared InMemoryIntakeRepository so ingestion
 * tests exercise the same storage path (unique key, payload hash) as MySQL.
 */
public class InMemoryTelemetryRepository implements TelemetryRepository {

    private static final Comparator<TelemetryEventRecord> NEWEST_FIRST =
            Comparator.comparing(TelemetryEventRecord::occurredAt)
                    .thenComparingLong(TelemetryEventRecord::id)
                    .reversed();

    private final InMemoryIntakeRepository intakeRepository;

    public InMemoryTelemetryRepository(InMemoryIntakeRepository intakeRepository) {
        this.intakeRepository = intakeRepository;
    }

    @Override
    public Optional<TelemetryEventRecord> findLatestByEquipment(long equipmentId) {
        return records(equipmentId).stream().findFirst();
    }

    @Override
    public List<TelemetryEventRecord> findRecentByEquipment(long equipmentId, int limit) {
        return records(equipmentId).stream().limit(limit).toList();
    }

    private List<TelemetryEventRecord> records(long equipmentId) {
        return intakeRepository.equipmentEvents().stream()
                .filter(stored -> stored.event().equipmentId() == equipmentId)
                .filter(stored -> "telemetry".equals(stored.event().sourceType()))
                .filter(stored -> "telemetry".equals(stored.event().eventType()))
                .map(InMemoryTelemetryRepository::toRecord)
                .sorted(NEWEST_FIRST)
                .toList();
    }

    private static TelemetryEventRecord toRecord(StoredEquipmentEvent stored) {
        IntakeRepository.NewEquipmentEvent event = stored.event();
        return new TelemetryEventRecord(
                stored.id(), event.equipmentId(), event.sourceEventId(),
                event.occurredAt(), event.receivedAt(), event.payloadJson());
    }
}