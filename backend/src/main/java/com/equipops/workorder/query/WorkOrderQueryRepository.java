package com.equipops.workorder.query;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import com.equipops.shared.security.WorkOrderScope;

/**
 * Read-only work-order projection port. Joins equipment and fault type for the
 * frozen basic block and applies the trusted scope in the query itself.
 */
public interface WorkOrderQueryRepository {

    record WorkOrderRow(
            long id,
            String orderNo,
            long equipmentId,
            String equipmentAssetCode,
            String equipmentName,
            String workshop,
            String equipmentType,
            String status,
            String faultTypeCode,
            String faultTypeName,
            String priority,
            String title,
            String description,
            boolean isDowntime,
            Long reporterId,
            Long assignedTo,
            Long assignedBy,
            Instant assignedAt,
            Instant acceptedAt,
            Instant startRepairAt,
            Instant submitAcceptanceAt,
            Instant firstSubmittedAt,
            Instant acceptedAcceptanceAt,
            Instant closedAt,
            Long closedBy,
            String cancelReason,
            String slaClass,
            Instant createdAt,
            Instant updatedAt) {
    }

    record WorkOrderFilter(
            String status,
            Long equipmentId,
            Long assignedTo,
            String faultTypeCode,
            String slaClass) {
    }

    /** Minimal projection for authorization/scope rechecks (no fault-type join). */
    record WorkOrderAccessRow(long id, String workshop, Long reporterId, Long assignedTo) {
    }

    List<WorkOrderRow> findWorkOrders(WorkOrderFilter filter, WorkOrderScope scope, int page, int size);

    long countWorkOrders(WorkOrderFilter filter, WorkOrderScope scope);

    Optional<WorkOrderRow> findWorkOrderById(long id);

    Optional<WorkOrderAccessRow> findWorkOrderAccessById(long id);

    boolean hasSparePartLink(long workOrderId);
}
