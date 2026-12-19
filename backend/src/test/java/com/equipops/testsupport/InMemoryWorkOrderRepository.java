package com.equipops.testsupport;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import com.equipops.workorder.DuplicateDedupKeyException;
import com.equipops.workorder.WorkOrderRepository;

public class InMemoryWorkOrderRepository implements WorkOrderRepository {

    private static final Set<String> OPEN_STATUSES = Set.of(
            "pending_dispatch", "assigned", "accepted", "in_progress",
            "paused", "pending_acceptance", "returned");

    private final AtomicLong ids = new AtomicLong(1);
    private final Map<Long, WorkOrderRecord> orders = new LinkedHashMap<>();
    private final Map<String, Integer> sequences = new HashMap<>();
    private final List<StatusHistoryEntry> histories = new ArrayList<>();

    public synchronized void clear() {
        ids.set(1);
        orders.clear();
        sequences.clear();
        histories.clear();
    }

    @Override
    public synchronized Optional<WorkOrderRecord> findOpenByDedupKeyForUpdate(long equipmentId, String faultTypeCode) {
        return orders.values().stream()
                .filter(order -> order.equipmentId() == equipmentId
                        && order.faultTypeCode().equals(faultTypeCode)
                        && OPEN_STATUSES.contains(order.status()))
                .min(java.util.Comparator.comparingLong(WorkOrderRecord::id));
    }

    @Override
    public synchronized Optional<WorkOrderRecord> findById(long id) {
        return Optional.ofNullable(orders.get(id));
    }

    @Override
    public synchronized long insert(NewWorkOrder workOrder) {
        String dedupKey = workOrder.equipmentId() + ":" + workOrder.faultTypeCode();
        if (OPEN_STATUSES.contains(workOrder.status())) {
            boolean duplicate = orders.values().stream()
                    .anyMatch(order -> OPEN_STATUSES.contains(order.status())
                            && (order.equipmentId() + ":" + order.faultTypeCode()).equals(dedupKey));
            if (duplicate) {
                throw new DuplicateDedupKeyException(new IllegalStateException("duplicate active_dedup_key"));
            }
        }
        long id = ids.getAndIncrement();
        orders.put(id, new WorkOrderRecord(
                id,
                workOrder.orderNo(),
                workOrder.equipmentId(),
                workOrder.equipmentType(),
                workOrder.slaClass(),
                workOrder.sourceType(),
                workOrder.faultTypeCode(),
                workOrder.sourceFaultCode(),
                workOrder.priority(),
                workOrder.status(),
                workOrder.title(),
                workOrder.description(),
                workOrder.isDowntime(),
                workOrder.reporterId(),
                workOrder.createdAt()));
        return id;
    }

    @Override
    public synchronized void insertInitialStatusHistory(long workOrderId, String toStatus,
                                                        Long operatorId, Instant enteredAt) {
        histories.add(new StatusHistoryEntry(workOrderId, toStatus, operatorId, enteredAt));
    }

    @Override
    public synchronized int nextOrderNoSequence(String bizDate) {
        return sequences.merge(bizDate, 1, Integer::sum);
    }

    public synchronized List<WorkOrderRecord> allOrders() {
        return List.copyOf(orders.values());
    }

    public synchronized List<StatusHistoryEntry> statusHistory() {
        return List.copyOf(histories);
    }

    public synchronized int sequenceFor(String bizDate) {
        return sequences.getOrDefault(bizDate, 0);
    }

    public synchronized void seedExistingOrder(WorkOrderRecord order) {
        orders.put(order.id(), order);
        ids.updateAndGet(current -> Math.max(current, order.id() + 1));
    }

    public record StatusHistoryEntry(long workOrderId, String toStatus, Long operatorId, Instant enteredAt) {
    }
}
