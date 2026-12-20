package com.equipops.audit.web;

import java.util.List;

import com.equipops.audit.AuditLogQueryService.AuditLogPage;

public record AuditLogListResponse(
        List<AuditLogResponse> items,
        int page,
        int size,
        long total) {

    public static AuditLogListResponse from(AuditLogPage page) {
        return new AuditLogListResponse(
                page.items().stream().map(AuditLogResponse::from).toList(),
                page.page(),
                page.size(),
                page.total());
    }
}
