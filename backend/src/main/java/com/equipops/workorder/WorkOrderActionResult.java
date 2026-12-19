package com.equipops.workorder;

import java.time.Instant;

public record WorkOrderActionResult(
        long workOrderId,
        String orderNo,
        String status,
        Long assignedTo,
        Instant assignedAt,
        Instant acceptedAt,
        Instant updatedAt) {
}
