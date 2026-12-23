package com.equipops.inventory.web;

import java.util.List;

import com.equipops.inventory.InventoryService.PendingReturnPage;

public record ReturnTaskListResponse(
        List<ReturnTaskResponse> items,
        int page,
        int size,
        long total) {

    public static ReturnTaskListResponse from(PendingReturnPage result) {
        return new ReturnTaskListResponse(
                result.items().stream().map(ReturnTaskResponse::from).toList(),
                result.page(),
                result.size(),
                result.total());
    }
}