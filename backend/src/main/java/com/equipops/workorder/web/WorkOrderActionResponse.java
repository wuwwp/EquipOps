package com.equipops.workorder.web;

import java.time.Instant;

import com.equipops.workorder.WorkOrderActionResult;

public record WorkOrderActionResponse(
        long work_order_id,
        String order_no,
        String status,
        Long assigned_to,
        Instant assigned_at,
        Instant accepted_at,
        Instant updated_at) {

    public static WorkOrderActionResponse from(WorkOrderActionResult result) {
        return new WorkOrderActionResponse(
                result.workOrderId(),
                result.orderNo(),
                result.status(),
                result.assignedTo(),
                result.assignedAt(),
                result.acceptedAt(),
                result.updatedAt());
    }
}
