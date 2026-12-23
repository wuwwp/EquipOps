package com.equipops.telemetry.web;

import java.util.List;

public record TelemetryHistoryResponse(
        long equipment_id,
        String asset_code,
        int limit,
        List<TelemetryHistoryItemResponse> items) {
}