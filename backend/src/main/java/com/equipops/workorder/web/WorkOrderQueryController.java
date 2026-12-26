package com.equipops.workorder.web;

import java.util.Set;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import com.equipops.shared.security.SessionIdGenerator.SessionUserPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.equipops.identity.AuthService;
import com.equipops.identity.CurrentUserProfile;
import com.equipops.shared.security.Role;
import com.equipops.shared.security.WorkOrderAccessPolicy;
import com.equipops.shared.security.WorkOrderScope;
import com.equipops.shared.web.StrictQueryParams;
import com.equipops.workorder.query.WorkOrderQueryService;
import com.equipops.workorder.query.WorkOrderQueryService.WorkOrderDetailData;
import com.equipops.workorder.query.WorkOrderQueryService.WorkOrderPage;

@RestController
@RequestMapping("/api/work-orders")
public class WorkOrderQueryController {

    private static final Set<String> LIST_PARAMS = Set.of(
            "status", "equipment_id", "assigned_to", "fault_type_code", "sla_class", "page", "size");
    private static final Set<String> DETAIL_PARAMS = Set.of();
    private static final Set<String> STATUSES = Set.of(
            "pending_dispatch", "assigned", "accepted", "in_progress", "paused",
            "pending_acceptance", "returned", "pending_close", "completed", "cancelled");
    private static final Set<String> SLA_CLASSES = Set.of("A", "B", "C");

    private final WorkOrderQueryService workOrderQueryService;
    private final AuthService authService;

    public WorkOrderQueryController(WorkOrderQueryService workOrderQueryService, AuthService authService) {
        this.workOrderQueryService = workOrderQueryService;
        this.authService = authService;
    }

    @GetMapping
    @PreAuthorize("hasAuthority('work_order:read')")
    public Object listWorkOrders(@AuthenticationPrincipal SessionUserPrincipal principal, HttpServletRequest request) {
        CurrentUserProfile user = authService.currentUser(principal);
        StrictQueryParams params = StrictQueryParams.parse(request, LIST_PARAMS);
        String status = params.enumValue("status", STATUSES);
        Long equipmentId = params.longValue("equipment_id", 1L);
        Long assignedTo = params.longValue("assigned_to", 1L);
        String faultTypeCode = params.stringValue("fault_type_code");
        String slaClass = params.enumValue("sla_class", SLA_CLASSES);
        int page = params.intValue("page", 1, 1, Integer.MAX_VALUE);
        int size = params.intValue("size", 20, 1, 100);
        Role role = WorkOrderViewProjection.requireRole(user.role());
        WorkOrderScope scope = WorkOrderAccessPolicy.scopeFor(role, user.id(), user.workshop());
        WorkOrderPage result = workOrderQueryService.list(
                status, equipmentId, assignedTo, faultTypeCode, slaClass, scope, page, size);
        return WorkOrderViewProjection.list(result, role);
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('work_order:read')")
    public Object getWorkOrder(@PathVariable("id") long workOrderId,
                               @AuthenticationPrincipal SessionUserPrincipal principal,
                               HttpServletRequest request) {
        CurrentUserProfile user = authService.currentUser(principal);
        StrictQueryParams.parse(request, DETAIL_PARAMS);
        Role role = WorkOrderViewProjection.requireRole(user.role());
        WorkOrderScope scope = WorkOrderAccessPolicy.scopeFor(role, user.id(), user.workshop());
        WorkOrderDetailData data = workOrderQueryService.detail(workOrderId, scope);
        return WorkOrderViewProjection.detail(data, role);
    }
}
