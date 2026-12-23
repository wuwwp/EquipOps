package com.equipops.telemetry;

import java.math.BigDecimal;
import java.util.List;

import org.springframework.stereotype.Component;

/**
 * Demo threshold policy with hysteresis. Evaluation order is fixed:
 * overheat -> low_pressure -> vibration, so audit and WebSocket ordering stays
 * deterministic when a sample crosses multiple thresholds at once.
 */
@Component
public class TelemetryThresholdEvaluator {

    public record RuleEvaluation(
            String faultTypeCode,
            String faultTypeName,
            String metricLabel,
            String unit,
            BigDecimal value,
            BigDecimal trigger,
            BigDecimal recover,
            boolean lowerIsBad) {

        public boolean triggered() {
            return lowerIsBad ? value.compareTo(trigger) <= 0 : value.compareTo(trigger) >= 0;
        }

        public boolean recovered() {
            return lowerIsBad ? value.compareTo(recover) >= 0 : value.compareTo(recover) <= 0;
        }

        public String displayValue() {
            return value.stripTrailingZeros().toPlainString();
        }

        public String displayThreshold(BigDecimal threshold) {
            return threshold.stripTrailingZeros().toPlainString();
        }
    }

    private final TelemetryProperties properties;

    public TelemetryThresholdEvaluator(TelemetryProperties properties) {
        this.properties = properties;
    }

    public List<RuleEvaluation> evaluate(TelemetryPayload payload) {
        TelemetryProperties.Thresholds thresholds = properties.thresholds();
        TelemetryProperties.Rule overheat = thresholds.overheat();
        TelemetryProperties.Rule lowPressure = thresholds.lowPressure();
        TelemetryProperties.Rule vibration = thresholds.vibration();
        return List.of(
                new RuleEvaluation("overheat", "排气温度高", "排气温度", "℃",
                        payload.temperatureC(), overheat.trigger(), overheat.recover(), false),
                new RuleEvaluation("low_pressure", "排气压力低", "排气压力", "MPa",
                        payload.dischargePressureMpa(), lowPressure.trigger(), lowPressure.recover(), true),
                new RuleEvaluation("vibration", "振动异常", "振动", "mm/s",
                        payload.vibrationMmS(), vibration.trigger(), vibration.recover(), false));
    }
}