package com.equipops.shared.security;

/**
 * Immutable work-order visibility scope generated only by
 * {@link WorkOrderAccessPolicy}. Query ports accept this scope instead of
 * independently supplied role and actor fields so list, count and detail
 * cannot drift apart.
 */
public final class WorkOrderScope {

    public enum Kind {
        ALL,
        WORKSHOP_OR_REPORTER,
        ASSIGNED_OR_REPORTER,
        SPARE_PART_LINKED
    }

    private final Kind kind;
    private final long actorId;
    private final String workshop;

    private WorkOrderScope(Kind kind, long actorId, String workshop) {
        this.kind = kind;
        this.actorId = actorId;
        this.workshop = workshop;
    }

    static WorkOrderScope all() {
        return new WorkOrderScope(Kind.ALL, 0L, null);
    }

    static WorkOrderScope workshopOrReporter(long actorId, String workshop) {
        return new WorkOrderScope(Kind.WORKSHOP_OR_REPORTER, actorId, workshop);
    }

    static WorkOrderScope assignedOrReporter(long actorId) {
        return new WorkOrderScope(Kind.ASSIGNED_OR_REPORTER, actorId, null);
    }

    static WorkOrderScope sparePartLinked() {
        return new WorkOrderScope(Kind.SPARE_PART_LINKED, 0L, null);
    }

    public Kind kind() {
        return kind;
    }

    public long actorId() {
        return actorId;
    }

    public String workshop() {
        return workshop;
    }
}