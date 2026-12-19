package com.equipops.intake;

import java.math.BigDecimal;

public record AlarmEventRequest(
        String equipment_code,
        String source_event_id,
        String occurred_at,
        String alarm_code,
        String fault_type_code,
        String raw_fault_text,
        BigDecimal temperature_c,
        BigDecimal vibration_mm_s,
        BigDecimal current_a,
        Boolean is_downtime,
        String priority,
        String title) {
}
