package com.equipops.bootstrap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

/**
 * Real MySQL V2/V3 baseline upgrades to the latest migration: historical pause
 * rows are rebuilt from validated audit evidence (lock-wait inverted
 * timestamps, same-millisecond pause-then-issue, no issue history, multiple
 * pauses) with independent conservative-fallback coverage for missing,
 * duplicated and malformed audit IDs in strict mode, and V5 repairs negative
 * status history intervals before adding the check constraint.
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
        resetDatabase();
        flyway().target("2").load().migrate();
        try (Connection connection = connect()) {
            seedReliableV2Data(connection);
        }

        flyway().load().migrate();

        try (Connection connection = connect()) {
            Map<Long, Long> baselines = readBaselines(connection);
            assertThat(baselines)
                    .containsEntry(1001L, 2001L)
                    .containsEntry(1002L, 0L)
                    .containsEntry(1003L, 0L)
                    .containsEntry(1004L, 2004L)
                    .containsEntry(1005L, 2005L);
            assertThat(baselines).hasSize(5);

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

    @Test
    void v2UpgradeWithMissingPauseAuditFallsBackToMaxIssueMovement() throws Exception {
        runFallbackCase(connection -> {
            seedSingleOrderBase(connection, 1);
            insertPause(connection, 1001L, 5001L, "2026-12-17 01:00:04.000", null);
            insertMovement(connection, 2001L, 5001L, "2026-12-17 01:00:05.000");
            insertAudit(connection, "spare_part.issued", 5001L, "{\"movement_id\":2001}");
        }, 1001L, 2001L);
    }

    @Test
    void v2UpgradeWithMissingIssueAuditFallsBackToMaxIssueMovement() throws Exception {
        runFallbackCase(connection -> {
            seedSingleOrderBase(connection, 1);
            insertPause(connection, 1001L, 5001L, "2026-12-17 01:00:00.000", null);
            insertMovement(connection, 2001L, 5001L, "2026-12-17 01:00:01.000");
            insertAudit(connection, "work_order.paused", 5001L, "{\"pause_id\":1001}");
        }, 1001L, 2001L);
    }

    @Test
    void v2UpgradeWithDuplicatePauseAuditFallsBackToMaxIssueMovement() throws Exception {
        runFallbackCase(connection -> {
            seedSingleOrderBase(connection, 1);
            insertPause(connection, 1001L, 5001L, "2026-12-17 01:00:00.000", null);
            insertMovement(connection, 2001L, 5001L, "2026-12-17 01:00:01.000");
            insertAudit(connection, "work_order.paused", 5001L, "{\"pause_id\":1001}");
            insertAudit(connection, "work_order.paused", 5001L, "{\"pause_id\":1001}");
            insertAudit(connection, "spare_part.issued", 5001L, "{\"movement_id\":2001}");
        }, 1001L, 2001L);
    }

    @Test
    void v2UpgradeWithDuplicateIssueAuditFallsBackToMaxIssueMovement() throws Exception {
        runFallbackCase(connection -> {
            seedSingleOrderBase(connection, 1);
            insertPause(connection, 1001L, 5001L, "2026-12-17 01:00:00.000", null);
            insertMovement(connection, 2001L, 5001L, "2026-12-17 01:00:01.000");
            // Pause audit comes first so a wrong "ignore duplicate issue audits and
            // rebuild normally" implementation would derive baseline 0; the correct
            // conservative fallback on duplicate issue evidence yields max issue 2001.
            insertAudit(connection, "work_order.paused", 5001L, "{\"pause_id\":1001}");
            insertAudit(connection, "spare_part.issued", 5001L, "{\"movement_id\":2001}");
            insertAudit(connection, "spare_part.issued", 5001L, "{\"movement_id\":2001}");
        }, 1001L, 2001L);
    }

    @Test
    void v2UpgradeWithAbnormalJsonAuditIdsFallsBackWithoutStrictModeErrors() throws Exception {
        resetDatabase();
        flyway().target("2").load().migrate();
        Map<Long, Long> expected = new LinkedHashMap<>();
        try (Connection connection = connect()) {
            seedBaseReferenceData(connection);
            List<AbnormalAuditCase> cases = List.of(
                    new AbnormalAuditCase(true, AbnormalKind.NULL),
                    new AbnormalAuditCase(true, AbnormalKind.NON_NUMBER_STRING),
                    new AbnormalAuditCase(true, AbnormalKind.NUMERIC_PREFIX_STRING),
                    new AbnormalAuditCase(true, AbnormalKind.FLOAT),
                    new AbnormalAuditCase(true, AbnormalKind.OUT_OF_RANGE),
                    new AbnormalAuditCase(false, AbnormalKind.NULL),
                    new AbnormalAuditCase(false, AbnormalKind.NON_NUMBER_STRING),
                    new AbnormalAuditCase(false, AbnormalKind.NUMERIC_PREFIX_STRING),
                    new AbnormalAuditCase(false, AbnormalKind.FLOAT),
                    new AbnormalAuditCase(false, AbnormalKind.OUT_OF_RANGE));
            int index = 0;
            for (AbnormalAuditCase auditCase : cases) {
                index++;
                long equipmentId = 100L + index;
                long workOrderId = 5000L + index;
                long pauseId = 1000L + index;
                long movementId = 2000L + index;
                insertEquipment(connection, equipmentId, index);
                insertPausedOrder(connection, workOrderId, equipmentId, index);
                insertPause(connection, pauseId, workOrderId, "2026-12-17 01:00:00.000", null);
                insertMovement(connection, movementId, workOrderId, "2026-12-17 01:00:01.000");
                if (auditCase.pauseSide()) {
                    insertAudit(connection, "work_order.paused", workOrderId,
                            "{\"pause_id\":" + abnormalJsonValue(auditCase.kind(), pauseId) + "}");
                    insertAudit(connection, "spare_part.issued", workOrderId,
                            "{\"movement_id\":" + movementId + "}");
                } else {
                    insertAudit(connection, "work_order.paused", workOrderId,
                            "{\"pause_id\":" + pauseId + "}");
                    insertAudit(connection, "spare_part.issued", workOrderId,
                            "{\"movement_id\":" + abnormalJsonValue(auditCase.kind(), movementId) + "}");
                }
                expected.put(pauseId, movementId);
            }
        }

        flyway().load().migrate();

        try (Connection connection = connect()) {
            assertThat(readBaselines(connection)).isEqualTo(expected);
        }
    }

    @Test
    void v3DatabaseUpgradeRebuildsPauseBaselineFromAuditEvidence() throws Exception {
        resetDatabase();
        flyway().target("3").load().migrate();
        try (Connection connection = connect()) {
            seedBaseReferenceData(connection);
            insertEquipment(connection, 101L, 1);
            insertPausedOrder(connection, 5001L, 101L, 1);
            insertPause(connection, 1001L, 5001L, "2026-12-17 01:00:04.000", null);
            insertMovement(connection, 2001L, 5001L, "2026-12-17 01:00:05.000");
            insertAudit(connection, "spare_part.issued", 5001L, "{\"movement_id\":2001}");
            insertAudit(connection, "work_order.paused", 5001L, "{\"pause_id\":1001}");
            // V3 timestamp backfill saw movement.created_at after pause.started_at
            // and therefore left the baseline at 0; V4 must rebuild it to 2001.
            try (PreparedStatement update = connection.prepareStatement(
                    "update work_order_pause set issue_baseline_movement_id = 0 where id = 1001")) {
                update.executeUpdate();
            }
        }

        flyway().load().migrate();

        try (Connection connection = connect()) {
            assertThat(readBaselines(connection)).containsEntry(1001L, 2001L);
        }
    }

    private static String abnormalJsonValue(AbnormalKind kind, long matchingId) {
        return switch (kind) {
            case NULL -> "null";
            case NON_NUMBER_STRING -> "\"not-a-number\"";
            case NUMERIC_PREFIX_STRING -> "\"" + matchingId + "abc\"";
            case FLOAT -> matchingId + ".5";
            case OUT_OF_RANGE -> "99999999999999999999";
        };
    }

    private void runFallbackCase(SqlSeed seed, long pauseId, long expectedBaseline) throws Exception {
        resetDatabase();
        flyway().target("2").load().migrate();
        try (Connection connection = connect()) {
            seedBaseReferenceData(connection);
            seed.seed(connection);
        }
        flyway().load().migrate();
        try (Connection connection = connect()) {
            assertThat(readBaselines(connection)).containsEntry(pauseId, expectedBaseline);
        }
    }

    @FunctionalInterface
    private interface SqlSeed {
        void seed(Connection connection) throws SQLException;
    }

    private enum AbnormalKind {
        NULL,
        NON_NUMBER_STRING,
        NUMERIC_PREFIX_STRING,
        FLOAT,
        OUT_OF_RANGE
    }

    private record AbnormalAuditCase(boolean pauseSide, AbnormalKind kind) {
    }

    private static Connection connect() throws SQLException {
        return DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
    }

    private static Map<Long, Long> readBaselines(Connection connection) throws SQLException {
        Map<Long, Long> baselines = new LinkedHashMap<>();
        try (PreparedStatement statement = connection.prepareStatement(
                "select id, issue_baseline_movement_id from work_order_pause order by id");
             ResultSet resultSet = statement.executeQuery()) {
            while (resultSet.next()) {
                baselines.put(resultSet.getLong(1), resultSet.getLong(2));
            }
        }
        return baselines;
    }

    private static void resetDatabase() throws SQLException {
        try (Connection connection = connect(); Statement statement = connection.createStatement()) {
            statement.execute("set foreign_key_checks = 0");
            List<String> tables = new ArrayList<>();
            try (ResultSet resultSet = statement.executeQuery(
                    "select table_name from information_schema.tables where table_schema = database()")) {
                while (resultSet.next()) {
                    tables.add(resultSet.getString(1));
                }
            }
            for (String table : tables) {
                statement.execute("drop table if exists `" + table.replace("`", "``") + "`");
            }
            statement.execute("set foreign_key_checks = 1");
        }
    }

    private static FluentConfiguration flyway() {
        return Flyway.configure()
                .dataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword())
                .locations("classpath:db/migration");
    }

    private static void seedBaseReferenceData(Connection connection) throws SQLException {
        execute(connection, "insert into workshop (code, name) values ('W1', '一车间')");
        execute(connection, "insert into equipment_type (code, name) values ('air_compressor', '空压机')");
        execute(connection, "insert into fault_type (code, name, aliases, equipment_type, "
                + "default_priority, active) values ('overheat', '排气温度高', '[\"E057\"]', "
                + "'air_compressor', 'urgent', 1)");
        execute(connection, "insert into `user` (id, username, password_hash, display_name, role, "
                + "enabled) values (900, 'tech_migration', 'hash', '迁移维修工', 'technician', 1)");
        execute(connection, "insert into spare_part (id, part_code, name, unit) "
                + "values (4001, 'SP-MIGRATION-1', '迁移备件', '个')");
    }

    private static void seedSingleOrderBase(Connection connection, int index) throws SQLException {
        long equipmentId = 100L + index;
        long workOrderId = 5000L + index;
        insertEquipment(connection, equipmentId, index);
        insertPausedOrder(connection, workOrderId, equipmentId, index);
    }

    private static void seedReliableV2Data(Connection connection) throws SQLException {
        seedBaseReferenceData(connection);
        for (int index = 1; index <= 5; index++) {
            long equipmentId = 100L + index;
            insertEquipment(connection, equipmentId, index);
            insertPausedOrder(connection, 5000L + index, equipmentId, index);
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
    }

    private static void insertEquipment(Connection connection, long equipmentId, int index)
            throws SQLException {
        execute(connection, "insert into equipment (id, asset_code, name, equipment_type, workshop, "
                + "location, criticality, status, created_at, updated_at) values ("
                + equipmentId + ", 'MIG-EQ-" + index + "', '迁移设备" + index + "', "
                + "'air_compressor', 'W1', '站房', 'A', 'running', "
                + "'2026-12-17 01:00:00.000', '2026-12-17 01:00:00.000')");
    }

    private static void insertPausedOrder(Connection connection, long workOrderId,
                                          long equipmentId, int index) throws SQLException {
        execute(connection, "insert into work_order (id, order_no, equipment_id, equipment_type, "
                + "sla_class, source_type, fault_type_code, priority, status, title, description, "
                + "is_downtime, dedup_key, created_at, updated_at) values ("
                + workOrderId + ", 'WO-20261217-5" + String.format("%03d", index) + "', "
                + equipmentId + ", 'air_compressor', 'A', 'manual_report', 'overheat', 'urgent', "
                + "'paused', '迁移工单', '迁移', 0, '" + equipmentId + ":overheat', "
                + "'2026-12-17 00:00:00.000', '2026-12-17 00:00:00.000')");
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
        try (PreparedStatement statement = connection.prepareStatement(
                "insert into audit_log (actor_id, actor_role, action, object_type, object_id, "
                        + "`before`, `after`, trace_id, ip, created_at) values "
                        + "(null, null, ?, 'work_order', ?, null, ?, null, null, "
                        + "'2026-12-17 01:00:00.000')")) {
            statement.setString(1, action);
            statement.setLong(2, workOrderId);
            statement.setString(3, afterJson);
            statement.executeUpdate();
        }
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.executeUpdate();
        }
    }
}
