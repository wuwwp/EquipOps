package com.equipops.sla;

import java.math.BigDecimal;

public record SlaReportResponse(
        String from,
        String to,
        String timezone,
        String definition,
        SlaCounts response,
        SlaCounts resolve) {

    public record SlaCounts(long breachedCount, long validCount, BigDecimal overdueRate) {
    }
}