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
            Instant createdAt,
            Long alarmEpisodeId,
            Long resultWorkOrderId,
            boolean aggregated) {

        public NewEquipmentEvent(long equipmentId, String sourceType, String sourceEventId, String eventType,
                                 Instant occurredAt, String payloadJson, String payloadHash,
                                 Instant receivedAt, Instant createdAt) {
            this(equipmentId, sourceType, sourceEventId, eventType, occurredAt, payloadJson,
                    payloadHash, receivedAt, createdAt, null, null, false);
        }
    }

    record ExistingEquipmentEvent(long id, String payloadHash, Long alarmEpisodeId,
                                  Long resultWorkOrderId, boolean aggregated) {

        public ExistingEquipmentEvent(long id, String payloadHash) {
            this(id, payloadHash, null, null, false);
        }
    }

    record AlarmEpisodeRecord(
            long id,
            long equipmentId,
            String faultTypeCode,
            long workOrderId,
            String status,
            Instant startedAt,
            Instant lastSeenAt,
            Instant recoveredAt,
            Instant windowStartedAt,
            int windowCount,
            int occurrenceCount,
            String recoveryEventId,
            Instant createdAt,
            Instant updatedAt) {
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

    void updateEquipmentEventEpisode(long equipmentEventId, Long alarmEpisodeId,
                                     Long resultWorkOrderId, boolean aggregated);

    Optional<ExistingEquipmentEvent> findEquipmentEvent(String sourceType, String sourceEventId);

    long insertAlarmEpisode(long equipmentId, String faultTypeCode, long workOrderId,
                            Instant startedAt, Instant lastSeenAt, Instant windowStartedAt,
                            int windowCount, int occurrenceCount, Instant createdAt, Instant updatedAt);

    Optional<AlarmEpisodeRecord> lockActiveAlarmEpisode(long equipmentId, String faultTypeCode);

    Optional<AlarmEpisodeRecord> findAlarmEpisodeById(long episodeId);

    int updateAlarmEpisodeProgress(long episodeId, long workOrderId, Instant lastSeenAt,
                                   Instant windowStartedAt, int windowCount, int occurrenceCount,
                                   Instant updatedAt);

    int recoverAlarmEpisode(long episodeId, Instant recoveredAt, String recoveryEventId, Instant updatedAt);

    long countAlarmEpisodes(String status, Long equipmentId);

    long countActiveAlarmEpisodes(long equipmentId);

    List<AlarmEpisodeRecord> findAlarmEpisodes(String status, Long equipmentId, int page, int size);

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
