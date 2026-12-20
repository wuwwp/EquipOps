package com.equipops.inventory;

import java.math.BigDecimal;
import java.util.List;

import com.equipops.inventory.InventoryRepository.ReservationRecord;
import com.equipops.inventory.InventoryRepository.SparePartRecord;
import com.equipops.inventory.InventoryRepository.StockMovementRecord;

/**
 * Verifies cross-table inventory invariants (I-01..I-06) inside the caller's
 * transaction while the spare-part row lock is held. Any mismatch throws so
 * the enclosing transaction rolls back.
 */
final class StockInvariantValidator {

    private static final BigDecimal ZERO = new BigDecimal("0.00");

    private StockInvariantValidator() {
    }

    static void validate(InventoryRepository repository, long partId) {
        SparePartRecord part = repository.findSparePartById(partId)
                .orElseThrow(() -> violation(partId, "spare part row disappeared"));
        List<StockMovementRecord> movements = repository.findAllMovementsByPartId(partId);
        List<ReservationRecord> reservations = repository.findReservationsByPartId(partId);

        BigDecimal received = ZERO;
        BigDecimal issued = ZERO;
        BigDecimal returned = ZERO;
        for (StockMovementRecord movement : movements) {
            switch (movement.type()) {
                case "receive" -> received = received.add(movement.quantity());
                case "issue" -> issued = issued.add(movement.quantity());
                case "return" -> returned = returned.add(movement.quantity());
                default -> throw violation(partId, "unknown movement type " + movement.type());
            }
        }

        BigDecimal reservedRemaining = ZERO;
        for (ReservationRecord reservation : reservations) {
            require(partId, reservation.quantity().signum() > 0,
                    "reservation " + reservation.id() + " quantity must be positive");
            require(partId, reservation.issuedQuantity().signum() >= 0,
                    "reservation " + reservation.id() + " issued_quantity must be >= 0");
            require(partId, reservation.releasedQuantity().signum() >= 0,
                    "reservation " + reservation.id() + " released_quantity must be >= 0");
            require(partId, reservation.returnedQuantity().signum() >= 0,
                    "reservation " + reservation.id() + " returned_quantity must be >= 0");
            require(partId, reservation.returnedQuantity().compareTo(reservation.issuedQuantity()) <= 0,
                    "reservation " + reservation.id() + " returned_quantity exceeds issued_quantity");
            require(partId, reservation.issuedQuantity().add(reservation.releasedQuantity())
                            .compareTo(reservation.quantity()) <= 0,
                    "reservation " + reservation.id()
                            + " issued_quantity + released_quantity exceeds quantity");
            BigDecimal reservationRemaining = reservation.quantity()
                    .subtract(reservation.issuedQuantity())
                    .subtract(reservation.releasedQuantity());
            if ("issued".equals(reservation.status())
                    || "released".equals(reservation.status())
                    || "returned".equals(reservation.status())) {
                require(partId, reservationRemaining.signum() == 0,
                        "reservation " + reservation.id() + " status " + reservation.status()
                                + " requires zero remaining quantity, got " + reservationRemaining);
            }
            if ("returned".equals(reservation.status())) {
                require(partId, reservation.returnedQuantity().compareTo(reservation.issuedQuantity()) == 0,
                        "reservation " + reservation.id()
                                + " returned_quantity must equal issued_quantity when status is returned");
            }
            if ("active".equals(reservation.status()) || "partially_issued".equals(reservation.status())) {
                reservedRemaining = reservedRemaining.add(reservation.quantity()
                        .subtract(reservation.issuedQuantity())
                        .subtract(reservation.releasedQuantity()));
            }
        }

        require(partId, part.onHandQuantity().compareTo(received.subtract(issued).add(returned)) == 0,
                "on_hand_quantity " + part.onHandQuantity() + " != receive-issue+return "
                        + received.subtract(issued).add(returned));
        require(partId, part.reservedQuantity().compareTo(reservedRemaining) == 0,
                "reserved_quantity " + part.reservedQuantity() + " != remaining reservations "
                        + reservedRemaining);
        require(partId, part.issuedQuantity().compareTo(issued) == 0,
                "issued_quantity " + part.issuedQuantity() + " != sum(issue) " + issued);
        require(partId, part.returnedQuantity().compareTo(returned) == 0,
                "returned_quantity " + part.returnedQuantity() + " != sum(return) " + returned);
        require(partId, part.availableQuantity().compareTo(
                        part.onHandQuantity().subtract(part.reservedQuantity())) == 0,
                "available_quantity " + part.availableQuantity() + " != on_hand - reserved");
        require(partId, part.onHandQuantity().signum() >= 0, "on_hand_quantity must be >= 0");
        require(partId, part.reservedQuantity().signum() >= 0, "reserved_quantity must be >= 0");
        require(partId, part.availableQuantity().signum() >= 0, "available_quantity must be >= 0");
        require(partId, part.issuedQuantity().signum() >= 0, "issued_quantity must be >= 0");
        require(partId, part.returnedQuantity().signum() >= 0, "returned_quantity must be >= 0");
        require(partId, part.returnedQuantity().compareTo(part.issuedQuantity()) <= 0,
                "returned_quantity exceeds issued_quantity");
    }

    private static void require(long partId, boolean condition, String message) {
        if (!condition) {
            throw violation(partId, message);
        }
    }

    private static IllegalStateException violation(long partId, String message) {
        return new IllegalStateException("库存不变量校验失败(part_id=" + partId + "): " + message);
    }
}
