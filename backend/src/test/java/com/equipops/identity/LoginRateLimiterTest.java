package com.equipops.identity;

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

class LoginRateLimiterTest {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");

    @Test
    void allowsTenAttemptsPerMinuteAndRejectsEleventhWithRetryAfter() {
        MutableClock clock = new MutableClock(T0, ZoneOffset.UTC);
        LoginRateLimiter limiter = new LoginRateLimiter(clock);

        for (int attempt = 1; attempt <= LoginRateLimiter.MAX_ATTEMPTS; attempt++) {
            assertThat(limiter.tryAcquire("operator1", "10.0.0.1").allowed()).isTrue();
        }

        LoginRateLimiter.RateLimitResult denied = limiter.tryAcquire("operator1", "10.0.0.1");
        assertThat(denied.allowed()).isFalse();
        assertThat(denied.retryAfterSeconds()).isEqualTo(60);

        clock.advance(Duration.ofSeconds(59));
        LoginRateLimiter.RateLimitResult almostReset = limiter.tryAcquire("operator1", "10.0.0.1");
        assertThat(almostReset.allowed()).isFalse();
        assertThat(almostReset.retryAfterSeconds()).isEqualTo(1);

        clock.advance(Duration.ofSeconds(1));
        assertThat(limiter.tryAcquire("operator1", "10.0.0.1").allowed()).isTrue();
    }

    @Test
    void isolatesCountersByUsernameAndIpAndDoesNotDependOnPassword() {
        MutableClock clock = new MutableClock(T0, ZoneOffset.UTC);
        LoginRateLimiter limiter = new LoginRateLimiter(clock);

        for (int attempt = 1; attempt <= LoginRateLimiter.MAX_ATTEMPTS; attempt++) {
            assertThat(limiter.tryAcquire("operator1", "10.0.0.1").allowed()).isTrue();
        }
        assertThat(limiter.tryAcquire("operator1", "10.0.0.1").allowed()).isFalse();
        assertThat(limiter.tryAcquire("operator1", "10.0.0.2").allowed()).isTrue();
        assertThat(limiter.tryAcquire("operator2", "10.0.0.1").allowed()).isTrue();
    }

    @Test
    void concurrentAttemptsCannotExceedTheWindowLimit() throws Exception {
        MutableClock clock = new MutableClock(T0, ZoneOffset.UTC);
        LoginRateLimiter limiter = new LoginRateLimiter(clock);
        ExecutorService executor = Executors.newFixedThreadPool(8);
        try {
            List<Callable<Boolean>> tasks = java.util.stream.IntStream.range(0, 30)
                    .mapToObj(index -> (Callable<Boolean>) () ->
                            limiter.tryAcquire("operator1", "10.0.0.1").allowed())
                    .toList();
            int allowed = 0;
            for (Future<Boolean> future : executor.invokeAll(tasks)) {
                if (future.get()) {
                    allowed++;
                }
            }
            assertThat(allowed).isEqualTo(LoginRateLimiter.MAX_ATTEMPTS);
        } finally {
            executor.shutdownNow();
        }
    }
}
