package com.equipops.inventory.web;

import java.math.BigDecimal;
import java.time.Instant;

import com.equipops.inventory.InventoryRepository.PendingReturnRecord;

public record ReturnTaskResponse(
        long reservation_id,
        long work_order_id,
        String order_no,
        Instant cancelled_at,
        long part_id,
        String part_code,
        String part_name,
        String unit,
        BigDecimal issued_quantity,
        BigDecimal returned_quantity,
        BigDecimal pending_return_quantity) {

    public static ReturnTaskResponse from(PendingReturnRecord item) {
        return new ReturnTaskResponse(
                item.reservationId(),
                item.workOrderId(),
                item.orderNo(),
                item.cancelledAt(),
                item.partId(),
                item.partCode(),
                item.partName(),
                item.unit(),
                item.issuedQuantity(),
                item.returnedQuantity(),
                item.pendingReturnQuantity());
    }
}