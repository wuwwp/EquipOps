package com.equipops.telemetry;

import java.util.List;

import com.equipops.telemetry.web.TelemetryAlarmPushResponse;
import com.equipops.telemetry.web.TelemetryItemResponse;

/**
 * Result of one MQTT telemetry ingestion. stored=false means duplicate or
 * rejected (rejections throw TelemetryValidationException instead). The hub
 * publishes frames only after the transaction has committed.
 */
public record TelemetryIngestOutcome(
        boolean stored,
        boolean duplicate,
        TelemetryItemResponse telemetry,
        List<TelemetryAlarmPushResponse> alarms) {
}