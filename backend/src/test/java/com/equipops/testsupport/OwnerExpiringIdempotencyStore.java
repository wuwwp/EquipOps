package com.equipops.testsupport;

import java.sql.Connection;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.sql.DataSource;

import com.equipops.shared.idempotency.IdempotencyClaimRequest;
import com.equipops.shared.idempotency.IdempotencyClaimResult;
import com.equipops.shared.idempotency.IdempotencyRecord;
import com.equipops.shared.idempotency.IdempotencyStore;

/**
 * Test-only store wrapper that simulates a concurrent owner takeover right
 * before the next completion update so the completion fencing condition fails.
 */
public final class OwnerExpiringIdempotencyStore implements IdempotencyStore {

    private final IdempotencyStore delegate;
    private final DataSource dataSource;
    private final AtomicBoolean expireOwnerOnNextComplete = new AtomicBoolean(false);

    public OwnerExpiringIdempotencyStore(IdempotencyStore delegate, DataSource dataSource) {
        this.delegate = delegate;
        this.dataSource = dataSource;
    }

    public void armOwnerExpiryOnNextComplete() {
        expireOwnerOnNextComplete.set(true);
    }

    @Override
    public IdempotencyClaimResult claim(IdempotencyClaimRequest request) {
        return delegate.claim(request);
    }

    @Override
    public boolean complete(long actorId, String endpoint, String idempotencyKey, String ownerToken,
                            int responseStatus, String responseBody, Instant completedAt) {
        if (expireOwnerOnNextComplete.compareAndSet(true, false)) {
            try (Connection connection = dataSource.getConnection();
                 var statement = connection.prepareStatement(
                         "update idempotency_record set owner_token = ?, lease_expires_at = ? "
                                 + "where actor_id = ? and endpoint = ? and idempotency_key = ? "
                                 + "and state = 'processing'")) {
                statement.setString(1, "takeover-owner-token");
                statement.setObject(2, LocalDateTime.ofInstant(
                        completedAt.minusSeconds(3600), ZoneOffset.UTC));
                statement.setLong(3, actorId);
                statement.setString(4, endpoint);
                statement.setString(5, idempotencyKey);
                int updated = statement.executeUpdate();
                if (updated != 1) {
                    throw new IllegalStateException("Fault injection failed to expire owner token");
                }
            } catch (Exception exception) {
                throw new IllegalStateException("Fault injection failed", exception);
            }
        }
        return delegate.complete(
                actorId, endpoint, idempotencyKey, ownerToken, responseStatus, responseBody, completedAt);
    }

    @Override
    public boolean deleteProcessing(long actorId, String endpoint, String idempotencyKey, String ownerToken) {
        return delegate.deleteProcessing(actorId, endpoint, idempotencyKey, ownerToken);
    }

    @Override
    public Optional<IdempotencyRecord> findByScope(long actorId, String endpoint, String idempotencyKey) {
        return delegate.findByScope(actorId, endpoint, idempotencyKey);
    }
}
