package com.equipops.workorder.web;

import com.equipops.shared.security.Role;
import com.equipops.shared.web.ApiException;
import com.equipops.workorder.query.WorkOrderQueryService.WorkOrderDetailData;
import com.equipops.workorder.query.WorkOrderQueryService.WorkOrderPage;

/**
 * Single role-based response projection selector for work-order reads. It only
 * minimizes fields and never re-evaluates authorization.
 */
final class WorkOrderViewProjection {

    private WorkOrderViewProjection() {
    }

    static Object list(WorkOrderPage result, Role role) {
        if (role == Role.STOREKEEPER) {
            return WorkOrderListStorekeeperResponse.from(result);
        }
        return WorkOrderListFullResponse.from(result);
    }

    static Object detail(WorkOrderDetailData data, Role role) {
        return switch (role) {
            case SUPERVISOR -> WorkOrderDetailSupervisorResponse.from(data);
            case OPERATOR -> WorkOrderDetailOperatorResponse.from(data);
            case TECHNICIAN -> WorkOrderDetailTechnicianResponse.from(data);
            case STOREKEEPER -> WorkOrderDetailStorekeeperResponse.from(data);
        };
    }

    static Role requireRole(String roleCode) {
        return Role.fromClaim(roleCode)
                .orElseThrow(() -> ApiException.forbidden("无权限执行该操作"));
    }
}