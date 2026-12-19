package com.equipops.shared.audit;

import java.time.Instant;
import java.util.Map;

/**
 * One append-only audit_log row. Free-text and secret values must be kept
 * out of before/after by the caller.
 */
public record AuditEntry(
        Long actorId,
        String actorRole,
        String action,
        String objectType,
        Long objectId,
        Map<String, Object> before,
        Map<String, Object> after,
        String traceId,
        String ip,
        Instant createdAt) {
}
