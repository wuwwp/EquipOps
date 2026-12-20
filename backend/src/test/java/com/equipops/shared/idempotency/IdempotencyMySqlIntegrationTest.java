package com.equipops.shared.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import javax.sql.DataSource;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import com.equipops.bootstrap.DatabaseSeeder;
import com.equipops.shared.web.ApiException;
import com.equipops.testsupport.MutableClock;

import tools.jackson.databind.json.JsonMapper;

/**
 * Real MySQL 8.4 verification of JdbcIdempotencyStore + Spring transaction
 * fencing. Skipped when Docker is not available.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "JWT_SECRET=mysql-idempotency-jwt-secret-at-least-32-bytes"
        })
class IdempotencyMySqlIntegrationTest {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");
    private static final String ENDPOINT = "POST /api/test-commands/{id}";

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("equipops")
            .withUsername("equipops")
            .withPassword("equipops_test");

    @DynamicPropertySource
    static void mysqlProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
    }

    @Autowired
    private DataSource dataSource;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private JsonMapper jsonMapper;

    private MutableClock clock;
    private JdbcIdempotencyStore store;
    private TestIdempotencyCommandHandler handler;
    private IdempotentCommandExecutor executor;
    private ExecutorService pool;
    private long actorId;

    @BeforeEach
    void setUp() throws Exception {
        DatabaseSeeder.seed(dataSource, "DemoPass123");
        jdbcTemplate.execute("create table if not exists idempotency_test_effect ("
                + "effect_key varchar(64) not null primary key, count int not null)");
        jdbcTemplate.update("delete from idempotency_test_effect");
        jdbcTemplate.update("delete from idempotency_record");
        actorId = jdbcTemplate.queryForObject(
                "select id from `user` where username = 'operator1'", Long.class);
        clock = new MutableClock(T0, ZoneOffset.UTC);
        store = new JdbcIdempotencyStore(jdbcTemplate);
        handler = new TestIdempotencyCommandHandler(context -> jdbcTemplate.update(
                "insert into idempotency_test_effect (effect_key, count) values (?, 1)",
                context.ownerToken()));
        executor = new IdempotentCommandExecutor(
                store,
                new SpringIdempotencyTransactionRunner(transactionManager),
                jsonMapper,
                clock);
        pool = Executors.newFixedThreadPool(4);
    }

    @AfterEach
    void tearDown() {
        pool.shutdownNow();
    }

    @Test
    void replayConflictAnd24HourExpiryPersistInMysql() {
        IdempotencyRequest request = request("mysql-key-replay", "{\"title\":\"高温\",\"a\":1}");
        handler.enqueueSuccess(201, Map.of("id", 11, "note", "中文"));

        IdempotencyResult<Map<String, Object>> first = execute(request);
        assertThat(first.status()).isEqualTo(201);
        assertThat(first.replayed()).isFalse();
        assertThat(effectCount()).isEqualTo(1);
        IdempotencyRecord completed = store.findByScope(actorId, ENDPOINT, "mysql-key-replay").orElseThrow();
        assertThat(completed.state()).isEqualTo("completed");
        assertThat(completed.requestHash()).isEqualTo(request.requestHash());
        assertThat(completed.responseStatus()).isEqualTo(201);
        assertThat(completed.responseBody()).contains("中文");
        assertThat(completed.completedAt()).isNotNull();

        IdempotencyResult<Map<String, Object>> replay = execute(request(
                "mysql-key-replay", "{\"a\":1,\"title\":\"高温\"}"));
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.status()).isEqualTo(201);
        assertThat(replay.body()).isEqualTo(Map.of("id", 11, "note", "中文"));
        assertThat(replay.headers()).containsEntry("Idempotent-Replay", "true");
        assertThat(handler.executions()).isEqualTo(1);
        assertThat(effectCount()).isEqualTo(1);

        ApiException conflict = assertThrowsApi(() -> execute(request("mysql-key-replay", "{\"a\":2}")));
        assertThat(conflict.status()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(conflict.code()).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
        assertThat(handler.executions()).isEqualTo(1);

        clock.advance(IdempotencyConstants.RETENTION_DURATION.plusSeconds(1));
        handler.enqueueSuccess(200, Map.of("round", 2));
        IdempotencyResult<Map<String, Object>> renewed = execute(request("mysql-key-replay", "{\"a\":3}"));
        assertThat(renewed.replayed()).isFalse();
        assertThat(renewed.status()).isEqualTo(200);
        assertThat(renewed.body()).isEqualTo(Map.of("round", 2));
        assertThat(handler.executions()).isEqualTo(2);
        assertThat(effectCount()).isEqualTo(2);
        IdempotencyRecord expiredReplaced = store.findByScope(actorId, ENDPOINT, "mysql-key-replay").orElseThrow();
        assertThat(expiredReplaced.requestHash()).isEqualTo(request("mysql-key-replay", "{\"a\":3}").requestHash());
        assertThat(expiredReplaced.expiresAt()).isEqualTo(clock.instant().plus(IdempotencyConstants.RETENTION_DURATION));
    }

    @Test
    void failureRollsBackBusinessEffectCleansRecordAndAllowsRetryInMysql() {
        handler.enqueueFailure(409, Map.of("error", "bad"));
        IdempotencyResult<Map<String, Object>> failed = execute(request("mysql-key-fail", "{\"a\":1}"));
        assertThat(failed.status()).isEqualTo(409);
        assertThat(effectCount()).isZero();
        assertThat(store.findByScope(actorId, ENDPOINT, "mysql-key-fail")).isEmpty();

        handler.enqueueThrow(new IllegalStateException("boom"));
        assertThatThrownBy(() -> execute(request("mysql-key-fail", "{\"a\":1}")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("boom");
        assertThat(effectCount()).isZero();
        assertThat(store.findByScope(actorId, ENDPOINT, "mysql-key-fail")).isEmpty();

        handler.enqueueSuccess(201, Map.of("ok", true));
        IdempotencyResult<Map<String, Object>> retry = execute(request("mysql-key-fail", "{\"a\":2}"));
        assertThat(retry.status()).isEqualTo(201);
        assertThat(retry.replayed()).isFalse();
        assertThat(effectCount()).isEqualTo(1);
        assertThat(handler.executions()).isEqualTo(3);
    }

    @Test
    void leaseTakeoverFencesLateOldOwnerAndRollsBackItsMysqlEffect() throws Exception {
        CountDownLatch enteredA = new CountDownLatch(1);
        CountDownLatch releaseA = new CountDownLatch(1);
        handler.enqueue(context -> {
            enteredA.countDown();
            await(releaseA);
            return new CommandResult<>(201, Map.of("who", "A"));
        });
        handler.enqueueSuccess(201, Map.of("who", "B"));

        Future<IdempotencyResult<Map<String, Object>>> futureA =
                pool.submit(() -> executeSupplier(request("mysql-key-fencing", "{\"a\":1}")));
        assertThat(enteredA.await(5, TimeUnit.SECONDS)).isTrue();
        clock.advance(IdempotencyConstants.LEASE_DURATION.plusSeconds(1));

        IdempotencyResult<Map<String, Object>> b = execute(request("mysql-key-fencing", "{\"a\":1}"));
        assertThat(b.status()).isEqualTo(201);
        assertThat(b.body()).isEqualTo(Map.of("who", "B"));
        assertThat(b.replayed()).isFalse();
        assertThat(handler.executions()).isEqualTo(2);
        assertThat(effectCount()).isEqualTo(1);

        releaseA.countDown();
        Throwable thrown = catchThrowable(() -> futureA.get(5, TimeUnit.SECONDS));
        assertThat(thrown).isInstanceOf(ExecutionException.class);
        ApiException ownerLost = (ApiException) thrown.getCause();
        assertThat(ownerLost.status()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(ownerLost.code()).isEqualTo("IDEMPOTENCY_OWNER_LOST");
        assertThat(effectCount()).isEqualTo(1);
        IdempotencyRecord record = store.findByScope(actorId, ENDPOINT, "mysql-key-fencing").orElseThrow();
        assertThat(record.state()).isEqualTo("completed");
        assertThat(record.responseStatus()).isEqualTo(201);

        IdempotencyResult<Map<String, Object>> replay = execute(request("mysql-key-fencing", "{\"a\":1}"));
        assertThat(replay.replayed()).isTrue();
        assertThat(replay.body()).isEqualTo(Map.of("who", "B"));
        assertThat(handler.executions()).isEqualTo(2);
    }

    @Test
    void failureCleanupDoesNotDeleteTakeoverProcessingRecordInMysql() throws Exception {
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
                pool.submit(() -> executeSupplier(request("mysql-key-cleanup", "{\"a\":1}")));
        assertThat(enteredA.await(5, TimeUnit.SECONDS)).isTrue();
        clock.advance(IdempotencyConstants.LEASE_DURATION.plusSeconds(1));
        Future<IdempotencyResult<Map<String, Object>>> futureB =
                pool.submit(() -> executeSupplier(request("mysql-key-cleanup", "{\"a\":1}")));
        assertThat(enteredB.await(5, TimeUnit.SECONDS)).isTrue();

        IdempotencyRecord processingB = store.findByScope(actorId, ENDPOINT, "mysql-key-cleanup").orElseThrow();
        assertThat(processingB.state()).isEqualTo("processing");

        releaseA.countDown();
        Throwable thrown = catchThrowable(() -> futureA.get(5, TimeUnit.SECONDS));
        assertThat(thrown).isInstanceOf(ExecutionException.class);
        ApiException ownerLost = (ApiException) thrown.getCause();
        assertThat(ownerLost.status()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(ownerLost.code()).isEqualTo("IDEMPOTENCY_OWNER_LOST");
        assertThat(effectCount()).isZero();

        IdempotencyRecord stillProcessing = store.findByScope(actorId, ENDPOINT, "mysql-key-cleanup").orElseThrow();
        assertThat(stillProcessing.state()).isEqualTo("processing");
        assertThat(stillProcessing.ownerToken()).isEqualTo(processingB.ownerToken());

        releaseB.countDown();
        IdempotencyResult<Map<String, Object>> resultB = futureB.get(5, TimeUnit.SECONDS);
        assertThat(resultB.status()).isEqualTo(201);
        assertThat(resultB.body()).isEqualTo(Map.of("who", "B"));
        assertThat(effectCount()).isEqualTo(1);
        assertThat(store.findByScope(actorId, ENDPOINT, "mysql-key-cleanup")
                .orElseThrow().state()).isEqualTo("completed");
    }

    @Test
    void keysAndOwnerTokensAreCaseSensitiveInMysql() {
        handler.enqueueSuccess(201, Map.of("key", "Report-0101"));
        handler.enqueueSuccess(201, Map.of("key", "report-0101"));

        IdempotencyResult<Map<String, Object>> upper = execute(request("Report-0101", "{\"a\":1}"));
        IdempotencyResult<Map<String, Object>> lower = execute(request("report-0101", "{\"a\":1}"));

        assertThat(upper.status()).isEqualTo(201);
        assertThat(upper.body()).isEqualTo(Map.of("key", "Report-0101"));
        assertThat(lower.status()).isEqualTo(201);
        assertThat(lower.body()).isEqualTo(Map.of("key", "report-0101"));
        assertThat(handler.executions()).isEqualTo(2);
        assertThat(effectCount()).isEqualTo(2);
        assertThat(store.findByScope(actorId, ENDPOINT, "Report-0101")).isPresent();
        assertThat(store.findByScope(actorId, ENDPOINT, "report-0101")).isPresent();

        IdempotencyResult<Map<String, Object>> upperReplay = execute(request("Report-0101", "{\"a\":1}"));
        assertThat(upperReplay.replayed()).isTrue();
        assertThat(upperReplay.body()).isEqualTo(Map.of("key", "Report-0101"));

        String key = "owner-case-key-0001";
        String ownerToken = "OwnerTokenAbCdEf12345";
        Instant now = clock.instant();
        IdempotencyClaimResult claimed = store.claim(new IdempotencyClaimRequest(
                actorId, ENDPOINT, key, "b".repeat(64), ownerToken, now,
                now.plus(IdempotencyConstants.LEASE_DURATION),
                now.plus(IdempotencyConstants.RETENTION_DURATION)));
        assertThat(claimed.status()).isEqualTo(IdempotencyClaimResult.Status.OWNED);

        String differentCaseOwner = ownerToken.toLowerCase();
        assertThat(store.complete(actorId, ENDPOINT, key, differentCaseOwner, 200, "{}", now)).isFalse();
        assertThat(store.deleteProcessing(actorId, ENDPOINT, key, differentCaseOwner)).isFalse();
        IdempotencyRecord stillProcessing = store.findByScope(actorId, ENDPOINT, key).orElseThrow();
        assertThat(stillProcessing.state()).isEqualTo("processing");
        assertThat(stillProcessing.ownerToken()).isEqualTo(ownerToken);

        assertThat(store.complete(actorId, ENDPOINT, key, ownerToken, 200, "{}", now)).isTrue();
        assertThat(store.findByScope(actorId, ENDPOINT, key).orElseThrow().state()).isEqualTo("completed");

        java.util.List<String> collations = jdbcTemplate.queryForList(
                "select collation_name from information_schema.columns "
                        + "where table_schema = database() and table_name = 'idempotency_record' "
                        + "and column_name in ('endpoint', 'idempotency_key', 'owner_token')",
                String.class);
        assertThat(collations).containsOnly("ascii_bin");
    }

    @Test
    void mysqlDeadlockRetriesRollbackAndExhaustedRetriesCleanProcessingRecord() {
        handler.enqueueThrow(new DeadlockLoserDataAccessException("deadlock",
                new SQLException("deadlock", "40001", 1213)));
        handler.enqueueSuccess(201, Map.of("ok", "retried"));
        IdempotencyResult<Map<String, Object>> result = execute(request("mysql-retry-ok", "{\"a\":1}"));
        assertThat(result.status()).isEqualTo(201);
        assertThat(result.body()).isEqualTo(Map.of("ok", "retried"));
        assertThat(handler.executions()).isEqualTo(2);
        assertThat(effectCount()).isEqualTo(1);
        assertThat(store.findByScope(actorId, ENDPOINT, "mysql-retry-ok").orElseThrow().state())
                .isEqualTo("completed");

        handler.enqueueThrow(new CannotAcquireLockException("lock wait timeout",
                new SQLException("lock wait timeout", "HY000", 1205)));
        handler.enqueueThrow(new CannotAcquireLockException("lock wait timeout",
                new SQLException("lock wait timeout", "HY000", 1205)));
        handler.enqueueThrow(new CannotAcquireLockException("lock wait timeout",
                new SQLException("lock wait timeout", "HY000", 1205)));
        handler.enqueueSuccess(200, Map.of("never", true));

        ApiException exhausted = assertThrowsApi(
                () -> execute(request("mysql-retry-exhausted", "{\"a\":1}")));
        assertThat(exhausted.status()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(exhausted.code()).isEqualTo("IDEMPOTENCY_IN_PROGRESS");
        assertThat(handler.executions()).isEqualTo(5);
        assertThat(effectCount()).isEqualTo(1);
        assertThat(store.findByScope(actorId, ENDPOINT, "mysql-retry-exhausted")).isEmpty();
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from idempotency_record where state = 'processing'", Integer.class))
                .isZero();
    }

    private IdempotencyResult<Map<String, Object>> executeSupplier(IdempotencyRequest request) {
        return execute(request);
    }

    @SuppressWarnings("unchecked")
    private IdempotencyResult<Map<String, Object>> execute(IdempotencyRequest request) {
        Class<Map<String, Object>> responseType = (Class<Map<String, Object>>) (Class<?>) Map.class;
        return executor.execute(request, responseType, handler);
    }

    private IdempotencyRequest request(String key, String body) {
        return new IdempotencyRequest(
                actorId, ENDPOINT, key, "POST", "/api/test-commands/1", "", body);
    }

    private int effectCount() {
        Integer count = jdbcTemplate.queryForObject(
                "select count(*) from idempotency_test_effect", Integer.class);
        return count == null ? 0 : count;
    }

    private static ApiException assertThrowsApi(Supplier<?> action) {
        Throwable thrown = catchThrowable(action::get);
        assertThat(thrown).isInstanceOf(ApiException.class);
        return (ApiException) thrown;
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
}
