package com.equipops.shared.security;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.beans.factory.ObjectProvider;

import com.equipops.identity.UserAccount;
import com.equipops.identity.UserRepository;

/**
 * Test-only storage used when a Spring test context provides no DataSource.
 * Production wiring always selects {@link JdbcSessionRepository}.
 */
public class InMemorySessionRepository implements SessionRepository {

    private final Map<String, StoredSession> sessions = new ConcurrentHashMap<>();
    private final ObjectProvider<UserRepository> userRepositoryProvider;
    private final Map<String, UserAccount> snapshots = new ConcurrentHashMap<>();

    public InMemorySessionRepository(ObjectProvider<UserRepository> userRepositoryProvider) {
        this.userRepositoryProvider = userRepositoryProvider;
    }

    public InMemorySessionRepository() {
        this.userRepositoryProvider = null;
    }

    public void saveSnapshot(String sessionHash, UserAccount user) {
        if (user != null) {
            snapshots.put(sessionHash, user);
        }
    }

    @Override
    public void attachUserSnapshot(String sessionHash, UserAccount user) {
        saveSnapshot(sessionHash, user);
    }

    @Override
    public synchronized void create(SessionCreation creation) {
        sessions.put(creation.sessionHash(), new StoredSession(
                creation.sessionHash(), creation.userId(), creation.createdAt(), creation.createdAt(),
                creation.idleExpiresAt(), creation.expiresAt(), null, null));
    }

    @Override
    public synchronized Optional<SessionRecord> findByHash(String sessionHash) {
        StoredSession stored = sessions.get(sessionHash);
        if (stored == null) {
            return Optional.empty();
        }
        UserAccount user = currentUser(stored.userId());
        if (user == null) {
            user = snapshots.get(sessionHash);
        }
        if (user == null) {
            return Optional.empty();
        }
        return Optional.of(new SessionRecord(
                stored.sessionHash, stored.userId, stored.createdAt, stored.lastSeenAt,
                stored.idleExpiresAt, stored.expiresAt, stored.revokedAt, stored.revokeReason, user));
    }

    @Override
    public synchronized int touch(String sessionHash, Instant now, Instant newIdleExpiresAt, Instant activityCutoff) {
        StoredSession stored = sessions.get(sessionHash);
        if (stored == null || stored.revokedAt != null
                || !stored.expiresAt.isAfter(now) || !stored.idleExpiresAt.isAfter(now)
                || stored.lastSeenAt.isAfter(activityCutoff)) {
            return 0;
        }
        Instant cappedIdle = newIdleExpiresAt.isAfter(stored.expiresAt) ? stored.expiresAt : newIdleExpiresAt;
        sessions.put(sessionHash, new StoredSession(
                stored.sessionHash, stored.userId, stored.createdAt, now, cappedIdle,
                stored.expiresAt, null, null));
        return 1;
    }

    @Override
    public synchronized int revokeByHash(String sessionHash, String reason, Instant now) {
        StoredSession stored = sessions.get(sessionHash);
        if (stored == null || stored.revokedAt != null) {
            return 0;
        }
        sessions.put(sessionHash, new StoredSession(
                stored.sessionHash, stored.userId, stored.createdAt, stored.lastSeenAt,
                stored.idleExpiresAt, stored.expiresAt, now, reason));
        return 1;
    }

    @Override
    public synchronized List<String> revokeAllForUser(long userId, String reason, Instant now) {
        List<String> hashes = new ArrayList<>();
        for (StoredSession stored : sessions.values()) {
            if (stored.userId == userId && stored.revokedAt == null) {
                hashes.add(stored.sessionHash);
                sessions.put(stored.sessionHash, new StoredSession(
                        stored.sessionHash, stored.userId, stored.createdAt, stored.lastSeenAt,
                        stored.idleExpiresAt, stored.expiresAt, now, reason));
            }
        }
        return hashes;
    }

    @Override
    public synchronized int deleteStale(Instant cutoff, int batchSize) {
        List<StoredSession> stale = sessions.values().stream()
                .filter(stored -> stored.expiresAt.isBefore(cutoff)
                        || (stored.revokedAt != null && stored.revokedAt.isBefore(cutoff)))
                .limit(Math.max(0, batchSize))
                .toList();
        stale.forEach(stored -> {
            sessions.remove(stored.sessionHash);
            snapshots.remove(stored.sessionHash);
        });
        return stale.size();
    }

    @Override
    public synchronized boolean hasActiveSession(long userId, Instant now) {
        return sessions.values().stream().anyMatch(stored ->
                stored.userId == userId && stored.revokedAt == null
                        && stored.expiresAt.isAfter(now) && stored.idleExpiresAt.isAfter(now));
    }

    public synchronized void clear() {
        sessions.clear();
        snapshots.clear();
    }

    public synchronized int count() {
        return sessions.size();
    }

    private UserAccount currentUser(long userId) {
        if (userRepositoryProvider == null) {
            return null;
        }
        UserRepository repository = userRepositoryProvider.getIfAvailable();
        return repository == null ? null : repository.findById(userId).orElse(null);
    }

    private record StoredSession(String sessionHash, long userId, Instant createdAt, Instant lastSeenAt,
                                 Instant idleExpiresAt, Instant expiresAt, Instant revokedAt,
                                 String revokeReason) {
    }
}