package com.equipops.catalog.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.sql.Types;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import com.equipops.shared.security.Role;
import com.equipops.testsupport.MySqlTestSupport;

/**
 * Real MySQL 8.4 verification of the five catalog read endpoints and their
 * SQL joins/constraints. Skipped when Docker is not available.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "JWT_SECRET=mysql-catalog-jwt-secret-at-least-32-bytes"
        })
class CatalogMySqlIntegrationTest extends MySqlTestSupport {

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

    @BeforeEach
    void seedReferenceData() throws Exception {
        seedDatabase();
    }

    @Test
    void equipmentPaginationDetailAndFaultTypesUseSeededMysqlData() throws Exception {
        jdbcTemplate.update("insert into fault_type "
                + "(code, name, aliases, equipment_type, default_priority, active) "
                + "values ('inactive_catalog_test', '未启用类型', '[]', 'air_compressor', 'low', 0) "
                + "on duplicate key update active = 0");
        String token = token(1L, "operator1", Role.OPERATOR, "workshop_1");
        HttpResponse<String> faultTypes = get("/api/fault-types", token);
        assertThat(faultTypes.statusCode()).isEqualTo(200);
        List<Map<String, Object>> faultItems = mapList(json(faultTypes).get("items"));
        assertThat(faultItems).hasSize(6);
        assertThat(faultItems).noneMatch(item -> "inactive_catalog_test".equals(item.get("code")));
        assertThat(faultItems).allSatisfy(item -> {
            assertThat(item.keySet()).containsExactlyInAnyOrder(
                    "code", "name", "default_priority", "equipment_type");
            assertThat(item).doesNotContainKey("aliases");
        });
        assertThat(faultItems).anySatisfy(item -> assertFields(item, "code", "overheat",
                "name", "排气温度高", "default_priority", "urgent", "equipment_type", "air_compressor"));
        HttpResponse<String> firstPage = get("/api/equipment?page=1&size=5", token);
        assertThat(firstPage.statusCode()).isEqualTo(200);
        Map<String, Object> firstPageBody = json(firstPage);
        assertThat(intValue(firstPageBody, "page")).isEqualTo(1);
        assertThat(intValue(firstPageBody, "size")).isEqualTo(5);
        assertThat(intValue(firstPageBody, "total")).isEqualTo(12);
        List<Map<String, Object>> firstItems = mapList(firstPageBody.get("items"));
        assertThat(firstItems).hasSize(5);
        assertThat(firstItems).allSatisfy(item -> assertThat(item.keySet()).containsExactlyInAnyOrder(
                "id", "asset_code", "name", "equipment_type", "workshop", "location",
                "criticality", "status", "commissioned_on", "created_at", "updated_at"));
        HttpResponse<String> thirdPage = get("/api/equipment?page=3&size=5", token);
        assertThat(thirdPage.statusCode()).isEqualTo(200);
        List<Map<String, Object>> thirdItems = mapList(json(thirdPage).get("items"));
        assertThat(thirdItems).hasSize(2);
        assertError(get("/api/equipment?page=0", token), 400, "VALIDATION_ERROR");
        Long equipmentId = jdbcTemplate.queryForObject(
                "select id from equipment where asset_code = 'CP-01-001'", Long.class);
        HttpResponse<String> detail = get("/api/equipment/" + equipmentId, token);
        assertThat(detail.statusCode()).isEqualTo(200);
        Map<String, Object> detailBody = json(detail);
        assertThat(longValue(detailBody, "id")).isEqualTo(equipmentId);
        assertFields(detailBody, "asset_code", "CP-01-001", "name", "1号空压机",
                "equipment_type", "air_compressor", "workshop", "workshop_1");
        assertFields(detailBody, "criticality", "A", "status", "running", "commissioned_on", "2024-01-15");
        assertThat((String) detailBody.get("created_at")).endsWith("Z");
        HttpResponse<String> missing = get("/api/equipment/999999", token);
        assertError(missing, 404, "NOT_FOUND");
    }

    @Test
    void usersEndpointRequiresSupervisorAndReturnsOnlyEnabledTechniciansFromMysql() throws Exception {
        createUser("catalog_disabled_tech", "禁用维修工", "technician", "workshop_1", false);
        long extraTechId = createUser("catalog_enabled_tech", "启用维修工", "technician", "workshop_2", true);
        String supervisorToken = token(10L, "supervisor1", Role.SUPERVISOR, null);
        String operatorToken = token(1L, "operator1", Role.OPERATOR, "workshop_1");
        HttpResponse<String> allowed = get("/api/users?role=technician", supervisorToken);
        assertThat(allowed.statusCode()).isEqualTo(200);
        List<Map<String, Object>> items = mapList(json(allowed).get("items"));
        assertThat(items).allSatisfy(item -> assertThat(item.keySet()).containsExactlyInAnyOrder(
                "id", "display_name", "workshop", "enabled"));
        assertThat(items).anySatisfy(item -> assertFields(item,
                "display_name", "演示维修工", "workshop", "workshop_1", "enabled", true));
        assertThat(items).anySatisfy(item -> {
            assertThat(longValue(item, "id")).isEqualTo(extraTechId);
            assertFields(item, "display_name", "启用维修工", "workshop", "workshop_2");
        });
        assertThat(items).noneMatch(item -> "禁用维修工".equals(item.get("display_name")));
        assertError(get("/api/users?role=technician", operatorToken), 403, "FORBIDDEN");
        assertError(get("/api/users", supervisorToken), 400, "VALIDATION_ERROR");
    }

    @Test
    void scanResolvesActiveTokenDowntimeOpenOrdersAndRejectsRevokedTokenAfterReissue() throws Exception {
        Long equipmentId = jdbcTemplate.queryForObject(
                "select id from equipment where asset_code = 'CP-01-003'", Long.class);
        String oldToken = jdbcTemplate.queryForObject(
                "select token from qr_token where equipment_id = ? and status = 'active'",
                String.class, equipmentId);
        jdbcTemplate.update("insert into downtime (equipment_id, started_at, reason, source, status) "
                + "values (?, '2026-12-17 01:00:00.000', '测试停机', 'manual_report', 'active')", equipmentId);
        Long downtimeId = jdbcTemplate.queryForObject(
                "select id from downtime where equipment_id = ? and status = 'active'",
                Long.class, equipmentId);
        jdbcTemplate.update("insert into work_order "
                + "(order_no, equipment_id, equipment_type, sla_class, source_type, fault_type_code, "
                + "priority, status, title, dedup_key) "
                + "values ('WO-CATALOG-OPEN-0001', ?, 'air_compressor', 'B', 'manual_report', "
                + "'overheat', 'urgent', 'in_progress', '开放工单', 'catalog:open:1')",
                equipmentId);
        Long openWorkOrderId = jdbcTemplate.queryForObject(
                "select id from work_order where order_no = 'WO-CATALOG-OPEN-0001'", Long.class);
        jdbcTemplate.update("insert into downtime_work_order (downtime_id, work_order_id, relation_type) "
                + "values (?, ?, 'primary')", downtimeId, openWorkOrderId);
        jdbcTemplate.update("insert into work_order "
                + "(order_no, equipment_id, equipment_type, sla_class, source_type, fault_type_code, "
                + "priority, status, title, dedup_key) "
                + "values ('WO-CATALOG-CLOSED-0001', ?, 'air_compressor', 'B', 'manual_report', "
                + "'noise', 'medium', 'completed', '已完成工单', 'catalog:closed:1')",
                equipmentId);
        String operatorToken = token(1L, "operator1", Role.OPERATOR, "workshop_1");
        HttpResponse<String> scan = get("/api/scan/" + oldToken, operatorToken);
        assertThat(scan.statusCode()).isEqualTo(200);
        Map<String, Object> scanBody = json(scan);
        assertFields(map(scanBody.get("equipment")), "asset_code", "CP-01-003");
        Map<String, Object> downtime = map(scanBody.get("active_downtime"));
        assertThat(longValue(downtime, "id")).isEqualTo(downtimeId);
        assertFields(downtime, "started_at", "2026-12-17T01:00:00Z",
                "reason", "测试停机", "status", "active");
        List<Map<String, Object>> openOrders = mapList(scanBody.get("open_work_orders"));
        assertThat(openOrders).hasSize(1);
        assertThat(longValue(openOrders.getFirst(), "id")).isEqualTo(openWorkOrderId);
        assertFields(openOrders.getFirst(), "order_no", "WO-CATALOG-OPEN-0001",
                "status", "in_progress", "fault_type_code", "overheat");
        jdbcTemplate.update("update qr_token set status = 'revoked', revoked_at = current_timestamp(3) "
                + "where token = ?", oldToken);
        String reissuedToken = "catalog-reissued-token-0001";
        jdbcTemplate.update("insert into qr_token (equipment_id, token, status) values (?, ?, 'active') "
                + "on duplicate key update status = 'active', revoked_at = null", equipmentId, reissuedToken);
        Long reissuedId = jdbcTemplate.queryForObject(
                "select id from qr_token where token = ?", Long.class, reissuedToken);
        jdbcTemplate.update("update equipment set qr_token_id = ? where id = ?", reissuedId, equipmentId);
        HttpResponse<String> oldScan = get("/api/scan/" + oldToken, operatorToken);
        assertError(oldScan, 404, "NOT_FOUND");
        HttpResponse<String> reissuedScan = get("/api/scan/" + reissuedToken, operatorToken);
        assertThat(reissuedScan.statusCode()).isEqualTo(200);
        assertFields(map(json(reissuedScan).get("equipment")), "asset_code", "CP-01-003");
    }

    private long createUser(String username, String displayName, String role, String workshop, boolean enabled) {
        String hash = new BCryptPasswordEncoder().encode(PASSWORD);
        String sql = "insert into `user` (username, password_hash, display_name, role, workshop, enabled) "
                + "values (?, ?, ?, ?, ?, ?) "
                + "on duplicate key update display_name = ?, role = ?, workshop = ?, enabled = ?";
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
            statement.setString(7, displayName);
            statement.setString(8, role);
            if (workshop == null) {
                statement.setNull(9, Types.VARCHAR);
            } else {
                statement.setString(9, workshop);
            }
            statement.setInt(10, enabled ? 1 : 0);
        });
        return jdbcTemplate.queryForObject("select id from `user` where username = ?", Long.class, username);
    }

    private static void assertFields(Map<String, Object> map, Object... keyValues) {
        for (int index = 0; index < keyValues.length; index += 2) {
            assertThat(map.get((String) keyValues[index])).isEqualTo(keyValues[index + 1]);
        }
    }
}
