package com.equipops.telemetry;

import java.math.BigDecimal;
import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Typed configuration for MQTT telemetry ingestion, threshold evaluation and
 * online-detection. Thresholds are clearly marked demo values and can be
 * overridden by environment variables for local demonstrations.
 */
@ConfigurationProperties(prefix = "equipops.telemetry")
public record TelemetryProperties(Duration staleAfter, Mqtt mqtt, Thresholds thresholds) {

    public TelemetryProperties {
        if (staleAfter == null || staleAfter.isZero() || staleAfter.isNegative()) {
            staleAfter = Duration.ofSeconds(30);
        }
        if (mqtt == null) {
            mqtt = new Mqtt(false, "tcp://127.0.0.1:1883", "equipops-backend", "", "",
                    "equipops/telemetry/+", 1);
        }
        if (thresholds == null) {
            thresholds = defaultThresholds();
        }
    }

    private static Thresholds defaultThresholds() {
        return new Thresholds(
                new Rule(new BigDecimal("100.0"), new BigDecimal("95.0")),
                new Rule(new BigDecimal("0.55"), new BigDecimal("0.65")),
                new Rule(new BigDecimal("7.1"), new BigDecimal("6.0")));
    }

    public record Mqtt(boolean enabled,
                       String brokerUrl,
                       String clientId,
                       String username,
                       String password,
                       String topic,
                       int qos) {
    }

    public record Thresholds(Rule overheat, Rule lowPressure, Rule vibration) {
    }

    public record Rule(BigDecimal trigger, BigDecimal recover) {
    }
}