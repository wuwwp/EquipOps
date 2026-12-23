package com.equipops.testsupport;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import com.equipops.inventory.InventoryRepository;

public class InMemoryInventoryRepository implements InventoryRepository, TestTransactionalResource {

    private final AtomicLong partIds = new AtomicLong(1);
    private final AtomicLong reservationIds = new AtomicLong(1);
    private final AtomicLong movementIds = new AtomicLong(1);
    private final Map<Long, SparePartRecord> parts = new LinkedHashMap<>();
    private final Map<Long, ReservationRecord> reservations = new LinkedHashMap<>();
    private final List<StockMovementRecord> movements = new ArrayList<>();
    private final Map<Long, WorkOrderScopeRecord> workOrderScopes = new HashMap<>();
    private final Map<Long, CancelledWorkOrderInfo> cancelledWorkOrders = new HashMap<>();

    public synchronized void clear() {
        partIds.set(1);
        reservationIds.set(1);
        movementIds.set(1);
        parts.clear();
        reservations.clear();
        movements.clear();
        workOrderScopes.clear();
        cancelledWorkOrders.clear();
    }

    public synchronized void registerCancelledWorkOrder(long workOrderId, String orderNo, Instant cancelledAt) {
        cancelledWorkOrders.put(workOrderId, new CancelledWorkOrderInfo(orderNo, cancelledAt));
    }

    public synchronized long addSparePart(String partCode, String name, String unit,
                                          BigDecimal onHand, BigDecimal safetyStock,
                                          String currency, BigDecimal unitPrice,
                                          Instant createdAt, Instant updatedAt) {
        return addSparePart(partCode, name, null, unit, "备件库",
                onHand, scale2(BigDecimal.ZERO), scale2(BigDecimal.ZERO), scale2(BigDecimal.ZERO),
                safetyStock, currency, unitPrice, createdAt, updatedAt);
    }

    public synchronized long addSparePart(String partCode, String name, String specification, String unit,
                                          String warehouse, BigDecimal onHand, BigDecimal reserved,
                                          BigDecimal issued, BigDecimal returned, BigDecimal safetyStock,
                                          String currency, BigDecimal unitPrice,
                                          Instant createdAt, Instant updatedAt) {
        long id = partIds.getAndIncrement();
        BigDecimal onHandValue = scale2(onHand);
        BigDecimal reservedValue = scale2(reserved);
        parts.put(id, new SparePartRecord(
                id, partCode, name, specification, unit, warehouse,
                onHandValue, reservedValue, onHandValue.subtract(reservedValue),
                scale2(issued), scale2(returned), scale2(safetyStock),
                currency, unitPrice == null ? null : scale2(unitPrice), createdAt, updatedAt));
        return id;
    }

    public synchronized void addWorkOrderScope(long workOrderId, Long assignedTo, Long reporterId,
                                               long equipmentId, String workshop) {
        workOrderScopes.put(workOrderId, new WorkOrderScopeRecord(
                workOrderId, assignedTo, reporterId, equipmentId, workshop));
    }

    @Override
    public synchronized Optional<SparePartRecord> findSparePartById(long id) {
        return Optional.ofNullable(parts.get(id));
    }

    @Override
    public synchronized Optional<SparePartRecord> lockSparePartById(long id) {
        return Optional.ofNullable(parts.get(id));
    }

    @Override
    public synchronized List<SparePartRecord> findSpareParts(int page, int size) {
        List<SparePartRecord> sorted = parts.values().stream()
                .sorted(Comparator
                        .comparing(SparePartRecord::createdAt, Comparator.nullsLast(Comparator.reverseOrder()))
                        .thenComparingLong(SparePartRecord::id))
                .toList();
        int from = Math.min(sorted.size(), (page - 1) * size);
        int to = Math.min(sorted.size(), from + size);
        return List.copyOf(sorted.subList(from, to));
    }

    @Override
    public synchronized long countSpareParts() {
        return parts.size();
    }

    @Override
    public synchronized int incrementOnHand(long partId, BigDecimal quantity, Instant updatedAt) {
        SparePartRecord current = parts.get(partId);
        if (current == null) {
            return 0;
        }
        BigDecimal onHand = current.onHandQuantity().add(quantity).setScale(2, RoundingMode.UNNECESSARY);
        parts.put(partId, withStock(current, onHand, current.reservedQuantity(), updatedAt));
        return 1;
    }

    @Override
    public synchronized int reserveQuantity(long partId, BigDecimal quantity, Instant updatedAt) {
        SparePartRecord current = parts.get(partId);
        if (current == null) {
            return 0;
        }
        BigDecimal available = current.onHandQuantity().subtract(current.reservedQuantity());
        if (available.compareTo(quantity) < 0) {
            return 0;
        }
        BigDecimal reserved = current.reservedQuantity().add(quantity)
                .setScale(2, RoundingMode.UNNECESSARY);
        parts.put(partId, withStock(current, current.onHandQuantity(), reserved, updatedAt));
        return 1;
    }

    @Override
    public synchronized long insertStockMovement(long partId, Long workOrderId, Long reservationId,
                                                 String type, BigDecimal quantity, long operatorId,
                                                 String note, Instant createdAt) {
        long id = movementIds.getAndIncrement();
        movements.add(new StockMovementRecord(
                id, partId, workOrderId, reservationId, type, scale2(quantity),
                operatorId, note, createdAt));
        return id;
    }

    @Override
    public synchronized long insertReservation(long workOrderId, long partId, BigDecimal quantity,
                                               long createdBy, Instant createdAt, Instant updatedAt) {
        SparePartRecord part = parts.get(partId);
        if (part == null) {
            throw new IllegalStateException("Spare part not found: " + partId);
        }
        long id = reservationIds.getAndIncrement();
        reservations.put(id, new ReservationRecord(
                id, workOrderId, partId, part.partCode(), part.name(), part.unit(),
                scale2(quantity), scale2(BigDecimal.ZERO), scale2(BigDecimal.ZERO), scale2(BigDecimal.ZERO),
                "active", createdBy, createdAt, updatedAt, part.unitPrice(), part.currency()));
        return id;
    }

    @Override
    public synchronized List<StockMovementRecord> findMovementsByPartId(long partId, int page, int size) {
        List<StockMovementRecord> sorted = movements.stream()
                .filter(movement -> movement.partId() == partId)
                .sorted(Comparator
                        .comparing(StockMovementRecord::createdAt,
                                Comparator.nullsLast(Comparator.reverseOrder()))
                        .thenComparing(Comparator.comparingLong(StockMovementRecord::id).reversed()))
                .toList();
        int from = Math.min(sorted.size(), (page - 1) * size);
        int to = Math.min(sorted.size(), from + size);
        return List.copyOf(sorted.subList(from, to));
    }

    @Override
    public synchronized List<StockMovementRecord> findAllMovementsByPartId(long partId) {
        return movements.stream()
                .filter(movement -> movement.partId() == partId)
                .sorted(Comparator.comparingLong(StockMovementRecord::id))
                .toList();
    }

    @Override
    public synchronized List<StockMovementRecord> findMovementsByNoteForUpdate(long partId, String note) {
        return movements.stream()
                .filter(movement -> movement.partId() == partId
                        && java.util.Objects.equals(note, movement.note()))
                .sorted(Comparator.comparingLong(StockMovementRecord::id))
                .toList();
    }

    @Override
    public synchronized long countMovementsByPartId(long partId) {
        return movements.stream().filter(movement -> movement.partId() == partId).count();
    }

    @Override
    public synchronized List<ReservationRecord> findReservationsByPartId(long partId) {
        return reservations.values().stream()
                .filter(reservation -> reservation.partId() == partId)
                .sorted(Comparator.comparingLong(ReservationRecord::id))
                .toList();
    }

    @Override
    public synchronized List<ReservationRecord> findReservationsByWorkOrderId(long workOrderId) {
        return reservations.values().stream()
                .filter(reservation -> reservation.workOrderId() == workOrderId)
                .sorted(Comparator.comparingLong(ReservationRecord::id))
                .toList();
    }

    @Override
    public synchronized List<ReservationRecord> lockReservationsByWorkOrderId(long workOrderId) {
        return reservations.values().stream()
                .filter(reservation -> reservation.workOrderId() == workOrderId)
                .filter(reservation -> "active".equals(reservation.status())
                        || "partially_issued".equals(reservation.status())
                        || "issued".equals(reservation.status())
                        || "released".equals(reservation.status()))
                .sorted(Comparator.comparingLong(ReservationRecord::id))
                .toList();
    }

    @Override
    public synchronized List<StockMovementRecord> findMovementsByWorkOrderId(long workOrderId) {
        return movements.stream()
                .filter(movement -> movement.workOrderId() != null && movement.workOrderId() == workOrderId)
                .sorted(Comparator.comparingLong(StockMovementRecord::id))
                .toList();
    }

    @Override
    public synchronized long findLatestIssueMovementId(long workOrderId) {
        return movements.stream()
                .filter(movement -> movement.workOrderId() != null
                        && movement.workOrderId() == workOrderId
                        && "issue".equals(movement.type()))
                .mapToLong(StockMovementRecord::id)
                .max()
                .orElse(0L);
    }

    @Override
    public synchronized boolean hasActiveReservationForWorkOrder(long workOrderId) {
        return reservations.values().stream()
                .anyMatch(reservation -> reservation.workOrderId() == workOrderId
                        && ("active".equals(reservation.status())
                        || "partially_issued".equals(reservation.status())));
    }

    @Override
    public synchronized List<PendingReturnRecord> findPendingReturns(int page, int size) {
        List<PendingReturnRecord> sorted = pendingReturns();
        int from = Math.min(sorted.size(), (page - 1) * size);
        int to = Math.min(sorted.size(), from + size);
        return List.copyOf(sorted.subList(from, to));
    }

    @Override
    public synchronized long countPendingReturns() {
        return pendingReturns().size();
    }

    private List<PendingReturnRecord> pendingReturns() {
        return reservations.values().stream()
                .filter(reservation -> cancelledWorkOrders.containsKey(reservation.workOrderId()))
                .filter(reservation -> reservation.issuedQuantity()
                        .subtract(reservation.returnedQuantity()).signum() > 0)
                .sorted(Comparator
                        .comparing((ReservationRecord reservation) -> cancelledWorkOrders
                                .get(reservation.workOrderId()).cancelledAt(),
                                Comparator.nullsLast(Comparator.reverseOrder()))
                        .thenComparingLong(ReservationRecord::id))
                .map(reservation -> {
                    CancelledWorkOrderInfo info = cancelledWorkOrders.get(reservation.workOrderId());
                    return new PendingReturnRecord(
                            reservation.id(), reservation.workOrderId(), info.orderNo(), info.cancelledAt(),
                            reservation.partId(), reservation.partCode(), reservation.name(), reservation.unit(),
                            reservation.issuedQuantity(), reservation.returnedQuantity(),
                            reservation.issuedQuantity().subtract(reservation.returnedQuantity()));
                })
                .toList();
    }

    @Override
    public synchronized Optional<WorkOrderScopeRecord> findWorkOrderScope(long workOrderId) {
        return Optional.ofNullable(workOrderScopes.get(workOrderId));
    }

    @Override
    public synchronized Optional<ReservationRecord> findReservationById(long id) {
        return Optional.ofNullable(reservations.get(id));
    }

    @Override
    public synchronized Optional<ReservationRecord> lockReservationById(long id) {
        return Optional.ofNullable(reservations.get(id));
    }

    @Override
    public synchronized int issueReservation(long reservationId, BigDecimal quantity, Instant updatedAt) {
        ReservationRecord current = reservations.get(reservationId);
        if (current == null
                || !("active".equals(current.status()) || "partially_issued".equals(current.status()))) {
            return 0;
        }
        BigDecimal remaining = current.quantity()
                .subtract(current.issuedQuantity())
                .subtract(current.releasedQuantity());
        if (remaining.compareTo(quantity) < 0) {
            return 0;
        }
        BigDecimal issued = current.issuedQuantity().add(quantity).setScale(2, RoundingMode.UNNECESSARY);
        String status = issued.add(current.releasedQuantity()).compareTo(current.quantity()) == 0
                ? "issued" : "partially_issued";
        reservations.put(reservationId, withReservation(
                current, issued, current.returnedQuantity(), current.releasedQuantity(), status, updatedAt));
        return 1;
    }

    @Override
    public synchronized int issueStock(long partId, BigDecimal quantity, Instant updatedAt) {
        SparePartRecord current = parts.get(partId);
        if (current == null || current.onHandQuantity().compareTo(quantity) < 0) {
            return 0;
        }
        BigDecimal onHand = current.onHandQuantity().subtract(quantity).setScale(2, RoundingMode.UNNECESSARY);
        BigDecimal reserved = current.reservedQuantity().subtract(quantity).setScale(2, RoundingMode.UNNECESSARY);
        BigDecimal issued = current.issuedQuantity().add(quantity).setScale(2, RoundingMode.UNNECESSARY);
        parts.put(partId, withStock(current, onHand, reserved, issued,
                current.returnedQuantity(), updatedAt));
        return 1;
    }

    @Override
    public synchronized int returnReservation(long reservationId, BigDecimal quantity,
                                              BigDecimal releaseRemaining, Instant updatedAt) {
        ReservationRecord current = reservations.get(reservationId);
        if (current == null
                || !("issued".equals(current.status())
                        || "partially_issued".equals(current.status())
                        || "released".equals(current.status()))
                || current.issuedQuantity().signum() <= 0
                || current.issuedQuantity().subtract(current.returnedQuantity()).compareTo(quantity) < 0) {
            return 0;
        }
        BigDecimal returned = current.returnedQuantity().add(quantity).setScale(2, RoundingMode.UNNECESSARY);
        BigDecimal released = current.releasedQuantity().add(releaseRemaining)
                .setScale(2, RoundingMode.UNNECESSARY);
        String status = returned.compareTo(current.issuedQuantity()) == 0
                ? "returned" : current.status();
        reservations.put(reservationId, withReservation(
                current, current.issuedQuantity(), returned, released, status, updatedAt));
        return 1;
    }

    @Override
    public synchronized int returnStock(long partId, BigDecimal quantity, BigDecimal reservedRelease,
                                        Instant updatedAt) {
        SparePartRecord current = parts.get(partId);
        if (current == null
                || current.returnedQuantity().add(quantity).compareTo(current.issuedQuantity()) > 0
                || current.reservedQuantity().compareTo(reservedRelease) < 0) {
            return 0;
        }
        BigDecimal onHand = current.onHandQuantity().add(quantity).setScale(2, RoundingMode.UNNECESSARY);
        BigDecimal reserved = current.reservedQuantity().subtract(reservedRelease)
                .setScale(2, RoundingMode.UNNECESSARY);
        BigDecimal returned = current.returnedQuantity().add(quantity).setScale(2, RoundingMode.UNNECESSARY);
        parts.put(partId, withStock(current, onHand, reserved, current.issuedQuantity(), returned, updatedAt));
        return 1;
    }

    @Override
    public synchronized int releaseReservation(long reservationId, BigDecimal remainingQuantity,
                                               Instant updatedAt) {
        ReservationRecord current = reservations.get(reservationId);
        if (current == null
                || !("active".equals(current.status()) || "partially_issued".equals(current.status()))) {
            return 0;
        }
        BigDecimal remaining = current.quantity()
                .subtract(current.issuedQuantity())
                .subtract(current.releasedQuantity());
        if (remaining.compareTo(remainingQuantity) != 0) {
            return 0;
        }
        BigDecimal released = current.releasedQuantity().add(remainingQuantity)
                .setScale(2, RoundingMode.UNNECESSARY);
        reservations.put(reservationId, withReservation(
                current, current.issuedQuantity(), current.returnedQuantity(), released, "released", updatedAt));
        return 1;
    }

    @Override
    public synchronized int reduceReserved(long partId, BigDecimal quantity, Instant updatedAt) {
        SparePartRecord current = parts.get(partId);
        if (current == null || current.reservedQuantity().compareTo(quantity) < 0) {
            return 0;
        }
        BigDecimal reserved = current.reservedQuantity().subtract(quantity)
                .setScale(2, RoundingMode.UNNECESSARY);
        parts.put(partId, withStock(current, current.onHandQuantity(), reserved,
                current.issuedQuantity(), current.returnedQuantity(), updatedAt));
        return 1;
    }

    public synchronized List<ReservationRecord> allReservations() {
        return List.copyOf(reservations.values());
    }

    public synchronized List<StockMovementRecord> allMovements() {
        return List.copyOf(movements);
    }

    public synchronized void setSparePartQuantities(long partId, BigDecimal onHand, BigDecimal reserved,
                                                    BigDecimal issued, BigDecimal returned, Instant updatedAt) {
        SparePartRecord current = parts.get(partId);
        if (current == null) {
            throw new IllegalArgumentException("Spare part not found: " + partId);
        }
        parts.put(partId, withStock(current, scale2(onHand), scale2(reserved), issued, returned, updatedAt));
    }

    public synchronized void setReservationProgress(long reservationId, BigDecimal issued, BigDecimal released,
                                                    BigDecimal returned, String status, Instant updatedAt) {
        ReservationRecord current = reservations.get(reservationId);
        if (current == null) {
            throw new IllegalArgumentException("Reservation not found: " + reservationId);
        }
        reservations.put(reservationId,
                withReservation(current, issued, returned, released, status, updatedAt));
    }

    @Override
    public synchronized Object snapshot() {
        return new Snapshot(
                partIds.get(), reservationIds.get(), movementIds.get(),
                new LinkedHashMap<>(parts), new LinkedHashMap<>(reservations),
                new ArrayList<>(movements), new HashMap<>(workOrderScopes),
                new HashMap<>(cancelledWorkOrders));
    }

    @Override
    @SuppressWarnings("unchecked")
    public synchronized void restore(Object snapshotState) {
        Snapshot snapshot = (Snapshot) snapshotState;
        partIds.set(snapshot.partIds());
        reservationIds.set(snapshot.reservationIds());
        movementIds.set(snapshot.movementIds());
        parts.clear();
        parts.putAll(snapshot.parts());
        reservations.clear();
        reservations.putAll(snapshot.reservations());
        movements.clear();
        movements.addAll(snapshot.movements());
        workOrderScopes.clear();
        workOrderScopes.putAll(snapshot.workOrderScopes());
        cancelledWorkOrders.clear();
        cancelledWorkOrders.putAll(snapshot.cancelledWorkOrders());
    }

    private record CancelledWorkOrderInfo(String orderNo, Instant cancelledAt) {
    }

    private record Snapshot(
            long partIds,
            long reservationIds,
            long movementIds,
            Map<Long, SparePartRecord> parts,
            Map<Long, ReservationRecord> reservations,
            List<StockMovementRecord> movements,
            Map<Long, WorkOrderScopeRecord> workOrderScopes,
            Map<Long, CancelledWorkOrderInfo> cancelledWorkOrders) {
    }

    private static SparePartRecord withStock(SparePartRecord current, BigDecimal onHand,
                                             BigDecimal reserved, Instant updatedAt) {
        return withStock(current, onHand, reserved, current.issuedQuantity(),
                current.returnedQuantity(), updatedAt);
    }

    private static SparePartRecord withStock(SparePartRecord current, BigDecimal onHand,
                                             BigDecimal reserved, BigDecimal issued,
                                             BigDecimal returned, Instant updatedAt) {
        return new SparePartRecord(
                current.id(), current.partCode(), current.name(), current.specification(),
                current.unit(), current.warehouse(), onHand, reserved, onHand.subtract(reserved),
                scale2(issued), scale2(returned), current.safetyStock(),
                current.currency(), current.unitPrice(), current.createdAt(), updatedAt);
    }

    private static ReservationRecord withReservation(ReservationRecord current, BigDecimal issued,
                                                     BigDecimal returned, BigDecimal released,
                                                     String status, Instant updatedAt) {
        return new ReservationRecord(
                current.id(), current.workOrderId(), current.partId(), current.partCode(), current.name(),
                current.unit(), current.quantity(), scale2(issued), scale2(released), scale2(returned),
                status, current.createdBy(), current.createdAt(), updatedAt,
                current.unitPrice(), current.currency());
    }

    private static BigDecimal scale2(BigDecimal value) {
        return value == null ? null : value.setScale(2, RoundingMode.UNNECESSARY);
    }
}
