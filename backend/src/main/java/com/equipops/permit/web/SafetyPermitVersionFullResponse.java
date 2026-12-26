package com.equipops.permit.web;

import java.time.Instant;
import java.util.List;

import com.equipops.permit.PermitRepository.PermitRecord;

public record SafetyPermitVersionFullResponse(
        long id,
        long work_order_id,
        int version,
        String risk_level,
        String result,
        Instant evaluated_at,
        Long created_by,
        Instant created_at,
        Instant valid_from,
        Instant valid_until,
        List<SafetyPermitCheckFullResponse> checks) {

    public static SafetyPermitVersionFullResponse from(PermitRecord permit) {
        return new SafetyPermitVersionFullResponse(
                permit.id(),
                permit.workOrderId(),
                permit.version(),
                permit.riskLevel(),
                permit.result(),
                permit.evaluatedAt(),
                permit.createdBy(),
                permit.createdAt(),
                permit.validFrom(),
                permit.validUntil(),
                permit.checks().stream().map(SafetyPermitCheckFullResponse::from).toList());
    }
}
