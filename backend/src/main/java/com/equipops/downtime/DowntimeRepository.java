package com.equipops.downtime;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Persistence port for downtime rows and downtime-work-order relations.
 * The caller holds the equipment row lock and transaction.
 */
public interface DowntimeRepository {

    record DowntimeRecord(long id, long equipmentId, Instant startedAt, Instant endedAt, String reason,
                          String source, String status) {
    }

    record NewDowntime(long equipmentId, Instant startedAt, String reason, String source, String status,
                       Instant createdAt) {
    }

    Optional<DowntimeRecord> findActiveByEquipmentIdForUpdate(long equipmentId);

    long create(NewDowntime downtime);

    void updateStartedAt(long downtimeId, Instant startedAt);

    boolean existsLink(long downtimeId, long workOrderId);

    void linkWorkOrder(long downtimeId, long workOrderId, String relationType, Instant createdAt);

    boolean hasOtherActiveWorkOrder(long downtimeId, long excludedWorkOrderId);

    boolean hasActiveDowntime(long equipmentId);

    boolean hasActiveDowntimeLinkedToWorkOrder(long equipmentId, long workOrderId);

    boolean hasActiveDowntimeLinkedInProgress(long equipmentId);

    boolean hasOtherActiveLinkedInProgress(long equipmentId, long excludedWorkOrderId);

    default Optional<String> findRelationType(long downtimeId, long workOrderId) {
        return Optional.empty();
    }

    default List<Long> findActiveLinkedWorkOrderIds(long downtimeId, long excludedWorkOrderId) {
        return List.of();
    }

    default int updateRelationType(long downtimeId, long workOrderId, String relationType) {
        throw new UnsupportedOperationException("updateRelationType not implemented");
    }

    int endActiveDowntime(long downtimeId, Instant endedAt);
}
