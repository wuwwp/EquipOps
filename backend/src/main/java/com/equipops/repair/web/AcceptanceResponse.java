package com.equipops.repair.web;

import java.time.Instant;

import com.equipops.repair.WorkOrderAcceptanceService.AcceptanceResult;

public record AcceptanceResponse(
        long work_order_id,
        String order_no,
        String status,
        Instant updated_at,
        long acceptance_record_id) {

    public static AcceptanceResponse from(AcceptanceResult result) {
        return new AcceptanceResponse(
                result.workOrderId(),
                result.orderNo(),
                result.status(),
                result.updatedAt(),
                result.acceptanceRecordId());
    }
}
