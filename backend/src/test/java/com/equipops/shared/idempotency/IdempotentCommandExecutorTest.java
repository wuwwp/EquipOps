package com.equipops.shared.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.http.HttpStatus;

import com.equipops.shared.web.ApiException;
import com.equipops.testsupport.InMemoryIdempotencyStore;
import com.equipops.testsupport.MutableClock;
import com.equipops.testsupport.TestTransactionRunner;

import tools.jackson.databind.json.JsonMapper;

class IdempotentCommandExecutorTest {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");

    private MutableClock clock;
    private InMemoryIdempotencyStore store;
    private TestTransactionRunner transactions;
    private List<String> ownerTokens;
    private TestIdempotencyCommandHandler handler;
    private IdempotentCommandExecutor executor;
    private ExecutorService pool;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(T0, ZoneOffset.UTC);
        store = new InMemoryIdempotencyStore();
        transactions = new TestTransactionRunner();
        ownerTokens = new CopyOnWriteArrayList<>();
        handler = new TestIdempotencyCommandHandler(context -> {
            ownerTokens.add(context.ownerToken());
            transactions.recordEffect("command");
        });
        executor = new IdempotentCommandExecutor(
                store,
                transactions,
                JsonMapper.builder().build(),
                clock,
                new SequentialTokenSupplier());
        pool = Executors.newFixedThreadPool(4);
    }

    @AfterEach
    void tearDown() {
        pool.shutdownNow();
    }

    @Test
    void missingOrInvalidKeyReturns400IdempotencyKeyRequiredWithoutExecutingCommand() {
        for (String invalidKey : List.of("", "short", "bad key!", "a".repeat(65))) {
            ApiException error = assertThrowsApi(() -> execute(request(invalidKey, "{\"a\":1}")));
            assertThat(error.status()).isEqualTo(HttpStatus.BAD_REQUEST);
            assertThat(error.code()).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        }
        ApiException nullKey = assertThrowsApi(() -> execute(request(null, "{\"a\":1}")));
        assertThat(nullKey.code()).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");

        assertThat(handler.executions()).isZero();
        assertThat(transactions.totalCommitted()).isZero();
        assertThat(store.allRecords()).isEmpty();

        IdempotencyResult<Map<String, Object>> minimumKey = execute(request("a".repeat(8), "{\"a\":1}"));
        assertThat(minimumKey.status()).isEqualTo(200);
        assertThat(handler.executions()).isEqualTo(1);
    }

    @Test
    void requestHashMatchesGoldenVectorAndIsStoredOnTheRecord() {
        IdempotencyRequest request = new IdempotencyRequest(
                1L,
                "POST /api/work-orders",
                "key-vector",
                "POST",
                "/api/work-orders",
                "",
                "{\"title\":\"高温\",\"b\":2,\"a\":1}");

        IdempotencyResult<Map<String, Object>> result = execute(request);

        assertThat(result.status()).isEqualTo(200);
        IdempotencyRecord record = store.findByScope(1L, "POST /api/work-orders", "key-vector").orElseThrow();
        assertThat(record.requestHash()).isEqualTo("0ca98c01e3787ff37db4ed902aab6d6ce3ac3ddabeb5e98c45cf476ef105b0d1");
        assertThat(record.state()).isEqualTo("completed");
        assertThat(record.responseStatus()).isEqualTo(200);
        assertThat(record.ownerToken()).matches("[A-Za-z0-9_-]{22}");
    }

    @Test
    void sameKeySameHashReplaysFirstResponseWithHeaderAndExecutesOnce() {
        Map<String, Object> firstBody = Map.of("id", 7, "note", "中文结果");
        handler.enqueueSuccess(201, firstBody);

        IdempotencyResult<Map<String, Object>> first = execute(request("key-replay", "{\"b\":2,\"a\":1}"));
        assertThat(first.status()).isEqualTo(201);
        assertThat(first.body()).isEqualTo(firstBody);
        assertThat(first.replayed()).isFalse();
        assertThat(first.headers()).isEmpty();
        assertThat(handler.executions()).isEqualTo(1);
        assertThat(transactions.committedCount("command")).isEqualTo(1);

        IdempotencyResult<Map<String, Object>> replay = execute(request("key-replay", "{\"a\": 1, \"b\": 2}"));
        assertThat(replay.status()).isEqualTo(201);
        assertThat(replay.body()).isEqualTo(firstBody);
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.headers()).containsEntry("Idempotent-Replay", "true");
        assertThat(handler.executions()).isEqualTo(1);
        assertThat(transactions.committedCount("command")).isEqualTo(1);
    }

    @Test
    void sameKeyDifferentBodyReturns409ConflictWithoutExecutingAgain() {
        execute(request("key-conflict", "{\"a\":1}"));

        ApiException conflict = assertThrowsApi(() -> execute(request("key-conflict", "{\"a\":2}")));

        assertThat(conflict.status()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(conflict.code()).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
        assertThat(handler.executions()).isEqualTo(1);
        assertThat(transactions.committedCount("command")).isEqualTo(1);
    }

    @Test
    void scopeIsIsolatedByActorEndpointAndKey() {
        execute(request("key-scope", "{\"a\":1}"));

        IdempotencyRequest otherActor = new IdempotencyRequest(
                2L, "POST /api/test-commands/{id}", "key-scope", "POST",
                "/api/test-commands/1", "", "{\"a\":1}");
        execute(otherActor);

        IdempotencyRequest otherEndpoint = new IdempotencyRequest(
                1L, "POST /api/other-commands/{id}", "key-scope", "POST",
                "/api/test-commands/1", "", "{\"a\":1}");
        execute(otherEndpoint);

        assertThat(handler.executions()).isEqualTo(3);
        assertThat(store.allRecords()).hasSize(3);
    }

    @Test
    void concurrentRequestDuringLeaseReturns409InProgress() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        handler.enqueue(context -> {
            entered.countDown();
            await(release);
            return new CommandResult<>(201, Map.of("ok", true));
        });

        Future<IdempotencyResult<Map<String, Object>>> first =
                submit(() -> execute(request("key-in-progress", "{\"a\":1}")));
        assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

        ApiException inProgress = assertThrowsApi(() -> execute(request("key-in-progress", "{\"a\":1}")));
        assertThat(inProgress.status()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(inProgress.code()).isEqualTo("IDEMPOTENCY_IN_PROGRESS");
        assertThat(handler.executions()).isEqualTo(1);

        release.countDown();
        IdempotencyResult<Map<String, Object>> result = first.get(5, TimeUnit.SECONDS);
        assertThat(result.status()).isEqualTo(201);
        assertThat(result.replayed()).isFalse();
        assertThat(transactions.committedCount("command")).isEqualTo(1);
    }

    @Test
    void takeoverAfterLeaseExpiryFailsLateOldOwnerAndRollsBackItsEffect() throws Exception {
        CountDownLatch enteredA = new CountDownLatch(1);
        CountDownLatch releaseA = new CountDownLatch(1);
        handler.enqueue(context -> {
            enteredA.countDown();
            await(releaseA);
            return new CommandResult<>(201, Map.of("who", "A"));
        });
        handler.enqueueSuccess(201, Map.of("who", "B"));

        Future<IdempotencyResult<Map<String, Object>>> futureA =
                submit(() -> execute(request("key-fencing", "{\"a\":1}")));
        assertThat(enteredA.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(ownerTokens).hasSize(1);

        clock.advance(IdempotencyConstants.LEASE_DURATION.plusSeconds(1));
        IdempotencyResult<Map<String, Object>> b = execute(request("key-fencing", "{\"a\":1}"));
        assertThat(b.status()).isEqualTo(201);
        assertThat(b.body()).isEqualTo(Map.of("who", "B"));
        assertThat(b.replayed()).isFalse();
        assertThat(handler.executions()).isEqualTo(2);
        assertThat(transactions.committedCount("command")).isEqualTo(1);

        releaseA.countDown();
        Throwable thrown = catchThrowable(() -> futureA.get(5, TimeUnit.SECONDS));
        assertThat(thrown).isInstanceOf(ExecutionException.class);
        ApiException ownerLost = (ApiException) thrown.getCause();
        assertThat(ownerLost.status()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(ownerLost.code()).isEqualTo("IDEMPOTENCY_OWNER_LOST");
        assertThat(transactions.committedCount("command")).isEqualTo(1);

        IdempotencyResult<Map<String, Object>> replay = execute(request("key-fencing", "{\"a\":1}"));
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.body()).isEqualTo(Map.of("who", "B"));
        assertThat(handler.executions()).isEqualTo(2);
    }

    @Test
    void failureStatusRollsBackAndCleansUpOwnRecordAndAllowsRetry() {
        handler.enqueueFailure(409, Map.of("error", "business_conflict"));

        IdempotencyResult<Map<String, Object>> failed = execute(request("key-fail", "{\"a\":1}"));
        assertThat(failed.status()).isEqualTo(409);
        assertThat(failed.body()).isEqualTo(Map.of("error", "business_conflict"));
        assertThat(failed.replayed()).isFalse();
        assertThat(handler.executions()).isEqualTo(1);
        assertThat(transactions.committedCount("command")).isZero();
        assertThat(store.findByScope(1L, "POST /api/test-commands/{id}", "key-fail")).isEmpty();

        handler.enqueueSuccess(201, Map.of("ok", "retry"));
        IdempotencyResult<Map<String, Object>> retry = execute(request("key-fail", "{\"a\":2}"));
        assertThat(retry.status()).isEqualTo(201);
        assertThat(retry.body()).isEqualTo(Map.of("ok", "retry"));
        assertThat(retry.replayed()).isFalse();
        assertThat(handler.executions()).isEqualTo(2);
        assertThat(transactions.committedCount("command")).isEqualTo(1);
    }

    @Test
    void thrownExceptionRollsBackCleansUpAndRethrows() {
        handler.enqueueThrow(new IllegalStateException("boom"));

        assertThatThrownBy(() -> execute(request("key-throw", "{\"a\":1}")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("boom");
        assertThat(transactions.committedCount("command")).isZero();
        assertThat(handler.executions()).isEqualTo(1);
        assertThat(store.findByScope(1L, "POST /api/test-commands/{id}", "key-throw")).isEmpty();

        handler.enqueueSuccess(200, Map.of("ok", true));
        IdempotencyResult<Map<String, Object>> retry = execute(request("key-throw", "{\"a\":1}"));
        assertThat(retry.status()).isEqualTo(200);
        assertThat(handler.executions()).isEqualTo(2);
    }

    @Test
    void failureCleanupDoesNotDeleteTakeoverProcessingRecordAndReturnsOwnerLost() throws Exception {
        CountDownLatch enteredA = new CountDownLatch(1);
        CountDownLatch releaseA = new CountDownLatch(1);
        CountDownLatch enteredB = new CountDownLatch(1);
        CountDownLatch releaseB = new CountDownLatch(1);
        handler.enqueue(context -> {
            enteredA.countDown();
            await(releaseA);
            return new CommandResult<>(409, Map.of("error", "A failed"));
        });
        handler.enqueue(context -> {
            enteredB.countDown();
            await(releaseB);
            return new CommandResult<>(201, Map.of("who", "B"));
        });

        Future<IdempotencyResult<Map<String, Object>>> futureA =
                submit(() -> execute(request("key-cleanup-fencing", "{\"a\":1}")));
        assertThat(enteredA.await(5, TimeUnit.SECONDS)).isTrue();
        String ownerA = ownerTokens.getFirst();

        clock.advance(IdempotencyConstants.LEASE_DURATION.plusSeconds(1));
        Future<IdempotencyResult<Map<String, Object>>> futureB =
                submit(() -> execute(request("key-cleanup-fencing", "{\"a\":1}")));
        assertThat(enteredB.await(5, TimeUnit.SECONDS)).isTrue();
        String ownerB = ownerTokens.get(1);
        assertThat(ownerB).isNotEqualTo(ownerA);

        releaseA.countDown();
        Throwable thrown = catchThrowable(() -> futureA.get(5, TimeUnit.SECONDS));
        assertThat(thrown).isInstanceOf(ExecutionException.class);
        ApiException ownerLost = (ApiException) thrown.getCause();
        assertThat(ownerLost.status()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(ownerLost.code()).isEqualTo("IDEMPOTENCY_OWNER_LOST");

        IdempotencyRecord stillOwnedByB = store.findByScope(
                1L, "POST /api/test-commands/{id}", "key-cleanup-fencing").orElseThrow();
        assertThat(stillOwnedByB.state()).isEqualTo("processing");
        assertThat(stillOwnedByB.ownerToken()).isEqualTo(ownerB);
        assertThat(transactions.committedCount("command")).isZero();

        releaseB.countDown();
        IdempotencyResult<Map<String, Object>> resultB = futureB.get(5, TimeUnit.SECONDS);
        assertThat(resultB.status()).isEqualTo(201);
        assertThat(resultB.body()).isEqualTo(Map.of("who", "B"));
        assertThat(transactions.committedCount("command")).isEqualTo(1);
        assertThat(store.findByScope(1L, "POST /api/test-commands/{id}", "key-cleanup-fencing")
                .orElseThrow().state()).isEqualTo("completed");
    }

    @Test
    void retriesMysqlDeadlockAndLockWaitTimeoutUpToTwiceKeepingOwnerToken() {
        handler.enqueueThrow(new DeadlockLoserDataAccessException("deadlock",
                new SQLException("deadlock", "40001", 1213)));
        handler.enqueueThrow(new CannotAcquireLockException("lock wait timeout",
                new SQLException("lock wait timeout", "HY000", 1205)));
        handler.enqueueSuccess(201, Map.of("ok", "after-retry"));

        IdempotencyResult<Map<String, Object>> result = execute(request("key-lock-retry-ok", "{\"a\":1}"));

        assertThat(result.status()).isEqualTo(201);
        assertThat(result.body()).isEqualTo(Map.of("ok", "after-retry"));
        assertThat(result.replayed()).isFalse();
        assertThat(handler.executions()).isEqualTo(3);
        assertThat(ownerTokens).hasSize(3);
        assertThat(ownerTokens.stream().distinct().count()).isEqualTo(1);
        assertThat(transactions.committedCount("command")).isEqualTo(1);
        IdempotencyRecord completed = store.findByScope(
                1L, "POST /api/test-commands/{id}", "key-lock-retry-ok").orElseThrow();
        assertThat(completed.state()).isEqualTo("completed");
        assertThat(completed.responseStatus()).isEqualTo(201);
    }

    @Test
    void exhaustedMysqlLockRetriesCleanProcessingRecordAndReturn409() {
        handler.enqueueThrow(new DeadlockLoserDataAccessException("deadlock",
                new SQLException("deadlock", "40001", 1213)));
        handler.enqueueThrow(new CannotAcquireLockException("lock wait timeout",
                new SQLException("lock wait timeout", "HY000", 1205)));
        handler.enqueueThrow(new DeadlockLoserDataAccessException("deadlock",
                new SQLException("deadlock", "40001", 1213)));
        handler.enqueueSuccess(200, Map.of("ok", "later"));

        ApiException error = assertThrowsApi(() -> execute(request("key-lock-retry-exhausted", "{\"a\":1}")));

        assertThat(error.status()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(error.code()).isEqualTo("IDEMPOTENCY_IN_PROGRESS");
        assertThat(handler.executions()).isEqualTo(3);
        assertThat(transactions.committedCount("command")).isZero();
        assertThat(store.findByScope(1L, "POST /api/test-commands/{id}", "key-lock-retry-exhausted"))
                .isEmpty();

        IdempotencyResult<Map<String, Object>> retried = execute(
                request("key-lock-retry-exhausted", "{\"a\":1}"));
        assertThat(retried.status()).isEqualTo(200);
        assertThat(retried.body()).isEqualTo(Map.of("ok", "later"));
        assertThat(handler.executions()).isEqualTo(4);
        assertThat(store.findByScope(1L, "POST /api/test-commands/{id}", "key-lock-retry-exhausted")
                .orElseThrow().state()).isEqualTo("completed");
    }

    @Test
    void doesNotRetryNonLockSqlFailures() {
        handler.enqueueThrow(new DataIntegrityViolationException("duplicate",
                new SQLException("duplicate key", "23000", 1062)));
        handler.enqueueSuccess(200, Map.of("never", true));

        assertThatThrownBy(() -> execute(request("key-non-lock-sql", "{\"a\":1}")))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(handler.executions()).isEqualTo(1);
        assertThat(store.findByScope(1L, "POST /api/test-commands/{id}", "key-non-lock-sql"))
                .isEmpty();
    }

    @Test
    void only2xxResponsesAreCachedAnd24HourExpiryTreatsKeyAsNewRequest() {
        handler.enqueueSuccess(201, Map.of("round", 1));
        IdempotencyResult<Map<String, Object>> first = execute(request("key-expiry", "{\"a\":1}"));
        assertThat(first.status()).isEqualTo(201);
        assertThat(first.replayed()).isFalse();
        IdempotencyResult<Map<String, Object>> replay = execute(request("key-expiry", "{\"a\":1}"));
        assertThat(replay.replayed()).isTrue();
        assertThat(handler.executions()).isEqualTo(1);

        clock.advance(IdempotencyConstants.RETENTION_DURATION.plusSeconds(1));
        handler.enqueueSuccess(200, Map.of("round", 2));
        IdempotencyResult<Map<String, Object>> renewed = execute(request("key-expiry", "{\"a\":2}"));
        assertThat(renewed.status()).isEqualTo(200);
        assertThat(renewed.body()).isEqualTo(Map.of("round", 2));
        assertThat(renewed.replayed()).isFalse();
        assertThat(handler.executions()).isEqualTo(2);
        assertThat(transactions.committedCount("command")).isEqualTo(2);
        IdempotencyRecord expiredRecord = store.findByScope(
                1L, "POST /api/test-commands/{id}", "key-expiry").orElseThrow();
        assertThat(expiredRecord.expiresAt()).isEqualTo(clock.instant().plus(IdempotencyConstants.RETENTION_DURATION));

        handler.enqueueSuccess(302, Map.of("redirect", true));
        IdempotencyResult<Map<String, Object>> redirect = execute(request("key-3xx-response", "{}"));
        assertThat(redirect.status()).isEqualTo(302);
        assertThat(store.findByScope(1L, "POST /api/test-commands/{id}", "key-3xx-response")).isEmpty();
        assertThat(handler.executions()).isEqualTo(3);
    }

    @Test
    void ownerTokenIsRandom128Bits() {
        String first = IdempotentCommandExecutor.newOwnerToken();
        String second = IdempotentCommandExecutor.newOwnerToken();

        assertThat(first).matches("[A-Za-z0-9_-]{22}");
        assertThat(second).matches("[A-Za-z0-9_-]{22}");
        assertThat(first).isNotEqualTo(second);
        assertThat(Base64.getUrlDecoder().decode(first)).hasSize(16);
    }

    @Test
    void rejectionFromCanonicalizationMapsToValidationError() {
        ApiException error = assertThrowsApi(() -> execute(request("key-bad-json", "{\"a\":\",}")));

        assertThat(error.status()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(error.code()).isEqualTo("VALIDATION_ERROR");

        ApiException badQuery = assertThrowsApi(() -> execute(
                new IdempotencyRequest(1L, "POST /api/test", "key-bad-query", "POST",
                        "/api/test", "a=%ZZ", "{}")));
        assertThat(badQuery.code()).isEqualTo("VALIDATION_ERROR");
        assertThat(handler.executions()).isZero();
    }

    @Test
    void claimRetriesMysqlLockFailuresAndSucceedsOnThirdAttempt() {
        FaultInjectingIdempotencyStore faultStore = useFaultInjectingStore();
        faultStore.claimFailures.add(deadlock());
        faultStore.claimFailures.add(lockWaitTimeout());

        IdempotencyResult<Map<String, Object>> result = execute(request("claim-retry-ok", "{\"a\":1}"));

        assertThat(result.status()).isEqualTo(200);
        assertThat(result.body()).isEqualTo(Map.of("ok", true, "endpoint", "POST /api/test-commands/{id}"));
        assertThat(result.replayed()).isFalse();
        assertThat(faultStore.claimCalls).isEqualTo(3);
        assertThat(handler.executions()).isEqualTo(1);
        assertThat(store.findByScope(1L, "POST /api/test-commands/{id}", "claim-retry-ok")
                .orElseThrow().state()).isEqualTo("completed");
    }

    @Test
    void claimRetriesExhaustedReturns409IdempotencyInProgressWithoutExecutingCommand() {
        FaultInjectingIdempotencyStore faultStore = useFaultInjectingStore();
        faultStore.claimFailures.add(deadlock());
        faultStore.claimFailures.add(deadlock());
        faultStore.claimFailures.add(lockWaitTimeout());

        ApiException error = assertThrowsApi(() -> execute(request("claim-retry-fail", "{\"a\":1}")));

        assertThat(error.status()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(error.code()).isEqualTo("IDEMPOTENCY_IN_PROGRESS");
        assertThat(faultStore.claimCalls).isEqualTo(3);
        assertThat(handler.executions()).isZero();
        assertThat(store.allRecords()).isEmpty();
    }

    @Test
    void cleanupRetriesMysqlLockFailuresOnNonSuccessAndDeletesOnThirdAttempt() {
        FaultInjectingIdempotencyStore faultStore = useFaultInjectingStore();
        faultStore.cleanupFailures.add(deadlock());
        faultStore.cleanupFailures.add(lockWaitTimeout());
        handler.enqueueFailure(409, Map.of("error", "business_conflict"));

        IdempotencyResult<Map<String, Object>> result = execute(request("cleanup-retry-ok", "{\"a\":1}"));

        assertThat(result.status()).isEqualTo(409);
        assertThat(result.body()).isEqualTo(Map.of("error", "business_conflict"));
        assertThat(faultStore.cleanupCalls).isEqualTo(3);
        assertThat(handler.executions()).isEqualTo(1);
        assertThat(store.findByScope(1L, "POST /api/test-commands/{id}", "cleanup-retry-ok")).isEmpty();
    }

    @Test
    void cleanupRetriesExhaustedKeepsOriginalBusinessExceptionAndLeavesProcessingRecord() {
        FaultInjectingIdempotencyStore faultStore = useFaultInjectingStore();
        faultStore.cleanupFailures.add(deadlock());
        faultStore.cleanupFailures.add(deadlock());
        faultStore.cleanupFailures.add(lockWaitTimeout());
        handler.enqueueThrow(new IllegalStateException("boom"));

        assertThatThrownBy(() -> execute(request("cleanup-retry-fail", "{\"a\":1}")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("boom");

        assertThat(faultStore.cleanupCalls).isEqualTo(3);
        assertThat(handler.executions()).isEqualTo(1);
        IdempotencyRecord record = store.findByScope(
                1L, "POST /api/test-commands/{id}", "cleanup-retry-fail").orElseThrow();
        assertThat(record.state()).isEqualTo("processing");
        assertThat(record.ownerToken()).matches("[A-Za-z0-9_-]{22}");
        assertThat(transactions.committedCount("command")).isZero();
    }

    @Test
    void cleanupOwnerLostReturnsOwnerLostEvenAfterBusinessException() {
        FaultInjectingIdempotencyStore faultStore = useFaultInjectingStore();
        faultStore.cleanupReturnsFalse = true;
        handler.enqueueThrow(new IllegalStateException("business failure"));

        ApiException error = assertThrowsApi(
                () -> execute(request("cleanup-owner-lost-exception", "{\"a\":1}")));
        assertThat(error.status()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(error.code()).isEqualTo("IDEMPOTENCY_OWNER_LOST");

        assertThat(faultStore.cleanupCalls).isEqualTo(1);
        assertThat(store.findByScope(1L, "POST /api/test-commands/{id}", "cleanup-owner-lost-exception")
                .orElseThrow().state()).isEqualTo("processing");
    }

    @Test
    void cleanupRetriesExhaustedOnNonSuccessReturnsOriginalFailureResultAndLeavesProcessingRecord() {
        FaultInjectingIdempotencyStore faultStore = useFaultInjectingStore();
        faultStore.cleanupFailures.add(deadlock());
        faultStore.cleanupFailures.add(lockWaitTimeout());
        faultStore.cleanupFailures.add(deadlock());
        handler.enqueueFailure(409, Map.of("error", "business_conflict"));

        IdempotencyResult<Map<String, Object>> result = execute(request("cleanup-nonsuccess-fail", "{\"a\":1}"));

        assertThat(result.status()).isEqualTo(409);
        assertThat(result.body()).isEqualTo(Map.of("error", "business_conflict"));
        assertThat(faultStore.cleanupCalls).isEqualTo(3);
        assertThat(store.findByScope(1L, "POST /api/test-commands/{id}", "cleanup-nonsuccess-fail")
                .orElseThrow().state()).isEqualTo("processing");
    }

    private FaultInjectingIdempotencyStore useFaultInjectingStore() {
        FaultInjectingIdempotencyStore faultStore = new FaultInjectingIdempotencyStore();
        store = faultStore;
        executor = new IdempotentCommandExecutor(
                store,
                transactions,
                JsonMapper.builder().build(),
                clock,
                new SequentialTokenSupplier());
        return faultStore;
    }

    private static DeadlockLoserDataAccessException deadlock() {
        return new DeadlockLoserDataAccessException("deadlock",
                new SQLException("deadlock", "40001", 1213));
    }

    private static CannotAcquireLockException lockWaitTimeout() {
        return new CannotAcquireLockException("lock wait timeout",
                new SQLException("lock wait timeout", "HY000", 1205));
    }

    private static final class FaultInjectingIdempotencyStore extends InMemoryIdempotencyStore {

        private final Deque<RuntimeException> claimFailures = new ArrayDeque<>();
        private final Deque<RuntimeException> cleanupFailures = new ArrayDeque<>();
        private int claimCalls;
        private int cleanupCalls;
        private boolean cleanupReturnsFalse;

        @Override
        public synchronized IdempotencyClaimResult claim(IdempotencyClaimRequest request) {
            claimCalls++;
            RuntimeException failure = claimFailures.poll();
            if (failure != null) {
                throw failure;
            }
            return super.claim(request);
        }

        @Override
        public synchronized boolean deleteProcessing(long actorId, String endpoint,
                                                      String idempotencyKey, String ownerToken) {
            cleanupCalls++;
            RuntimeException failure = cleanupFailures.poll();
            if (failure != null) {
                throw failure;
            }
            if (cleanupReturnsFalse) {
                return false;
            }
            return super.deleteProcessing(actorId, endpoint, idempotencyKey, ownerToken);
        }
    }

    @SuppressWarnings("unchecked")
    private IdempotencyResult<Map<String, Object>> execute(IdempotencyRequest request) {
        Class<Map<String, Object>> responseType = (Class<Map<String, Object>>) (Class<?>) Map.class;
        return executor.execute(request, responseType, handler);
    }

    private IdempotencyRequest request(String key, String body) {
        return new IdempotencyRequest(
                1L, "POST /api/test-commands/{id}", key, "POST", "/api/test-commands/1", "", body);
    }

    private <T> Future<T> submit(Supplier<T> supplier) {
        return pool.submit(supplier::get);
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting for test latch");
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while waiting for test latch", exception);
        }
    }

    private static ApiException assertThrowsApi(Runnable action) {
        Throwable thrown = catchThrowable(action::run);
        assertThat(thrown).isInstanceOf(ApiException.class);
        return (ApiException) thrown;
    }

    private static final class SequentialTokenSupplier implements Supplier<String> {

        private int sequence;

        @Override
        public String get() {
            sequence++;
            byte[] bytes = new byte[16];
            bytes[0] = (byte) sequence;
            bytes[15] = (byte) (sequence * 7);
            return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        }
    }
}
