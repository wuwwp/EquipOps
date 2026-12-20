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

    record WorkOrderActionState(
            long id,
            String orderNo,
            String status,
            Long assignedTo,
            Long assignedBy,
            Instant assignedAt,
            Instant acceptedAt,
            Instant startRepairAt,
            Instant updatedAt,
            String pausedFromStatus,
            String pauseReason,
            String pauseNote,
            Instant pauseStartedAt,
            Instant pauseEndedAt) {
    }

    record WorkOrderLifecycleState(
            long id,
            String orderNo,
            long equipmentId,
            String slaClass,
            String status,
            Long assignedTo,
            Long reporterId,
            Instant submitAcceptanceAt,
            Instant firstSubmittedAt,
            Instant acceptedAcceptanceAt,
            Instant closedAt,
            Long closedBy) {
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

    Optional<WorkOrderActionState> findByIdForUpdate(long id);

    Optional<WorkOrderLifecycleState> findLifecycleForUpdate(long id);

    long insert(NewWorkOrder workOrder);

    int updateDispatched(long workOrderId, long technicianId, long assignedBy, Instant assignedAt, Instant updatedAt);

    int updateAccepted(long workOrderId, long technicianId, Instant acceptedAt, Instant updatedAt);

    int updateStarted(long workOrderId, String fromStatus, Instant startRepairAt, Instant updatedAt);

    int updatePaused(long workOrderId, String fromStatus, String reason, String note,
                     Instant pauseStartedAt, Instant updatedAt);

    int updateResumed(long workOrderId, Instant pauseEndedAt, Instant startRepairAt, Instant updatedAt);

    int updateSubmittedForAcceptance(long workOrderId, Instant submitAcceptanceAt, Instant updatedAt);

    int updateAcceptancePassed(long workOrderId, Instant acceptedAcceptanceAt, Instant updatedAt);

    int updateAcceptanceRejected(long workOrderId, Instant acceptedAcceptanceAt, Instant updatedAt);

    int updateClosed(long workOrderId, long closedBy, Instant closedAt, Instant updatedAt);

    default int updateCancelled(long workOrderId, String fromStatus, String cancelReason,
                                Instant pauseEndedAt, Instant updatedAt) {
        throw new UnsupportedOperationException("updateCancelled not implemented");
    }

    boolean existsOtherInProgressForEquipment(long equipmentId, long excludedWorkOrderId);

    void insertInitialStatusHistory(long workOrderId, String toStatus, Long operatorId, Instant enteredAt);

    void closeCurrentStatusHistory(long workOrderId, Instant leftAt);

    void insertStatusHistory(long workOrderId, String fromStatus, String toStatus, Long operatorId, Instant enteredAt);

    int nextOrderNoSequence(String bizDate);
}
