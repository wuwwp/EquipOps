package com.equipops.repair.web;

import java.time.Instant;

import com.equipops.repair.WorkOrderAcceptanceService.SubmitAcceptanceResult;

public record SubmitAcceptanceResponse(
        long work_order_id,
        String order_no,
        String status,
        Instant updated_at,
        RepairCycleResponse repair_cycle) {

    public static SubmitAcceptanceResponse from(SubmitAcceptanceResult result) {
        return new SubmitAcceptanceResponse(
                result.workOrderId(),
                result.orderNo(),
                result.status(),
                result.updatedAt(),
                RepairCycleResponse.from(
                        result.cycle(), RepairRecordResponse.from(result.repairRecord())));
    }
}
