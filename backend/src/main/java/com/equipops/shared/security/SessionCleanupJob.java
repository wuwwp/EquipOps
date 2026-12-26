package com.equipops.shared.security;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Deletes expired/revoked sessions after the retention window in bounded
 * batches. Scheduled runs swallow failures so cleanup pressure never affects
 * request handling; tests call the batch methods directly.
 */
@Component
public class SessionCleanupJob {

    private static final Logger log = LoggerFactory.getLogger(SessionCleanupJob.class);
    private static final int MAX_BATCHES_PER_RUN = 100;

    private final SessionRepository repository;
    private final SessionSecuritySettings settings;
    private final Clock clock;

    public SessionCleanupJob(SessionRepository repository, SessionSecuritySettings settings, Clock clock) {
        this.repository = repository;
        this.settings = settings;
        this.clock = clock;
    }

    @Scheduled(initialDelayString = "${equipops.auth.session.cleanup-interval:PT1H}",
            fixedDelayString = "${equipops.auth.session.cleanup-interval:PT1H}")
    public void scheduledCleanup() {
        try {
            cleanupAll();
        } catch (RuntimeException exception) {
            log.error("Session cleanup run failed", exception);
        }
    }

    public int cleanupBatch(Instant now) {
        Instant cutoff = now.minus(settings.cleanupRetention());
        return repository.deleteStale(cutoff, settings.cleanupBatchSize());
    }

    public int cleanupBatch() {
        return cleanupBatch(clock.instant().truncatedTo(ChronoUnit.MILLIS));
    }

    public int cleanupAll() {
        return cleanupAll(clock.instant().truncatedTo(ChronoUnit.MILLIS));
    }

    public int cleanupAll(Instant now) {
        int total = 0;
        for (int batch = 0; batch < MAX_BATCHES_PER_RUN; batch++) {
            int deleted = cleanupBatch(now);
            total += deleted;
            if (deleted < settings.cleanupBatchSize()) {
                break;
            }
        }
        return total;
    }
}