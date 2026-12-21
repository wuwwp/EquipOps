package com.equipops.repair.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import com.equipops.shared.security.JwtTokenService;
import com.equipops.shared.security.Role;
import com.equipops.testsupport.MutableClock;

import tools.jackson.databind.json.JsonMapper;

/**
 * Real MySQL V2 -> latest upgrade with legacy future downtime rows written by
 * the old occurred_at (now+5min) flow: the migration clamps started_at and
 * ended_at while keeping the source event occurred_at, so immediate cancel and
 * acceptance no longer fail with 500 and produce non-negative intervals.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "JWT_SECRET=mysql-legacy-downtime-jwt-secret-at-least-32-bytes"
        })
@Import(LegacyFutureDowntimeUpgradeMySqlIntegrationTest.TestClockConfig.class)
class LegacyFutureDowntimeUpgradeMySqlIntegrationTest {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");
    private static final String FUTURE_EVENT = "2026-12-17 01:05:00.000";
    private static volatile boolean databasePrepared;

    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("equipops")
            .withUsername("equipops")
            .withPassword("equipops_test");

    @DynamicPropertySource
    static void mysqlProperties(DynamicPropertyRegistry registry) {
        prepareLegacyDatabase();
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
    }

    @LocalServerPort
    private int port;

    private final HttpClient httpClient = HttpClient.newHttpClient();

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private JwtTokenService jwtTokenService;

    @Autowired
    private JsonMapper jsonMapper;

    @Test
    void upgradedFutureDowntimeCancelAndAcceptanceSucceedWithNonNegativeIntervals() throws Exception {
        assertThat(toInstant(jdbcTemplate.queryForObject(
                "select occurred_at from equipment_event where id = 9001", LocalDateTime.class)))
                .isEqualTo(Instant.parse("2026-12-17T01:05:00Z"));
        assertThat(toInstant(jdbcTemplate.queryForObject(
                "select event_time from work_order_source_event where work_order_id = 500",
                LocalDateTime.class)))
                .isEqualTo(Instant.parse("2026-12-17T01:05:00Z"));
        assertThat(toInstant(jdbcTemplate.queryForObject(
                "select started_at from downtime where id = 700", LocalDateTime.class)))
                .isEqualTo(T0);
        assertThat(toInstant(jdbcTemplate.queryForObject(
                "select started_at from downtime where id = 701", LocalDateTime.class)))
                .isEqualTo(T0);
        assertThat(toInstant(jdbcTemplate.queryForObject(
                "select started_at from downtime where id = 702", LocalDateTime.class)))
                .isEqualTo(T0);
        assertThat(toInstant(jdbcTemplate.queryForObject(
                "select ended_at from downtime where id = 702", LocalDateTime.class)))
                .isAfterOrEqualTo(T0);
        // 703: started_at is normal, only ended_at precedes started_at -> second
        // V6 update must clamp ended_at exactly to started_at.
        assertThat(toInstant(jdbcTemplate.queryForObject(
                "select started_at from downtime where id = 703", LocalDateTime.class)))
                .isEqualTo(T0);
        assertThat(toInstant(jdbcTemplate.queryForObject(
                "select ended_at from downtime where id = 703", LocalDateTime.class)))
                .isEqualTo(T0);
        // 704: first V6 update moves future started_at back to created_at; its
        // original ended_at still precedes the corrected start, so the second
        // update must clamp ended_at exactly to the corrected started_at.
        assertThat(toInstant(jdbcTemplate.queryForObject(
                "select started_at from downtime where id = 704", LocalDateTime.class)))
                .isEqualTo(T0);
        assertThat(toInstant(jdbcTemplate.queryForObject(
                "select ended_at from downtime where id = 704", LocalDateTime.class)))
                .isEqualTo(T0);

        String supervisorToken = jwtTokenService.issue(
                7L, "supervisor_upgrade", Role.SUPERVISOR.code(), null).value();
        HttpResponse<String> cancelled = postJson("/api/work-orders/500/cancel",
                "{\"reason\":\"升级后立即取消\"}", supervisorToken, "legacy-cancel-0001");
        assertThat(cancelled.statusCode()).isEqualTo(200);
        assertThat(jdbcTemplate.queryForObject(
                "select status from work_order where id = 500", String.class))
                .isEqualTo("cancelled");
        assertThat(jdbcTemplate.queryForObject(
                "select status from downtime where id = 700", String.class))
                .isEqualTo("ended");
        assertThat(toInstant(jdbcTemplate.queryForObject(
                "select ended_at from downtime where id = 700", LocalDateTime.class)))
                .isAfterOrEqualTo(toInstant(jdbcTemplate.queryForObject(
                        "select started_at from downtime where id = 700", LocalDateTime.class)));
        assertThat(jdbcTemplate.queryForObject(
                "select status from equipment where id = 100", String.class))
                .isEqualTo("running");

        String operatorToken = jwtTokenService.issue(
                3L, "operator_upgrade", Role.OPERATOR.code(), "W1").value();
        HttpResponse<String> accepted = postJson("/api/work-orders/600/acceptance",
                "{\"result\":\"passed\",\"comment\":\"升级后立即验收\"}",
                operatorToken, "legacy-acceptance-0001");
        assertThat(accepted.statusCode()).isEqualTo(200);
        assertThat(jdbcTemplate.queryForObject(
                "select status from work_order where id = 600", String.class))
                .isEqualTo("pending_close");
        assertThat(jdbcTemplate.queryForObject(
                "select status from downtime where id = 701", String.class))
                .isEqualTo("ended");
        assertThat(toInstant(jdbcTemplate.queryForObject(
                "select ended_at from downtime where id = 701", LocalDateTime.class)))
                .isAfterOrEqualTo(toInstant(jdbcTemplate.queryForObject(
                        "select started_at from downtime where id = 701", LocalDateTime.class)));
        assertThat(jdbcTemplate.queryForObject(
                "select status from equipment where id = 200", String.class))
                .isEqualTo("running");
    }

    private HttpResponse<String> postJson(String path, String body, String bearerToken,
                                          String idempotencyKey) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", idempotencyKey)
                .header("Authorization", "Bearer " + bearerToken)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build();
        return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private static void prepareLegacyDatabase() {
        if (databasePrepared) {
            return;
        }
        synchronized (LegacyFutureDowntimeUpgradeMySqlIntegrationTest.class) {
            if (databasePrepared) {
                return;
            }
            MYSQL.start();
            flyway().target("2").load().migrate();
            try (Connection connection = DriverManager.getConnection(
                    MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())) {
                seedV2LegacyData(connection);
            } catch (SQLException exception) {
                throw new IllegalStateException("Failed to seed legacy V2 downtime data", exception);
            }
            flyway().load().migrate();
            databasePrepared = true;
        }
    }

    private static FluentConfiguration flyway() {
        return Flyway.configure()
                .dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
                .locations("classpath:db/migration");
    }

    private static void seedV2LegacyData(Connection connection) throws SQLException {
        execute(connection, "insert into workshop (code, name) values ('W1', '一车间')");
        execute(connection, "insert into equipment_type (code, name) values ('air_compressor', '空压机')");
        execute(connection, "insert into fault_type (code, name, aliases, equipment_type, "
                + "default_priority, active) values ('overheat', '排气温度高', '[\"E057\"]', "
                + "'air_compressor', 'urgent', 1)");
        execute(connection, "insert into `user` (id, username, password_hash, display_name, role, "
                + "workshop, enabled) values (2, 'tech_upgrade', 'hash', '迁移维修工', 'technician', "
                + "null, 1), (3, 'operator_upgrade', 'hash', '迁移操作工', 'operator', 'W1', 1), "
                + "(7, 'supervisor_upgrade', 'hash', '迁移主管', 'supervisor', null, 1)");
        execute(connection, "insert into equipment (id, asset_code, name, equipment_type, workshop, "
                + "location, criticality, status, created_at, updated_at) values "
                + "(100, 'CP-01-001', '1号空压机', 'air_compressor', 'W1', '站房', 'A', 'down', "
                + "'2026-12-17 01:00:00.000', '2026-12-17 01:00:00.000'), "
                + "(200, 'CP-01-002', '2号空压机', 'air_compressor', 'W1', '站房', 'A', 'down', "
                + "'2026-12-17 01:00:00.000', '2026-12-17 01:00:00.000'), "
                + "(300, 'CP-01-003', '3号空压机', 'air_compressor', 'W1', '站房', 'A', 'running', "
                + "'2026-12-17 01:00:00.000', '2026-12-17 01:00:00.000')");
        execute(connection, "insert into equipment_event (id, equipment_id, source_type, "
                + "source_event_id, event_type, occurred_at, payload, payload_hash, received_at, "
                + "created_at) values "
                + "(9001, 100, 'manual_report', '11111111-1111-4111-8111-111111111111', 'report', "
                + "'" + FUTURE_EVENT + "', '{\"is_downtime\":true}', '"
                + "a".repeat(64) + "', '2026-12-17 01:00:00.000', '2026-12-17 00:55:00.000'), "
                + "(9002, 200, 'manual_report', '22222222-2222-4222-8222-222222222222', 'report', "
                + "'" + FUTURE_EVENT + "', '{\"is_downtime\":true}', '"
                + "b".repeat(64) + "', '2026-12-17 01:00:00.000', '2026-12-17 00:55:00.000')");
        execute(connection, "insert into work_order (id, order_no, equipment_id, equipment_type, "
                + "sla_class, source_type, fault_type_code, priority, status, title, description, "
                + "is_downtime, reporter_id, assigned_to, assigned_by, assigned_at, accepted_at, "
                + "dedup_key, created_at, updated_at) values "
                + "(500, 'WO-20261217-0500', 100, 'air_compressor', 'A', 'manual_report', "
                + "'overheat', 'urgent', 'accepted', '未来停机取消', '旧数据', 1, 3, 2, 7, "
                + "'2026-12-17 00:55:00.000', '2026-12-17 00:55:00.000', '100:overheat', "
                + "'2026-12-17 00:55:00.000', '2026-12-17 00:55:00.000'), "
                + "(600, 'WO-20261217-0600', 200, 'air_compressor', 'A', 'manual_report', "
                + "'overheat', 'urgent', 'pending_acceptance', '未来停机验收', '旧数据', 1, 3, 2, 7, "
                + "'2026-12-17 00:55:00.000', '2026-12-17 00:55:00.000', '200:overheat', "
                + "'2026-12-17 00:55:00.000', '2026-12-17 00:59:00.000')");
        execute(connection, "insert into work_order_source_event (work_order_id, equipment_event_id, "
                + "source_type, source_event_id, event_type, event_time, payload_hash, "
                + "dedup_review_status, created_at) values "
                + "(500, 9001, 'manual_report', '11111111-1111-4111-8111-111111111111', 'report', "
                + "'" + FUTURE_EVENT + "', '" + "a".repeat(64) + "', 'none', "
                + "'2026-12-17 00:55:00.000'), "
                + "(600, 9002, 'manual_report', '22222222-2222-4222-8222-222222222222', 'report', "
                + "'" + FUTURE_EVENT + "', '" + "b".repeat(64) + "', 'none', "
                + "'2026-12-17 00:55:00.000')");
        execute(connection, "insert into work_order_status_history (work_order_id, from_status, "
                + "to_status, entered_at, left_at) values "
                + "(500, null, 'accepted', '2026-12-17 00:55:00.000', null), "
                + "(600, null, 'pending_acceptance', '2026-12-17 00:59:00.000', null)");
        execute(connection, "insert into repair_cycle (id, work_order_id, cycle_no, started_at, "
                + "ended_at, pause_seconds, is_rework, created_at) values "
                + "(1, 600, 1, '2026-12-17 00:50:00.000', '2026-12-17 00:59:00.000', 0, 0, "
                + "'2026-12-17 00:50:00.000')");
        execute(connection, "insert into downtime (id, equipment_id, started_at, ended_at, reason, "
                + "source, status, created_at) values "
                + "(700, 100, '" + FUTURE_EVENT + "', null, '未来停机', 'manual_report', 'active', "
                + "'2026-12-17 01:00:00.000'), "
                + "(701, 200, '" + FUTURE_EVENT + "', null, '未来停机', 'manual_report', 'active', "
                + "'2026-12-17 01:00:00.000'), "
                + "(702, 300, '" + FUTURE_EVENT + "', '2026-12-17 01:02:00.000', '已结束异常', "
                + "'manual_report', 'ended', '2026-12-17 01:00:00.000'), "
                + "(703, 300, '2026-12-17 01:00:00.000', '2026-12-17 00:59:00.000', '仅结束时间异常', "
                + "'manual_report', 'ended', '2026-12-17 01:00:00.000'), "
                + "(704, 300, '" + FUTURE_EVENT + "', '2026-12-17 00:58:00.000', '校正后仍为负区间', "
                + "'manual_report', 'ended', '2026-12-17 01:00:00.000')");
        execute(connection, "insert into downtime_work_order (downtime_id, work_order_id, "
                + "relation_type, created_at) values "
                + "(700, 500, 'primary', '2026-12-17 01:00:00.000'), "
                + "(701, 600, 'primary', '2026-12-17 01:00:00.000')");
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.executeUpdate();
        }
    }

    private static Instant toInstant(LocalDateTime value) {
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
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
