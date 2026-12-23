package com.equipops.intake;

import com.equipops.shared.web.StrictField;

public record AlarmRecoveryRequest(
        @StrictField(required = true) String equipment_code,
        @StrictField(required = true) String fault_type_code,
        @StrictField(required = true) String source_event_id,
        @StrictField(required = true) String occurred_at) {
}