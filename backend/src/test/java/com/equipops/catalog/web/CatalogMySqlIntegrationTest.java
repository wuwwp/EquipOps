package com.equipops.catalog.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.Types;
import java.util.List;
import java.util.Map;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import com.equipops.bootstrap.DatabaseSeeder;
import com.equipops.shared.security.JwtTokenService;
import com.equipops.shared.security.Role;

import tools.jackson.databind.json.JsonMapper;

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
class CatalogMySqlIntegrationTest {

    private static final String PASSWORD = "DemoPass123";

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

    @LocalServerPort
    private int port;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private JwtTokenService jwtTokenService;

    @Autowired
    private JsonMapper jsonMapper;

    private final HttpClient httpClient = HttpClient.newHttpClient();

    @BeforeEach
    void seedReferenceData() throws Exception {
        try (Connection connection = dataSource.getConnection()) {
            DatabaseSeeder.seed(connection, PASSWORD);
        }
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
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> faultItems =
                (List<Map<String, Object>>) json(faultTypes).get("items");
        assertThat(faultItems).hasSize(6);
        assertThat(faultItems).noneMatch(item -> "inactive_catalog_test".equals(item.get("code")));
        assertThat(faultItems).allSatisfy(item -> {
            assertThat(item.keySet()).containsExactlyInAnyOrder(
                    "code", "name", "default_priority", "equipment_type");
            assertThat(item).doesNotContainKey("aliases");
        });
        assertThat(faultItems).anySatisfy(item -> {
            assertThat(item.get("code")).isEqualTo("overheat");
            assertThat(item.get("name")).isEqualTo("排气温度高");
            assertThat(item.get("default_priority")).isEqualTo("urgent");
            assertThat(item.get("equipment_type")).isEqualTo("air_compressor");
        });

        HttpResponse<String> firstPage = get("/api/equipment?page=1&size=5", token);
        assertThat(firstPage.statusCode()).isEqualTo(200);
        Map<String, Object> firstPageBody = json(firstPage);
        assertThat(((Number) firstPageBody.get("page")).intValue()).isEqualTo(1);
        assertThat(((Number) firstPageBody.get("size")).intValue()).isEqualTo(5);
        assertThat(((Number) firstPageBody.get("total")).intValue()).isEqualTo(12);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> firstItems = (List<Map<String, Object>>) firstPageBody.get("items");
        assertThat(firstItems).hasSize(5);
        assertThat(firstItems).allSatisfy(item -> assertThat(item.keySet()).containsExactlyInAnyOrder(
                "id", "asset_code", "name", "equipment_type", "workshop", "location",
                "criticality", "status", "commissioned_on", "created_at", "updated_at"));

        HttpResponse<String> thirdPage = get("/api/equipment?page=3&size=5", token);
        assertThat(thirdPage.statusCode()).isEqualTo(200);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> thirdItems = (List<Map<String, Object>>) json(thirdPage).get("items");
        assertThat(thirdItems).hasSize(2);

        HttpResponse<String> invalidPage = get("/api/equipment?page=0", token);
        assertThat(invalidPage.statusCode()).isEqualTo(400);
        assertThat(json(invalidPage).get("code")).isEqualTo("VALIDATION_ERROR");

        Long equipmentId = jdbcTemplate.queryForObject(
                "select id from equipment where asset_code = 'CP-01-001'", Long.class);
        HttpResponse<String> detail = get("/api/equipment/" + equipmentId, token);
        assertThat(detail.statusCode()).isEqualTo(200);
        Map<String, Object> detailBody = json(detail);
        assertThat(((Number) detailBody.get("id")).longValue()).isEqualTo(equipmentId);
        assertThat(detailBody.get("asset_code")).isEqualTo("CP-01-001");
        assertThat(detailBody.get("name")).isEqualTo("1号空压机");
        assertThat(detailBody.get("equipment_type")).isEqualTo("air_compressor");
        assertThat(detailBody.get("workshop")).isEqualTo("workshop_1");
        assertThat(detailBody.get("criticality")).isEqualTo("A");
        assertThat(detailBody.get("status")).isEqualTo("running");
        assertThat(detailBody.get("commissioned_on")).isEqualTo("2024-01-15");
        assertThat((String) detailBody.get("created_at")).endsWith("Z");

        HttpResponse<String> missing = get("/api/equipment/999999", token);
        assertThat(missing.statusCode()).isEqualTo(404);
        assertThat(json(missing).get("code")).isEqualTo("NOT_FOUND");
    }

    @Test
    void usersEndpointRequiresSupervisorAndReturnsOnlyEnabledTechniciansFromMysql() throws Exception {
        createUser("catalog_disabled_tech", "禁用维修工", "technician", "workshop_1", false);
        long extraTechId = createUser("catalog_enabled_tech", "启用维修工", "technician", "workshop_2", true);
        String supervisorToken = token(10L, "supervisor1", Role.SUPERVISOR, null);
        String operatorToken = token(1L, "operator1", Role.OPERATOR, "workshop_1");

        HttpResponse<String> allowed = get("/api/users?role=technician", supervisorToken);
        assertThat(allowed.statusCode()).isEqualTo(200);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items =
                (List<Map<String, Object>>) json(allowed).get("items");
        assertThat(items).allSatisfy(item -> assertThat(item.keySet()).containsExactlyInAnyOrder(
                "id", "display_name", "workshop", "enabled"));
        assertThat(items).anySatisfy(item -> {
            assertThat(item.get("display_name")).isEqualTo("演示维修工");
            assertThat(item.get("workshop")).isEqualTo("workshop_1");
            assertThat(item.get("enabled")).isEqualTo(true);
        });
        assertThat(items).anySatisfy(item -> {
            assertThat(((Number) item.get("id")).longValue()).isEqualTo(extraTechId);
            assertThat(item.get("display_name")).isEqualTo("启用维修工");
            assertThat(item.get("workshop")).isEqualTo("workshop_2");
        });
        assertThat(items).noneMatch(item -> "禁用维修工".equals(item.get("display_name")));

        HttpResponse<String> forbidden = get("/api/users?role=technician", operatorToken);
        assertThat(forbidden.statusCode()).isEqualTo(403);
        assertThat(json(forbidden).get("code")).isEqualTo("FORBIDDEN");

        HttpResponse<String> invalidRole = get("/api/users", supervisorToken);
        assertThat(invalidRole.statusCode()).isEqualTo(400);
        assertThat(json(invalidRole).get("code")).isEqualTo("VALIDATION_ERROR");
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
        @SuppressWarnings("unchecked")
        Map<String, Object> equipment = (Map<String, Object>) scanBody.get("equipment");
        assertThat(equipment.get("asset_code")).isEqualTo("CP-01-003");
        @SuppressWarnings("unchecked")
        Map<String, Object> downtime = (Map<String, Object>) scanBody.get("active_downtime");
        assertThat(((Number) downtime.get("id")).longValue()).isEqualTo(downtimeId);
        assertThat(downtime.get("started_at")).isEqualTo("2026-12-17T01:00:00Z");
        assertThat(downtime.get("reason")).isEqualTo("测试停机");
        assertThat(downtime.get("status")).isEqualTo("active");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> openOrders = (List<Map<String, Object>>) scanBody.get("open_work_orders");
        assertThat(openOrders).hasSize(1);
        assertThat(((Number) openOrders.getFirst().get("id")).longValue()).isEqualTo(openWorkOrderId);
        assertThat(openOrders.getFirst().get("order_no")).isEqualTo("WO-CATALOG-OPEN-0001");
        assertThat(openOrders.getFirst().get("status")).isEqualTo("in_progress");
        assertThat(openOrders.getFirst().get("fault_type_code")).isEqualTo("overheat");

        jdbcTemplate.update("update qr_token set status = 'revoked', revoked_at = current_timestamp(3) "
                + "where token = ?", oldToken);
        String reissuedToken = "catalog-reissued-token-0001";
        jdbcTemplate.update("insert into qr_token (equipment_id, token, status) values (?, ?, 'active') "
                + "on duplicate key update status = 'active', revoked_at = null", equipmentId, reissuedToken);
        Long reissuedId = jdbcTemplate.queryForObject(
                "select id from qr_token where token = ?", Long.class, reissuedToken);
        jdbcTemplate.update("update equipment set qr_token_id = ? where id = ?", reissuedId, equipmentId);

        HttpResponse<String> oldScan = get("/api/scan/" + oldToken, operatorToken);
        assertThat(oldScan.statusCode()).isEqualTo(404);
        assertThat(json(oldScan).get("code")).isEqualTo("NOT_FOUND");
        HttpResponse<String> reissuedScan = get("/api/scan/" + reissuedToken, operatorToken);
        assertThat(reissuedScan.statusCode()).isEqualTo(200);
        @SuppressWarnings("unchecked")
        Map<String, Object> reissuedEquipment = (Map<String, Object>) json(reissuedScan).get("equipment");
        assertThat(reissuedEquipment.get("asset_code")).isEqualTo("CP-01-003");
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

    private String token(long userId, String username, Role role, String workshop) {
        return jwtTokenService.issue(userId, username, role.code(), workshop).value();
    }

    private HttpResponse<String> get(String path, String bearerToken) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Authorization", "Bearer " + bearerToken)
                .GET()
                .build();
        return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> json(HttpResponse<String> response) {
        return jsonMapper.readValue(response.body(), Map.class);
    }
}
