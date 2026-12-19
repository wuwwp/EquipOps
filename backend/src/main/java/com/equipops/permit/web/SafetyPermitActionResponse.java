package com.equipops.permit.web;

import com.equipops.permit.SafetyPermitService.SafetyPermitActionResult;

public record SafetyPermitActionResponse(
        long work_order_id,
        String order_no,
        String status,
        SafetyPermitVersionFullResponse permit) {

    public static SafetyPermitActionResponse from(SafetyPermitActionResult result) {
        return new SafetyPermitActionResponse(
                result.workOrderId(),
                result.orderNo(),
                result.status(),
                SafetyPermitVersionFullResponse.from(result.permit()));
    }
}
