package com.equipops.shared.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import com.equipops.testsupport.MySqlTestSupport;

/**
 * Real MySQL 8.4 verification for server-side session cleanup and idempotent
 * base seed session revocation semantics. Skipped when Docker is unavailable.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class SessionMySqlIntegrationTest extends MySqlTestSupport {

    private static final Instant T0 = Instant.parse("2026-12-26T01:00:00Z");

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
    private SessionCleanupJob cleanupJob;

    @BeforeEach
    void resetSessionsAndSeed() throws Exception {
        jdbcTemplate.update("delete from user_session");
        seedDatabase();
    }

    @Test
    void repeatedSeedKeepsValidSessionsAndSecurityAttributeChangeRevokesThem() throws Exception {
        HttpResponse<String> login = loginForCookie("operator1", PASSWORD);
        assertThat(login.statusCode()).isEqualTo(200);
        String session = sessionCookieFrom(login);
        assertThat(get("/api/auth/me", session).statusCode()).isEqualTo(200);

        seedDatabase();
        assertThat(get("/api/auth/me", session).statusCode()).isEqualTo(200);
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from user_session where revoked_at is null and revoke_reason is null",
                Integer.class)).isEqualTo(1);

        jdbcTemplate.update("update `user` set role = 'technician' where username = 'operator1'");
        seedDatabase();

        Map<String, Object> revoked = jdbcTemplate.queryForMap(
                "select role from `user` where username = 'operator1'");
        assertThat(revoked).containsEntry("role", "operator");
        Map<String, Object> sessionRow = jdbcTemplate.queryForMap(
                "select revoked_at, revoke_reason from user_session where session_hash = ?",
                SessionIdGenerator.hash(session));
        assertThat(sessionRow.get("revoked_at")).isNotNull();
        assertThat(sessionRow.get("revoke_reason")).isEqualTo("seed_security_change");
        assertThat(get("/api/auth/me", session).statusCode()).isEqualTo(401);
    }

    @Test
    void cleanupDeletesOnlyPastRetentionRowsAcrossRetries() {
        long userId = userId("operator1");
        List<String> staleHashes = List.of("a".repeat(64), "b".repeat(64), "c".repeat(64));
        for (String hash : staleHashes) {
            insertSession(hash, userId, T0.minus(11, ChronoUnit.DAYS),
                    T0.minus(10, ChronoUnit.DAYS), T0.minus(10, ChronoUnit.DAYS), null, null);
        }
        insertSession("d".repeat(64), userId, T0.minus(12, ChronoUnit.DAYS),
                T0.plus(1, ChronoUnit.HOURS), T0.plus(12, ChronoUnit.HOURS),
                T0.minus(9, ChronoUnit.DAYS), "logout");
        insertSession("e".repeat(64), userId, T0.minus(2, ChronoUnit.DAYS),
                T0.minus(1, ChronoUnit.DAYS), T0.minus(1, ChronoUnit.DAYS), null, null);
        insertSession("f".repeat(64), userId, T0,
                T0.plus(1, ChronoUnit.HOURS), T0.plus(12, ChronoUnit.HOURS), null, null);

        assertThat(cleanupJob.cleanupAll(T0)).isEqualTo(4);
        assertThat(count("user_session")).isEqualTo(2);
        assertThat(cleanupJob.cleanupAll(T0)).isZero();
    }

    private void insertSession(String hash, long userId, Instant createdAt, Instant idleExpiresAt,
                               Instant expiresAt, Instant revokedAt, String revokeReason) {
        jdbcTemplate.update(
                "insert into user_session (session_hash, user_id, created_at, last_seen_at, "
                        + "idle_expires_at, expires_at, revoked_at, revoke_reason) "
                        + "values (?, ?, ?, ?, ?, ?, ?, ?)",
                hash, userId,
                Timestamp.from(createdAt), Timestamp.from(createdAt),
                Timestamp.from(idleExpiresAt), Timestamp.from(expiresAt),
                revokedAt == null ? null : Timestamp.from(revokedAt), revokeReason);
    }
}