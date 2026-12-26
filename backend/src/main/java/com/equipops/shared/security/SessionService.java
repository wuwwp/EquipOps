package com.equipops.shared.security;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.equipops.identity.UserAccount;
import com.equipops.shared.security.SessionIdGenerator.SessionUserPrincipal;
import com.equipops.shared.security.SessionRepository.SessionCreation;
import com.equipops.shared.security.SessionRepository.SessionRecord;

/**
 * Session lifecycle: login creation, request-time validation and conditional
 * sliding renewal, explicit revocation and after-commit WebSocket notifications.
 */
@Service
public class SessionService {

    private static final Logger log = LoggerFactory.getLogger(SessionService.class);

    private final SessionRepository repository;
    private final SessionSecuritySettings settings;
    private final Clock clock;
    private final ApplicationEventPublisher events;

    public SessionService(SessionRepository repository, SessionSecuritySettings settings,
                          Clock clock, ApplicationEventPublisher events) {
        this.repository = repository;
        this.settings = settings;
        this.clock = clock;
        this.events = events;
    }

    /** Creates a new session and revokes a parsable replaced session in the caller's transaction. */
    public String createForLogin(UserAccount user, String oldRawSessionId) {
        Instant now = now();
        String raw = SessionIdGenerator.generate();
        String hash = SessionIdGenerator.hash(raw);
        repository.create(new SessionCreation(
                hash, user.id(), now, now.plus(settings.idleTimeout()),
                now.plus(settings.absoluteTimeout())));
        repository.attachUserSnapshot(hash, user);
        if (SessionIdGenerator.isValidRawId(oldRawSessionId)) {
            String oldHash = SessionIdGenerator.hash(oldRawSessionId);
            if (repository.revokeByHash(oldHash, "replaced_by_login", now) > 0) {
                publishAfterCommit(List.of(oldHash));
            }
        }
        return raw;
    }

    /**
     * Resolves a cookie into the current database user principal. Invalid,
     * expired, revoked or disabled accounts resolve to empty without side
     * effects; only valid non-passive requests attempt conditional renewal.
     */
    public Optional<SessionUserPrincipal> authenticate(String rawSessionId, boolean passive) {
        if (!SessionIdGenerator.isValidRawId(rawSessionId)) {
            return Optional.empty();
        }
        String hash = SessionIdGenerator.hash(rawSessionId);
        Instant now = now();
        Optional<SessionRecord> found = repository.findByHash(hash);
        if (found.isEmpty()) {
            return Optional.empty();
        }
        SessionRecord record = found.get();
        if (!record.isActiveAt(now) || record.user() == null || !record.user().enabled()) {
            return Optional.empty();
        }
        if (!passive) {
            Instant cutoff = now.minus(settings.touchThrottle());
            repository.touch(hash, now, now.plus(settings.idleTimeout()), cutoff);
        }
        UserAccount user = record.user();
        return Optional.of(SessionIdGenerator.principal(
                user.id(), user.username(), user.displayName(), user.role(), user.workshop(), hash));
    }

    public boolean isSessionActive(String sessionHash, Instant now) {
        return repository.findByHash(sessionHash)
                .filter(record -> record.isActiveAt(now))
                .filter(record -> record.user() != null && record.user().enabled())
                .isPresent();
    }

    public boolean hasTelemetryRead(String sessionHash, Instant now) {
        return repository.findByHash(sessionHash)
                .filter(record -> record.isActiveAt(now))
                .map(SessionRecord::user)
                .filter(UserAccount::enabled)
                .map(user -> RolePermissions.grants(user.role(), Permission.TELEMETRY_READ))
                .orElse(false);
    }

    /** WebSocket recheck result; DB errors are intentionally propagated. */
    public enum TelemetryAccess {
        ACTIVE,
        INVALID,
        NO_PERMISSION
    }

    public TelemetryAccess checkTelemetryAccess(String sessionHash, Instant now) {
        Optional<SessionRecord> found = repository.findByHash(sessionHash);
        if (found.isEmpty()) {
            return TelemetryAccess.INVALID;
        }
        SessionRecord record = found.get();
        if (!record.isActiveAt(now) || record.user() == null || !record.user().enabled()) {
            return TelemetryAccess.INVALID;
        }
        return RolePermissions.grants(record.user().role(), Permission.TELEMETRY_READ)
                ? TelemetryAccess.ACTIVE
                : TelemetryAccess.NO_PERMISSION;
    }

    @Transactional
    public void logout(String rawSessionId) {
        if (!SessionIdGenerator.isValidRawId(rawSessionId)) {
            return;
        }
        String hash = SessionIdGenerator.hash(rawSessionId);
        Instant now = now();
        if (repository.revokeByHash(hash, "logout", now) > 0) {
            publishAfterCommit(List.of(hash));
        }
    }

    @Transactional
    public List<String> revokeAllForUser(long userId, String reason) {
        Instant now = now();
        List<String> hashes = repository.revokeAllForUser(userId, reason, now);
        if (!hashes.isEmpty()) {
            publishAfterCommit(hashes);
        }
        return hashes;
    }

    /** Used by controlled account-maintenance transactions after updating `user`. */
    public void revokeAllForUserInCurrentTransaction(long userId, String reason) {
        Instant now = now();
        List<String> hashes = repository.revokeAllForUser(userId, reason, now);
        if (!hashes.isEmpty()) {
            publishAfterCommit(hashes);
        }
    }

    public SessionSecuritySettings settings() {
        return settings;
    }

    public Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MILLIS);
    }

    private void publishAfterCommit(List<String> hashes) {
        SessionRevokedEvent event = new SessionRevokedEvent(List.copyOf(hashes));
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    events.publishEvent(event);
                }
            });
        } else {
            events.publishEvent(event);
        }
        log.debug("Session revocation scheduled for {} session(s)", hashes.size());
    }

    /** Emitted after commit; WebSocket hub closes matching connections. */
    public record SessionRevokedEvent(List<String> sessionHashes) {
    }
}