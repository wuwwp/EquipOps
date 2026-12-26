package com.equipops.shared.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;

import com.equipops.identity.UserAccount;
import com.equipops.shared.security.SessionRepository.SessionCreation;

class SessionCleanupJobTest {

    private static final Instant NOW = Instant.parse("2026-12-26T00:00:00.500Z");
    private static final UserAccount USER = new UserAccount(
            1L, "operator1", "hash", "演示操作工", Role.OPERATOR, "workshop_1", true, 0, null);

    @Test
    void deletesStaleSessionsInBatchesUntilShortBatchAndIsIdempotent() {
        InMemorySessionRepository repository = new InMemorySessionRepository();
        SessionSecuritySettings settings = settings(2, 7);
        SessionCleanupJob job = new SessionCleanupJob(repository, settings,
                Clock.fixed(NOW, ZoneOffset.UTC));

        for (int index = 0; index < 3; index++) {
            repository.create(new SessionCreation(
                    "expired-" + index, 1L, NOW.minusSeconds(20 * 86400L),
                    NOW.minusSeconds(10 * 86400L), NOW.minusSeconds(10 * 86400L)));
        }
        repository.create(new SessionCreation(
                "revoked-old", 2L, NOW.minusSeconds(12 * 86400L),
                NOW.plusSeconds(3600), NOW.plusSeconds(7200)));
        repository.revokeByHash("revoked-old", "logout", NOW.minusSeconds(9 * 86400L));
        repository.create(new SessionCreation(
                "expired-within-retention", 1L, NOW.minusSeconds(2 * 86400L),
                NOW.minusSeconds(86400L), NOW.minusSeconds(86400L)));
        repository.create(new SessionCreation(
                "active", 1L, NOW.minusSeconds(60), NOW.plusSeconds(1800), NOW.plusSeconds(43200)));
        repository.saveSnapshot("expired-within-retention", USER);
        repository.saveSnapshot("active", USER);

        // 2 + 2 = 4 stale rows, so the third probe batch returns 0 and stops.
        assertThat(job.cleanupAll(NOW)).isEqualTo(4);
        assertThat(repository.count()).isEqualTo(2);
        assertThat(repository.findByHash("expired-within-retention")).isPresent();
        assertThat(repository.findByHash("active")).isPresent();
        assertThat(job.cleanupAll(NOW)).isZero();
    }

    @Test
    void capsSingleRunAtHundredBatches() {
        SessionRepository repository = mock(SessionRepository.class);
        when(repository.deleteStale(any(), anyInt())).thenReturn(1);
        SessionCleanupJob job = new SessionCleanupJob(repository, settings(1, 7),
                Clock.fixed(NOW, ZoneOffset.UTC));

        assertThat(job.cleanupAll(NOW)).isEqualTo(100);
        verify(repository, org.mockito.Mockito.times(100)).deleteStale(any(), anyInt());
    }

    @Test
    void scheduledRunSwallowsFailures() {
        SessionRepository repository = mock(SessionRepository.class);
        when(repository.deleteStale(any(), anyInt())).thenThrow(new IllegalStateException("db down"));
        SessionCleanupJob job = new SessionCleanupJob(repository, settings(2, 7),
                Clock.fixed(NOW, ZoneOffset.UTC));

        job.scheduledCleanup();
        verify(repository).deleteStale(any(), anyInt());
    }

    @Test
    void expiresOnlySessionsOlderThanRetentionRelativeToNow() {
        SessionRepository repository = mock(SessionRepository.class);
        SessionCleanupJob job = new SessionCleanupJob(repository, settings(2, 7),
                Clock.fixed(NOW, ZoneOffset.UTC));

        job.cleanupBatch();

        verify(repository).deleteStale(NOW.minusSeconds(7 * 86400L), 2);
    }

    @Test
    void runningBatchDirectlyNeverTouchesFreshRows() {
        InMemorySessionRepository repository = new InMemorySessionRepository();
        repository.create(new SessionCreation(
                "fresh", 1L, NOW.minusSeconds(60), NOW.plusSeconds(60), NOW.plusSeconds(600)));
        repository.saveSnapshot("fresh", USER);
        SessionCleanupJob job = new SessionCleanupJob(repository, settings(10, 7),
                Clock.fixed(NOW, ZoneOffset.UTC));

        assertThat(job.cleanupBatch(NOW)).isZero();
        assertThat(repository.count()).isEqualTo(1);
        assertThat(repository.findByHash("fresh")).isPresent();
    }

    private static SessionSecuritySettings settings(int batchSize, int retentionDays) {
        return new SessionSecuritySettings(
                "equipops_session", "XSRF-TOKEN", false,
                java.time.Duration.ofMinutes(30), java.time.Duration.ofHours(12),
                java.time.Duration.ofSeconds(60), java.time.Duration.ofDays(retentionDays),
                batchSize, java.time.Duration.ofHours(1), java.util.Set.of("http://localhost:5173"));
    }
}