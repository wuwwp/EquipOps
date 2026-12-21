package com.equipops.testsupport;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import com.equipops.shared.idempotency.IdempotencyClaimRequest;
import com.equipops.shared.idempotency.IdempotencyClaimResult;
import com.equipops.shared.idempotency.IdempotencyRecord;
import com.equipops.shared.idempotency.IdempotencyStore;

/**
 * In-memory store mirroring the MySQL unique scope, lease takeover and
 * conditional complete/delete semantics for local executor tests.
 */
public class InMemoryIdempotencyStore implements IdempotencyStore {

    private final AtomicLong ids = new AtomicLong(1);
    private final Map<Scope, IdempotencyRecord> records = new HashMap<>();
    private int claimCalls;

    public synchronized void clear() {
        ids.set(1);
        records.clear();
        claimCalls = 0;
    }

    public synchronized int claimCalls() {
        return claimCalls;
    }

    public synchronized List<IdempotencyRecord> allRecords() {
        return List.copyOf(new ArrayList<>(records.values()));
    }

    @Override
    public synchronized IdempotencyClaimResult claim(IdempotencyClaimRequest request) {
        claimCalls++;
        Scope scope = new Scope(request.actorId(), request.endpoint(), request.idempotencyKey());
        IdempotencyRecord existing = records.get(scope);
        if (existing != null) {
            if (existing.isExpiredAt(request.now())) {
                records.remove(scope);
                existing = null;
            } else {
                if (!existing.requestHash().equals(request.requestHash())) {
                    return IdempotencyClaimResult.conflict();
                }
                if (existing.isCompleted()) {
                    return IdempotencyClaimResult.replay(existing);
                }
                if (!existing.isLeaseExpiredAt(request.now())) {
                    return IdempotencyClaimResult.inProgress();
                }
                IdempotencyRecord takenOver = new IdempotencyRecord(
                        existing.id(),
                        existing.actorId(),
                        existing.endpoint(),
                        existing.idempotencyKey(),
                        existing.requestHash(),
                        existing.state(),
                        request.ownerToken(),
                        request.leaseExpiresAt(),
                        existing.responseStatus(),
                        existing.responseBody(),
                        existing.resourceId(),
                        existing.createdAt(),
                        existing.completedAt(),
                        existing.expiresAt());
                records.put(scope, takenOver);
                return IdempotencyClaimResult.owned(takenOver);
            }
        }
        IdempotencyRecord created = new IdempotencyRecord(
                ids.getAndIncrement(),
                request.actorId(),
                request.endpoint(),
                request.idempotencyKey(),
                request.requestHash(),
                "processing",
                request.ownerToken(),
                request.leaseExpiresAt(),
                null,
                null,
                null,
                request.now(),
                null,
                request.expiresAt());
        records.put(scope, created);
        return IdempotencyClaimResult.owned(created);
    }

    @Override
    public synchronized boolean complete(long actorId,
                                         String endpoint,
                                         String idempotencyKey,
                                         String ownerToken,
                                         int responseStatus,
                                         String responseBody,
                                         Instant completedAt) {
        Scope scope = new Scope(actorId, endpoint, idempotencyKey);
        IdempotencyRecord existing = records.get(scope);
        if (existing == null || !existing.isProcessing() || !existing.ownerToken().equals(ownerToken)) {
            return false;
        }
        records.put(scope, new IdempotencyRecord(
                existing.id(),
                existing.actorId(),
                existing.endpoint(),
                existing.idempotencyKey(),
                existing.requestHash(),
                "completed",
                existing.ownerToken(),
                existing.leaseExpiresAt(),
                responseStatus,
                responseBody,
                existing.resourceId(),
                existing.createdAt(),
                completedAt,
                existing.expiresAt()));
        return true;
    }

    @Override
    public synchronized boolean deleteProcessing(long actorId, String endpoint,
                                                  String idempotencyKey, String ownerToken) {
        Scope scope = new Scope(actorId, endpoint, idempotencyKey);
        IdempotencyRecord existing = records.get(scope);
        if (existing == null || !existing.isProcessing() || !existing.ownerToken().equals(ownerToken)) {
            return false;
        }
        records.remove(scope);
        return true;
    }

    @Override
    public synchronized Optional<IdempotencyRecord> findByScope(long actorId, String endpoint,
                                                                String idempotencyKey) {
        return Optional.ofNullable(records.get(new Scope(actorId, endpoint, idempotencyKey)));
    }

    private record Scope(long actorId, String endpoint, String idempotencyKey) {
    }
}
