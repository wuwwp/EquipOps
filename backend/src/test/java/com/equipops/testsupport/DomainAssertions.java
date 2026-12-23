package com.equipops.testsupport;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.Map;

/**
 * Strict assertions for Java domain maps (for example audit before/after
 * snapshots) and direct domain values. Keys must exist, booleans and integral
 * numbers must keep their exact Java wrapper types and values. Map values
 * require exact BigDecimal equality (value, type and scale); direct domain
 * values compare BigDecimal numerically, matching the original domain getter
 * assertions.
 */
public final class DomainAssertions {

    private DomainAssertions() {
    }

    public static void assertFields(Map<String, Object> actual, Object... keyValues) {
        assertThat(keyValues.length % 2).as("key/value pairs").isZero();
        for (int index = 0; index < keyValues.length; index += 2) {
            String key = (String) keyValues[index];
            Object expected = keyValues[index + 1];
            assertThat(actual).as("domain map must contain field '%s'", key).containsKey(key);
            Object value = actual.get(key);
            if (expected == null) {
                assertThat(value).as("field %s", key).isNull();
            } else if (expected instanceof Boolean expectedBoolean) {
                assertThat(value).as("field %s must be a Boolean", key)
                        .isInstanceOf(Boolean.class)
                        .isEqualTo(expectedBoolean);
            } else if (expected instanceof BigDecimal expectedDecimal) {
                assertThat(value).as("field %s must be a BigDecimal", key)
                        .isInstanceOf(BigDecimal.class)
                        .isEqualTo(expectedDecimal);
            } else if (TestValues.isIntegral(expected)) {
                assertThat(value).as("field %s must be an integral number", key)
                        .matches(TestValues::isIntegral);
                assertThat(value).as("field %s must be %s", key, expected.getClass().getSimpleName())
                        .isInstanceOf(expected.getClass())
                        .isEqualTo(expected);
            } else {
                assertThat(value).as("field %s", key).isEqualTo(expected);
            }
        }
    }

    public static void assertValues(Object... actualExpected) {
        assertThat(actualExpected.length % 2).as("actual/expected pairs").isZero();
        for (int index = 0; index < actualExpected.length; index += 2) {
            Object actual = actualExpected[index];
            Object expected = actualExpected[index + 1];
            String description = "value #" + (index / 2);
            if (expected == null) {
                assertThat(actual).as(description).isNull();
            } else if (actual instanceof BigDecimal decimal && expected instanceof BigDecimal expectedDecimal) {
                assertThat(decimal).as(description).isEqualByComparingTo(expectedDecimal);
            } else if (actual instanceof BigDecimal decimal && expected instanceof String expectedText) {
                assertThat(decimal).as(description).isEqualByComparingTo(expectedText);
            } else {
                assertThat(actual).as(description).isEqualTo(expected);
            }
        }
    }
}
