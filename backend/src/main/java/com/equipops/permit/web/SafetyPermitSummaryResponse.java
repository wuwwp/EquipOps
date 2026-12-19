package com.equipops.permit.web;

import java.time.Instant;

import com.equipops.permit.PermitRepository.PermitRecord;

public record SafetyPermitSummaryResponse(
        int latest_version,
        SafetyPermitSummary current) {

    public static SafetyPermitSummaryResponse fromLatest(int latestVersion, PermitRecord latest) {
        return new SafetyPermitSummaryResponse(
                latestVersion,
                latest == null ? null : new SafetyPermitSummary(
                        latest.version(), latest.result(), latest.evaluatedAt()));
    }

    public record SafetyPermitSummary(int version, String result, Instant evaluated_at) {
    }
}
