package com.equipops.permit.web;

import java.util.List;

import com.equipops.permit.SafetyPermitService.PermitHistory;

public record SafetyPermitHistoryTechnicianResponse(
        int latest_version,
        List<SafetyPermitVersionTechnicianResponse> permits) {

    public static SafetyPermitHistoryTechnicianResponse from(PermitHistory history) {
        return new SafetyPermitHistoryTechnicianResponse(
                history.latestVersion(),
                history.permits().stream().map(SafetyPermitVersionTechnicianResponse::from).toList());
    }
}
