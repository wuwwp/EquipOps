package com.equipops.shared.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.equipops.identity.UserAccount;
import com.equipops.shared.security.SessionIdGenerator.SessionUserPrincipal;
import com.equipops.shared.security.SessionRepository.SessionCreation;
import com.equipops.shared.security.SessionRepository.SessionRecord;
import com.equipops.shared.security.SessionService.SessionRevokedEvent;
import com.equipops.shared.security.SessionService.TelemetryAccess;

class SessionServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-26T01:00:00Z");
    private static final long USER_ID = 7L;
    private static final String RAW = SessionIdGenerator.generate();
    private static final String HASH = SessionIdGenerator.hash(RAW);
    private static final UserAccount ACTIVE_USER = new UserAccount(
            USER_ID, "operator1", "hash", "演示操作工", Role.OPERATOR, "workshop_1", true, 0, null);

    private SessionRepository repository;
    private ApplicationEventPublisher events;
    private SessionSecuritySettings settings;
    private SessionService service;

    @BeforeEach
    void setUp() {
        repository = mock(SessionRepository.class);
        events = mock(ApplicationEventPublisher.class);
        settings = new SessionSecuritySettings(
                "equipops_session", "XSRF-TOKEN", false,
                Duration.ofMinutes(30), Duration.ofHours(12), Duration.ofSeconds(60),
                Duration.ofDays(7), 500, Duration.ofHours(1), Set.of("http://localhost:5173"));
        service = new SessionService(repository, settings, Clock.fixed(NOW, ZoneOffset.UTC), events);
    }

    @AfterEach
    void clearTransactionSynchronization() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void createForLoginPersistsOnlyHashAndRevokesReplacedSession() {
        String oldRaw = SessionIdGenerator.generate();
        String oldHash = SessionIdGenerator.hash(oldRaw);
        when(repository.revokeByHash(oldHash, "replaced_by_login", NOW)).thenReturn(1);

        String raw = service.createForLogin(ACTIVE_USER, oldRaw);

        assertThat(raw).matches("^[A-Za-z0-9_-]{43}$").isNotEqualTo(oldRaw);
        ArgumentCaptor<SessionCreation> creation = ArgumentCaptor.forClass(SessionCreation.class);
        verify(repository).create(creation.capture());
        SessionCreation saved = creation.getValue();
        assertThat(saved.sessionHash()).isEqualTo(SessionIdGenerator.hash(raw)).isNotEqualTo(raw);
        assertThat(saved.userId()).isEqualTo(USER_ID);
        assertThat(saved.createdAt()).isEqualTo(NOW);
        assertThat(saved.idleExpiresAt()).isEqualTo(NOW.plus(Duration.ofMinutes(30)));
        assertThat(saved.expiresAt()).isEqualTo(NOW.plus(Duration.ofHours(12)));
        verify(repository).attachUserSnapshot(saved.sessionHash(), ACTIVE_USER);
        verify(repository).revokeByHash(oldHash, "replaced_by_login", NOW);
        verify(events).publishEvent(new SessionRevokedEvent(List.of(oldHash)));
    }

    @Test
    void createForLoginIgnoresUnparsableOrMissingReplacedSession() {
        service.createForLogin(ACTIVE_USER, "invalid");
        service.createForLogin(ACTIVE_USER, null);

        verify(repository, never()).revokeByHash(anyString(), anyString(), any());
        verify(events, never()).publishEvent(any());
    }

    @Test
    void authenticateValidRequestRenewsIdleExpiryWithThrottleCutoff() {
        when(repository.findByHash(HASH)).thenReturn(Optional.of(activeRecord(ACTIVE_USER)));

        Optional<SessionUserPrincipal> principal = service.authenticate(RAW, false);

        assertThat(principal).isPresent();
        assertThat(principal.get().userId()).isEqualTo(USER_ID);
        assertThat(principal.get().username()).isEqualTo("operator1");
        assertThat(principal.get().displayName()).isEqualTo("演示操作工");
        assertThat(principal.get().role()).isEqualTo("operator");
        assertThat(principal.get().workshop()).isEqualTo("workshop_1");
        assertThat(principal.get().sessionHash()).isEqualTo(HASH);
        verify(repository).touch(HASH, NOW, NOW.plus(Duration.ofMinutes(30)),
                NOW.minus(Duration.ofSeconds(60)));
    }

    @Test
    void authenticatePassiveRequestNeverTouchesSession() {
        when(repository.findByHash(HASH)).thenReturn(Optional.of(activeRecord(ACTIVE_USER)));

        assertThat(service.authenticate(RAW, true)).isPresent();

        verify(repository, never()).touch(anyString(), any(), any(), any());
    }

    @Test
    void authenticateRejectsInvalidRevokedIdleAbsoluteExpiredAndDisabledSessionsWithoutTouch() {
        assertThat(service.authenticate("invalid", false)).isEmpty();
        verify(repository, never()).findByHash(anyString());

        when(repository.findByHash(HASH)).thenReturn(Optional.empty());
        assertThat(service.authenticate(RAW, false)).isEmpty();

        when(repository.findByHash(HASH)).thenReturn(Optional.of(new SessionRecord(
                HASH, USER_ID, NOW.minus(Duration.ofHours(1)), NOW.minus(Duration.ofMinutes(1)),
                NOW.plus(Duration.ofMinutes(10)), NOW.plus(Duration.ofHours(1)),
                NOW.minus(Duration.ofSeconds(1)), "logout", ACTIVE_USER)));
        assertThat(service.authenticate(RAW, false)).isEmpty();

        when(repository.findByHash(HASH)).thenReturn(Optional.of(new SessionRecord(
                HASH, USER_ID, NOW.minus(Duration.ofHours(1)), NOW.minus(Duration.ofMinutes(1)),
                NOW.minus(Duration.ofMillis(1)), NOW.plus(Duration.ofHours(1)),
                null, null, ACTIVE_USER)));
        assertThat(service.authenticate(RAW, false)).isEmpty();

        when(repository.findByHash(HASH)).thenReturn(Optional.of(new SessionRecord(
                HASH, USER_ID, NOW.minus(Duration.ofHours(13)), NOW.minus(Duration.ofMinutes(1)),
                NOW.plus(Duration.ofMinutes(10)), NOW.minus(Duration.ofMillis(1)),
                null, null, ACTIVE_USER)));
        assertThat(service.authenticate(RAW, false)).isEmpty();

        UserAccount disabled = new UserAccount(
                USER_ID, "operator1", "hash", "演示操作工", Role.OPERATOR, "workshop_1", false, 0, null);
        when(repository.findByHash(HASH)).thenReturn(Optional.of(activeRecord(disabled)));
        assertThat(service.authenticate(RAW, false)).isEmpty();

        when(repository.findByHash(HASH)).thenReturn(Optional.of(new SessionRecord(
                HASH, USER_ID, NOW.minus(Duration.ofHours(1)), NOW.minus(Duration.ofMinutes(1)),
                NOW.plus(Duration.ofMinutes(10)), NOW.plus(Duration.ofHours(1)),
                null, null, null)));
        assertThat(service.authenticate(RAW, false)).isEmpty();

        verify(repository, never()).touch(anyString(), any(), any(), any());
    }

    @Test
    void logoutPublishesRevocationOnlyAfterTransactionCommit() {
        TransactionSynchronizationManager.initSynchronization();
        when(repository.revokeByHash(HASH, "logout", NOW)).thenReturn(1);

        service.logout(RAW);

        verify(repository).revokeByHash(HASH, "logout", NOW);
        verify(events, never()).publishEvent(any());
        TransactionSynchronizationManager.getSynchronizations()
                .forEach(TransactionSynchronization::afterCommit);
        verify(events).publishEvent(new SessionRevokedEvent(List.of(HASH)));
    }

    @Test
    void logoutOfInvalidOrAlreadyRevokedSessionIsQuiet() {
        service.logout("invalid");
        when(repository.revokeByHash(HASH, "logout", NOW)).thenReturn(0);
        service.logout(RAW);

        verify(events, never()).publishEvent(any());
    }

    @Test
    void revokeAllForUserPublishesEveryAffectedHash() {
        List<String> hashes = List.of("a".repeat(64), "b".repeat(64));
        when(repository.revokeAllForUser(USER_ID, "password_reset", NOW)).thenReturn(hashes);

        assertThat(service.revokeAllForUser(USER_ID, "password_reset")).isEqualTo(hashes);
        verify(events).publishEvent(new SessionRevokedEvent(hashes));
    }

    @Test
    void revokeAllInsideCallerTransactionDefersEventUntilCommit() {
        TransactionSynchronizationManager.initSynchronization();
        List<String> hashes = List.of("c".repeat(64));
        when(repository.revokeAllForUser(USER_ID, "role_changed", NOW)).thenReturn(hashes);

        service.revokeAllForUserInCurrentTransaction(USER_ID, "role_changed");

        verify(events, never()).publishEvent(any());
        TransactionSynchronizationManager.getSynchronizations()
                .forEach(TransactionSynchronization::afterCommit);
        verify(events).publishEvent(new SessionRevokedEvent(hashes));
    }

    @Test
    void activeSessionAndTelemetryAccessReflectLiveUserState() {
        when(repository.findByHash(HASH)).thenReturn(Optional.of(activeRecord(ACTIVE_USER)));
        assertThat(service.isSessionActive(HASH, NOW)).isTrue();
        assertThat(service.hasTelemetryRead(HASH, NOW)).isTrue();
        assertThat(service.checkTelemetryAccess(HASH, NOW)).isEqualTo(TelemetryAccess.ACTIVE);

        UserAccount disabled = new UserAccount(
                USER_ID, "operator1", "hash", "演示操作工", Role.OPERATOR, "workshop_1", false, 0, null);
        when(repository.findByHash(HASH)).thenReturn(Optional.of(activeRecord(disabled)));
        assertThat(service.isSessionActive(HASH, NOW)).isFalse();
        assertThat(service.hasTelemetryRead(HASH, NOW)).isFalse();
        assertThat(service.checkTelemetryAccess(HASH, NOW)).isEqualTo(TelemetryAccess.INVALID);

        UserAccount noRole = new UserAccount(
                USER_ID, "operator1", "hash", "演示操作工", null, "workshop_1", true, 0, null);
        when(repository.findByHash(HASH)).thenReturn(Optional.of(activeRecord(noRole)));
        assertThat(service.hasTelemetryRead(HASH, NOW)).isFalse();
        assertThat(service.checkTelemetryAccess(HASH, NOW)).isEqualTo(TelemetryAccess.NO_PERMISSION);

        when(repository.findByHash(HASH)).thenReturn(Optional.empty());
        assertThat(service.checkTelemetryAccess(HASH, NOW)).isEqualTo(TelemetryAccess.INVALID);
    }

    private static SessionRecord activeRecord(UserAccount user) {
        return new SessionRecord(
                HASH, USER_ID, NOW.minus(Duration.ofMinutes(5)), NOW.minus(Duration.ofMinutes(2)),
                NOW.plus(Duration.ofMinutes(28)), NOW.plus(Duration.ofHours(11)),
                null, null, user);
    }
}