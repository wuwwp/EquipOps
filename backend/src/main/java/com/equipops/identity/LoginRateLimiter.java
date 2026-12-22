package com.equipops.identity;

import java.time.Clock;

import org.springframework.stereotype.Component;

import com.equipops.shared.time.FixedWindowCounter;

/**
 * Single-instance fixed-window limiter keyed by username + server-observed IP.
 * The window resets on app restart, which is accepted for the phase 1
 * single-instance deployment.
 */
@Component
public class LoginRateLimiter {

    public static final int MAX_ATTEMPTS = 10;
    public static final long WINDOW_MILLIS = 60_000L;
    private static final int CLEANUP_THRESHOLD = 10_000;

    private final FixedWindowCounter<Key> counter;

    public LoginRateLimiter(Clock clock) {
        this.counter = new FixedWindowCounter<>(clock, MAX_ATTEMPTS, WINDOW_MILLIS, CLEANUP_THRESHOLD);
    }

    public RateLimitResult tryAcquire(String username, String ip) {
        FixedWindowCounter.Result result = counter.tryAcquire(new Key(username, ip == null ? "" : ip));
        return new RateLimitResult(result.allowed(), result.retryAfterSeconds());
    }

    public record RateLimitResult(boolean allowed, long retryAfterSeconds) {

        public static RateLimitResult permit() {
            return new RateLimitResult(true, 0);
        }
    }

    private record Key(String username, String ip) {
    }
}
