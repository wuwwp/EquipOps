package com.equipops.telemetry.web;

import java.math.BigDecimal;
import java.time.Instant;

public record TelemetryHistoryItemResponse(
        String source_event_id,
        Instant occurred_at,
        Instant received_at,
        BigDecimal temperature_c,
        BigDecimal discharge_pressure_mpa,
        BigDecimal vibration_mm_s,
        BigDecimal current_a,
        String run_status) {
}