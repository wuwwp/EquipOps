package com.equipops.shared.idempotency;

public record IdempotencyContext(
        long recordId,
        String ownerToken,
        long actorId,
        String endpoint,
        String idempotencyKey,
        String requestHash) {
}
