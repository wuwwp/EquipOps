package com.equipops.testsupport;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;

/**
 * Strict assertions for JDBC row maps returned by {@code queryForMap}. Column
 * presence is always checked, booleans are converted only from Boolean or
 * integral 0/1, timestamps accept only JDBC/time types, integral expectations
 * reject fractional values instead of truncating them, DECIMAL expectations
 * require BigDecimal values (compared numerically), and string expectations
 * require String values.
 */
public final class JdbcRowAssertions {

    private JdbcRowAssertions() {
    }

    public static void assertFields(Map<String, Object> row, Object... columnValues) {
        assertThat(columnValues.length % 2).as("column/value pairs").isZero();
        for (int index = 0; index < columnValues.length; index += 2) {
            String column = (String) columnValues[index];
            Object expected = columnValues[index + 1];
            assertThat(row).as("JDBC row must contain column '%s'", column).containsKey(column);
            Object actual = row.get(column);
            if (expected == null) {
                assertThat(actual).as("column %s", column).isNull();
            } else if (expected instanceof Boolean expectedBoolean) {
                assertThat(TestValues.jdbcBoolean(actual, column)).as("column %s", column)
                        .isEqualTo(expectedBoolean);
            } else if (expected instanceof Instant instant) {
                try {
                    assertThat(TestValues.timestamp(actual)).as("column %s", column).isEqualTo(instant);
                } catch (IllegalArgumentException exception) {
                    throw new IllegalArgumentException(
                            "column " + column + ": " + exception.getMessage(), exception);
                }
            } else if (expected instanceof BigDecimal expectedDecimal) {
                assertThat(actual).as("column %s must be a BigDecimal", column)
                        .isInstanceOf(BigDecimal.class);
                assertThat((BigDecimal) actual).as("column %s", column)
                        .isEqualByComparingTo(expectedDecimal);
            } else if (TestValues.isIntegral(expected)) {
                assertIntegralColumn(column, actual, expected);
            } else if (expected instanceof String expectedString) {
                assertThat(actual).as("column %s must be a String", column)
                        .isInstanceOf(String.class)
                        .isEqualTo(expectedString);
            } else {
                assertThat(actual).as("column %s", column).isEqualTo(expected);
            }
        }
    }

    public static void assertBooleanColumn(Map<String, Object> row, String column, boolean expected) {
        assertThat(row).as("JDBC row must contain column '%s'", column).containsKey(column);
        Object actual = row.get(column);
        assertThat(TestValues.jdbcBoolean(actual, column)).as("column %s", column).isEqualTo(expected);
    }

    public static long longValue(Map<String, Object> row, String column) {
        assertThat(row).as("JDBC row must contain column '%s'", column).containsKey(column);
        return TestValues.integralLong(row.get(column), column);
    }

    public static int intValue(Map<String, Object> row, String column) {
        assertThat(row).as("JDBC row must contain column '%s'", column).containsKey(column);
        return TestValues.integralInt(row.get(column), column);
    }

    private static void assertIntegralColumn(String column, Object actual, Object expected) {
        assertThat(actual).as("column %s must be an integral JDBC value", column)
                .matches(TestValues::isIntegral);
        assertThat(TestValues.toBigInteger(actual)).as("column %s", column)
                .isEqualTo(TestValues.toBigInteger(expected));
    }
}
