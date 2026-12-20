package com.equipops.inventory.web;

import com.equipops.inventory.InventoryService.ReceiveResult;

public record StockMutationResponse(
        SparePartFullResponse spare_part,
        StockMovementResponse movement) {

    public static StockMutationResponse from(ReceiveResult result) {
        return new StockMutationResponse(
                SparePartFullResponse.from(result.sparePart()),
                StockMovementResponse.from(result.movement()));
    }
}
