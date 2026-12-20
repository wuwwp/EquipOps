package com.equipops.workorder.web;

import java.time.Instant;

import com.equipops.workorder.query.WorkOrderQueryRepository.WorkOrderRow;

/**
 * Storekeeper basic subset from decision #05: only the work-order fields tied
 * to spare-part consumption.
 */
public record WorkOrderBasicStorekeeperResponse(
        long id,
        String order_no,
        long equipment_id,
        String equipment_asset_code,
        String status,
        String fault_type_code,
        Long assigned_to,
        Instant created_at,
        Instant updated_at) {

    public static WorkOrderBasicStorekeeperResponse from(WorkOrderRow row) {
        return new WorkOrderBasicStorekeeperResponse(
                row.id(),
                row.orderNo(),
                row.equipmentId(),
                row.equipmentAssetCode(),
                row.status(),
                row.faultTypeCode(),
                row.assignedTo(),
                row.createdAt(),
                row.updatedAt());
    }
}
