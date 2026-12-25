package com.equipops.shared.security;


/**
 * Single source of truth for work-order visibility and shared ownership
 * predicates used by queries, scan, safety permits, reservations and AI.
 * Each write module keeps its own business-named action method and decision.
 */
public final class WorkOrderAccessPolicy {

    private WorkOrderAccessPolicy() {
    }

    public static WorkOrderScope scopeFor(Role role, long actorId, String workshop) {
        if (role == null) {
            throw new IllegalArgumentException("Role is required");
        }
        return switch (role) {
            case SUPERVISOR -> WorkOrderScope.all();
            case OPERATOR -> WorkOrderScope.workshopOrReporter(actorId, workshop);
            case TECHNICIAN -> WorkOrderScope.assignedOrReporter(actorId);
            case STOREKEEPER -> WorkOrderScope.sparePartLinked();
        };
    }

    public static WorkOrderScope scopeFor(String roleCode, long actorId, String workshop) {
        Role role = Role.fromClaim(roleCode)
                .orElseThrow(() -> new IllegalArgumentException("Unsupported role: " + roleCode));
        return scopeFor(role, actorId, workshop);
    }

    public static boolean canView(
            WorkOrderScope scope,
            String equipmentWorkshop,
            Long reporterId,
            Long assignedTo,
            boolean hasSparePartLink) {
        if (scope == null) {
            return false;
        }
        return switch (scope.kind()) {
            case ALL -> true;
            case WORKSHOP_OR_REPORTER -> sameWorkshop(scope.workshop(), equipmentWorkshop)
                    || isReporter(scope.actorId(), reporterId);
            case ASSIGNED_OR_REPORTER -> isAssignedTo(scope.actorId(), assignedTo)
                    || isReporter(scope.actorId(), reporterId);
            case SPARE_PART_LINKED -> hasSparePartLink;
        };
    }

    public static boolean isAssignedTo(long actorId, Long assignedTo) {
        return assignedTo != null && assignedTo == actorId;
    }

    public static boolean isReporter(long actorId, Long reporterId) {
        return reporterId != null && reporterId == actorId;
    }

    /** Exact workshop-code match: case, accent and trailing spaces are significant. */
    public static boolean sameWorkshop(String actorWorkshop, String equipmentWorkshop) {
        return actorWorkshop != null && actorWorkshop.equals(equipmentWorkshop);
    }
}