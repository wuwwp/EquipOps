package com.equipops.audit.web;

import java.time.Instant;
import java.util.Set;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import com.equipops.shared.security.SessionIdGenerator.SessionUserPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.equipops.audit.AuditLogQueryRepository.AuditLogFilter;
import com.equipops.audit.AuditLogQueryService;
import com.equipops.audit.AuditLogQueryService.AuditLogPage;
import com.equipops.identity.AuthService;
import com.equipops.identity.CurrentUserProfile;
import com.equipops.shared.web.ApiException;
import com.equipops.shared.web.StrictQueryParams;

@RestController
@RequestMapping("/api")
public class AuditLogController {

    private static final Set<String> QUERY_PARAMS = Set.of(
            "object_type", "object_id", "actor_id", "action", "from", "to", "page", "size");

    private final AuditLogQueryService auditLogQueryService;
    private final AuthService authService;

    public AuditLogController(AuditLogQueryService auditLogQueryService, AuthService authService) {
        this.auditLogQueryService = auditLogQueryService;
        this.authService = authService;
    }

    @GetMapping("/audit-logs")
    @PreAuthorize("hasAuthority('audit_log:read')")
    public AuditLogListResponse listAuditLogs(@AuthenticationPrincipal SessionUserPrincipal principal, HttpServletRequest request) {
        CurrentUserProfile user = authService.currentUser(principal);
        StrictQueryParams params = StrictQueryParams.parse(request, QUERY_PARAMS);
        String objectType = params.stringValue("object_type");
        Long objectId = params.longValue("object_id", null);
        Long actorId = params.longValue("actor_id", null);
        String action = params.stringValue("action");
        Instant from = params.instantValue("from");
        Instant to = params.instantValue("to");
        if (from != null && to != null && from.isAfter(to)) {
            throw ApiException.badRequest("from 不能晚于 to");
        }
        int page = params.intValue("page", 1, 1, Integer.MAX_VALUE);
        int size = params.intValue("size", 20, 1, 100);
        AuditLogFilter filter = new AuditLogFilter(objectType, objectId, actorId, action, from, to);
        AuditLogPage result = auditLogQueryService.list(user.role(), filter, page, size);
        return AuditLogListResponse.from(result);
    }
}
