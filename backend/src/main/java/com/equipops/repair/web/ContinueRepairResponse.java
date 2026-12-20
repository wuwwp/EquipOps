package com.equipops.repair.web;

import java.time.Instant;

import com.equipops.repair.WorkOrderProgressService.ContinueResult;

public record ContinueRepairResponse(
        long work_order_id,
        String order_no,
        String status,
        Instant updated_at,
        RepairCycleResponse repair_cycle) {

    public static ContinueRepairResponse from(ContinueResult result) {
        return new ContinueRepairResponse(
                result.workOrderId(),
                result.orderNo(),
                result.status(),
                result.updatedAt(),
                RepairCycleResponse.from(result.cycle(), null));
    }
}
