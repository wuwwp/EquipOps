package com.equipops.permit.web;

import java.util.List;

import com.equipops.permit.SafetyPermitService.PermitHistory;

public record SafetyPermitHistoryFullResponse(
        int latest_version,
        List<SafetyPermitVersionFullResponse> permits) {

    public static SafetyPermitHistoryFullResponse from(PermitHistory history) {
        return new SafetyPermitHistoryFullResponse(
                history.latestVersion(),
                history.permits().stream().map(SafetyPermitVersionFullResponse::from).toList());
    }
}
