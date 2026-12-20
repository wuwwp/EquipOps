package com.equipops.audit.web;

import java.time.Instant;

import com.equipops.audit.AuditLogQueryRepository.AuditLogRow;

public record AuditLogResponse(
        long id,
        Long actor_id,
        String actor_role,
        String action,
        String object_type,
        Long object_id,
        Object before,
        Object after,
        String trace_id,
        String ip,
        Instant created_at) {

    public static AuditLogResponse from(AuditLogRow row) {
        return new AuditLogResponse(
                row.id(),
                row.actorId(),
                row.actorRole(),
                row.action(),
                row.objectType(),
                row.objectId(),
                row.before(),
                row.after(),
                row.traceId(),
                row.ip(),
                row.createdAt());
    }
}
