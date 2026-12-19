package com.equipops.intake;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;

import com.equipops.testsupport.MutableClock;

class AlarmRateLimiterTest {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");

    @Test
    void allowsTenFailuresPerMinuteThenRejectsWithRetryAfterAndUnblocksAfterWindow() {
        MutableClock clock = new MutableClock(T0, ZoneOffset.UTC);
        AlarmRateLimiter limiter = new AlarmRateLimiter(clock);

        for (int attempt = 1; attempt <= AlarmRateLimiter.MAX_FAILURES; attempt++) {
            assertThat(limiter.tryAcquireFailure("10.0.0.1").allowed()).isTrue();
        }
        AlarmRateLimiter.RateLimitResult denied = limiter.tryAcquireFailure("10.0.0.1");
        assertThat(denied.allowed()).isFalse();
        assertThat(denied.retryAfterSeconds()).isEqualTo(60);

        clock.advance(Duration.ofSeconds(59));
        AlarmRateLimiter.RateLimitResult almostReset = limiter.tryAcquireFailure("10.0.0.1");
        assertThat(almostReset.allowed()).isFalse();
        assertThat(almostReset.retryAfterSeconds()).isEqualTo(1);

        clock.advance(Duration.ofSeconds(1));
        assertThat(limiter.tryAcquireFailure("10.0.0.1").allowed()).isTrue();
    }

    @Test
    void isolatesCountersByIpAndResetClearsFailures() {
        MutableClock clock = new MutableClock(T0, ZoneOffset.UTC);
        AlarmRateLimiter limiter = new AlarmRateLimiter(clock);

        for (int attempt = 1; attempt <= AlarmRateLimiter.MAX_FAILURES; attempt++) {
            assertThat(limiter.tryAcquireFailure("10.0.0.1").allowed()).isTrue();
        }
        assertThat(limiter.tryAcquireFailure("10.0.0.1").allowed()).isFalse();
        assertThat(limiter.tryAcquireFailure("10.0.0.2").allowed()).isTrue();

        limiter.reset("10.0.0.1");
        assertThat(limiter.tryAcquireFailure("10.0.0.1").allowed()).isTrue();
    }

    @Test
    void concurrentFailuresCannotExceedTheWindowLimit() throws Exception {
        MutableClock clock = new MutableClock(T0, ZoneOffset.UTC);
        AlarmRateLimiter limiter = new AlarmRateLimiter(clock);
        ExecutorService executor = Executors.newFixedThreadPool(8);
        try {
            List<Callable<Boolean>> tasks = java.util.stream.IntStream.range(0, 30)
                    .mapToObj(index -> (Callable<Boolean>) () ->
                            limiter.tryAcquireFailure("10.0.0.1").allowed())
                    .toList();
            int allowed = 0;
            for (Future<Boolean> future : executor.invokeAll(tasks)) {
                if (future.get()) {
                    allowed++;
                }
            }
            assertThat(allowed).isEqualTo(AlarmRateLimiter.MAX_FAILURES);
        } finally {
            executor.shutdownNow();
        }
    }
}
