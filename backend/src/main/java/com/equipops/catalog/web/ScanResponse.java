package com.equipops.catalog.web;

import java.util.List;

import com.equipops.catalog.CatalogService.ScanResult;

public record ScanResponse(EquipmentResponse equipment,
                           ActiveDowntimeResponse active_downtime,
                           List<OpenWorkOrderResponse> open_work_orders) {

    public static ScanResponse from(ScanResult result) {
        ActiveDowntimeResponse downtime = result.activeDowntime() == null
                ? null
                : ActiveDowntimeResponse.from(result.activeDowntime());
        return new ScanResponse(
                EquipmentResponse.from(result.equipment()),
                downtime,
                result.openWorkOrders().stream().map(OpenWorkOrderResponse::from).toList());
    }
}
