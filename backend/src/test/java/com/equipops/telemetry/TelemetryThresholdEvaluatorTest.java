package com.equipops.telemetry;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.equipops.telemetry.TelemetryThresholdEvaluator.RuleEvaluation;

class TelemetryThresholdEvaluatorTest {

    private final TelemetryThresholdEvaluator evaluator =
            new TelemetryThresholdEvaluator(new TelemetryProperties(Duration.ofSeconds(30), null, null));

    private static TelemetryPayload payload(String temperature, String pressure, String vibration) {
        return new TelemetryPayload(
                UUID.randomUUID().toString(), "CP-01-001", Instant.parse("2026-12-17T01:00:00Z"),
                new BigDecimal(temperature), new BigDecimal(pressure), new BigDecimal(vibration),
                new BigDecimal("30.0"), "running");
    }

    @Test
    void evaluatesRulesInFixedOrderWithDemoThresholds() {
        List<RuleEvaluation> rules = evaluator.evaluate(payload("100.0", "0.55", "7.1"));

        assertThat(rules).extracting(RuleEvaluation::faultTypeCode)
                .containsExactly("overheat", "low_pressure", "vibration");
        assertThat(rules).allMatch(RuleEvaluation::triggered);
        assertThat(rules).noneMatch(RuleEvaluation::recovered);
        assertThat(rules.get(0).displayValue()).isEqualTo("100");
        assertThat(rules.get(0).displayThreshold(rules.get(0).trigger())).isEqualTo("100");
    }

    @Test
    void hysteresisBandNeitherTriggersNorRecovers() {
        List<RuleEvaluation> rules = evaluator.evaluate(payload("97.5", "0.60", "6.5"));

        assertThat(rules.get(0).triggered()).isFalse();
        assertThat(rules.get(0).recovered()).isFalse();
        assertThat(rules.get(1).triggered()).isFalse();
        assertThat(rules.get(1).recovered()).isFalse();
        assertThat(rules.get(2).triggered()).isFalse();
        assertThat(rules.get(2).recovered()).isFalse();
    }

    @Test
    void recoveryRequiresHysteresisThreshold() {
        List<RuleEvaluation> boundaries = evaluator.evaluate(payload("95.0", "0.65", "6.0"));
        assertThat(boundaries).noneMatch(RuleEvaluation::triggered);
        assertThat(boundaries).allMatch(RuleEvaluation::recovered);

        List<RuleEvaluation> normal = evaluator.evaluate(payload("85.0", "0.78", "3.2"));
        assertThat(normal).noneMatch(RuleEvaluation::triggered);
        assertThat(normal).allMatch(RuleEvaluation::recovered);
    }

    @Test
    void lowPressureUsesLowerIsBadDirection() {
        RuleEvaluation lowPressure = evaluator.evaluate(payload("85.0", "0.40", "3.0")).get(1);
        assertThat(lowPressure.lowerIsBad()).isTrue();
        assertThat(lowPressure.triggered()).isTrue();
        assertThat(lowPressure.recovered()).isFalse();
        assertThat(lowPressure.displayValue()).isEqualTo("0.4");
    }
}