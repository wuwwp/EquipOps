package com.equipops.identity.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import com.equipops.testsupport.MutableClock;
import com.equipops.testsupport.MySqlTestSupport;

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
class AuthMySqlIntegrationTest extends MySqlTestSupport {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");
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

    @Autowired
    private MutableClock clock;

    @BeforeEach
    void seedAndResetClock() throws Exception {
        clock.setInstant(T0);
        seedDatabase();
    }

    @Test
    void loginSuccessPersistsClearedCountersAndMeReadsProfile() throws Exception {
        long userId = createUser("mysql_ok", "演示维修工", "technician", "workshop_1", true);
        jdbcTemplate.update("update `user` set failed_login_count = 3 where id = ?", userId);
        HttpResponse<String> login = login("mysql_ok", PASSWORD);
        assertThat(login.statusCode()).isEqualTo(200);
        String token = stringValue(json(login), "access_token");
        assertThat(token).isNotBlank();
        Map<String, Object> row = jdbcTemplate.queryForMap(
                "select failed_login_count, locked_until, last_login_at from `user` where id = ?", userId);
        assertThat(intValue(row, "failed_login_count")).isZero();
        assertThat(row.get("locked_until")).isNull();
        LocalDateTime lastLoginAt = jdbcTemplate.queryForObject(
                "select last_login_at from `user` where id = ?",
                (resultSet, rowNumber) -> resultSet.getObject("last_login_at", LocalDateTime.class),
                userId);
        assertThat(lastLoginAt.toInstant(ZoneOffset.UTC)).isEqualTo(T0);
        HttpResponse<String> me = get("/api/auth/me", token);
        assertThat(me.statusCode()).isEqualTo(200);
        Map<String, Object> body = json(me);
        assertThat(longValue(body, "id")).isEqualTo(userId);
        assertFields(body, "username", "mysql_ok", "display_name", "演示维修工",
                "role", "technician", "workshop", "workshop_1");
        assertThat(countWhere("audit_log", "action = 'auth.login_failed' and object_id = " + userId)).isZero();
    }

    @Test
    void loginWithoutWorkshopReturnsNullWorkshopAndTokenOmitsOptionalClaim() throws Exception {
        long userId = createUser("mysql_null_ws", "演示主管", "supervisor", null, true);
        HttpResponse<String> login = login("mysql_null_ws", PASSWORD);
        assertThat(login.statusCode()).isEqualTo(200);
        Map<String, Object> loginBody = json(login);
        assertThat(map(loginBody.get("user")).get("workshop")).isNull();
        String token = stringValue(loginBody, "access_token");
        HttpResponse<String> me = get("/api/auth/me", token);
        assertThat(me.statusCode()).isEqualTo(200);
        Map<String, Object> meBody = json(me);
        assertThat(meBody.get("workshop")).isNull();
        assertFields(meBody, "role", "supervisor", "display_name", "演示主管");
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
        assertThat(intValue(lockedRow, "failed_login_count")).isEqualTo(5);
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
        assertFields(fifthAudit, "action", "auth.login_failed", "object_type", "user");
        assertThat(longValue(fifthAudit, "object_id")).isEqualTo(userId);
        assertThat((String) fifthAudit.get("trace_id")).isNotBlank();
        assertThat((String) fifthAudit.get("ip")).isNotBlank();
        assertThat(parseJson(fifthAudit.get("before"))).isEmpty();
        Map<String, Object> fifthAfter = parseJson(fifthAudit.get("after"));
        assertThat(fifthAfter.keySet())
                .containsExactlyInAnyOrder("username", "reason", "failed_login_count", "locked_until");
        assertFields(fifthAfter, "username", "mysql_lock", "reason", "invalid_credentials",
                "locked_until", "2026-12-17T01:15:00Z");
        assertThat(intValue(fifthAfter, "failed_login_count")).isEqualTo(5);
        Map<String, Object> sixthAfter = parseJson(auditRows.get(5).get("after"));
        assertFields(sixthAfter, "reason", "account_locked");
        assertThat(intValue(sixthAfter, "failed_login_count")).isEqualTo(5);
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
        assertThat(intValue(clearedRow, "failed_login_count")).isZero();
        assertThat(clearedRow.get("locked_until")).isNull();
        assertThat(countWhere("audit_log", "action = 'auth.login_failed' and object_id = " + userId)).isEqualTo(6);
        long expireUserId = createUser("mysql_expire", "过期用户", "operator", "workshop_1", true);
        for (int attempt = 1; attempt <= 5; attempt++) {
            login("mysql_expire", WRONG_PASSWORD);
        }
        clock.advance(Duration.ofMinutes(15));
        HttpResponse<String> newRound = login("mysql_expire", WRONG_PASSWORD);
        assertThat(newRound.statusCode()).isEqualTo(401);
        Map<String, Object> newRoundRow = jdbcTemplate.queryForMap(
                "select failed_login_count, locked_until from `user` where id = ?", expireUserId);
        assertThat(intValue(newRoundRow, "failed_login_count")).isEqualTo(1);
        assertThat(newRoundRow.get("locked_until")).isNull();
    }

    @Test
    void concurrentFailuresAreSerializedByRowLockWithoutLosingCounts() throws Exception {
        long userId = createUser("mysql_conc", "并发用户", "operator", "workshop_1", true);
        List<HttpResponse<String>> responses = runConcurrently(2,
                index -> () -> login("mysql_conc", WRONG_PASSWORD));
        assertThat(responses).allSatisfy(response -> assertThat(response.statusCode()).isEqualTo(401));
        assertThat(jdbcTemplate.queryForObject(
                "select failed_login_count from `user` where id = ?", Integer.class, userId)).isEqualTo(2);
        assertThat(countWhere("audit_log", "action = 'auth.login_failed' and object_id = " + userId)).isEqualTo(2);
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

    private HttpResponse<String> login(String username, String password) throws Exception {
        return postJson("/api/auth/login",
                "{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}",
                Map.of(), null);
    }

    private static void assertFields(Map<String, Object> map, Object... keyValues) {
        for (int index = 0; index < keyValues.length; index += 2) {
            assertThat(map.get((String) keyValues[index])).isEqualTo(keyValues[index + 1]);
        }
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
