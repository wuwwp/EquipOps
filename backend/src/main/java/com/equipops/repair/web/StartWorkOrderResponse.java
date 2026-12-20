package com.equipops.repair.web;

import java.time.Instant;

import com.equipops.repair.WorkOrderProgressService.StartResult;

public record StartWorkOrderResponse(
        long work_order_id,
        String order_no,
        String status,
        Instant updated_at,
        RepairCycleResponse repair_cycle) {

    public static StartWorkOrderResponse from(StartResult result) {
        return new StartWorkOrderResponse(
                result.workOrderId(),
                result.orderNo(),
                result.status(),
                result.updatedAt(),
                RepairCycleResponse.from(result.cycle(), null));
    }
}
