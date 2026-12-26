package com.equipops.testsupport;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import com.equipops.catalog.CatalogRepository.EquipmentRecord;
import com.equipops.permit.PermitRepository;
import com.equipops.workorder.WorkOrderRepository.WorkOrderActionState;
import com.equipops.workorder.WorkOrderRepository.WorkOrderRecord;

public class InMemoryPermitRepository implements PermitRepository, TestTransactionalResource {

    private final InMemoryWorkOrderRepository workOrderRepository;
    private final InMemoryCatalogRepository catalogRepository;
    private final AtomicLong permitIds = new AtomicLong(1);
    private final AtomicLong checkIds = new AtomicLong(1);
    private final Map<Long, PermitRecord> permits = new LinkedHashMap<>();
    private final Map<Long, List<PermitCheckRecord>> checksByPermit = new HashMap<>();

    public InMemoryPermitRepository(InMemoryWorkOrderRepository workOrderRepository,
                                    InMemoryCatalogRepository catalogRepository) {
        this.workOrderRepository = workOrderRepository;
        this.catalogRepository = catalogRepository;
    }

    public synchronized void clear() {
        permitIds.set(1);
        checkIds.set(1);
        permits.clear();
        checksByPermit.clear();
    }

    @Override
    public synchronized Optional<WorkOrderLockRecord> lockWorkOrder(long workOrderId) {
        WorkOrderRecord order = workOrderRepository.findById(workOrderId).orElse(null);
        if (order == null) {
            return Optional.empty();
        }
        WorkOrderActionState state = workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow();
        return Optional.of(new WorkOrderLockRecord(
                order.id(), order.orderNo(), order.status(), state.assignedTo(), order.slaClass()));
    }

    @Override
    public synchronized Optional<WorkOrderScopeRecord> findWorkOrderScope(long workOrderId) {
        WorkOrderRecord order = workOrderRepository.findById(workOrderId).orElse(null);
        if (order == null) {
            return Optional.empty();
        }
        WorkOrderActionState state = workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow();
        String workshop = catalogRepository.findEquipmentById(order.equipmentId())
                .map(EquipmentRecord::workshop)
                .orElse(null);
        return Optional.of(new WorkOrderScopeRecord(
                order.id(), order.orderNo(), order.status(), state.assignedTo(),
                order.reporterId(), order.slaClass(), workshop));
    }

    @Override
    public synchronized Optional<String> findWorkOrderSlaClass(long workOrderId) {
        return workOrderRepository.findById(workOrderId).map(WorkOrderRecord::slaClass);
    }

    @Override
    public synchronized Optional<PermitRecord> findLatestPermit(long workOrderId) {
        return permits.values().stream()
                .filter(permit -> permit.workOrderId() == workOrderId)
                .max(Comparator.comparingInt(PermitRecord::version))
                .map(this::withChecks);
    }

    @Override
    public synchronized List<PermitRecord> findAllPermits(long workOrderId) {
        return permits.values().stream()
                .filter(permit -> permit.workOrderId() == workOrderId)
                .sorted(Comparator.comparingInt(PermitRecord::version))
                .map(this::withChecks)
                .toList();
    }

    @Override
    public synchronized long insertPermit(long workOrderId, int version, String riskLevel, String result,
                                          Instant evaluatedAt, Long createdBy, Instant createdAt,
                                          Instant validFrom, Instant validUntil) {
        long id = permitIds.getAndIncrement();
        permits.put(id, new PermitRecord(
                id, workOrderId, version, riskLevel, result, evaluatedAt, createdBy, createdAt,
                validFrom, validUntil, List.of()));
        checksByPermit.put(id, new ArrayList<>());
        return id;
    }

    @Override
    public synchronized long insertPermitCheck(long permitId, NewPermitCheck check) {
        long id = checkIds.getAndIncrement();
        PermitCheckRecord record = new PermitCheckRecord(
                id, permitId, check.checkCode(), check.checkType(), check.required(),
                check.status(), check.evidence(),
                check.submittedBy(), check.submittedAt(),
                check.reviewedBy(), check.reviewedAt(), check.reviewComment(),
                check.createdAt(), check.updatedAt());
        checksByPermit.computeIfAbsent(permitId, ignored -> new ArrayList<>()).add(record);
        return id;
    }

    public synchronized List<PermitRecord> allPermits() {
        return permits.values().stream().map(this::withChecks).toList();
    }

    private PermitRecord withChecks(PermitRecord permit) {
        List<PermitCheckRecord> checks = List.copyOf(
                checksByPermit.getOrDefault(permit.id(), List.of()));
        return new PermitRecord(
                permit.id(), permit.workOrderId(), permit.version(), permit.riskLevel(),
                permit.result(), permit.evaluatedAt(), permit.createdBy(), permit.createdAt(),
                permit.validFrom(), permit.validUntil(), checks);
    }

    @Override
    public synchronized Object snapshot() {
        Map<Long, List<PermitCheckRecord>> checkCopy = new LinkedHashMap<>();
        checksByPermit.forEach((key, value) -> checkCopy.put(key, new ArrayList<>(value)));
        return new Snapshot(permitIds.get(), checkIds.get(),
                new LinkedHashMap<>(permits), checkCopy);
    }

    @Override
    @SuppressWarnings("unchecked")
    public synchronized void restore(Object snapshotState) {
        Snapshot snapshot = (Snapshot) snapshotState;
        permitIds.set(snapshot.permitIds());
        checkIds.set(snapshot.checkIds());
        permits.clear();
        permits.putAll(snapshot.permits());
        checksByPermit.clear();
        snapshot.checksByPermit().forEach(
                (key, value) -> checksByPermit.put(key, new ArrayList<>(value)));
    }

    private record Snapshot(
            long permitIds,
            long checkIds,
            Map<Long, PermitRecord> permits,
            Map<Long, List<PermitCheckRecord>> checksByPermit) {
    }
}
