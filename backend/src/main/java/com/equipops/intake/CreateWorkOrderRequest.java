package com.equipops.intake;

/**
 * Raw JSON request shape for POST /api/work-orders. Parsed from the captured
 * raw body inside the idempotent command so the request hash and the parsed
 * payload always refer to the same bytes.
 */
public record CreateWorkOrderRequest(
        Long equipment_id,
        String fault_type_code,
        String description,
        Boolean is_downtime,
        String occurred_at,
        String priority,
        String title) {
}
