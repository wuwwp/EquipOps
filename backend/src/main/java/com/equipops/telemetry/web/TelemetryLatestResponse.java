package com.equipops.telemetry.web;

import java.time.Instant;
import java.util.List;

public record TelemetryLatestResponse(
        Instant server_time,
        long stale_after_seconds,
        List<TelemetryItemResponse> items) {
}