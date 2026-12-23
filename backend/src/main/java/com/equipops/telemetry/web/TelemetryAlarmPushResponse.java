package com.equipops.telemetry.web;

import java.time.Instant;

/**
 * WebSocket "alarm" frame payload. action is one of:
 * triggered (new alarm episode or new work order), aggregated (same episode),
 * recovered (metric returned to hysteresis range and active episode closed).
 */
public record TelemetryAlarmPushResponse(
        String action,
        long equipment_id,
        String asset_code,
        String fault_type_code,
        String fault_type_name,
        Long episode_id,
        Long work_order_id,
        String order_no,
        Integer occurrence_count,
        Instant recovered_at,
        Instant occurred_at) {
}