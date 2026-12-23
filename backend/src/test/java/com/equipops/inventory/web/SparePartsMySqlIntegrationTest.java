package com.equipops.inventory.web;

import static com.equipops.testsupport.TestValues.*;
import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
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
import org.springframework.http.HttpStatus;
import org.springframework.transaction.PlatformTransactionManager;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.equipops.bootstrap.DatabaseSeeder;
import com.equipops.inventory.InventoryActor;
import com.equipops.inventory.InventoryService;
import com.equipops.shared.canonical.HashService;
import com.equipops.shared.idempotency.CommandResult;
import com.equipops.shared.idempotency.IdempotencyConstants;
import com.equipops.shared.idempotency.IdempotencyRequest;
import com.equipops.shared.idempotency.IdempotencyResult;
import com.equipops.shared.idempotency.IdempotentCommandExecutor;
import com.equipops.shared.idempotency.JdbcIdempotencyStore;
import com.equipops.shared.idempotency.SpringIdempotencyTransactionRunner;
import com.equipops.shared.security.Role;
import com.equipops.shared.web.ApiException;
import com.equipops.testsupport.MutableClock;
import com.equipops.testsupport.MySqlTestSupport;
import com.equipops.testsupport.OpenApiSchemaValidator;
import com.equipops.testsupport.OwnerExpiringIdempotencyStore;
import com.equipops.testsupport.JsonAssertions;
import com.equipops.testsupport.JdbcRowAssertions;

/**
 * Real MySQL 8.4 verification of spare-part read projections, opening stock
 * seed, receive/idempotency/concurrency C-11/C-14, reservation locking,
 * conditional stock updates, C-02 concurrency, audit rows and invariants I-01/I-02.
 * Skipped when Docker is not available.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "JWT_SECRET=mysql-spare-parts-jwt-secret-at-least-32-bytes"
        })
@Import(SparePartsMySqlIntegrationTest.TestClockConfig.class)
class SparePartsMySqlIntegrationTest extends MySqlTestSupport {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");
    private static final String RECEIVE_ENDPOINT = "POST /api/spare-parts/{id}/receive";
    private static final String RESERVE_ENDPOINT = "POST /api/work-orders/{id}/reservations";

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4").withDatabaseName("equipops").withUsername("equipops")
            .withPassword("equipops_test");

    @DynamicPropertySource
    static void mysqlProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
    }

    @Autowired
    private MutableClock clock;

    @Autowired
    private InventoryService inventoryService;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private long operatorId;
    private long technicianId;
    private long supervisorId;
    private long storekeeperId;
    private long oilId;
    private long filterId;
    private String operatorToken;
    private String technicianToken;
    private String supervisorToken;
    private String storekeeperToken;

    @BeforeEach
    void resetDatabaseAndClock() throws Exception {
        clock.setInstant(T0);
        cleanupBusinessRows();
        seedDatabase();
        operatorId = userId("operator1");
        technicianId = userId("technician1");
        supervisorId = userId("supervisor1");
        storekeeperId = userId("storekeeper1");
        oilId = partId("SP-OIL-001");
        filterId = partId("SP-FILTER-001");
        operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        storekeeperToken = token(storekeeperId, "storekeeper1", Role.STOREKEEPER, null);
    }

    @Test
    void openingSeedAndReadEndpointsUseMysqlRowsWithRoleProjections() throws Exception {
        DatabaseSeeder.seed(dataSource, PASSWORD);
        DatabaseSeeder.seed(dataSource, PASSWORD);
        assertThat(countWhere("stock_movement", "1 = 1")).isEqualTo(1);
        assertThat(countWhere("audit_log", "action = 'spare_part.received'")).isEqualTo(1);
        Map<String, Object> openingMovement = jdbcTemplate.queryForMap("select m.*, p.part_code from stock_movement m "
                        + "join spare_part p on p.id = m.part_id");
        long openingMovementId = JdbcRowAssertions.longValue(openingMovement, "id");
        JdbcRowAssertions.assertFields(openingMovement, "part_code", "SP-OIL-001", "work_order_id", null,
                "reservation_id", null, "type", "receive", "operator_id", storekeeperId,
                "note", "期初库存");
        assertThat((BigDecimal) openingMovement.get("quantity")).isEqualByComparingTo("3.00");
        assertThat(countWhere("stock_movement", "part_id = " + filterId)).isZero();
        Map<String, Object> openingAudit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'spare_part.received'");
        JdbcRowAssertions.assertFields(openingAudit, "actor_id", storekeeperId, "actor_role", "storekeeper",
                "object_type", "spare_part", "object_id", oilId);
        Map<String, Object> openingAfter = parseJson(openingAudit.get("after"));
        JsonAssertions.assertFields(openingAfter, "part_id", oilId, "movement_id", openingMovementId, "quantity", "3.00", "note", "期初库存",
                "on_hand_quantity", "3.00", "reserved_quantity", "0.00",
                "available_quantity", "3.00");
        Map<String, Object> oilPart = partRow(oilId);
        assertDecimals(oilPart, "on_hand_quantity", "3.00", "reserved_quantity", "0.00", "available_quantity", "3.00");
        Map<String, Object> filterPart = partRow(filterId);
        assertDecimals(filterPart, "on_hand_quantity", "0.00", "available_quantity", "0.00");
        assertInventoryInvariants();

        assertThat(get("/api/spare-parts", null).statusCode()).isEqualTo(401);
        assertError(get("/api/spare-parts", operatorToken), 403, "FORBIDDEN");
        Map<String, Object> technicianBody = jsonOf(get("/api/spare-parts", technicianToken), 200);
        assertPage(technicianBody, 1, 20, 2);
        List<Map<String, Object>> technicianItems = mapList(technicianBody.get("items"));
        assertThat(technicianItems).hasSize(2);
        assertThat(technicianItems).allSatisfy(item -> assertThat(item.keySet()).containsExactlyInAnyOrder(
                "id", "part_code", "name", "unit", "available_quantity"));
        assertThat(technicianItems).anySatisfy(item -> JsonAssertions.assertFields(item,
                "part_code", "SP-OIL-001", "available_quantity", "3.00"));
        assertThat(technicianItems).anySatisfy(item -> JsonAssertions.assertFields(item,
                "part_code", "SP-FILTER-001", "available_quantity", "0.00"));
        Map<String, Object> supervisorBody = jsonOf(get("/api/spare-parts?page=1&size=1", supervisorToken), 200);
        assertPage(supervisorBody, 1, 1, 2);
        List<Map<String, Object>> supervisorItems = mapList(supervisorBody.get("items"));
        assertThat(supervisorItems).hasSize(1);
        Map<String, Object> supervisorItem = supervisorItems.getFirst();
        assertThat(supervisorItem.keySet()).containsExactlyInAnyOrder(
                "id", "part_code", "name", "specification", "unit", "warehouse",
                "on_hand_quantity", "reserved_quantity", "available_quantity",
                "issued_quantity", "returned_quantity", "safety_stock", "currency",
                "unit_price", "created_at", "updated_at");
        assertThat(supervisorItem.get("created_at")).isNotNull();
        assertThat((String) supervisorItem.get("created_at")).endsWith("Z");
        Map<String, Object> allSupervisor = jsonOf(get("/api/spare-parts", supervisorToken), 200);
        List<Map<String, Object>> allItems = mapList(allSupervisor.get("items"));
        assertThat(allItems).anySatisfy(item -> JsonAssertions.assertFields(item, "id", oilId, "part_code", "SP-OIL-001", "name", "空压机油",
                "specification", "20L/桶", "unit", "桶", "warehouse", "备件库",
                "on_hand_quantity", "3.00", "reserved_quantity", "0.00",
                "available_quantity", "3.00", "issued_quantity", "0.00",
                "returned_quantity", "0.00", "safety_stock", "2.00",
                "currency", "CNY", "unit_price", "320.00"));
        Map<String, Object> storekeeperList = jsonOf(get("/api/spare-parts", storekeeperToken), 200);
        assertThat(mapList(storekeeperList.get("items"))).allSatisfy(item ->
                assertThat(item.keySet()).contains("unit_price", "currency"));

        for (String invalidQuery : List.of("page=0", "size=0", "size=101", "page=abc")) {
            HttpResponse<String> invalid = get("/api/spare-parts?" + invalidQuery, supervisorToken);
            assertThat(invalid.statusCode()).as(invalidQuery).isEqualTo(400);
            assertThat(json(invalid).get("code")).isEqualTo("VALIDATION_ERROR");
        }
        assertStatus(get("/api/spare-parts/" + oilId + "/movements", null), 401);
        assertStatus(get("/api/spare-parts/" + oilId + "/movements", technicianToken), 403);
        assertStatus(get("/api/spare-parts/" + oilId + "/movements", operatorToken), 403);
        assertError(get("/api/spare-parts/99999/movements", supervisorToken), 404, "NOT_FOUND");
        assertStatus(get("/api/spare-parts/0/movements", supervisorToken), 400);
        assertStatus(get("/api/spare-parts/abc/movements", supervisorToken), 400);
        assertStatus(get("/api/spare-parts/" + oilId + "/movements?size=101", supervisorToken), 400);
        Map<String, Object> movementsBody = jsonOf(get("/api/spare-parts/" + oilId + "/movements", supervisorToken), 200);
        assertThat(movementsBody.keySet()).containsExactlyInAnyOrder("items", "page", "size", "total");
        assertThat(intValue(movementsBody, "total")).isEqualTo(1);
        List<Map<String, Object>> movementItems = mapList(movementsBody.get("items"));
        assertThat(movementItems).hasSize(1);
        Map<String, Object> movementItem = movementItems.getFirst();
        assertThat(movementItem.keySet()).containsExactlyInAnyOrder("id", "part_id", "work_order_id", "reservation_id", "type",
                "quantity", "operator_id", "note", "created_at");
        JsonAssertions.assertFields(movementItem, "id", openingMovementId, "part_id", oilId,
                "work_order_id", null, "reservation_id", null, "type", "receive",
                "quantity", "3.00", "operator_id", storekeeperId, "note", "期初库存");
        assertThat(movementItem.get("created_at")).isNotNull();
        assertThat(countWhere("stock_movement", "part_id = " + oilId
                + " and `type` = 'receive' and quantity = 3.00 and note = '期初库存'")).isEqualTo(1);
        assertThat(countWhere("stock_movement", "part_id = " + filterId)).isZero();
        Map<String, Object> filterMovements = jsonOf(get("/api/spare-parts/" + filterId + "/movements", storekeeperToken), 200);
        assertThat(intValue(filterMovements, "total")).isZero();
        assertThat(mapList(filterMovements.get("items"))).isEmpty();
    }

    @Test
    void receiveWritesMysqlMovementAuditIdempotencyAndConcurrentC11C14() throws Exception {
        String filterPath = "/api/spare-parts/" + filterId + "/receive";
        String filterBody = "{\"quantity\":\"2.00\",\"note\":\"补货\"}";
        assertStatus(postJson(filterPath, filterBody, null, "mysql-receive-unauth", Map.of()), 401);
        assertForbidden(filterPath, filterBody, "mysql-receive-forbid", operatorToken, technicianToken, supervisorToken);
        assertError(postJson(filterPath, filterBody, storekeeperToken, null, Map.of()), 400, "IDEMPOTENCY_KEY_REQUIRED");
        assertValidationBodies(filterPath, storekeeperToken, "mysql-receive-invalid", List.of(
                "{}", "{\"quantity\":\"0\"}", "{\"quantity\":\"-1\"}", "{\"quantity\":\"1.234\"}",
                "{\"quantity\":\"1e2\"}", "{\"quantity\":1}", "{\"quantity\":\"1\",\"note\":1}",
                "{\"quantity\":\"1\",\"extra\":true}", "{\"quantity\":\"1\",\"quantity\":\"2\"}"));
        assertStatus(postJson("/api/spare-parts/99999/receive", filterBody, storekeeperToken,
                "mysql-receive-missing", Map.of()), 404);
        assertStatus(postJson("/api/spare-parts/0/receive", filterBody, storekeeperToken, "mysql-receive-zero", Map.of()), 400);
        assertThat(countWhere("stock_movement", "part_id = " + filterId)).isZero();
        assertThat(countWhere("audit_log", "action = 'spare_part.received'")).isEqualTo(1);
        assertThat(countWhere("idempotency_record", "endpoint = '" + RECEIVE_ENDPOINT + "'")).isZero();
        HttpResponse<String> received = postJson(filterPath, filterBody, storekeeperToken,
                "mysql-receive-0001", Map.of("X-Trace-Id", "trace-mysql-receive-0001"));
        assertStatus(received, 200);
        assertThat(received.headers().firstValue("Idempotent-Replay")).isEmpty();
        Map<String, Object> receivedBody = json(received);
        assertThat(receivedBody.keySet()).containsExactlyInAnyOrder("spare_part", "movement");
        Map<String, Object> receivedPart = map(receivedBody.get("spare_part"));
        JsonAssertions.assertFields(receivedPart, "part_code", "SP-FILTER-001", "on_hand_quantity", "2.00",
                "reserved_quantity", "0.00", "available_quantity", "2.00");
        Map<String, Object> receivedMovement = map(receivedBody.get("movement"));
        long movementId = longValue(receivedMovement, "id");
        JsonAssertions.assertFields(receivedMovement, "type", "receive", "quantity", "2.00", "note", "补货",
                "created_at", "2026-12-17T01:00:00Z", "work_order_id", null,
                "reservation_id", null, "operator_id", storekeeperId);
        Map<String, Object> filterRow = partRow(filterId);
        assertDecimals(filterRow, "on_hand_quantity", "2.00", "reserved_quantity", "0.00", "available_quantity", "2.00");
        assertThat(timestamp(filterRow.get("updated_at"))).isEqualTo(T0);
        Map<String, Object> filterMovementRow = jdbcTemplate.queryForMap("select * from stock_movement where id = ?", movementId);
        JdbcRowAssertions.assertFields(filterMovementRow, "part_id", filterId, "work_order_id", null,
                "reservation_id", null, "type", "receive", "operator_id", storekeeperId,
                "note", "补货");
        assertDecimals(filterMovementRow, "quantity", "2.00");
        assertThat(timestamp(filterMovementRow.get("created_at"))).isEqualTo(T0);

        Map<String, Object> filterAudit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'spare_part.received' and object_id = ?", filterId);
        JdbcRowAssertions.assertFields(filterAudit, "actor_id", storekeeperId, "actor_role", "storekeeper",
                "object_type", "spare_part", "trace_id", "trace-mysql-receive-0001");
        assertThat(filterAudit.get("ip")).isNotNull();
        assertThat(timestamp(filterAudit.get("created_at"))).isEqualTo(T0);
        JsonAssertions.assertFields(parseJson(filterAudit.get("before")), "on_hand_quantity", "0.00",
                "available_quantity", "0.00", "reserved_quantity", "0.00");
        JsonAssertions.assertFields(parseJson(filterAudit.get("after")), "part_id", filterId,
                "movement_id", movementId, "quantity", "2.00", "note", "补货",
                "on_hand_quantity", "2.00", "reserved_quantity", "0.00",
                "available_quantity", "2.00");
        Map<String, Object> idem = idempotencyRow(storekeeperId, RECEIVE_ENDPOINT, "mysql-receive-0001");
        JdbcRowAssertions.assertFields(idem, "state", "completed", "request_hash", HashService.requestHash("POST", filterPath, null, filterBody),
                "response_status", 200, "completed_at", T0, "expires_at", T0.plusSeconds(86400));
        assertThat(jsonText(idem.get("response_body"))).contains("SP-FILTER-001");
        HttpResponse<String> replay = postJson(filterPath, "{ \"note\" : \"补货\", \"quantity\" : \"2.00\" }",
                storekeeperToken, "mysql-receive-0001", Map.of());
        assertStatus(replay, 200);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(replay)).isEqualTo(receivedBody);
        assertThat(countWhere("stock_movement", "part_id = " + filterId)).isEqualTo(1);
        assertThat(countWhere("audit_log", "action = 'spare_part.received' and object_id = " + filterId)).isEqualTo(1);
        assertError(postJson(filterPath, "{\"quantity\":\"1.00\"}", storekeeperToken,
                "mysql-receive-0001", Map.of()), 409, "IDEMPOTENCY_KEY_CONFLICT");
        String oilPath = "/api/spare-parts/" + oilId + "/receive";
        String c11Body = "{\"quantity\":\"1.00\",\"note\":\"并发1\"}";
        int concurrency = 10;
        List<HttpResponse<String>> c11Responses = runConcurrently(concurrency, index ->
                () -> postJson(oilPath, c11Body, storekeeperToken, "mysql-c11-receive-0001", Map.of()));
        assertThat(c11Responses).allSatisfy(response -> assertThat(response.statusCode()).isIn(200, 409));
        List<HttpResponse<String>> c11Successes = statusResponses(c11Responses, 200);
        List<HttpResponse<String>> firstSuccesses = c11Successes.stream()
                .filter(response -> response.headers().firstValue("Idempotent-Replay").isEmpty()).toList();
        assertThat(firstSuccesses).hasSize(1);
        HttpResponse<String> firstSuccess = firstSuccesses.getFirst();
        List<HttpResponse<String>> c11Replays = c11Successes.stream()
                .filter(response -> response.headers().firstValue("Idempotent-Replay").map("true"::equals).orElse(false))
                .toList();
        assertThat(c11Replays).hasSize(c11Successes.size() - 1);
        assertThat(c11Replays).allSatisfy(response ->
                assertThat(response.body()).isEqualTo(firstSuccess.body()));
        assertThat(statusResponses(c11Responses, 409)).allSatisfy(response ->
                assertThat(json(response).get("code")).isEqualTo("IDEMPOTENCY_IN_PROGRESS"));
        assertPartQuantity(oilId, "on_hand_quantity", "4.00");
        assertThat(countWhere("stock_movement", "part_id = " + oilId)).isEqualTo(2);
        assertThat(countWhere("audit_log", "action = 'spare_part.received' and object_id = " + oilId)).isEqualTo(2);
        assertThat(countWhere("idempotency_record", "actor_id = " + storekeeperId + " and endpoint = '" + RECEIVE_ENDPOINT
                + "' and idempotency_key = 'mysql-c11-receive-0001' and state = 'completed'"))
                .isEqualTo(1);
        String c14Body = "{\"quantity\":\"1.00\",\"note\":\"并发2\"}";
        List<HttpResponse<String>> c14Responses = runConcurrently(concurrency, index ->
                () -> postJson(oilPath, c14Body, storekeeperToken,
                        "mysql-c14-receive-" + String.format("%02d", index), Map.of()));
        assertThat(c14Responses).allSatisfy(response -> assertThat(response.statusCode()).isEqualTo(200));
        Map<String, Object> oilAfter = partRow(oilId);
        assertDecimals(oilAfter, "on_hand_quantity", "14.00", "reserved_quantity", "0.00", "available_quantity", "14.00");
        assertThat(countWhere("stock_movement", "part_id = " + oilId)).isEqualTo(12);
        assertThat(countWhere("audit_log", "action = 'spare_part.received' and object_id = " + oilId)).isEqualTo(12);
        assertThat(countWhere("audit_log", "action = 'spare_part.received' and object_id = " + filterId)).isEqualTo(1);
        assertThat(countWhere("idempotency_record", "state = 'processing'")).isZero();
        assertInventoryInvariants();
    }

    @Test
    void reservationsMysqlRowsProjectionsIdempotencyTransitionAuditAndC02() throws Exception {
        insertUser("technician2", "另一维修工", "technician", "workshop_1");
        long otherTechnicianId = userId("technician2");
        String otherTechnicianToken = token(otherTechnicianId, "technician2", Role.TECHNICIAN, "workshop_1");
        long acceptedOrderId = createAcceptedOrder("CP-01-001", "overheat", "设备高温", "res-0001");
        String reservePath = "/api/work-orders/" + acceptedOrderId + "/reservations";
        String reserveBody = reservationBody(oilId, "1.50");
        assertStatus(postJson(reservePath, reserveBody, null, "mysql-reserve-unauth", Map.of()), 401);
        assertForbidden(reservePath, reserveBody, "mysql-reserve-forbid", operatorToken, supervisorToken, storekeeperToken);
        assertError(postJson(reservePath, reserveBody, otherTechnicianToken, "mysql-reserve-other", Map.of()), 404, "NOT_FOUND");
        assertError(postJson(reservePath, reserveBody, technicianToken, null, Map.of()), 400, "IDEMPOTENCY_KEY_REQUIRED");
        assertValidationBodies(reservePath, technicianToken, "mysql-reserve-invalid", List.of("{}", "{\"part_id\":" + oilId + "}",
                "{\"part_id\":0,\"quantity\":\"1.00\"}",
                "{\"part_id\":" + oilId + ",\"quantity\":\"0\"}",
                "{\"part_id\":" + oilId + ",\"quantity\":\"1.234\"}",
                "{\"part_id\":" + oilId + ",\"quantity\":1.0}",
                "{\"part_id\":" + oilId + ",\"quantity\":\"1.00\",\"extra\":true}"));
        assertStatus(postJson("/api/work-orders/0/reservations", reserveBody, technicianToken,
                "mysql-reserve-zero", Map.of()), 400);
        assertStatus(postJson("/api/work-orders/99999/reservations", reserveBody, technicianToken,
                "mysql-reserve-missing", Map.of()), 404);
        long assignedOrderId = createManualOrder(operatorToken, "CP-01-003", "vibration", "已派单未接单");
        assertStatus(postJson("/api/work-orders/" + assignedOrderId + "/dispatch",
                "{\"technician_id\":" + technicianId + "}", supervisorToken,
                "mysql-reserve-dispatch-0001", Map.of()), 200);
        assertError(postJson("/api/work-orders/" + assignedOrderId + "/reservations", reserveBody,
                technicianToken, "mysql-reserve-state-assigned", Map.of()), 409, "INVALID_TRANSITION");
        Map<String, Object> assignedRejectAudit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'work_order.transition_rejected' "
                        + "and object_id = ?", assignedOrderId);
        assertThat(parseJson(assignedRejectAudit.get("before")).get("status")).isEqualTo("assigned");
        Map<String, Object> assignedRejectAfter = parseJson(assignedRejectAudit.get("after"));
        JsonAssertions.assertFields(assignedRejectAfter, "attempted_action", "reserve", "expected_from", "accepted/in_progress/paused/returned",
                "error_code", "INVALID_TRANSITION", "to_status", null);
        long selfReportedOrderId = createManualOrder(technicianToken, "CP-01-002", "noise", "维修工自报");
        assertThat(jdbcTemplate.queryForObject("select status from work_order where id = ?", String.class, selfReportedOrderId))
                .isEqualTo("pending_dispatch");
        assertError(postJson("/api/work-orders/" + selfReportedOrderId + "/reservations", reserveBody,
                technicianToken, "mysql-reserve-state-pending", Map.of()), 404, "NOT_FOUND");
        assertThat(countWhere("audit_log", "action = 'work_order.transition_rejected' and object_id = " + selfReportedOrderId))
                .isZero();
        assertThat(countWhere("spare_part_reservation", "1 = 1")).isZero();
        assertPartQuantity(oilId, "reserved_quantity", "0.00");
        assertThat(countWhere("audit_log", "action = 'spare_part.reserved'")).isZero();

        HttpResponse<String> reserved = postJson(reservePath, reserveBody, technicianToken,
                "mysql-reserve-0001", Map.of("X-Trace-Id", "trace-mysql-reserve-0001"));
        assertStatus(reserved, 201);
        assertThat(reserved.headers().firstValue("Idempotent-Replay")).isEmpty();
        Map<String, Object> reservedBody = json(reserved);
        assertThat(reservedBody.keySet()).containsExactlyInAnyOrder("id", "work_order_id", "part_id", "part_code", "name", "unit",
                "quantity", "issued_quantity", "released_quantity", "returned_quantity",
                "status", "created_by", "created_at", "updated_at");
        assertThat(reservedBody).doesNotContainKeys("unit_price", "currency");
        long reservationId = longValue(reservedBody, "id");
        JsonAssertions.assertFields(reservedBody, "work_order_id", acceptedOrderId, "part_id", oilId,
                "part_code", "SP-OIL-001", "name", "空压机油", "unit", "桶",
                "quantity", "1.50", "issued_quantity", "0.00", "released_quantity", "0.00",
                "returned_quantity", "0.00", "status", "active", "created_by", technicianId,
                "created_at", "2026-12-17T01:00:00Z", "updated_at", "2026-12-17T01:00:00Z");
        Map<String, Object> oilAfter = partRow(oilId);
        assertDecimals(oilAfter, "on_hand_quantity", "3.00", "reserved_quantity", "1.50", "available_quantity", "1.50");
        assertThat(timestamp(oilAfter.get("updated_at"))).isEqualTo(T0);
        Map<String, Object> reservationRow = reservationRow(reservationId);
        JdbcRowAssertions.assertFields(reservationRow, "work_order_id", acceptedOrderId, "part_id", oilId,
                "status", "active", "created_by", technicianId);
        assertDecimals(reservationRow, "quantity", "1.50", "issued_quantity", "0.00",
                "released_quantity", "0.00", "returned_quantity", "0.00");
        assertThat(timestamp(reservationRow.get("created_at"))).isEqualTo(T0);
        assertThat(timestamp(reservationRow.get("updated_at"))).isEqualTo(T0);

        Map<String, Object> reservedAudit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'spare_part.reserved' and object_id = ?",
                acceptedOrderId);
        JdbcRowAssertions.assertFields(reservedAudit, "actor_id", technicianId, "actor_role", "technician",
                "object_type", "work_order", "trace_id", "trace-mysql-reserve-0001");
        assertThat(timestamp(reservedAudit.get("created_at"))).isEqualTo(T0);
        JsonAssertions.assertFields(parseJson(reservedAudit.get("before")), "on_hand_quantity", "3.00",
                "reserved_quantity", "0.00", "available_quantity", "3.00");
        JsonAssertions.assertFields(parseJson(reservedAudit.get("after")), "part_id", oilId, "reservation_id", reservationId, "quantity", "1.50",
                "reservation_status", "active", "on_hand_quantity", "3.00",
                "reserved_quantity", "1.50", "available_quantity", "1.50");
        Map<String, Object> idem = idempotencyRow(technicianId, RESERVE_ENDPOINT, "mysql-reserve-0001");
        JdbcRowAssertions.assertFields(idem, "state", "completed", "request_hash", HashService.requestHash("POST", reservePath, null, reserveBody),
                "response_status", 201, "completed_at", T0);
        assertThat(jsonText(idem.get("response_body"))).contains("SP-OIL-001");
        HttpResponse<String> replay = postJson(reservePath, "{\"quantity\":\"1.50\",\"part_id\":" + oilId + "}", technicianToken,
                "mysql-reserve-0001", Map.of());
        assertStatus(replay, 201);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        Map<String, Object> replayBody = json(replay);
        assertThat(replayBody).isEqualTo(reservedBody);
        assertThat(replayBody.keySet()).doesNotContain("unit_price", "currency");
        assertThat(countWhere("spare_part_reservation", "work_order_id = " + acceptedOrderId)).isEqualTo(1);
        assertThat(countWhere("audit_log", "action = 'spare_part.reserved'")).isEqualTo(1);
        assertError(postJson(reservePath, "{\"part_id\":" + oilId + ".0,\"quantity\":\"1.50\"}",
                technicianToken, "mysql-reserve-0001", Map.of()), 400, "VALIDATION_ERROR");
        Map<String, Object> intactIdem = idempotencyRow(technicianId, RESERVE_ENDPOINT, "mysql-reserve-0001");
        JdbcRowAssertions.assertFields(intactIdem, "state", "completed", "response_status", 201, "request_hash",
                HashService.requestHash("POST", reservePath, null, reserveBody));
        assertThat(jsonText(intactIdem.get("response_body"))).contains("SP-OIL-001");
        assertThat(countWhere("spare_part_reservation", "work_order_id = " + acceptedOrderId)).isEqualTo(1);
        assertThat(countWhere("audit_log", "action = 'spare_part.reserved'")).isEqualTo(1);
        assertPartQuantity(oilId, "reserved_quantity", "1.50");
        assertError(postJson(reservePath, reservationBody(filterId, "1.00"), technicianToken,
                "mysql-reserve-0001", Map.of()), 409, "IDEMPOTENCY_KEY_CONFLICT");
        assertError(postJson(reservePath, reservationBody(filterId, "1.00"), technicianToken,
                "mysql-reserve-stock", Map.of()), 409, "INSUFFICIENT_STOCK");
        assertThat(countWhere("spare_part_reservation", "work_order_id = " + acceptedOrderId)).isEqualTo(1);
        assertPartQuantity(filterId, "reserved_quantity", "0.00");
        assertThat(countWhere("audit_log", "action = 'spare_part.reserved'")).isEqualTo(1);
        assertThat(countWhere("idempotency_record", "endpoint = '" + RESERVE_ENDPOINT
                + "' and idempotency_key = 'mysql-reserve-stock'")).isZero();
        assertStatus(postJson("/api/spare-parts/" + filterId + "/receive",
                "{\"quantity\":\"3.00\",\"note\":\"补货\"}", storekeeperToken,
                "mysql-reserve-receive-filter", Map.of()), 200);
        HttpResponse<String> retriedReserve = postJson(reservePath, reservationBody(filterId, "1.00"),
                technicianToken, "mysql-reserve-stock", Map.of());
        assertStatus(retriedReserve, 201);
        assertThat(retriedReserve.headers().firstValue("Idempotent-Replay")).isEmpty();
        assertPartQuantity(filterId, "reserved_quantity", "1.00");
        assertThat(countWhere("audit_log", "action = 'spare_part.reserved'")).isEqualTo(2);

        long otherWorkshopOrderId = insertOtherWorkshopOrder("CP-02-001", technicianId);
        Map<String, Object> supervisorViewBody = jsonOf(
                get("/api/work-orders/" + acceptedOrderId + "/reservations", supervisorToken), 200);
        assertThat(supervisorViewBody.keySet()).containsExactlyInAnyOrder("reservations", "movements");
        List<Map<String, Object>> supervisorReservations = mapList(supervisorViewBody.get("reservations"));
        assertThat(supervisorReservations).hasSize(2);
        assertThat(supervisorReservations).allSatisfy(item ->
                assertThat(item.keySet()).contains("unit_price", "currency", "work_order_id", "part_id"));
        assertThat(mapList(supervisorViewBody.get("movements"))).isEmpty();
        Map<String, Object> storekeeperView = jsonOf(
                get("/api/work-orders/" + acceptedOrderId + "/reservations", storekeeperToken), 200);
        assertThat(storekeeperView).isEqualTo(supervisorViewBody);
        Map<String, Object> technicianViewBody = jsonOf(
                get("/api/work-orders/" + acceptedOrderId + "/reservations", technicianToken), 200);
        assertThat(technicianViewBody.keySet()).containsExactlyInAnyOrder("reservations", "movements");
        List<Map<String, Object>> technicianReservations = mapList(technicianViewBody.get("reservations"));
        assertThat(technicianReservations).hasSize(2);
        assertThat(technicianReservations).allSatisfy(item -> assertThat(item.keySet()).containsExactlyInAnyOrder(
                        "id", "work_order_id", "part_id", "part_code", "name", "unit",
                        "quantity", "issued_quantity", "released_quantity", "returned_quantity",
                        "status", "created_by", "created_at", "updated_at"));
        assertThat(mapList(technicianViewBody.get("movements"))).isEmpty();
        Map<String, Object> operatorViewBody = jsonOf(
                get("/api/work-orders/" + acceptedOrderId + "/reservations", operatorToken), 200);
        assertThat(operatorViewBody.keySet()).containsExactly("reservations");
        List<Map<String, Object>> operatorReservations = mapList(operatorViewBody.get("reservations"));
        assertThat(operatorReservations).hasSize(2);
        assertThat(operatorReservations).allSatisfy(item -> assertThat(item.keySet()).containsExactlyInAnyOrder(
                        "id", "part_code", "name", "unit", "quantity",
                        "issued_quantity", "returned_quantity", "released_quantity", "status"));
        assertStatus(get("/api/work-orders/" + otherWorkshopOrderId + "/reservations", operatorToken), 404);
        assertStatus(get("/api/work-orders/" + otherWorkshopOrderId + "/reservations", supervisorToken), 200);
        assertStatus(get("/api/work-orders/" + acceptedOrderId + "/reservations", null), 401);
        assertStatus(get("/api/work-orders/0/reservations", supervisorToken), 400);
        assertStatus(get("/api/work-orders/99999/reservations", supervisorToken), 404);
        jdbcTemplate.update("insert into spare_part "
                + "(part_code, name, specification, unit, warehouse, safety_stock, currency, unit_price) "
                + "values ('SP-C02-001', '竞争件', '标准件', '个', '备件库', 0, 'CNY', 10.00)");
        long c02PartId = partId("SP-C02-001");
        assertStatus(postJson("/api/spare-parts/" + c02PartId + "/receive",
                "{\"quantity\":\"1.00\",\"note\":\"补货\"}", storekeeperToken,
                "mysql-c02-receive", Map.of()), 200);
        String c02Body = reservationBody(c02PartId, "1.00");
        int concurrency = 10;
        List<HttpResponse<String>> responses = runConcurrently(concurrency, index ->
                () -> postJson(reservePath, c02Body, technicianToken,
                        "mysql-c02-reserve-" + String.format("%02d", index), Map.of()));
        long createdCount = responses.stream().filter(response -> response.statusCode() == 201).count();
        long conflictCount = responses.stream().filter(response -> response.statusCode() == 409
                        && "INSUFFICIENT_STOCK".equals(json(response).get("code")))
                .count();
        assertThat(createdCount).isEqualTo(1);
        assertThat(conflictCount).isEqualTo(concurrency - 1);
        assertThat(responses).allSatisfy(response ->
                assertThat(response.statusCode()).isIn(201, 409));
        assertDecimals(partRow(c02PartId), "on_hand_quantity", "1.00", "reserved_quantity", "1.00", "available_quantity", "0.00");
        assertThat(countWhere("spare_part_reservation", "part_id = " + c02PartId)).isEqualTo(1);
        assertThat(countWhere("spare_part_reservation", "part_id = " + c02PartId + " and status = 'active'")).isEqualTo(1);
        assertThat(countWhere("audit_log", "action = 'spare_part.reserved'")).isEqualTo(3);
        assertThat(countWhere("audit_log", "action = 'work_order.transition_rejected' and object_id = " + assignedOrderId))
                .isEqualTo(1);
        assertThat(countWhere("audit_log", "action = 'work_order.transition_rejected' and object_id = " + selfReportedOrderId))
                .isZero();
        assertThat(countWhere("idempotency_record", "state = 'processing'")).isZero();
        assertInventoryInvariants();
    }

    @Test
    void reservationViewStorekeeperRequiresAssociationInMysql() throws Exception {
        long noAssociationOrderId = createAcceptedOrder("CP-01-001", "overheat", "无关联", "scope-none");
        Map<String, Object> supervisorEmpty = jsonOf(
                get("/api/work-orders/" + noAssociationOrderId + "/reservations", supervisorToken), 200);
        assertThat(mapList(supervisorEmpty.get("reservations"))).isEmpty();
        assertThat(mapList(supervisorEmpty.get("movements"))).isEmpty();
        assertError(get("/api/work-orders/" + noAssociationOrderId + "/reservations", storekeeperToken), 404, "NOT_FOUND");
        long reservationOnlyOrderId = createAcceptedOrder("CP-01-002", "noise", "仅预占", "scope-res");
        assertStatus(postJson("/api/work-orders/" + reservationOnlyOrderId + "/reservations",
                reservationBody(oilId, "0.25"), technicianToken, "mysql-scope-reserve-0001", Map.of()), 201);
        Map<String, Object> reservationOnlyView = jsonOf(
                get("/api/work-orders/" + reservationOnlyOrderId + "/reservations", storekeeperToken), 200);
        assertThat(mapList(reservationOnlyView.get("reservations"))).hasSize(1);
        assertThat(mapList(reservationOnlyView.get("movements"))).isEmpty();
        long movementOnlyOrderId = createAcceptedOrder("CP-01-003", "vibration", "仅流水", "scope-mov");
        LocalDateTime movementTime = LocalDateTime.ofInstant(T0.plusSeconds(30), ZoneOffset.UTC);
        jdbcTemplate.update("insert into stock_movement "
                        + "(part_id, work_order_id, reservation_id, `type`, quantity, operator_id, note, created_at) "
                        + "values (?, ?, null, 'issue', 0.25, ?, '仅流水关联', ?)",
                oilId, movementOnlyOrderId, storekeeperId, movementTime);
        jdbcTemplate.update("update spare_part set on_hand_quantity = on_hand_quantity - 0.25, "
                + "issued_quantity = issued_quantity + 0.25 where id = ?", oilId);
        Map<String, Object> movementOnlyView = jsonOf(
                get("/api/work-orders/" + movementOnlyOrderId + "/reservations", storekeeperToken), 200);
        assertThat(mapList(movementOnlyView.get("reservations"))).isEmpty();
        List<Map<String, Object>> movementOnlyMovements = mapList(movementOnlyView.get("movements"));
        assertThat(movementOnlyMovements).hasSize(1);
        assertThat(longValue(movementOnlyMovements.getFirst(), "work_order_id")).isEqualTo(movementOnlyOrderId);
        assertInventoryInvariants();
    }

    @Test
    void invalidUtf8IsRejectedWithNoSideEffectsInMysql() throws Exception {
        long acceptedOrderId = createAcceptedOrder("CP-01-001", "overheat", "utf8", "utf8");
        long initialMovements = countWhere("stock_movement", "1 = 1");
        long initialAudits = countWhere("audit_log", "1 = 1");
        assertError(postBytes("/api/spare-parts/" + filterId + "/receive",
                jsonWithInvalidUtf8Byte("{\"quantity\":\"2.00\",\"note\":\"", "\"}"),
                storekeeperToken, "mysql-utf8-receive-0001", Map.of()), 400, "VALIDATION_ERROR");
        assertError(postBytes("/api/work-orders/" + acceptedOrderId + "/reservations",
                jsonWithInvalidUtf8Byte("{\"part_id\":" + oilId + ",\"quantity\":\"1.00", "\"}"),
                technicianToken, "mysql-utf8-reserve-0001", Map.of()), 400, "VALIDATION_ERROR");
        assertPartQuantity(filterId, "on_hand_quantity", "0.00");
        assertPartQuantity(oilId, "reserved_quantity", "0.00");
        assertThat(countWhere("stock_movement", "1 = 1")).isEqualTo(initialMovements);
        assertThat(countWhere("spare_part_reservation", "1 = 1")).isZero();
        assertThat(countWhere("audit_log", "1 = 1")).isEqualTo(initialAudits);
        assertThat(countWhere("audit_log", "action = 'spare_part.received'")).isEqualTo(1);
        assertThat(countWhere("audit_log", "action = 'work_order.transition_rejected'")).isZero();
        assertThat(countWhere("idempotency_record",
                "idempotency_key in ('mysql-utf8-receive-0001', 'mysql-utf8-reserve-0001')")).isZero();
        assertInventoryInvariants();
    }

    @Test
    void inconsistentInventoryRollsBackReceiveAndReserveInMysql() throws Exception {
        jdbcTemplate.update("insert into stock_movement "
                        + "(part_id, work_order_id, reservation_id, `type`, quantity, operator_id, note, created_at) "
                        + "values (?, null, null, 'receive', 1.00, ?, '不一致夹具', ?)",
                filterId, storekeeperId,
                LocalDateTime.ofInstant(T0.minusSeconds(10), ZoneOffset.UTC));
        HttpResponse<String> receiveResponse = postJson("/api/spare-parts/" + filterId + "/receive",
                "{\"quantity\":\"2.00\"}", storekeeperToken, "mysql-rollback-receive-0001", Map.of());
        assertError(receiveResponse, 500, "INTERNAL_ERROR");
        assertPartQuantity(filterId, "on_hand_quantity", "0.00");
        assertThat(countWhere("stock_movement", "part_id = " + filterId)).isEqualTo(1);
        assertThat(countWhere("audit_log", "action = 'spare_part.received' and object_id = " + filterId)).isZero();
        assertThat(countWhere("idempotency_record", "idempotency_key = 'mysql-rollback-receive-0001'")).isZero();
        long acceptedOrderId = createAcceptedOrder("CP-01-002", "noise", "回滚", "rollback");
        LocalDateTime now = LocalDateTime.ofInstant(T0, ZoneOffset.UTC);
        jdbcTemplate.update("insert into spare_part_reservation "
                        + "(work_order_id, part_id, quantity, issued_quantity, released_quantity, "
                        + "returned_quantity, status, created_by, created_at, updated_at) "
                        + "values (?, ?, 1.00, 0, 0, 0, 'active', ?, ?, ?)",
                acceptedOrderId, oilId, technicianId, now, now);
        HttpResponse<String> reserveResponse = postJson("/api/work-orders/" + acceptedOrderId + "/reservations",
                reservationBody(oilId, "0.50"), technicianToken, "mysql-rollback-reserve-0001", Map.of());
        assertError(reserveResponse, 500, "INTERNAL_ERROR");
        assertThat(countWhere("spare_part_reservation", "work_order_id = " + acceptedOrderId)).isEqualTo(1);
        assertPartQuantity(oilId, "reserved_quantity", "0.00");
        assertPartQuantity(oilId, "on_hand_quantity", "3.00");
        assertThat(countWhere("audit_log", "action = 'spare_part.reserved'")).isZero();
        assertThat(countWhere("idempotency_record", "idempotency_key = 'mysql-rollback-reserve-0001'")).isZero();
        jdbcTemplate.update("update spare_part set on_hand_quantity = 1.00 where id = ?", filterId);
        jdbcTemplate.update("update spare_part set reserved_quantity = 1.00 where id = ?", oilId);
        assertInventoryInvariants();
    }

    @Test
    void idempotencyExpiryAfter24HoursCreatesNewRequestsInMysql() throws Exception {
        long acceptedOrderId = createAcceptedOrder("CP-01-001", "overheat", "过期", "expiry");
        String receivePath = "/api/spare-parts/" + filterId + "/receive";
        String receiveBody1 = "{\"quantity\":\"2.00\",\"note\":\"首单\"}";
        assertStatus(postJson(receivePath, receiveBody1, storekeeperToken, "mysql-expiry-receive-0001", Map.of()), 200);
        HttpResponse<String> replayReceive = postJson(receivePath, receiveBody1, storekeeperToken,
                "mysql-expiry-receive-0001", Map.of());
        assertStatus(replayReceive, 200);
        assertThat(replayReceive.headers().firstValue("Idempotent-Replay")).contains("true");

        clock.setInstant(T0.plus(IdempotencyConstants.RETENTION_DURATION).plusSeconds(1));
        storekeeperToken = token(storekeeperId, "storekeeper1", Role.STOREKEEPER, null);
        technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        String receiveBody2 = "{\"quantity\":\"1.00\",\"note\":\"过期后新请求\"}";
        HttpResponse<String> renewedReceive = postJson(receivePath, receiveBody2, storekeeperToken,
                "mysql-expiry-receive-0001", Map.of());
        assertStatus(renewedReceive, 200);
        assertThat(renewedReceive.headers().firstValue("Idempotent-Replay")).isEmpty();
        assertThat(countWhere("stock_movement", "part_id = " + filterId)).isEqualTo(2);
        assertThat(countWhere("audit_log", "action = 'spare_part.received' and object_id = " + filterId)).isEqualTo(2);
        Map<String, Object> renewedReceiveIdem = idempotencyRow(storekeeperId, RECEIVE_ENDPOINT, "mysql-expiry-receive-0001");
        assertThat(renewedReceiveIdem.get("request_hash")).isEqualTo(
                HashService.requestHash("POST", receivePath, null, receiveBody2));
        assertThat(timestamp(renewedReceiveIdem.get("expires_at")))
                .isEqualTo(clock.instant().plus(IdempotencyConstants.RETENTION_DURATION));

        String reservePath = "/api/work-orders/" + acceptedOrderId + "/reservations";
        String reserveBody1 = reservationBody(oilId, "0.50");
        assertStatus(postJson(reservePath, reserveBody1, technicianToken, "mysql-expiry-reserve-0001", Map.of()), 201);
        HttpResponse<String> replayReserve = postJson(reservePath, reserveBody1, technicianToken,
                "mysql-expiry-reserve-0001", Map.of());
        assertStatus(replayReserve, 201);
        assertThat(replayReserve.headers().firstValue("Idempotent-Replay")).contains("true");

        clock.setInstant(clock.instant().plus(IdempotencyConstants.RETENTION_DURATION).plusSeconds(1));
        storekeeperToken = token(storekeeperId, "storekeeper1", Role.STOREKEEPER, null);
        technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        String reserveBody2 = reservationBody(oilId, "0.25");
        HttpResponse<String> renewedReserve = postJson(reservePath, reserveBody2, technicianToken,
                "mysql-expiry-reserve-0001", Map.of());
        assertStatus(renewedReserve, 201);
        assertThat(renewedReserve.headers().firstValue("Idempotent-Replay")).isEmpty();
        assertThat(countWhere("spare_part_reservation", "part_id = " + oilId)).isEqualTo(2);
        assertThat(countWhere("audit_log", "action = 'spare_part.reserved'")).isEqualTo(2);
        assertPartQuantity(oilId, "reserved_quantity", "0.75");
        Map<String, Object> renewedReserveIdem = idempotencyRow(technicianId, RESERVE_ENDPOINT, "mysql-expiry-reserve-0001");
        assertThat(renewedReserveIdem.get("request_hash")).isEqualTo(
                HashService.requestHash("POST", reservePath, null, reserveBody2));
        assertThat(timestamp(renewedReserveIdem.get("expires_at")))
                .isEqualTo(clock.instant().plus(IdempotencyConstants.RETENTION_DURATION));
        assertInventoryInvariants();
    }

    @Test
    void fencingOwnerLostRollsBackReceiveAndReserveInMysql() throws Exception {
        long acceptedOrderId = createAcceptedOrder("CP-01-001", "overheat", "fencing", "fencing");
        OwnerExpiringIdempotencyStore faultStore = new OwnerExpiringIdempotencyStore(
                new JdbcIdempotencyStore(jdbcTemplate), dataSource);
        IdempotentCommandExecutor executor = new IdempotentCommandExecutor(
                faultStore, new SpringIdempotencyTransactionRunner(transactionManager),
                jsonMapper, clock);
        InventoryActor storekeeper = new InventoryActor(storekeeperId, "storekeeper", null);
        String receiveBody = "{\"quantity\":\"2.00\",\"note\":\"fencing\"}";
        String receivePath = "/api/spare-parts/" + filterId + "/receive";
        IdempotencyRequest receiveRequest = new IdempotencyRequest(
                storekeeperId, SparePartController.RECEIVE_ENDPOINT, "mysql-fence-receive-0001",
                "POST", receivePath, null, receiveBody);
        faultStore.armOwnerExpiryOnNextComplete();
        ApiException receiveOwnerLost = assertThrowsApi(() -> executor.execute(receiveRequest, StockMutationResponse.class,
                context -> new CommandResult<>(200, StockMutationResponse.from(
                        inventoryService.receive(filterId, receiveBody, storekeeper, "127.0.0.1")))));
        assertThat(receiveOwnerLost.status()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(receiveOwnerLost.code()).isEqualTo("IDEMPOTENCY_OWNER_LOST");
        assertPartQuantity(filterId, "on_hand_quantity", "0.00");
        assertThat(countWhere("stock_movement", "part_id = " + filterId)).isZero();
        assertThat(countWhere("audit_log", "action = 'spare_part.received' and object_id = " + filterId)).isZero();
        JdbcRowAssertions.assertFields(idempotencyRow(storekeeperId, SparePartController.RECEIVE_ENDPOINT,
                "mysql-fence-receive-0001"), "state", "processing",
                "owner_token", "takeover-owner-token");
        IdempotencyResult<StockMutationResponse> receiveResult = executor.execute(receiveRequest, StockMutationResponse.class,
                context -> new CommandResult<>(200, StockMutationResponse.from(
                        inventoryService.receive(filterId, receiveBody, storekeeper, "127.0.0.1"))));
        assertThat(receiveResult.status()).isEqualTo(200);
        assertThat(receiveResult.replayed()).isFalse();
        assertPartQuantity(filterId, "on_hand_quantity", "2.00");
        assertThat(countWhere("stock_movement", "part_id = " + filterId)).isEqualTo(1);
        assertThat(countWhere("audit_log", "action = 'spare_part.received' and object_id = " + filterId)).isEqualTo(1);
        Map<String, Object> receiveCompleted = idempotencyRow(
                storekeeperId, SparePartController.RECEIVE_ENDPOINT, "mysql-fence-receive-0001");
        JdbcRowAssertions.assertFields(receiveCompleted, "state", "completed", "response_status", 200);
        assertThat(receiveCompleted.get("owner_token")).isNotEqualTo("takeover-owner-token");
        assertThat(jsonText(receiveCompleted.get("response_body"))).contains("SP-FILTER-001");

        InventoryActor technician = new InventoryActor(technicianId, "technician", "workshop_1");
        String reserveBody = reservationBody(oilId, "1.50");
        String reservePath = "/api/work-orders/" + acceptedOrderId + "/reservations";
        IdempotencyRequest reserveRequest = new IdempotencyRequest(
                technicianId, ReservationController.CREATE_ENDPOINT, "mysql-fence-reserve-0001",
                "POST", reservePath, null, reserveBody);
        faultStore.armOwnerExpiryOnNextComplete();
        ApiException reserveOwnerLost = assertThrowsApi(() -> executor.execute(
                reserveRequest, ReservationTechnicianResponse.class,
                context -> new CommandResult<>(201, ReservationTechnicianResponse.from(
                        inventoryService.reserve(acceptedOrderId, reserveBody, technician, "127.0.0.1").reservation()))));
        assertThat(reserveOwnerLost.status()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(reserveOwnerLost.code()).isEqualTo("IDEMPOTENCY_OWNER_LOST");
        assertPartQuantity(oilId, "reserved_quantity", "0.00");
        assertThat(countWhere("spare_part_reservation", "part_id = " + oilId)).isZero();
        assertThat(countWhere("audit_log", "action = 'spare_part.reserved'")).isZero();
        JdbcRowAssertions.assertFields(idempotencyRow(technicianId, ReservationController.CREATE_ENDPOINT,
                "mysql-fence-reserve-0001"), "state", "processing",
                "owner_token", "takeover-owner-token");
        IdempotencyResult<ReservationTechnicianResponse> reserveResult = executor.execute(
                reserveRequest, ReservationTechnicianResponse.class,
                context -> new CommandResult<>(201, ReservationTechnicianResponse.from(
                        inventoryService.reserve(acceptedOrderId, reserveBody, technician, "127.0.0.1").reservation())));
        assertThat(reserveResult.status()).isEqualTo(201);
        assertThat(reserveResult.replayed()).isFalse();
        assertPartQuantity(oilId, "reserved_quantity", "1.50");
        assertThat(countWhere("spare_part_reservation", "part_id = " + oilId)).isEqualTo(1);
        assertThat(countWhere("audit_log", "action = 'spare_part.reserved'")).isEqualTo(1);
        Map<String, Object> reserveCompleted = idempotencyRow(
                technicianId, ReservationController.CREATE_ENDPOINT, "mysql-fence-reserve-0001");
        JdbcRowAssertions.assertFields(reserveCompleted, "state", "completed", "response_status", 201);
        assertThat(reserveCompleted.get("owner_token")).isNotEqualTo("takeover-owner-token");
        assertThat(jsonText(reserveCompleted.get("response_body"))).contains("SP-OIL-001");
        assertInventoryInvariants();
    }

    @Test
    void issueReturnReleaseWriteMysqlRowsAuditIdempotencyAndInvariants() throws Exception {
        long orderId = createAcceptedOrder("CP-01-001", "overheat", "发料退库释放", "i20");
        long reservationId = reserveInMysql(orderId, oilId, "2.00", "mysql-i20-reserve-0001", technicianToken);
        String issuePath = "/api/reservations/" + reservationId + "/issue";
        String returnPath = "/api/reservations/" + reservationId + "/return";
        String releasePath = "/api/reservations/" + reservationId + "/release";
        String issueBody = mutationBody("1.00");
        assertStatus(postJson(issuePath, issueBody, null, "mysql-i20-issue-unauth", Map.of()), 401);
        assertStatus(postJson(issuePath, issueBody, supervisorToken, "mysql-i20-issue-forbid", Map.of()), 403);
        assertStatus(postJson(returnPath, mutationBody("0.50"), technicianToken, "mysql-i20-return-forbid", Map.of()), 403);
        assertStatus(postJson(releasePath, null, storekeeperToken, "mysql-i20-release-forbid", Map.of()), 403);
        assertStatus(postJson(issuePath, issueBody, storekeeperToken, null, Map.of()), 400);
        assertStatus(postJson(issuePath, mutationBody("0"), storekeeperToken, "mysql-i20-issue-invalid", Map.of()), 400);
        assertStatus(postJson("/api/reservations/99999/issue", issueBody, storekeeperToken,
                "mysql-i20-issue-missing", Map.of()), 404);
        assertError(postJson(issuePath, mutationBody("3.00"), storekeeperToken,
                "mysql-i20-issue-key-0001", Map.of()), 409, "RESERVATION_EXCEEDED");
        assertThat(countWhere("idempotency_record", "idempotency_key = 'mysql-i20-issue-key-0001'")).isZero();
        assertThat(countWhere("stock_movement", "part_id = " + oilId)).isEqualTo(1);

        HttpResponse<String> issued = postJson(issuePath, issueBody, storekeeperToken,
                "mysql-i20-issue-key-0001", Map.of("X-Trace-Id", "trace-mysql-issue-0001"));
        assertStatus(issued, 200);
        assertThat(issued.headers().firstValue("Idempotent-Replay")).isEmpty();
        OpenApiSchemaValidator.validate("ReservationMutationResponse", issued.body());
        Map<String, Object> issuedBody = json(issued);
        JsonAssertions.assertFields(map(issuedBody.get("reservation")), "status", "partially_issued", "issued_quantity", "1.00");
        JsonAssertions.assertFields(map(issuedBody.get("spare_part")), "on_hand_quantity", "2.00", "reserved_quantity", "1.00");
        Map<String, Object> issueMovement = map(issuedBody.get("movement"));
        long issueMovementId = longValue(issueMovement, "id");
        JsonAssertions.assertFields(issueMovement, "type", "issue", "quantity", "1.00", "created_at", "2026-12-17T01:00:00Z", "note", null,
                "work_order_id", orderId, "reservation_id", reservationId,
                "operator_id", storekeeperId);
        Map<String, Object> oilAfterIssue = partRow(oilId);
        assertDecimals(oilAfterIssue, "on_hand_quantity", "2.00", "reserved_quantity", "1.00",
                "available_quantity", "1.00", "issued_quantity", "1.00",
                "returned_quantity", "0.00");
        assertThat(timestamp(oilAfterIssue.get("updated_at"))).isEqualTo(T0);
        Map<String, Object> reservationAfterIssue = reservationRow(reservationId);
        JdbcRowAssertions.assertFields(reservationAfterIssue, "status", "partially_issued");
        assertDecimals(reservationAfterIssue, "issued_quantity", "1.00",
                "released_quantity", "0.00", "returned_quantity", "0.00");
        assertThat(timestamp(reservationAfterIssue.get("updated_at"))).isEqualTo(T0);
        Map<String, Object> issueMovementRow = jdbcTemplate.queryForMap(
                "select * from stock_movement where id = ?", issueMovementId);
        JdbcRowAssertions.assertFields(issueMovementRow, "part_id", oilId, "work_order_id", orderId,
                "reservation_id", reservationId, "type", "issue",
                "operator_id", storekeeperId, "note", null);
        assertDecimals(issueMovementRow, "quantity", "1.00");
        assertThat(timestamp(issueMovementRow.get("created_at"))).isEqualTo(T0);
        Map<String, Object> issueAudit = latestAudit("spare_part.issued", orderId);
        JdbcRowAssertions.assertFields(issueAudit, "actor_id", storekeeperId, "actor_role", "storekeeper",
                "object_type", "work_order", "trace_id", "trace-mysql-issue-0001");
        assertThat(timestamp(issueAudit.get("created_at"))).isEqualTo(T0);
        assertAuditBefore(issueAudit, "on_hand_quantity", "3.00", "reserved_quantity", "2.00",
                "available_quantity", "1.00", "issued_quantity", "0.00",
                "returned_quantity", "0.00", "reservation_issued_quantity", "0.00",
                "reservation_returned_quantity", "0.00",
                "reservation_released_quantity", "0.00", "reservation_status", "active");
        assertMovementAuditAfter(issueAudit, "part_id", oilId, "reservation_id", reservationId,
                "movement_id", issueMovementId, "quantity", "1.00",
                "reservation_status", "partially_issued", "issued_quantity", "1.00",
                "returned_quantity", "0.00", "reservation_issued_quantity", "1.00",
                "reservation_returned_quantity", "0.00",
                "reservation_released_quantity", "0.00", "on_hand_quantity", "2.00",
                "reserved_quantity", "1.00", "available_quantity", "1.00");
        Map<String, Object> issueIdem = jdbcTemplate.queryForMap(
                "select * from idempotency_record where actor_id = ? and endpoint = ? "
                        + "and idempotency_key = 'mysql-i20-issue-key-0001'",
                storekeeperId, "POST /api/reservations/{id}/issue");
        JdbcRowAssertions.assertFields(issueIdem, "state", "completed", "response_status", 200,
                "request_hash", HashService.requestHash("POST", issuePath, null, issueBody),
                "completed_at", T0);
        assertThat(jsonText(issueIdem.get("response_body"))).contains("partially_issued");
        HttpResponse<String> issueReplay = postJson(issuePath, "{ \"quantity\" : \"1.00\" }",
                storekeeperToken, "mysql-i20-issue-key-0001", Map.of());
        assertStatus(issueReplay, 200);
        assertThat(issueReplay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(issueReplay)).isEqualTo(issuedBody);
        assertError(postJson(issuePath, mutationBody("0.50"), storekeeperToken,
                "mysql-i20-issue-key-0001", Map.of()), 409, "IDEMPOTENCY_KEY_CONFLICT");
        assertThat(countWhere("stock_movement", "reservation_id = " + reservationId + " and `type` = 'issue'")).isEqualTo(1);
        assertThat(countWhere("audit_log", "action = 'spare_part.issued' and object_id = " + orderId)).isEqualTo(1);
        HttpResponse<String> partialReturn = postJson(returnPath, mutationBody("0.50"),
                storekeeperToken, "mysql-i20-return-key-0001",
                Map.of("X-Trace-Id", "trace-mysql-return-0001"));
        assertStatus(partialReturn, 200);
        OpenApiSchemaValidator.validate("ReservationMutationResponse", partialReturn.body());
        Map<String, Object> partialReturnBody = json(partialReturn);
        JsonAssertions.assertFields(map(partialReturnBody.get("reservation")), "status", "partially_issued", "returned_quantity", "0.50");
        JsonAssertions.assertFields(map(partialReturnBody.get("spare_part")), "on_hand_quantity", "2.50", "returned_quantity", "0.50");
        Map<String, Object> returnMovement = map(partialReturnBody.get("movement"));
        long returnMovementId = longValue(returnMovement, "id");
        JsonAssertions.assertFields(returnMovement, "type", "return", "quantity", "0.50");
        Map<String, Object> oilAfterReturn = partRow(oilId);
        assertDecimals(oilAfterReturn, "on_hand_quantity", "2.50", "returned_quantity", "0.50",
                "issued_quantity", "1.00", "reserved_quantity", "1.00");
        assertThat(timestamp(oilAfterReturn.get("updated_at"))).isEqualTo(T0);
        Map<String, Object> returnAudit = latestAudit("spare_part.returned", orderId);
        JdbcRowAssertions.assertFields(returnAudit, "actor_id", storekeeperId, "actor_role", "storekeeper",
                "object_type", "work_order", "trace_id", "trace-mysql-return-0001");
        assertAuditBefore(returnAudit, "on_hand_quantity", "2.00", "reserved_quantity", "1.00",
                "available_quantity", "1.00", "issued_quantity", "1.00",
                "returned_quantity", "0.00", "reservation_issued_quantity", "1.00",
                "reservation_returned_quantity", "0.00",
                "reservation_released_quantity", "0.00", "reservation_status", "partially_issued");
        assertMovementAuditAfter(returnAudit, "part_id", oilId, "reservation_id", reservationId,
                "movement_id", returnMovementId, "quantity", "0.50",
                "reservation_status", "partially_issued", "issued_quantity", "1.00",
                "returned_quantity", "0.50", "reservation_issued_quantity", "1.00",
                "reservation_returned_quantity", "0.50",
                "reservation_released_quantity", "0.00", "on_hand_quantity", "2.50",
                "reserved_quantity", "1.00", "available_quantity", "1.50");
        HttpResponse<String> returnReplay = postJson(returnPath, "{ \"quantity\" : \"0.50\" }",
                storekeeperToken, "mysql-i20-return-key-0001", Map.of());
        assertStatus(returnReplay, 200);
        assertThat(returnReplay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(returnReplay)).isEqualTo(partialReturnBody);
        assertError(postJson(returnPath, mutationBody("0.25"), storekeeperToken,
                "mysql-i20-return-key-0001", Map.of()), 409, "IDEMPOTENCY_KEY_CONFLICT");
        HttpResponse<String> released = postJson(releasePath, null, supervisorToken,
                "mysql-i20-release-key-0001", Map.of("X-Trace-Id", "trace-mysql-release-0001"));
        assertStatus(released, 200);
        OpenApiSchemaValidator.validate("ReservationMutationResponse", released.body());
        Map<String, Object> releasedBody = json(released);
        assertThat(releasedBody).containsEntry("movement", null);
        JsonAssertions.assertFields(map(releasedBody.get("reservation")), "status", "released",
                "issued_quantity", "1.00", "released_quantity", "1.00", "returned_quantity", "0.50");
        assertDecimals(partRow(oilId), "reserved_quantity", "0.00", "on_hand_quantity", "2.50",
                "issued_quantity", "1.00", "returned_quantity", "0.50");
        Map<String, Object> releaseAudit = latestAudit("spare_part.released", orderId);
        JdbcRowAssertions.assertFields(releaseAudit, "actor_id", supervisorId, "actor_role", "supervisor",
                "object_type", "work_order", "trace_id", "trace-mysql-release-0001");
        assertAuditBefore(releaseAudit, "on_hand_quantity", "2.50", "reserved_quantity", "1.00",
                "available_quantity", "1.50", "issued_quantity", "1.00",
                "returned_quantity", "0.50", "reservation_issued_quantity", "1.00",
                "reservation_returned_quantity", "0.50",
                "reservation_released_quantity", "0.00", "reservation_status", "partially_issued");
        assertReleaseAuditAfter(releaseAudit, "part_id", oilId, "reservation_id", reservationId,
                "quantity", "1.00", "reservation_issued_quantity", "1.00",
                "reservation_returned_quantity", "0.50",
                "reservation_released_quantity", "1.00", "reservation_status", "released",
                "on_hand_quantity", "2.50", "reserved_quantity", "0.00",
                "available_quantity", "2.50");
        HttpResponse<String> releaseReplay = postJson(releasePath, null, supervisorToken, "mysql-i20-release-key-0001", Map.of());
        assertStatus(releaseReplay, 200);
        assertThat(releaseReplay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(releaseReplay)).isEqualTo(releasedBody);
        Map<String, Object> releaseIdem = jdbcTemplate.queryForMap(
                "select * from idempotency_record where actor_id = ? and endpoint = ? "
                        + "and idempotency_key = 'mysql-i20-release-key-0001'",
                supervisorId, "POST /api/reservations/{id}/release");
        JdbcRowAssertions.assertFields(releaseIdem, "state", "completed", "request_hash", HashService.requestHash("POST", releasePath, null, null));
        HttpResponse<String> releasedReturn = postJson(returnPath, mutationBody("0.50"),
                storekeeperToken, "mysql-i20-return-key-0002", Map.of());
        assertStatus(releasedReturn, 200);
        OpenApiSchemaValidator.validate("ReservationMutationResponse", releasedReturn.body());
        JsonAssertions.assertFields(map(json(releasedReturn).get("reservation")), "status", "returned",
                "returned_quantity", "1.00", "released_quantity", "1.00");
        JsonAssertions.assertFields(map(json(releasedReturn).get("spare_part")), "on_hand_quantity", "3.00",
                "returned_quantity", "1.00", "issued_quantity", "1.00", "reserved_quantity", "0.00");
        assertThat(countWhere("stock_movement", "reservation_id = " + reservationId + " and `type` = 'return'")).isEqualTo(2);
        assertThat(countWhere("audit_log", "action = 'spare_part.returned' and object_id = " + orderId)).isEqualTo(2);
        assertThat(countWhere("audit_log", "action = 'spare_part.issued' and object_id = " + orderId)).isEqualTo(1);
        assertThat(countWhere("audit_log", "action = 'spare_part.released' and object_id = " + orderId)).isEqualTo(1);
        assertThat(countWhere("idempotency_record", "state = 'processing'")).isZero();
        assertInventoryInvariants();
    }

    @Test
    void concurrentIssueReturnC03C05C16InMysql() throws Exception {
        long orderId = createAcceptedOrder("CP-01-001", "overheat", "并发发料退库", "i20c");
        long c03Reservation = reserveInMysql(orderId, oilId, "1.00", "mysql-i20-c03-reserve", technicianToken);
        String c03Path = "/api/reservations/" + c03Reservation + "/issue";
        List<HttpResponse<String>> c03Responses = runConcurrently(2, index ->
                () -> postJson(c03Path, mutationBody("1.00"), storekeeperToken, "mysql-i20-c03-issue-" + index, Map.of()));
        assertThat(c03Responses.stream().filter(response -> response.statusCode() == 200).count()).isEqualTo(1);
        List<HttpResponse<String>> c03Conflicts = c03Responses.stream().filter(response -> response.statusCode() == 409).toList();
        assertThat(c03Conflicts).hasSize(1);
        assertThat(json(c03Conflicts.getFirst()).get("code")).isEqualTo("RESERVATION_EXCEEDED");
        assertDecimals(partRow(oilId), "on_hand_quantity", "2.00", "reserved_quantity", "0.00", "issued_quantity", "1.00");
        assertThat(countWhere("stock_movement", "reservation_id = " + c03Reservation + " and `type` = 'issue'")).isEqualTo(1);
        assertThat(countWhere("audit_log", "action = 'spare_part.issued' and object_id = " + orderId)).isEqualTo(1);
        long c05Reservation = reserveInMysql(orderId, oilId, "1.00", "mysql-i20-c05-reserve", technicianToken);
        String c05Path = "/api/reservations/" + c05Reservation + "/issue";
        List<HttpResponse<String>> c05Responses = runConcurrently(10, index ->
                () -> postJson(c05Path, mutationBody("1.00"), storekeeperToken, "mysql-i20-c05-issue-" + index, Map.of()));
        assertThat(c05Responses.stream().filter(response -> response.statusCode() == 200).count()).isEqualTo(1);
        List<HttpResponse<String>> c05Conflicts = c05Responses.stream().filter(response -> response.statusCode() == 409).toList();
        assertThat(c05Conflicts).hasSize(9);
        assertThat(c05Conflicts).allSatisfy(response ->
                assertThat(json(response).get("code")).isEqualTo("RESERVATION_EXCEEDED"));
        assertDecimals(partRow(oilId), "on_hand_quantity", "1.00", "reserved_quantity", "0.00",
                "available_quantity", "1.00", "issued_quantity", "2.00");
        assertThat(countWhere("stock_movement", "part_id = " + oilId + " and `type` = 'issue'")).isEqualTo(2);
        assertThat(countWhere("audit_log", "action = 'spare_part.issued' and object_id = " + orderId)).isEqualTo(2);
        long c16Reservation = reserveInMysql(orderId, oilId, "1.00", "mysql-i20-c16-reserve", technicianToken);
        assertStatus(postJson("/api/reservations/" + c16Reservation + "/issue",
                mutationBody("1.00"), storekeeperToken, "mysql-i20-c16-issue", Map.of()), 200);
        String c16Path = "/api/reservations/" + c16Reservation + "/return";
        List<HttpResponse<String>> c16Responses = runConcurrently(2, index ->
                () -> postJson(c16Path, mutationBody("1.00"), storekeeperToken, "mysql-i20-c16-return-" + index, Map.of()));
        assertThat(c16Responses.stream().filter(response -> response.statusCode() == 200).count()).isEqualTo(1);
        List<HttpResponse<String>> c16Conflicts = c16Responses.stream().filter(response -> response.statusCode() == 409).toList();
        assertThat(c16Conflicts).hasSize(1);
        assertThat(json(c16Conflicts.getFirst()).get("code")).isEqualTo("RETURN_EXCEEDED");
        assertDecimals(partRow(oilId), "on_hand_quantity", "1.00", "issued_quantity", "3.00",
                "returned_quantity", "1.00", "reserved_quantity", "0.00");
        Map<String, Object> c16ReservationRow = reservationRow(c16Reservation);
        JdbcRowAssertions.assertFields(c16ReservationRow, "status", "returned");
        assertDecimals(c16ReservationRow, "returned_quantity", "1.00");
        assertThat(countWhere("stock_movement", "reservation_id = " + c16Reservation + " and `type` = 'return'")).isEqualTo(1);
        assertThat(countWhere("audit_log", "action = 'spare_part.returned' and object_id = " + orderId)).isEqualTo(1);
        assertInventoryInvariants();
    }

    @Test
    void concurrentIssueAndReleaseC15InMysql() throws Exception {
        long orderId = createAcceptedOrder("CP-01-001", "overheat", "并发发料释放", "i20r");
        long reservationId = reserveInMysql(orderId, oilId, "2.00", "mysql-i20-c15-reserve", technicianToken);
        assertStatus(postJson("/api/reservations/" + reservationId + "/issue",
                mutationBody("1.00"), storekeeperToken, "mysql-i20-c15-setup-issue", Map.of()), 200);
        String issuePath = "/api/reservations/" + reservationId + "/issue";
        String releasePath = "/api/reservations/" + reservationId + "/release";
        List<HttpResponse<String>> responses = runConcurrently(2, index -> index == 0
                ? () -> postJson(issuePath, mutationBody("1.00"), storekeeperToken, "mysql-i20-c15-issue", Map.of())
                : () -> postJson(releasePath, null, supervisorToken, "mysql-i20-c15-release", Map.of()));
        HttpResponse<String> issueResponse = responses.getFirst();
        HttpResponse<String> releaseResponse = responses.get(1);
        assertThat(List.of(issueResponse.statusCode(), releaseResponse.statusCode())).containsExactlyInAnyOrder(200, 409);
        Map<String, Object> part = partRow(oilId);
        assertDecimals(part, "reserved_quantity", "0.00");
        Map<String, Object> reservation = reservationRow(reservationId);
        BigDecimal remaining = ((BigDecimal) reservation.get("quantity"))
                .subtract((BigDecimal) reservation.get("issued_quantity"))
                .subtract((BigDecimal) reservation.get("released_quantity"));
        assertThat(remaining).isEqualByComparingTo("0.00");
        if (issueResponse.statusCode() == 200) {
            assertThat(json(releaseResponse).get("code")).isEqualTo("INVALID_TRANSITION");
            JdbcRowAssertions.assertFields(reservation, "status", "issued");
            assertDecimals(reservation, "issued_quantity", "2.00", "released_quantity", "0.00");
            assertDecimals(part, "on_hand_quantity", "1.00", "issued_quantity", "2.00");
            assertThat(countWhere("audit_log", "action = 'spare_part.issued' and object_id = " + orderId)).isEqualTo(2);
            assertThat(countWhere("audit_log", "action = 'spare_part.released' and object_id = " + orderId)).isZero();
        } else {
            assertThat(json(issueResponse).get("code")).isEqualTo("RESERVATION_EXCEEDED");
            JdbcRowAssertions.assertFields(reservation, "status", "released");
            assertDecimals(reservation, "issued_quantity", "1.00", "released_quantity", "1.00");
            assertDecimals(part, "on_hand_quantity", "2.00", "reserved_quantity", "0.00", "issued_quantity", "1.00");
            assertThat(countWhere("audit_log", "action = 'spare_part.issued' and object_id = " + orderId)).isEqualTo(1);
            assertThat(countWhere("audit_log", "action = 'spare_part.released' and object_id = " + orderId)).isEqualTo(1);
        }
        assertInventoryInvariants();
    }

    @Test
    void partiallyIssuedFullReturnReleasesRemainingInMysql() throws Exception {
        long orderId = createAcceptedOrder("CP-01-001", "overheat", "部分发料全部退库", "i20p");
        long reservationId = reserveInMysql(orderId, oilId, "2.00", "mysql-i20-partial-reserve", technicianToken);
        assertStatus(postJson("/api/reservations/" + reservationId + "/issue",
                mutationBody("1.00"), storekeeperToken, "mysql-i20-partial-issue", Map.of()), 200);
        HttpResponse<String> returned = postJson("/api/reservations/" + reservationId + "/return",
                mutationBody("1.00"), storekeeperToken, "mysql-i20-partial-return",
                Map.of("X-Trace-Id", "trace-mysql-partial-return"));
        assertStatus(returned, 200);
        OpenApiSchemaValidator.validate("ReservationMutationResponse", returned.body());
        Map<String, Object> returnedBody = json(returned);
        JsonAssertions.assertFields(map(returnedBody.get("reservation")), "status", "returned",
                "quantity", "2.00", "issued_quantity", "1.00", "returned_quantity", "1.00",
                "released_quantity", "1.00");
        JsonAssertions.assertFields(map(returnedBody.get("spare_part")), "on_hand_quantity", "3.00",
                "reserved_quantity", "0.00", "available_quantity", "3.00",
                "issued_quantity", "1.00", "returned_quantity", "1.00");
        Map<String, Object> returnedMovement = map(returnedBody.get("movement"));
        long movementId = longValue(returnedMovement, "id");
        JsonAssertions.assertFields(returnedMovement, "type", "return", "quantity", "1.00");
        Map<String, Object> reservationRow = reservationRow(reservationId);
        JdbcRowAssertions.assertFields(reservationRow, "status", "returned");
        assertDecimals(reservationRow, "quantity", "2.00", "issued_quantity", "1.00",
                "returned_quantity", "1.00", "released_quantity", "1.00");
        assertThat(((BigDecimal) reservationRow.get("quantity")).subtract((BigDecimal) reservationRow.get("issued_quantity"))
                .subtract((BigDecimal) reservationRow.get("released_quantity")))
                .isEqualByComparingTo("0.00");
        assertThat(timestamp(reservationRow.get("updated_at"))).isEqualTo(T0);
        Map<String, Object> partRow = partRow(oilId);
        assertDecimals(partRow, "on_hand_quantity", "3.00", "reserved_quantity", "0.00",
                "available_quantity", "3.00", "issued_quantity", "1.00", "returned_quantity", "1.00");
        Map<String, Object> returnAudit = latestAudit("spare_part.returned", orderId);
        assertThat(returnAudit.get("trace_id")).isEqualTo("trace-mysql-partial-return");
        Map<String, Object> before = parseJson(returnAudit.get("before"));
        Map<String, Object> after = parseJson(returnAudit.get("after"));
        JsonAssertions.assertFields(before, "reservation_released_quantity", "0.00", "reservation_issued_quantity", "1.00",
                "reservation_returned_quantity", "0.00", "reservation_status", "partially_issued");
        JsonAssertions.assertFields(after, "reservation_released_quantity", "1.00", "reservation_returned_quantity", "1.00",
                "reservation_issued_quantity", "1.00", "issued_quantity", "1.00",
                "reservation_status", "returned", "on_hand_quantity", "3.00",
                "reserved_quantity", "0.00", "movement_id", movementId);
        assertInventoryInvariants();
    }

    private long reserveInMysql(long orderId, long partId, String quantity, String idempotencyKey,
                                String technicianToken) throws Exception {
        HttpResponse<String> response = postJson("/api/work-orders/" + orderId + "/reservations",
                reservationBody(partId, quantity), technicianToken, idempotencyKey, Map.of());
        assertStatus(response, 201);
        return longValue(json(response), "id");
    }

    private static String mutationBody(String quantity) {
        return "{\"quantity\":\"" + quantity + "\"}";
    }

    private long createManualOrder(String reporterToken, String assetCode,
                                   String faultTypeCode, String description) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("equipment_id", equipmentId(assetCode));
        body.put("fault_type_code", faultTypeCode);
        body.put("description", description);
        body.put("is_downtime", false);
        HttpResponse<String> response = postJson("/api/work-orders", jsonMapper.writeValueAsString(body), reporterToken,
                "mysql-create-" + assetCode + "-" + faultTypeCode, Map.of());
        assertStatus(response, 201);
        return longValue(json(response), "work_order_id");
    }

    private long createAcceptedOrder(String assetCode, String faultTypeCode, String description, String suffix) throws Exception {
        long workOrderId = createManualOrder(operatorToken, assetCode, faultTypeCode, description + suffix);
        assertStatus(postJson("/api/work-orders/" + workOrderId + "/dispatch",
                "{\"technician_id\":" + technicianId + "}", supervisorToken,
                "mysql-order-dispatch-" + suffix, Map.of()), 200);
        assertStatus(postJson("/api/work-orders/" + workOrderId + "/accept",
                null, technicianToken, "mysql-order-accept-" + suffix, Map.of()), 200);
        return workOrderId;
    }

    private long insertOtherWorkshopOrder(String assetCode, long assignedTo) {
        jdbcTemplate.update("insert into work_order "
                        + "(order_no, equipment_id, equipment_type, sla_class, source_type, fault_type_code, "
                        + "priority, status, title, assigned_to, dedup_key) "
                        + "values ('WO-MYSQL-OTHER-0001', ?, 'air_compressor', 'B', 'manual_report', "
                        + "'noise', 'medium', 'accepted', '二车间工单', ?, 'mysql:other:1')",
                equipmentId(assetCode), assignedTo);
        Long id = jdbcTemplate.queryForObject("select id from work_order where order_no = 'WO-MYSQL-OTHER-0001'", Long.class);
        return id == null ? 0L : id;
    }

    private void insertUser(String username, String displayName, String role, String workshop) {
        jdbcTemplate.update("insert into `user` " + "(username, password_hash, display_name, role, workshop, enabled) "
                        + "select ?, password_hash, ?, ?, ?, 1 from `user` where username = 'technician1'",
                username, displayName, role, workshop);
    }

    private Map<String, Object> partRow(long id) {
        return jdbcTemplate.queryForMap("select * from spare_part where id = ?", id);
    }

    private Map<String, Object> reservationRow(long id) {
        return jdbcTemplate.queryForMap("select * from spare_part_reservation where id = ?", id);
    }

    private Map<String, Object> idempotencyRow(long actorId, String endpoint, String key) {
        return jdbcTemplate.queryForMap("select * from idempotency_record where actor_id = ? and endpoint = ? "
                        + "and idempotency_key = ?", actorId, endpoint, key);
    }

    private Map<String, Object> latestAudit(String action, long objectId) {
        return jdbcTemplate.queryForMap("select * from audit_log where action = ? and object_id = ? order by id desc limit 1",
                action, objectId);
    }

    private void assertPartQuantity(long id, String column, String expected) {
        assertThat(jdbcTemplate.queryForObject("select " + column + " from spare_part where id = ?", BigDecimal.class, id))
                .as(column).isEqualByComparingTo(expected);
    }

    private static void assertDecimals(Map<String, Object> row, String... columnValues) {
        for (int index = 0; index < columnValues.length; index += 2) {
            assertThat((BigDecimal) row.get(columnValues[index])).as(columnValues[index])
                    .isEqualByComparingTo(columnValues[index + 1]);
        }
    }

    private void assertAuditBefore(Map<String, Object> audit, Object... keyValues) {
        Map<String, Object> before = parseJson(audit.get("before"));
        assertThat(before.keySet()).containsExactlyInAnyOrder("on_hand_quantity", "reserved_quantity", "available_quantity",
                "issued_quantity", "returned_quantity", "reservation_status",
                "reservation_issued_quantity", "reservation_returned_quantity",
                "reservation_released_quantity");
        JsonAssertions.assertFields(before, keyValues);
    }

    private void assertMovementAuditAfter(Map<String, Object> audit, Object... keyValues) {
        Map<String, Object> after = parseJson(audit.get("after"));
        assertThat(after.keySet()).containsExactlyInAnyOrder("on_hand_quantity", "reserved_quantity", "available_quantity",
                "issued_quantity", "returned_quantity", "reservation_status",
                "reservation_issued_quantity", "reservation_returned_quantity",
                "reservation_released_quantity",
                "part_id", "reservation_id", "quantity", "movement_id");
        JsonAssertions.assertFields(after, keyValues);
    }

    private void assertReleaseAuditAfter(Map<String, Object> audit, Object... keyValues) {
        Map<String, Object> after = parseJson(audit.get("after"));
        assertThat(after.keySet()).containsExactlyInAnyOrder("on_hand_quantity", "reserved_quantity", "available_quantity",
                "issued_quantity", "returned_quantity", "reservation_status",
                "reservation_issued_quantity", "reservation_returned_quantity",
                "reservation_released_quantity",
                "part_id", "reservation_id", "quantity");
        JsonAssertions.assertFields(after, keyValues);
    }

    private void assertInventoryInvariants() {
        List<Map<String, Object>> parts = jdbcTemplate.queryForList("select * from spare_part order by id");
        for (Map<String, Object> part : parts) {
            long partId = JdbcRowAssertions.longValue(part, "id");
            BigDecimal onHand = (BigDecimal) part.get("on_hand_quantity");
            BigDecimal reserved = (BigDecimal) part.get("reserved_quantity");
            BigDecimal available = (BigDecimal) part.get("available_quantity");
            BigDecimal issued = (BigDecimal) part.get("issued_quantity");
            BigDecimal returned = (BigDecimal) part.get("returned_quantity");
            BigDecimal remainingReservations = jdbcTemplate.queryForObject(
                    "select coalesce(sum(quantity - issued_quantity - released_quantity), 0) "
                            + "from spare_part_reservation where part_id = ? "
                            + "and status in ('active', 'partially_issued')",
                    BigDecimal.class, partId);
            assertThat(reserved).as("I-02 reserved part %d", partId).isEqualByComparingTo(remainingReservations == null
                            ? BigDecimal.ZERO : remainingReservations);
            assertThat(available).as("I-06 available part %d", partId).isEqualByComparingTo(onHand.subtract(reserved));
            BigDecimal netFlow = jdbcTemplate.queryForObject("select coalesce(sum(case `type` when 'receive' then quantity "
                            + "when 'issue' then -quantity when 'return' then quantity else 0 end), 0) "
                            + "from stock_movement where part_id = ?",
                    BigDecimal.class, partId);
            assertThat(onHand).as("I-01/I-03 on_hand part %d", partId)
                    .isEqualByComparingTo(netFlow == null ? BigDecimal.ZERO : netFlow);
            BigDecimal issuedFlows = jdbcTemplate.queryForObject("select coalesce(sum(quantity), 0) from stock_movement "
                            + "where part_id = ? and `type` = 'issue'", BigDecimal.class, partId);
            BigDecimal returnedFlows = jdbcTemplate.queryForObject("select coalesce(sum(quantity), 0) from stock_movement "
                            + "where part_id = ? and `type` = 'return'", BigDecimal.class, partId);
            assertThat(issued).as("I-03 issued part %d", partId)
                    .isEqualByComparingTo(issuedFlows == null ? BigDecimal.ZERO : issuedFlows);
            assertThat(returned).as("I-04 returned part %d", partId)
                    .isEqualByComparingTo(returnedFlows == null ? BigDecimal.ZERO : returnedFlows);
            assertThat(onHand).isGreaterThanOrEqualTo(new BigDecimal("0.00"));
            assertThat(reserved).isGreaterThanOrEqualTo(new BigDecimal("0.00"));
            assertThat(available).isGreaterThanOrEqualTo(new BigDecimal("0.00"));
            assertThat(issued).isGreaterThanOrEqualTo(new BigDecimal("0.00"));
            assertThat(returned).isGreaterThanOrEqualTo(new BigDecimal("0.00"));
            assertThat(returned).isLessThanOrEqualTo(issued);
        }
        assertThat(jdbcTemplate.queryForObject("select count(*) from spare_part_reservation "
                        + "where quantity <= 0 or issued_quantity < 0 or released_quantity < 0 "
                        + "or returned_quantity < 0 "
                        + "or issued_quantity + released_quantity > quantity "
                        + "or returned_quantity > issued_quantity", Integer.class)).isZero();
        assertThat(jdbcTemplate.queryForObject("select count(*) from spare_part_reservation " + "where status = 'released' "
                        + "and quantity - issued_quantity - released_quantity <> 0", Integer.class))
                .isZero();
        assertThat(jdbcTemplate.queryForObject("select count(*) from spare_part_reservation "
                        + "where status in ('issued', 'released', 'returned') "
                        + "and quantity - issued_quantity - released_quantity <> 0", Integer.class))
                .isZero();
        assertThat(jdbcTemplate.queryForObject("select count(*) from spare_part_reservation "
                        + "where status = 'returned' and returned_quantity <> issued_quantity",
                Integer.class)).isZero();
    }

    private String reservationBody(long partId, String quantity) {
        return "{\"part_id\":" + partId + ",\"quantity\":\"" + quantity + "\"}";
    }

    private void assertForbidden(String path, String body, String key, String... tokens) throws Exception {
        for (String forbiddenToken : tokens) {
            assertError(postJson(path, body, forbiddenToken, key, Map.of()), 403, "FORBIDDEN");
        }
    }

    private void assertValidationBodies(String path, String token, String key, List<String> bodies) throws Exception {
        for (String body : bodies) {
            HttpResponse<String> response = postJson(path, body, token, key, Map.of());
            assertThat(response.statusCode()).as(body).isEqualTo(400);
            assertThat(json(response).get("code")).as(body).isEqualTo("VALIDATION_ERROR");
        }
    }

    private static void assertStatus(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).isEqualTo(status);
    }

    private Map<String, Object> jsonOf(HttpResponse<String> response, int status) {
        assertStatus(response, status);
        return json(response);
    }

    private static void assertPage(Map<String, Object> body, int page, int size, int total) {
        assertThat(intValue(body, "page")).isEqualTo(page);
        assertThat(intValue(body, "size")).isEqualTo(size);
        assertThat(intValue(body, "total")).isEqualTo(total);
    }

    private static List<HttpResponse<String>> statusResponses(List<HttpResponse<String>> responses, int status) {
        return responses.stream().filter(response -> response.statusCode() == status).toList();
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
