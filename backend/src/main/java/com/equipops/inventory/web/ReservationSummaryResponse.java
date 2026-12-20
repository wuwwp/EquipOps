package com.equipops.inventory.web;

import java.math.BigDecimal;

import com.equipops.inventory.InventoryRepository.ReservationRecord;

public record ReservationSummaryResponse(
        long id,
        String part_code,
        String name,
        String unit,
        BigDecimal quantity,
        BigDecimal issued_quantity,
        BigDecimal returned_quantity,
        BigDecimal released_quantity,
        String status) {

    public static ReservationSummaryResponse from(ReservationRecord reservation) {
        return new ReservationSummaryResponse(
                reservation.id(),
                reservation.partCode(),
                reservation.name(),
                reservation.unit(),
                reservation.quantity(),
                reservation.issuedQuantity(),
                reservation.returnedQuantity(),
                reservation.releasedQuantity(),
                reservation.status());
    }
}
