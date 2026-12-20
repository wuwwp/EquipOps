package com.equipops.inventory.web;

import java.math.BigDecimal;
import java.time.Instant;

import com.equipops.inventory.InventoryRepository.ReservationRecord;

public record ReservationFullResponse(
        long id,
        long work_order_id,
        long part_id,
        String part_code,
        String name,
        String unit,
        BigDecimal quantity,
        BigDecimal issued_quantity,
        BigDecimal released_quantity,
        BigDecimal returned_quantity,
        String status,
        long created_by,
        Instant created_at,
        Instant updated_at,
        BigDecimal unit_price,
        String currency) {

    public static ReservationFullResponse from(ReservationRecord reservation) {
        return new ReservationFullResponse(
                reservation.id(),
                reservation.workOrderId(),
                reservation.partId(),
                reservation.partCode(),
                reservation.name(),
                reservation.unit(),
                reservation.quantity(),
                reservation.issuedQuantity(),
                reservation.releasedQuantity(),
                reservation.returnedQuantity(),
                reservation.status(),
                reservation.createdBy(),
                reservation.createdAt(),
                reservation.updatedAt(),
                reservation.unitPrice(),
                reservation.currency());
    }
}
