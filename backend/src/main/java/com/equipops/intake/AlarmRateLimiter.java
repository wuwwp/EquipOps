package com.equipops.intake;

import java.time.Clock;

import org.springframework.stereotype.Component;

import com.equipops.shared.time.FixedWindowCounter;

/**
 * Single-instance fixed-window limiter for failed X-Alarm-Key attempts keyed
 * by server-observed source IP. Successful authentication resets the counter.
 */
@Component
public class AlarmRateLimiter {

    public static final int MAX_FAILURES = 10;
    public static final long WINDOW_MILLIS = 60_000L;
    private static final int CLEANUP_THRESHOLD = 10_000;

    private final FixedWindowCounter<String> counter;

    public AlarmRateLimiter(Clock clock) {
        this.counter = new FixedWindowCounter<>(clock, MAX_FAILURES, WINDOW_MILLIS, CLEANUP_THRESHOLD);
    }

    public RateLimitResult tryAcquireFailure(String ip) {
        FixedWindowCounter.Result result = counter.tryAcquire(ip == null ? "" : ip);
        return new RateLimitResult(result.allowed(), result.retryAfterSeconds());
    }

    public void reset(String ip) {
        counter.remove(ip == null ? "" : ip);
    }

    public void clear() {
        counter.clear();
    }

    public record RateLimitResult(boolean allowed, long retryAfterSeconds) {

        public static RateLimitResult permit() {
            return new RateLimitResult(true, 0);
        }
    }
}
