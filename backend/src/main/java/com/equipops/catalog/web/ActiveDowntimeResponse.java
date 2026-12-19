package com.equipops.catalog.web;

import java.time.Instant;

import com.equipops.catalog.CatalogRepository.ActiveDowntimeRecord;

public record ActiveDowntimeResponse(long id, Instant started_at, String reason, String status) {

    public static ActiveDowntimeResponse from(ActiveDowntimeRecord downtime) {
        return new ActiveDowntimeResponse(
                downtime.id(), downtime.startedAt(), downtime.reason(), downtime.status());
    }
}
