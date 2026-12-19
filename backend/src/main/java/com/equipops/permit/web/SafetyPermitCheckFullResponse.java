package com.equipops.permit.web;

import java.time.Instant;

import com.equipops.permit.PermitRepository.PermitCheckRecord;

public record SafetyPermitCheckFullResponse(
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
        String review_comment,
        Instant created_at,
        Instant updated_at) {

    public static SafetyPermitCheckFullResponse from(PermitCheckRecord record) {
        return new SafetyPermitCheckFullResponse(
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
                record.reviewComment(),
                record.createdAt(),
                record.updatedAt());
    }
}
