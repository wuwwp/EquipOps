package com.equipops.inventory.web;

import java.math.BigDecimal;
import java.time.Instant;

import com.equipops.inventory.InventoryRepository.SparePartRecord;

public record SparePartFullResponse(
        long id,
        String part_code,
        String name,
        String specification,
        String unit,
        String warehouse,
        BigDecimal on_hand_quantity,
        BigDecimal reserved_quantity,
        BigDecimal available_quantity,
        BigDecimal issued_quantity,
        BigDecimal returned_quantity,
        BigDecimal safety_stock,
        String currency,
        BigDecimal unit_price,
        Instant created_at,
        Instant updated_at) {

    public static SparePartFullResponse from(SparePartRecord part) {
        return new SparePartFullResponse(
                part.id(),
                part.partCode(),
                part.name(),
                part.specification(),
                part.unit(),
                part.warehouse(),
                part.onHandQuantity(),
                part.reservedQuantity(),
                part.availableQuantity(),
                part.issuedQuantity(),
                part.returnedQuantity(),
                part.safetyStock(),
                part.currency(),
                part.unitPrice(),
                part.createdAt(),
                part.updatedAt());
    }
}
