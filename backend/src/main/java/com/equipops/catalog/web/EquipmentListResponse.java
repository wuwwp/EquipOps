package com.equipops.catalog.web;

import java.util.List;

import com.equipops.catalog.CatalogService.EquipmentPage;

public record EquipmentListResponse(List<EquipmentResponse> items, int page, int size, long total) {

    public static EquipmentListResponse from(EquipmentPage result) {
        return new EquipmentListResponse(
                result.items().stream().map(EquipmentResponse::from).toList(),
                result.page(),
                result.size(),
                result.total());
    }
}
