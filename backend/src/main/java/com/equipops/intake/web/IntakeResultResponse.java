package com.equipops.intake.web;

import com.equipops.intake.IntakeResult;

public record IntakeResultResponse(
        long work_order_id,
        String order_no,
        String status,
        String source_event_id,
        boolean merged,
        boolean duplicate,
        String dedup_review_status,
        String dedup_review_reason,
        Long alarm_episode_id,
        boolean aggregated) {

    public static IntakeResultResponse from(IntakeResult result) {
        return new IntakeResultResponse(
                result.workOrderId(),
                result.orderNo(),
                result.workOrderStatus(),
                result.sourceEventId(),
                result.merged(),
                result.duplicate(),
                result.dedupReviewStatus(),
                result.dedupReviewReason(),
                result.alarmEpisodeId(),
                result.aggregated());
    }
}