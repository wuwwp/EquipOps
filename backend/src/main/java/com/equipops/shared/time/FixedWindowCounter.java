package com.equipops.shared.time;

import java.time.Clock;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Single-instance fixed-window attempt counter. Each key may make the configured
 * number of attempts per aligned window; further attempts are rejected until the
 * next window with a retry-after value in seconds. Stale windows are pruned once
 * the map exceeds the cleanup threshold.
 */
public final class FixedWindowCounter<K> {

    private final Clock clock;
    private final int maxAttempts;
    private final long windowMillis;
    private final int cleanupThreshold;
    private final ConcurrentHashMap<K, Window> windows = new ConcurrentHashMap<>();

    public FixedWindowCounter(Clock clock, int maxAttempts, long windowMillis, int cleanupThreshold) {
        this.clock = clock;
        this.maxAttempts = maxAttempts;
        this.windowMillis = windowMillis;
        this.cleanupThreshold = cleanupThreshold;
    }

    public Result tryAcquire(K key) {
        long nowMillis = clock.millis();
        long windowStart = Math.floorDiv(nowMillis, windowMillis) * windowMillis;
        cleanupIfNeeded(windowStart);
        AtomicReference<Result> result = new AtomicReference<>();
        windows.compute(key, (ignored, existing) -> {
            if (existing == null || existing.windowStartMillis() != windowStart) {
                result.set(Result.permit());
                return new Window(windowStart, 1);
            }
            if (existing.count() < maxAttempts) {
                result.set(Result.permit());
                return new Window(windowStart, existing.count() + 1);
            }
            result.set(new Result(false, retryAfterSeconds(nowMillis, windowStart)));
            return existing;
        });
        return result.get();
    }

    public void remove(K key) {
        windows.remove(key);
    }

    public void clear() {
        windows.clear();
    }

    private void cleanupIfNeeded(long currentWindowStart) {
        if (windows.size() > cleanupThreshold) {
            for (var entry : windows.entrySet()) {
                if (entry.getValue().windowStartMillis() < currentWindowStart - windowMillis) {
                    windows.remove(entry.getKey(), entry.getValue());
                }
            }
        }
    }

    private long retryAfterSeconds(long nowMillis, long windowStart) {
        long resetAt = windowStart + windowMillis;
        long remainingMillis = Math.max(1, resetAt - nowMillis);
        return (remainingMillis + 999) / 1000;
    }

    public record Result(boolean allowed, long retryAfterSeconds) {

        public static Result permit() {
            return new Result(true, 0);
        }
    }

    private record Window(long windowStartMillis, int count) {
    }
}
