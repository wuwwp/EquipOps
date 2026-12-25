package com.equipops.shared.security;

import java.util.ArrayList;
import java.util.List;

/**
 * Translates a trusted {@link WorkOrderScope} into a parameterized SQL
 * predicate. Workshop comparison uses binary collation to match Java's exact
 * code comparison instead of the schema's case/accent-insensitive collation.
 */
public final class WorkOrderScopeSql {

    private WorkOrderScopeSql() {
    }

    public record Fragment(String sql, List<Object> args) {
    }

    public static Fragment predicate(
            WorkOrderScope scope,
            String workshopColumn,
            String reporterColumn,
            String assignedColumn,
            String workOrderIdColumn) {
        if (scope == null) {
            throw new IllegalArgumentException("Work order scope is required");
        }
        List<Object> args = new ArrayList<>();
        String sql = switch (scope.kind()) {
            case ALL -> "";
            case WORKSHOP_OR_REPORTER -> {
                args.add(scope.workshop());
                args.add(scope.actorId());
                yield "(" + workshopColumn + " collate utf8mb4_0900_bin = ? or "
                        + reporterColumn + " = ?)";
            }
            case ASSIGNED_OR_REPORTER -> {
                args.add(scope.actorId());
                args.add(scope.actorId());
                yield "(" + assignedColumn + " = ? or " + reporterColumn + " = ?)";
            }
            case SPARE_PART_LINKED -> "(exists (select 1 from spare_part_reservation spr where spr.work_order_id = "
                    + workOrderIdColumn + ") or exists (select 1 from stock_movement sm where sm.work_order_id = "
                    + workOrderIdColumn + "))";
        };
        return new Fragment(sql, List.copyOf(args));
    }
}