package com.equipops.bootstrap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import tools.jackson.databind.json.JsonMapper;

@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "JWT_SECRET=test-core-db-jwt-secret-at-least-32-bytes")
class CoreDatabaseIntegrationTest {

    private static final List<String> CORE_TABLES = List.of(
            "workshop", "equipment_type", "fault_type", "user", "equipment", "qr_token",
            "equipment_event", "work_order", "work_order_source_event", "work_order_status_history",
            "work_order_pause", "repair_cycle", "repair_record", "acceptance_record",
            "work_order_no_seq", "safety_permit", "safety_permit_check", "spare_part",
            "spare_part_reservation", "stock_movement", "downtime", "downtime_work_order",
            "idempotency_record", "audit_log");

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
    private JsonMapper jsonMapper;

    @Test
    void runsFlywayMigrationsAndCreates24CoreTables() throws Exception {
        try (Connection connection = dataSource.getConnection()) {
            assertThat(connection.isValid(2)).isTrue();
        }

        Integer appliedV0 = jdbcTemplate.queryForObject(
                "select count(*) from flyway_schema_history where version = '0' and success = 1", Integer.class);
        Integer appliedV1 = jdbcTemplate.queryForObject(
                "select count(*) from flyway_schema_history where version = '1' and success = 1", Integer.class);
        assertThat(appliedV0).isEqualTo(1);
        assertThat(appliedV1).isEqualTo(1);

        List<String> present = jdbcTemplate.queryForList(
                "select table_name from information_schema.tables where table_schema = database()", String.class);
        assertThat(present).containsAll(CORE_TABLES);
        assertThat(CORE_TABLES).doesNotContainAnyElementsOf(List.of(
                "attachment", "work_order_transfer", "work_order_correction",
                "notification", "agent_run", "agent_review", "agent_review_history"));
        assertThat(present).doesNotContain(
                "attachment", "work_order_transfer", "work_order_correction",
                "notification", "agent_run", "agent_review", "agent_review_history");
    }

    @Test
    void rejectsCheckAndUniqueConstraintViolations() throws Exception {
        try (Connection connection = dataSource.getConnection()) {
            assertThat(connection.isValid(2)).isTrue();
        }
        DatabaseSeeder.seed(dataSource, "DemoPass123");

        assertThatThrownBy(() -> jdbcTemplate.update(
                "insert into spare_part (part_code, name, unit, on_hand_quantity, reserved_quantity) "
                        + "values ('SP-CONSTRAINT-CHECK', 'x', '个', 1, 2)"))
                .isInstanceOf(Exception.class);

        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                try (PreparedStatement insert = connection.prepareStatement(
                        "insert into `user` (username, password_hash, display_name, role, enabled) "
                                + "values ('constraint_user', '$2a$10$notarealhash', 'x', 'technician', 1)")) {
                    insert.executeUpdate();
                }
                try (PreparedStatement duplicate = connection.prepareStatement(
                        "insert into `user` (username, password_hash, display_name, role, enabled) "
                                + "values ('constraint_user', '$2a$10$notarealhash', 'x', 'technician', 1)")) {
                    assertThatThrownBy(duplicate::executeUpdate).isInstanceOf(SQLException.class);
                }
                try (Statement statement = connection.createStatement()) {
                    assertThatCode(() -> statement.executeUpdate(
                            "insert into work_order (order_no, equipment_id, equipment_type, sla_class, "
                                    + "source_type, fault_type_code, priority, status, title, dedup_key) "
                                    + "select 'WO-CHECK-0002', id, 'air_compressor', 'A', 'manual_report', "
                                    + "'overheat', 'urgent', 'pending_dispatch', 'dup', 'dup-key' "
                                    + "from equipment where asset_code = 'CP-01-001'"))
                            .doesNotThrowAnyException();
                    assertThatThrownBy(() -> statement.executeUpdate(
                            "insert into work_order (order_no, equipment_id, equipment_type, sla_class, "
                                    + "source_type, fault_type_code, priority, status, title, dedup_key) "
                                    + "select 'WO-CHECK-0003', id, 'air_compressor', 'A', 'manual_report', "
                                    + "'overheat', 'urgent', 'pending_dispatch', 'dup', 'dup-key' "
                                    + "from equipment where asset_code = 'CP-01-001'"))
                            .isInstanceOf(SQLException.class);
                }
            } finally {
                connection.rollback();
            }
        }
    }

    @Test
    void baseSeedIsIdempotentAndSeedsOpeningStockThroughReceiveMovement() throws Exception {
        DatabaseSeeder.seed(dataSource, "DemoPass123");
        DatabaseSeeder.seed(dataSource, "DemoPass123");
        DatabaseSeeder.seed(dataSource, "DemoPass123");

        assertThat(count("workshop")).isEqualTo(3);
        assertThat(count("equipment_type")).isEqualTo(1);
        assertThat(count("fault_type")).isEqualTo(6);
        assertThat(count("`user`")).isEqualTo(4);
        assertThat(count("equipment")).isEqualTo(12);
        assertThat(count("qr_token")).isEqualTo(12);
        assertThat(count("spare_part")).isEqualTo(2);
        assertThat(count("stock_movement")).isEqualTo(1);
        assertThat(count("audit_log")).isEqualTo(1);

        String hash = jdbcTemplate.queryForObject(
                "select password_hash from `user` where username = 'operator1'", String.class);
        assertThat(new BCryptPasswordEncoder().matches("DemoPass123", hash)).isTrue();
        Integer tokensContainingAssetCode = jdbcTemplate.queryForObject(
                "select count(*) from qr_token q join equipment e on e.id = q.equipment_id "
                        + "where q.status = 'active' and q.token like concat('%', e.asset_code, '%')", Integer.class);
        assertThat(tokensContainingAssetCode).isZero();

        long storekeeperId = jdbcTemplate.queryForObject(
                "select id from `user` where username = 'storekeeper1'", Long.class);
        long oilPartId = jdbcTemplate.queryForObject(
                "select id from spare_part where part_code = 'SP-OIL-001'", Long.class);
        long filterPartId = jdbcTemplate.queryForObject(
                "select id from spare_part where part_code = 'SP-FILTER-001'", Long.class);

        Map<String, Object> movement = jdbcTemplate.queryForMap(
                "select m.*, p.part_code from stock_movement m "
                        + "join spare_part p on p.id = m.part_id");
        long movementId = ((Number) movement.get("id")).longValue();
        assertThat(movement.get("part_code")).isEqualTo("SP-OIL-001");
        assertThat(((Number) movement.get("part_id")).longValue()).isEqualTo(oilPartId);
        assertThat(movement.get("work_order_id")).isNull();
        assertThat(movement.get("reservation_id")).isNull();
        assertThat(movement.get("type")).isEqualTo("receive");
        assertThat((BigDecimal) movement.get("quantity")).isEqualByComparingTo("3.00");
        assertThat(((Number) movement.get("operator_id")).longValue()).isEqualTo(storekeeperId);
        assertThat(movement.get("note")).isEqualTo("期初库存");
        assertThat(movement.get("created_at")).isNotNull();

        Map<String, Object> oilPart = jdbcTemplate.queryForMap(
                "select * from spare_part where id = ?", oilPartId);
        assertThat((BigDecimal) oilPart.get("on_hand_quantity")).isEqualByComparingTo("3.00");
        assertThat((BigDecimal) oilPart.get("reserved_quantity")).isEqualByComparingTo("0.00");
        assertThat((BigDecimal) oilPart.get("available_quantity")).isEqualByComparingTo("3.00");
        assertThat((BigDecimal) oilPart.get("issued_quantity")).isEqualByComparingTo("0.00");
        assertThat((BigDecimal) oilPart.get("returned_quantity")).isEqualByComparingTo("0.00");
        Map<String, Object> filterPart = jdbcTemplate.queryForMap(
                "select * from spare_part where id = ?", filterPartId);
        assertThat((BigDecimal) filterPart.get("on_hand_quantity")).isEqualByComparingTo("0.00");
        assertThat((BigDecimal) filterPart.get("reserved_quantity")).isEqualByComparingTo("0.00");
        assertThat((BigDecimal) filterPart.get("available_quantity")).isEqualByComparingTo("0.00");
        assertThat((BigDecimal) filterPart.get("issued_quantity")).isEqualByComparingTo("0.00");
        assertThat((BigDecimal) filterPart.get("returned_quantity")).isEqualByComparingTo("0.00");
        Integer filterMovements = jdbcTemplate.queryForObject(
                "select count(*) from stock_movement where part_id = ?", Integer.class, filterPartId);
        assertThat(filterMovements).isZero();

        assertThat(count("stock_movement")).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from stock_movement where part_id = ? and `type` = 'receive' "
                        + "and quantity = 3.00 and note = '期初库存'", Integer.class, oilPartId)).isEqualTo(1);
        assertThat(filterMovements).isZero();

        Map<String, Object> audit = jdbcTemplate.queryForMap("select * from audit_log");
        assertThat(audit.get("action")).isEqualTo("spare_part.received");
        assertThat(((Number) audit.get("actor_id")).longValue()).isEqualTo(storekeeperId);
        assertThat(audit.get("actor_role")).isEqualTo("storekeeper");
        assertThat(audit.get("object_type")).isEqualTo("spare_part");
        assertThat(((Number) audit.get("object_id")).longValue()).isEqualTo(oilPartId);
        assertThat(audit.get("trace_id")).isNull();
        assertThat(audit.get("ip")).isNull();
        Map<String, Object> before = parseJson(audit.get("before"));
        Map<String, Object> after = parseJson(audit.get("after"));
        assertThat(before).containsEntry("on_hand_quantity", "0.00")
                .containsEntry("available_quantity", "0.00");
        assertThat(((Number) after.get("part_id")).longValue()).isEqualTo(oilPartId);
        assertThat(((Number) after.get("movement_id")).longValue()).isEqualTo(movementId);
        assertThat(after)
                .containsEntry("quantity", "3.00")
                .containsEntry("note", "期初库存")
                .containsEntry("on_hand_quantity", "3.00")
                .containsEntry("reserved_quantity", "0.00")
                .containsEntry("available_quantity", "3.00");
    }

    @Test
    void baseSeedUsesIndependentReadCommittedTransactionDespiteStaleRepeatableReadSnapshot() throws Exception {
        jdbcTemplate.update("delete from stock_movement");
        jdbcTemplate.update("delete from spare_part_reservation");
        jdbcTemplate.update("delete from audit_log");
        jdbcTemplate.update("update spare_part set on_hand_quantity = 0, reserved_quantity = 0, "
                + "issued_quantity = 0, returned_quantity = 0");

        try (Connection snapshotConnection = dataSource.getConnection()) {
            snapshotConnection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            snapshotConnection.setAutoCommit(false);
            try (Statement statement = snapshotConnection.createStatement();
                 var resultSet = statement.executeQuery("select count(*) from stock_movement")) {
                assertThat(resultSet.next()).isTrue();
                assertThat(resultSet.getInt(1)).isZero();
            }

            try (Connection seedConnection = dataSource.getConnection()) {
                DatabaseSeeder.seed(seedConnection, "DemoPass123");
            }

            try (Statement statement = snapshotConnection.createStatement();
                 var resultSet = statement.executeQuery("select count(*) from stock_movement")) {
                assertThat(resultSet.next()).isTrue();
                assertThat(resultSet.getInt(1)).as("connection B keeps its old RR snapshot").isZero();
            }

            DatabaseSeeder.seed(dataSource, "DemoPass123");

            long oilId = jdbcTemplate.queryForObject(
                    "select id from spare_part where part_code = 'SP-OIL-001'", Long.class);
            long filterId = jdbcTemplate.queryForObject(
                    "select id from spare_part where part_code = 'SP-FILTER-001'", Long.class);
            assertThat((BigDecimal) jdbcTemplate.queryForObject(
                    "select on_hand_quantity from spare_part where id = ?", BigDecimal.class, oilId))
                    .isEqualByComparingTo("3.00");
            assertThat((BigDecimal) jdbcTemplate.queryForObject(
                    "select reserved_quantity from spare_part where id = ?", BigDecimal.class, oilId))
                    .isEqualByComparingTo("0.00");
            assertThat(count("stock_movement")).isEqualTo(1);
            assertThat(jdbcTemplate.queryForObject(
                    "select count(*) from stock_movement where part_id = ? and `type` = 'receive' "
                            + "and quantity = 3.00 and note = '期初库存'", Integer.class, oilId)).isEqualTo(1);
            assertThat(jdbcTemplate.queryForObject(
                    "select count(*) from stock_movement where part_id = ?", Integer.class, filterId)).isZero();
            assertThat(count("audit_log")).isEqualTo(1);
            assertThat(jdbcTemplate.queryForObject(
                    "select count(*) from audit_log where action = 'spare_part.received' "
                            + "and object_id = ?", Integer.class, oilId)).isEqualTo(1);
            snapshotConnection.rollback();
        }
    }

    @Test
    void openingStockSeedRejectsMismatchedOrUnverifiedExistingOpeningRows() throws Exception {
        DatabaseSeeder.seed(dataSource, "DemoPass123");
        try {
            jdbcTemplate.update("update stock_movement set quantity = 2.00 where note = '期初库存'");
            assertThatThrownBy(() -> DatabaseSeeder.seed(dataSource, "DemoPass123"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("期初库存流水");
        } finally {
            jdbcTemplate.update("delete from stock_movement");
            jdbcTemplate.update("delete from audit_log");
            jdbcTemplate.update("update spare_part set on_hand_quantity = 0, reserved_quantity = 0, "
                    + "issued_quantity = 0, returned_quantity = 0");
        }
        DatabaseSeeder.seed(dataSource, "DemoPass123");
        try {
            jdbcTemplate.update("delete from audit_log where action = 'spare_part.received'");
            assertThatThrownBy(() -> DatabaseSeeder.seed(dataSource, "DemoPass123"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("期初库存审计");
        } finally {
            jdbcTemplate.update("delete from stock_movement");
            jdbcTemplate.update("delete from audit_log");
            jdbcTemplate.update("update spare_part set on_hand_quantity = 0, reserved_quantity = 0, "
                    + "issued_quantity = 0, returned_quantity = 0");
        }
        DatabaseSeeder.seed(dataSource, "DemoPass123");
        assertThat(count("stock_movement")).isEqualTo(1);
        assertThat(count("audit_log")).isEqualTo(1);
    }

    @Test
    void rejectsReservationQuantityCheckConstraints() throws Exception {
        DatabaseSeeder.seed(dataSource, "DemoPass123");
        long oilId = jdbcTemplate.queryForObject(
                "select id from spare_part where part_code = 'SP-OIL-001'", Long.class);
        long operatorId = jdbcTemplate.queryForObject(
                "select id from `user` where username = 'operator1'", Long.class);
        jdbcTemplate.update("insert into work_order "
                + "(order_no, equipment_id, equipment_type, sla_class, source_type, fault_type_code, "
                + "priority, status, title, dedup_key) "
                + "select 'WO-CHECK-RES-0001', id, 'air_compressor', 'A', 'manual_report', "
                + "'overheat', 'urgent', 'pending_dispatch', 'check', 'check-res-0001' "
                + "from equipment where asset_code = 'CP-01-001'");
        Long workOrderId = jdbcTemplate.queryForObject(
                "select id from work_order where order_no = 'WO-CHECK-RES-0001'", Long.class);
        try {
            assertThatThrownBy(() -> jdbcTemplate.update(
                    "insert into spare_part_reservation "
                            + "(work_order_id, part_id, quantity, issued_quantity, released_quantity, "
                            + "returned_quantity, status, created_by) "
                            + "values (?, ?, 2.00, 0.50, 0.00, 1.00, 'partially_issued', ?)",
                    workOrderId, oilId, operatorId))
                    .isInstanceOf(Exception.class);
            assertThatThrownBy(() -> jdbcTemplate.update(
                    "insert into spare_part_reservation "
                            + "(work_order_id, part_id, quantity, issued_quantity, released_quantity, "
                            + "returned_quantity, status, created_by) "
                            + "values (?, ?, 1.00, 0.60, 0.50, 0.00, 'partially_issued', ?)",
                    workOrderId, oilId, operatorId))
                    .isInstanceOf(Exception.class);
            assertThat(jdbcTemplate.queryForObject(
                    "select count(*) from spare_part_reservation where work_order_id = ?",
                    Integer.class, workOrderId)).isZero();
        } finally {
            jdbcTemplate.update("delete from work_order where id = ?", workOrderId);
        }
    }

    private Integer count(String table) {
        return jdbcTemplate.queryForObject("select count(*) from " + table, Integer.class);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseJson(Object raw) {
        String text = raw instanceof byte[] bytes
                ? new String(bytes, java.nio.charset.StandardCharsets.UTF_8)
                : String.valueOf(raw);
        return jsonMapper.readValue(text, Map.class);
    }
}
