package com.equipops.testsupport;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.Map;


/**
 * Strict assertions for maps parsed from JSON request/response bodies. Every
 * key must be present; null and missing are distinct; booleans must be JSON
 * booleans; integral expectations reject floating-point representations.
 */
public final class JsonAssertions {

    private JsonAssertions() {
    }

    public static void assertFields(Map<String, Object> actual, Object... keyValues) {
        assertThat(keyValues.length % 2).as("key/value pairs").isZero();
        for (int index = 0; index < keyValues.length; index += 2) {
            String key = (String) keyValues[index];
            Object expected = keyValues[index + 1];
            assertThat(actual).as("JSON object must contain field '%s'", key).containsKey(key);
            Object value = actual.get(key);
            if (expected == null) {
                assertThat(value).as("field %s", key).isNull();
            } else if (expected instanceof Boolean expectedBoolean) {
                assertThat(value).as("field %s must be a JSON boolean", key)
                        .isInstanceOf(Boolean.class)
                        .isEqualTo(expectedBoolean);
            } else if (expected instanceof String expectedString) {
                assertThat(value).as("field %s must be a JSON string", key)
                        .isInstanceOf(String.class)
                        .isEqualTo(expectedString);
            } else if (TestValues.isIntegral(expected)) {
                assertThat(value).as("field %s must be an integral JSON number", key)
                        .matches(TestValues::isIntegral);
                assertThat(TestValues.toBigInteger(value)).as("field %s", key)
                        .isEqualTo(TestValues.toBigInteger(expected));
            } else if (expected instanceof Double || expected instanceof Float) {
                assertThat(value).as("field %s must be a JSON number", key).isInstanceOf(Number.class);
                assertThat(((Number) value).doubleValue()).as("field %s", key)
                        .isEqualTo(((Number) expected).doubleValue());
            } else if (expected instanceof BigDecimal expectedDecimal) {
                assertThat(value).as("field %s must be a decimal", key).isInstanceOf(BigDecimal.class);
                assertThat((BigDecimal) value).as("field %s", key).isEqualByComparingTo(expectedDecimal);
            } else {
                assertThat(value).as("field %s", key).isEqualTo(expected);
            }
        }
    }

    public static long longValue(Map<String, Object> map, String key) {
        return integralValue(map, key);
    }

    public static int intValue(Map<String, Object> map, String key) {
        long value = integralValue(map, key);
        if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
            throw new AssertionError("Field " + key + " is out of int range: " + value);
        }
        return (int) value;
    }

    private static long integralValue(Map<String, Object> map, String key) {
        assertThat(map).as("JSON object must contain field '%s'", key).containsKey(key);
        Object value = map.get(key);
        if (!TestValues.isIntegral(value)) {
            throw new AssertionError("Field " + key + " must be an integral JSON number but was "
                    + (value == null ? "null" : value.getClass().getSimpleName() + "(" + value + ")"));
        }
        try {
            return TestValues.toBigInteger(value).longValueExact();
        } catch (ArithmeticException exception) {
            throw new AssertionError("Field " + key + " is out of long range: " + value, exception);
        }
    }
}
