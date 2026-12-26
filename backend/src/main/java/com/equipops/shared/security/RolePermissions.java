package com.equipops.shared.security;

import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * Single production role-to-permission mapping. Kept in code; tests compare
 * it against an independently approved operation table.
 */
public final class RolePermissions {

    private static final Map<Role, Set<Permission>> PERMISSIONS;

    static {
        Map<Role, Set<Permission>> map = new EnumMap<>(Role.class);
        map.put(Role.OPERATOR, setOf(
                Permission.AUTH_ME,
                Permission.EQUIPMENT_SCAN,
                Permission.EQUIPMENT_READ,
                Permission.FAULT_TYPE_READ,
                Permission.WORK_ORDER_CREATE,
                Permission.WORK_ORDER_READ,
                Permission.PERMIT_READ,
                Permission.ACCEPTANCE_DECIDE,
                Permission.RESERVATION_READ,
                Permission.TELEMETRY_READ));
        map.put(Role.TECHNICIAN, setOf(
                Permission.AUTH_ME,
                Permission.EQUIPMENT_SCAN,
                Permission.EQUIPMENT_READ,
                Permission.FAULT_TYPE_READ,
                Permission.WORK_ORDER_CREATE,
                Permission.WORK_ORDER_READ,
                Permission.WORK_ORDER_ACCEPT,
                Permission.PERMIT_SUBMIT,
                Permission.PERMIT_READ,
                Permission.REPAIR_START,
                Permission.REPAIR_PAUSE,
                Permission.REPAIR_CONTINUE,
                Permission.REPAIR_RECORD_WRITE,
                Permission.ACCEPTANCE_SUBMIT,
                Permission.SPARE_PART_READ,
                Permission.RESERVATION_CREATE,
                Permission.RESERVATION_READ,
                Permission.TELEMETRY_READ,
                Permission.ADVICE_CREATE,
                Permission.AGENT_RUN_READ));
        map.put(Role.SUPERVISOR, setOf(
                Permission.AUTH_ME,
                Permission.EQUIPMENT_SCAN,
                Permission.EQUIPMENT_READ,
                Permission.FAULT_TYPE_READ,
                Permission.USER_LIST_TECHNICIANS,
                Permission.WORK_ORDER_CREATE,
                Permission.WORK_ORDER_READ,
                Permission.WORK_ORDER_DISPATCH,
                Permission.PERMIT_REVIEW,
                Permission.PERMIT_READ,
                Permission.REPAIR_PAUSE,
                Permission.REPAIR_CONTINUE,
                Permission.WORK_ORDER_CLOSE,
                Permission.WORK_ORDER_CANCEL,
                Permission.ALARM_EPISODE_READ,
                Permission.ALARM_SIMULATE,
                Permission.SOURCE_EVENT_READ,
                Permission.SOURCE_EVENT_DEDUP_REVIEW,
                Permission.SPARE_PART_READ,
                Permission.SPARE_PART_MOVEMENT_READ,
                Permission.SPARE_PART_RETURN_TASK_READ,
                Permission.RESERVATION_READ,
                Permission.RESERVATION_RELEASE,
                Permission.AUDIT_LOG_READ,
                Permission.TELEMETRY_READ,
                Permission.AGENT_RUN_READ,
                Permission.REPORT_SLA_READ));
        map.put(Role.STOREKEEPER, setOf(
                Permission.AUTH_ME,
                Permission.EQUIPMENT_SCAN,
                Permission.EQUIPMENT_READ,
                Permission.FAULT_TYPE_READ,
                Permission.WORK_ORDER_READ,
                Permission.SPARE_PART_READ,
                Permission.SPARE_PART_MOVEMENT_READ,
                Permission.SPARE_PART_RECEIVE,
                Permission.SPARE_PART_RETURN_TASK_READ,
                Permission.RESERVATION_READ,
                Permission.RESERVATION_ISSUE,
                Permission.RESERVATION_RETURN,
                Permission.TELEMETRY_READ));
        PERMISSIONS = Collections.unmodifiableMap(map);
    }

    private RolePermissions() {
    }

    public static Set<Permission> permissions(Role role) {
        return PERMISSIONS.getOrDefault(role, Set.of());
    }

    public static boolean grants(Role role, Permission permission) {
        return permissions(role).contains(permission);
    }

    public static Map<Role, Set<Permission>> all() {
        return PERMISSIONS;
    }

    private static Set<Permission> setOf(Permission... permissions) {
        EnumSet<Permission> set = EnumSet.noneOf(Permission.class);
        Collections.addAll(set, permissions);
        return Collections.unmodifiableSet(set);
    }
}