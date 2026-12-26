package com.equipops.permit;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Repository;

import com.equipops.permit.PermitMapper.PermitRow;
import com.equipops.permit.PermitRepository.NewPermitCheck;
import com.equipops.permit.PermitRepository.PermitCheckRecord;
import com.equipops.permit.PermitRepository.PermitRecord;
import com.equipops.permit.PermitRepository.WorkOrderLockRecord;
import com.equipops.permit.PermitRepository.WorkOrderScopeRecord;

@Repository
public class MyBatisPermitRepository implements PermitRepository {

    private final PermitMapper mapper;

    public MyBatisPermitRepository(ObjectProvider<PermitMapper> mapperProvider) {
        this.mapper = mapperProvider.getIfAvailable();
    }

    private PermitMapper mapper() {
        if (mapper == null) {
            throw new IllegalStateException("PermitMapper is unavailable in this application context");
        }
        return mapper;
    }

    @Override
    public Optional<WorkOrderLockRecord> lockWorkOrder(long workOrderId) {
        return Optional.ofNullable(mapper().lockWorkOrder(workOrderId));
    }

    @Override
    public Optional<WorkOrderScopeRecord> findWorkOrderScope(long workOrderId) {
        return Optional.ofNullable(mapper().findWorkOrderScope(workOrderId));
    }

    @Override
    public Optional<String> findWorkOrderSlaClass(long workOrderId) {
        return Optional.ofNullable(mapper().findWorkOrderSlaClass(workOrderId));
    }

    @Override
    public Optional<PermitRecord> findLatestPermit(long workOrderId) {
        PermitRow row = mapper().findLatestPermit(workOrderId);
        if (row == null) {
            return Optional.empty();
        }
        return Optional.of(withChecks(row, mapper().findChecks(row.id())));
    }

    @Override
    public List<PermitRecord> findAllPermits(long workOrderId) {
        List<PermitRow> rows = mapper().findAllPermits(workOrderId);
        List<PermitRecord> result = new ArrayList<>(rows.size());
        for (PermitRow row : rows) {
            result.add(withChecks(row, mapper().findChecks(row.id())));
        }
        return result;
    }

    @Override
    public long insertPermit(long workOrderId, int version, String riskLevel, String result,
                             Instant evaluatedAt, Long createdBy, Instant createdAt,
                             Instant validFrom, Instant validUntil) {
        Map<String, Object> values = new HashMap<>();
        values.put("workOrderId", workOrderId);
        values.put("version", version);
        values.put("riskLevel", riskLevel);
        values.put("result", result);
        values.put("evaluatedAt", evaluatedAt);
        values.put("createdBy", createdBy);
        values.put("createdAt", createdAt);
        values.put("validFrom", validFrom);
        values.put("validUntil", validUntil);
        mapper().insertPermit(values);
        return requireKey(values, "safety permit");
    }

    @Override
    public long insertPermitCheck(long permitId, NewPermitCheck check) {
        Map<String, Object> values = new HashMap<>();
        values.put("permitId", permitId);
        values.put("checkCode", check.checkCode());
        values.put("checkType", check.checkType());
        values.put("required", check.required());
        values.put("status", check.status());
        values.put("evidence", check.evidence());
        values.put("submittedBy", check.submittedBy());
        values.put("submittedAt", check.submittedAt());
        values.put("reviewedBy", check.reviewedBy());
        values.put("reviewedAt", check.reviewedAt());
        values.put("reviewComment", check.reviewComment());
        values.put("createdAt", check.createdAt());
        values.put("updatedAt", check.updatedAt());
        mapper().insertPermitCheck(values);
        return requireKey(values, "safety permit check");
    }

    private static PermitRecord withChecks(PermitRow row, List<PermitCheckRecord> checks) {
        return new PermitRecord(
                row.id(), row.workOrderId(), row.version(), row.riskLevel(), row.result(),
                row.evaluatedAt(), row.createdBy(), row.createdAt(),
                row.validFrom(), row.validUntil(), checks);
    }

    private static long requireKey(Map<String, Object> values, String label) {
        Object key = values.get("id");
        if (!(key instanceof Number number)) {
            throw new IllegalStateException("Failed to obtain " + label + " id");
        }
        return number.longValue();
    }
}