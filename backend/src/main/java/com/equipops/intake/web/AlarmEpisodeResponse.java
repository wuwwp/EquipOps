package com.equipops.intake.web;

import java.time.Instant;

import com.equipops.intake.AlarmEpisodeService.AlarmEpisodeView;

public record AlarmEpisodeResponse(
        long id,
        long equipment_id,
        String asset_code,
        String fault_type_code,
        String fault_type_name,
        long work_order_id,
        String order_no,
        String status,
        Instant started_at,
        Instant last_seen_at,
        Instant recovered_at,
        int occurrence_count,
        Instant window_started_at,
        int window_count) {

    public static AlarmEpisodeResponse from(AlarmEpisodeView view) {
        return new AlarmEpisodeResponse(
                view.id(),
                view.equipmentId(),
                view.assetCode(),
                view.faultTypeCode(),
                view.faultTypeName(),
                view.workOrderId(),
                view.orderNo(),
                view.status(),
                view.startedAt(),
                view.lastSeenAt(),
                view.recoveredAt(),
                view.occurrenceCount(),
                view.windowStartedAt(),
                view.windowCount());
    }
}