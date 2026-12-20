package com.equipops.intake;

import com.equipops.shared.web.StrictField;

/**
 * Raw JSON request shape for POST /api/work-orders. Parsed from the captured
 * raw body inside the idempotent command so the request hash and the parsed
 * payload always refer to the same bytes.
 */
public record CreateWorkOrderRequest(
        @StrictField(required = true) Long equipment_id,
        @StrictField(required = true) String fault_type_code,
        @StrictField(required = true) String description,
        Boolean is_downtime,
        String occurred_at,
        String priority,
        String title) {
}
