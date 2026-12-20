package com.equipops.repair.web;

import java.time.Instant;

import com.equipops.repair.WorkOrderAcceptanceService.CloseResult;

public record CloseWorkOrderResponse(
        long work_order_id,
        String order_no,
        String status,
        Instant updated_at,
        Instant closed_at,
        long closed_by) {

    public static CloseWorkOrderResponse from(CloseResult result) {
        return new CloseWorkOrderResponse(
                result.workOrderId(),
                result.orderNo(),
                result.status(),
                result.updatedAt(),
                result.closedAt(),
                result.closedBy());
    }
}
