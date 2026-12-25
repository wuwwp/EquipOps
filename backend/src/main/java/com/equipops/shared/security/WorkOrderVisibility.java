package com.equipops.shared.security;

/**
 * 工单查看权限的唯一判定入口：列表/详情/扫码页共享同一套可见范围，
 * 避免扫码页返回当前角色点进去只能看到“工单不存在”的工单。
 */
public final class WorkOrderVisibility {

    private WorkOrderVisibility() {
    }

    public static boolean canView(
            String role,
            long actorId,
            String actorWorkshop,
            String equipmentWorkshop,
            Long reporterId,
            Long assignedTo,
            boolean hasSparePartLink) {
        if (role == null) {
            return false;
        }
        return switch (role) {
            case "supervisor" -> true;
            case "operator" -> (actorWorkshop != null && actorWorkshop.equals(equipmentWorkshop))
                    || Long.valueOf(actorId).equals(reporterId);
            case "technician" -> Long.valueOf(actorId).equals(assignedTo)
                    || Long.valueOf(actorId).equals(reporterId);
            case "storekeeper" -> hasSparePartLink;
            default -> false;
        };
    }
}