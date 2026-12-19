package com.equipops.shared.idempotency;

import java.time.Instant;
import java.util.Optional;

public interface IdempotencyStore {

    IdempotencyClaimResult claim(IdempotencyClaimRequest request);

    boolean complete(long actorId,
                     String endpoint,
                     String idempotencyKey,
                     String ownerToken,
                     int responseStatus,
                     String responseBody,
                     Instant completedAt);

    boolean deleteProcessing(long actorId, String endpoint, String idempotencyKey, String ownerToken);

    Optional<IdempotencyRecord> findByScope(long actorId, String endpoint, String idempotencyKey);
}
