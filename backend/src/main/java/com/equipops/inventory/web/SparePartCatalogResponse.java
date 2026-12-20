package com.equipops.inventory.web;

import java.math.BigDecimal;

import com.equipops.inventory.InventoryRepository.SparePartRecord;

public record SparePartCatalogResponse(
        long id,
        String part_code,
        String name,
        String unit,
        BigDecimal available_quantity) {

    public static SparePartCatalogResponse from(SparePartRecord part) {
        return new SparePartCatalogResponse(
                part.id(),
                part.partCode(),
                part.name(),
                part.unit(),
                part.availableQuantity());
    }
}
