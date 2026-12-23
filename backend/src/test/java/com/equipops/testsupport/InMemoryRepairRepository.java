package com.equipops.testsupport;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import com.equipops.repair.RepairRepository;

public class InMemoryRepairRepository implements RepairRepository, TestTransactionalResource {

    private final AtomicLong cycleIds = new AtomicLong(1);
    private final AtomicLong recordIds = new AtomicLong(1);
    private final AtomicLong pauseIds = new AtomicLong(1);
    private final AtomicLong acceptanceIds = new AtomicLong(1);
    private final AtomicLong pausePartIds = new AtomicLong(1);
    private final Map<Long, RepairCycleRecord> cycles = new LinkedHashMap<>();
    private final Map<Long, RepairRecordRecord> records = new LinkedHashMap<>();
    private final Map<Long, PauseRecord> pauses = new LinkedHashMap<>();
    private final Map<Long, PausePartRecord> pauseParts = new LinkedHashMap<>();
    private final Map<Long, AcceptanceRecordRecord> acceptanceRecords = new LinkedHashMap<>();

    public synchronized void clear() {
        cycleIds.set(1);
        recordIds.set(1);
        pauseIds.set(1);
        acceptanceIds.set(1);
        pausePartIds.set(1);
        cycles.clear();
        records.clear();
        pauses.clear();
        pauseParts.clear();
        acceptanceRecords.clear();
    }

    @Override
    public synchronized Optional<RepairCycleRecord> findLatestCycle(long workOrderId) {
        return cycles.values().stream()
                .filter(cycle -> cycle.workOrderId() == workOrderId)
                .max(Comparator.comparingInt(RepairCycleRecord::cycleNo));
    }

    @Override
    public synchronized List<RepairCycleRecord> findCyclesByWorkOrderId(long workOrderId) {
        return cycles.values().stream()
                .filter(cycle -> cycle.workOrderId() == workOrderId)
                .sorted(Comparator.comparingInt(RepairCycleRecord::cycleNo)
                        .thenComparingLong(RepairCycleRecord::id))
                .toList();
    }

    @Override
    public synchronized List<AcceptanceRecordRecord> findAcceptanceRecordsByWorkOrderId(long workOrderId) {
        return acceptanceRecords.values().stream()
                .filter(record -> record.workOrderId() == workOrderId)
                .sorted(Comparator.comparingLong(AcceptanceRecordRecord::id))
                .toList();
    }

    @Override
    public synchronized long insertCycle(long workOrderId, int cycleNo, Instant startedAt,
                                         boolean isRework, Instant createdAt) {
        long id = cycleIds.getAndIncrement();
        cycles.put(id, new RepairCycleRecord(
                id, workOrderId, cycleNo, startedAt, null, 0L, isRework, createdAt));
        return id;
    }

    @Override
    public synchronized int accumulatePauseSeconds(long repairCycleId, long pauseSeconds) {
        RepairCycleRecord cycle = cycles.get(repairCycleId);
        if (cycle == null) {
            return 0;
        }
        cycles.put(repairCycleId, new RepairCycleRecord(
                cycle.id(), cycle.workOrderId(), cycle.cycleNo(), cycle.startedAt(), cycle.endedAt(),
                cycle.pauseSeconds() + pauseSeconds, cycle.isRework(), cycle.createdAt()));
        return 1;
    }

    @Override
    public synchronized int endCycle(long repairCycleId, Instant endedAt) {
        RepairCycleRecord cycle = cycles.get(repairCycleId);
        if (cycle == null || cycle.endedAt() != null) {
            return 0;
        }
        cycles.put(repairCycleId, new RepairCycleRecord(
                cycle.id(), cycle.workOrderId(), cycle.cycleNo(), cycle.startedAt(), endedAt,
                cycle.pauseSeconds(), cycle.isRework(), cycle.createdAt()));
        return 1;
    }

    @Override
    public synchronized long insertAcceptanceRecord(long workOrderId, long repairCycleId, String result,
                                                    String comment, String reworkReason, long acceptedBy,
                                                    Instant acceptedAt, Instant createdAt) {
        long id = acceptanceIds.getAndIncrement();
        acceptanceRecords.put(id, new AcceptanceRecordRecord(
                id, workOrderId, repairCycleId, result, comment, reworkReason,
                acceptedBy, acceptedAt, createdAt));
        return id;
    }

    @Override
    public synchronized Optional<AcceptanceRecordRecord> findAcceptanceRecordByCycle(long repairCycleId) {
        return acceptanceRecords.values().stream()
                .filter(record -> record.repairCycleId() == repairCycleId)
                .findFirst();
    }

    @Override
    public synchronized long insertPause(long workOrderId, String pausedFromStatus, String reason,
                                         String note, Instant startedAt, Instant createdAt,
                                         long issueBaselineMovementId) {
        long id = pauseIds.getAndIncrement();
        pauses.put(id, new PauseRecord(
                id, workOrderId, pausedFromStatus, reason, note, startedAt, null, null,
                issueBaselineMovementId, createdAt));
        return id;
    }

    @Override
    public synchronized long insertPausePart(long pauseId, long partId, BigDecimal requiredQuantity,
                                             Instant createdAt) {
        long id = pausePartIds.getAndIncrement();
        pauseParts.put(id, new PausePartRecord(id, pauseId, partId,
                requiredQuantity == null ? null : requiredQuantity.setScale(2),
                createdAt));
        return id;
    }

    @Override
    public synchronized List<PausePartRecord> findPauseParts(long pauseId) {
        return pauseParts.values().stream()
                .filter(part -> part.pauseId() == pauseId)
                .sorted(Comparator.comparingLong(PausePartRecord::id))
                .toList();
    }

    @Override
    public synchronized Optional<PauseRecord> findOpenPause(long workOrderId) {
        return pauses.values().stream()
                .filter(pause -> pause.workOrderId() == workOrderId && pause.endedAt() == null)
                .max(Comparator.comparingLong(PauseRecord::id));
    }

    @Override
    public synchronized Optional<PauseRecord> findOpenPauseForUpdate(long workOrderId) {
        return findOpenPause(workOrderId);
    }

    @Override
    public synchronized int closePause(long pauseId, Instant endedAt, long durationSeconds) {
        PauseRecord current = pauses.get(pauseId);
        if (current == null || current.endedAt() != null) {
            return 0;
        }
        pauses.put(pauseId, new PauseRecord(
                current.id(), current.workOrderId(), current.pausedFromStatus(), current.reason(),
                current.note(), current.startedAt(), endedAt, durationSeconds,
                current.issueBaselineMovementId(), current.createdAt()));
        return 1;
    }

    @Override
    public synchronized Optional<RepairRecordRecord> findRepairRecordByCycle(long repairCycleId) {
        return records.values().stream()
                .filter(record -> record.repairCycleId() == repairCycleId)
                .findFirst();
    }

    @Override
    public synchronized long insertRepairRecord(long workOrderId, long repairCycleId, String cause,
                                                String measures, String testResult, BigDecimal laborHours,
                                                long submittedBy, Instant submittedAt,
                                                Instant createdAt, Instant updatedAt) {
        long id = recordIds.getAndIncrement();
        records.put(id, new RepairRecordRecord(
                id, workOrderId, repairCycleId, cause, measures, testResult, laborHours,
                submittedBy, submittedAt, createdAt, updatedAt));
        return id;
    }

    @Override
    public synchronized void updateRepairRecord(long repairRecordId, String cause, String measures,
                                                String testResult, BigDecimal laborHours, long submittedBy,
                                                Instant submittedAt, Instant updatedAt) {
        RepairRecordRecord existing = records.get(repairRecordId);
        if (existing == null) {
            return;
        }
        records.put(repairRecordId, new RepairRecordRecord(
                existing.id(), existing.workOrderId(), existing.repairCycleId(),
                cause, measures, testResult, laborHours, submittedBy, submittedAt,
                existing.createdAt(), updatedAt));
    }

    public synchronized void seedCycle(long id, long workOrderId, int cycleNo, Instant startedAt,
                                       Instant endedAt, long pauseSeconds, boolean isRework,
                                       Instant createdAt) {
        cycles.put(id, new RepairCycleRecord(
                id, workOrderId, cycleNo, startedAt, endedAt, pauseSeconds, isRework, createdAt));
        cycleIds.updateAndGet(current -> Math.max(current, id + 1));
    }

    public synchronized List<RepairCycleRecord> allCycles() {
        return List.copyOf(cycles.values());
    }

    public synchronized List<RepairRecordRecord> allRepairRecords() {
        return new ArrayList<>(records.values());
    }

    public synchronized List<PauseRecord> allPauses() {
        return new ArrayList<>(pauses.values());
    }

    public synchronized List<AcceptanceRecordRecord> allAcceptanceRecords() {
        return new ArrayList<>(acceptanceRecords.values());
    }

    @Override
    public synchronized Object snapshot() {
        return new Snapshot(
                cycleIds.get(), recordIds.get(), pauseIds.get(), acceptanceIds.get(), pausePartIds.get(),
                new LinkedHashMap<>(cycles), new LinkedHashMap<>(records),
                new LinkedHashMap<>(pauses), new LinkedHashMap<>(pauseParts),
                new LinkedHashMap<>(acceptanceRecords));
    }

    @Override
    @SuppressWarnings("unchecked")
    public synchronized void restore(Object snapshotState) {
        Snapshot snapshot = (Snapshot) snapshotState;
        cycleIds.set(snapshot.cycleIds());
        recordIds.set(snapshot.recordIds());
        pauseIds.set(snapshot.pauseIds());
        acceptanceIds.set(snapshot.acceptanceIds());
        pausePartIds.set(snapshot.pausePartIds());
        cycles.clear();
        cycles.putAll(snapshot.cycles());
        records.clear();
        records.putAll(snapshot.records());
        pauses.clear();
        pauses.putAll(snapshot.pauses());
        pauseParts.clear();
        pauseParts.putAll(snapshot.pauseParts());
        acceptanceRecords.clear();
        acceptanceRecords.putAll(snapshot.acceptanceRecords());
    }

    private record Snapshot(
            long cycleIds,
            long recordIds,
            long pauseIds,
            long acceptanceIds,
            long pausePartIds,
            Map<Long, RepairCycleRecord> cycles,
            Map<Long, RepairRecordRecord> records,
            Map<Long, PauseRecord> pauses,
            Map<Long, PausePartRecord> pauseParts,
            Map<Long, AcceptanceRecordRecord> acceptanceRecords) {
    }
}
