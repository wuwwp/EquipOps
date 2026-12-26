package com.equipops.repair.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import com.equipops.shared.security.Role;
import com.equipops.testsupport.MutableClock;
import com.equipops.testsupport.MySqlTestSupport;

/**
 * Real MySQL V2 -> latest upgrade with an open paused work order whose audit
 * evidence carries invalid JSON IDs. V4 must migrate under strict mode without
 * errors, conservatively fall back to the current max issue movement id, and
 * keep /continue-repair blocked with CONTINUE_CONDITION_NOT_MET until a new
 * issue movement with a larger id is recorded.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "JWT_SECRET=mysql-pause-fallback-jwt-secret-at-least-32-bytes"
        })
@Import(PauseBaselineFallbackMySqlIntegrationTest.TestClockConfig.class)
class PauseBaselineFallbackMySqlIntegrationTest extends MySqlTestSupport {

    private static final Instant T0 = Instant.parse("2026-12-17T01:10:00Z");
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

    @Test
    void fallbackOpenPauseBlocksContinueUntilNewIssueThenResumes() throws Exception {
        assertThat(jdbcTemplate.queryForObject(
                "select issue_baseline_movement_id from work_order_pause where id = 1001", Long.class))
                .isEqualTo(2001L);

        String technicianToken = token(2L, "tech_fallback", Role.TECHNICIAN, null);
        String storekeeperToken = token(4L, "storekeeper_fallback", Role.STOREKEEPER, null);
        insertCompleteReleasedPermit(600, 2, T0, 2L, 7L);

        HttpResponse<String> blocked = postJson("/api/work-orders/600/continue-repair",
                continueBody(1001L, 2), technicianToken, "fallback-continue-0001");
        assertError(blocked, 409, "CONTINUE_CONDITION_NOT_MET");
        assertThat(queryString("select status from work_order where id = 600")).isEqualTo("paused");
        assertThat(queryInt("select count(*) from audit_log where action = 'work_order.resumed'"))
                .isZero();
        assertThat(queryInt("select count(*) from idempotency_record "
                + "where idempotency_key = 'fallback-continue-0001'")).isZero();

        HttpResponse<String> issued = postJson("/api/reservations/3001/issue",
                "{\"quantity\":\"1.00\"}", storekeeperToken, "fallback-issue-0001");
        assertThat(issued.statusCode()).isEqualTo(200);
        Long latestIssueId = jdbcTemplate.queryForObject(
                "select max(id) from stock_movement where work_order_id = 600 and `type` = 'issue'",
                Long.class);
        assertThat(latestIssueId).isGreaterThan(2001L);

        HttpResponse<String> resumed = postJson("/api/work-orders/600/continue-repair",
                continueBody(1001L, 2), technicianToken, "fallback-continue-0002");
        assertThat(resumed.statusCode()).isEqualTo(200);
        assertThat(queryString("select status from work_order where id = 600")).isEqualTo("in_progress");
        assertThat(jdbcTemplate.queryForObject(
                "select ended_at from work_order_pause where id = 1001", LocalDateTime.class))
                .isNotNull();
        assertThat(queryInt("select count(*) from audit_log where action = 'work_order.resumed'"))
                .isEqualTo(1);
    }

    private String queryString(String sql) {
        return jdbcTemplate.queryForObject(sql, String.class);
    }

    private String continueBody(long pauseId, int expectedPermitVersion) {
        return "{\"expected_permit_version\":" + expectedPermitVersion
                + ",\"expected_pause_id\":" + pauseId + ",\"conditions_unchanged\":true}";
    }

    private void insertCompleteReleasedPermit(long workOrderId, int version, Instant at,
                                              long assignedTo, long reviewerId) {
        LocalDateTime atLocal = LocalDateTime.ofInstant(at, ZoneOffset.UTC);
        LocalDateTime validUntil = LocalDateTime.ofInstant(at.plusSeconds(3600), ZoneOffset.UTC);
        jdbcTemplate.update("insert into safety_permit "
                        + "(work_order_id, version, risk_level, result, evaluated_at, created_by, "
                        + "valid_from, valid_until, created_at) "
                        + "values (?, ?, 'full', 'RELEASE', ?, ?, ?, ?, ?)",
                workOrderId, version, atLocal, reviewerId, atLocal, validUntil, atLocal);
        Long permitId = jdbcTemplate.queryForObject(
                "select id from safety_permit where work_order_id = ? and version = ?",
                Long.class, workOrderId, version);
        for (String code : List.of("loto", "energy_isolation", "technician_qualified",
                "work_instruction_approved", "key_equipment_permit")) {
            jdbcTemplate.update("insert into safety_permit_check "
                            + "(permit_id, check_code, check_type, required, status, evidence, submitted_by, "
                            + "submitted_at, reviewed_by, reviewed_at, review_comment, created_at, updated_at) "
                            + "values (?, ?, 'blocking', 1, 'satisfied', ?, ?, ?, null, null, null, ?, ?)",
                    permitId, code, code + "-证据", assignedTo, atLocal, atLocal, atLocal);
        }
        for (String code : List.of("shutdown_window", "emergency_work_escalation")) {
            jdbcTemplate.update("insert into safety_permit_check "
                            + "(permit_id, check_code, check_type, required, status, evidence, submitted_by, "
                            + "submitted_at, reviewed_by, reviewed_at, review_comment, created_at, updated_at) "
                            + "values (?, ?, 'approval', 1, 'approved', null, null, null, ?, ?, null, ?, ?)",
                    permitId, code, reviewerId, atLocal, atLocal, atLocal);
        }
    }

    private int queryInt(String sql) {
        Integer value = jdbcTemplate.queryForObject(sql, Integer.class);
        return value == null ? 0 : value;
    }

    private static void prepareLegacyDatabase() {
        if (databasePrepared) {
            return;
        }
        synchronized (PauseBaselineFallbackMySqlIntegrationTest.class) {
            if (databasePrepared) {
                return;
            }
            MYSQL.start();
            flyway().target("2").load().migrate();
            try (Connection connection = DriverManager.getConnection(
                    MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())) {
                seedV2LegacyData(connection);
            } catch (SQLException exception) {
                throw new IllegalStateException("Failed to seed legacy V2 pause data", exception);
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
                + "workshop, enabled) values "
                + "(2, 'tech_fallback', 'hash', '暂停回退维修工', 'technician', null, 1), "
                + "(4, 'storekeeper_fallback', 'hash', '暂停回退备件员', 'storekeeper', null, 1), "
                + "(7, 'supervisor_fallback', 'hash', '暂停回退主管', 'supervisor', null, 1)");
        execute(connection, "insert into equipment (id, asset_code, name, equipment_type, workshop, "
                + "location, criticality, status, created_at, updated_at) values "
                + "(100, 'CP-FALLBACK-1', '回退空压机', 'air_compressor', 'W1', '站房', 'A', 'running', "
                + "'2026-12-17 00:00:00.000', '2026-12-17 00:00:00.000')");
        execute(connection, "insert into spare_part (id, part_code, name, unit, on_hand_quantity, "
                + "reserved_quantity, issued_quantity, returned_quantity, safety_stock, currency, "
                + "unit_price, created_at, updated_at) values "
                + "(4001, 'SP-FALLBACK-1', '回退备件', '个', 2.00, 1.00, 1.00, 0.00, 0.00, 'CNY', 10.00, "
                + "'2026-12-17 00:00:00.000', '2026-12-17 00:00:00.000')");
        execute(connection, "insert into work_order (id, order_no, equipment_id, equipment_type, "
                + "sla_class, source_type, fault_type_code, priority, status, title, description, "
                + "is_downtime, reporter_id, assigned_to, assigned_by, assigned_at, accepted_at, "
                + "start_repair_at, paused_from_status, pause_reason, pause_started_at, dedup_key, "
                + "created_at, updated_at) values "
                + "(600, 'WO-20261217-0600', 100, 'air_compressor', 'A', 'manual_report', 'overheat', "
                + "'urgent', 'paused', '暂停回退工单', '旧数据', 0, 2, 2, 7, "
                + "'2026-12-17 00:20:00.000', '2026-12-17 00:25:00.000', '2026-12-17 00:30:00.000', "
                + "'in_progress', 'waiting_parts', '2026-12-17 00:50:00.000', '100:overheat', "
                + "'2026-12-17 00:20:00.000', '2026-12-17 00:50:00.000')");
        execute(connection, "insert into work_order_status_history (work_order_id, from_status, "
                + "to_status, operator_id, entered_at, left_at) values "
                + "(600, 'in_progress', 'paused', 2, '2026-12-17 00:50:00.000', null)");
        execute(connection, "insert into work_order_pause (id, work_order_id, paused_from_status, "
                + "reason, note, started_at, ended_at, duration_seconds, created_at) values "
                + "(1001, 600, 'in_progress', 'waiting_parts', null, '2026-12-17 00:50:00.000', "
                + "null, null, '2026-12-17 00:50:00.000')");
        execute(connection, "insert into safety_permit (id, work_order_id, version, risk_level, "
                + "result, evaluated_at, created_by, created_at) values "
                + "(5001, 600, 1, 'full', 'RELEASE', '2026-12-17 00:49:00.000', 2, "
                + "'2026-12-17 00:49:00.000')");
        execute(connection, "insert into spare_part_reservation (id, work_order_id, part_id, quantity, "
                + "issued_quantity, released_quantity, returned_quantity, status, created_by, "
                + "created_at, updated_at) values "
                + "(3001, 600, 4001, 1.00, 0.00, 0.00, 0.00, 'active', 2, "
                + "'2026-12-17 00:45:00.000', '2026-12-17 00:45:00.000')");
        execute(connection, "insert into stock_movement (id, part_id, work_order_id, reservation_id, "
                + "`type`, quantity, operator_id, note, created_at) values "
                + "(2000, 4001, null, null, 'receive', 3.00, 4, '期初库存', '2026-12-17 00:00:00.000'), "
                + "(2001, 4001, 600, null, 'issue', 1.00, 4, null, '2026-12-17 00:40:00.000')");
        execute(connection, "insert into audit_log (actor_id, actor_role, action, object_type, "
                + "object_id, `before`, `after`, trace_id, ip, created_at) values "
                + "(null, null, 'work_order.paused', 'work_order', 600, null, "
                + "'{\"pause_id\":\"1001abc\"}', null, null, '2026-12-17 00:50:00.000'), "
                + "(null, null, 'spare_part.issued', 'work_order', 600, null, "
                + "'{\"movement_id\":null}', null, null, '2026-12-17 00:40:00.000')");
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.executeUpdate();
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
