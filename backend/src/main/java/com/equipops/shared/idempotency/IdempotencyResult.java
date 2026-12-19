package com.equipops.shared.idempotency;

import java.util.Map;

public record IdempotencyResult<T>(int status, T body, boolean replayed) {

    public Map<String, String> headers() {
        if (!replayed) {
            return Map.of();
        }
        return Map.of(IdempotencyConstants.REPLAY_HEADER_NAME, IdempotencyConstants.REPLAY_HEADER_VALUE);
    }
}
