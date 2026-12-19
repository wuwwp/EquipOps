package com.equipops.intake;

import java.time.Instant;
import java.util.Optional;

/**
 * Persistence port for equipment_event and work_order_source_event rows.
 */
public interface IntakeRepository {

    record NewEquipmentEvent(
            long equipmentId,
            String sourceType,
            String sourceEventId,
            String eventType,
            Instant occurredAt,
            String payloadJson,
            String payloadHash,
            Instant receivedAt,
            Instant createdAt) {
    }

    record ExistingEquipmentEvent(long id, String payloadHash) {
    }

    record NewSourceEvent(
            long workOrderId,
            long equipmentEventId,
            String sourceType,
            String sourceEventId,
            String eventType,
            Instant eventTime,
            String payloadHash,
            String dedupReviewStatus,
            String dedupReviewReason,
            Instant createdAt) {
    }

    record SourceEventRecord(
            long id,
            long workOrderId,
            long equipmentEventId,
            String sourceType,
            String sourceEventId,
            String eventType,
            Instant eventTime,
            String payloadHash,
            String dedupReviewStatus,
            String dedupReviewReason) {
    }

    long insertEquipmentEvent(NewEquipmentEvent event);

    Optional<ExistingEquipmentEvent> findEquipmentEvent(String sourceType, String sourceEventId);

    long insertSourceEvent(NewSourceEvent event);

    Optional<SourceEventRecord> findSourceEvent(String sourceType, String sourceEventId);
}
