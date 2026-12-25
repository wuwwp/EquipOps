package com.equipops.catalog;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * Read-only catalog queries owned by the catalog module.
 */
public interface CatalogRepository {

    record EquipmentRecord(
            long id,
            String assetCode,
            String name,
            String equipmentType,
            String workshop,
            String location,
            String criticality,
            String status,
            LocalDate commissionedOn,
            Instant createdAt,
            Instant updatedAt) {
    }

    record ActiveDowntimeRecord(long id, Instant startedAt, String reason, String status) {
    }

    record OpenWorkOrderRecord(
            long id,
            String orderNo,
            String status,
            String faultTypeCode,
            Long reporterId,
            Long assignedTo,
            boolean sparePartLinked) {

        public OpenWorkOrderRecord(long id, String orderNo, String status, String faultTypeCode) {
            this(id, orderNo, status, faultTypeCode, null, null, false);
        }
    }

    record FaultTypeRecord(String code, String name, String defaultPriority, String equipmentType) {
    }

    record FaultTypeDetailRecord(
            String code,
            String name,
            String defaultPriority,
            String equipmentType,
            List<String> aliases) {
    }

    Optional<EquipmentRecord> findEquipmentByActiveQrToken(String token);

    List<EquipmentRecord> findEquipment(int page, int size);

    long countEquipment();

    Optional<EquipmentRecord> findEquipmentById(long id);

    Optional<EquipmentRecord> lockEquipmentById(long id);

    Optional<EquipmentRecord> lockEquipmentByAssetCode(String assetCode);

    Optional<FaultTypeDetailRecord> findActiveFaultTypeByCode(String code);

    List<FaultTypeDetailRecord> findActiveFaultTypeDetails();

    void updateEquipmentStatus(long equipmentId, String status, Instant updatedAt);

    Optional<ActiveDowntimeRecord> findActiveDowntime(long equipmentId);

    List<OpenWorkOrderRecord> findOpenWorkOrders(long equipmentId);

    List<FaultTypeRecord> findActiveFaultTypes();
}
