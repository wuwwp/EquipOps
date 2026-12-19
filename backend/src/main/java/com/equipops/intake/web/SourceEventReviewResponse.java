package com.equipops.intake.web;

import java.time.Instant;

import com.equipops.intake.SourceEventService.ReviewResult;

public record SourceEventReviewResponse(
        long event_row_id,
        long work_order_id,
        String dedup_review_status,
        long reviewed_by,
        Instant reviewed_at,
        String review_comment) {

    public static SourceEventReviewResponse from(ReviewResult result) {
        return new SourceEventReviewResponse(
                result.eventRowId(),
                result.workOrderId(),
                result.dedupReviewStatus(),
                result.reviewedBy(),
                result.reviewedAt(),
                result.reviewComment());
    }
}
