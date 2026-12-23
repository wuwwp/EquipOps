package com.equipops.telemetry;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Read port for telemetry events stored in equipment_event. Writes go through
 * IntakeRepository.insertEquipmentEvent so the single unique constraint and
 * duplicate handling stay identical for every equipment event type.
 */
public interface TelemetryRepository {

    record TelemetryEventRecord(
            long id,
            long equipmentId,
            String sourceEventId,
            Instant occurredAt,
            Instant receivedAt,
            String payloadJson) {
    }

    Optional<TelemetryEventRecord> findLatestByEquipment(long equipmentId);

    /** Newest first, capped at limit. Callers reverse for chronological charts. */
    List<TelemetryEventRecord> findRecentByEquipment(long equipmentId, int limit);
}