package com.equipops.downtime;

import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

import org.springframework.stereotype.Service;

import com.equipops.catalog.CatalogRepository;
import com.equipops.downtime.DowntimeRepository.DowntimeRecord;
import com.equipops.downtime.DowntimeRepository.NewDowntime;

/**
 * Intake-side downtime attachment. The caller must already hold the equipment
 * row lock and run inside the same transaction.
 */
@Service
public class DowntimeService {

    public static final String SOURCE_MANUAL_REPORT = "manual_report";
    public static final String RELATION_PRIMARY = "primary";
    public static final String RELATION_LINKED = "linked";

    private final DowntimeRepository downtimeRepository;
    private final CatalogRepository catalogRepository;

    public DowntimeService(DowntimeRepository downtimeRepository, CatalogRepository catalogRepository) {
        this.downtimeRepository = downtimeRepository;
        this.catalogRepository = catalogRepository;
    }

    public IntakeDowntimeAttachment attachOnIntake(long equipmentId,
                                                   long workOrderId,
                                                   String sourceType,
                                                   String faultTypeName,
                                                   Instant occurredAt,
                                                   boolean isDowntime,
                                                   Instant now) {
        Instant effectiveStart = occurredAt.isAfter(now) ? now : occurredAt;
        Optional<DowntimeRecord> active = downtimeRepository.findActiveByEquipmentIdForUpdate(equipmentId);
        if (active.isPresent()) {
            DowntimeRecord downtime = active.get();
            if (effectiveStart.isBefore(downtime.startedAt())
                    && !effectiveStart.isBefore(now.minus(Duration.ofHours(24)))) {
                downtimeRepository.updateStartedAt(downtime.id(), effectiveStart);
            }
            if (!downtimeRepository.existsLink(downtime.id(), workOrderId)) {
                downtimeRepository.linkWorkOrder(
                        downtime.id(), workOrderId, RELATION_LINKED, now);
            }
            recalculateEquipmentStatusOnAttachment(equipmentId, now);
            return new IntakeDowntimeAttachment(downtime.id(), RELATION_LINKED);
        }
        if (!isDowntime) {
            return IntakeDowntimeAttachment.none();
        }
        long downtimeId = downtimeRepository.create(new NewDowntime(
                equipmentId, effectiveStart, faultTypeName, sourceType, "active", now));
        downtimeRepository.linkWorkOrder(downtimeId, workOrderId, RELATION_PRIMARY, now);
        recalculateEquipmentStatusOnAttachment(equipmentId, now);
        return new IntakeDowntimeAttachment(downtimeId, RELATION_PRIMARY);
    }

    private void recalculateEquipmentStatusOnAttachment(long equipmentId, Instant now) {
        String currentStatus = catalogRepository.findEquipmentById(equipmentId)
                .map(equipment -> equipment.status())
                .orElseThrow(() -> new IllegalStateException(
                        "设备不存在，无法重算状态: equipment_id=" + equipmentId));
        EquipmentStatusRules.recalculateOnDowntimeAttachment(
                catalogRepository, downtimeRepository, equipmentId, currentStatus, now);
    }

    public record IntakeDowntimeAttachment(Long downtimeId, String relationType) {

        public static IntakeDowntimeAttachment none() {
            return new IntakeDowntimeAttachment(null, null);
        }
    }
}
