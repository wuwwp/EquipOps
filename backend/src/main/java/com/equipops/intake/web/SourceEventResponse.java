package com.equipops.intake.web;

import java.time.Instant;

import com.equipops.intake.IntakeRepository.SourceEventView;

public record SourceEventResponse(
        long event_row_id,
        long work_order_id,
        String source_type,
        String source_event_id,
        String event_type,
        Instant event_time,
        String source_fault_code,
        String raw_fault_text,
        String dedup_review_status,
        String dedup_review_reason,
        Long reviewed_by,
        Instant reviewed_at,
        String review_comment) {

    public static SourceEventResponse from(SourceEventView view) {
        return new SourceEventResponse(
                view.eventRowId(),
                view.workOrderId(),
                view.sourceType(),
                view.sourceEventId(),
                view.eventType(),
                view.eventTime(),
                view.sourceFaultCode(),
                view.rawFaultText(),
                view.dedupReviewStatus(),
                view.dedupReviewReason(),
                view.reviewedBy(),
                view.reviewedAt(),
                view.reviewComment());
    }
}
