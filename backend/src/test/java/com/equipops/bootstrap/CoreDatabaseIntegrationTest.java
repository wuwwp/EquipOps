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

import com.equipops.testsupport.TestValues;
import com.equipops.testsupport.JsonAssertions;
import com.equipops.testsupport.JdbcRowAssertions;

import tools.jackson.databind.json.JsonMapper;

@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = "JWT_SECRET=test-core-db-jwt-secret-at-least-32-bytes")
class CoreDatabaseIntegrationTest {

    private static final String PASSWORD = "DemoPass123";
    private static final String CONSTRAINT_USER_SQL =
            "insert into `user` (username, password_hash, display_name, role, enabled) "
                    + "values ('constraint_user', '$2a$10$notarealhash', 'x', 'technician', 1)";
    private static final List<String> CORE_TABLES = List.of(
            "workshop", "equipment_type", "fault_type", "user", "equipment", "qr_token",
            "equipment_event", "work_order", "work_order_source_event", "work_order_status_history",
            "work_order_pause", "repair_cycle", "repair_record", "acceptance_record",
            "work_order_no_seq", "safety_permit", "safety_permit_check", "spare_part",
            "spare_part_reservation", "stock_movement", "downtime", "downtime_work_order",
            "idempotency_record", "audit_log", "alarm_episode", "work_order_pause_part", "agent_run");
    private static final List<String> DEFERRED_TABLES = List.of(
            "attachment", "work_order_transfer", "work_order_correction",
            "notification", "agent_review", "agent_review_history");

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
    void runsFlywayMigrationsAndCreatesCoreTables() throws Exception {
        try (Connection connection = dataSource.getConnection()) {
            assertThat(connection.isValid(2)).isTrue();
        }
        assertThat(scalarCount(
                "select count(*) from flyway_schema_history where version = '0' and success = 1")).isEqualTo(1);
        assertThat(scalarCount(
                "select count(*) from flyway_schema_history where version = '1' and success = 1")).isEqualTo(1);
        List<String> present = jdbcTemplate.queryForList(
                "select table_name from information_schema.tables where table_schema = database()", String.class);
        assertThat(present).containsAll(CORE_TABLES);
        assertThat(CORE_TABLES).doesNotContainAnyElementsOf(DEFERRED_TABLES);
        assertThat(present).doesNotContain(DEFERRED_TABLES.toArray(String[]::new));
    }

    @Test
    void rejectsCheckAndUniqueConstraintViolations() throws Exception {
        try (Connection connection = dataSource.getConnection()) {
            assertThat(connection.isValid(2)).isTrue();
        }
        seed();
        assertThatThrownBy(() -> jdbcTemplate.update(
                "insert into spare_part (part_code, name, unit, on_hand_quantity, reserved_quantity) "
                        + "values ('SP-CONSTRAINT-CHECK', 'x', '个', 1, 2)"))
                .isInstanceOf(Exception.class);

        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                try (PreparedStatement insert = connection.prepareStatement(CONSTRAINT_USER_SQL)) {
                    insert.executeUpdate();
                }
                try (PreparedStatement duplicate = connection.prepareStatement(CONSTRAINT_USER_SQL)) {
                    assertThatThrownBy(duplicate::executeUpdate).isInstanceOf(SQLException.class);
                }
                try (Statement statement = connection.createStatement()) {
                    assertThatCode(() -> insertConstraintWorkOrder(statement, "WO-CHECK-0002"))
                            .doesNotThrowAnyException();
                    assertThatThrownBy(() -> insertConstraintWorkOrder(statement, "WO-CHECK-0003"))
                            .isInstanceOf(SQLException.class);
                }
            } finally {
                connection.rollback();
            }
        }
    }

    @Test
    void baseSeedIsIdempotentAndSeedsOpeningStockThroughReceiveMovement() throws Exception {
        seed();
        seed();
        seed();
        assertCounts("workshop", 3, "equipment_type", 1, "fault_type", 6, "`user`", 4, "equipment", 12,
                "qr_token", 12, "spare_part", 2, "stock_movement", 1, "audit_log", 1);
        String hash = jdbcTemplate.queryForObject(
                "select password_hash from `user` where username = 'operator1'", String.class);
        assertThat(new BCryptPasswordEncoder().matches(PASSWORD, hash)).isTrue();
        assertThat(scalarCount("select count(*) from qr_token q join equipment e on e.id = q.equipment_id "
                + "where q.status = 'active' and q.token like concat('%', e.asset_code, '%')")).isZero();
        long storekeeperId = userId("storekeeper1");
        long oilPartId = partId("SP-OIL-001");
        long filterPartId = partId("SP-FILTER-001");
        Map<String, Object> movement = jdbcTemplate.queryForMap(
                "select m.*, p.part_code from stock_movement m "
                        + "join spare_part p on p.id = m.part_id");
        long movementId = JdbcRowAssertions.longValue(movement, "id");
        JdbcRowAssertions.assertFields(movement, "part_code", "SP-OIL-001", "type", "receive", "note", "期初库存");
        assertThat(JdbcRowAssertions.longValue(movement, "part_id")).isEqualTo(oilPartId);
        assertThat(movement).containsEntry("work_order_id", null);
        assertThat(movement).containsEntry("reservation_id", null);
        assertDecimal(movement.get("quantity"), "3.00");
        assertThat(JdbcRowAssertions.longValue(movement, "operator_id")).isEqualTo(storekeeperId);
        assertThat(movement.get("created_at")).isNotNull();

        Map<String, Object> oilPart = jdbcTemplate.queryForMap(
                "select * from spare_part where id = ?", oilPartId);
        assertDecimals(oilPart, "on_hand_quantity", "3.00", "reserved_quantity", "0.00",
                "available_quantity", "3.00", "issued_quantity", "0.00", "returned_quantity", "0.00");
        Map<String, Object> filterPart = jdbcTemplate.queryForMap(
                "select * from spare_part where id = ?", filterPartId);
        assertDecimals(filterPart, "on_hand_quantity", "0.00", "reserved_quantity", "0.00",
                "available_quantity", "0.00", "issued_quantity", "0.00", "returned_quantity", "0.00");
        Integer filterMovements = jdbcTemplate.queryForObject(
                "select count(*) from stock_movement where part_id = ?", Integer.class, filterPartId);
        assertThat(filterMovements).isZero();

        assertThat(count("stock_movement")).isEqualTo(1);
        assertThat(scalarCount("select count(*) from stock_movement where part_id = ? and `type` = 'receive' "
                + "and quantity = 3.00 and note = '期初库存'", oilPartId)).isEqualTo(1);
        assertThat(filterMovements).isZero();

        Map<String, Object> audit = jdbcTemplate.queryForMap("select * from audit_log");
        JdbcRowAssertions.assertFields(audit, "action", "spare_part.received", "actor_role", "storekeeper",
                "object_type", "spare_part");
        assertThat(JdbcRowAssertions.longValue(audit, "actor_id")).isEqualTo(storekeeperId);
        assertThat(JdbcRowAssertions.longValue(audit, "object_id")).isEqualTo(oilPartId);
        assertThat(audit).containsEntry("trace_id", null);
        assertThat(audit).containsEntry("ip", null);
        Map<String, Object> before = parseJson(audit.get("before"));
        Map<String, Object> after = parseJson(audit.get("after"));
        JsonAssertions.assertFields(before, "on_hand_quantity", "0.00", "available_quantity", "0.00");
        assertThat(JsonAssertions.longValue(after, "part_id")).isEqualTo(oilPartId);
        assertThat(JsonAssertions.longValue(after, "movement_id")).isEqualTo(movementId);
        JsonAssertions.assertFields(after, "quantity", "3.00", "note", "期初库存", "on_hand_quantity", "3.00",
                "reserved_quantity", "0.00", "available_quantity", "3.00");
    }

    @Test
    void baseSeedUsesIndependentReadCommittedTransactionDespiteStaleRepeatableReadSnapshot() throws Exception {
        resetOpeningStock();
        jdbcTemplate.update("delete from spare_part_reservation");
        try (Connection snapshotConnection = dataSource.getConnection()) {
            snapshotConnection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            snapshotConnection.setAutoCommit(false);
            try (Statement statement = snapshotConnection.createStatement();
                 var resultSet = statement.executeQuery("select count(*) from stock_movement")) {
                assertThat(resultSet.next()).isTrue();
                assertThat(resultSet.getInt(1)).isZero();
            }

            try (Connection seedConnection = dataSource.getConnection()) {
                DatabaseSeeder.seed(seedConnection, PASSWORD);
            }

            try (Statement statement = snapshotConnection.createStatement();
                 var resultSet = statement.executeQuery("select count(*) from stock_movement")) {
                assertThat(resultSet.next()).isTrue();
                assertThat(resultSet.getInt(1)).as("connection B keeps its old RR snapshot").isZero();
            }
            seed();
            long oilId = partId("SP-OIL-001");
            long filterId = partId("SP-FILTER-001");
            assertDecimal(jdbcTemplate.queryForObject(
                    "select on_hand_quantity from spare_part where id = ?", BigDecimal.class, oilId), "3.00");
            assertDecimal(jdbcTemplate.queryForObject(
                    "select reserved_quantity from spare_part where id = ?", BigDecimal.class, oilId), "0.00");
            assertThat(count("stock_movement")).isEqualTo(1);
            assertThat(scalarCount("select count(*) from stock_movement where part_id = ? and `type` = 'receive' "
                    + "and quantity = 3.00 and note = '期初库存'", oilId)).isEqualTo(1);
            assertThat(scalarCount("select count(*) from stock_movement where part_id = ?", filterId)).isZero();
            assertThat(count("audit_log")).isEqualTo(1);
            assertThat(scalarCount(
                    "select count(*) from audit_log where action = 'spare_part.received' and object_id = ?",
                    oilId)).isEqualTo(1);
            snapshotConnection.rollback();
        }
    }

    @Test
    void openingStockSeedRejectsMismatchedOrUnverifiedExistingOpeningRows() throws Exception {
        seed();
        try {
            jdbcTemplate.update("update stock_movement set quantity = 2.00 where note = '期初库存'");
            assertThatThrownBy(this::seed)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("期初库存流水");
        } finally {
            resetOpeningStock();
        }
        seed();
        try {
            jdbcTemplate.update("delete from audit_log where action = 'spare_part.received'");
            assertThatThrownBy(this::seed)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("期初库存审计");
        } finally {
            resetOpeningStock();
        }
        seed();
        assertThat(count("stock_movement")).isEqualTo(1);
        assertThat(count("audit_log")).isEqualTo(1);
    }

    @Test
    void rejectsReservationQuantityCheckConstraints() throws Exception {
        seed();
        long oilId = partId("SP-OIL-001");
        long operatorId = userId("operator1");
        jdbcTemplate.update("insert into work_order "
                + "(order_no, equipment_id, equipment_type, sla_class, source_type, fault_type_code, "
                + "priority, status, title, dedup_key) "
                + "select 'WO-CHECK-RES-0001', id, 'air_compressor', 'A', 'manual_report', "
                + "'overheat', 'urgent', 'pending_dispatch', 'check', 'check-res-0001' "
                + "from equipment where asset_code = 'CP-01-001'");
        Long workOrderId = jdbcTemplate.queryForObject(
                "select id from work_order where order_no = 'WO-CHECK-RES-0001'", Long.class);
        try {
            assertReservationRejected(workOrderId, oilId, operatorId,
                    "2.00, 0.50, 0.00, 1.00, 'partially_issued'");
            assertReservationRejected(workOrderId, oilId, operatorId,
                    "1.00, 0.60, 0.50, 0.00, 'partially_issued'");
            assertThat(scalarCount("select count(*) from spare_part_reservation where work_order_id = ?",
                    workOrderId)).isZero();
        } finally {
            jdbcTemplate.update("delete from work_order where id = ?", workOrderId);
        }
    }

    private static void insertConstraintWorkOrder(Statement statement, String orderNo) throws SQLException {
        statement.executeUpdate("insert into work_order (order_no, equipment_id, equipment_type, sla_class, "
                + "source_type, fault_type_code, priority, status, title, dedup_key) "
                + "select '" + orderNo + "', id, 'air_compressor', 'A', 'manual_report', "
                + "'overheat', 'urgent', 'pending_dispatch', 'dup', 'dup-key' "
                + "from equipment where asset_code = 'CP-01-001'");
    }

    private void assertReservationRejected(long workOrderId, long oilId, long operatorId, String values) {
        assertThatThrownBy(() -> jdbcTemplate.update(
                "insert into spare_part_reservation "
                        + "(work_order_id, part_id, quantity, issued_quantity, released_quantity, "
                        + "returned_quantity, status, created_by) "
                        + "values (?, ?, " + values + ", ?)",
                workOrderId, oilId, operatorId))
                .isInstanceOf(Exception.class);
    }

    private void seed() throws Exception {
        DatabaseSeeder.seed(dataSource, PASSWORD);
    }

    private void resetOpeningStock() {
        jdbcTemplate.update("delete from stock_movement");
        jdbcTemplate.update("delete from audit_log");
        jdbcTemplate.update("update spare_part set on_hand_quantity = 0, reserved_quantity = 0, "
                + "issued_quantity = 0, returned_quantity = 0");
    }

    private long userId(String username) {
        return jdbcTemplate.queryForObject("select id from `user` where username = ?", Long.class, username);
    }

    private long partId(String partCode) {
        return jdbcTemplate.queryForObject("select id from spare_part where part_code = ?", Long.class, partCode);
    }

    private int scalarCount(String sql, Object... args) {
        Integer count = jdbcTemplate.queryForObject(sql, Integer.class, args);
        return count == null ? 0 : count;
    }

    private Integer count(String table) {
        return jdbcTemplate.queryForObject("select count(*) from " + table, Integer.class);
    }

    private void assertCounts(Object... tableAndExpected) {
        for (int index = 0; index < tableAndExpected.length; index += 2) {
            assertThat(count((String) tableAndExpected[index]))
                    .isEqualTo(TestValues.integralInt(tableAndExpected[index + 1], "expected count"));
        }
    }

    private static void assertDecimal(Object value, String expected) {
        assertThat((BigDecimal) value).isEqualByComparingTo(expected);
    }

    private static void assertDecimals(Map<String, Object> row, String... columnAndExpected) {
        for (int index = 0; index < columnAndExpected.length; index += 2) {
            assertDecimal(row.get(columnAndExpected[index]), columnAndExpected[index + 1]);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseJson(Object raw) {
        return jsonMapper.readValue(TestValues.jsonText(raw), Map.class);
    }
}
