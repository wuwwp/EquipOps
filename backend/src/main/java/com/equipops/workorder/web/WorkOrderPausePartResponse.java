package com.equipops.workorder.web;

import java.math.BigDecimal;

import com.equipops.workorder.query.WorkOrderQueryService.PausePartDetail;

public record WorkOrderPausePartResponse(
        long part_id,
        String part_code,
        String part_name,
        String unit,
        BigDecimal required_quantity,
        BigDecimal issued_quantity,
        boolean satisfied) {

    public static WorkOrderPausePartResponse from(PausePartDetail detail) {
        return new WorkOrderPausePartResponse(
                detail.partId(),
                detail.partCode(),
                detail.partName(),
                detail.unit(),
                detail.requiredQuantity(),
                detail.issuedQuantity(),
                detail.satisfied());
    }
}