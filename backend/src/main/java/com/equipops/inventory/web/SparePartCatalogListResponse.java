package com.equipops.inventory.web;

import java.util.List;

import com.equipops.inventory.InventoryService.SparePartPage;

public record SparePartCatalogListResponse(
        List<SparePartCatalogResponse> items,
        int page,
        int size,
        long total) {

    public static SparePartCatalogListResponse from(SparePartPage result) {
        return new SparePartCatalogListResponse(
                result.items().stream().map(SparePartCatalogResponse::from).toList(),
                result.page(),
                result.size(),
                result.total());
    }
}
