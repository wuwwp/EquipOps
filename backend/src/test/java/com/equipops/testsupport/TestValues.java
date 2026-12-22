package com.equipops.testsupport;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;

/**
 * Shared strict conversions for values read back from JDBC rows and malformed
 * HTTP request bytes. Conversions reject missing/incompatible representations
 * instead of silently coercing them.
 */
public final class TestValues {

    private TestValues() {
    }

    public static String jsonText(Object raw) {
        if (raw instanceof byte[] bytes) {
            return new String(bytes, StandardCharsets.UTF_8);
        }
        return String.valueOf(raw);
    }

    public static Instant timestamp(Object value) {
        if (value instanceof LocalDateTime localDateTime) {
            return localDateTime.toInstant(ZoneOffset.UTC);
        }
        if (value instanceof Timestamp timestamp) {
            return timestamp.toLocalDateTime().toInstant(ZoneOffset.UTC);
        }
        if (value instanceof OffsetDateTime offsetDateTime) {
            return offsetDateTime.toInstant();
        }
        throw new IllegalArgumentException("Unsupported timestamp value: " + describe(value));
    }

    /** Strict JDBC boolean conversion for MySQL TINYINT(1)/BIT columns. */
    public static boolean jdbcBoolean(Object value, String field) {
        if (value instanceof Boolean bool) {
            return bool;
        }
        if (isIntegral(value)) {
            BigInteger integral = toBigInteger(value);
            if (integral.equals(BigInteger.ZERO)) {
                return false;
            }
            if (integral.equals(BigInteger.ONE)) {
                return true;
            }
        }
        throw new IllegalArgumentException(
                "Expected JDBC boolean (Boolean or 0/1) for " + field + " but was " + describe(value));
    }

    public static boolean isIntegral(Object value) {
        return value instanceof Byte || value instanceof Short
                || value instanceof Integer || value instanceof Long
                || value instanceof BigInteger;
    }

    public static BigInteger toBigInteger(Object value) {
        if (value instanceof BigInteger bigInteger) {
            return bigInteger;
        }
        if (isIntegral(value)) {
            return BigInteger.valueOf(((Number) value).longValue());
        }
        throw new IllegalArgumentException("Expected integral number but was " + describe(value));
    }

    public static long integralLong(Object value, String field) {
        if (!isIntegral(value)) {
            throw new IllegalArgumentException(
                    "Expected integral number for " + field + " but was " + describe(value));
        }
        try {
            return toBigInteger(value).longValueExact();
        } catch (ArithmeticException exception) {
            throw new IllegalArgumentException(
                    "Integral number out of long range for " + field + ": " + value, exception);
        }
    }

    public static int integralInt(Object value, String field) {
        long integral = integralLong(value, field);
        if (integral < Integer.MIN_VALUE || integral > Integer.MAX_VALUE) {
            throw new IllegalArgumentException(
                    "Integral number out of int range for " + field + ": " + value);
        }
        return (int) integral;
    }

    private static String describe(Object value) {
        return value == null ? "null" : value.getClass().getSimpleName() + "(" + value + ")";
    }

    public static byte[] jsonWithInvalidUtf8Byte(String prefix, String suffix) {
        byte[] prefixBytes = prefix.getBytes(StandardCharsets.UTF_8);
        byte[] suffixBytes = suffix.getBytes(StandardCharsets.UTF_8);
        byte[] result = Arrays.copyOf(prefixBytes, prefixBytes.length + 1 + suffixBytes.length);
        result[prefixBytes.length] = (byte) 0xFF;
        System.arraycopy(suffixBytes, 0, result, prefixBytes.length + 1, suffixBytes.length);
        return result;
    }
}
