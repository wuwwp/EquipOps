package com.equipops.permit;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import com.equipops.permit.PermitRepository.PermitCheckRecord;
import com.equipops.permit.PermitRepository.WorkOrderLockRecord;
import com.equipops.permit.PermitRepository.WorkOrderScopeRecord;

@Mapper
public interface PermitMapper {

    record PermitRow(
            long id,
            long workOrderId,
            int version,
            String riskLevel,
            String result,
            Instant evaluatedAt,
            Long createdBy,
            Instant createdAt,
            Instant validFrom,
            Instant validUntil) {
    }

    WorkOrderLockRecord lockWorkOrder(@Param("workOrderId") long workOrderId);

    WorkOrderScopeRecord findWorkOrderScope(@Param("workOrderId") long workOrderId);

    String findWorkOrderSlaClass(@Param("workOrderId") long workOrderId);

    PermitRow findLatestPermit(@Param("workOrderId") long workOrderId);

    List<PermitRow> findAllPermits(@Param("workOrderId") long workOrderId);

    List<PermitCheckRecord> findChecks(@Param("permitId") long permitId);

    int insertPermit(Map<String, Object> values);

    int insertPermitCheck(Map<String, Object> values);
}