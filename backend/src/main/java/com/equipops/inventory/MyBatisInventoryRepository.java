package com.equipops.inventory;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Repository;

import com.equipops.inventory.InventoryRepository.PendingReturnRecord;
import com.equipops.inventory.InventoryRepository.ReservationRecord;
import com.equipops.inventory.InventoryRepository.SparePartRecord;
import com.equipops.inventory.InventoryRepository.StockMovementRecord;
import com.equipops.inventory.InventoryRepository.WorkOrderScopeRecord;

@Repository
public class MyBatisInventoryRepository implements InventoryRepository {

    private final InventoryMapper mapper;

    public MyBatisInventoryRepository(ObjectProvider<InventoryMapper> mapperProvider) {
        this.mapper = mapperProvider.getIfAvailable();
    }

    private InventoryMapper mapper() {
        if (mapper == null) {
            throw new IllegalStateException("InventoryMapper is unavailable in this application context");
        }
        return mapper;
    }

    @Override
    public List<PendingReturnRecord> findPendingReturns(int page, int size) {
        return mapper().findPendingReturns(size, (long) (page - 1) * size);
    }

    @Override
    public long countPendingReturns() {
        return mapper().countPendingReturns();
    }

    @Override
    public Optional<SparePartRecord> findSparePartById(long id) {
        return Optional.ofNullable(mapper().findSparePartById(id));
    }

    @Override
    public Optional<SparePartRecord> lockSparePartById(long id) {
        return Optional.ofNullable(mapper().lockSparePartById(id));
    }

    @Override
    public List<SparePartRecord> findSpareParts(int page, int size) {
        return mapper().findSpareParts(size, (long) (page - 1) * size);
    }

    @Override
    public long countSpareParts() {
        return mapper().countSpareParts();
    }

    @Override
    public int incrementOnHand(long partId, BigDecimal quantity, Instant updatedAt) {
        return mapper().incrementOnHand(partId, quantity, updatedAt);
    }

    @Override
    public int reserveQuantity(long partId, BigDecimal quantity, Instant updatedAt) {
        return mapper().reserveQuantity(partId, quantity, updatedAt);
    }

    @Override
    public long insertStockMovement(long partId, Long workOrderId, Long reservationId, String type,
                                    BigDecimal quantity, long operatorId, String note, Instant createdAt) {
        Map<String, Object> values = new HashMap<>();
        values.put("partId", partId);
        values.put("workOrderId", workOrderId);
        values.put("reservationId", reservationId);
        values.put("type", type);
        values.put("quantity", quantity);
        values.put("operatorId", operatorId);
        values.put("note", note);
        values.put("createdAt", createdAt);
        mapper().insertStockMovement(values);
        return requireKey(values, "stock movement");
    }

    @Override
    public long insertReservation(long workOrderId, long partId, BigDecimal quantity, long createdBy,
                                  Instant createdAt, Instant updatedAt) {
        Map<String, Object> values = new HashMap<>();
        values.put("workOrderId", workOrderId);
        values.put("partId", partId);
        values.put("quantity", quantity);
        values.put("createdBy", createdBy);
        values.put("createdAt", createdAt);
        values.put("updatedAt", updatedAt);
        mapper().insertReservation(values);
        return requireKey(values, "spare part reservation");
    }

    @Override
    public List<StockMovementRecord> findMovementsByPartId(long partId, int page, int size) {
        return mapper().findMovementsByPartId(partId, size, (long) (page - 1) * size);
    }

    @Override
    public List<StockMovementRecord> findAllMovementsByPartId(long partId) {
        return mapper().findAllMovementsByPartId(partId);
    }

    @Override
    public List<StockMovementRecord> findMovementsByNoteForUpdate(long partId, String note) {
        return mapper().findMovementsByNoteForUpdate(partId, note);
    }

    @Override
    public long countMovementsByPartId(long partId) {
        return mapper().countMovementsByPartId(partId);
    }

    @Override
    public List<ReservationRecord> findReservationsByPartId(long partId) {
        return mapper().findReservationsByPartId(partId);
    }

    @Override
    public List<ReservationRecord> findReservationsByWorkOrderId(long workOrderId) {
        return mapper().findReservationsByWorkOrderId(workOrderId);
    }

    @Override
    public List<ReservationRecord> lockReservationsByWorkOrderId(long workOrderId) {
        return mapper().lockReservationsByWorkOrderId(workOrderId);
    }

    @Override
    public List<StockMovementRecord> findMovementsByWorkOrderId(long workOrderId) {
        return mapper().findMovementsByWorkOrderId(workOrderId);
    }

    @Override
    public long findLatestIssueMovementId(long workOrderId) {
        return mapper().findLatestIssueMovementId(workOrderId);
    }

    @Override
    public Optional<WorkOrderScopeRecord> findWorkOrderScope(long workOrderId) {
        return Optional.ofNullable(mapper().findWorkOrderScope(workOrderId));
    }

    @Override
    public Optional<ReservationRecord> findReservationById(long id) {
        return Optional.ofNullable(mapper().findReservationById(id));
    }

    @Override
    public Optional<ReservationRecord> lockReservationById(long id) {
        return Optional.ofNullable(mapper().lockReservationById(id));
    }

    @Override
    public int issueReservation(long reservationId, BigDecimal quantity, Instant updatedAt) {
        return mapper().issueReservation(reservationId, quantity, updatedAt);
    }

    @Override
    public int issueStock(long partId, BigDecimal quantity, Instant updatedAt) {
        return mapper().issueStock(partId, quantity, updatedAt);
    }

    @Override
    public int returnReservation(long reservationId, BigDecimal quantity, BigDecimal releaseRemaining,
                                 Instant updatedAt) {
        return mapper().returnReservation(reservationId, quantity, releaseRemaining, updatedAt);
    }

    @Override
    public int returnStock(long partId, BigDecimal quantity, BigDecimal reservedRelease, Instant updatedAt) {
        return mapper().returnStock(partId, quantity, reservedRelease, updatedAt);
    }

    @Override
    public int releaseReservation(long reservationId, BigDecimal remainingQuantity, Instant updatedAt) {
        return mapper().releaseReservation(reservationId, remainingQuantity, updatedAt);
    }

    @Override
    public int reduceReserved(long partId, BigDecimal quantity, Instant updatedAt) {
        return mapper().reduceReserved(partId, quantity, updatedAt);
    }

    @Override
    public boolean hasActiveReservationForWorkOrder(long workOrderId) {
        return mapper().countActiveReservations(workOrderId) > 0;
    }

    private static long requireKey(Map<String, Object> values, String label) {
        Object key = values.get("id");
        if (!(key instanceof Number number)) {
            throw new IllegalStateException("Failed to obtain " + label + " id");
        }
        return number.longValue();
    }
}