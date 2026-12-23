package com.equipops.repair.web;

import java.math.BigDecimal;

import com.equipops.repair.WorkOrderProgressService.PausePartResult;

public record PausePartResponse(
        long part_id,
        String part_code,
        String part_name,
        String unit,
        BigDecimal required_quantity) {

    public static PausePartResponse from(PausePartResult result) {
        return new PausePartResponse(
                result.partId(),
                result.partCode(),
                result.partName(),
                result.unit(),
                result.requiredQuantity());
    }
}