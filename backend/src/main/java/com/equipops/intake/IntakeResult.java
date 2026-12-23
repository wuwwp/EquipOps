package com.equipops.intake;

public record IntakeResult(
        int status,
        long workOrderId,
        String orderNo,
        String workOrderStatus,
        String sourceEventId,
        boolean merged,
        boolean duplicate,
        String dedupReviewStatus,
        String dedupReviewReason,
        Long alarmEpisodeId,
        boolean aggregated) {
}