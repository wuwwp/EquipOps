package com.equipops.inventory;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.springframework.http.HttpStatus;

import com.equipops.inventory.InventoryRepository.ReservationRecord;
import com.equipops.inventory.InventoryRepository.SparePartRecord;
import com.equipops.inventory.InventoryRepository.StockMovementRecord;
import com.equipops.shared.audit.AuditEntry;
import com.equipops.shared.audit.AuditRecorder;
import com.equipops.shared.web.ApiException;
import com.equipops.workorder.WorkOrderRepository;

/**
 * In-transaction issue, return and release operations on reservations. Every
 * standalone path locks work_order -> spare_part -> spare_part_reservation
 * before applying the conditional stock updates, writing the movement and the
 * audit row. The first unlocked reservation snapshot belongs to the single
 * logical command and is reused across 1213/1205 whole-transaction retries.
 * The *Locked variants reuse the exact same update rules when the caller
 * already holds those locks in the frozen order (for example /cancel).
 */
final class ReservationStockOperation {

    static final String STATUS_ACTIVE = "active";
    static final String STATUS_PARTIALLY_ISSUED = "partially_issued";
    static final String STATUS_ISSUED = "issued";
    static final String STATUS_RELEASED = "released";
    static final String STATUS_RETURNED = "returned";
    static final String MOVEMENT_ISSUE = "issue";
    static final String MOVEMENT_RETURN = "return";
    static final String AUDIT_ISSUED = "spare_part.issued";
    static final String AUDIT_RETURNED = "spare_part.returned";
    static final String AUDIT_RELEASED = "spare_part.released";
    private static final Set<String> ISSUABLE_STATUSES = Set.of(STATUS_ACTIVE, STATUS_PARTIALLY_ISSUED);
    private static final Set<String> RETURNABLE_STATUSES = Set.of(
            STATUS_ISSUED, STATUS_PARTIALLY_ISSUED, STATUS_RELEASED);
    private static final Set<String> RELEASABLE_STATUSES = Set.of(STATUS_ACTIVE, STATUS_PARTIALLY_ISSUED);
    private static final BigDecimal ZERO = new BigDecimal("0.00");

    private final InventoryRepository inventoryRepository;
    private final WorkOrderRepository workOrderRepository;
    private final AuditRecorder auditRecorder;

    ReservationStockOperation(InventoryRepository inventoryRepository,
                              WorkOrderRepository workOrderRepository,
                              AuditRecorder auditRecorder) {
        this.inventoryRepository = inventoryRepository;
        this.workOrderRepository = workOrderRepository;
        this.auditRecorder = auditRecorder;
    }

    MutationOutcome issue(long reservationId, BigDecimal quantity,
                          long operatorId, String operatorRole,
                          String traceId, String ip, Clock clock,
                          ReservationSnapshotHolder snapshotHolder) {
        LockedContext locked = lockInOrder(reservationId, Operation.ISSUE, snapshotHolder);
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        return issueLocked(locked.reservation(), locked.part(), quantity,
                operatorId, operatorRole, traceId, ip, now);
    }

    MutationOutcome issueLocked(ReservationRecord reservation, SparePartRecord part, BigDecimal quantity,
                                long operatorId, String operatorRole,
                                String traceId, String ip, Instant now) {
        BigDecimal remaining = remaining(reservation);
        if (!ISSUABLE_STATUSES.contains(reservation.status()) || remaining.compareTo(quantity) < 0) {
            throw reservationExceeded();
        }
        if (part.onHandQuantity().compareTo(quantity) < 0
                || part.reservedQuantity().compareTo(quantity) < 0) {
            throw insufficientStock();
        }
        BigDecimal targetOnHand = part.onHandQuantity().subtract(quantity);
        BigDecimal targetReserved = part.reservedQuantity().subtract(quantity);
        BigDecimal targetIssued = part.issuedQuantity().add(quantity);
        StockLimits.requireWithinCumulativeLimit(targetOnHand);
        StockLimits.requireWithinCumulativeLimit(targetReserved);
        StockLimits.requireWithinCumulativeLimit(targetIssued);
        int reservationUpdated = inventoryRepository.issueReservation(reservation.id(), quantity, now);
        if (reservationUpdated != 1) {
            throw reservationExceeded();
        }
        int partUpdated = inventoryRepository.issueStock(part.id(), quantity, now);
        if (partUpdated != 1) {
            throw insufficientStock();
        }
        long movementId = inventoryRepository.insertStockMovement(
                part.id(), reservation.workOrderId(), reservation.id(),
                MOVEMENT_ISSUE, quantity, operatorId, null, now);
        ReservationRecord afterReservation = reloadReservation(reservation.id());
        SparePartRecord afterPart = reloadPart(part.id());
        StockInvariantValidator.validate(inventoryRepository, part.id());

        Map<String, Object> beforeAudit = stockWithReservation(part, reservation);
        Map<String, Object> afterAudit = stockWithReservation(afterPart, afterReservation);
        putOperationFields(afterAudit, reservation, quantity, movementId);
        auditRecorder.record(new AuditEntry(
                operatorId, operatorRole, AUDIT_ISSUED,
                "work_order", reservation.workOrderId(),
                beforeAudit, afterAudit, traceId, ip, now));

        StockMovementRecord movement = new StockMovementRecord(
                movementId, part.id(), reservation.workOrderId(), reservation.id(),
                MOVEMENT_ISSUE, quantity, operatorId, null, now);
        return new MutationOutcome(afterReservation, afterPart, movement);
    }

    MutationOutcome returnStock(long reservationId, BigDecimal quantity,
                                long operatorId, String operatorRole,
                                String traceId, String ip, Clock clock,
                                ReservationSnapshotHolder snapshotHolder) {
        LockedContext locked = lockInOrder(reservationId, Operation.RETURN, snapshotHolder);
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        return returnStockLocked(locked.reservation(), locked.part(), quantity,
                operatorId, operatorRole, traceId, ip, now);
    }

    MutationOutcome returnStockLocked(ReservationRecord reservation, SparePartRecord part, BigDecimal quantity,
                                      long operatorId, String operatorRole,
                                      String traceId, String ip, Instant now) {
        boolean returnable = RETURNABLE_STATUSES.contains(reservation.status())
                && reservation.issuedQuantity().signum() > 0
                && reservation.issuedQuantity().subtract(reservation.returnedQuantity())
                        .compareTo(quantity) >= 0;
        if (!returnable) {
            throw returnExceeded();
        }
        if (part.returnedQuantity().add(quantity).compareTo(part.issuedQuantity()) > 0) {
            throw returnExceeded();
        }
        BigDecimal releaseRemaining = reservation.returnedQuantity().add(quantity)
                .compareTo(reservation.issuedQuantity()) == 0
                ? remaining(reservation) : ZERO;
        if (part.reservedQuantity().compareTo(releaseRemaining) < 0) {
            throw returnExceeded();
        }
        BigDecimal targetOnHand = part.onHandQuantity().add(quantity);
        BigDecimal targetReturned = part.returnedQuantity().add(quantity);
        StockLimits.requireWithinCumulativeLimit(targetOnHand);
        StockLimits.requireWithinCumulativeLimit(targetReturned);
        int reservationUpdated = inventoryRepository.returnReservation(
                reservation.id(), quantity, releaseRemaining, now);
        if (reservationUpdated != 1) {
            throw returnExceeded();
        }
        int partUpdated = inventoryRepository.returnStock(
                part.id(), quantity, releaseRemaining, now);
        if (partUpdated != 1) {
            throw returnExceeded();
        }
        long movementId = inventoryRepository.insertStockMovement(
                part.id(), reservation.workOrderId(), reservation.id(),
                MOVEMENT_RETURN, quantity, operatorId, null, now);
        ReservationRecord afterReservation = reloadReservation(reservation.id());
        SparePartRecord afterPart = reloadPart(part.id());
        StockInvariantValidator.validate(inventoryRepository, part.id());

        Map<String, Object> beforeAudit = stockWithReservation(part, reservation);
        Map<String, Object> afterAudit = stockWithReservation(afterPart, afterReservation);
        putOperationFields(afterAudit, reservation, quantity, movementId);
        auditRecorder.record(new AuditEntry(
                operatorId, operatorRole, AUDIT_RETURNED,
                "work_order", reservation.workOrderId(),
                beforeAudit, afterAudit, traceId, ip, now));

        StockMovementRecord movement = new StockMovementRecord(
                movementId, part.id(), reservation.workOrderId(), reservation.id(),
                MOVEMENT_RETURN, quantity, operatorId, null, now);
        return new MutationOutcome(afterReservation, afterPart, movement);
    }

    MutationOutcome release(long reservationId,
                            long operatorId, String operatorRole,
                            String traceId, String ip, Clock clock,
                            ReservationSnapshotHolder snapshotHolder) {
        LockedContext locked = lockInOrder(reservationId, Operation.RELEASE, snapshotHolder);
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        return releaseLocked(locked.reservation(), locked.part(),
                operatorId, operatorRole, traceId, ip, now);
    }

    MutationOutcome releaseLocked(ReservationRecord reservation, SparePartRecord part,
                                  long operatorId, String operatorRole,
                                  String traceId, String ip, Instant now) {
        if (!RELEASABLE_STATUSES.contains(reservation.status())) {
            throw releaseInvalidState();
        }
        BigDecimal remaining = remaining(reservation);
        if (remaining.signum() <= 0) {
            throw releaseInvalidState();
        }
        BigDecimal targetReserved = part.reservedQuantity().subtract(remaining);
        if (targetReserved.signum() < 0) {
            throw releaseInvalidState();
        }
        StockLimits.requireWithinCumulativeLimit(targetReserved);
        int reservationUpdated = inventoryRepository.releaseReservation(
                reservation.id(), remaining, now);
        if (reservationUpdated != 1) {
            throw releaseInvalidState();
        }
        int partUpdated = inventoryRepository.reduceReserved(part.id(), remaining, now);
        if (partUpdated != 1) {
            throw releaseInvalidState();
        }
        ReservationRecord afterReservation = reloadReservation(reservation.id());
        SparePartRecord afterPart = reloadPart(part.id());
        StockInvariantValidator.validate(inventoryRepository, part.id());

        Map<String, Object> beforeAudit = stockWithReservation(part, reservation);
        Map<String, Object> afterAudit = stockWithReservation(afterPart, afterReservation);
        afterAudit.put("part_id", part.id());
        afterAudit.put("reservation_id", reservation.id());
        afterAudit.put("quantity", remaining);
        auditRecorder.record(new AuditEntry(
                operatorId, operatorRole, AUDIT_RELEASED,
                "work_order", reservation.workOrderId(),
                beforeAudit, afterAudit, traceId, ip, now));

        return new MutationOutcome(afterReservation, afterPart, null);
    }

    private LockedContext lockInOrder(long reservationId, Operation operation,
                                      ReservationSnapshotHolder snapshotHolder) {
        ReservationRecord snapshot = snapshotHolder.getOrCapture(() ->
                inventoryRepository.findReservationById(reservationId).orElse(null));
        if (snapshot == null) {
            throw ApiException.notFound("预占不存在");
        }
        workOrderRepository.findByIdForUpdate(snapshot.workOrderId())
                .orElseThrow(() -> ApiException.notFound("工单不存在"));
        SparePartRecord part = inventoryRepository.lockSparePartById(snapshot.partId())
                .orElseThrow(() -> ApiException.notFound("备件不存在"));
        ReservationRecord reservation = inventoryRepository.lockReservationById(reservationId)
                .orElseThrow(() -> ApiException.notFound("预占不存在"));
        if (!sameProgress(snapshot, reservation)) {
            throw snapshotConflict(operation);
        }
        return new LockedContext(part, reservation);
    }

    private static boolean sameProgress(ReservationRecord snapshot, ReservationRecord locked) {
        return Objects.equals(snapshot.status(), locked.status())
                && sameQuantity(snapshot.issuedQuantity(), locked.issuedQuantity())
                && sameQuantity(snapshot.returnedQuantity(), locked.returnedQuantity())
                && sameQuantity(snapshot.releasedQuantity(), locked.releasedQuantity());
    }

    private static boolean sameQuantity(BigDecimal left, BigDecimal right) {
        if (left == null || right == null) {
            return left == null && right == null;
        }
        return left.compareTo(right) == 0;
    }

    private static ApiException snapshotConflict(Operation operation) {
        return switch (operation) {
            case ISSUE -> reservationExceeded();
            case RETURN -> returnExceeded();
            case RELEASE -> releaseInvalidState();
        };
    }

    private ReservationRecord reloadReservation(long reservationId) {
        return inventoryRepository.findReservationById(reservationId)
                .orElseThrow(() -> new IllegalStateException("Reservation disappeared after update"));
    }

    private SparePartRecord reloadPart(long partId) {
        return inventoryRepository.findSparePartById(partId)
                .orElseThrow(() -> new IllegalStateException("Spare part disappeared after update"));
    }

    static BigDecimal remaining(ReservationRecord reservation) {
        return reservation.quantity()
                .subtract(reservation.issuedQuantity())
                .subtract(reservation.releasedQuantity());
    }

    private static Map<String, Object> stockWithReservation(SparePartRecord part,
                                                            ReservationRecord reservation) {
        Map<String, Object> audit = StockAuditFields.of(part);
        audit.put("reservation_status", reservation.status());
        audit.put("reservation_issued_quantity", reservation.issuedQuantity());
        audit.put("reservation_returned_quantity", reservation.returnedQuantity());
        audit.put("reservation_released_quantity", reservation.releasedQuantity());
        return audit;
    }

    private static void putOperationFields(Map<String, Object> audit, ReservationRecord reservation,
                                           BigDecimal quantity, long movementId) {
        audit.put("part_id", reservation.partId());
        audit.put("reservation_id", reservation.id());
        audit.put("quantity", quantity);
        audit.put("movement_id", movementId);
    }

    private static ApiException reservationExceeded() {
        return new ApiException(HttpStatus.CONFLICT, "RESERVATION_EXCEEDED",
                "发料数量超过预占剩余", Map.of(), null);
    }

    private static ApiException returnExceeded() {
        return new ApiException(HttpStatus.CONFLICT, "RETURN_EXCEEDED",
                "退库数量超过已发料未退数量", Map.of(), null);
    }

    private static ApiException releaseInvalidState() {
        return new ApiException(HttpStatus.CONFLICT, "INVALID_TRANSITION",
                "预占当前状态不允许释放", Map.of(), null);
    }

    private static ApiException insufficientStock() {
        return new ApiException(HttpStatus.CONFLICT, "INSUFFICIENT_STOCK",
                "备件现有量不足", Map.of(), null);
    }

    private enum Operation {
        ISSUE,
        RETURN,
        RELEASE
    }

    record MutationOutcome(ReservationRecord reservation, SparePartRecord sparePart,
                           StockMovementRecord movement) {
    }

    private record LockedContext(SparePartRecord part, ReservationRecord reservation) {
    }
}
