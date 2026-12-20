package com.equipops.inventory.web;

import java.util.List;

import com.equipops.inventory.InventoryService.ReservationView;

public record ReservationListTechnicianResponse(
        List<ReservationTechnicianResponse> reservations,
        List<StockMovementResponse> movements) {

    public static ReservationListTechnicianResponse from(ReservationView view) {
        return new ReservationListTechnicianResponse(
                view.reservations().stream().map(ReservationTechnicianResponse::from).toList(),
                view.movements().stream().map(StockMovementResponse::from).toList());
    }
}
