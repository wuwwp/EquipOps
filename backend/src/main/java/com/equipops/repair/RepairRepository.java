package com.equipops.repair;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Persistence port for repair cycles and per-cycle repair records. All methods
 * participate in the caller's transaction.
 */
public interface RepairRepository {

    record RepairCycleRecord(
            long id,
            long workOrderId,
            int cycleNo,
            Instant startedAt,
            Instant endedAt,
            long pauseSeconds,
            boolean isRework,
            Instant createdAt) {
    }

    record RepairRecordRecord(
            long id,
            long workOrderId,
            long repairCycleId,
            String cause,
            String measures,
            String testResult,
            BigDecimal laborHours,
            long submittedBy,
            Instant submittedAt,
            Instant createdAt,
            Instant updatedAt) {
    }

    record AcceptanceRecordRecord(
            long id,
            long workOrderId,
            long repairCycleId,
            String result,
            String comment,
            String reworkReason,
            long acceptedBy,
            Instant acceptedAt,
            Instant createdAt) {
    }

    record PauseRecord(
            long id,
            long workOrderId,
            String pausedFromStatus,
            String reason,
            String note,
            Instant startedAt,
            Instant endedAt,
            Long durationSeconds,
            long issueBaselineMovementId,
            Instant createdAt) {
    }

    record PausePartRecord(
            long id,
            long pauseId,
            long partId,
            BigDecimal requiredQuantity,
            Instant createdAt) {
    }

    Optional<RepairCycleRecord> findLatestCycle(long workOrderId);

    List<RepairCycleRecord> findCyclesByWorkOrderId(long workOrderId);

    List<AcceptanceRecordRecord> findAcceptanceRecordsByWorkOrderId(long workOrderId);

    long insertCycle(long workOrderId, int cycleNo, Instant startedAt, boolean isRework, Instant createdAt);

    int accumulatePauseSeconds(long repairCycleId, long pauseSeconds);

    int endCycle(long repairCycleId, Instant endedAt);

    long insertAcceptanceRecord(long workOrderId, long repairCycleId, String result, String comment,
                                String reworkReason, long acceptedBy, Instant acceptedAt,
                                Instant createdAt);

    Optional<AcceptanceRecordRecord> findAcceptanceRecordByCycle(long repairCycleId);

    long insertPause(long workOrderId, String pausedFromStatus, String reason, String note,
                     Instant startedAt, Instant createdAt, long issueBaselineMovementId);

    long insertPausePart(long pauseId, long partId, BigDecimal requiredQuantity, Instant createdAt);

    List<PausePartRecord> findPauseParts(long pauseId);

    Optional<PauseRecord> findOpenPause(long workOrderId);

    Optional<PauseRecord> findOpenPauseForUpdate(long workOrderId);

    int closePause(long pauseId, Instant endedAt, long durationSeconds);

    Optional<RepairRecordRecord> findRepairRecordByCycle(long repairCycleId);

    long insertRepairRecord(long workOrderId, long repairCycleId, String cause, String measures,
                            String testResult, BigDecimal laborHours, long submittedBy,
                            Instant submittedAt, Instant createdAt, Instant updatedAt);

    void updateRepairRecord(long repairRecordId, String cause, String measures, String testResult,
                            BigDecimal laborHours, long submittedBy, Instant submittedAt, Instant updatedAt);
}
