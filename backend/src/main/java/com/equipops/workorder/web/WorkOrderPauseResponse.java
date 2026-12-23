package com.equipops.workorder.web;

import java.time.Instant;
import java.util.List;

import com.equipops.workorder.query.WorkOrderQueryService.PauseDetail;

public record WorkOrderPauseResponse(
        long pause_id,
        String reason,
        String note,
        Instant started_at,
        List<WorkOrderPausePartResponse> parts) {

    public static WorkOrderPauseResponse from(PauseDetail detail) {
        if (detail == null) {
            return null;
        }
        return new WorkOrderPauseResponse(
                detail.pause().id(),
                detail.pause().reason(),
                detail.pause().note(),
                detail.pause().startedAt(),
                detail.parts().stream().map(WorkOrderPausePartResponse::from).toList());
    }
}