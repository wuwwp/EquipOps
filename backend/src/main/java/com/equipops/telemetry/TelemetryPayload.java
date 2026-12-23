package com.equipops.telemetry;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * Normalized telemetry sample after strict validation. Numeric fields keep
 * their original scale (<= 2) and are stored with the device code taken from
 * the catalog row, not from the raw MQTT payload. Two decimals match the
 * canonical JSON hash precision used by equipment_event.payload_hash.
 */
public record TelemetryPayload(
        String sourceEventId,
        String deviceCode,
        Instant occurredAt,
        BigDecimal temperatureC,
        BigDecimal dischargePressureMpa,
        BigDecimal vibrationMmS,
        BigDecimal currentA,
        String runStatus) {

    public boolean downtime() {
        return "fault".equals(runStatus) || "stopped".equals(runStatus);
    }
}