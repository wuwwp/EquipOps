package com.equipops.workorder;

import java.time.Instant;
import java.util.Optional;

/**
 * Persistence port for work orders, order numbers and initial status history.
 * All methods participate in the caller's transaction.
 */
public interface WorkOrderRepository {

    record WorkOrderRecord(
            long id,
            String orderNo,
            long equipmentId,
            String equipmentType,
            String slaClass,
            String sourceType,
            String faultTypeCode,
            String sourceFaultCode,
            String priority,
            String status,
            String title,
            String description,
            boolean isDowntime,
            Long reporterId,
            Instant createdAt) {
    }

    record NewWorkOrder(
            String orderNo,
            long equipmentId,
            String equipmentType,
            String slaClass,
            String sourceType,
            String faultTypeCode,
            String sourceFaultCode,
            String priority,
            String status,
            String title,
            String description,
            boolean isDowntime,
            Long reporterId,
            String dedupKey,
            Instant createdAt,
            Instant updatedAt) {
    }

    Optional<WorkOrderRecord> findOpenByDedupKeyForUpdate(long equipmentId, String faultTypeCode);

    Optional<WorkOrderRecord> findById(long id);

    long insert(NewWorkOrder workOrder);

    void insertInitialStatusHistory(long workOrderId, String toStatus, Long operatorId, Instant enteredAt);

    int nextOrderNoSequence(String bizDate);
}
