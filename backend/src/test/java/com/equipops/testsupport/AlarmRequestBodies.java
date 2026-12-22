package com.equipops.testsupport;

import java.util.LinkedHashMap;
import java.util.Map;

import tools.jackson.databind.json.JsonMapper;

/**
 * Alarm intake request payloads shared by the in-memory HTTP and real MySQL
 * integration tests. Field order and omitted-field behaviour match the
 * original per-class builders so strict validation sees identical bytes.
 */
public final class AlarmRequestBodies {

    private AlarmRequestBodies() {
    }

    public static String v07AlarmBody(JsonMapper jsonMapper, String sourceEventId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("equipment_code", "CP-01-001");
        body.put("source_event_id", sourceEventId);
        body.put("occurred_at", "2026-12-17T09:00:00+08:00");
        body.put("alarm_code", "E057");
        body.put("fault_type_code", "overheat");
        body.put("raw_fault_text", "排气温度高");
        body.put("temperature_c", "105.5");
        body.put("vibration_mm_s", "3.25");
        body.put("current_a", "18.0");
        body.put("is_downtime", true);
        return jsonMapper.writeValueAsString(body);
    }

    public static String alarmBody(JsonMapper jsonMapper, String equipmentCode, String sourceEventId,
                                   String occurredAt, String faultTypeCode, String alarmCode,
                                   String rawFaultText, String temperatureC, String vibrationMmS,
                                   String currentA, boolean isDowntime, String priority, String title) {
        Map<String, Object> body = new LinkedHashMap<>();
        putIfPresent(body, "equipment_code", equipmentCode);
        putIfPresent(body, "source_event_id", sourceEventId);
        putIfPresent(body, "occurred_at", occurredAt);
        putIfPresent(body, "alarm_code", alarmCode);
        putIfPresent(body, "fault_type_code", faultTypeCode);
        putIfPresent(body, "raw_fault_text", rawFaultText);
        putIfPresent(body, "temperature_c", temperatureC);
        putIfPresent(body, "vibration_mm_s", vibrationMmS);
        putIfPresent(body, "current_a", currentA);
        body.put("is_downtime", isDowntime);
        putIfPresent(body, "priority", priority);
        putIfPresent(body, "title", title);
        return jsonMapper.writeValueAsString(body);
    }

    public static String simulatedBody(JsonMapper jsonMapper, String occurredAt, String alarmCode,
                                       String temperatureC) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("occurred_at", occurredAt);
        putIfPresent(body, "alarm_code", alarmCode);
        putIfPresent(body, "temperature_c", temperatureC);
        return jsonMapper.writeValueAsString(body);
    }

    private static void putIfPresent(Map<String, Object> body, String key, Object value) {
        if (value != null) {
            body.put(key, value);
        }
    }
}
