package com.equipops.workorder.web;

import java.time.Instant;

import com.equipops.intake.IntakeRepository.SourceEventView;

/**
 * Operator-facing source event summary: only event source type and time, with
 * no review opinion or raw text.
 */
public record SourceEventBriefResponse(String source_type, Instant event_time) {

    public static SourceEventBriefResponse from(SourceEventView event) {
        return new SourceEventBriefResponse(event.sourceType(), event.eventTime());
    }
}
