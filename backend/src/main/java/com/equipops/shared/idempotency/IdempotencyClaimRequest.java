package com.equipops.shared.idempotency;

import java.time.Instant;

public record IdempotencyClaimRequest(
        long actorId,
        String endpoint,
        String idempotencyKey,
        String requestHash,
        String ownerToken,
        Instant now,
        Instant leaseExpiresAt,
        Instant expiresAt) {
}
