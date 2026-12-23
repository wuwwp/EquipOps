package com.equipops.telemetry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.Instant;

import org.junit.jupiter.api.Test;

class TelemetryPayloadParserTest {

    private static final String VALID = """
            {
              "source_event_id": "3F0E8E5A-6C1B-4E2F-9D0A-1B2C3D4E5F60",
              "device_code": "CP-01-001",
              "occurred_at": "2026-12-23T10:15:30.123+08:00",
              "temperature_c": 88.25,
              "discharge_pressure_mpa": 0.78,
              "vibration_mm_s": 3.1,
              "current_a": 30.5,
              "run_status": "running"
            }
            """;

    @Test
    void parsesValidPayloadAndNormalizesUuidAndTime() {
        TelemetryPayload payload = TelemetryPayloadParser.parse(VALID);

        assertThat(payload.sourceEventId()).isEqualTo("3f0e8e5a-6c1b-4e2f-9d0a-1b2c3d4e5f60");
        assertThat(payload.deviceCode()).isEqualTo("CP-01-001");
        assertThat(payload.occurredAt()).isEqualTo(Instant.parse("2026-12-23T02:15:30.123Z"));
        assertThat(payload.temperatureC()).isEqualByComparingTo(new BigDecimal("88.25"));
        assertThat(payload.dischargePressureMpa()).isEqualByComparingTo(new BigDecimal("0.78"));
        assertThat(payload.vibrationMmS()).isEqualByComparingTo(new BigDecimal("3.1"));
        assertThat(payload.currentA()).isEqualByComparingTo(new BigDecimal("30.5"));
        assertThat(payload.runStatus()).isEqualTo("running");
        assertThat(payload.downtime()).isFalse();
    }

    @Test
    void faultAndStoppedStatusesMarkDowntime() {
        assertThat(TelemetryPayloadParser.parse(VALID.replace("\"running\"", "\"fault\"")).downtime())
                .isTrue();
        assertThat(TelemetryPayloadParser.parse(VALID.replace("\"running\"", "\"stopped\"")).downtime())
                .isTrue();
        assertThat(TelemetryPayloadParser.parse(VALID.replace("\"running\"", "\"idle\"")).downtime())
                .isFalse();
    }

    @Test
    void rejectsUnknownField() {
        String json = VALID.replace("\"running\"", "\"running\", \"extra\": 1");
        assertThatThrownBy(() -> TelemetryPayloadParser.parse(json))
                .isInstanceOf(TelemetryValidationException.class)
                .hasMessageContaining("extra");
    }

    @Test
    void rejectsMissingField() {
        String json = VALID.replace("\"run_status\": \"running\"", "\"run_status\": \"running\"")
                .replace("\"current_a\": 30.5,", "");
        assertThatThrownBy(() -> TelemetryPayloadParser.parse(json))
                .isInstanceOf(TelemetryValidationException.class)
                .hasMessageContaining("current_a");
    }

    @Test
    void rejectsDuplicateJsonKey() {
        String json = VALID.replace("\"run_status\": \"running\"",
                "\"run_status\": \"running\", \"run_status\": \"fault\"");
        assertThatThrownBy(() -> TelemetryPayloadParser.parse(json))
                .isInstanceOf(TelemetryValidationException.class);
    }

    @Test
    void rejectsStringNumberAndOutOfRangeAndTooManyDecimals() {
        assertThatThrownBy(() -> TelemetryPayloadParser.parse(VALID.replace("88.25", "\"88.25\"")))
                .isInstanceOf(TelemetryValidationException.class);
        assertThatThrownBy(() -> TelemetryPayloadParser.parse(VALID.replace("88.25", "300.01")))
                .isInstanceOf(TelemetryValidationException.class)
                .hasMessageContaining("temperature_c");
        assertThatThrownBy(() -> TelemetryPayloadParser.parse(VALID.replace("88.25", "88.256")))
                .isInstanceOf(TelemetryValidationException.class);
        assertThatThrownBy(() -> TelemetryPayloadParser.parse(VALID.replace("0.78", "-0.01")))
                .isInstanceOf(TelemetryValidationException.class)
                .hasMessageContaining("discharge_pressure_mpa");
    }

    @Test
    void rejectsInvalidUuidTimeAndRunStatus() {
        assertThatThrownBy(() -> TelemetryPayloadParser.parse(
                VALID.replace("3F0E8E5A-6C1B-4E2F-9D0A-1B2C3D4E5F60", "not-a-uuid")))
                .isInstanceOf(TelemetryValidationException.class)
                .hasMessageContaining("source_event_id");
        assertThatThrownBy(() -> TelemetryPayloadParser.parse(
                VALID.replace("2026-12-23T10:15:30.123+08:00", "2026-12-23 10:15:30")))
                .isInstanceOf(TelemetryValidationException.class)
                .hasMessageContaining("occurred_at");
        assertThatThrownBy(() -> TelemetryPayloadParser.parse(VALID.replace("\"running\"", "\"broken\"")))
                .isInstanceOf(TelemetryValidationException.class)
                .hasMessageContaining("run_status");
    }

    @Test
    void rejectsNonObjectAndBlankDevice() {
        assertThatThrownBy(() -> TelemetryPayloadParser.parse("[]"))
                .isInstanceOf(TelemetryValidationException.class);
        assertThatThrownBy(() -> TelemetryPayloadParser.parse(VALID.replace("CP-01-001", "  ")))
                .isInstanceOf(TelemetryValidationException.class)
                .hasMessageContaining("device_code");
    }
}