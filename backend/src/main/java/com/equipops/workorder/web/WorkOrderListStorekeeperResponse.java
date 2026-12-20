package com.equipops.workorder.web;

import java.util.List;

import com.equipops.workorder.query.WorkOrderQueryService.WorkOrderPage;

public record WorkOrderListStorekeeperResponse(
        List<WorkOrderBasicStorekeeperResponse> items,
        int page,
        int size,
        long total) {

    public static WorkOrderListStorekeeperResponse from(WorkOrderPage page) {
        return new WorkOrderListStorekeeperResponse(
                page.items().stream().map(WorkOrderBasicStorekeeperResponse::from).toList(),
                page.page(),
                page.size(),
                page.total());
    }
}
