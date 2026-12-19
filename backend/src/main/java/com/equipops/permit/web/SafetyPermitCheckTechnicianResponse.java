package com.equipops.permit.web;

import java.time.Instant;

import com.equipops.permit.PermitRepository.PermitCheckRecord;

public record SafetyPermitCheckTechnicianResponse(
        long id,
        long permit_id,
        String check_code,
        String check_type,
        boolean required,
        String status,
        String evidence,
        Long submitted_by,
        Instant submitted_at,
        Long reviewed_by,
        Instant reviewed_at,
        Instant created_at,
        Instant updated_at) {

    public static SafetyPermitCheckTechnicianResponse from(PermitCheckRecord record) {
        return new SafetyPermitCheckTechnicianResponse(
                record.id(),
                record.permitId(),
                record.checkCode(),
                record.checkType(),
                record.required(),
                record.status(),
                record.evidence(),
                record.submittedBy(),
                record.submittedAt(),
                record.reviewedBy(),
                record.reviewedAt(),
                record.createdAt(),
                record.updatedAt());
    }
}
