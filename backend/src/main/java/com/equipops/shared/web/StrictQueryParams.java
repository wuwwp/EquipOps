package com.equipops.shared.web;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

import jakarta.servlet.http.HttpServletRequest;

/**
 * Strict query-string reader for contract endpoints: rejects unknown names,
 * duplicated names and empty values, and only applies defaults when the
 * parameter is absent (never when it is present but invalid).
 */
public final class StrictQueryParams {

    private static final Pattern INTEGER_PATTERN = Pattern.compile("^-?\\d+$");

    private final Map<String, String> values;

    private StrictQueryParams(Map<String, String> values) {
        this.values = values;
    }

    public static StrictQueryParams parse(HttpServletRequest request, Set<String> allowedNames) {
        Map<String, String[]> raw = request.getParameterMap();
        Map<String, String> parsed = new LinkedHashMap<>();
        for (Map.Entry<String, String[]> entry : raw.entrySet()) {
            String name = entry.getKey();
            if (!allowedNames.contains(name)) {
                throw ApiException.badRequest("不支持的查询参数: " + name);
            }
            String[] rawValues = entry.getValue();
            if (rawValues == null || rawValues.length != 1) {
                throw ApiException.badRequest("查询参数重复: " + name);
            }
            String value = rawValues[0];
            if (value == null || value.isBlank()) {
                throw ApiException.badRequest("查询参数不能为空: " + name);
            }
            parsed.put(name, value);
        }
        return new StrictQueryParams(parsed);
    }

    public Optional<String> value(String name) {
        return Optional.ofNullable(values.get(name));
    }

    public String stringValue(String name) {
        return values.get(name);
    }

    public String enumValue(String name, Set<String> allowed) {
        String value = values.get(name);
        if (value == null) {
            return null;
        }
        if (!allowed.contains(value)) {
            throw ApiException.badRequest(name + " 取值不合法");
        }
        return value;
    }

    public Long longValue(String name, Long minimum) {
        String value = values.get(name);
        if (value == null) {
            return null;
        }
        if (!INTEGER_PATTERN.matcher(value).matches()) {
            throw ApiException.badRequest(name + " 必须为整数");
        }
        long parsed;
        try {
            parsed = Long.parseLong(value);
        } catch (NumberFormatException exception) {
            throw ApiException.badRequest(name + " 超出整数范围");
        }
        if (minimum != null && parsed < minimum) {
            throw ApiException.badRequest(name + " 取值不合法");
        }
        return parsed;
    }

    public int intValue(String name, int defaultValue, int minimum, int maximum) {
        String value = values.get(name);
        if (value == null) {
            return defaultValue;
        }
        if (!INTEGER_PATTERN.matcher(value).matches()) {
            throw ApiException.badRequest(name + " 必须为整数");
        }
        long parsed;
        try {
            parsed = Long.parseLong(value);
        } catch (NumberFormatException exception) {
            throw ApiException.badRequest(name + " 超出整数范围");
        }
        if (parsed < minimum || parsed > maximum) {
            throw ApiException.badRequest(name + " 取值不合法");
        }
        return (int) parsed;
    }

    public Instant instantValue(String name) {
        String value = values.get(name);
        if (value == null) {
            return null;
        }
        try {
            return OffsetDateTime.parse(value, DateTimeFormatter.ISO_OFFSET_DATE_TIME).toInstant();
        } catch (DateTimeParseException exception) {
            throw ApiException.badRequest(name + " 必须为带偏移的 ISO-8601 时间");
        }
    }
}
