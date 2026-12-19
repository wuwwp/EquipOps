package com.equipops.identity.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import com.equipops.bootstrap.DatabaseSeeder;
import com.equipops.testsupport.MutableClock;

import tools.jackson.databind.json.JsonMapper;

/**
 * Real MySQL 8.4 verification of login persistence, row locking, lock
 * expiry, audit_log JSON writes and /api/auth/me. Skipped when Docker is not
 * available.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "JWT_SECRET=mysql-test-jwt-secret-at-least-32-bytes-long"
        })
@Import(AuthMySqlIntegrationTest.TestClockConfig.class)
class AuthMySqlIntegrationTest {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");
    private static final String PASSWORD = "DemoPass123";
    private static final String WRONG_PASSWORD = "WrongPass123";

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

    @LocalServerPort
    private int port;

    @Autowired
    private MutableClock clock;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private JsonMapper jsonMapper;

    private final HttpClient httpClient = HttpClient.newHttpClient();

    @BeforeEach
    void seedAndResetClock() throws Exception {
        clock.setInstant(T0);
        try (Connection connection = dataSource.getConnection()) {
            DatabaseSeeder.seed(connection, PASSWORD);
        }
    }

    @Test
    void loginSuccessPersistsClearedCountersAndMeReadsProfile() throws Exception {
        long userId = createUser("mysql_ok", "演示维修工", "technician", "workshop_1", true);
        jdbcTemplate.update("update `user` set failed_login_count = 3 where id = ?", userId);

        HttpResponse<String> login = login("mysql_ok", PASSWORD);
        assertThat(login.statusCode()).isEqualTo(200);
        String token = (String) json(login).get("access_token");
        assertThat(token).isNotBlank();

        Map<String, Object> row = jdbcTemplate.queryForMap(
                "select failed_login_count, locked_until, last_login_at from `user` where id = ?", userId);
        assertThat(((Number) row.get("failed_login_count")).intValue()).isZero();
        assertThat(row.get("locked_until")).isNull();
        LocalDateTime lastLoginAt = jdbcTemplate.queryForObject(
                "select last_login_at from `user` where id = ?",
                (resultSet, rowNumber) -> resultSet.getObject("last_login_at", LocalDateTime.class),
                userId);
        assertThat(lastLoginAt.toInstant(ZoneOffset.UTC)).isEqualTo(T0);

        HttpResponse<String> me = get("/api/auth/me", token);
        assertThat(me.statusCode()).isEqualTo(200);
        Map<String, Object> body = json(me);
        assertThat(((Number) body.get("id")).longValue()).isEqualTo(userId);
        assertThat(body.get("username")).isEqualTo("mysql_ok");
        assertThat(body.get("display_name")).isEqualTo("演示维修工");
        assertThat(body.get("role")).isEqualTo("technician");
        assertThat(body.get("workshop")).isEqualTo("workshop_1");
        assertThat(loginAuditCount(userId)).isZero();
    }

    @Test
    void loginWithoutWorkshopReturnsNullWorkshopAndTokenOmitsOptionalClaim() throws Exception {
        long userId = createUser("mysql_null_ws", "演示主管", "supervisor", null, true);

        HttpResponse<String> login = login("mysql_null_ws", PASSWORD);
        assertThat(login.statusCode()).isEqualTo(200);
        @SuppressWarnings("unchecked")
        Map<String, Object> user = (Map<String, Object>) json(login).get("user");
        assertThat(user.get("workshop")).isNull();
        String token = (String) json(login).get("access_token");

        HttpResponse<String> me = get("/api/auth/me", token);
        assertThat(me.statusCode()).isEqualTo(200);
        assertThat(json(me).get("workshop")).isNull();
        assertThat(json(me).get("role")).isEqualTo("supervisor");
        assertThat(json(me).get("display_name")).isEqualTo("演示主管");
        assertThat(jdbcTemplate.queryForObject(
                "select failed_login_count from `user` where id = ?", Integer.class, userId)).isZero();
    }

    @Test
    void failureBoundaryLockExpiryAndAuditArePersistedInMysql() throws Exception {
        long userId = createUser("mysql_lock", "锁定用户", "operator", "workshop_1", true);

        for (int attempt = 1; attempt <= 4; attempt++) {
            assertThat(login("mysql_lock", WRONG_PASSWORD).statusCode()).isEqualTo(401);
        }
        HttpResponse<String> fifth = login("mysql_lock", WRONG_PASSWORD);
        assertThat(fifth.statusCode()).isEqualTo(401);
        assertThat(json(fifth).get("code")).isEqualTo("AUTH_INVALID_CREDENTIALS");

        Map<String, Object> lockedRow = jdbcTemplate.queryForMap(
                "select failed_login_count, locked_until from `user` where id = ?", userId);
        assertThat(((Number) lockedRow.get("failed_login_count")).intValue()).isEqualTo(5);
        LocalDateTime lockedUntil = jdbcTemplate.queryForObject(
                "select locked_until from `user` where id = ?",
                (resultSet, rowNumber) -> resultSet.getObject("locked_until", LocalDateTime.class),
                userId);
        assertThat(lockedUntil.toInstant(ZoneOffset.UTC)).isEqualTo(T0.plus(Duration.ofMinutes(15)));

        HttpResponse<String> sixth = login("mysql_lock", PASSWORD);
        assertThat(sixth.statusCode()).isEqualTo(429);
        assertThat(sixth.headers().firstValue("Retry-After")).contains("900");
        assertThat(json(sixth).get("code")).isEqualTo("AUTH_ACCOUNT_LOCKED");

        List<Map<String, Object>> auditRows = jdbcTemplate.queryForList(
                "select actor_id, actor_role, action, object_type, object_id, `before`, `after`, trace_id, ip "
                        + "from audit_log where action = 'auth.login_failed' and object_id = ? order by id",
                userId);
        assertThat(auditRows).hasSize(6);
        Map<String, Object> fifthAudit = auditRows.get(4);
        assertThat(fifthAudit.get("actor_id")).isNull();
        assertThat(fifthAudit.get("actor_role")).isNull();
        assertThat(fifthAudit.get("action")).isEqualTo("auth.login_failed");
        assertThat(fifthAudit.get("object_type")).isEqualTo("user");
        assertThat(((Number) fifthAudit.get("object_id")).longValue()).isEqualTo(userId);
        assertThat((String) fifthAudit.get("trace_id")).isNotBlank();
        assertThat((String) fifthAudit.get("ip")).isNotBlank();
        assertThat(parseJson(fifthAudit.get("before"))).isEmpty();
        Map<String, Object> fifthAfter = parseJson(fifthAudit.get("after"));
        assertThat(fifthAfter.keySet())
                .containsExactlyInAnyOrder("username", "reason", "failed_login_count", "locked_until");
        assertThat(fifthAfter.get("username")).isEqualTo("mysql_lock");
        assertThat(fifthAfter.get("reason")).isEqualTo("invalid_credentials");
        assertThat(((Number) fifthAfter.get("failed_login_count")).intValue()).isEqualTo(5);
        assertThat(fifthAfter.get("locked_until")).isEqualTo("2026-12-17T01:15:00Z");

        Map<String, Object> sixthAfter = parseJson(auditRows.get(5).get("after"));
        assertThat(sixthAfter.get("reason")).isEqualTo("account_locked");
        assertThat(((Number) sixthAfter.get("failed_login_count")).intValue()).isEqualTo(5);

        String auditText = jdbcTemplate.queryForObject(
                "select concat(coalesce(`before`, ''), coalesce(`after`, '')) from audit_log "
                        + "where action = 'auth.login_failed' and object_id = ? order by id desc limit 1",
                String.class, userId);
        assertThat(auditText)
                .doesNotContain(PASSWORD)
                .doesNotContain(WRONG_PASSWORD)
                .doesNotContain("$2a$")
                .doesNotContain("mysql-test-jwt-secret");

        clock.advance(Duration.ofMinutes(15));
        HttpResponse<String> afterExpiry = login("mysql_lock", PASSWORD);
        assertThat(afterExpiry.statusCode()).isEqualTo(200);
        Map<String, Object> clearedRow = jdbcTemplate.queryForMap(
                "select failed_login_count, locked_until from `user` where id = ?", userId);
        assertThat(((Number) clearedRow.get("failed_login_count")).intValue()).isZero();
        assertThat(clearedRow.get("locked_until")).isNull();
        assertThat(loginAuditCount(userId)).isEqualTo(6);

        long expireUserId = createUser("mysql_expire", "过期用户", "operator", "workshop_1", true);
        for (int attempt = 1; attempt <= 5; attempt++) {
            login("mysql_expire", WRONG_PASSWORD);
        }
        clock.advance(Duration.ofMinutes(15));
        HttpResponse<String> newRound = login("mysql_expire", WRONG_PASSWORD);
        assertThat(newRound.statusCode()).isEqualTo(401);
        Map<String, Object> newRoundRow = jdbcTemplate.queryForMap(
                "select failed_login_count, locked_until from `user` where id = ?", expireUserId);
        assertThat(((Number) newRoundRow.get("failed_login_count")).intValue()).isEqualTo(1);
        assertThat(newRoundRow.get("locked_until")).isNull();
    }

    @Test
    void concurrentFailuresAreSerializedByRowLockWithoutLosingCounts() throws Exception {
        long userId = createUser("mysql_conc", "并发用户", "operator", "workshop_1", true);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Callable<Integer> attempt = () -> {
                ready.countDown();
                start.await();
                return login("mysql_conc", WRONG_PASSWORD).statusCode();
            };
            Future<Integer> first = executor.submit(attempt);
            Future<Integer> second = executor.submit(attempt);
            ready.await();
            start.countDown();
            assertThat(first.get()).isEqualTo(401);
            assertThat(second.get()).isEqualTo(401);
        } finally {
            executor.shutdownNow();
        }

        assertThat(jdbcTemplate.queryForObject(
                "select failed_login_count from `user` where id = ?", Integer.class, userId)).isEqualTo(2);
        assertThat(loginAuditCount(userId)).isEqualTo(2);
    }

    private long createUser(String username, String displayName, String role,
                            String workshop, boolean enabled) {
        String hash = new BCryptPasswordEncoder().encode(PASSWORD);
        String sql = "insert into `user` (username, password_hash, display_name, role, workshop, enabled) "
                + "values (?, ?, ?, ?, ?, ?)";
        jdbcTemplate.update(sql, statement -> {
            statement.setString(1, username);
            statement.setString(2, hash);
            statement.setString(3, displayName);
            statement.setString(4, role);
            if (workshop == null) {
                statement.setNull(5, Types.VARCHAR);
            } else {
                statement.setString(5, workshop);
            }
            statement.setInt(6, enabled ? 1 : 0);
        });
        return jdbcTemplate.queryForObject("select id from `user` where username = ?", Long.class, username);
    }

    private int loginAuditCount(long userId) {
        Integer count = jdbcTemplate.queryForObject(
                "select count(*) from audit_log where action = 'auth.login_failed' and object_id = ?",
                Integer.class, userId);
        return count == null ? 0 : count;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseJson(Object raw) {
        String text = raw instanceof byte[] bytes ? new String(bytes, java.nio.charset.StandardCharsets.UTF_8)
                : String.valueOf(raw);
        return jsonMapper.readValue(text, Map.class);
    }

    private HttpResponse<String> login(String username, String password) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl() + "/api/auth/login"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}"))
                .build();
        return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String path, String bearerToken) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl() + path))
                .header("Authorization", "Bearer " + bearerToken)
                .GET()
                .build();
        return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private String baseUrl() {
        return "http://localhost:" + port;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> json(HttpResponse<String> response) {
        return jsonMapper.readValue(response.body(), Map.class);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TestClockConfig {

        @Bean
        @Primary
        MutableClock mutableClock() {
            return new MutableClock(T0, ZoneOffset.UTC);
        }
    }
}
