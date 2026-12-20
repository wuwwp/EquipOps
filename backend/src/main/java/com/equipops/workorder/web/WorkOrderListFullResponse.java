package com.equipops.workorder.web;

import java.util.List;

import com.equipops.workorder.query.WorkOrderQueryService.WorkOrderPage;

public record WorkOrderListFullResponse(
        List<WorkOrderBasicFullResponse> items,
        int page,
        int size,
        long total) {

    public static WorkOrderListFullResponse from(WorkOrderPage page) {
        return new WorkOrderListFullResponse(
                page.items().stream().map(WorkOrderBasicFullResponse::from).toList(),
                page.page(),
                page.size(),
                page.total());
    }
}
