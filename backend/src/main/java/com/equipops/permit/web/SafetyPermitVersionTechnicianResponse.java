package com.equipops.permit.web;

import java.time.Instant;
import java.util.List;

import com.equipops.permit.PermitRepository.PermitRecord;

public record SafetyPermitVersionTechnicianResponse(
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
        List<SafetyPermitCheckTechnicianResponse> checks) {

    public static SafetyPermitVersionTechnicianResponse from(PermitRecord permit) {
        return new SafetyPermitVersionTechnicianResponse(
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
                permit.checks().stream().map(SafetyPermitCheckTechnicianResponse::from).toList());
    }
}
