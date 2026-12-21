package com.equipops.downtime;

import java.time.Instant;

import com.equipops.catalog.CatalogRepository;

/**
 * Single source of truth for equipment.status recalculation. Only in_progress
 * work orders linked to the equipment's current active downtime count as
 * maintenance; work orders without such a link never change equipment.status,
 * and retired equipment is never overwritten.
 */
public final class EquipmentStatusRules {

    public static final String RUNNING = "running";
    public static final String DOWN = "down";
    public static final String MAINTENANCE = "maintenance";
    public static final String RETIRED = "retired";

    private EquipmentStatusRules() {
    }

    /**
     * Recalculates from the active downtime and its linked in_progress work
     * orders. When excludedWorkOrderId is non-null that work order is ignored
     * (used for paths that are leaving in_progress or being cancelled).
     */
    public static String recalculate(CatalogRepository catalogRepository,
                                     DowntimeRepository downtimeRepository,
                                     long equipmentId,
                                     String currentStatus,
                                     Long excludedWorkOrderId,
                                     Instant now) {
        if (RETIRED.equals(currentStatus)) {
            return currentStatus;
        }
        String targetStatus;
        if (!downtimeRepository.hasActiveDowntime(equipmentId)) {
            targetStatus = RUNNING;
        } else {
            boolean linkedInProgress = excludedWorkOrderId == null
                    ? downtimeRepository.hasActiveDowntimeLinkedInProgress(equipmentId)
                    : downtimeRepository.hasOtherActiveLinkedInProgress(equipmentId, excludedWorkOrderId);
            targetStatus = linkedInProgress ? MAINTENANCE : DOWN;
        }
        return sync(catalogRepository, equipmentId, currentStatus, targetStatus, now);
    }

    /**
     * Pause / submit-acceptance path: an unlinked work order must not touch
     * equipment.status; a linked one recalculates with itself excluded.
     */
    public static String recalculateAfterLeavingInProgress(CatalogRepository catalogRepository,
                                                           DowntimeRepository downtimeRepository,
                                                           long equipmentId,
                                                           String currentStatus,
                                                           long workOrderId,
                                                           Instant now) {
        if (RETIRED.equals(currentStatus)) {
            return currentStatus;
        }
        if (!downtimeRepository.hasActiveDowntimeLinkedToWorkOrder(equipmentId, workOrderId)) {
            return currentStatus;
        }
        return recalculate(catalogRepository, downtimeRepository,
                equipmentId, currentStatus, workOrderId, now);
    }

    /**
     * Intake attachment path: after linking/creating active downtime, any
     * linked in_progress work order makes the equipment maintenance, otherwise
     * it is down (retired stays untouched).
     */
    public static String recalculateOnDowntimeAttachment(CatalogRepository catalogRepository,
                                                         DowntimeRepository downtimeRepository,
                                                         long equipmentId,
                                                         String currentStatus,
                                                         Instant now) {
        if (RETIRED.equals(currentStatus)) {
            return currentStatus;
        }
        String targetStatus = downtimeRepository.hasActiveDowntimeLinkedInProgress(equipmentId)
                ? MAINTENANCE : DOWN;
        return sync(catalogRepository, equipmentId, currentStatus, targetStatus, now);
    }

    /**
     * Start / continue-repair path: only a work order linked to the active
     * downtime sets maintenance, and retired is preserved.
     */
    public static String applyStartMaintenance(CatalogRepository catalogRepository,
                                               DowntimeRepository downtimeRepository,
                                               long equipmentId,
                                               String currentStatus,
                                               long workOrderId,
                                               Instant now) {
        if (RETIRED.equals(currentStatus)) {
            return currentStatus;
        }
        if (!downtimeRepository.hasActiveDowntimeLinkedToWorkOrder(equipmentId, workOrderId)) {
            return currentStatus;
        }
        return sync(catalogRepository, equipmentId, currentStatus, MAINTENANCE, now);
    }

    private static String sync(CatalogRepository catalogRepository,
                               long equipmentId,
                               String currentStatus,
                               String targetStatus,
                               Instant now) {
        if (!targetStatus.equals(currentStatus)) {
            catalogRepository.updateEquipmentStatus(equipmentId, targetStatus, now);
        }
        return targetStatus;
    }
}
