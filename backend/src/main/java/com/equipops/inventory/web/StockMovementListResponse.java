package com.equipops.inventory.web;

import java.util.List;

import com.equipops.inventory.InventoryService.StockMovementPage;

public record StockMovementListResponse(
        List<StockMovementResponse> items,
        int page,
        int size,
        long total) {

    public static StockMovementListResponse from(StockMovementPage result) {
        return new StockMovementListResponse(
                result.items().stream().map(StockMovementResponse::from).toList(),
                result.page(),
                result.size(),
                result.total());
    }
}
