package com.equipops.shared.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.Instant;

import org.junit.jupiter.api.Test;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

class JsonConventionsTest {

    record Sample(Instant occurredAt, BigDecimal quantity) {
    }

    private final JsonMapper mapper = mapper();

    private static JsonMapper mapper() {
        JsonMapper.Builder builder = JsonMapper.builder();
        new JsonConventionsConfig().equipOpsJsonMapperBuilderCustomizer().customize(builder);
        return builder.build();
    }

    @Test
    void serializesInstantAsIsoUtcAndDecimalAsString() {
        String json = mapper.writeValueAsString(
                new Sample(Instant.parse("2026-12-17T01:00:00Z"), new BigDecimal("12.50")));

        assertThat(json).isEqualTo("{\"occurredAt\":\"2026-12-17T01:00:00Z\",\"quantity\":\"12.50\"}");
    }

    @Test
    void serializesDecimalUsingPlainNotation() {
        String json = mapper.writeValueAsString(new Sample(Instant.parse("2026-12-17T01:00:00Z"), new BigDecimal("1E+3")));

        assertThat(json).contains("\"quantity\":\"1000\"");
    }

    @Test
    void deserializesDecimalStringAndInstantOffset() {
        Sample sample = mapper.readValue(
                "{\"occurredAt\":\"2026-12-17T09:00:00+08:00\",\"quantity\":\"12.50\"}", Sample.class);

        assertThat(sample.occurredAt()).isEqualTo(Instant.parse("2026-12-17T01:00:00Z"));
        assertThat(sample.quantity().toPlainString()).isEqualTo("12.50");
    }

    @Test
    void rejectsExponentNotationOnInput() {
        assertThatThrownBy(() -> mapper.readValue(
                "{\"occurredAt\":\"2026-12-17T01:00:00Z\",\"quantity\":\"1e3\"}", Sample.class))
                .isInstanceOf(JacksonException.class);
    }

    @Test
    void rejectsJsonNumberForDecimalField() {
        assertThatThrownBy(() -> mapper.readValue(
                "{\"occurredAt\":\"2026-12-17T01:00:00Z\",\"quantity\":12.5}", Sample.class))
                .isInstanceOf(JacksonException.class);
    }
}
