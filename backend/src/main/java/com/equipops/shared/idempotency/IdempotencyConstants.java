package com.equipops.shared.idempotency;

import java.time.Duration;

public final class IdempotencyConstants {

    public static final String HEADER_NAME = "Idempotency-Key";
    public static final String REPLAY_HEADER_NAME = "Idempotent-Replay";
    public static final String REPLAY_HEADER_VALUE = "true";
    public static final Duration LEASE_DURATION = Duration.ofMinutes(5);
    public static final Duration RETENTION_DURATION = Duration.ofHours(24);
    public static final int MAX_CLAIM_ATTEMPTS = 8;

    private IdempotencyConstants() {
    }
}
