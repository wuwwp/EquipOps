package com.equipops.intake;

import java.time.Instant;
import java.util.List;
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

    void updateEquipmentEventTimes(long equipmentEventId, Instant occurredAt,
                                   Instant receivedAt, Instant createdAt);

    Optional<ExistingEquipmentEvent> findEquipmentEvent(String sourceType, String sourceEventId);

    long insertSourceEvent(NewSourceEvent event);

    Optional<SourceEventRecord> findSourceEvent(String sourceType, String sourceEventId);

    SourceEventPage findSourceEvents(String dedupReviewStatus, int page, int size);

    List<SourceEventView> findSourceEventsByWorkOrderId(long workOrderId);

    Optional<SourceEventReviewState> lockSourceEventForReview(long eventRowId);

    boolean markSourceEventReviewed(long eventRowId, String dedupReviewStatus, long reviewedBy,
                                    Instant reviewedAt, String reviewComment);

    record SourceEventView(
            long eventRowId,
            long workOrderId,
            String sourceType,
            String sourceEventId,
            String eventType,
            Instant eventTime,
            String sourceFaultCode,
            String rawFaultText,
            String dedupReviewStatus,
            String dedupReviewReason,
            Long reviewedBy,
            Instant reviewedAt,
            String reviewComment) {
    }

    record SourceEventPage(List<SourceEventView> items, long total) {
    }

    record SourceEventReviewState(long eventRowId, long workOrderId, String dedupReviewStatus) {
    }
}
