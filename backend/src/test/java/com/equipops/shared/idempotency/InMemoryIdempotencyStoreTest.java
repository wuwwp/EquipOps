package com.equipops.shared.idempotency;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.equipops.testsupport.InMemoryIdempotencyStore;

class InMemoryIdempotencyStoreTest {

    private static final String ENDPOINT = "POST /api/work-orders";
    private static final String REQUEST_HASH = "a".repeat(64);
    private static final Instant NOW = Instant.parse("2026-12-17T01:00:00Z");

    @Test
    void keysDifferingOnlyByCaseAreIndependentScopes() {
        InMemoryIdempotencyStore store = new InMemoryIdempotencyStore();

        IdempotencyClaimResult upper = store.claim(claim("Report-0101", "OwnerUpperToken123456", REQUEST_HASH));
        IdempotencyClaimResult lower = store.claim(claim("report-0101", "OwnerLowerToken123456", REQUEST_HASH));

        assertThat(upper.status()).isEqualTo(IdempotencyClaimResult.Status.OWNED);
        assertThat(lower.status()).isEqualTo(IdempotencyClaimResult.Status.OWNED);
        assertThat(lower.record().id()).isNotEqualTo(upper.record().id());
        assertThat(store.allRecords()).hasSize(2);

        assertThat(store.complete(1L, ENDPOINT, "Report-0101", "OwnerUpperToken123456", 201, "{}", NOW))
                .isTrue();
        assertThat(store.findByScope(1L, ENDPOINT, "Report-0101").orElseThrow().state())
                .isEqualTo("completed");
        assertThat(store.findByScope(1L, ENDPOINT, "report-0101").orElseThrow().state())
                .isEqualTo("processing");
    }

    @Test
    void ownerTokenComparisonsAreCaseSensitive() {
        InMemoryIdempotencyStore store = new InMemoryIdempotencyStore();
        String owner = "OwnerTokenAbCdEf12345";
        IdempotencyClaimResult claimed = store.claim(claim("owner-case-key", owner, REQUEST_HASH));
        assertThat(claimed.status()).isEqualTo(IdempotencyClaimResult.Status.OWNED);

        String differentCaseOwner = owner.toLowerCase();
        assertThat(store.complete(1L, ENDPOINT, "owner-case-key", differentCaseOwner, 200, "{}", NOW))
                .isFalse();
        assertThat(store.deleteProcessing(1L, ENDPOINT, "owner-case-key", differentCaseOwner))
                .isFalse();
        IdempotencyRecord processing = store.findByScope(1L, ENDPOINT, "owner-case-key").orElseThrow();
        assertThat(processing.state()).isEqualTo("processing");
        assertThat(processing.ownerToken()).isEqualTo(owner);

        assertThat(store.complete(1L, ENDPOINT, "owner-case-key", owner, 200, "{}", NOW)).isTrue();
        assertThat(store.findByScope(1L, ENDPOINT, "owner-case-key").orElseThrow().state())
                .isEqualTo("completed");
    }

    private static IdempotencyClaimRequest claim(String key, String ownerToken, String requestHash) {
        return new IdempotencyClaimRequest(
                1L,
                ENDPOINT,
                key,
                requestHash,
                ownerToken,
                NOW,
                NOW.plus(IdempotencyConstants.LEASE_DURATION),
                NOW.plus(IdempotencyConstants.RETENTION_DURATION));
    }
}
