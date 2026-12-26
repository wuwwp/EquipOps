package com.equipops.shared.contract;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import com.equipops.shared.security.Role;

/**
 * Human-approved operation table from authorization-design.md. Tests compare
 * production code, OpenAPI and Controller annotations against this fixture;
 * never derive these rows from production permission mappings.
 */
public final class AuthorizationMatrixFixture {

    public static final List<String> NON_JWT_OPERATIONS = List.of(
            "POST /api/auth/login",
            "POST /api/auth/logout",
            "POST /api/integrations/alarms",
            "POST /api/integrations/alarms/recovery");

    public static final List<ExpectedOperation> EXPECTED_OPERATIONS = List.of(
            op("GET", "/api/auth/me", "auth:me", Role.values()),
            op("GET", "/api/scan/{token}", "equipment:scan", Role.values()),
            op("GET", "/api/equipment", "equipment:read", Role.values()),
            op("GET", "/api/equipment/{id}", "equipment:read", Role.values()),
            op("GET", "/api/fault-types", "fault_type:read", Role.values()),
            op("GET", "/api/users", "user:list_technicians", Role.SUPERVISOR),
            op("POST", "/api/work-orders", "work_order:create",
                    Role.OPERATOR, Role.TECHNICIAN, Role.SUPERVISOR),
            op("GET", "/api/work-orders", "work_order:read", Role.values()),
            op("GET", "/api/work-orders/{id}", "work_order:read", Role.values()),
            op("POST", "/api/work-orders/{id}/dispatch", "work_order:dispatch", Role.SUPERVISOR),
            op("POST", "/api/work-orders/{id}/accept", "work_order:accept", Role.TECHNICIAN),
            op("POST", "/api/work-orders/{id}/safety-confirmations", "permit:submit", Role.TECHNICIAN),
            op("POST", "/api/work-orders/{id}/safety-permits/review", "permit:review", Role.SUPERVISOR),
            op("GET", "/api/work-orders/{id}/safety-permits", "permit:read",
                    Role.OPERATOR, Role.TECHNICIAN, Role.SUPERVISOR),
            op("POST", "/api/work-orders/{id}/start", "repair:start", Role.TECHNICIAN),
            op("POST", "/api/work-orders/{id}/pause", "repair:pause", Role.TECHNICIAN, Role.SUPERVISOR),
            op("POST", "/api/work-orders/{id}/continue-repair", "repair:continue",
                    Role.TECHNICIAN, Role.SUPERVISOR),
            op("PUT", "/api/work-orders/{id}/repair-record", "repair:record:write", Role.TECHNICIAN),
            op("POST", "/api/work-orders/{id}/submit-acceptance", "acceptance:submit", Role.TECHNICIAN),
            op("POST", "/api/work-orders/{id}/acceptance", "acceptance:decide", Role.OPERATOR),
            op("POST", "/api/work-orders/{id}/close", "work_order:close", Role.SUPERVISOR),
            op("POST", "/api/work-orders/{id}/cancel", "work_order:cancel", Role.SUPERVISOR),
            op("GET", "/api/alarm-episodes", "alarm_episode:read", Role.SUPERVISOR),
            op("POST", "/api/equipment/{id}/simulated-alarms", "alarm:simulate", Role.SUPERVISOR),
            op("GET", "/api/source-events", "source_event:read", Role.SUPERVISOR),
            op("POST", "/api/source-events/{event_row_id}/dedup-review",
                    "source_event:dedup_review", Role.SUPERVISOR),
            op("GET", "/api/spare-parts", "spare_part:read",
                    Role.TECHNICIAN, Role.SUPERVISOR, Role.STOREKEEPER),
            op("GET", "/api/spare-parts/{id}/movements", "spare_part:movement:read",
                    Role.SUPERVISOR, Role.STOREKEEPER),
            op("POST", "/api/spare-parts/{id}/receive", "spare_part:receive", Role.STOREKEEPER),
            op("GET", "/api/spare-parts/return-tasks", "spare_part:return_task:read",
                    Role.SUPERVISOR, Role.STOREKEEPER),
            op("POST", "/api/work-orders/{id}/reservations", "reservation:create", Role.TECHNICIAN),
            op("GET", "/api/work-orders/{id}/reservations", "reservation:read", Role.values()),
            op("POST", "/api/reservations/{id}/issue", "reservation:issue", Role.STOREKEEPER),
            op("POST", "/api/reservations/{id}/return", "reservation:return", Role.STOREKEEPER),
            op("POST", "/api/reservations/{id}/release", "reservation:release", Role.SUPERVISOR),
            op("GET", "/api/audit-logs", "audit_log:read", Role.SUPERVISOR),
            op("GET", "/api/telemetry/latest", "telemetry:read", Role.values()),
            op("GET", "/api/equipment/{id}/telemetry", "telemetry:read", Role.values()),
            op("POST", "/api/work-orders/{id}/advice", "advice:create", Role.TECHNICIAN),
            op("GET", "/api/agent-runs/{id}", "agent_run:read", Role.TECHNICIAN, Role.SUPERVISOR),
            op("GET", "/api/reports/sla", "report:sla:read", Role.SUPERVISOR));

    private AuthorizationMatrixFixture() {
    }

    public static Set<String> expectedJwtKeys() {
        return EXPECTED_OPERATIONS.stream()
                .map(ExpectedOperation::key)
                .collect(Collectors.toCollection(TreeSet::new));
    }

    public static Set<Role> allRoles() {
        return EnumSet.allOf(Role.class);
    }

    private static ExpectedOperation op(String method, String path, String permission, Role... roles) {
        return new ExpectedOperation(method, path, permission, Set.of(roles));
    }

    public record ExpectedOperation(String method, String path, String permission, Set<Role> roles) {

        public ExpectedOperation {
            roles = Set.copyOf(roles);
        }

        public String key() {
            return method + " " + path;
        }

        public boolean allows(Role role) {
            return roles.contains(role);
        }

        public Role firstAllowedRole() {
            return EnumSet.copyOf(roles).iterator().next();
        }
    }
}