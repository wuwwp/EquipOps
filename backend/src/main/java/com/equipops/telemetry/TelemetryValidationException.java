package com.equipops.telemetry;

/**
 * Invalid or rejected telemetry message. MQTT consumer logs and acknowledges
 * these messages (poison message must not loop forever); valid transient
 * database failures are handled explicitly in the subscriber.
 */
public class TelemetryValidationException extends RuntimeException {

    public TelemetryValidationException(String message) {
        super(message);
    }
}