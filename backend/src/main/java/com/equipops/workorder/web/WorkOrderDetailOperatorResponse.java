package com.equipops.workorder.web;

import java.time.Instant;
import java.util.List;

import com.equipops.inventory.web.ReservationSummaryResponse;
import com.equipops.permit.web.SafetyPermitSummaryResponse.SafetyPermitSummary;
import com.equipops.workorder.query.WorkOrderQueryRepository.WorkOrderRow;
import com.equipops.workorder.query.WorkOrderQueryService.WorkOrderDetailData;

/**
 * Operator detail projection: full basic block, brief source events, latest
 * permit summary only, acceptance records and price-free reservation summaries.
 */
public record WorkOrderDetailOperatorResponse(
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
        Instant updated_at,
        List<SourceEventBriefResponse> source_events,
        List<SafetyPermitSummary> safety_permits,
        List<AcceptanceRecordResponse> acceptance_records,
        List<ReservationSummaryResponse> reservations) {

    public static WorkOrderDetailOperatorResponse from(WorkOrderDetailData data) {
        WorkOrderRow row = data.row();
        return new WorkOrderDetailOperatorResponse(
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
                row.updatedAt(),
                data.sourceEvents().stream().map(SourceEventBriefResponse::from).toList(),
                data.permits().stream()
                        .map(permit -> new SafetyPermitSummary(
                                permit.version(), permit.result(), permit.evaluatedAt()))
                        .toList(),
                data.acceptanceRecords().stream().map(AcceptanceRecordResponse::from).toList(),
                data.reservations().stream().map(ReservationSummaryResponse::from).toList());
    }
}
