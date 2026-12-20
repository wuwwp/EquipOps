package com.equipops.workorder.web;

import java.time.Instant;

import com.equipops.workorder.query.WorkOrderQueryRepository.WorkOrderRow;

/**
 * Frozen full basic work-order block (decision #05), shared by supervisor,
 * operator and technician projections.
 */
public record WorkOrderBasicFullResponse(
        long id,
        String order_no,
        long equipment_id,
        String equipment_asset_code,
        String equipment_name,
        String workshop,
        String equipment_type,
        String status,
        String fault_type_code,
        String fault_type_name,
        String priority,
        String title,
        String description,
        boolean is_downtime,
        Long reporter_id,
        Long assigned_to,
        Long assigned_by,
        Instant assigned_at,
        Instant accepted_at,
        Instant start_repair_at,
        Instant submit_acceptance_at,
        Instant first_submitted_at,
        Instant accepted_acceptance_at,
        Instant closed_at,
        Long closed_by,
        String cancel_reason,
        String sla_class,
        Instant created_at,
        Instant updated_at) {

    public static WorkOrderBasicFullResponse from(WorkOrderRow row) {
        return new WorkOrderBasicFullResponse(
                row.id(),
                row.orderNo(),
                row.equipmentId(),
                row.equipmentAssetCode(),
                row.equipmentName(),
                row.workshop(),
                row.equipmentType(),
                row.status(),
                row.faultTypeCode(),
                row.faultTypeName(),
                row.priority(),
                row.title(),
                row.description(),
                row.isDowntime(),
                row.reporterId(),
                row.assignedTo(),
                row.assignedBy(),
                row.assignedAt(),
                row.acceptedAt(),
                row.startRepairAt(),
                row.submitAcceptanceAt(),
                row.firstSubmittedAt(),
                row.acceptedAcceptanceAt(),
                row.closedAt(),
                row.closedBy(),
                row.cancelReason(),
                row.slaClass(),
                row.createdAt(),
                row.updatedAt());
    }
}
