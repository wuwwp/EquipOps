package com.equipops.inventory;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Persistence port for spare parts, reservations and stock movements. All
 * methods participate in the caller's transaction; callers lock rows in the
 * frozen order (work_order -> spare_part -> reservation, receive: spare_part).
 */
public interface InventoryRepository {

    record SparePartRecord(
            long id,
            String partCode,
            String name,
            String specification,
            String unit,
            String warehouse,
            BigDecimal onHandQuantity,
            BigDecimal reservedQuantity,
            BigDecimal availableQuantity,
            BigDecimal issuedQuantity,
            BigDecimal returnedQuantity,
            BigDecimal safetyStock,
            String currency,
            BigDecimal unitPrice,
            Instant createdAt,
            Instant updatedAt) {
    }

    record ReservationRecord(
            long id,
            long workOrderId,
            long partId,
            String partCode,
            String name,
            String unit,
            BigDecimal quantity,
            BigDecimal issuedQuantity,
            BigDecimal releasedQuantity,
            BigDecimal returnedQuantity,
            String status,
            long createdBy,
            Instant createdAt,
            Instant updatedAt,
            BigDecimal unitPrice,
            String currency) {
    }

    record StockMovementRecord(
            long id,
            long partId,
            Long workOrderId,
            Long reservationId,
            String type,
            BigDecimal quantity,
            long operatorId,
            String note,
            Instant createdAt) {
    }

    record WorkOrderScopeRecord(
            long id,
            Long assignedTo,
            Long reporterId,
            long equipmentId,
            String workshop) {
    }

    record PendingReturnRecord(
            long reservationId,
            long workOrderId,
            String orderNo,
            Instant cancelledAt,
            long partId,
            String partCode,
            String partName,
            String unit,
            BigDecimal issuedQuantity,
            BigDecimal returnedQuantity,
            BigDecimal pendingReturnQuantity) {
    }

    List<PendingReturnRecord> findPendingReturns(int page, int size);

    long countPendingReturns();

    Optional<SparePartRecord> findSparePartById(long id);

    Optional<SparePartRecord> lockSparePartById(long id);

    List<SparePartRecord> findSpareParts(int page, int size);

    long countSpareParts();

    int incrementOnHand(long partId, BigDecimal quantity, Instant updatedAt);

    int reserveQuantity(long partId, BigDecimal quantity, Instant updatedAt);

    long insertStockMovement(long partId, Long workOrderId, Long reservationId, String type,
                             BigDecimal quantity, long operatorId, String note, Instant createdAt);

    long insertReservation(long workOrderId, long partId, BigDecimal quantity, long createdBy,
                           Instant createdAt, Instant updatedAt);

    List<StockMovementRecord> findMovementsByPartId(long partId, int page, int size);

    List<StockMovementRecord> findAllMovementsByPartId(long partId);

    List<StockMovementRecord> findMovementsByNoteForUpdate(long partId, String note);

    long countMovementsByPartId(long partId);

    List<ReservationRecord> findReservationsByPartId(long partId);

    List<ReservationRecord> findReservationsByWorkOrderId(long workOrderId);

    default List<ReservationRecord> lockReservationsByWorkOrderId(long workOrderId) {
        return findReservationsByWorkOrderId(workOrderId);
    }

    List<StockMovementRecord> findMovementsByWorkOrderId(long workOrderId);

    long findLatestIssueMovementId(long workOrderId);

    Optional<WorkOrderScopeRecord> findWorkOrderScope(long workOrderId);

    Optional<ReservationRecord> findReservationById(long id);

    Optional<ReservationRecord> lockReservationById(long id);

    int issueReservation(long reservationId, BigDecimal quantity, Instant updatedAt);

    int issueStock(long partId, BigDecimal quantity, Instant updatedAt);

    int returnReservation(long reservationId, BigDecimal quantity, BigDecimal releaseRemaining,
                          Instant updatedAt);

    int returnStock(long partId, BigDecimal quantity, BigDecimal reservedRelease, Instant updatedAt);

    int releaseReservation(long reservationId, BigDecimal remainingQuantity, Instant updatedAt);

    int reduceReserved(long partId, BigDecimal quantity, Instant updatedAt);

    boolean hasActiveReservationForWorkOrder(long workOrderId);
}
