package com.equipops.bootstrap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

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
            DatabaseSeeder.seed(connection, "DemoPass123");
        }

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
    void baseSeedIsIdempotentAndDoesNotCreateStockMovements() throws Exception {
        try (Connection connection = dataSource.getConnection()) {
            DatabaseSeeder.seed(connection, "DemoPass123");
            DatabaseSeeder.seed(connection, "DemoPass123");
        }

        assertThat(count("workshop")).isEqualTo(3);
        assertThat(count("equipment_type")).isEqualTo(1);
        assertThat(count("fault_type")).isEqualTo(6);
        assertThat(count("`user`")).isEqualTo(4);
        assertThat(count("equipment")).isEqualTo(12);
        assertThat(count("qr_token")).isEqualTo(12);
        assertThat(count("spare_part")).isEqualTo(2);
        assertThat(count("stock_movement")).isZero();

        String hash = jdbcTemplate.queryForObject(
                "select password_hash from `user` where username = 'operator1'", String.class);
        assertThat(new BCryptPasswordEncoder().matches("DemoPass123", hash)).isTrue();
        Integer tokensContainingAssetCode = jdbcTemplate.queryForObject(
                "select count(*) from qr_token q join equipment e on e.id = q.equipment_id "
                        + "where q.status = 'active' and q.token like concat('%', e.asset_code, '%')", Integer.class);
        assertThat(tokensContainingAssetCode).isZero();
        Integer stockRows = jdbcTemplate.queryForObject(
                "select count(*) from spare_part where on_hand_quantity <> 0 or reserved_quantity <> 0 "
                        + "or issued_quantity <> 0 or returned_quantity <> 0", Integer.class);
        assertThat(stockRows).isZero();
    }

    private Integer count(String table) {
        return jdbcTemplate.queryForObject("select count(*) from " + table, Integer.class);
    }
}
