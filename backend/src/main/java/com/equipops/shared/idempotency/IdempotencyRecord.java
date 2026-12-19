package com.equipops.shared.idempotency;

import java.time.Instant;

public record IdempotencyRecord(
        long id,
        long actorId,
        String endpoint,
        String idempotencyKey,
        String requestHash,
        String state,
        String ownerToken,
        Instant leaseExpiresAt,
        Integer responseStatus,
        String responseBody,
        Long resourceId,
        Instant createdAt,
        Instant completedAt,
        Instant expiresAt) {

    public boolean isCompleted() {
        return "completed".equals(state);
    }

    public boolean isProcessing() {
        return "processing".equals(state);
    }

    public boolean isExpiredAt(Instant now) {
        return !expiresAt.isAfter(now);
    }

    public boolean isLeaseExpiredAt(Instant now) {
        return leaseExpiresAt.isBefore(now);
    }
}
