package com.equipops.repair.web;

import java.math.BigDecimal;

import com.equipops.inventory.InventoryService.CancelPendingReturn;

public record CancelPendingReturnResponse(
        long reservation_id,
        long part_id,
        String part_code,
        String part_name,
        String unit,
        BigDecimal quantity) {

    public static CancelPendingReturnResponse from(CancelPendingReturn item) {
        return new CancelPendingReturnResponse(
                item.reservationId(),
                item.partId(),
                item.partCode(),
                item.partName(),
                item.unit(),
                item.quantity());
    }
}