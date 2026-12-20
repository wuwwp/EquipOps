package com.equipops.inventory.web;

import java.util.List;

import com.equipops.inventory.InventoryService.SparePartPage;

public record SparePartFullListResponse(
        List<SparePartFullResponse> items,
        int page,
        int size,
        long total) {

    public static SparePartFullListResponse from(SparePartPage result) {
        return new SparePartFullListResponse(
                result.items().stream().map(SparePartFullResponse::from).toList(),
                result.page(),
                result.size(),
                result.total());
    }
}
