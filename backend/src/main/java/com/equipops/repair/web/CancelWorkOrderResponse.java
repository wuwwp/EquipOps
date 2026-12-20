package com.equipops.repair.web;

import java.time.Instant;

import com.equipops.repair.WorkOrderCancelService.CancelResult;

public record CancelWorkOrderResponse(
        long work_order_id,
        String order_no,
        String status,
        Instant updated_at,
        String cancel_reason) {

    public static CancelWorkOrderResponse from(CancelResult result) {
        return new CancelWorkOrderResponse(
                result.workOrderId(),
                result.orderNo(),
                result.status(),
                result.updatedAt(),
                result.cancelReason());
    }
}
