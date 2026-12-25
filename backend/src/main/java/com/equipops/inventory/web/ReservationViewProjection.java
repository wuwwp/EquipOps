package com.equipops.inventory.web;

import com.equipops.inventory.InventoryService.ReservationView;
import com.equipops.shared.security.Role;
import com.equipops.shared.web.ApiException;

/**
 * Single role-based response projection selector for work-order reservations.
 * It only minimizes fields and never re-evaluates authorization.
 */
final class ReservationViewProjection {

    private ReservationViewProjection() {
    }

    static Object list(ReservationView view, Role role) {
        return switch (role) {
            case OPERATOR -> ReservationListSummaryResponse.from(view);
            case TECHNICIAN -> ReservationListTechnicianResponse.from(view);
            case SUPERVISOR, STOREKEEPER -> ReservationListFullResponse.from(view);
        };
    }

    static Role requireRole(String roleCode) {
        return Role.fromClaim(roleCode)
                .orElseThrow(() -> ApiException.forbidden("无权限执行该操作"));
    }
}