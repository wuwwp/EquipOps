package com.equipops.inventory.web;

import java.util.List;

import com.equipops.inventory.InventoryService.ReservationView;

public record ReservationListSummaryResponse(
        List<ReservationSummaryResponse> reservations) {

    public static ReservationListSummaryResponse from(ReservationView view) {
        return new ReservationListSummaryResponse(
                view.reservations().stream().map(ReservationSummaryResponse::from).toList());
    }
}
