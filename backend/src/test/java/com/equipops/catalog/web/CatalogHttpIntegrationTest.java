package com.equipops.catalog.web;

import static org.assertj.core.api.Assertions.assertThat;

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
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.equipops.catalog.CatalogRepository.ActiveDowntimeRecord;
import com.equipops.catalog.CatalogRepository.EquipmentRecord;
import com.equipops.catalog.CatalogRepository.FaultTypeRecord;
import com.equipops.catalog.CatalogRepository.OpenWorkOrderRecord;
import com.equipops.shared.security.Role;
import com.equipops.shared.web.TraceIdFilter;
import com.equipops.testsupport.HttpTestSupport;
import com.equipops.testsupport.InMemoryCatalogRepository;
import com.equipops.testsupport.InMemoryUserRepository;
import com.equipops.testsupport.TestTransactionRunner;
import com.equipops.testsupport.JsonAssertions;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                        + "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration,"
                        + "com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration",
                "JWT_SECRET=test-catalog-jwt-secret-at-least-32-bytes-long"
        })
@Import(CatalogHttpIntegrationTest.TestConfig.class)
class CatalogHttpIntegrationTest extends HttpTestSupport {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");

    @Autowired
    private InMemoryCatalogRepository catalogRepository;

    @Autowired
    private InMemoryUserRepository userRepository;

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
        long operatorId = userRepository.addUser(
                "operator1", "操作工", "DemoPass123", Role.OPERATOR, "workshop_1", true);
        String operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");

        HttpResponse<String> noDowntime = get("/api/scan/token-active", operatorToken);
        assertThat(noDowntime.statusCode()).isEqualTo(200);
        Map<String, Object> noDowntimeBody = json(noDowntime);
        assertThat(noDowntimeBody.keySet())
                .containsExactlyInAnyOrder("equipment", "active_downtime", "open_work_orders");
        assertEquipmentShape(map(noDowntimeBody.get("equipment")), equipment);
        assertThat(noDowntimeBody).containsEntry("active_downtime", null);
        assertThat((List<?>) noDowntimeBody.get("open_work_orders")).isEmpty();

        catalogRepository.addActiveDowntime(10L,
                new ActiveDowntimeRecord(5L, T0, "设备故障停机", "active"));
        catalogRepository.addOpenWorkOrder(10L,
                new OpenWorkOrderRecord(20L, "WO-20261217-0001", "in_progress", "overheat"));

        HttpResponse<String> withDowntime = get("/api/scan/token-active", operatorToken);
        assertThat(withDowntime.statusCode()).isEqualTo(200);
        Map<String, Object> withDowntimeBody = json(withDowntime);
        Map<String, Object> downtime = map(withDowntimeBody.get("active_downtime"));
        assertThat(downtime.keySet()).containsExactlyInAnyOrder("id", "started_at", "reason", "status");
        assertThat(longValue(downtime, "id")).isEqualTo(5L);
        JsonAssertions.assertFields(downtime, "started_at", "2026-12-17T01:00:00Z",
                "reason", "设备故障停机", "status", "active");
        List<Map<String, Object>> openOrders = mapList(withDowntimeBody.get("open_work_orders"));
        assertThat(openOrders).hasSize(1);
        assertThat(openOrders.getFirst().keySet())
                .containsExactlyInAnyOrder("id", "order_no", "status", "fault_type_code");
        assertThat(longValue(openOrders.getFirst(), "id")).isEqualTo(20L);
        JsonAssertions.assertFields(openOrders.getFirst(), "order_no", "WO-20261217-0001",
                "status", "in_progress", "fault_type_code", "overheat");
        HttpResponse<String> unknown = get("/api/scan/does-not-exist", operatorToken);
        assertTraceEnvelope(unknown, assertError(unknown, 404, "NOT_FOUND"));
        catalogRepository.addQrToken("token-old", 10L, true);
        catalogRepository.revokeToken("token-old");
        catalogRepository.addQrToken("token-new", 10L, true);
        assertThat(get("/api/scan/token-old", operatorToken).statusCode()).isEqualTo(404);
        HttpResponse<String> newToken = get("/api/scan/token-new", operatorToken);
        assertThat(newToken.statusCode()).isEqualTo(200);
        assertThat(json(newToken).get("equipment")).isInstanceOf(Map.class);
    }

    @Test
    void scanOnlyReturnsOpenOrdersVisibleToCurrentRole() throws Exception {
        EquipmentRecord equipment = equipment(10L, "CP-01-001", "1号空压机", "workshop_1");
        catalogRepository.addEquipment(equipment);
        catalogRepository.addQrToken("token-visible", 10L, true);
        long sameWorkshopOperator = userRepository.addUser(
                "operator_same", "同车间操作工", "DemoPass123", Role.OPERATOR, "workshop_1", true);
        long otherWorkshopOperator = userRepository.addUser(
                "operator_other", "他车间操作工", "DemoPass123", Role.OPERATOR, "workshop_2", true);
        long reporterOperator = userRepository.addUser(
                "operator_reporter", "报修操作工", "DemoPass123", Role.OPERATOR, "workshop_2", true);
        long assignedTechnician = userRepository.addUser(
                "tech_assigned", "指派维修工", "DemoPass123", Role.TECHNICIAN, "workshop_1", true);
        long otherTechnician = userRepository.addUser(
                "tech_other", "其他维修工", "DemoPass123", Role.TECHNICIAN, "workshop_1", true);
        long storekeeper = userRepository.addUser(
                "storekeeper1", "备件员", "DemoPass123", Role.STOREKEEPER, null, true);
        long supervisor = userRepository.addUser(
                "supervisor1", "主管", "DemoPass123", Role.SUPERVISOR, null, true);
        catalogRepository.addOpenWorkOrder(10L,
                new OpenWorkOrderRecord(20L, "WO-20261217-0001", "in_progress", "overheat",
                        reporterOperator, assignedTechnician, false));
        catalogRepository.addOpenWorkOrder(10L,
                new OpenWorkOrderRecord(21L, "WO-20261217-0002", "assigned", "noise",
                        sameWorkshopOperator, null, true));

        Map<String, String> tokens = Map.ofEntries(
                Map.entry("operator_same_workshop", token(sameWorkshopOperator, "operator_same", Role.OPERATOR, "workshop_1")),
                Map.entry("operator_other_workshop", token(otherWorkshopOperator, "operator_other", Role.OPERATOR, "workshop_2")),
                Map.entry("operator_reporter", token(reporterOperator, "operator_reporter", Role.OPERATOR, "workshop_2")),
                Map.entry("technician_assigned", token(assignedTechnician, "tech_assigned", Role.TECHNICIAN, "workshop_1")),
                Map.entry("technician_other", token(otherTechnician, "tech_other", Role.TECHNICIAN, "workshop_1")),
                Map.entry("storekeeper", token(storekeeper, "storekeeper1", Role.STOREKEEPER, null)),
                Map.entry("supervisor", token(supervisor, "supervisor1", Role.SUPERVISOR, null)));

        assertThat(openOrderIds(get("/api/scan/token-visible", tokens.get("operator_same_workshop"))))
                .containsExactly(20L, 21L);
        assertThat(openOrderIds(get("/api/scan/token-visible", tokens.get("operator_other_workshop"))))
                .isEmpty();
        assertThat(openOrderIds(get("/api/scan/token-visible", tokens.get("operator_reporter"))))
                .containsExactly(20L);
        assertThat(openOrderIds(get("/api/scan/token-visible", tokens.get("technician_assigned"))))
                .containsExactly(20L);
        assertThat(openOrderIds(get("/api/scan/token-visible", tokens.get("technician_other"))))
                .isEmpty();
        assertThat(openOrderIds(get("/api/scan/token-visible", tokens.get("storekeeper"))))
                .containsExactly(21L);
        assertThat(openOrderIds(get("/api/scan/token-visible", tokens.get("supervisor"))))
                .containsExactly(20L, 21L);
    }

    private List<Long> openOrderIds(HttpResponse<String> response) {
        assertThat(response.statusCode()).isEqualTo(200);
        return mapList(json(response).get("open_work_orders")).stream()
                .map(item -> longValue(item, "id"))
                .toList();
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
            JsonAssertions.assertFields(body, "page", 1, "size", 20, "total", 3);
            List<Map<String, Object>> items = mapList(body.get("items"));
            assertThat(items).hasSize(3);
            assertThat(items.getFirst().keySet()).containsExactlyInAnyOrder(
                    "id", "asset_code", "name", "equipment_type", "workshop", "location",
                    "criticality", "status", "commissioned_on", "created_at", "updated_at");
            assertThat(items.getFirst()).containsEntry("commissioned_on", null);
        }

        HttpResponse<String> secondPage = get("/api/equipment?page=2&size=2", tokens.get("operator"));
        assertThat(secondPage.statusCode()).isEqualTo(200);
        Map<String, Object> pageBody = json(secondPage);
        JsonAssertions.assertFields(pageBody, "page", 2, "size", 2, "total", 3);
        List<Map<String, Object>> pageItems = mapList(pageBody.get("items"));
        assertThat(pageItems).hasSize(1);
        assertThat(longValue(pageItems.getFirst(), "id")).isEqualTo(1L);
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
        assertTraceEnvelope(missing, assertError(missing, 404, "NOT_FOUND"));
        HttpResponse<String> zero = get("/api/equipment/0", technicianToken);
        assertError(zero, 400, "VALIDATION_ERROR");
        HttpResponse<String> nonNumeric = get("/api/equipment/not-a-number", technicianToken);
        assertError(nonNumeric, 400, "VALIDATION_ERROR");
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
        List<Map<String, Object>> items = mapList(body.get("items"));
        assertThat(items).hasSize(1);
        assertThat(items.getFirst().keySet())
                .containsExactlyInAnyOrder("code", "name", "default_priority", "equipment_type");
        JsonAssertions.assertFields(items.getFirst(), "code", "overheat", "name", "排气温度高",
                "default_priority", "urgent", "equipment_type", "air_compressor");
        assertThat(items.getFirst()).doesNotContainKey("aliases");
    }

    @Test
    void allFourRolesCanReadScanEquipmentDetailAndFaultTypes() throws Exception {
        EquipmentRecord equipment = equipment(10L, "CP-01-001", "1号空压机", "workshop_1");
        catalogRepository.addEquipment(equipment);
        catalogRepository.addQrToken("token-all-roles", 10L, true);
        catalogRepository.addFaultType(
                new FaultTypeRecord("overheat", "排气温度高", "urgent", "air_compressor"), true);
        long operatorId = userRepository.addUser(
                "operator1", "操作工", "DemoPass123", Role.OPERATOR, "workshop_1", true);
        long technicianId = userRepository.addUser(
                "technician1", "维修工", "DemoPass123", Role.TECHNICIAN, "workshop_1", true);
        long supervisorId = userRepository.addUser(
                "supervisor1", "主管", "DemoPass123", Role.SUPERVISOR, null, true);
        long storekeeperId = userRepository.addUser(
                "storekeeper1", "备件员", "DemoPass123", Role.STOREKEEPER, null, true);
        Map<String, String> tokens = Map.of(
                "operator", token(operatorId, "operator1", Role.OPERATOR, "workshop_1"),
                "technician", token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1"),
                "supervisor", token(supervisorId, "supervisor1", Role.SUPERVISOR, null),
                "storekeeper", token(storekeeperId, "storekeeper1", Role.STOREKEEPER, null));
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
        List<Map<String, Object>> items = mapList(body.get("items"));
        assertThat(items).hasSize(2);
        assertThat(items.getFirst().keySet())
                .containsExactlyInAnyOrder("id", "display_name", "workshop", "enabled");
        assertThat(longValue(items.getFirst(), "id")).isEqualTo(enabledTechId);
        JsonAssertions.assertFields(items.getFirst(), "display_name", "启用维修工",
                "workshop", "workshop_1", "enabled", true);
        assertThat(items.get(1)).containsEntry("workshop", null);
        assertThat(items).noneMatch(item -> "禁用维修工".equals(item.get("display_name")));
        assertThat(items).noneMatch(item -> "操作工".equals(item.get("display_name")));

        for (String forbiddenToken : List.of(operatorToken, technicianToken, storekeeperToken)) {
            HttpResponse<String> forbidden = get("/api/users?role=technician", forbiddenToken);
            assertTraceEnvelope(forbidden, assertError(forbidden, 403, "FORBIDDEN"));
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
        assertThat(longValue(body, "id")).isEqualTo(equipment.id());
        JsonAssertions.assertFields(body, "asset_code", equipment.assetCode(), "name", equipment.name(),
                "equipment_type", equipment.equipmentType(), "workshop", equipment.workshop());
        JsonAssertions.assertFields(body, "location", equipment.location(), "criticality", equipment.criticality(),
                "status", equipment.status(), "commissioned_on", equipment.commissionedOn().toString());
        JsonAssertions.assertFields(body, "created_at", "2026-12-17T01:00:00Z", "updated_at", "2026-12-17T01:00:00Z");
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
