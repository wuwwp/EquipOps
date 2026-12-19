package com.equipops.catalog.web;

import com.equipops.catalog.CatalogRepository.OpenWorkOrderRecord;

public record OpenWorkOrderResponse(long id, String order_no, String status, String fault_type_code) {

    public static OpenWorkOrderResponse from(OpenWorkOrderRecord workOrder) {
        return new OpenWorkOrderResponse(
                workOrder.id(), workOrder.orderNo(), workOrder.status(), workOrder.faultTypeCode());
    }
}
