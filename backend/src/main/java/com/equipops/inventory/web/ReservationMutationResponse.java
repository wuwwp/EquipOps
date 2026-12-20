package com.equipops.inventory.web;

import com.equipops.inventory.InventoryService.ReservationMutationResult;

public record ReservationMutationResponse(
        ReservationFullResponse reservation,
        StockMovementResponse movement,
        SparePartFullResponse spare_part) {

    public static ReservationMutationResponse from(ReservationMutationResult result) {
        return new ReservationMutationResponse(
                ReservationFullResponse.from(result.reservation()),
                result.movement() == null ? null : StockMovementResponse.from(result.movement()),
                result.sparePart() == null ? null : SparePartFullResponse.from(result.sparePart()));
    }
}
