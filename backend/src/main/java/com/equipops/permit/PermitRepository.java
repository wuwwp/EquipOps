package com.equipops.permit;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Persistence port for safety permit versions and their check items. All
 * methods participate in the caller's transaction.
 */
public interface PermitRepository {

    record WorkOrderLockRecord(
            long id,
            String orderNo,
            String status,
            Long assignedTo,
            String slaClass) {
    }

    record WorkOrderScopeRecord(
            long id,
            String orderNo,
            String status,
            Long assignedTo,
            Long reporterId,
            String slaClass,
            String workshop) {
    }

    record PermitCheckRecord(
            long id,
            long permitId,
            String checkCode,
            String checkType,
            boolean required,
            String status,
            String evidence,
            Long submittedBy,
            Instant submittedAt,
            Long reviewedBy,
            Instant reviewedAt,
            String reviewComment,
            Instant createdAt,
            Instant updatedAt) {
    }

    record PermitRecord(
            long id,
            long workOrderId,
            int version,
            String riskLevel,
            String result,
            Instant evaluatedAt,
            Long createdBy,
            Instant createdAt,
            Instant validFrom,
            Instant validUntil,
            List<PermitCheckRecord> checks) {
    }

    record NewPermitCheck(
            String checkCode,
            String checkType,
            boolean required,
            String status,
            String evidence,
            Long submittedBy,
            Instant submittedAt,
            Long reviewedBy,
            Instant reviewedAt,
            String reviewComment,
            Instant createdAt,
            Instant updatedAt) {
    }

    Optional<WorkOrderLockRecord> lockWorkOrder(long workOrderId);

    Optional<WorkOrderScopeRecord> findWorkOrderScope(long workOrderId);

    Optional<String> findWorkOrderSlaClass(long workOrderId);

    Optional<PermitRecord> findLatestPermit(long workOrderId);

    List<PermitRecord> findAllPermits(long workOrderId);

    long insertPermit(long workOrderId, int version, String riskLevel, String result,
                      Instant evaluatedAt, Long createdBy, Instant createdAt,
                      Instant validFrom, Instant validUntil);

    default long insertPermit(long workOrderId, int version, String riskLevel, String result,
                              Instant evaluatedAt, Long createdBy, Instant createdAt) {
        return insertPermit(workOrderId, version, riskLevel, result, evaluatedAt, createdBy,
                createdAt, null, null);
    }

    long insertPermitCheck(long permitId, NewPermitCheck check);
}
