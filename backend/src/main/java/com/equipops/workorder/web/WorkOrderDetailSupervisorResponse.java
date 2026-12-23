package com.equipops.workorder.web;

import java.time.Instant;
import java.util.List;

import com.equipops.intake.web.SourceEventResponse;
import com.equipops.inventory.web.ReservationFullResponse;
import com.equipops.permit.web.SafetyPermitVersionFullResponse;
import com.equipops.repair.web.RepairCycleResponse;
import com.equipops.repair.web.RepairRecordResponse;
import com.equipops.workorder.query.WorkOrderQueryRepository.WorkOrderRow;
import com.equipops.workorder.query.WorkOrderQueryService.RepairCycleDetail;
import com.equipops.workorder.query.WorkOrderQueryService.WorkOrderDetailData;

/**
 * Supervisor detail projection: full basic block plus source events, all
 * permit versions/checks with review comments, repair cycles, acceptance
 * records and full reservations.
 */
public record WorkOrderDetailSupervisorResponse(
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
        List<SourceEventResponse> source_events,
        List<SafetyPermitVersionFullResponse> safety_permits,
        List<RepairCycleResponse> repair_cycles,
        List<AcceptanceRecordResponse> acceptance_records,
        List<ReservationFullResponse> reservations,
        WorkOrderPauseResponse pause) {

    public static WorkOrderDetailSupervisorResponse from(WorkOrderDetailData data) {
        WorkOrderRow row = data.row();
        return new WorkOrderDetailSupervisorResponse(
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
                data.sourceEvents().stream().map(SourceEventResponse::from).toList(),
                data.permits().stream().map(SafetyPermitVersionFullResponse::from).toList(),
                data.repairCycles().stream().map(WorkOrderDetailSupervisorResponse::cycleResponse).toList(),
                data.acceptanceRecords().stream().map(AcceptanceRecordResponse::from).toList(),
                data.reservations().stream().map(ReservationFullResponse::from).toList(),
                WorkOrderPauseResponse.from(data.pause()));
    }

    static RepairCycleResponse cycleResponse(RepairCycleDetail detail) {
        return RepairCycleResponse.from(detail.cycle(), RepairRecordResponse.from(detail.record()));
    }
}
