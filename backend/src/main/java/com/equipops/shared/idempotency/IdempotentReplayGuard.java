package com.equipops.shared.idempotency;

/**
 * Revalidates the caller's current identity and data scope immediately before
 * a completed idempotency record is replayed. Implementations must throw an
 * {@link com.equipops.shared.web.ApiException} when replay is no longer allowed.
 */
@FunctionalInterface
public interface IdempotentReplayGuard {

    IdempotentReplayGuard NOOP = (request, record) -> {
    };

    void check(IdempotencyRequest request, IdempotencyRecord record);
}