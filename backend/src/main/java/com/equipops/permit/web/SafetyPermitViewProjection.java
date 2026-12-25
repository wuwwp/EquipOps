package com.equipops.permit.web;

import com.equipops.permit.PermitRepository.PermitRecord;
import com.equipops.permit.SafetyPermitService.PermitHistory;
import com.equipops.shared.security.Role;
import com.equipops.shared.web.ApiException;

/**
 * Single role-based response projection selector for safety-permit history.
 * It only minimizes fields and never re-evaluates authorization.
 */
final class SafetyPermitViewProjection {

    private SafetyPermitViewProjection() {
    }

    static Object history(PermitHistory history, Role role) {
        return switch (role) {
            case OPERATOR -> {
                PermitRecord latest = history.permits().isEmpty() ? null : history.permits().getLast();
                yield SafetyPermitSummaryResponse.fromLatest(history.latestVersion(), latest);
            }
            case TECHNICIAN -> SafetyPermitHistoryTechnicianResponse.from(history);
            case SUPERVISOR -> SafetyPermitHistoryFullResponse.from(history);
            case STOREKEEPER -> throw ApiException.forbidden("无权限执行该操作");
        };
    }
}