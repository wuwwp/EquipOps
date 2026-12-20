package com.equipops.catalog.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.equipops.catalog.CatalogRepository.ActiveDowntimeRecord;
import com.equipops.catalog.CatalogRepository.EquipmentRecord;
import com.equipops.catalog.CatalogRepository.FaultTypeRecord;
import com.equipops.catalog.CatalogRepository.OpenWorkOrderRecord;
import com.equipops.shared.security.JwtTokenService;
import com.equipops.shared.security.Role;
import com.equipops.shared.web.TraceIdFilter;
import com.equipops.testsupport.InMemoryCatalogRepository;
import com.equipops.testsupport.InMemoryUserRepository;
import com.equipops.testsupport.TestTransactionRunner;

import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                        + "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration,"
                        + "com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration",
                "JWT_SECRET=test-catalog-jwt-secret-at-least-32-bytes-long"
        })
@Import(CatalogHttpIntegrationTest.TestConfig.class)
class CatalogHttpIntegrationTest {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");

    @LocalServerPort
    private int port;

    private final HttpClient httpClient = HttpClient.newHttpClient();

    @Autowired
    private InMemoryCatalogRepository catalogRepository;

    @Autowired
    private InMemoryUserRepository userRepository;

    @Autowired
    private JwtTokenService jwtTokenService;

    @Autowired
    private JsonMapper jsonMapper;

    @MockitoBean
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void resetData() {
        catalogRepository.clear();
        userRepository.clear();
    }

    @Test
    void allFiveReadEndpointsRequireAuthentication() throws Exception {
        for (String path : List.of(
                "/api/scan/any-token",
                "/api/equipment",
                "/api/equipment/1",
                "/api/fault-types",
                "/api/users?role=technician")) {
            HttpResponse<String> response = get(path, null);

            assertThat(response.statusCode()).as(path).isEqualTo(401);
            Map<String, Object> body = json(response);
            assertThat(body.get("code")).isEqualTo("AUTH_INVALID_CREDENTIALS");
            assertTraceEnvelope(response, body);
        }
    }

    @Test
    void scanReturnsEquipmentActiveDowntimeOpenOrdersAndRejectsInvalidOrRevokedTokens() throws Exception {
        EquipmentRecord equipment = equipment(10L, "CP-01-001", "1号空压机", "workshop_1");
        catalogRepository.addEquipment(equipment);
        catalogRepository.addQrToken("token-active", 10L, true);
        String operatorToken = token(1L, "operator1", Role.OPERATOR, "workshop_1");

        HttpResponse<String> noDowntime = get("/api/scan/token-active", operatorToken);
        assertThat(noDowntime.statusCode()).isEqualTo(200);
        Map<String, Object> noDowntimeBody = json(noDowntime);
        assertThat(noDowntimeBody.keySet())
                .containsExactlyInAnyOrder("equipment", "active_downtime", "open_work_orders");
        @SuppressWarnings("unchecked")
        Map<String, Object> equipmentBody = (Map<String, Object>) noDowntimeBody.get("equipment");
        assertEquipmentShape(equipmentBody, equipment);
        assertThat(noDowntimeBody.get("active_downtime")).isNull();
        assertThat((List<?>) noDowntimeBody.get("open_work_orders")).isEmpty();

        catalogRepository.addActiveDowntime(10L,
                new ActiveDowntimeRecord(5L, T0, "设备故障停机", "active"));
        catalogRepository.addOpenWorkOrder(10L,
                new OpenWorkOrderRecord(20L, "WO-20261217-0001", "in_progress", "overheat"));

        HttpResponse<String> withDowntime = get("/api/scan/token-active", operatorToken);
        assertThat(withDowntime.statusCode()).isEqualTo(200);
        Map<String, Object> withDowntimeBody = json(withDowntime);
        @SuppressWarnings("unchecked")
        Map<String, Object> downtime = (Map<String, Object>) withDowntimeBody.get("active_downtime");
        assertThat(downtime.keySet()).containsExactlyInAnyOrder("id", "started_at", "reason", "status");
        assertThat(((Number) downtime.get("id")).longValue()).isEqualTo(5L);
        assertThat(downtime.get("started_at")).isEqualTo("2026-12-17T01:00:00Z");
        assertThat(downtime.get("reason")).isEqualTo("设备故障停机");
        assertThat(downtime.get("status")).isEqualTo("active");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> openOrders = (List<Map<String, Object>>) withDowntimeBody.get("open_work_orders");
        assertThat(openOrders).hasSize(1);
        assertThat(openOrders.getFirst().keySet())
                .containsExactlyInAnyOrder("id", "order_no", "status", "fault_type_code");
        assertThat(((Number) openOrders.getFirst().get("id")).longValue()).isEqualTo(20L);
        assertThat(openOrders.getFirst().get("order_no")).isEqualTo("WO-20261217-0001");
        assertThat(openOrders.getFirst().get("status")).isEqualTo("in_progress");
        assertThat(openOrders.getFirst().get("fault_type_code")).isEqualTo("overheat");

        HttpResponse<String> unknown = get("/api/scan/does-not-exist", operatorToken);
        assertThat(unknown.statusCode()).isEqualTo(404);
        Map<String, Object> unknownBody = json(unknown);
        assertThat(unknownBody.get("code")).isEqualTo("NOT_FOUND");
        assertTraceEnvelope(unknown, unknownBody);

        catalogRepository.addQrToken("token-old", 10L, true);
        catalogRepository.revokeToken("token-old");
        catalogRepository.addQrToken("token-new", 10L, true);
        assertThat(get("/api/scan/token-old", operatorToken).statusCode()).isEqualTo(404);
        HttpResponse<String> newToken = get("/api/scan/token-new", operatorToken);
        assertThat(newToken.statusCode()).isEqualTo(200);
        assertThat(json(newToken).get("equipment")).isInstanceOf(Map.class);
    }

    @Test
    void equipmentListSupportsPaginationDefaultsAndAllFourRoles() throws Exception {
        EquipmentRecord first = equipment(1L, "CP-01-001", "1号空压机", "workshop_1");
        EquipmentRecord second = new EquipmentRecord(
                2L, "CP-01-002", "2号空压机", "air_compressor", "workshop_1", "动力站房", "C",
                "running", LocalDate.of(2024, 3, 10), T0.plusSeconds(60), T0.plusSeconds(60));
        EquipmentRecord third = new EquipmentRecord(
                3L, "CP-02-001", "1号空压机", "air_compressor", "workshop_2", "机加车间空压站", "B",
                "down", null, T0.plusSeconds(120), T0.plusSeconds(120));
        catalogRepository.addEquipment(first);
        catalogRepository.addEquipment(second);
        catalogRepository.addEquipment(third);

        Map<String, String> tokens = Map.of(
                "operator", token(1L, "operator1", Role.OPERATOR, "workshop_1"),
                "technician", token(2L, "technician1", Role.TECHNICIAN, "workshop_1"),
                "supervisor", token(3L, "supervisor1", Role.SUPERVISOR, null),
                "storekeeper", token(4L, "storekeeper1", Role.STOREKEEPER, null));
        for (String roleToken : tokens.values()) {
            HttpResponse<String> response = get("/api/equipment", roleToken);
            assertThat(response.statusCode()).isEqualTo(200);
            Map<String, Object> body = json(response);
            assertThat(body.keySet()).containsExactlyInAnyOrder("items", "page", "size", "total");
            assertThat(((Number) body.get("page")).intValue()).isEqualTo(1);
            assertThat(((Number) body.get("size")).intValue()).isEqualTo(20);
            assertThat(((Number) body.get("total")).intValue()).isEqualTo(3);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> items = (List<Map<String, Object>>) body.get("items");
            assertThat(items).hasSize(3);
            assertThat(items.getFirst().keySet()).containsExactlyInAnyOrder(
                    "id", "asset_code", "name", "equipment_type", "workshop", "location",
                    "criticality", "status", "commissioned_on", "created_at", "updated_at");
            assertThat(items.getFirst().get("commissioned_on")).isNull();
        }

        HttpResponse<String> secondPage = get("/api/equipment?page=2&size=2", tokens.get("operator"));
        assertThat(secondPage.statusCode()).isEqualTo(200);
        Map<String, Object> pageBody = json(secondPage);
        assertThat(((Number) pageBody.get("page")).intValue()).isEqualTo(2);
        assertThat(((Number) pageBody.get("size")).intValue()).isEqualTo(2);
        assertThat(((Number) pageBody.get("total")).intValue()).isEqualTo(3);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> pageItems = (List<Map<String, Object>>) pageBody.get("items");
        assertThat(pageItems).hasSize(1);
        assertThat(((Number) pageItems.getFirst().get("id")).longValue()).isEqualTo(1L);

        for (String invalidQuery : List.of(
                "page=0", "page=-1", "size=0", "size=101", "page=abc", "size=abc")) {
            HttpResponse<String> invalid = get("/api/equipment?" + invalidQuery, tokens.get("operator"));
            assertThat(invalid.statusCode()).as(invalidQuery).isEqualTo(400);
            Map<String, Object> invalidBody = json(invalid);
            assertThat(invalidBody.get("code")).isEqualTo("VALIDATION_ERROR");
            assertTraceEnvelope(invalid, invalidBody);
        }
    }

    @Test
    void equipmentDetailReturnsProfileAndMissingOrInvalidDeviceIsHandled() throws Exception {
        EquipmentRecord equipment = equipment(7L, "CP-01-007", "7号空压机", "workshop_2");
        catalogRepository.addEquipment(equipment);
        String technicianToken = token(2L, "technician1", Role.TECHNICIAN, "workshop_1");

        HttpResponse<String> found = get("/api/equipment/7", technicianToken);
        assertThat(found.statusCode()).isEqualTo(200);
        assertEquipmentShape(json(found), equipment);

        HttpResponse<String> missing = get("/api/equipment/99999", technicianToken);
        assertThat(missing.statusCode()).isEqualTo(404);
        Map<String, Object> missingBody = json(missing);
        assertThat(missingBody.get("code")).isEqualTo("NOT_FOUND");
        assertTraceEnvelope(missing, missingBody);

        HttpResponse<String> zero = get("/api/equipment/0", technicianToken);
        assertThat(zero.statusCode()).isEqualTo(400);
        assertThat(json(zero).get("code")).isEqualTo("VALIDATION_ERROR");

        HttpResponse<String> nonNumeric = get("/api/equipment/not-a-number", technicianToken);
        assertThat(nonNumeric.statusCode()).isEqualTo(400);
        assertThat(json(nonNumeric).get("code")).isEqualTo("VALIDATION_ERROR");
    }

    @Test
    void faultTypesReturnOnlyEnabledRecordsWithoutAliases() throws Exception {
        catalogRepository.addFaultType(
                new FaultTypeRecord("overheat", "排气温度高", "urgent", "air_compressor"), true);
        catalogRepository.addFaultType(
                new FaultTypeRecord("noise", "异常噪声", "medium", "air_compressor"), false);
        String operatorToken = token(1L, "operator1", Role.OPERATOR, "workshop_1");

        HttpResponse<String> response = get("/api/fault-types", operatorToken);

        assertThat(response.statusCode()).isEqualTo(200);
        Map<String, Object> body = json(response);
        assertThat(body.keySet()).containsExactly("items");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) body.get("items");
        assertThat(items).hasSize(1);
        assertThat(items.getFirst().keySet())
                .containsExactlyInAnyOrder("code", "name", "default_priority", "equipment_type");
        assertThat(items.getFirst().get("code")).isEqualTo("overheat");
        assertThat(items.getFirst().get("name")).isEqualTo("排气温度高");
        assertThat(items.getFirst().get("default_priority")).isEqualTo("urgent");
        assertThat(items.getFirst().get("equipment_type")).isEqualTo("air_compressor");
        assertThat(items.getFirst()).doesNotContainKey("aliases");
    }

    @Test
    void allFourRolesCanReadScanEquipmentDetailAndFaultTypes() throws Exception {
        EquipmentRecord equipment = equipment(10L, "CP-01-001", "1号空压机", "workshop_1");
        catalogRepository.addEquipment(equipment);
        catalogRepository.addQrToken("token-all-roles", 10L, true);
        catalogRepository.addFaultType(
                new FaultTypeRecord("overheat", "排气温度高", "urgent", "air_compressor"), true);
        Map<String, String> tokens = Map.of(
                "operator", token(1L, "operator1", Role.OPERATOR, "workshop_1"),
                "technician", token(2L, "technician1", Role.TECHNICIAN, "workshop_1"),
                "supervisor", token(3L, "supervisor1", Role.SUPERVISOR, null),
                "storekeeper", token(4L, "storekeeper1", Role.STOREKEEPER, null));
        for (Map.Entry<String, String> entry : tokens.entrySet()) {
            assertThat(get("/api/scan/token-all-roles", entry.getValue()).statusCode())
                    .as(entry.getKey() + " scan").isEqualTo(200);
            assertThat(get("/api/equipment/10", entry.getValue()).statusCode())
                    .as(entry.getKey() + " equipment detail").isEqualTo(200);
            assertThat(get("/api/fault-types", entry.getValue()).statusCode())
                    .as(entry.getKey() + " fault types").isEqualTo(200);
            assertThat(get("/api/equipment", entry.getValue()).statusCode())
                    .as(entry.getKey() + " equipment list").isEqualTo(200);
        }
    }

    @Test
    void usersEndpointRequiresSupervisorAndReturnsOnlyEnabledTechnicians() throws Exception {
        long enabledTechId = userRepository.addUser(
                "tech_enabled", "启用维修工", "DemoPass123", Role.TECHNICIAN, "workshop_1", true);
        userRepository.addUser("tech_enabled2", "启用维修工2", "DemoPass123", Role.TECHNICIAN, null, true);
        userRepository.addUser("tech_disabled", "禁用维修工", "DemoPass123", Role.TECHNICIAN, "workshop_1", false);
        userRepository.addUser("operator1", "操作工", "DemoPass123", Role.OPERATOR, "workshop_1", true);
        String supervisorToken = token(10L, "supervisor1", Role.SUPERVISOR, null);
        String operatorToken = token(1L, "operator1", Role.OPERATOR, "workshop_1");
        String technicianToken = token(2L, "technician1", Role.TECHNICIAN, "workshop_1");
        String storekeeperToken = token(4L, "storekeeper1", Role.STOREKEEPER, null);

        HttpResponse<String> allowed = get("/api/users?role=technician", supervisorToken);
        assertThat(allowed.statusCode()).isEqualTo(200);
        Map<String, Object> body = json(allowed);
        assertThat(body.keySet()).containsExactly("items");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) body.get("items");
        assertThat(items).hasSize(2);
        assertThat(items.getFirst().keySet())
                .containsExactlyInAnyOrder("id", "display_name", "workshop", "enabled");
        assertThat(((Number) items.getFirst().get("id")).longValue()).isEqualTo(enabledTechId);
        assertThat(items.getFirst().get("display_name")).isEqualTo("启用维修工");
        assertThat(items.getFirst().get("workshop")).isEqualTo("workshop_1");
        assertThat(items.getFirst().get("enabled")).isEqualTo(true);
        assertThat(items.get(1).get("workshop")).isNull();
        assertThat(items).noneMatch(item -> "禁用维修工".equals(item.get("display_name")));
        assertThat(items).noneMatch(item -> "操作工".equals(item.get("display_name")));

        for (String forbiddenToken : List.of(operatorToken, technicianToken, storekeeperToken)) {
            HttpResponse<String> forbidden = get("/api/users?role=technician", forbiddenToken);
            assertThat(forbidden.statusCode()).isEqualTo(403);
            Map<String, Object> forbiddenBody = json(forbidden);
            assertThat(forbiddenBody.get("code")).isEqualTo("FORBIDDEN");
            assertTraceEnvelope(forbidden, forbiddenBody);
        }

        for (String path : List.of("/api/users", "/api/users?role=operator", "/api/users?role=",
                "/api/users?role=Technician")) {
            HttpResponse<String> invalid = get(path, supervisorToken);
            assertThat(invalid.statusCode()).as(path).isEqualTo(400);
            Map<String, Object> invalidBody = json(invalid);
            assertThat(invalidBody.get("code")).isEqualTo("VALIDATION_ERROR");
            assertTraceEnvelope(invalid, invalidBody);
        }
    }

    private EquipmentRecord equipment(long id, String assetCode, String name, String workshop) {
        return new EquipmentRecord(
                id, assetCode, name, "air_compressor", workshop, "动力站房", "A",
                "running", LocalDate.of(2024, 1, 15), T0, T0);
    }

    private void assertEquipmentShape(Map<String, Object> body, EquipmentRecord equipment) {
        assertThat(body.keySet()).containsExactlyInAnyOrder(
                "id", "asset_code", "name", "equipment_type", "workshop", "location",
                "criticality", "status", "commissioned_on", "created_at", "updated_at");
        assertThat(((Number) body.get("id")).longValue()).isEqualTo(equipment.id());
        assertThat(body.get("asset_code")).isEqualTo(equipment.assetCode());
        assertThat(body.get("name")).isEqualTo(equipment.name());
        assertThat(body.get("equipment_type")).isEqualTo(equipment.equipmentType());
        assertThat(body.get("workshop")).isEqualTo(equipment.workshop());
        assertThat(body.get("location")).isEqualTo(equipment.location());
        assertThat(body.get("criticality")).isEqualTo(equipment.criticality());
        assertThat(body.get("status")).isEqualTo(equipment.status());
        assertThat(body.get("commissioned_on")).isEqualTo(equipment.commissionedOn().toString());
        assertThat(body.get("created_at")).isEqualTo("2026-12-17T01:00:00Z");
        assertThat(body.get("updated_at")).isEqualTo("2026-12-17T01:00:00Z");
    }

    private String token(long userId, String username, Role role, String workshop) {
        return jwtTokenService.issue(userId, username, role.code(), workshop).value();
    }

    private HttpResponse<String> get(String path, String bearerToken) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET();
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> json(HttpResponse<String> response) {
        return jsonMapper.readValue(response.body(), Map.class);
    }

    private void assertTraceEnvelope(HttpResponse<String> response, Map<String, Object> body) {
        String traceId = response.headers().firstValue(TraceIdFilter.TRACE_ID_HEADER).orElseThrow();
        assertThat(traceId).matches("[A-Za-z0-9_-]{8,64}");
        assertThat(body.get("trace_id")).isEqualTo(traceId);
        assertThat(body.get("details")).isInstanceOf(Map.class);
        assertThat((String) body.get("message")).isNotBlank();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TestConfig {

        @Bean
        @Primary
        InMemoryCatalogRepository inMemoryCatalogRepository() {
            return new InMemoryCatalogRepository();
        }

        @Bean
        @Primary
        InMemoryUserRepository inMemoryUserRepository() {
            return new InMemoryUserRepository();
        }

        @Bean
        @Primary
        TestTransactionRunner testTransactionRunner() {
            return new TestTransactionRunner();
        }
    }
}
