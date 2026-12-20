package com.equipops.repair;

import java.math.BigDecimal;
import java.time.Instant;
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

    record PauseRecord(
            long id,
            long workOrderId,
            String pausedFromStatus,
            String reason,
            String note,
            Instant startedAt,
            Instant endedAt,
            Long durationSeconds,
            Instant createdAt) {
    }

    Optional<RepairCycleRecord> findLatestCycle(long workOrderId);

    long insertCycle(long workOrderId, int cycleNo, Instant startedAt, boolean isRework, Instant createdAt);

    int accumulatePauseSeconds(long repairCycleId, long pauseSeconds);

    long insertPause(long workOrderId, String pausedFromStatus, String reason, String note,
                     Instant startedAt, Instant createdAt);

    Optional<PauseRecord> findOpenPauseForUpdate(long workOrderId);

    int closePause(long pauseId, Instant endedAt, long durationSeconds);

    Optional<RepairRecordRecord> findRepairRecordByCycle(long repairCycleId);

    long insertRepairRecord(long workOrderId, long repairCycleId, String cause, String measures,
                            String testResult, BigDecimal laborHours, long submittedBy,
                            Instant submittedAt, Instant createdAt, Instant updatedAt);

    void updateRepairRecord(long repairRecordId, String cause, String measures, String testResult,
                            BigDecimal laborHours, long submittedBy, Instant submittedAt, Instant updatedAt);
}
