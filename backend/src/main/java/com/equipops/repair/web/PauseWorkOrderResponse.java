package com.equipops.repair.web;

import java.time.Instant;

import com.equipops.repair.WorkOrderProgressService.PauseResult;

public record PauseWorkOrderResponse(
        long work_order_id,
        String order_no,
        String status,
        Instant updated_at,
        long pause_id) {

    public static PauseWorkOrderResponse from(PauseResult result) {
        return new PauseWorkOrderResponse(
                result.workOrderId(),
                result.orderNo(),
                result.status(),
                result.updatedAt(),
                result.pauseId());
    }
}
