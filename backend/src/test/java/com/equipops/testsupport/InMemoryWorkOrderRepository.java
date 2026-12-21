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

public class InMemoryWorkOrderRepository implements WorkOrderRepository, TestTransactionalResource {

    private static final Set<String> OPEN_STATUSES = Set.of(
            "pending_dispatch", "assigned", "accepted", "in_progress",
            "paused", "pending_acceptance", "returned");

    private final AtomicLong ids = new AtomicLong(1);
    private final Map<Long, WorkOrderRecord> orders = new LinkedHashMap<>();
    private final Map<Long, AssignmentState> assignments = new LinkedHashMap<>();
    private final Map<String, Integer> sequences = new HashMap<>();
    private final List<StatusHistoryEntry> histories = new ArrayList<>();
    private final Map<Long, String> cancelReasons = new LinkedHashMap<>();

    public synchronized void clear() {
        ids.set(1);
        orders.clear();
        assignments.clear();
        sequences.clear();
        histories.clear();
        cancelReasons.clear();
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
    public synchronized Optional<WorkOrderActionState> findByIdForUpdate(long id) {
        WorkOrderRecord order = orders.get(id);
        if (order == null) {
            return Optional.empty();
        }
        AssignmentState assignment = assignments.getOrDefault(id, defaultAssignment(order.createdAt()));
        return Optional.of(new WorkOrderActionState(
                order.id(), order.orderNo(), order.status(),
                assignment.assignedTo(), assignment.assignedBy(), assignment.assignedAt(),
                assignment.acceptedAt(), assignment.startRepairAt(), assignment.updatedAt(),
                assignment.pausedFromStatus(), assignment.pauseReason(), assignment.pauseNote(),
                assignment.pauseStartedAt(), assignment.pauseEndedAt()));
    }

    @Override
    public synchronized Optional<WorkOrderLifecycleState> findLifecycleForUpdate(long id) {
        WorkOrderRecord order = orders.get(id);
        if (order == null) {
            return Optional.empty();
        }
        AssignmentState assignment = assignments.getOrDefault(id, defaultAssignment(order.createdAt()));
        return Optional.of(new WorkOrderLifecycleState(
                order.id(), order.orderNo(), order.equipmentId(), order.slaClass(), order.status(),
                assignment.assignedTo(), order.reporterId(),
                assignment.submitAcceptanceAt(), assignment.firstSubmittedAt(),
                assignment.acceptedAcceptanceAt(), assignment.closedAt(), assignment.closedBy()));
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
        assignments.put(id, defaultAssignment(workOrder.updatedAt()));
        return id;
    }

    @Override
    public synchronized int updateDispatched(long workOrderId, long technicianId, long assignedBy,
                                             Instant assignedAt, Instant updatedAt) {
        WorkOrderRecord order = orders.get(workOrderId);
        if (order == null || !"pending_dispatch".equals(order.status())) {
            return 0;
        }
        orders.put(workOrderId, withStatus(order, "assigned"));
        AssignmentState current = assignments.getOrDefault(workOrderId, defaultAssignment(updatedAt));
        assignments.put(workOrderId, new AssignmentState(
                technicianId, assignedBy, assignedAt,
                current.acceptedAt(), current.startRepairAt(), updatedAt,
                current.pausedFromStatus(), current.pauseReason(), current.pauseNote(),
                current.pauseStartedAt(), current.pauseEndedAt(),
                current.submitAcceptanceAt(), current.firstSubmittedAt(),
                current.acceptedAcceptanceAt(), current.closedAt(), current.closedBy()));
        return 1;
    }

    @Override
    public synchronized int updateAccepted(long workOrderId, long technicianId,
                                           Instant acceptedAt, Instant updatedAt) {
        WorkOrderRecord order = orders.get(workOrderId);
        AssignmentState current = assignments.get(workOrderId);
        if (order == null || current == null || !"assigned".equals(order.status())
                || current.assignedTo() == null || current.assignedTo() != technicianId) {
            return 0;
        }
        orders.put(workOrderId, withStatus(order, "accepted"));
        Instant effectiveAcceptedAt = current.acceptedAt() == null ? acceptedAt : current.acceptedAt();
        assignments.put(workOrderId, new AssignmentState(
                current.assignedTo(), current.assignedBy(), current.assignedAt(),
                effectiveAcceptedAt, current.startRepairAt(), updatedAt,
                current.pausedFromStatus(), current.pauseReason(), current.pauseNote(),
                current.pauseStartedAt(), current.pauseEndedAt(),
                current.submitAcceptanceAt(), current.firstSubmittedAt(),
                current.acceptedAcceptanceAt(), current.closedAt(), current.closedBy()));
        return 1;
    }

    @Override
    public synchronized int updateStarted(long workOrderId, String fromStatus,
                                          Instant startRepairAt, Instant updatedAt) {
        WorkOrderRecord order = orders.get(workOrderId);
        AssignmentState current = assignments.get(workOrderId);
        if (order == null || current == null || !fromStatus.equals(order.status())) {
            return 0;
        }
        orders.put(workOrderId, withStatus(order, "in_progress"));
        assignments.put(workOrderId, new AssignmentState(
                current.assignedTo(), current.assignedBy(), current.assignedAt(),
                current.acceptedAt(), startRepairAt, updatedAt,
                current.pausedFromStatus(), current.pauseReason(), current.pauseNote(),
                current.pauseStartedAt(), current.pauseEndedAt(),
                current.submitAcceptanceAt(), current.firstSubmittedAt(),
                current.acceptedAcceptanceAt(), current.closedAt(), current.closedBy()));
        return 1;
    }

    @Override
    public synchronized int updatePaused(long workOrderId, String fromStatus, String reason, String note,
                                         Instant pauseStartedAt, Instant updatedAt) {
        WorkOrderRecord order = orders.get(workOrderId);
        AssignmentState current = assignments.get(workOrderId);
        if (order == null || current == null || !fromStatus.equals(order.status())) {
            return 0;
        }
        orders.put(workOrderId, withStatus(order, "paused"));
        assignments.put(workOrderId, new AssignmentState(
                current.assignedTo(), current.assignedBy(), current.assignedAt(),
                current.acceptedAt(), current.startRepairAt(), updatedAt,
                fromStatus, reason, note, pauseStartedAt, null,
                current.submitAcceptanceAt(), current.firstSubmittedAt(),
                current.acceptedAcceptanceAt(), current.closedAt(), current.closedBy()));
        return 1;
    }

    @Override
    public synchronized int updateResumed(long workOrderId, Instant pauseEndedAt,
                                          Instant startRepairAt, Instant updatedAt) {
        WorkOrderRecord order = orders.get(workOrderId);
        AssignmentState current = assignments.get(workOrderId);
        if (order == null || current == null || !"paused".equals(order.status())) {
            return 0;
        }
        orders.put(workOrderId, withStatus(order, "in_progress"));
        assignments.put(workOrderId, new AssignmentState(
                current.assignedTo(), current.assignedBy(), current.assignedAt(),
                current.acceptedAt(), startRepairAt, updatedAt,
                current.pausedFromStatus(), current.pauseReason(), current.pauseNote(),
                current.pauseStartedAt(), pauseEndedAt,
                current.submitAcceptanceAt(), current.firstSubmittedAt(),
                current.acceptedAcceptanceAt(), current.closedAt(), current.closedBy()));
        return 1;
    }

    @Override
    public synchronized int updateSubmittedForAcceptance(long workOrderId, Instant submitAcceptanceAt,
                                                         Instant updatedAt) {
        WorkOrderRecord order = orders.get(workOrderId);
        AssignmentState current = assignments.get(workOrderId);
        if (order == null || current == null || !"in_progress".equals(order.status())) {
            return 0;
        }
        orders.put(workOrderId, withStatus(order, "pending_acceptance"));
        Instant effectiveFirstSubmittedAt =
                current.firstSubmittedAt() == null ? submitAcceptanceAt : current.firstSubmittedAt();
        assignments.put(workOrderId, new AssignmentState(
                current.assignedTo(), current.assignedBy(), current.assignedAt(),
                current.acceptedAt(), current.startRepairAt(), updatedAt,
                current.pausedFromStatus(), current.pauseReason(), current.pauseNote(),
                current.pauseStartedAt(), current.pauseEndedAt(),
                submitAcceptanceAt, effectiveFirstSubmittedAt,
                current.acceptedAcceptanceAt(), current.closedAt(), current.closedBy()));
        return 1;
    }

    @Override
    public synchronized int updateAcceptancePassed(long workOrderId, Instant acceptedAcceptanceAt,
                                                   Instant updatedAt) {
        WorkOrderRecord order = orders.get(workOrderId);
        AssignmentState current = assignments.get(workOrderId);
        if (order == null || current == null || !"pending_acceptance".equals(order.status())) {
            return 0;
        }
        orders.put(workOrderId, withStatus(order, "pending_close"));
        assignments.put(workOrderId, new AssignmentState(
                current.assignedTo(), current.assignedBy(), current.assignedAt(),
                current.acceptedAt(), current.startRepairAt(), updatedAt,
                current.pausedFromStatus(), current.pauseReason(), current.pauseNote(),
                current.pauseStartedAt(), current.pauseEndedAt(),
                current.submitAcceptanceAt(), current.firstSubmittedAt(),
                acceptedAcceptanceAt, current.closedAt(), current.closedBy()));
        return 1;
    }

    @Override
    public synchronized int updateAcceptanceRejected(long workOrderId, Instant acceptedAcceptanceAt,
                                                     Instant updatedAt) {
        WorkOrderRecord order = orders.get(workOrderId);
        AssignmentState current = assignments.get(workOrderId);
        if (order == null || current == null || !"pending_acceptance".equals(order.status())) {
            return 0;
        }
        orders.put(workOrderId, withStatus(order, "returned"));
        assignments.put(workOrderId, new AssignmentState(
                current.assignedTo(), current.assignedBy(), current.assignedAt(),
                current.acceptedAt(), current.startRepairAt(), updatedAt,
                current.pausedFromStatus(), current.pauseReason(), current.pauseNote(),
                current.pauseStartedAt(), current.pauseEndedAt(),
                current.submitAcceptanceAt(), current.firstSubmittedAt(),
                acceptedAcceptanceAt, current.closedAt(), current.closedBy()));
        return 1;
    }

    @Override
    public synchronized int updateClosed(long workOrderId, long closedBy, Instant closedAt,
                                         Instant updatedAt) {
        WorkOrderRecord order = orders.get(workOrderId);
        AssignmentState current = assignments.get(workOrderId);
        if (order == null || current == null || !"pending_close".equals(order.status())) {
            return 0;
        }
        orders.put(workOrderId, withStatus(order, "completed"));
        assignments.put(workOrderId, new AssignmentState(
                current.assignedTo(), current.assignedBy(), current.assignedAt(),
                current.acceptedAt(), current.startRepairAt(), updatedAt,
                current.pausedFromStatus(), current.pauseReason(), current.pauseNote(),
                current.pauseStartedAt(), current.pauseEndedAt(),
                current.submitAcceptanceAt(), current.firstSubmittedAt(),
                current.acceptedAcceptanceAt(), closedAt, closedBy));
        return 1;
    }

    @Override
    public synchronized int updateCancelled(long workOrderId, String fromStatus, String cancelReason,
                                            Instant pauseEndedAt, Instant updatedAt) {
        WorkOrderRecord order = orders.get(workOrderId);
        AssignmentState current = assignments.get(workOrderId);
        if (order == null || current == null || !order.status().equals(fromStatus)) {
            return 0;
        }
        orders.put(workOrderId, withStatus(order, "cancelled"));
        cancelReasons.put(workOrderId, cancelReason);
        assignments.put(workOrderId, new AssignmentState(
                current.assignedTo(), current.assignedBy(), current.assignedAt(),
                current.acceptedAt(), current.startRepairAt(), updatedAt,
                current.pausedFromStatus(), current.pauseReason(), current.pauseNote(),
                current.pauseStartedAt(),
                pauseEndedAt == null ? current.pauseEndedAt() : pauseEndedAt,
                current.submitAcceptanceAt(), current.firstSubmittedAt(),
                current.acceptedAcceptanceAt(), current.closedAt(), current.closedBy()));
        return 1;
    }

    public synchronized String cancelReason(long workOrderId) {
        return cancelReasons.get(workOrderId);
    }

    @Override
    public synchronized void insertInitialStatusHistory(long workOrderId, String toStatus,
                                                        Long operatorId, Instant enteredAt) {
        histories.add(new StatusHistoryEntry(workOrderId, null, toStatus, operatorId, enteredAt, null));
    }

    @Override
    public synchronized void closeCurrentStatusHistory(long workOrderId, Instant leftAt) {
        List<Integer> matching = new ArrayList<>();
        for (int i = 0; i < histories.size(); i++) {
            StatusHistoryEntry entry = histories.get(i);
            if (entry.workOrderId() == workOrderId
                    && entry.leftAt() == null
                    && !entry.enteredAt().isAfter(leftAt)) {
                matching.add(i);
            }
        }
        if (matching.size() != 1) {
            throw new IllegalStateException("关闭状态历史必须恰好更新 1 行: work_order_id="
                    + workOrderId + ", updated=" + matching.size() + ", left_at=" + leftAt);
        }
        int i = matching.getFirst();
        StatusHistoryEntry entry = histories.get(i);
        histories.set(i, new StatusHistoryEntry(
                entry.workOrderId(), entry.fromStatus(), entry.toStatus(),
                entry.operatorId(), entry.enteredAt(), leftAt));
    }

    @Override
    public synchronized void insertStatusHistory(long workOrderId, String fromStatus, String toStatus,
                                                 Long operatorId, Instant enteredAt) {
        histories.add(new StatusHistoryEntry(workOrderId, fromStatus, toStatus, operatorId, enteredAt, null));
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

    @Override
    public synchronized Object snapshot() {
        return new Snapshot(
                ids.get(),
                new LinkedHashMap<>(orders),
                new LinkedHashMap<>(assignments),
                new HashMap<>(sequences),
                new ArrayList<>(histories),
                new LinkedHashMap<>(cancelReasons));
    }

    @Override
    @SuppressWarnings("unchecked")
    public synchronized void restore(Object snapshotState) {
        Snapshot snapshot = (Snapshot) snapshotState;
        ids.set(snapshot.ids());
        orders.clear();
        orders.putAll(snapshot.orders());
        assignments.clear();
        assignments.putAll(snapshot.assignments());
        sequences.clear();
        sequences.putAll(snapshot.sequences());
        histories.clear();
        histories.addAll(snapshot.histories());
        cancelReasons.clear();
        cancelReasons.putAll(snapshot.cancelReasons());
    }

    private record Snapshot(
            long ids,
            Map<Long, WorkOrderRecord> orders,
            Map<Long, AssignmentState> assignments,
            Map<String, Integer> sequences,
            List<StatusHistoryEntry> histories,
            Map<Long, String> cancelReasons) {
    }

    public synchronized void seedExistingOrder(WorkOrderRecord order) {
        orders.put(order.id(), order);
        assignments.putIfAbsent(order.id(), defaultAssignment(order.createdAt()));
        ids.updateAndGet(current -> Math.max(current, order.id() + 1));
    }

    public synchronized void seedActionState(long workOrderId, Long assignedTo, Long assignedBy,
                                             Instant assignedAt, Instant acceptedAt, Instant updatedAt) {
        seedActionState(workOrderId, assignedTo, assignedBy, assignedAt, acceptedAt, null, updatedAt);
    }

    public synchronized void seedActionState(long workOrderId, Long assignedTo, Long assignedBy,
                                             Instant assignedAt, Instant acceptedAt,
                                             Instant startRepairAt, Instant updatedAt) {
        assignments.put(workOrderId, new AssignmentState(
                assignedTo, assignedBy, assignedAt, acceptedAt, startRepairAt, updatedAt,
                null, null, null, null, null, null, null, null, null, null));
    }

    public synchronized void seedFullActionState(long workOrderId, Long assignedTo, Long assignedBy,
                                                 Instant assignedAt, Instant acceptedAt,
                                                 Instant startRepairAt, Instant submitAcceptanceAt,
                                                 Instant firstSubmittedAt, Instant acceptedAcceptanceAt,
                                                 Instant closedAt, Long closedBy, Instant updatedAt) {
        assignments.put(workOrderId, new AssignmentState(
                assignedTo, assignedBy, assignedAt, acceptedAt, startRepairAt, updatedAt,
                null, null, null, null, null,
                submitAcceptanceAt, firstSubmittedAt, acceptedAcceptanceAt, closedAt, closedBy));
    }

    public synchronized void seedCancelReason(long workOrderId, String cancelReason) {
        cancelReasons.put(workOrderId, cancelReason);
    }

    private static AssignmentState defaultAssignment(Instant updatedAt) {
        return new AssignmentState(null, null, null, null, null, updatedAt,
                null, null, null, null, null, null, null, null, null, null);
    }

    private static WorkOrderRecord withStatus(WorkOrderRecord order, String status) {
        return new WorkOrderRecord(
                order.id(), order.orderNo(), order.equipmentId(), order.equipmentType(), order.slaClass(),
                order.sourceType(), order.faultTypeCode(), order.sourceFaultCode(), order.priority(),
                status, order.title(), order.description(), order.isDowntime(), order.reporterId(),
                order.createdAt());
    }

    private record AssignmentState(Long assignedTo, Long assignedBy, Instant assignedAt,
                                   Instant acceptedAt, Instant startRepairAt, Instant updatedAt,
                                   String pausedFromStatus, String pauseReason, String pauseNote,
                                   Instant pauseStartedAt, Instant pauseEndedAt,
                                   Instant submitAcceptanceAt, Instant firstSubmittedAt,
                                   Instant acceptedAcceptanceAt, Instant closedAt, Long closedBy) {
    }

    public record StatusHistoryEntry(long workOrderId, String fromStatus, String toStatus,
                                     Long operatorId, Instant enteredAt, Instant leftAt) {

        public StatusHistoryEntry(long workOrderId, String toStatus, Long operatorId, Instant enteredAt) {
            this(workOrderId, null, toStatus, operatorId, enteredAt, null);
        }
    }
}
