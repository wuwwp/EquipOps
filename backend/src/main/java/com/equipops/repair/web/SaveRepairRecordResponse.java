package com.equipops.repair.web;

import java.time.Instant;

import com.equipops.repair.WorkOrderProgressService.RepairRecordResult;

public record SaveRepairRecordResponse(
        long work_order_id,
        String order_no,
        String status,
        Instant updated_at,
        RepairRecordResponse repair_record) {

    public static SaveRepairRecordResponse from(RepairRecordResult result) {
        return new SaveRepairRecordResponse(
                result.workOrderId(),
                result.orderNo(),
                result.status(),
                result.updatedAt(),
                RepairRecordResponse.from(result.record()));
    }
}
