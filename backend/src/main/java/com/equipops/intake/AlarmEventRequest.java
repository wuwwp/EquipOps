package com.equipops.intake;

import java.math.BigDecimal;

import com.equipops.shared.web.StrictField;

public record AlarmEventRequest(
        @StrictField(required = true) String equipment_code,
        @StrictField(required = true) String source_event_id,
        @StrictField(required = true) String occurred_at,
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
