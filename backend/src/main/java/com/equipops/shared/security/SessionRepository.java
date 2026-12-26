package com.equipops.shared.security;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import com.equipops.identity.UserAccount;

/**
 * Durable storage boundary for browser sessions. The JDBC implementation joins
 * `user` on every lookup so role/workshop/enabled changes take effect on the
 * very next request; the in-memory implementation exists only for test contexts
 * that intentionally have no DataSource.
 */
public interface SessionRepository {

    void create(SessionCreation creation);

    /** Test-only hook: in-memory storage keeps a fallback user snapshot without a DB join. */
    default void attachUserSnapshot(String sessionHash, UserAccount user) {
    }

    Optional<SessionRecord> findByHash(String sessionHash);

    /**
     * Conditional sliding renewal. Returns the number of updated rows (1 or 0);
     * callers must not treat 0 as session invalidation.
     */
    int touch(String sessionHash, Instant now, Instant newIdleExpiresAt, Instant activityCutoff);

    int revokeByHash(String sessionHash, String reason, Instant now);

    /**
     * Revokes every not-yet-revoked session of the user and returns the hashes
     * that were affected so WebSocket connections can be closed after commit.
     */
    List<String> revokeAllForUser(long userId, String reason, Instant now);

    int deleteStale(Instant cutoff, int batchSize);

    boolean hasActiveSession(long userId, Instant now);

    record SessionCreation(String sessionHash, long userId, Instant createdAt,
                           Instant idleExpiresAt, Instant expiresAt) {
    }

    record SessionRecord(String sessionHash, long userId, Instant createdAt, Instant lastSeenAt,
                         Instant idleExpiresAt, Instant expiresAt, Instant revokedAt, String revokeReason,
                         UserAccount user) {

        public boolean isActiveAt(Instant now) {
            return revokedAt == null && expiresAt.isAfter(now) && idleExpiresAt.isAfter(now);
        }
    }
}