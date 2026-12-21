package com.equipops.bootstrap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

/**
 * Real MySQL upgrade from V2 to the latest migration: historical pause rows are
 * rebuilt from audit evidence (lock-wait inverted timestamps, same-millisecond
 * pause-then-issue, no issue history, multiple pauses) with a conservative
 * fallback for an unreliable open pause, and V5 repairs negative status
 * history intervals before adding the check constraint.
 */
@Testcontainers(disabledWithoutDocker = true)
class PauseBaselineMigrationUpgradeTest {

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("equipops")
            .withUsername("equipops")
            .withPassword("equipops_test");

    @Test
    void v2PauseAndHistoryDataUpgradesWithReliableAuditBaselinesAndConstraint() throws Exception {
        flyway().target("2").load().migrate();
        try (Connection connection = DriverManager.getConnection(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())) {
            seedV2Data(connection);
        }

        flyway().load().migrate();

        try (Connection connection = DriverManager.getConnection(
                MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())) {
            Map<Long, Long> baselines = new LinkedHashMap<>();
            try (PreparedStatement statement = connection.prepareStatement(
                    "select id, issue_baseline_movement_id from work_order_pause order by id");
                 ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    baselines.put(resultSet.getLong(1), resultSet.getLong(2));
                }
            }
            assertThat(baselines)
                    .containsEntry(1001L, 2001L)
                    .containsEntry(1002L, 0L)
                    .containsEntry(1003L, 0L)
                    .containsEntry(1004L, 2004L)
                    .containsEntry(1005L, 2005L)
                    .containsEntry(1006L, 2006L);
            assertThat(baselines).hasSize(6);

            try (PreparedStatement statement = connection.prepareStatement(
                    "select entered_at, left_at from work_order_status_history "
                            + "where work_order_id = 5001");
                 ResultSet resultSet = statement.executeQuery()) {
                assertThat(resultSet.next()).isTrue();
                assertThat(resultSet.getTimestamp("left_at"))
                        .isEqualTo(resultSet.getTimestamp("entered_at"));
            }
            assertThatThrownBy(() -> {
                try (PreparedStatement insert = connection.prepareStatement(
                        "insert into work_order_status_history "
                                + "(work_order_id, from_status, to_status, entered_at, left_at) "
                                + "values (5001, null, 'assigned', '2026-12-17 05:00:00.000', "
                                + "'2026-12-17 04:59:59.000')")) {
                    insert.executeUpdate();
                }
            }).isInstanceOf(SQLException.class);
        }
    }

    private static FluentConfiguration flyway() {
        return Flyway.configure()
                .dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
                .locations("classpath:db/migration");
    }

    private static void seedV2Data(Connection connection) throws SQLException {
        execute(connection, "insert into workshop (code, name) values ('W1', '一车间')");
        execute(connection, "insert into equipment_type (code, name) values ('air_compressor', '空压机')");
        execute(connection, "insert into fault_type (code, name, aliases, equipment_type, "
                + "default_priority, active) values ('overheat', '排气温度高', '[\"E057\"]', "
                + "'air_compressor', 'urgent', 1)");
        execute(connection, "insert into `user` (id, username, password_hash, display_name, role, "
                + "enabled) values (900, 'tech_migration', 'hash', '迁移维修工', 'technician', 1)");
        execute(connection, "insert into spare_part (id, part_code, name, unit) "
                + "values (4001, 'SP-MIGRATION-1', '迁移备件', '个')");
        for (int index = 1; index <= 6; index++) {
            long equipmentId = 100L + index;
            execute(connection, "insert into equipment (id, asset_code, name, equipment_type, workshop, "
                    + "location, criticality, status, created_at, updated_at) values ("
                    + equipmentId + ", 'MIG-EQ-" + index + "', '迁移设备" + index + "', "
                    + "'air_compressor', 'W1', '站房', 'A', 'running', "
                    + "'2026-12-17 01:00:00.000', '2026-12-17 01:00:00.000')");
            long workOrderId = 5000L + index;
            execute(connection, "insert into work_order (id, order_no, equipment_id, equipment_type, "
                    + "sla_class, source_type, fault_type_code, priority, status, title, description, "
                    + "is_downtime, dedup_key, created_at, updated_at) values ("
                    + workOrderId + ", 'WO-20261217-5" + String.format("%03d", index) + "', "
                    + equipmentId + ", 'air_compressor', 'A', 'manual_report', 'overheat', 'urgent', "
                    + "'paused', '迁移工单', '迁移', 0, '" + equipmentId + ":overheat', "
                    + "'2026-12-17 00:00:00.000', '2026-12-17 00:00:00.000')");
        }
        execute(connection, "insert into work_order_status_history (work_order_id, from_status, "
                + "to_status, entered_at, left_at) values (5001, null, 'paused', "
                + "'2026-12-17 01:00:00.000', '2026-12-17 00:59:00.000')");

        // Case 1: issue happened before pause logically but its created_at is later
        // (lock-wait inverted timestamp). Audit order is issue(2001) then pause(1001).
        insertPause(connection, 1001L, 5001L, "2026-12-17 01:00:04.000", null);
        insertMovement(connection, 2001L, 5001L, "2026-12-17 01:00:05.000");
        insertAudit(connection, "spare_part.issued", 5001L, "{\"movement_id\":2001}");
        insertAudit(connection, "work_order.paused", 5001L, "{\"pause_id\":1001}");

        // Case 2: issue after pause in the same millisecond. Audit order is pause then issue.
        insertPause(connection, 1002L, 5002L, "2026-12-17 02:00:00.000", null);
        insertMovement(connection, 2002L, 5002L, "2026-12-17 02:00:00.000");
        insertAudit(connection, "work_order.paused", 5002L, "{\"pause_id\":1002}");
        insertAudit(connection, "spare_part.issued", 5002L, "{\"movement_id\":2002}");

        // Case 3: no issue history at all.
        insertPause(connection, 1003L, 5003L, "2026-12-17 03:00:00.000", null);
        insertAudit(connection, "work_order.paused", 5003L, "{\"pause_id\":1003}");

        // Case 4: multiple pauses each reconstructed by its own pause audit row.
        insertPause(connection, 1004L, 5004L, "2026-12-17 03:00:00.000", null);
        insertPause(connection, 1005L, 5004L, "2026-12-17 04:00:00.000", null);
        insertMovement(connection, 2004L, 5004L, "2026-12-17 03:00:01.000");
        insertMovement(connection, 2005L, 5004L, "2026-12-17 04:00:00.000");
        insertAudit(connection, "spare_part.issued", 5004L, "{\"movement_id\":2004}");
        insertAudit(connection, "work_order.paused", 5004L, "{\"pause_id\":1004}");
        insertAudit(connection, "spare_part.issued", 5004L, "{\"movement_id\":2005}");
        insertAudit(connection, "work_order.paused", 5004L, "{\"pause_id\":1005}");

        // Case 5: unreliable open pause (no pause audit row / no issue audit row)
        // falls back to the current max issue movement id conservatively.
        insertPause(connection, 1006L, 5005L, "2026-12-17 05:00:00.000", null);
        insertMovement(connection, 2006L, 5005L, "2026-12-17 05:00:01.000");
    }

    private static void insertPause(Connection connection, long id, long workOrderId,
                                    String startedAt, String endedAt) throws SQLException {
        execute(connection, "insert into work_order_pause (id, work_order_id, paused_from_status, "
                + "reason, note, started_at, ended_at, duration_seconds, created_at) values ("
                + id + ", " + workOrderId + ", 'accepted', 'waiting_parts', null, '"
                + startedAt + "', " + (endedAt == null ? "null" : "'" + endedAt + "'")
                + ", null, '" + startedAt + "')");
    }

    private static void insertMovement(Connection connection, long id, long workOrderId,
                                       String createdAt) throws SQLException {
        execute(connection, "insert into stock_movement (id, part_id, work_order_id, reservation_id, "
                + "`type`, quantity, operator_id, note, created_at) values ("
                + id + ", 4001, " + workOrderId + ", null, 'issue', 1.00, 900, null, '"
                + createdAt + "')");
    }

    private static void insertAudit(Connection connection, String action, long workOrderId,
                                    String afterJson) throws SQLException {
        execute(connection, "insert into audit_log (actor_id, actor_role, action, object_type, "
                + "object_id, `before`, `after`, trace_id, ip, created_at) values (null, null, '"
                + action + "', 'work_order', " + workOrderId + ", null, '" + afterJson
                + "', null, null, '2026-12-17 01:00:00.000')");
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.executeUpdate();
        }
    }
}
