package com.equipops.shared.security;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class WorkOrderAccessPolicyTest {

    @Test
    void createsRoleScopedTrustedScopes() {
        WorkOrderScope supervisor = WorkOrderAccessPolicy.scopeFor(Role.SUPERVISOR, 9L, null);
        WorkOrderScope operator = WorkOrderAccessPolicy.scopeFor(Role.OPERATOR, 9L, "workshop_1");
        WorkOrderScope technician = WorkOrderAccessPolicy.scopeFor(Role.TECHNICIAN, 9L, "workshop_1");
        WorkOrderScope storekeeper = WorkOrderAccessPolicy.scopeFor(Role.STOREKEEPER, 9L, null);

        assertThat(supervisor.kind()).isEqualTo(WorkOrderScope.Kind.ALL);
        assertThat(operator.kind()).isEqualTo(WorkOrderScope.Kind.WORKSHOP_OR_REPORTER);
        assertThat(operator.workshop()).isEqualTo("workshop_1");
        assertThat(technician.kind()).isEqualTo(WorkOrderScope.Kind.ASSIGNED_OR_REPORTER);
        assertThat(technician.actorId()).isEqualTo(9L);
        assertThat(storekeeper.kind()).isEqualTo(WorkOrderScope.Kind.SPARE_PART_LINKED);
    }

    @Test
    void workshopComparisonIsExactAndReporterAlwaysSeesOwnOrder() {
        WorkOrderScope operator = WorkOrderAccessPolicy.scopeFor(Role.OPERATOR, 7L, "workshop_1");

        assertThat(WorkOrderAccessPolicy.canView(operator, "workshop_1", 1L, null, false)).isTrue();
        assertThat(WorkOrderAccessPolicy.canView(operator, "WORKSHOP_1", 1L, null, false)).isFalse();
        assertThat(WorkOrderAccessPolicy.canView(operator, "wórkshop_1", 1L, null, false)).isFalse();
        assertThat(WorkOrderAccessPolicy.canView(operator, "workshop_1 ", 1L, null, false)).isFalse();
        assertThat(WorkOrderAccessPolicy.canView(operator, "workshop_2", 7L, null, false)).isTrue();
        assertThat(WorkOrderAccessPolicy.canView(operator, "workshop_1", 1L, null, false)).isTrue();

        WorkOrderScope nullWorkshop = WorkOrderAccessPolicy.scopeFor(Role.OPERATOR, 8L, null);
        assertThat(WorkOrderAccessPolicy.canView(nullWorkshop, null, 1L, null, false)).isFalse();
        assertThat(WorkOrderAccessPolicy.canView(nullWorkshop, "workshop_1", 8L, null, false)).isTrue();
    }

    @Test
    void assignedAndSparePartScopesFollowTheirPredicates() {
        WorkOrderScope technician = WorkOrderAccessPolicy.scopeFor(Role.TECHNICIAN, 5L, null);
        assertThat(WorkOrderAccessPolicy.canView(technician, "workshop_2", 1L, 5L, false)).isTrue();
        assertThat(WorkOrderAccessPolicy.canView(technician, "workshop_2", 5L, 1L, false)).isTrue();
        assertThat(WorkOrderAccessPolicy.canView(technician, "workshop_2", 1L, 2L, true)).isFalse();

        WorkOrderScope storekeeper = WorkOrderAccessPolicy.scopeFor(Role.STOREKEEPER, 3L, null);
        assertThat(WorkOrderAccessPolicy.canView(storekeeper, null, null, null, true)).isTrue();
        assertThat(WorkOrderAccessPolicy.canView(storekeeper, "workshop_1", 3L, 3L, false)).isFalse();
    }

    @Test
    void assignedReporterAndWorkshopPredicatesAreExactAndNullSafe() {
        assertThat(WorkOrderAccessPolicy.isAssignedTo(5L, 5L)).isTrue();
        assertThat(WorkOrderAccessPolicy.isAssignedTo(5L, 6L)).isFalse();
        assertThat(WorkOrderAccessPolicy.isAssignedTo(5L, null)).isFalse();

        assertThat(WorkOrderAccessPolicy.isReporter(7L, 7L)).isTrue();
        assertThat(WorkOrderAccessPolicy.isReporter(7L, 8L)).isFalse();
        assertThat(WorkOrderAccessPolicy.isReporter(7L, null)).isFalse();

        assertThat(WorkOrderAccessPolicy.sameWorkshop("workshop_1", "workshop_1")).isTrue();
        assertThat(WorkOrderAccessPolicy.sameWorkshop("workshop_1", "WORKSHOP_1")).isFalse();
        assertThat(WorkOrderAccessPolicy.sameWorkshop("workshop_1", "wórkshop_1")).isFalse();
        assertThat(WorkOrderAccessPolicy.sameWorkshop("workshop_1", "workshop_1 ")).isFalse();
        assertThat(WorkOrderAccessPolicy.sameWorkshop(null, "workshop_1")).isFalse();
        assertThat(WorkOrderAccessPolicy.sameWorkshop("workshop_1", null)).isFalse();
    }

    @Test
    void sqlFragmentsUseBinaryWorkshopCollationAndParameterizedValues() {
        WorkOrderScope operator = WorkOrderAccessPolicy.scopeFor(Role.OPERATOR, 7L, "workshop_1");
        WorkOrderScopeSql.Fragment operatorSql = WorkOrderScopeSql.predicate(
                operator, "e.workshop", "wo.reporter_id", "wo.assigned_to", "wo.id");
        assertThat(operatorSql.sql()).contains("e.workshop collate utf8mb4_0900_bin = ?");
        assertThat(operatorSql.sql()).doesNotContain("workshop_1", "7");
        assertThat(operatorSql.args()).containsExactly("workshop_1", 7L);

        WorkOrderScope supervisor = WorkOrderAccessPolicy.scopeFor(Role.SUPERVISOR, 1L, null);
        assertThat(WorkOrderScopeSql.predicate(
                supervisor, "e.workshop", "wo.reporter_id", "wo.assigned_to", "wo.id").sql()).isEmpty();

        WorkOrderScope technician = WorkOrderAccessPolicy.scopeFor(Role.TECHNICIAN, 5L, null);
        assertThat(WorkOrderScopeSql.predicate(
                technician, "e.workshop", "wo.reporter_id", "wo.assigned_to", "wo.id").args())
                .containsExactly(5L, 5L);

        WorkOrderScope storekeeper = WorkOrderAccessPolicy.scopeFor(Role.STOREKEEPER, 3L, null);
        assertThat(WorkOrderScopeSql.predicate(
                storekeeper, "e.workshop", "wo.reporter_id", "wo.assigned_to", "wo.id").sql())
                .contains("spare_part_reservation", "stock_movement");
    }
}