package com.equipops.audit;

import java.time.Instant;
import java.util.List;

/**
 * Read-only audit query port. Rows are returned as stored; desensitization is
 * applied by the query service before responses are built.
 */
public interface AuditLogQueryRepository {

    record AuditLogFilter(
            String objectType,
            Long objectId,
            Long actorId,
            String action,
            Instant from,
            Instant to) {
    }

    record AuditLogRow(
            long id,
            Long actorId,
            String actorRole,
            String action,
            String objectType,
            Long objectId,
            Object before,
            Object after,
            String traceId,
            String ip,
            Instant createdAt) {
    }

    List<AuditLogRow> findAuditLogs(AuditLogFilter filter, int page, int size);

    long countAuditLogs(AuditLogFilter filter);
}
