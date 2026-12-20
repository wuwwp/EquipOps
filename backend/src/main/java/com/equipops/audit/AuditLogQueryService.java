package com.equipops.audit;

import java.util.List;

import org.springframework.stereotype.Service;

import com.equipops.audit.AuditLogQueryRepository.AuditLogFilter;
import com.equipops.audit.AuditLogQueryRepository.AuditLogRow;
import com.equipops.shared.web.ApiException;

/**
 * Supervisor-only audit log query. before/after payloads are sanitized before
 * they leave the service.
 */
@Service
public class AuditLogQueryService {

    private static final int MAX_PAGE_SIZE = 100;

    private final AuditLogQueryRepository auditLogQueryRepository;

    public AuditLogQueryService(AuditLogQueryRepository auditLogQueryRepository) {
        this.auditLogQueryRepository = auditLogQueryRepository;
    }

    public AuditLogPage list(String role, AuditLogFilter filter, int page, int size) {
        if (!"supervisor".equals(role)) {
            throw ApiException.forbidden("无权限执行该操作");
        }
        if (page < 1 || size < 1 || size > MAX_PAGE_SIZE) {
            throw ApiException.badRequest("分页参数不合法");
        }
        long total = auditLogQueryRepository.countAuditLogs(filter);
        long offset = (long) (page - 1) * size;
        List<AuditLogRow> items = offset >= total
                ? List.of()
                : auditLogQueryRepository.findAuditLogs(filter, page, size).stream()
                        .map(AuditLogQueryService::sanitize)
                        .toList();
        return new AuditLogPage(items, page, size, total);
    }

    private static AuditLogRow sanitize(AuditLogRow row) {
        return new AuditLogRow(
                row.id(),
                row.actorId(),
                row.actorRole(),
                row.action(),
                row.objectType(),
                row.objectId(),
                AuditLogSanitizer.sanitize(row.before()),
                AuditLogSanitizer.sanitize(row.after()),
                row.traceId(),
                row.ip(),
                row.createdAt());
    }

    public record AuditLogPage(List<AuditLogRow> items, int page, int size, long total) {
    }
}
