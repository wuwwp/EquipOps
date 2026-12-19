package com.equipops.catalog.web;

import java.time.Instant;
import java.time.LocalDate;

import com.equipops.catalog.CatalogRepository.EquipmentRecord;

public record EquipmentResponse(
        long id,
        String asset_code,
        String name,
        String equipment_type,
        String workshop,
        String location,
        String criticality,
        String status,
        LocalDate commissioned_on,
        Instant created_at,
        Instant updated_at) {

    public static EquipmentResponse from(EquipmentRecord equipment) {
        return new EquipmentResponse(
                equipment.id(),
                equipment.assetCode(),
                equipment.name(),
                equipment.equipmentType(),
                equipment.workshop(),
                equipment.location(),
                equipment.criticality(),
                equipment.status(),
                equipment.commissionedOn(),
                equipment.createdAt(),
                equipment.updatedAt());
    }
}
