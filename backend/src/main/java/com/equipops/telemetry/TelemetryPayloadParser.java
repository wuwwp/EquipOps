package com.equipops.telemetry;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import com.equipops.shared.web.ApiException;
import com.equipops.shared.web.StrictJson;

import tools.jackson.databind.JsonNode;

/**
 * Strict parser for MQTT telemetry JSON:
 * rejects unknown/missing fields, scalar coercion, duplicate keys, non-UUID
 * source ids, excessive decimal scale and out-of-range demo values.
 */
public final class TelemetryPayloadParser {

    private static final Pattern UUID_PATTERN = Pattern.compile(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");
    private static final Set<String> ALLOWED_FIELDS = Set.of(
            "source_event_id", "device_code", "occurred_at", "temperature_c",
            "discharge_pressure_mpa", "vibration_mm_s", "current_a", "run_status");
    private static final Set<String> ALLOWED_STATUSES = Set.of("running", "idle", "fault", "stopped");
    private static final int MAX_TEXT_LENGTH = 32;

    private TelemetryPayloadParser() {
    }

    public static TelemetryPayload parse(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            throw new TelemetryValidationException("遥测消息为空");
        }
        if (rawJson.length() > 8192) {
            throw new TelemetryValidationException("遥测消息超过最大长度");
        }
        JsonNode root;
        try {
            root = StrictJson.parseTree(rawJson);
        } catch (ApiException exception) {
            throw new TelemetryValidationException("遥测 JSON 不合法: " + exception.getMessage());
        }
        if (!root.isObject()) {
            throw new TelemetryValidationException("遥测消息必须为 JSON 对象");
        }
        for (String field : root.propertyNames()) {
            if (!ALLOWED_FIELDS.contains(field)) {
                throw new TelemetryValidationException("未知字段: " + field);
            }
        }
        for (String field : ALLOWED_FIELDS) {
            if (!root.has(field)) {
                throw new TelemetryValidationException("字段缺失: " + field);
            }
            JsonNode value = root.get(field);
            if (value == null || value.isNull()) {
                throw new TelemetryValidationException("字段不能为 null: " + field);
            }
        }

        String sourceEventId = requireUuid(text(root, "source_event_id"));
        String deviceCode = text(root, "device_code").trim();
        if (deviceCode.isEmpty() || deviceCode.length() > MAX_TEXT_LENGTH) {
            throw new TelemetryValidationException("device_code 不合法");
        }
        Instant occurredAt = parseOccurredAt(text(root, "occurred_at"));
        BigDecimal temperature = decimal(root, "temperature_c", new BigDecimal("-50"), new BigDecimal("300"));
        BigDecimal pressure = decimal(root, "discharge_pressure_mpa", BigDecimal.ZERO, new BigDecimal("2"));
        BigDecimal vibration = decimal(root, "vibration_mm_s", BigDecimal.ZERO, new BigDecimal("100"));
        BigDecimal current = decimal(root, "current_a", BigDecimal.ZERO, new BigDecimal("500"));
        String runStatus = text(root, "run_status");
        if (!ALLOWED_STATUSES.contains(runStatus)) {
            throw new TelemetryValidationException("run_status 不合法: " + runStatus);
        }
        return new TelemetryPayload(sourceEventId, deviceCode, occurredAt,
                temperature, pressure, vibration, current, runStatus);
    }

    private static String text(JsonNode root, String field) {
        JsonNode node = root.get(field);
        if (!node.isString()) {
            throw new TelemetryValidationException("字段类型错误: " + field);
        }
        String value = node.stringValue();
        if (value.isBlank()) {
            throw new TelemetryValidationException("字段不能为空: " + field);
        }
        return value;
    }

    private static String requireUuid(String raw) {
        if (!UUID_PATTERN.matcher(raw).matches()) {
            throw new TelemetryValidationException("source_event_id 必须为 UUID");
        }
        try {
            return UUID.fromString(raw).toString();
        } catch (IllegalArgumentException exception) {
            throw new TelemetryValidationException("source_event_id 必须为 UUID");
        }
    }

    private static Instant parseOccurredAt(String raw) {
        try {
            return OffsetDateTime.parse(raw, DateTimeFormatter.ISO_OFFSET_DATE_TIME).toInstant();
        } catch (DateTimeParseException exception) {
            throw new TelemetryValidationException("occurred_at 必须为带偏移的 ISO-8601 时间");
        }
    }

    private static BigDecimal decimal(JsonNode root, String field, BigDecimal min, BigDecimal max) {
        JsonNode node = root.get(field);
        if (!node.isNumber()) {
            throw new TelemetryValidationException("字段类型错误: " + field);
        }
        BigDecimal value;
        try {
            value = node.decimalValue();
        } catch (RuntimeException exception) {
            throw new TelemetryValidationException("字段类型错误: " + field);
        }
        if (value.scale() > 2) {
            throw new TelemetryValidationException(field + " 最多 2 位小数");
        }
        if (value.compareTo(min) < 0 || value.compareTo(max) > 0) {
            throw new TelemetryValidationException(field + " 超出允许范围");
        }
        return value;
    }
}