package com.equipops.shared.time;

import java.time.Duration;
import java.time.Instant;

/**
 * Shared time-interval guards for persisted business intervals. Intervals must
 * never be written with end before start; violating that is a programming or
 * data-integrity error and fails the enclosing transaction loudly.
 */
public final class TimeIntervals {

    private TimeIntervals() {
    }

    public static Instant requireOrdered(Instant start, Instant end, String context) {
        if (start == null || end == null || end.isBefore(start)) {
            throw new IllegalStateException("时间区间倒置(" + context + "): start=" + start + ", end=" + end);
        }
        return end;
    }

    public static long durationSeconds(Instant start, Instant end, String context) {
        requireOrdered(start, end, context);
        return Duration.between(start, end).getSeconds();
    }
}
