package com.equipops.shared.security;

import java.util.Arrays;
import java.util.Optional;

/**
 * User-facing interface permissions. Phase 1 has exactly 38 codes; machine
 * alarm endpoints use {@code X-Alarm-Key} and are intentionally absent.
 */
public enum Permission {
    AUTH_ME("auth:me"),
    EQUIPMENT_SCAN("equipment:scan"),
    EQUIPMENT_READ("equipment:read"),
    FAULT_TYPE_READ("fault_type:read"),
    USER_LIST_TECHNICIANS("user:list_technicians"),
    WORK_ORDER_CREATE("work_order:create"),
    WORK_ORDER_READ("work_order:read"),
    WORK_ORDER_DISPATCH("work_order:dispatch"),
    WORK_ORDER_ACCEPT("work_order:accept"),
    PERMIT_SUBMIT("permit:submit"),
    PERMIT_REVIEW("permit:review"),
    PERMIT_READ("permit:read"),
    REPAIR_START("repair:start"),
    REPAIR_PAUSE("repair:pause"),
    REPAIR_CONTINUE("repair:continue"),
    REPAIR_RECORD_WRITE("repair:record:write"),
    ACCEPTANCE_SUBMIT("acceptance:submit"),
    ACCEPTANCE_DECIDE("acceptance:decide"),
    WORK_ORDER_CLOSE("work_order:close"),
    WORK_ORDER_CANCEL("work_order:cancel"),
    ALARM_EPISODE_READ("alarm_episode:read"),
    ALARM_SIMULATE("alarm:simulate"),
    SOURCE_EVENT_READ("source_event:read"),
    SOURCE_EVENT_DEDUP_REVIEW("source_event:dedup_review"),
    SPARE_PART_READ("spare_part:read"),
    SPARE_PART_MOVEMENT_READ("spare_part:movement:read"),
    SPARE_PART_RECEIVE("spare_part:receive"),
    SPARE_PART_RETURN_TASK_READ("spare_part:return_task:read"),
    RESERVATION_CREATE("reservation:create"),
    RESERVATION_READ("reservation:read"),
    RESERVATION_ISSUE("reservation:issue"),
    RESERVATION_RETURN("reservation:return"),
    RESERVATION_RELEASE("reservation:release"),
    AUDIT_LOG_READ("audit_log:read"),
    TELEMETRY_READ("telemetry:read"),
    ADVICE_CREATE("advice:create"),
    AGENT_RUN_READ("agent_run:read"),
    REPORT_SLA_READ("report:sla:read");

    private final String code;

    Permission(String code) {
        this.code = code;
    }

    public String code() {
        return code;
    }

    public static Optional<Permission> fromCode(String code) {
        if (code == null) {
            return Optional.empty();
        }
        return Arrays.stream(values())
                .filter(permission -> permission.code.equals(code))
                .findFirst();
    }
}