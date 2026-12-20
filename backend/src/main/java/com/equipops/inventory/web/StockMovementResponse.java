package com.equipops.inventory.web;

import java.math.BigDecimal;
import java.time.Instant;

import com.equipops.inventory.InventoryRepository.StockMovementRecord;

public record StockMovementResponse(
        long id,
        long part_id,
        Long work_order_id,
        Long reservation_id,
        String type,
        BigDecimal quantity,
        long operator_id,
        String note,
        Instant created_at) {

    public static StockMovementResponse from(StockMovementRecord movement) {
        return new StockMovementResponse(
                movement.id(),
                movement.partId(),
                movement.workOrderId(),
                movement.reservationId(),
                movement.type(),
                movement.quantity(),
                movement.operatorId(),
                movement.note(),
                movement.createdAt());
    }
}
