package com.equipops.inventory.web;

import java.util.List;

import com.equipops.inventory.InventoryService.ReservationView;

public record ReservationListFullResponse(
        List<ReservationFullResponse> reservations,
        List<StockMovementResponse> movements) {

    public static ReservationListFullResponse from(ReservationView view) {
        return new ReservationListFullResponse(
                view.reservations().stream().map(ReservationFullResponse::from).toList(),
                view.movements().stream().map(StockMovementResponse::from).toList());
    }
}
