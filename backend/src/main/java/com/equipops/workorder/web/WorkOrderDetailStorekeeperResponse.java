package com.equipops.workorder.web;

import java.time.Instant;
import java.util.List;

import com.equipops.inventory.web.ReservationFullResponse;
import com.equipops.workorder.query.WorkOrderQueryRepository.WorkOrderRow;
import com.equipops.workorder.query.WorkOrderQueryService.WorkOrderDetailData;

/**
 * Storekeeper detail projection: basic subset plus reservations/movements
 * fields with price, and no operation/repair/permit blocks.
 */
public record WorkOrderDetailStorekeeperResponse(
        long id,
        String order_no,
        long equipment_id,
        String equipment_asset_code,
        String status,
        String fault_type_code,
        Long assigned_to,
        Instant created_at,
        Instant updated_at,
        List<ReservationFullResponse> reservations) {

    public static WorkOrderDetailStorekeeperResponse from(WorkOrderDetailData data) {
        WorkOrderRow row = data.row();
        return new WorkOrderDetailStorekeeperResponse(
                row.id(),
                row.orderNo(),
                row.equipmentId(),
                row.equipmentAssetCode(),
                row.status(),
                row.faultTypeCode(),
                row.assignedTo(),
                row.createdAt(),
                row.updatedAt(),
                data.reservations().stream().map(ReservationFullResponse::from).toList());
    }
}
