package com.equipops.telemetry.web;

import java.math.BigDecimal;
import java.time.Instant;

public record TelemetryItemResponse(
        long equipment_id,
        String asset_code,
        String equipment_name,
        String equipment_status,
        boolean online,
        Instant last_seen_at,
        Instant occurred_at,
        BigDecimal temperature_c,
        BigDecimal discharge_pressure_mpa,
        BigDecimal vibration_mm_s,
        BigDecimal current_a,
        String run_status,
        long active_alarm_count,
        boolean simulated) {
}