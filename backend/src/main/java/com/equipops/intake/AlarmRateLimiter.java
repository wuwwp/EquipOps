package com.equipops.intake;

import java.time.Clock;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import org.springframework.stereotype.Component;

/**
 * Single-instance fixed-window limiter for failed X-Alarm-Key attempts keyed
 * by server-observed source IP. Successful authentication resets the counter.
 */
@Component
public class AlarmRateLimiter {

    public static final int MAX_FAILURES = 10;
    public static final long WINDOW_MILLIS = 60_000L;
    private static final int CLEANUP_THRESHOLD = 10_000;

    private final Clock clock;
    private final ConcurrentHashMap<String, Window> windows = new ConcurrentHashMap<>();

    public AlarmRateLimiter(Clock clock) {
        this.clock = clock;
    }

    public RateLimitResult tryAcquireFailure(String ip) {
        long nowMillis = clock.millis();
        long windowStart = Math.floorDiv(nowMillis, WINDOW_MILLIS) * WINDOW_MILLIS;
        cleanupIfNeeded(windowStart);
        String key = ip == null ? "" : ip;
        AtomicReference<RateLimitResult> result = new AtomicReference<>();
        windows.compute(key, (ignored, existing) -> {
            if (existing == null || existing.windowStartMillis() != windowStart) {
                result.set(RateLimitResult.permit());
                return new Window(windowStart, 1);
            }
            if (existing.count() < MAX_FAILURES) {
                result.set(RateLimitResult.permit());
                return new Window(windowStart, existing.count() + 1);
            }
            result.set(new RateLimitResult(false, retryAfterSeconds(nowMillis, windowStart)));
            return existing;
        });
        return result.get();
    }

    public void reset(String ip) {
        windows.remove(ip == null ? "" : ip);
    }

    public void clear() {
        windows.clear();
    }

    private void cleanupIfNeeded(long currentWindowStart) {
        if (windows.size() > CLEANUP_THRESHOLD) {
            for (var entry : windows.entrySet()) {
                if (entry.getValue().windowStartMillis() < currentWindowStart - WINDOW_MILLIS) {
                    windows.remove(entry.getKey(), entry.getValue());
                }
            }
        }
    }

    private static long retryAfterSeconds(long nowMillis, long windowStart) {
        long resetAt = windowStart + WINDOW_MILLIS;
        long remainingMillis = Math.max(1, resetAt - nowMillis);
        return (remainingMillis + 999) / 1000;
    }

    public record RateLimitResult(boolean allowed, long retryAfterSeconds) {

        public static RateLimitResult permit() {
            return new RateLimitResult(true, 0);
        }
    }

    private record Window(long windowStartMillis, int count) {
    }
}
