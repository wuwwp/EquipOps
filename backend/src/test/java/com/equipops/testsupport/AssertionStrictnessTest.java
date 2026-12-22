package com.equipops.testsupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.json.JsonMapper;

/**
 * Negative tests proving the shared assertion helpers reject missing fields,
 * wrong value types, lossy numeric conversions and invalid JDBC booleans.
 */
class AssertionStrictnessTest {

    @Test
    void jsonAssertionsRequireFieldPresenceEvenWhenExpectedValueIsNull() {
        Map<String, Object> withNull = new HashMap<>();
        withNull.put("reporter_id", null);

        assertThatCode(() -> JsonAssertions.assertFields(withNull, "reporter_id", null))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> JsonAssertions.assertFields(Map.of(), "reporter_id", null))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("reporter_id");
    }

    @Test
    void jsonBooleanAssertionsRejectStringNullNumberAndMissingValues() {
        assertThatCode(() -> JsonAssertions.assertFields(Map.of("merged", true), "merged", true))
                .doesNotThrowAnyException();
        assertThatCode(() -> JsonAssertions.assertFields(Map.of("merged", false), "merged", false))
                .doesNotThrowAnyException();

        assertThatThrownBy(() -> JsonAssertions.assertFields(Map.of("merged", "true"), "merged", true))
                .isInstanceOf(AssertionError.class).hasMessageContaining("merged");
        assertThatThrownBy(() -> JsonAssertions.assertFields(Map.of("merged", false), "merged", true))
                .isInstanceOf(AssertionError.class).hasMessageContaining("merged");
        Map<String, Object> nullValue = new HashMap<>();
        nullValue.put("duplicate", null);
        assertThatThrownBy(() -> JsonAssertions.assertFields(nullValue, "duplicate", false))
                .isInstanceOf(AssertionError.class).hasMessageContaining("duplicate");
        assertThatThrownBy(() -> JsonAssertions.assertFields(Map.of("is_downtime", 1), "is_downtime", true))
                .isInstanceOf(AssertionError.class).hasMessageContaining("is_downtime");
        assertThatThrownBy(() -> JsonAssertions.assertFields(Map.of(), "merged", false))
                .isInstanceOf(AssertionError.class).hasMessageContaining("merged");
    }

    @Test
    void jsonIntegerAssertionsRejectFractionalStringAndMissingValues() {
        assertThatCode(() -> JsonAssertions.assertFields(Map.of("id", 1), "id", 1L))
                .doesNotThrowAnyException();
        assertThatCode(() -> JsonAssertions.assertFields(Map.of("id", 1L), "id", 1))
                .doesNotThrowAnyException();

        assertThatThrownBy(() -> JsonAssertions.assertFields(Map.of("id", 1.5d), "id", 1L))
                .isInstanceOf(AssertionError.class).hasMessageContaining("id");
        assertThatThrownBy(() -> JsonAssertions.assertFields(Map.of("id", 1.0d), "id", 1L))
                .isInstanceOf(AssertionError.class).hasMessageContaining("id");
        assertThatThrownBy(() -> JsonAssertions.assertFields(Map.of("id", "1"), "id", 1L))
                .isInstanceOf(AssertionError.class).hasMessageContaining("id");
        assertThatThrownBy(() -> JsonAssertions.assertFields(Map.of(), "id", 1L))
                .isInstanceOf(AssertionError.class).hasMessageContaining("id");
        assertThatThrownBy(() -> JsonAssertions.longValue(Map.of("id", 1.5d), "id"))
                .isInstanceOf(AssertionError.class).hasMessageContaining("id");
        assertThatThrownBy(() -> JsonAssertions.intValue(Map.of("total", 2147483648L), "total"))
                .isInstanceOf(AssertionError.class).hasMessageContaining("total");
    }

    @Test
    void domainAuditAssertionsRequirePresentFieldsAndExactTypes() {
        Map<String, Object> auditAfter = new HashMap<>();
        auditAfter.put("reporter_id", null);
        auditAfter.put("to_status", null);
        auditAfter.put("cancel_reason", null);
        assertThatCode(() -> DomainAssertions.assertFields(auditAfter,
                "reporter_id", null, "to_status", null, "cancel_reason", null))
                .doesNotThrowAnyException();

        assertThatThrownBy(() -> DomainAssertions.assertFields(Map.of(), "reporter_id", null))
                .isInstanceOf(AssertionError.class).hasMessageContaining("reporter_id");
        assertThatThrownBy(() -> DomainAssertions.assertFields(Map.of("to_status", "returned"), "to_status", null))
                .isInstanceOf(AssertionError.class).hasMessageContaining("to_status");
        assertThatThrownBy(() -> DomainAssertions.assertFields(Map.of(), "cancel_reason", null))
                .isInstanceOf(AssertionError.class).hasMessageContaining("cancel_reason");
        assertThatThrownBy(() -> DomainAssertions.assertFields(Map.of("is_downtime", "true"), "is_downtime", true))
                .isInstanceOf(AssertionError.class).hasMessageContaining("is_downtime");
        assertThatThrownBy(() -> DomainAssertions.assertFields(Map.of("is_downtime", 1), "is_downtime", true))
                .isInstanceOf(AssertionError.class).hasMessageContaining("is_downtime");
        assertThatThrownBy(() -> DomainAssertions.assertFields(Map.of("id", 1.5d), "id", 1L))
                .isInstanceOf(AssertionError.class).hasMessageContaining("id");
        assertThatThrownBy(() -> DomainAssertions.assertValues(new BigDecimal("1.50"), "1.00"))
                .isInstanceOf(AssertionError.class);
        assertThatCode(() -> DomainAssertions.assertValues(new BigDecimal("1.00"), "1.0"))
                .doesNotThrowAnyException();
    }

    @Test
    void domainAuditDecimalAssertionsKeepExactScale() {
        assertThatCode(() -> DomainAssertions.assertFields(
                Map.of("on_hand_quantity", new BigDecimal("2.50")),
                "on_hand_quantity", new BigDecimal("2.50")))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> DomainAssertions.assertFields(
                Map.of("on_hand_quantity", new BigDecimal("2.5")),
                "on_hand_quantity", new BigDecimal("2.50")))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("on_hand_quantity");
        assertThatThrownBy(() -> DomainAssertions.assertFields(
                Map.of("on_hand_quantity", new BigDecimal("2.500")),
                "on_hand_quantity", new BigDecimal("2.50")))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("on_hand_quantity");
        assertThatThrownBy(() -> DomainAssertions.assertFields(
                Map.of("on_hand_quantity", "2.50"),
                "on_hand_quantity", new BigDecimal("2.50")))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("on_hand_quantity");
    }

    @Test
    void jdbcAssertionsDistinguishPresentNullFromMissingAndUseStrictBooleans() {
        Map<String, Object> row = new HashMap<>();
        row.put("reporter_id", null);
        assertThatCode(() -> JdbcRowAssertions.assertFields(row, "reporter_id", null))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> JdbcRowAssertions.assertFields(Map.of(), "reporter_id", null))
                .isInstanceOf(AssertionError.class).hasMessageContaining("reporter_id");

        assertThatCode(() -> JdbcRowAssertions.assertFields(Map.of("required", true), "required", true))
                .doesNotThrowAnyException();
        assertThatCode(() -> JdbcRowAssertions.assertFields(Map.of("required", 1), "required", true))
                .doesNotThrowAnyException();
        assertThatCode(() -> JdbcRowAssertions.assertFields(Map.of("required", 0L), "required", false))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> JdbcRowAssertions.assertFields(Map.of("required", "true"), "required", true))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("required");
        assertThatThrownBy(() -> JdbcRowAssertions.assertFields(Map.of("required", "false"), "required", false))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("required");
        Map<String, Object> nullRequired = new HashMap<>();
        nullRequired.put("required", null);
        assertThatThrownBy(() -> JdbcRowAssertions.assertFields(nullRequired, "required", false))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("required");
        assertThatThrownBy(() -> JdbcRowAssertions.assertFields(Map.of("required", 2), "required", true))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("required");
        assertThatThrownBy(() -> JdbcRowAssertions.assertFields(Map.of("required", 0.5d), "required", false))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("required");

        assertThatThrownBy(() -> TestValues.jdbcBoolean(null, "is_rework"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("is_rework");
        assertThatThrownBy(() -> JdbcRowAssertions.assertBooleanColumn(Map.of(), "is_rework", false))
                .isInstanceOf(AssertionError.class).hasMessageContaining("is_rework");
    }

    @Test
    void jdbcNumericAssertionsRejectFractionsAndLossyConversions() {
        assertThatCode(() -> JdbcRowAssertions.assertFields(Map.of("id", 1L), "id", 1))
                .doesNotThrowAnyException();
        assertThatCode(() -> JdbcRowAssertions.assertFields(Map.of("id", 1), "id", 1L))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> JdbcRowAssertions.assertFields(Map.of("id", new BigDecimal("1.50")), "id", 1L))
                .isInstanceOf(AssertionError.class).hasMessageContaining("id");
        assertThatThrownBy(() -> JdbcRowAssertions.assertFields(Map.of("id", 1.5d), "id", 1L))
                .isInstanceOf(AssertionError.class).hasMessageContaining("id");
        assertThatThrownBy(() -> JdbcRowAssertions.assertFields(Map.of("id", "1"), "id", 1L))
                .isInstanceOf(AssertionError.class).hasMessageContaining("id");
        assertThatThrownBy(() -> JdbcRowAssertions.longValue(Map.of("id", 1.5d), "id"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("id");
        assertThatThrownBy(() -> JdbcRowAssertions.intValue(Map.of("status", 1.5d), "status"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("status");

        assertThatCode(() -> JdbcRowAssertions.assertFields(
                Map.of("quantity", new BigDecimal("1.00")), "quantity", new BigDecimal("1.0")))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> JdbcRowAssertions.assertFields(
                Map.of("quantity", "1.00"), "quantity", new BigDecimal("1.00")))
                .isInstanceOf(AssertionError.class).hasMessageContaining("quantity");
        assertThatCode(() -> JdbcRowAssertions.assertFields(
                Map.of("created_at", java.sql.Timestamp.valueOf(
                        java.time.LocalDateTime.of(2026, 12, 17, 1, 0))),
                "created_at", Instant.parse("2026-12-17T01:00:00Z")))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> JdbcRowAssertions.assertFields(
                Map.of("created_at", "2026-12-17T01:00:00Z"),
                "created_at", Instant.parse("2026-12-17T01:00:00Z")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("created_at");
        assertThat(TestValues.integralLong(1L, "id")).isEqualTo(1L);
        assertThatThrownBy(() -> TestValues.integralLong(1.5d, "id"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("id");
    }

    @Test
    void jdbcDecimalAssertionsRequireBigDecimalAndStringsRequireString() {
        assertThatCode(() -> JdbcRowAssertions.assertFields(
                Map.of("quantity", new BigDecimal("3.00")), "quantity", new BigDecimal("3.00")))
                .doesNotThrowAnyException();
        assertThatCode(() -> JdbcRowAssertions.assertFields(
                Map.of("quantity", new BigDecimal("3.0")), "quantity", new BigDecimal("3.00")))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> JdbcRowAssertions.assertFields(
                Map.of("quantity", "3.00"), "quantity", new BigDecimal("3.00")))
                .isInstanceOf(AssertionError.class).hasMessageContaining("quantity");
        assertThatThrownBy(() -> JdbcRowAssertions.assertFields(
                Map.of("quantity", 3.0d), "quantity", new BigDecimal("3.00")))
                .isInstanceOf(AssertionError.class).hasMessageContaining("quantity");
        assertThatThrownBy(() -> JdbcRowAssertions.assertFields(
                Map.of("quantity", 3), "quantity", new BigDecimal("3.00")))
                .isInstanceOf(AssertionError.class).hasMessageContaining("quantity");
        assertThatThrownBy(() -> JdbcRowAssertions.assertFields(
                Map.of("quantity", new BigDecimal("3.00")), "quantity", "3.00"))
                .isInstanceOf(AssertionError.class).hasMessageContaining("quantity");
        assertThatCode(() -> JdbcRowAssertions.assertFields(
                Map.of("status", "pending_dispatch"), "status", "pending_dispatch"))
                .doesNotThrowAnyException();
        assertThatThrownBy(() -> JdbcRowAssertions.assertFields(
                Map.of("status", 1), "status", "pending_dispatch"))
                .isInstanceOf(AssertionError.class).hasMessageContaining("status");
    }

    @Test
    @SuppressWarnings("unchecked")
    void httpAssertionFailuresIncludeScenarioAndPreserveCause() {
        HttpTestSupport support = new HttpTestSupport() {
        };
        support.jsonMapper = JsonMapper.builder().build();

        HttpResponse<String> malformed = mock(HttpResponse.class);
        when(malformed.statusCode()).thenReturn(400);
        when(malformed.body()).thenReturn("{");
        assertThatThrownBy(() -> support.assertError(malformed, 400, "VALIDATION_ERROR", "malformed json"))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("malformed json")
                .hasCauseInstanceOf(RuntimeException.class);

        HttpResponse<String> missingCode = mock(HttpResponse.class);
        when(missingCode.statusCode()).thenReturn(400);
        when(missingCode.body()).thenReturn("{}");
        assertThatThrownBy(() -> support.assertError(missingCode, 400, "VALIDATION_ERROR", "missing code field"))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("missing code field");

        HttpResponse<String> wrongCodeType = mock(HttpResponse.class);
        when(wrongCodeType.statusCode()).thenReturn(400);
        when(wrongCodeType.body()).thenReturn("{\"code\":123}");
        assertThatThrownBy(() -> support.assertError(wrongCodeType, 400, "VALIDATION_ERROR", "wrong code type"))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("wrong code type");
    }
}
