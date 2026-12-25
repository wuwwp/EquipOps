package com.equipops.inventory.web;

import static com.equipops.testsupport.TestValues.*;
import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.equipops.catalog.CatalogRepository.EquipmentRecord;
import com.equipops.inventory.InventoryRepository.ReservationRecord;
import com.equipops.inventory.InventoryRepository.SparePartRecord;
import com.equipops.inventory.InventoryRepository.StockMovementRecord;
import com.equipops.shared.audit.AuditEntry;
import com.equipops.shared.canonical.HashService;
import com.equipops.shared.idempotency.IdempotencyConstants;
import com.equipops.shared.idempotency.IdempotencyRecord;
import com.equipops.shared.security.Role;
import com.equipops.testsupport.InMemoryHttpTestSupport;
import com.equipops.testsupport.OpenApiSchemaValidator;
import com.equipops.testsupport.TransactionalHttpTestConfig;
import com.equipops.workorder.WorkOrderRepository.WorkOrderRecord;
import com.equipops.testsupport.JsonAssertions;
import com.equipops.testsupport.DomainAssertions;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                        + "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration,"
                        + "com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration",
                "JWT_SECRET=test-spare-parts-jwt-secret-at-least-32-bytes"
        })
@Import(TransactionalHttpTestConfig.class)
class SparePartsHttpIntegrationTest extends InMemoryHttpTestSupport {

    private static final Instant T0_PLUS_5M = T0.plusSeconds(300);
    private static final long EQUIPMENT_WORKSHOP_1 = 100L;
    private static final long EQUIPMENT_WORKSHOP_2 = 200L;
    private static final String RECEIVE_ENDPOINT = "POST /api/spare-parts/{id}/receive";
    private static final String RESERVE_ENDPOINT = "POST /api/work-orders/{id}/reservations";
    private static final String ISSUE_ENDPOINT = "POST /api/reservations/{id}/issue";
    private static final String[] PART_KEYS = {
            "id", "part_code", "name", "specification", "unit", "warehouse",
            "on_hand_quantity", "reserved_quantity", "available_quantity",
            "issued_quantity", "returned_quantity", "safety_stock", "currency",
            "unit_price", "created_at", "updated_at"};
    private static final String[] MOVEMENT_KEYS = {
            "id", "part_id", "work_order_id", "reservation_id", "type",
            "quantity", "operator_id", "note", "created_at"};
    private static final String[] RESERVATION_FULL_KEYS = {
            "id", "work_order_id", "part_id", "part_code", "name", "unit",
            "quantity", "issued_quantity", "released_quantity", "returned_quantity",
            "status", "created_by", "created_at", "updated_at", "unit_price", "currency"};
    private static final String[] RESERVATION_TECH_KEYS = {
            "id", "work_order_id", "part_id", "part_code", "name", "unit",
            "quantity", "issued_quantity", "released_quantity", "returned_quantity",
            "status", "created_by", "created_at", "updated_at"};
    private static final String[] RESERVATION_OPERATOR_KEYS = {
            "id", "part_code", "name", "unit", "quantity",
            "issued_quantity", "returned_quantity", "released_quantity", "status"};
    private static final String[] PAGE_KEYS = {"items", "page", "size", "total"};
    private static final String[] VIEW_KEYS = {"reservations", "movements"};

    @MockitoBean
    private JdbcTemplate jdbcTemplate;

    private long operatorId;
    private long otherOperatorId;
    private long technicianId;
    private long otherTechnicianId;
    private long supervisorId;
    private long storekeeperId;
    private String operatorToken;
    private String otherOperatorToken;
    private String technicianToken;
    private String otherTechnicianToken;
    private String supervisorToken;
    private String storekeeperToken;
    private long oilPartId;
    private long filterPartId;

    @BeforeEach
    void seedFixtures() {
        operatorId = addUser("operator1", "演示操作工", Role.OPERATOR, "workshop_1");
        otherOperatorId = addUser("operator2", "二车间操作工", Role.OPERATOR, "workshop_2");
        technicianId = addUser("technician1", "演示维修工", Role.TECHNICIAN, "workshop_1");
        otherTechnicianId = addUser("technician2", "另一维修工", Role.TECHNICIAN, "workshop_1");
        supervisorId = addUser("supervisor1", "演示维修主管", Role.SUPERVISOR, null);
        storekeeperId = addUser("storekeeper1", "演示备件员", Role.STOREKEEPER, null);
        operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        otherOperatorToken = token(otherOperatorId, "operator2", Role.OPERATOR, "workshop_2");
        technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        otherTechnicianToken = token(otherTechnicianId, "technician2", Role.TECHNICIAN, "workshop_1");
        supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        storekeeperToken = token(storekeeperId, "storekeeper1", Role.STOREKEEPER, null);
        addEquipment(EQUIPMENT_WORKSHOP_1, "CP-01-001", "workshop_1", "A");
        addEquipment(EQUIPMENT_WORKSHOP_2, "CP-02-001", "workshop_2", "B");
        oilPartId = addPart("SP-OIL-001", "空压机油", "20L/桶", "桶", "3.00", "2.00", "320.00");
        filterPartId = addPart("SP-FILTER-001", "空气滤芯", "标准件", "个", "0.00", "2.00", "120.00");
        receiveStock(oilPartId, "3.00", "期初库存", T0.minusSeconds(3600));
    }

    @Test
    void sparePartReadsAndWorkOrderReservationProjectionsHonorRolesScopeAndPagination() throws Exception {
        assertStatus(get("/api/spare-parts", null), 401);
        assertError(get("/api/spare-parts", operatorToken), 403, "FORBIDDEN");
        HttpResponse<String> technicianList = get("/api/spare-parts", technicianToken);
        assertStatus(technicianList, 200);
        Map<String, Object> technicianListBody = json(technicianList);
        assertThat(technicianListBody.keySet()).containsExactlyInAnyOrder(PAGE_KEYS);
        assertPage(technicianListBody, 1, 20, 2);
        List<Map<String, Object>> technicianItems = mapList(technicianListBody.get("items"));
        assertThat(technicianItems).hasSize(2);
        assertThat(technicianItems).allSatisfy(item -> assertThat(item.keySet()).containsExactlyInAnyOrder(
                "id", "part_code", "name", "unit", "available_quantity"));
        assertThat(technicianItems).anySatisfy(item -> JsonAssertions.assertFields(item, "id", oilPartId,
                "part_code", "SP-OIL-001", "name", "空压机油", "unit", "桶",
                "available_quantity", "3.00"));
        assertThat(technicianItems).anySatisfy(item -> JsonAssertions.assertFields(item, "id", filterPartId, "available_quantity", "0.00"));
        HttpResponse<String> supervisorFirstPage = get("/api/spare-parts?page=1&size=1", supervisorToken);
        assertStatus(supervisorFirstPage, 200);
        Map<String, Object> supervisorFirstBody = json(supervisorFirstPage);
        assertPage(supervisorFirstBody, 1, 1, 2);
        List<Map<String, Object>> firstPageItems = mapList(supervisorFirstBody.get("items"));
        assertThat(firstPageItems).hasSize(1);
        Map<String, Object> oilItem = firstPageItems.getFirst();
        assertThat(oilItem.keySet()).containsExactlyInAnyOrder(PART_KEYS);
        JsonAssertions.assertFields(oilItem, "id", oilPartId, "part_code", "SP-OIL-001", "name", "空压机油", "specification", "20L/桶",
                "unit", "桶", "warehouse", "备件库", "on_hand_quantity", "3.00",
                "reserved_quantity", "0.00", "available_quantity", "3.00",
                "issued_quantity", "0.00", "returned_quantity", "0.00",
                "safety_stock", "2.00", "currency", "CNY", "unit_price", "320.00",
                "created_at", "2026-12-17T01:00:00Z", "updated_at", "2026-12-17T01:00:00Z");
        HttpResponse<String> supervisorSecondPage = get("/api/spare-parts?page=2&size=1", supervisorToken);
        assertStatus(supervisorSecondPage, 200);
        List<Map<String, Object>> secondPageItems = mapList(json(supervisorSecondPage).get("items"));
        assertThat(secondPageItems).hasSize(1);
        assertThat(secondPageItems.getFirst().get("part_code")).isEqualTo("SP-FILTER-001");

        HttpResponse<String> storekeeperList = get("/api/spare-parts", storekeeperToken);
        assertStatus(storekeeperList, 200);
        assertThat(mapList(json(storekeeperList).get("items"))).allSatisfy(item ->
                assertThat(item.keySet()).contains("unit_price", "currency", "on_hand_quantity"));
        for (String invalidQuery : List.of("page=0", "size=0", "size=101", "page=abc")) {
            HttpResponse<String> invalid = get("/api/spare-parts?" + invalidQuery, supervisorToken);
            assertThat(invalid.statusCode()).as(invalidQuery).isEqualTo(400);
            assertThat(json(invalid).get("code")).isEqualTo("VALIDATION_ERROR");
        }
        assertStatus(get(sparePartPath(oilPartId, "movements"), null), 401);
        assertStatus(get(sparePartPath(oilPartId, "movements"), operatorToken), 403);
        assertStatus(get(sparePartPath(oilPartId, "movements"), technicianToken), 403);
        assertError(get("/api/spare-parts/99999/movements", supervisorToken), 404, "NOT_FOUND");
        assertStatus(get("/api/spare-parts/0/movements", supervisorToken), 400);
        assertStatus(get("/api/spare-parts/abc/movements", supervisorToken), 400);
        assertStatus(get(sparePartPath(oilPartId, "movements") + "?size=101", supervisorToken), 400);
        HttpResponse<String> emptyMovements = get(sparePartPath(filterPartId, "movements"), supervisorToken);
        assertStatus(emptyMovements, 200);
        assertThat(intValue(json(emptyMovements), "total")).isZero();
        assertThat((List<?>) json(emptyMovements).get("items")).isEmpty();

        inventoryRepository.setSparePartQuantities(filterPartId,
                amount("1.00"), amount("0.00"), amount("0.00"), amount("0.00"), T0.plusSeconds(60));
        long movementId = inventoryRepository.insertStockMovement(filterPartId, null, null, "receive",
                amount("1.00"), storekeeperId, "测试补货", T0.plusSeconds(60));
        HttpResponse<String> movements = get(sparePartPath(filterPartId, "movements"), storekeeperToken);
        assertStatus(movements, 200);
        Map<String, Object> movementsBody = json(movements);
        assertThat(movementsBody.keySet()).containsExactlyInAnyOrder(PAGE_KEYS);
        assertPage(movementsBody, 1, 20, 1);
        List<Map<String, Object>> movementItems = mapList(movementsBody.get("items"));
        assertThat(movementItems).hasSize(1);
        Map<String, Object> movementItem = movementItems.getFirst();
        assertThat(movementItem.keySet()).containsExactlyInAnyOrder(MOVEMENT_KEYS);
        JsonAssertions.assertFields(movementItem, "id", movementId, "part_id", filterPartId,
                "work_order_id", null, "reservation_id", null, "type", "receive",
                "quantity", "1.00", "operator_id", storekeeperId, "note", "测试补货",
                "created_at", "2026-12-17T01:01:00Z");
        long orderWorkshop1 = seedOrder(101L, "accepted", technicianId, operatorId, "overheat");
        long orderWorkshop2 = seedOrder(102L, "in_progress", technicianId, otherOperatorId,
                EQUIPMENT_WORKSHOP_2, "workshop_2", "noise");
        long orderSelfReported = seedOrder(103L, "returned", technicianId, otherTechnicianId, "vibration");
        HttpResponse<String> reserved = postJson(reservationsPath(orderWorkshop1),
                reservationBody(oilPartId, "1.00"), technicianToken, "projection-reserve-0001", Map.of());
        assertStatus(reserved, 201);
        long reservationId = longValue(json(reserved), "id");
        inventoryRepository.setSparePartQuantities(oilPartId,
                amount("2.50"), amount("0.50"), amount("0.50"), amount("0.00"), T0.plusSeconds(30));
        inventoryRepository.setReservationProgress(reservationId,
                amount("0.50"), amount("0.00"), amount("0.00"), "partially_issued", T0.plusSeconds(30));
        inventoryRepository.insertStockMovement(oilPartId, orderWorkshop1, reservationId, "issue",
                amount("0.50"), storekeeperId, "测试发料", T0.plusSeconds(30));
        assertStatus(get(reservationsPath(orderWorkshop1), null), 401);
        assertStatus(get("/api/work-orders/0/reservations", supervisorToken), 400);
        assertStatus(get("/api/work-orders/abc/reservations", supervisorToken), 400);
        assertError(get("/api/work-orders/99999/reservations", supervisorToken), 404, "NOT_FOUND");
        HttpResponse<String> supervisorReservations = get(reservationsPath(orderWorkshop1), supervisorToken);
        assertStatus(supervisorReservations, 200);
        Map<String, Object> supervisorReservationsBody = json(supervisorReservations);
        assertThat(supervisorReservationsBody.keySet()).containsExactlyInAnyOrder(VIEW_KEYS);
        List<Map<String, Object>> supervisorReservationItems = mapList(supervisorReservationsBody.get("reservations"));
        assertThat(supervisorReservationItems).hasSize(1);
        Map<String, Object> fullReservation = supervisorReservationItems.getFirst();
        assertThat(fullReservation.keySet()).containsExactlyInAnyOrder(RESERVATION_FULL_KEYS);
        JsonAssertions.assertFields(fullReservation, "id", reservationId, "work_order_id", orderWorkshop1, "part_id", oilPartId,
                "created_by", technicianId, "part_code", "SP-OIL-001", "name", "空压机油", "unit", "桶",
                "quantity", "1.00", "issued_quantity", "0.50", "released_quantity", "0.00",
                "returned_quantity", "0.00", "status", "partially_issued",
                "created_at", "2026-12-17T01:00:00Z", "updated_at", "2026-12-17T01:00:30Z",
                "unit_price", "320.00", "currency", "CNY");
        List<Map<String, Object>> supervisorMovementItems = mapList(supervisorReservationsBody.get("movements"));
        assertThat(supervisorMovementItems).hasSize(1);
        assertThat(supervisorMovementItems.getFirst().keySet()).containsExactlyInAnyOrder(MOVEMENT_KEYS);
        JsonAssertions.assertFields(supervisorMovementItems.getFirst(), "type", "issue", "quantity", "0.50");
        HttpResponse<String> storekeeperReservations = get(reservationsPath(orderWorkshop1), storekeeperToken);
        assertStatus(storekeeperReservations, 200);
        assertThat(json(storekeeperReservations)).isEqualTo(supervisorReservationsBody);
        HttpResponse<String> technicianReservations = get(reservationsPath(orderWorkshop1), technicianToken);
        assertStatus(technicianReservations, 200);
        Map<String, Object> technicianReservationsBody = json(technicianReservations);
        assertThat(technicianReservationsBody.keySet()).containsExactlyInAnyOrder(VIEW_KEYS);
        List<Map<String, Object>> technicianReservationItems = mapList(technicianReservationsBody.get("reservations"));
        assertThat(technicianReservationItems).hasSize(1);
        Map<String, Object> technicianReservation = technicianReservationItems.getFirst();
        assertThat(technicianReservation.keySet()).containsExactlyInAnyOrder(RESERVATION_TECH_KEYS);
        assertThat(technicianReservation).doesNotContainKeys("unit_price", "currency");
        assertThat((List<?>) technicianReservationsBody.get("movements")).hasSize(1);
        HttpResponse<String> operatorReservations = get(reservationsPath(orderWorkshop1), operatorToken);
        assertStatus(operatorReservations, 200);
        Map<String, Object> operatorReservationsBody = json(operatorReservations);
        assertThat(operatorReservationsBody.keySet()).containsExactly("reservations");
        List<Map<String, Object>> operatorReservationItems = mapList(operatorReservationsBody.get("reservations"));
        assertThat(operatorReservationItems).hasSize(1);
        Map<String, Object> operatorReservation = operatorReservationItems.getFirst();
        assertThat(operatorReservation.keySet()).containsExactlyInAnyOrder(RESERVATION_OPERATOR_KEYS);
        JsonAssertions.assertFields(operatorReservation, "quantity", "1.00", "issued_quantity", "0.50", "status", "partially_issued");
        assertStatus(get(reservationsPath(orderWorkshop1), otherOperatorToken), 404);
        assertStatus(get(reservationsPath(orderWorkshop1), otherTechnicianToken), 404);
        assertStatus(get(reservationsPath(orderWorkshop2), operatorToken), 404);
        assertStatus(get(reservationsPath(orderWorkshop2), otherOperatorToken), 200);
        assertStatus(get(reservationsPath(orderWorkshop2), technicianToken), 200);
        assertStatus(get(reservationsPath(orderWorkshop2), otherTechnicianToken), 404);
        HttpResponse<String> selfReportedOtherTechnician = get(reservationsPath(orderSelfReported), otherTechnicianToken);
        assertStatus(selfReportedOtherTechnician, 200);
        assertThat(json(selfReportedOtherTechnician).keySet()).containsExactlyInAnyOrder("reservations", "movements");
        HttpResponse<String> selfReportedOperator = get(reservationsPath(orderSelfReported), operatorToken);
        assertStatus(selfReportedOperator, 200);
        assertThat(json(selfReportedOperator).keySet()).containsExactly("reservations");
        assertInventoryInvariants();
    }

    @Test
    void receiveValidatesStrictlyWritesMovementAuditSupportsIdempotencyAndDoesNotResumeWorkOrder() throws Exception {
        long pausedOrderId = seedOrder(201L, "paused", technicianId, operatorId, "overheat");
        String receivePath = receivePath(filterPartId);
        String validBody = "{\"quantity\":\"2.00\",\"note\":\"补货\"}";
        assertStatus(postJson(receivePath, validBody, null, "receive-unauth-0001", Map.of()), 401);
        assertForbidden(receivePath, validBody, "receive-forbid-0001", operatorToken, technicianToken, supervisorToken);
        assertStatus(postJson("/api/spare-parts/0/receive", validBody, storekeeperToken, "receive-path-0001", Map.of()), 400);
        assertStatus(postJson("/api/spare-parts/abc/receive", validBody, storekeeperToken, "receive-path-0002", Map.of()), 400);
        assertError(postJson("/api/spare-parts/99999/receive", validBody, storekeeperToken,
                "receive-missing-0001", Map.of()), 404, "NOT_FOUND");
        assertValidationBodies(receivePath, storekeeperToken, "receive-invalid-0001", List.of(
                "{", "[]", "{}", "{\"quantity\":1}", "{\"quantity\":\"1\",\"note\":1}",
                "{\"quantity\":\"1\",\"note\":true}", "{\"quantity\":\"1\",\"extra\":1}",
                "{\"quantity\":\"0\"}", "{\"quantity\":\"-1\"}", "{\"quantity\":\"1e2\"}",
                "{\"quantity\":\"1.234\"}", "{\"quantity\":\"10000000000.00\"}",
                "{\"quantity\":\"9999999999.999\"}", "{\"quantity\":null}",
                "{\"quantity\":true}", "{\"quantity\":1.5}",
                "{\"quantity\":\"1\",\"quantity\":\"2\"}",
                "{\"quantity\":\"1\",\"note\":\"" + "a".repeat(256) + "\"}",
                "{\"quantity\":\"1\",\"note\":\"" + "😀".repeat(256) + "\"}"));
        assertError(postJson(receivePath, null, storekeeperToken, "receive-invalid-0002", Map.of()), 400, "VALIDATION_ERROR");
        assertError(postJson(receivePath, validBody, storekeeperToken, null, Map.of()), 400, "IDEMPOTENCY_KEY_REQUIRED");
        assertError(postJson(receivePath, validBody, storekeeperToken, "short", Map.of()), 400, "IDEMPOTENCY_KEY_REQUIRED");
        assertThat(part(filterPartId).onHandQuantity()).isEqualByComparingTo("0.00");
        assertThat(part(oilPartId).onHandQuantity()).isEqualByComparingTo("3.00");
        assertThat(inventoryRepository.countMovementsByPartId(filterPartId)).isZero();
        assertThat(inventoryRepository.countMovementsByPartId(oilPartId)).isEqualTo(1);
        assertThat(auditsWithAction("spare_part.received")).isEmpty();
        assertThat(idempotencyStore.allRecords()).noneMatch(record -> record.endpoint().equals(RECEIVE_ENDPOINT));
        HttpResponse<String> received = postJson(receivePath, validBody, storekeeperToken,
                "receive-key-0001", Map.of("X-Trace-Id", "trace-receive-0001"));
        assertStatus(received, 200);
        assertThat(received.headers().firstValue("Idempotent-Replay")).isEmpty();
        Map<String, Object> receivedBody = json(received);
        assertThat(receivedBody.keySet()).containsExactlyInAnyOrder("spare_part", "movement");
        Map<String, Object> receivedPart = map(receivedBody.get("spare_part"));
        assertThat(receivedPart.keySet()).containsExactlyInAnyOrder(PART_KEYS);
        JsonAssertions.assertFields(receivedPart, "id", filterPartId, "part_code", "SP-FILTER-001", "on_hand_quantity", "2.00",
                "reserved_quantity", "0.00", "available_quantity", "2.00",
                "issued_quantity", "0.00", "returned_quantity", "0.00",
                "updated_at", "2026-12-17T01:00:00Z");
        Map<String, Object> receivedMovement = map(receivedBody.get("movement"));
        long movementId = longValue(receivedMovement, "id");
        assertThat(receivedMovement.keySet()).containsExactlyInAnyOrder(MOVEMENT_KEYS);
        JsonAssertions.assertFields(receivedMovement, "part_id", filterPartId, "work_order_id", null,
                "reservation_id", null, "operator_id", storekeeperId,
                "type", "receive", "quantity", "2.00", "note", "补货",
                "created_at", "2026-12-17T01:00:00Z");
        AuditEntry receiveAudit = singleAudit("spare_part.received", storekeeperId, "storekeeper",
                "spare_part", filterPartId, "trace-receive-0001");
        assertThat(receiveAudit.ip()).isNotBlank();
        assertStockAuditBefore(receiveAudit, "on_hand_quantity", amount("0.00"), "available_quantity", amount("0.00"));
        assertReceiveAuditAfter(receiveAudit, "part_id", filterPartId, "quantity", amount("2.00"),
                "note", "补货", "movement_id", movementId, "on_hand_quantity", amount("2.00"),
                "available_quantity", amount("2.00"));
        IdempotencyRecord receiveRecord = recordByEndpoint(RECEIVE_ENDPOINT);
        assertThat(receiveRecord.actorId()).isEqualTo(storekeeperId);
        assertThat(receiveRecord.idempotencyKey()).isEqualTo("receive-key-0001");
        assertThat(receiveRecord.responseStatus()).isEqualTo(200);
        assertThat(receiveRecord.requestHash()).isEqualTo(HashService.requestHash("POST", receivePath, null, validBody));
        String reorderedBody = "{ \"note\" : \"补货\" , \"quantity\" : \"2.00\" }";
        HttpResponse<String> replay = postJson(receivePath, reorderedBody, storekeeperToken, "receive-key-0001", Map.of());
        assertStatus(replay, 200);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(replay)).isEqualTo(receivedBody);
        assertThat(part(filterPartId).onHandQuantity()).isEqualByComparingTo("2.00");
        assertThat(auditsWithAction("spare_part.received")).hasSize(1);
        assertError(postJson(receivePath, "{\"quantity\":\"1.00\"}", storekeeperToken,
                "receive-key-0001", Map.of()), 409, "IDEMPOTENCY_KEY_CONFLICT");
        assertStatus(postJson(receivePath, "{\"quantity\":\"0\"}", storekeeperToken, "receive-retry-0001", Map.of()), 400);
        assertThat(idempotencyStore.allRecords().stream()
                .noneMatch(record -> record.idempotencyKey().equals("receive-retry-0001"))).isTrue();
        HttpResponse<String> retried = postJson(receivePath, "{\"quantity\":\"0.5\"}", storekeeperToken,
                "receive-retry-0001", Map.of());
        assertStatus(retried, 200);
        assertThat(retried.headers().firstValue("Idempotent-Replay")).isEmpty();
        Map<String, Object> retriedMovement = map(json(retried).get("movement"));
        JsonAssertions.assertFields(retriedMovement, "quantity", "0.50", "created_at", "2026-12-17T01:00:00Z");
        assertThat(retriedMovement).containsEntry("note", null);
        clock.setInstant(T0_PLUS_5M);
        HttpResponse<String> thirdReceive = postJson(receivePath,
                "{\"quantity\":\"1.230\",\"note\":\"\"}", storekeeperToken, "receive-key-0002", Map.of());
        assertStatus(thirdReceive, 200);
        Map<String, Object> thirdMovement = map(json(thirdReceive).get("movement"));
        JsonAssertions.assertFields(thirdMovement, "quantity", "1.23", "note", "", "created_at", "2026-12-17T01:05:00Z");
        assertThat(json(thirdReceive).get("spare_part")).isNotNull();
        JsonAssertions.assertFields(map(json(thirdReceive).get("spare_part")), "on_hand_quantity", "3.73", "available_quantity", "3.73");
        List<AuditEntry> allReceiveAudits = auditsWithAction("spare_part.received");
        assertThat(allReceiveAudits).hasSize(3);
        AuditEntry thirdAudit = allReceiveAudits.get(2);
        DomainAssertions.assertFields(thirdAudit.before(), "on_hand_quantity", amount("2.50"));
        DomainAssertions.assertFields(thirdAudit.after(), "on_hand_quantity", amount("3.73"), "note", "", "quantity", amount("1.23"));
        assertThat(inventoryRepository.countMovementsByPartId(filterPartId)).isEqualTo(3);
        assertThat(inventoryRepository.countMovementsByPartId(oilPartId)).isEqualTo(1);
        assertThat(workOrderRepository.findByIdForUpdate(pausedOrderId).orElseThrow().status()).isEqualTo("paused");
        assertInventoryInvariants();
        assertPartQty(filterPartId, "reserved", "0.00");
        SparePartRecord filterAfter = part(filterPartId);
        BigDecimal totalReceived = inventoryRepository.allMovements().stream()
                .filter(movement -> movement.partId() == filterPartId && "receive".equals(movement.type()))
                .map(StockMovementRecord::quantity)
                .reduce(amount("0.00"), BigDecimal::add);
        assertThat(filterAfter.onHandQuantity()).isEqualByComparingTo(totalReceived);
        assertThat(filterAfter.availableQuantity()).isEqualByComparingTo(filterAfter.onHandQuantity());
    }

    @Test
    void reservationValidatesOwnershipStatesAndStockWithAtomicUpsertAuditAndIdempotency() throws Exception {
        long acceptedOrder = seedOrder(301L, "accepted", technicianId, operatorId, "overheat");
        String reservePath = reservationsPath(acceptedOrder);
        String reserveBody = reservationBody(oilPartId, "1.5");
        assertStatus(postJson(reservePath, reserveBody, null, "reserve-unauth-0001", Map.of()), 401);
        assertForbidden(reservePath, reserveBody, "reserve-forbid-0001", operatorToken, supervisorToken, storekeeperToken);
        assertError(postJson(reservePath, reserveBody, otherTechnicianToken, "reserve-other-0001", Map.of()), 404, "NOT_FOUND");
        long reporterAssignedOther = seedOrder(302L, "accepted", otherTechnicianId, technicianId, "noise");
        assertThat(get(reservationsPath(reporterAssignedOther), technicianToken).statusCode()).isEqualTo(200);
        assertError(postJson(reservationsPath(reporterAssignedOther), reserveBody, technicianToken,
                "reserve-reporter-0001", Map.of()), 404, "NOT_FOUND");
        assertError(postJson("/api/work-orders/99999/reservations", reserveBody,
                technicianToken, "reserve-missing-0001", Map.of()), 404, "NOT_FOUND");
        assertStatus(postJson("/api/work-orders/0/reservations", reserveBody, technicianToken,
                "reserve-zero-0001", Map.of()), 400);
        assertStatus(postJson("/api/work-orders/abc/reservations", reserveBody, technicianToken,
                "reserve-abc-0001", Map.of()), 400);
        assertError(postJson(reservePath, reserveBody, technicianToken, null, Map.of()), 400, "IDEMPOTENCY_KEY_REQUIRED");
        assertValidationBodies(reservePath, technicianToken, "reserve-invalid-0001", List.of(
                "{", "[]", "{}", "{\"part_id\":" + oilPartId + "}",
                "{\"quantity\":\"1.00\"}",
                "{\"part_id\":0,\"quantity\":\"1.00\"}",
                "{\"part_id\":-1,\"quantity\":\"1.00\"}",
                "{\"part_id\":\"" + oilPartId + "\",\"quantity\":\"1.00\"}",
                "{\"part_id\":" + oilPartId + ".0,\"quantity\":\"1.00\"}",
                "{\"part_id\":true,\"quantity\":\"1.00\"}",
                "{\"part_id\":null,\"quantity\":\"1.00\"}",
                "{\"part_id\":" + oilPartId + ",\"quantity\":\"0\"}",
                "{\"part_id\":" + oilPartId + ",\"quantity\":\"-1\"}",
                "{\"part_id\":" + oilPartId + ",\"quantity\":\"1e2\"}",
                "{\"part_id\":" + oilPartId + ",\"quantity\":\"1.234\"}",
                "{\"part_id\":" + oilPartId + ",\"quantity\":\"10000000000.00\"}",
                "{\"part_id\":" + oilPartId + ",\"quantity\":1.0}",
                "{\"part_id\":" + oilPartId + ",\"quantity\":null}",
                "{\"part_id\":" + oilPartId + ",\"quantity\":\"1.00\",\"extra\":true}",
                "{\"part_id\":" + oilPartId + ",\"part_id\":" + oilPartId + ",\"quantity\":\"1.00\"}"));
        assertError(postJson(reservePath, null, technicianToken, "reserve-invalid-0002", Map.of()), 400, "VALIDATION_ERROR");
        assertThat(inventoryRepository.allReservations()).isEmpty();
        assertThat(part(oilPartId).reservedQuantity()).isEqualByComparingTo("0.00");
        assertThat(auditsWithAction("spare_part.reserved")).isEmpty();
        assertThat(auditsWithAction("work_order.transition_rejected")).isEmpty();
        assertThat(idempotencyStore.allRecords()).noneMatch(record -> record.endpoint().equals(RESERVE_ENDPOINT));
        String[] invalidStatuses = {"assigned", "pending_acceptance", "pending_close", "completed", "cancelled"};
        for (int index = 0; index < invalidStatuses.length; index++) {
            String invalidStatus = invalidStatuses[index];
            long orderId = seedOrder(400L + index, invalidStatus, technicianId, operatorId, "overheat");
            assertError(postJson(reservationsPath(orderId), reserveBody,
                    technicianToken, "reserve-state-" + index, Map.of()), 409, "INVALID_TRANSITION");
            AuditEntry rejectedAudit = auditsWithAction("work_order.transition_rejected").getLast();
            DomainAssertions.assertFields(rejectedAudit.before(), "status", invalidStatus);
            DomainAssertions.assertFields(rejectedAudit.after(), "attempted_action", "reserve",
                    "expected_from", "accepted/in_progress/paused/returned", "to_status", null,
                    "error_code", "INVALID_TRANSITION");
        }
        long selfReportedPending = seedOrder(410L, "pending_dispatch", null, technicianId, "noise");
        assertError(postJson(reservationsPath(selfReportedPending),
                reserveBody, technicianToken, "reserve-state-self", Map.of()), 404, "NOT_FOUND");
        assertThat(auditsWithAction("work_order.transition_rejected")).hasSize(invalidStatuses.length);
        assertThat(inventoryRepository.allReservations()).isEmpty();
        assertThat(part(oilPartId).reservedQuantity()).isEqualByComparingTo("0.00");
        assertThat(auditsWithAction("spare_part.reserved")).isEmpty();

        HttpResponse<String> reserved = postJson(reservePath, reserveBody, technicianToken,
                "reserve-key-0001", Map.of("X-Trace-Id", "trace-reserve-0001"));
        assertStatus(reserved, 201);
        assertThat(reserved.headers().firstValue("Idempotent-Replay")).isEmpty();
        Map<String, Object> reservedBody = json(reserved);
        assertThat(reservedBody.keySet()).containsExactlyInAnyOrder(RESERVATION_TECH_KEYS);
        assertThat(reservedBody).doesNotContainKeys("unit_price", "currency");
        long reservationId = longValue(reservedBody, "id");
        JsonAssertions.assertFields(reservedBody, "work_order_id", acceptedOrder, "part_id", oilPartId,
                "created_by", technicianId, "part_code", "SP-OIL-001", "name", "空压机油", "unit", "桶",
                "quantity", "1.50", "issued_quantity", "0.00", "released_quantity", "0.00",
                "returned_quantity", "0.00", "status", "active",
                "created_at", "2026-12-17T01:00:00Z", "updated_at", "2026-12-17T01:00:00Z");
        assertPartQty(oilPartId, "on_hand", "3.00", "reserved", "1.50", "available", "1.50");
        assertThat(part(oilPartId).updatedAt()).isEqualTo(T0);
        AuditEntry reservedAudit = singleAudit("spare_part.reserved", technicianId, "technician",
                "work_order", acceptedOrder, "trace-reserve-0001");
        assertStockAuditBefore(reservedAudit, "on_hand_quantity", amount("3.00"),
                "reserved_quantity", amount("0.00"), "available_quantity", amount("3.00"));
        assertReserveAuditAfter(reservedAudit, "part_id", oilPartId, "reservation_id", reservationId,
                "quantity", amount("1.50"), "reservation_status", "active",
                "on_hand_quantity", amount("3.00"), "reserved_quantity", amount("1.50"),
                "available_quantity", amount("1.50"));
        IdempotencyRecord reserveRecord = recordByEndpoint(RESERVE_ENDPOINT);
        assertThat(reserveRecord.actorId()).isEqualTo(technicianId);
        assertThat(reserveRecord.idempotencyKey()).isEqualTo("reserve-key-0001");
        assertThat(reserveRecord.responseStatus()).isEqualTo(201);
        assertThat(reserveRecord.requestHash()).isEqualTo(HashService.requestHash("POST", reservePath, null, reserveBody));
        String reorderedBody = "{\"quantity\":\"1.5\",\"part_id\":" + oilPartId + "}";
        HttpResponse<String> replay = postJson(reservePath, reorderedBody, technicianToken, "reserve-key-0001", Map.of());
        assertStatus(replay, 201);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        Map<String, Object> replayBody = json(replay);
        assertThat(replayBody).isEqualTo(reservedBody);
        assertThat(replayBody.keySet()).doesNotContain("unit_price", "currency");
        assertThat(inventoryRepository.allReservations()).hasSize(1);
        assertThat(auditsWithAction("spare_part.reserved")).hasSize(1);
        assertThat(part(oilPartId).reservedQuantity()).isEqualByComparingTo("1.50");
        assertError(postJson(reservePath, "{\"part_id\":" + oilPartId + ".0,\"quantity\":\"1.50\"}",
                technicianToken, "reserve-key-0001", Map.of()), 400, "VALIDATION_ERROR");
        IdempotencyRecord untouchedReserveRecord = record(RESERVE_ENDPOINT, "reserve-key-0001");
        assertThat(untouchedReserveRecord.state()).isEqualTo("completed");
        assertThat(untouchedReserveRecord.responseStatus()).isEqualTo(201);
        assertThat(untouchedReserveRecord.responseBody()).contains("SP-OIL-001");
        assertThat(untouchedReserveRecord.requestHash()).isEqualTo(
                HashService.requestHash("POST", reservePath, null, reserveBody));
        assertThat(inventoryRepository.allReservations()).hasSize(1);
        assertThat(auditsWithAction("spare_part.reserved")).hasSize(1);
        assertThat(part(oilPartId).reservedQuantity()).isEqualByComparingTo("1.50");
        assertError(postJson(reservePath, reservationBody(filterPartId, "1.00"),
                technicianToken, "reserve-key-0001", Map.of()), 409, "IDEMPOTENCY_KEY_CONFLICT");
        assertError(postJson(reservePath, reservationBody(filterPartId, "1.00"),
                technicianToken, "reserve-stock-0001", Map.of()), 409, "INSUFFICIENT_STOCK");
        assertThat(inventoryRepository.allReservations()).hasSize(1);
        assertThat(part(filterPartId).reservedQuantity()).isEqualByComparingTo("0.00");
        assertThat(auditsWithAction("spare_part.reserved")).hasSize(1);
        assertThat(auditsWithAction("work_order.transition_rejected")).hasSize(invalidStatuses.length);
        assertThat(idempotencyStore.allRecords().stream()
                .noneMatch(record -> record.idempotencyKey().equals("reserve-stock-0001"))).isTrue();
        assertStatus(postJson(receivePath(filterPartId), "{\"quantity\":\"3.00\",\"note\":\"补货\"}", storekeeperToken,
                "reserve-receive-0001", Map.of()), 200);
        HttpResponse<String> retriedReserve = postJson(reservePath, reservationBody(filterPartId, "1.00"),
                technicianToken, "reserve-stock-0001", Map.of());
        assertStatus(retriedReserve, 201);
        assertThat(retriedReserve.headers().firstValue("Idempotent-Replay")).isEmpty();
        assertThat(part(filterPartId).reservedQuantity()).isEqualByComparingTo("1.00");
        assertError(postJson(reservePath, reservationBody(oilPartId, "2.00"),
                technicianToken, "reserve-stock-0002", Map.of()), 409, "INSUFFICIENT_STOCK");
        assertThat(part(oilPartId).reservedQuantity()).isEqualByComparingTo("1.50");
        String[] allowedStatuses = {"in_progress", "paused", "returned"};
        for (int index = 0; index < allowedStatuses.length; index++) {
            long orderId = seedOrder(500L + index, allowedStatuses[index], technicianId, operatorId, "noise");
            assertStatus(postJson(reservationsPath(orderId), reservationBody(filterPartId, "0.50"), technicianToken,
                    "reserve-allowed-" + index, Map.of()), 201);
        }
        assertPartQty(filterPartId, "on_hand", "3.00", "reserved", "2.50", "available", "0.50");
        assertThat(inventoryRepository.allReservations()).hasSize(5);
        assertThat(auditsWithAction("spare_part.reserved")).hasSize(5);
        assertInventoryInvariants();
    }

    @Test
    void concurrentReservationsRespectAvailableStockC02() throws Exception {
        long c02PartId = addPart("SP-C02-001", "竞争件", null, "个", "1.00", "0.00", "10.00");
        receiveStock(c02PartId, "1.00", "期初库存", T0.minusSeconds(3600));
        long orderId = seedOrder(601L, "accepted", technicianId, operatorId, "overheat");
        String path = reservationsPath(orderId);
        String body = reservationBody(c02PartId, "1.00");
        int concurrency = 10;
        List<HttpResponse<String>> responses = runConcurrently(concurrency, index ->
                () -> postJson(path, body, technicianToken, "reserve-c02-" + String.format("%02d", index), Map.of()));
        long createdCount = responses.stream().filter(response -> response.statusCode() == 201).count();
        long conflictCount = responses.stream().filter(response -> response.statusCode() == 409
                        && "INSUFFICIENT_STOCK".equals(json(response).get("code")))
                .count();
        assertThat(createdCount).isEqualTo(1);
        assertThat(conflictCount).isEqualTo(concurrency - 1);
        assertThat(responses).allSatisfy(response -> assertThat(response.statusCode()).isIn(201, 409));
        assertPartQty(c02PartId, "on_hand", "1.00", "reserved", "1.00", "available", "0.00");
        List<ReservationRecord> reservations = inventoryRepository.findReservationsByWorkOrderId(orderId);
        assertThat(reservations).hasSize(1);
        assertThat(reservations.getFirst().status()).isEqualTo("active");
        assertThat(reservations.getFirst().quantity()).isEqualByComparingTo("1.00");
        assertThat(auditsWithAction("spare_part.reserved")).hasSize(1);
        assertInventoryInvariants();
    }

    @Test
    void concurrentReceiveSameKeyC11AndDifferentKeysC14() throws Exception {
        String oilPath = receivePath(oilPartId);
        String sameKeyBody = "{\"quantity\":\"1.00\",\"note\":\"并发1\"}";
        int concurrency = 10;
        List<HttpResponse<String>> c11Responses = runConcurrently(concurrency, index ->
                () -> postJson(oilPath, sameKeyBody, storekeeperToken, "receive-c11-0001", Map.of()));
        assertThat(c11Responses).allSatisfy(response -> assertThat(response.statusCode()).isIn(200, 409));
        List<HttpResponse<String>> c11Successes = statusResponses(c11Responses, 200);
        List<HttpResponse<String>> firstSuccesses = c11Successes.stream()
                .filter(response -> response.headers().firstValue("Idempotent-Replay").isEmpty())
                .toList();
        assertThat(firstSuccesses).hasSize(1);
        HttpResponse<String> firstSuccess = firstSuccesses.getFirst();
        List<HttpResponse<String>> replays = c11Successes.stream()
                .filter(response -> response.headers().firstValue("Idempotent-Replay").map("true"::equals).orElse(false))
                .toList();
        assertThat(replays).hasSize(c11Successes.size() - 1);
        assertThat(replays).allSatisfy(response -> assertThat(response.body()).isEqualTo(firstSuccess.body()));
        assertThat(statusResponses(c11Responses, 409)).allSatisfy(response ->
                assertThat(json(response).get("code")).isEqualTo("IDEMPOTENCY_IN_PROGRESS"));
        assertThat(part(oilPartId).onHandQuantity()).isEqualByComparingTo("4.00");
        assertThat(inventoryRepository.findMovementsByPartId(oilPartId, 1, 100)).hasSize(2);
        assertThat(inventoryRepository.countMovementsByPartId(oilPartId)).isEqualTo(2);
        assertThat(auditsWithAction("spare_part.received")).hasSize(1);
        assertThat(idempotencyStore.allRecords().stream().filter(record -> record.endpoint().equals(RECEIVE_ENDPOINT)
                        && record.idempotencyKey().equals("receive-c11-0001"))).hasSize(1);
        String filterPath = receivePath(filterPartId);
        String c14Body = "{\"quantity\":\"1.00\",\"note\":\"并发2\"}";
        List<HttpResponse<String>> c14Responses = runConcurrently(concurrency, index ->
                () -> postJson(filterPath, c14Body, storekeeperToken, "receive-c14-" + String.format("%02d", index), Map.of()));
        assertThat(c14Responses).allSatisfy(response -> assertThat(response.statusCode()).isEqualTo(200));
        assertPartQty(filterPartId, "on_hand", "10.00", "available", "10.00");
        assertThat(inventoryRepository.countMovementsByPartId(filterPartId)).isEqualTo(concurrency);
        assertThat(auditsWithAction("spare_part.received")).hasSize(1 + concurrency);
        assertInventoryInvariants();
    }

    @Test
    void storekeeperReservationViewRequiresReservationOrMovementAssociation() throws Exception {
        long noAssociation = seedOrder(701L, "accepted", technicianId, operatorId, "noise");
        HttpResponse<String> supervisorEmpty = get(reservationsPath(noAssociation), supervisorToken);
        assertStatus(supervisorEmpty, 200);
        assertThat(mapList(json(supervisorEmpty).get("reservations"))).isEmpty();
        assertThat(mapList(json(supervisorEmpty).get("movements"))).isEmpty();
        assertError(get(reservationsPath(noAssociation), storekeeperToken), 404, "NOT_FOUND");
        long reservationOnly = seedOrder(702L, "accepted", technicianId, operatorId, "noise");
        assertStatus(postJson(reservationsPath(reservationOnly),
                reservationBody(oilPartId, "0.25"), technicianToken, "assoc-reserve-0001", Map.of()), 201);
        HttpResponse<String> reservationOnlyView = get(reservationsPath(reservationOnly), storekeeperToken);
        assertStatus(reservationOnlyView, 200);
        assertThat(mapList(json(reservationOnlyView).get("reservations"))).hasSize(1);
        assertThat(mapList(json(reservationOnlyView).get("movements"))).isEmpty();
        long movementOnly = seedOrder(703L, "accepted", technicianId, operatorId, "noise");
        inventoryRepository.setSparePartQuantities(oilPartId,
                amount("2.75"), amount("0.25"), amount("0.25"), amount("0.00"), T0.plusSeconds(30));
        inventoryRepository.insertStockMovement(oilPartId, movementOnly, null, "issue",
                amount("0.25"), storekeeperId, "仅流水关联", T0.plusSeconds(30));
        HttpResponse<String> movementOnlyView = get(reservationsPath(movementOnly), storekeeperToken);
        assertStatus(movementOnlyView, 200);
        assertThat(mapList(json(movementOnlyView).get("reservations"))).isEmpty();
        List<Map<String, Object>> movementOnlyMovements = mapList(json(movementOnlyView).get("movements"));
        assertThat(movementOnlyMovements).hasSize(1);
        assertThat(longValue(movementOnlyMovements.getFirst(), "work_order_id")).isEqualTo(movementOnly);
        assertInventoryInvariants();
    }

    @Test
    void invalidUtf8IsRejectedWithNoSideEffectsForReceiveAndReserve() throws Exception {
        long acceptedOrder = seedOrder(801L, "accepted", technicianId, operatorId, "overheat");
        byte[] invalidReceiveBody = jsonWithInvalidUtf8Byte("{\"quantity\":\"2.00\",\"note\":\"", "\"}");
        assertError(postBytes(receivePath(filterPartId), invalidReceiveBody,
                storekeeperToken, "utf8-receive-0001", Map.of()), 400, "VALIDATION_ERROR");
        byte[] invalidReserveBody = jsonWithInvalidUtf8Byte("{\"part_id\":" + oilPartId + ",\"quantity\":\"1.00", "\"}");
        assertError(postBytes(reservationsPath(acceptedOrder), invalidReserveBody,
                technicianToken, "utf8-reserve-0001", Map.of()), 400, "VALIDATION_ERROR");
        assertThat(part(filterPartId).onHandQuantity()).isEqualByComparingTo("0.00");
        assertThat(part(oilPartId).reservedQuantity()).isEqualByComparingTo("0.00");
        assertThat(inventoryRepository.countMovementsByPartId(filterPartId)).isZero();
        assertThat(inventoryRepository.allReservations()).isEmpty();
        assertThat(auditsWithAction("spare_part.received")).isEmpty();
        assertThat(auditsWithAction("spare_part.reserved")).isEmpty();
        assertThat(auditsWithAction("work_order.transition_rejected")).isEmpty();
        assertThat(idempotencyStore.allRecords()).isEmpty();
        assertInventoryInvariants();
    }

    @Test
    void inconsistentInventoryCausesReceiveAndReserveRollback() throws Exception {
        inventoryRepository.insertStockMovement(filterPartId, null, null, "receive",
                amount("1.00"), storekeeperId, "不一致夹具", T0.minusSeconds(10));
        HttpResponse<String> receiveResponse = postJson(receivePath(filterPartId),
                "{\"quantity\":\"2.00\"}", storekeeperToken, "rollback-receive-0001", Map.of());
        assertError(receiveResponse, 500, "INTERNAL_ERROR");
        OpenApiSchemaValidator.validate("ErrorResponse", receiveResponse.body());
        assertThat(part(filterPartId).onHandQuantity()).isEqualByComparingTo("0.00");
        assertThat(inventoryRepository.countMovementsByPartId(filterPartId)).isEqualTo(1);
        assertThat(auditsWithAction("spare_part.received")).isEmpty();
        assertThat(idempotencyStore.allRecords().stream()
                .noneMatch(record -> "rollback-receive-0001".equals(record.idempotencyKey()))).isTrue();
        long acceptedOrder = seedOrder(802L, "accepted", technicianId, operatorId, "overheat");
        inventoryRepository.insertReservation(acceptedOrder, oilPartId, amount("1.00"), technicianId, T0, T0);
        HttpResponse<String> reserveResponse = postJson(reservationsPath(acceptedOrder),
                reservationBody(oilPartId, "0.50"), technicianToken, "rollback-reserve-0001", Map.of());
        assertError(reserveResponse, 500, "INTERNAL_ERROR");
        OpenApiSchemaValidator.validate("ErrorResponse", reserveResponse.body());
        assertThat(inventoryRepository.allReservations()).hasSize(1);
        assertThat(part(oilPartId).reservedQuantity()).isEqualByComparingTo("0.00");
        assertThat(part(oilPartId).onHandQuantity()).isEqualByComparingTo("3.00");
        assertThat(auditsWithAction("spare_part.reserved")).isEmpty();
        assertThat(idempotencyStore.allRecords().stream()
                .noneMatch(record -> "rollback-reserve-0001".equals(record.idempotencyKey()))).isTrue();

        // Re-sync the deliberately broken fixtures so the shared invariant check can run.
        inventoryRepository.setSparePartQuantities(filterPartId,
                amount("1.00"), amount("0.00"), amount("0.00"), amount("0.00"), T0);
        inventoryRepository.setSparePartQuantities(oilPartId, amount("3.00"), amount("1.00"), amount("0.00"), amount("0.00"), T0);
        assertInventoryInvariants();
    }

    @Test
    void expiredIdempotencyKeysAfter24HoursAreTreatedAsNewRequests() throws Exception {
        String receivePath = receivePath(filterPartId);
        String receiveBody1 = "{\"quantity\":\"2.00\",\"note\":\"首单\"}";
        HttpResponse<String> firstReceive = postJson(receivePath, receiveBody1, storekeeperToken,
                "expiry-receive-0001", Map.of());
        assertStatus(firstReceive, 200);
        assertThat(firstReceive.headers().firstValue("Idempotent-Replay")).isEmpty();
        HttpResponse<String> replayReceive = postJson(receivePath, receiveBody1, storekeeperToken,
                "expiry-receive-0001", Map.of());
        assertStatus(replayReceive, 200);
        assertThat(replayReceive.headers().firstValue("Idempotent-Replay")).contains("true");

        clock.setInstant(T0.plus(IdempotencyConstants.RETENTION_DURATION).plusSeconds(1));
        storekeeperToken = token(storekeeperId, "storekeeper1", Role.STOREKEEPER, null);
        technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        String receiveBody2 = "{\"quantity\":\"1.00\",\"note\":\"过期后新请求\"}";
        HttpResponse<String> renewedReceive = postJson(receivePath, receiveBody2, storekeeperToken,
                "expiry-receive-0001", Map.of());
        assertStatus(renewedReceive, 200);
        assertThat(renewedReceive.headers().firstValue("Idempotent-Replay")).isEmpty();
        JsonAssertions.assertFields(map(json(renewedReceive).get("movement")), "quantity", "1.00", "note", "过期后新请求");
        assertThat(part(filterPartId).onHandQuantity()).isEqualByComparingTo("3.00");
        assertThat(inventoryRepository.countMovementsByPartId(filterPartId)).isEqualTo(2);
        assertThat(auditsWithAction("spare_part.received")).hasSize(2);
        IdempotencyRecord renewedReceiveRecord = record(RECEIVE_ENDPOINT, "expiry-receive-0001");
        assertThat(renewedReceiveRecord.requestHash()).isEqualTo(
                HashService.requestHash("POST", receivePath, null, receiveBody2));
        assertThat(renewedReceiveRecord.expiresAt()).isEqualTo(clock.instant().plus(IdempotencyConstants.RETENTION_DURATION));
        long acceptedOrder = seedOrder(803L, "accepted", technicianId, operatorId, "overheat");
        String reservePath = reservationsPath(acceptedOrder);
        String reserveBody1 = reservationBody(oilPartId, "0.50");
        HttpResponse<String> firstReserve = postJson(reservePath, reserveBody1, technicianToken, "expiry-reserve-0001", Map.of());
        assertStatus(firstReserve, 201);
        assertThat(firstReserve.headers().firstValue("Idempotent-Replay")).isEmpty();
        long firstReservationId = longValue(json(firstReserve), "id");
        HttpResponse<String> replayReserve = postJson(reservePath, reserveBody1, technicianToken,
                "expiry-reserve-0001", Map.of());
        assertStatus(replayReserve, 201);
        assertThat(replayReserve.headers().firstValue("Idempotent-Replay")).contains("true");

        clock.setInstant(clock.instant().plus(IdempotencyConstants.RETENTION_DURATION).plusSeconds(1));
        storekeeperToken = token(storekeeperId, "storekeeper1", Role.STOREKEEPER, null);
        technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        String reserveBody2 = reservationBody(oilPartId, "0.25");
        HttpResponse<String> renewedReserve = postJson(reservePath, reserveBody2, technicianToken,
                "expiry-reserve-0001", Map.of());
        assertStatus(renewedReserve, 201);
        assertThat(renewedReserve.headers().firstValue("Idempotent-Replay")).isEmpty();
        long renewedReservationId = longValue(json(renewedReserve), "id");
        assertThat(renewedReservationId).isNotEqualTo(firstReservationId);
        assertThat(part(oilPartId).reservedQuantity()).isEqualByComparingTo("0.75");
        assertThat(inventoryRepository.allReservations()).hasSize(2);
        assertThat(auditsWithAction("spare_part.reserved")).hasSize(2);
        IdempotencyRecord renewedReserveRecord = record(RESERVE_ENDPOINT, "expiry-reserve-0001");
        assertThat(renewedReserveRecord.requestHash()).isEqualTo(
                HashService.requestHash("POST", reservePath, null, reserveBody2));
        assertThat(renewedReserveRecord.expiresAt()).isEqualTo(clock.instant().plus(IdempotencyConstants.RETENTION_DURATION));
        assertInventoryInvariants();
    }

    @Test
    void emptySparePartPageMatchesOpenApiSchemaForBothRoleProjections() throws Exception {
        for (String roleToken : List.of(supervisorToken, technicianToken)) {
            HttpResponse<String> page = get("/api/spare-parts?page=3&size=1", roleToken);
            assertStatus(page, 200);
            Map<String, Object> body = json(page);
            assertPage(body, 3, 1, 2);
            assertThat((List<?>) body.get("items")).isEmpty();
            OpenApiSchemaValidator.validate("SparePartListResponse", page.body());
        }
        assertInventoryInvariants();
    }

    @Test
    void issueValidatesRolesBodyStockAndWritesPartialFullAuditAndIdempotency() throws Exception {
        long orderId = seedOrder(901L, "accepted", technicianId, operatorId, "overheat");
        long reservationId = reserve(orderId, oilPartId, "2.00", "issue-setup-reserve");
        String path = reservationPath(reservationId, "issue");
        assertStatus(postJson(path, mutationBody("1.00"), null, "issue-unauth-0001", Map.of()), 401);
        assertForbidden(path, mutationBody("1.00"), "issue-forbid-0001", operatorToken, technicianToken, supervisorToken);
        assertStatus(postJson("/api/reservations/0/issue", mutationBody("1.00"), storekeeperToken,
                "issue-path-0001", Map.of()), 400);
        assertStatus(postJson("/api/reservations/abc/issue", mutationBody("1.00"), storekeeperToken,
                "issue-path-0002", Map.of()), 400);
        assertError(postJson("/api/reservations/99999/issue", mutationBody("1.00"), storekeeperToken,
                "issue-missing-0001", Map.of()), 404, "NOT_FOUND");
        assertError(postJson(path, mutationBody("1.00"), storekeeperToken, null, Map.of()), 400, "IDEMPOTENCY_KEY_REQUIRED");
        assertValidationBodies(path, storekeeperToken, "issue-invalid-0001", List.of(
                "{", "[]", "{}", "{\"quantity\":\"0\"}", "{\"quantity\":\"-1\"}",
                "{\"quantity\":\"1.234\"}", "{\"quantity\":\"1e2\"}", "{\"quantity\":1}",
                "{\"quantity\":null}", "{\"quantity\":\"1\",\"extra\":true}",
                "{\"quantity\":\"1\",\"quantity\":\"2\"}", "{\"quantity\":\"10000000000.00\"}"));
        assertStatus(postJson(path, null, storekeeperToken, "issue-invalid-0002", Map.of()), 400);
        assertError(postBytes(path, jsonWithInvalidUtf8Byte("{\"quantity\":\"1.00", "\"}"),
                storekeeperToken, "issue-utf8-0001", Map.of()), 400, "VALIDATION_ERROR");
        assertThat(auditsWithAction("spare_part.issued")).isEmpty();
        assertThat(inventoryRepository.countMovementsByPartId(oilPartId)).isEqualTo(1);
        assertThat(part(oilPartId).onHandQuantity()).isEqualByComparingTo("3.00");
        assertThat(part(oilPartId).reservedQuantity()).isEqualByComparingTo("2.00");
        assertThat(idempotencyStore.allRecords()).noneMatch(record -> record.endpoint().equals(ISSUE_ENDPOINT));
        String issueBody = mutationBody("1.00");
        HttpResponse<String> issued = postJson(path, issueBody, storekeeperToken,
                "issue-key-0001", Map.of("X-Trace-Id", "trace-issue-0001"));
        assertStatus(issued, 200);
        assertThat(issued.headers().firstValue("Idempotent-Replay")).isEmpty();
        OpenApiSchemaValidator.validate("ReservationMutationResponse", issued.body());
        Map<String, Object> issuedBody = json(issued);
        assertThat(issuedBody.keySet()).containsExactlyInAnyOrder("reservation", "movement", "spare_part");
        Map<String, Object> issuedReservation = map(issuedBody.get("reservation"));
        assertThat(issuedReservation.keySet()).containsExactlyInAnyOrder(RESERVATION_FULL_KEYS);
        JsonAssertions.assertFields(issuedReservation, "id", reservationId, "quantity", "2.00", "issued_quantity", "1.00",
                "released_quantity", "0.00", "returned_quantity", "0.00",
                "status", "partially_issued", "updated_at", "2026-12-17T01:00:00Z");
        Map<String, Object> issuedMovement = map(issuedBody.get("movement"));
        long issueMovementId = longValue(issuedMovement, "id");
        assertThat(issuedMovement.keySet()).containsExactlyInAnyOrder(MOVEMENT_KEYS);
        JsonAssertions.assertFields(issuedMovement, "part_id", oilPartId, "work_order_id", orderId,
                "reservation_id", reservationId, "operator_id", storekeeperId, "note", null,
                "type", "issue", "quantity", "1.00", "created_at", "2026-12-17T01:00:00Z");
        JsonAssertions.assertFields(map(issuedBody.get("spare_part")), "on_hand_quantity", "2.00",
                "reserved_quantity", "1.00", "available_quantity", "1.00",
                "issued_quantity", "1.00", "returned_quantity", "0.00",
                "updated_at", "2026-12-17T01:00:00Z");
        AuditEntry issuedAudit = singleAudit("spare_part.issued", storekeeperId, "storekeeper",
                "work_order", orderId, "trace-issue-0001");
        assertThat(issuedAudit.ip()).isNotBlank();
        assertReservationAuditBefore(issuedAudit, "on_hand_quantity", amount("3.00"),
                "reserved_quantity", amount("2.00"), "available_quantity", amount("1.00"),
                "issued_quantity", amount("0.00"), "returned_quantity", amount("0.00"),
                "reservation_issued_quantity", amount("0.00"),
                "reservation_returned_quantity", amount("0.00"),
                "reservation_released_quantity", amount("0.00"), "reservation_status", "active");
        assertMovementAuditAfter(issuedAudit, "part_id", oilPartId, "reservation_id", reservationId,
                "quantity", amount("1.00"), "movement_id", issueMovementId,
                "reservation_status", "partially_issued", "issued_quantity", amount("1.00"),
                "returned_quantity", amount("0.00"), "reservation_issued_quantity", amount("1.00"),
                "reservation_returned_quantity", amount("0.00"),
                "reservation_released_quantity", amount("0.00"),
                "on_hand_quantity", amount("2.00"), "reserved_quantity", amount("1.00"),
                "available_quantity", amount("1.00"));
        IdempotencyRecord issueRecord = recordByEndpoint(ISSUE_ENDPOINT);
        assertThat(issueRecord.actorId()).isEqualTo(storekeeperId);
        assertThat(issueRecord.idempotencyKey()).isEqualTo("issue-key-0001");
        assertThat(issueRecord.responseStatus()).isEqualTo(200);
        assertThat(issueRecord.requestHash()).isEqualTo(HashService.requestHash("POST", path, null, issueBody));
        HttpResponse<String> replay = postJson(path, "{ \"quantity\" : \"1.00\" }", storekeeperToken, "issue-key-0001", Map.of());
        assertStatus(replay, 200);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(replay)).isEqualTo(issuedBody);
        assertThat(auditsWithAction("spare_part.issued")).hasSize(1);
        assertThat(inventoryRepository.countMovementsByPartId(oilPartId)).isEqualTo(2);
        assertError(postJson(path, mutationBody("0.50"), storekeeperToken, "issue-key-0001", Map.of()),
                409, "IDEMPOTENCY_KEY_CONFLICT");
        assertError(postJson(path, mutationBody("1.50"), storekeeperToken, "issue-retry-0001", Map.of()),
                409, "RESERVATION_EXCEEDED");
        assertThat(idempotencyStore.allRecords().stream()
                .noneMatch(record -> record.idempotencyKey().equals("issue-retry-0001"))).isTrue();
        assertThat(part(oilPartId).issuedQuantity()).isEqualByComparingTo("1.00");
        assertThat(auditsWithAction("spare_part.issued")).hasSize(1);
        HttpResponse<String> fullIssue = postJson(path, mutationBody("1.00"), storekeeperToken, "issue-retry-0001", Map.of());
        assertStatus(fullIssue, 200);
        assertThat(fullIssue.headers().firstValue("Idempotent-Replay")).isEmpty();
        JsonAssertions.assertFields(map(json(fullIssue).get("reservation")), "issued_quantity", "2.00", "status", "issued");
        JsonAssertions.assertFields(map(json(fullIssue).get("spare_part")), "on_hand_quantity", "1.00",
                "reserved_quantity", "0.00", "available_quantity", "1.00", "issued_quantity", "2.00");
        List<AuditEntry> twoIssues = auditsWithAction("spare_part.issued");
        assertThat(twoIssues).hasSize(2);
        DomainAssertions.assertFields(twoIssues.get(1).before(), "reservation_status", "partially_issued");
        DomainAssertions.assertFields(twoIssues.get(1).after(), "reservation_status", "issued");
        assertError(postJson(path, mutationBody("0.50"), storekeeperToken,
                "issue-after-full-0001", Map.of()), 409, "RESERVATION_EXCEEDED");
        assertThat(auditsWithAction("spare_part.issued")).hasSize(2);
        assertThat(inventoryRepository.countMovementsByPartId(oilPartId)).isEqualTo(3);
        long shortageOrder = seedOrder(902L, "accepted", technicianId, operatorId, "noise");
        long shortageReservation = reserve(shortageOrder, oilPartId, "1.00", "issue-shortage-reserve");
        inventoryRepository.setSparePartQuantities(oilPartId, amount("0.00"), amount("1.00"), amount("2.00"), amount("0.00"), T0);
        assertError(postJson(reservationPath(shortageReservation, "issue"), mutationBody("1.00"),
                storekeeperToken, "issue-insufficient-0001", Map.of()), 409, "INSUFFICIENT_STOCK");
        assertThat(auditsWithAction("spare_part.issued")).hasSize(2);
        assertReservationState(shortageReservation, "status", "active");
        assertThat(idempotencyStore.allRecords().stream()
                .noneMatch(record -> record.idempotencyKey().equals("issue-insufficient-0001"))).isTrue();
        inventoryRepository.setSparePartQuantities(oilPartId, amount("1.00"), amount("1.00"), amount("2.00"), amount("0.00"), T0);
        assertInventoryInvariants();
    }

    @Test
    void returnValidatesRolesStatesQuantitiesAndSupportsReleasedToReturned() throws Exception {
        long orderId = seedOrder(911L, "accepted", technicianId, operatorId, "overheat");
        long reservationId = reserve(orderId, oilPartId, "2.00", "return-setup-reserve");
        assertStatus(issue(reservationId, "1.00", "return-setup-issue"), 200);
        String path = reservationPath(reservationId, "return");
        assertStatus(postJson(path, mutationBody("0.50"), null, "return-unauth-0001", Map.of()), 401);
        assertForbidden(path, mutationBody("0.50"), "return-forbid-0001", operatorToken, technicianToken, supervisorToken);
        assertStatus(postJson("/api/reservations/0/return", mutationBody("0.50"), storekeeperToken,
                "return-path-0001", Map.of()), 400);
        assertStatus(postJson("/api/reservations/abc/return", mutationBody("0.50"), storekeeperToken,
                "return-path-0002", Map.of()), 400);
        assertStatus(postJson("/api/reservations/99999/return", mutationBody("0.50"), storekeeperToken,
                "return-missing-0001", Map.of()), 404);
        assertError(postJson(path, mutationBody("0.50"), storekeeperToken, null, Map.of()), 400, "IDEMPOTENCY_KEY_REQUIRED");
        assertValidationBodies(path, storekeeperToken, "return-invalid-0001", List.of(
                "{}", "{\"quantity\":\"0\"}", "{\"quantity\":\"-1\"}",
                "{\"quantity\":\"0.501\"}", "{\"quantity\":1}", "{\"quantity\":\"0.5\",\"extra\":1}"));
        assertThat(auditsWithAction("spare_part.returned")).isEmpty();
        assertThat(part(oilPartId).returnedQuantity()).isEqualByComparingTo("0.00");
        String firstBody = mutationBody("0.50");
        HttpResponse<String> firstReturn = postJson(path, firstBody, storekeeperToken,
                "return-key-0001", Map.of("X-Trace-Id", "trace-return-0001"));
        assertStatus(firstReturn, 200);
        assertThat(firstReturn.headers().firstValue("Idempotent-Replay")).isEmpty();
        OpenApiSchemaValidator.validate("ReservationMutationResponse", firstReturn.body());
        Map<String, Object> firstBodyJson = json(firstReturn);
        JsonAssertions.assertFields(map(firstBodyJson.get("reservation")), "issued_quantity", "1.00",
                "returned_quantity", "0.50", "released_quantity", "0.00",
                "status", "partially_issued");
        Map<String, Object> firstMovement = map(firstBodyJson.get("movement"));
        long firstMovementId = longValue(firstMovement, "id");
        JsonAssertions.assertFields(firstMovement, "work_order_id", orderId, "reservation_id", reservationId,
                "operator_id", storekeeperId, "type", "return", "quantity", "0.50");
        JsonAssertions.assertFields(map(firstBodyJson.get("spare_part")), "on_hand_quantity", "2.50",
                "reserved_quantity", "1.00", "available_quantity", "1.50",
                "issued_quantity", "1.00", "returned_quantity", "0.50");
        AuditEntry firstAudit = singleAudit("spare_part.returned", storekeeperId, "storekeeper",
                "work_order", orderId, "trace-return-0001");
        assertReservationAuditBefore(firstAudit, "on_hand_quantity", amount("2.00"),
                "reserved_quantity", amount("1.00"), "available_quantity", amount("1.00"),
                "reservation_status", "partially_issued",
                "reservation_issued_quantity", amount("1.00"),
                "reservation_returned_quantity", amount("0.00"),
                "reservation_released_quantity", amount("0.00"),
                "returned_quantity", amount("0.00"));
        assertMovementAuditAfter(firstAudit, "part_id", oilPartId, "reservation_id", reservationId,
                "quantity", amount("0.50"), "movement_id", firstMovementId,
                "reservation_status", "partially_issued", "returned_quantity", amount("0.50"),
                "reservation_issued_quantity", amount("1.00"),
                "reservation_returned_quantity", amount("0.50"),
                "reservation_released_quantity", amount("0.00"),
                "on_hand_quantity", amount("2.50"), "available_quantity", amount("1.50"));
        HttpResponse<String> replay = postJson(path, "{ \"quantity\" : \"0.50\" }", storekeeperToken,
                "return-key-0001", Map.of());
        assertStatus(replay, 200);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(replay)).isEqualTo(firstBodyJson);
        assertError(postJson(path, mutationBody("0.25"), storekeeperToken, "return-key-0001", Map.of()),
                409, "IDEMPOTENCY_KEY_CONFLICT");
        assertThat(auditsWithAction("spare_part.returned")).hasSize(1);
        assertError(postBytes(path, jsonWithInvalidUtf8Byte("{\"quantity\":\"0.5", "\"}"),
                storekeeperToken, "return-key-0001", Map.of()), 400, "VALIDATION_ERROR");
        assertThat(auditsWithAction("spare_part.returned")).hasSize(1);
        assertThat(part(oilPartId).returnedQuantity()).isEqualByComparingTo("0.50");
        assertError(postJson(path, mutationBody("0.75"), storekeeperToken, "return-over-0001", Map.of()), 409, "RETURN_EXCEEDED");
        assertThat(idempotencyStore.allRecords().stream()
                .noneMatch(record -> record.idempotencyKey().equals("return-over-0001"))).isTrue();
        assertThat(auditsWithAction("spare_part.returned")).hasSize(1);
        HttpResponse<String> secondReturn = postJson(path, mutationBody("0.50"), storekeeperToken, "return-key-0002", Map.of());
        assertStatus(secondReturn, 200);
        JsonAssertions.assertFields(map(json(secondReturn).get("reservation")), "returned_quantity", "1.00",
                "released_quantity", "1.00", "status", "returned");
        List<AuditEntry> twoReturns = auditsWithAction("spare_part.returned");
        assertThat(twoReturns).hasSize(2);
        AuditEntry secondReturnAudit = twoReturns.get(1);
        DomainAssertions.assertFields(secondReturnAudit.before(), "reservation_released_quantity", amount("0.00"));
        DomainAssertions.assertFields(secondReturnAudit.after(), "reservation_released_quantity", amount("1.00"));
        JsonAssertions.assertFields(map(json(secondReturn).get("spare_part")), "on_hand_quantity", "3.00",
                "reserved_quantity", "0.00", "available_quantity", "3.00",
                "returned_quantity", "1.00");
        assertError(postJson(path, mutationBody("0.25"), storekeeperToken,
                "return-after-0001", Map.of()), 409, "RETURN_EXCEEDED");
        long order2 = seedOrder(912L, "accepted", technicianId, operatorId, "noise");
        long reservation2 = reserve(order2, oilPartId, "1.00", "return2-setup-reserve");
        assertStatus(issue(reservation2, "1.00", "return2-setup-issue"), 200);
        HttpResponse<String> partialOfIssued = returnStock(reservation2, "0.25", "return2-partial-0001");
        assertStatus(partialOfIssued, 200);
        JsonAssertions.assertFields(map(json(partialOfIssued).get("reservation")), "status", "issued", "returned_quantity", "0.25");
        HttpResponse<String> fullOfIssued = returnStock(reservation2, "0.75", "return2-full-0001");
        assertStatus(fullOfIssued, 200);
        JsonAssertions.assertFields(map(json(fullOfIssued).get("reservation")), "status", "returned", "released_quantity", "0.00");
        JsonAssertions.assertFields(map(json(fullOfIssued).get("spare_part")), "on_hand_quantity", "3.00");
        long activeOrder = seedOrder(913L, "accepted", technicianId, operatorId, "vibration");
        long activeReservation = reserve(activeOrder, oilPartId, "1.00", "return-active-reserve");
        assertError(returnStock(activeReservation, "0.50", "return-active-0001"), 409, "RETURN_EXCEEDED");
        assertReservationState(activeReservation, "status", "active");
        long releasedOrder = seedOrder(914L, "accepted", technicianId, operatorId, "overheat");
        long releasedReservation = reserve(releasedOrder, oilPartId, "2.00", "return-released-reserve");
        assertStatus(issue(releasedReservation, "1.00", "return-released-issue"), 200);
        HttpResponse<String> released = release(releasedReservation, "return-released-release");
        assertStatus(released, 200);
        JsonAssertions.assertFields(map(json(released).get("reservation")), "status", "released");
        HttpResponse<String> releasedReturn = returnStock(releasedReservation, "1.00", "return-released-return");
        assertStatus(releasedReturn, 200);
        JsonAssertions.assertFields(map(json(releasedReturn).get("reservation")), "status", "returned",
                "released_quantity", "1.00", "issued_quantity", "1.00", "returned_quantity", "1.00");
        assertThat(auditsWithAction("spare_part.returned")).hasSize(5);
        assertInventoryInvariants();
    }

    @Test
    void releaseReleasesOnlyRemainingSupportsIdempotencyAndRejectsRepeatedOrWrongState() throws Exception {
        long orderId = seedOrder(921L, "accepted", technicianId, operatorId, "overheat");
        long reservationId = reserve(orderId, oilPartId, "2.00", "release-setup-reserve");
        String path = reservationPath(reservationId, "release");
        assertStatus(postJson(path, null, null, "release-unauth-0001", Map.of()), 401);
        assertForbidden(path, null, "release-forbid-0001", operatorToken, technicianToken, storekeeperToken);
        assertStatus(postJson("/api/reservations/0/release", null, supervisorToken, "release-path-0001", Map.of()), 400);
        assertStatus(postJson("/api/reservations/abc/release", null, supervisorToken, "release-path-0002", Map.of()), 400);
        assertStatus(postJson("/api/reservations/99999/release", null, supervisorToken, "release-missing-0001", Map.of()), 404);
        assertError(postJson(path, null, supervisorToken, null, Map.of()), 400, "IDEMPOTENCY_KEY_REQUIRED");
        assertThat(auditsWithAction("spare_part.released")).isEmpty();
        assertThat(part(oilPartId).reservedQuantity()).isEqualByComparingTo("2.00");
        HttpResponse<String> released = postJson(path, null, supervisorToken,
                "release-key-0001", Map.of("X-Trace-Id", "trace-release-0001"));
        assertStatus(released, 200);
        assertThat(released.headers().firstValue("Idempotent-Replay")).isEmpty();
        OpenApiSchemaValidator.validate("ReservationMutationResponse", released.body());
        Map<String, Object> releasedBody = json(released);
        assertThat(releasedBody.keySet()).containsExactlyInAnyOrder("reservation", "movement", "spare_part");
        assertThat(releasedBody).containsEntry("movement", null);
        JsonAssertions.assertFields(map(releasedBody.get("reservation")), "status", "released",
                "quantity", "2.00", "issued_quantity", "0.00", "released_quantity", "2.00",
                "returned_quantity", "0.00");
        JsonAssertions.assertFields(map(releasedBody.get("spare_part")), "on_hand_quantity", "3.00",
                "reserved_quantity", "0.00", "available_quantity", "3.00",
                "issued_quantity", "0.00", "returned_quantity", "0.00");
        AuditEntry releaseAudit = singleAudit("spare_part.released", supervisorId, "supervisor",
                "work_order", orderId, "trace-release-0001");
        assertReservationAuditBefore(releaseAudit, "on_hand_quantity", amount("3.00"),
                "reserved_quantity", amount("2.00"), "available_quantity", amount("1.00"),
                "issued_quantity", amount("0.00"), "returned_quantity", amount("0.00"),
                "reservation_issued_quantity", amount("0.00"),
                "reservation_returned_quantity", amount("0.00"),
                "reservation_released_quantity", amount("0.00"), "reservation_status", "active");
        assertReleaseAuditAfter(releaseAudit, "part_id", oilPartId, "reservation_id", reservationId,
                "quantity", amount("2.00"), "reservation_issued_quantity", amount("0.00"),
                "reservation_returned_quantity", amount("0.00"),
                "reservation_released_quantity", amount("2.00"),
                "reservation_status", "released", "on_hand_quantity", amount("3.00"),
                "reserved_quantity", amount("0.00"), "available_quantity", amount("3.00"));
        HttpResponse<String> replay = postJson(path, null, supervisorToken, "release-key-0001", Map.of());
        assertStatus(replay, 200);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(replay)).isEqualTo(releasedBody);
        assertThat(auditsWithAction("spare_part.released")).hasSize(1);
        assertError(postJson(path, null, supervisorToken, "release-key-0002", Map.of()), 409, "INVALID_TRANSITION");
        assertThat(idempotencyStore.allRecords().stream()
                .noneMatch(record -> "release-key-0002".equals(record.idempotencyKey()))).isTrue();
        assertThat(auditsWithAction("spare_part.released")).hasSize(1);
        assertThat(part(oilPartId).reservedQuantity()).isEqualByComparingTo("0.00");
        long order2 = seedOrder(922L, "accepted", technicianId, operatorId, "noise");
        long reservation2 = reserve(order2, oilPartId, "1.00", "release2-setup-reserve");
        assertError(postJson(reservationPath(reservation2, "release"), null, supervisorToken,
                "release-key-0001", Map.of()), 409, "IDEMPOTENCY_KEY_CONFLICT");
        long partialOrder = seedOrder(923L, "accepted", technicianId, operatorId, "overheat");
        long partialReservation = reserve(partialOrder, oilPartId, "2.00", "release3-setup-reserve");
        assertStatus(issue(partialReservation, "1.00", "release3-setup-issue"), 200);
        HttpResponse<String> partialRelease = release(partialReservation, "release3-key-0001");
        assertStatus(partialRelease, 200);
        JsonAssertions.assertFields(map(json(partialRelease).get("reservation")), "status", "released",
                "issued_quantity", "1.00", "released_quantity", "1.00");
        JsonAssertions.assertFields(map(json(partialRelease).get("spare_part")), "on_hand_quantity", "2.00",
                "reserved_quantity", "1.00", "available_quantity", "1.00", "issued_quantity", "1.00");
        assertStatus(postJson(reservationPath(partialReservation, "release"), null, supervisorToken,
                "release3-key-0002", Map.of()), 409);
        assertThat(auditsWithAction("spare_part.released")).hasSize(2);
        long issuedOrder = seedOrder(924L, "accepted", technicianId, operatorId, "vibration");
        long issuedReservation = reserve(issuedOrder, oilPartId, "1.00", "release4-setup-reserve");
        assertStatus(issue(issuedReservation, "1.00", "release4-setup-issue"), 200);
        assertError(postJson(reservationPath(issuedReservation, "release"), null, supervisorToken,
                "release4-key-0001", Map.of()), 409, "INVALID_TRANSITION");
        assertReservationState(issuedReservation, "status", "issued");
        assertInventoryInvariants();
    }

    @Test
    void concurrentIssueAndReturnRespectAtomicGuardsC03C05C16() throws Exception {
        long c03Order = seedOrder(931L, "accepted", technicianId, operatorId, "overheat");
        long c03Reservation = reserve(c03Order, oilPartId, "1.00", "c03-setup-reserve");
        String c03Path = reservationPath(c03Reservation, "issue");
        List<HttpResponse<String>> c03Responses = runConcurrently(2, index ->
                () -> postJson(c03Path, mutationBody("1.00"), storekeeperToken, "c03-issue-key-" + index, Map.of()));
        assertThat(statusResponses(c03Responses, 200)).hasSize(1);
        List<HttpResponse<String>> c03Conflicts = statusResponses(c03Responses, 409);
        assertThat(c03Conflicts).hasSize(1);
        assertThat(json(c03Conflicts.getFirst()).get("code")).isEqualTo("RESERVATION_EXCEEDED");
        assertPartQty(oilPartId, "on_hand", "2.00", "reserved", "0.00", "issued", "1.00");
        assertReservationState(c03Reservation, "status", "issued");
        assertThat(movementCount("issue")).isEqualTo(1);
        assertThat(auditsWithAction("spare_part.issued")).hasSize(1);
        long c05Order = seedOrder(932L, "accepted", technicianId, operatorId, "noise");
        long c05Reservation = reserve(c05Order, oilPartId, "1.00", "c05-setup-reserve");
        String c05Path = reservationPath(c05Reservation, "issue");
        List<HttpResponse<String>> c05Responses = runConcurrently(10, index ->
                () -> postJson(c05Path, mutationBody("1.00"), storekeeperToken, "c05-issue-key-" + index, Map.of()));
        assertThat(statusResponses(c05Responses, 200)).hasSize(1);
        List<HttpResponse<String>> c05Conflicts = statusResponses(c05Responses, 409);
        assertThat(c05Conflicts).hasSize(9);
        assertThat(c05Conflicts).allSatisfy(response ->
                assertThat(json(response).get("code")).isEqualTo("RESERVATION_EXCEEDED"));
        assertPartQty(oilPartId, "on_hand", "1.00", "reserved", "0.00", "available", "1.00", "issued", "2.00");
        assertThat(movementCount("issue")).isEqualTo(2);
        assertThat(auditsWithAction("spare_part.issued")).hasSize(2);
        long c16Order = seedOrder(933L, "accepted", technicianId, operatorId, "overheat");
        long c16Reservation = reserve(c16Order, oilPartId, "1.00", "c16-setup-reserve");
        assertStatus(issue(c16Reservation, "1.00", "c16-setup-issue"), 200);
        String c16Path = reservationPath(c16Reservation, "return");
        List<HttpResponse<String>> c16Responses = runConcurrently(2, index ->
                () -> postJson(c16Path, mutationBody("1.00"), storekeeperToken, "c16-return-key-" + index, Map.of()));
        assertThat(statusResponses(c16Responses, 200)).hasSize(1);
        List<HttpResponse<String>> c16Conflicts = statusResponses(c16Responses, 409);
        assertThat(c16Conflicts).hasSize(1);
        assertThat(json(c16Conflicts.getFirst()).get("code")).isEqualTo("RETURN_EXCEEDED");
        assertPartQty(oilPartId, "on_hand", "1.00", "returned", "1.00", "issued", "3.00", "reserved", "0.00");
        assertReservationState(c16Reservation, "status", "returned", "returned", "1.00");
        assertThat(movementCount("return")).isEqualTo(1);
        assertThat(auditsWithAction("spare_part.returned")).hasSize(1);
        assertInventoryInvariants();
    }

    @Test
    void concurrentIssueAndReleaseAreMutuallyExclusiveC15() throws Exception {
        long orderId = seedOrder(941L, "accepted", technicianId, operatorId, "overheat");
        long reservationId = reserve(orderId, oilPartId, "2.00", "c15-setup-reserve");
        assertStatus(issue(reservationId, "1.00", "c15-setup-issue"), 200);
        List<HttpResponse<String>> responses = runConcurrently(2, index -> index == 0
                ? () -> postJson(reservationPath(reservationId, "issue"), mutationBody("1.00"),
                        storekeeperToken, "c15-issue-key-0001", Map.of())
                : () -> postJson(reservationPath(reservationId, "release"), null,
                        supervisorToken, "c15-release-key-0001", Map.of()));
        HttpResponse<String> issueResponse = responses.getFirst();
        HttpResponse<String> releaseResponse = responses.get(1);
        assertThat(List.of(issueResponse.statusCode(), releaseResponse.statusCode())).containsExactlyInAnyOrder(200, 409);
        assertThat(part(oilPartId).reservedQuantity()).isEqualByComparingTo("0.00");
        ReservationRecord reservation = reservation(reservationId);
        assertThat(reservation.quantity().subtract(reservation.issuedQuantity())
                .subtract(reservation.releasedQuantity())).isEqualByComparingTo("0.00");
        if (issueResponse.statusCode() == 200) {
            assertThat(json(releaseResponse).get("code")).isEqualTo("INVALID_TRANSITION");
            assertThat(reservation.status()).isEqualTo("issued");
            assertThat(reservation.issuedQuantity()).isEqualByComparingTo("2.00");
            assertThat(reservation.releasedQuantity()).isEqualByComparingTo("0.00");
            SparePartRecord part = part(oilPartId);
            assertThat(part.onHandQuantity()).isEqualByComparingTo("1.00");
            assertThat(part.issuedQuantity()).isEqualByComparingTo("2.00");
            assertThat(auditsWithAction("spare_part.issued")).hasSize(2);
            assertThat(auditsWithAction("spare_part.released")).isEmpty();
        } else {
            assertThat(json(issueResponse).get("code")).isEqualTo("RESERVATION_EXCEEDED");
            assertThat(reservation.status()).isEqualTo("released");
            assertThat(reservation.issuedQuantity()).isEqualByComparingTo("1.00");
            assertThat(reservation.releasedQuantity()).isEqualByComparingTo("1.00");
            SparePartRecord part = part(oilPartId);
            assertThat(part.onHandQuantity()).isEqualByComparingTo("2.00");
            assertThat(part.reservedQuantity()).isEqualByComparingTo("0.00");
            assertThat(part.issuedQuantity()).isEqualByComparingTo("1.00");
            assertThat(auditsWithAction("spare_part.issued")).hasSize(1);
            assertThat(auditsWithAction("spare_part.released")).hasSize(1);
        }
        assertInventoryInvariants();
    }

    @Test
    void cumulativeStockAboveOldMaxReceivesIssuesReturnsAndAutoReturnsSuccessfully() throws Exception {
        long partId = addPart("SP-BIG-001", "大数备件", "个", "0.00", "2.00", "1.00");
        long orderId = seedOrder(951L, "accepted", technicianId, operatorId, "overheat");
        assertStatus(postJson(receivePath(partId),
                "{\"quantity\":\"1.00\"}", storekeeperToken, "big-receive-0001", Map.of()), 200);
        long reservationId = reserve(orderId, partId, "1.00", "big-reserve-0001");
        assertStatus(postJson(reservationPath(reservationId, "issue"),
                "{\"quantity\":\"1.00\"}", storekeeperToken, "big-issue-0001", Map.of()), 200);
        HttpResponse<String> receiveBig = postJson(receivePath(partId),
                "{\"quantity\":\"9999999999.99\"}", storekeeperToken, "big-receive-0002", Map.of());
        assertStatus(receiveBig, 200);
        assertThat(part(partId).onHandQuantity()).isEqualByComparingTo("9999999999.99");
        HttpResponse<String> cancelled = postJson(workOrderPath(orderId, "cancel"),
                "{\"reason\":\"取消自动退库\"}", supervisorToken, "big-cancel-0001", Map.of());
        assertStatus(cancelled, 200);
        SparePartRecord afterCancel = part(partId);
        assertThat(afterCancel.onHandQuantity()).isEqualByComparingTo("9999999999.99");
        assertThat(afterCancel.reservedQuantity()).isEqualByComparingTo("0.00");
        assertThat(afterCancel.availableQuantity()).isEqualByComparingTo("9999999999.99");
        assertThat(afterCancel.issuedQuantity()).isEqualByComparingTo("1.00");
        assertThat(afterCancel.returnedQuantity()).isEqualByComparingTo("0.00");
        assertThat(reservation(reservationId).status()).isEqualTo("issued");
        assertStatus(postJson(reservationPath(reservationId, "return"),
                "{\"quantity\":\"1.00\"}", storekeeperToken, "big-return-0001", Map.of()), 200);
        assertThat(part(partId).onHandQuantity()).isEqualByComparingTo("10000000000.99");
        assertThat(part(partId).returnedQuantity()).isEqualByComparingTo("1.00");
        assertThat(reservation(reservationId).status()).isEqualTo("returned");
        HttpResponse<String> secondBig = postJson(receivePath(partId),
                "{\"quantity\":\"9999999999.99\"}", storekeeperToken, "big-receive-0003", Map.of());
        assertStatus(secondBig, 200);
        assertThat(part(partId).onHandQuantity()).isEqualByComparingTo("20000000000.98");
        assertInventoryInvariants();
    }

    @Test
    void receiveAtCumulativeUpperBoundarySucceedsAndOverflowReturnsStockLimitExceeded() throws Exception {
        BigDecimal max = amount("999999999999999999.99");
        BigDecimal nearMax = max.subtract(amount("0.01"));
        long partId = inventoryRepository.addSparePart("SP-LIMIT-001", "上限备件", "个",
                nearMax, amount("0.00"), "CNY", amount("1.00"), T0, T0);
        inventoryRepository.insertStockMovement(partId, null, null, "receive",
                nearMax, storekeeperId, "期初库存", T0.minusSeconds(3600));
        assertStatus(postJson(receivePath(partId), "{\"quantity\":\"0.01\"}",
                storekeeperToken, "limit-receive-0001", Map.of()), 200);
        assertThat(part(partId).onHandQuantity()).isEqualByComparingTo(max);
        long movementsAfterSuccess = inventoryRepository.countMovementsByPartId(partId);
        int auditsAfterSuccess = auditsWithAction("spare_part.received").size();
        HttpResponse<String> overflow = postJson(receivePath(partId),
                "{\"quantity\":\"0.01\"}", storekeeperToken, "limit-receive-0002", Map.of());
        assertError(overflow, 409, "STOCK_LIMIT_EXCEEDED");
        assertThat(json(overflow).get("message")).isEqualTo("库存累计数量超出上限");
        assertThat(part(partId).onHandQuantity()).isEqualByComparingTo(max);
        assertThat(inventoryRepository.countMovementsByPartId(partId)).isEqualTo(movementsAfterSuccess);
        assertThat(auditsWithAction("spare_part.received")).hasSize(auditsAfterSuccess);
        assertThat(idempotencyStore.allRecords().stream()
                .noneMatch(record -> "limit-receive-0002".equals(record.idempotencyKey()))).isTrue();
        assertInventoryInvariants();
    }

    @Test
    void reservationAuditsKeepStockFieldsAndPrefixedReservationFieldsSeparate() throws Exception {
        long partId = inventoryRepository.addSparePart("SP-AUD-001", "审计分离件", "个",
                amount("3.00"), amount("0.00"), "CNY", amount("1.00"), T0, T0);
        inventoryRepository.insertStockMovement(partId, null, null, "receive",
                amount("3.00"), storekeeperId, "期初库存", T0.minusSeconds(3600));
        long orderId = seedOrder(961L, "accepted", technicianId, operatorId, "overheat");
        long firstReservation = reserve(orderId, partId, "1.00", "audit-r1-reserve");
        assertStatus(postJson(reservationPath(firstReservation, "issue"),
                "{\"quantity\":\"1.00\"}", storekeeperToken, "audit-r1-issue", Map.of()), 200);
        long secondReservation = reserve(orderId, partId, "1.00", "audit-r2-reserve");
        assertStatus(postJson(reservationPath(secondReservation, "issue"),
                "{\"quantity\":\"1.00\"}", storekeeperToken, "audit-r2-issue", Map.of()), 200);
        List<AuditEntry> issueAudits = auditsWithAction("spare_part.issued");
        assertThat(issueAudits).hasSize(2);
        AuditEntry secondIssue = issueAudits.get(1);
        DomainAssertions.assertFields(secondIssue.before(), "issued_quantity", amount("1.00"), "reservation_issued_quantity", amount("0.00"),
                "reservation_returned_quantity", amount("0.00"),
                "reservation_released_quantity", amount("0.00"),
                "reservation_status", "active", "on_hand_quantity", amount("2.00"));
        DomainAssertions.assertFields(secondIssue.after(), "issued_quantity", amount("2.00"), "reservation_issued_quantity", amount("1.00"),
                "reservation_returned_quantity", amount("0.00"),
                "reservation_released_quantity", amount("0.00"),
                "reservation_status", "issued", "on_hand_quantity", amount("1.00"));
        assertThat(secondIssue.after()).doesNotContainKeys("released_quantity", "reservation_issued");
        assertStatus(postJson(reservationPath(secondReservation, "return"),
                "{\"quantity\":\"0.50\"}", storekeeperToken, "audit-r2-return", Map.of()), 200);
        AuditEntry returnAudit = auditsWithAction("spare_part.returned").getLast();
        DomainAssertions.assertFields(returnAudit.before(), "issued_quantity", amount("2.00"),
                "returned_quantity", amount("0.00"), "reservation_issued_quantity", amount("1.00"),
                "reservation_returned_quantity", amount("0.00"),
                "reservation_released_quantity", amount("0.00"));
        DomainAssertions.assertFields(returnAudit.after(), "issued_quantity", amount("2.00"),
                "returned_quantity", amount("0.50"), "reservation_issued_quantity", amount("1.00"),
                "reservation_returned_quantity", amount("0.50"),
                "reservation_released_quantity", amount("0.00"));
        long cancelOrder = seedOrder(962L, "accepted", technicianId, operatorId, "noise");
        long cancelReservation = reserve(cancelOrder, partId, "1.00", "audit-cancel-reserve");
        assertStatus(postJson(reservationPath(cancelReservation, "issue"),
                "{\"quantity\":\"0.50\"}", storekeeperToken, "audit-cancel-issue", Map.of()), 200);
        assertStatus(postJson(workOrderPath(cancelOrder, "cancel"),
                "{\"reason\":\"审计取消\"}", supervisorToken, "audit-cancel-0001", Map.of()), 200);
        AuditEntry releasedAudit = auditsWithAction("spare_part.released").getLast();
        DomainAssertions.assertFields(releasedAudit.after(), "on_hand_quantity", amount("1.00"),
                "reserved_quantity", amount("0.00"), "issued_quantity", amount("2.50"),
                "returned_quantity", amount("0.50"), "reservation_issued_quantity", amount("0.50"),
                "reservation_returned_quantity", amount("0.00"),
                "reservation_released_quantity", amount("0.50"), "reservation_status", "released");
        assertThat(auditsWithAction("spare_part.returned")).hasSize(1);
        assertThat(reservation(cancelReservation).status()).isEqualTo("released");
        assertThat(part(partId).onHandQuantity()).isEqualByComparingTo("1.00");
        assertStatus(postJson(reservationPath(cancelReservation, "return"),
                "{\"quantity\":\"0.50\"}", storekeeperToken, "audit-cancel-return", Map.of()), 200);
        AuditEntry manualReturnAudit = auditsWithAction("spare_part.returned").getLast();
        DomainAssertions.assertFields(manualReturnAudit.after(), "on_hand_quantity", amount("1.50"),
                "reserved_quantity", amount("0.00"), "issued_quantity", amount("2.50"),
                "returned_quantity", amount("1.00"), "reservation_issued_quantity", amount("0.50"),
                "reservation_returned_quantity", amount("0.50"),
                "reservation_released_quantity", amount("0.50"), "reservation_status", "returned");
        assertInventoryInvariants();
    }

    @Test
    void releaseRejectsNonEmptyBodiesForNewAndCompletedKeysBeforeClaim() throws Exception {
        long orderId = seedOrder(971L, "accepted", technicianId, operatorId, "overheat");
        long reservationId = reserve(orderId, oilPartId, "1.00", "release-body-setup");
        String path = reservationPath(reservationId, "release");
        List<String> invalidBodies = List.of("{", "{\"a\":1,\"a\":2}", "{\"foo\":\"bar\"}", "   ");
        int claimsBefore = idempotencyStore.claimCalls();
        for (int index = 0; index < invalidBodies.size(); index++) {
            HttpResponse<String> response = postJson(path, invalidBodies.get(index), supervisorToken,
                    "release-body-new-" + (index + 1), Map.of());
            assertThat(response.statusCode()).as(invalidBodies.get(index)).isEqualTo(400);
            assertThat(json(response).get("code")).as(invalidBodies.get(index)).isEqualTo("VALIDATION_ERROR");
        }
        assertThat(idempotencyStore.claimCalls()).isEqualTo(claimsBefore);
        assertThat(idempotencyStore.allRecords().stream()
                .noneMatch(record -> record.idempotencyKey().startsWith("release-body-new-"))).isTrue();
        assertThat(reservation(reservationId).status()).isEqualTo("active");
        assertThat(auditsWithAction("spare_part.released")).isEmpty();
        assertStatus(postJson(path, null, supervisorToken, "release-body-success", Map.of()), 200);
        IdempotencyRecord completed = recordByKey("release-body-success");
        int claimsAfterSuccess = idempotencyStore.claimCalls();
        int auditsAfterSuccess = auditsWithAction("spare_part.released").size();
        for (String invalidBody : invalidBodies) {
            HttpResponse<String> response = postJson(path, invalidBody, supervisorToken, "release-body-success", Map.of());
            assertThat(response.statusCode()).as(invalidBody).isEqualTo(400);
            assertThat(json(response).get("code")).as(invalidBody).isEqualTo("VALIDATION_ERROR");
        }
        assertThat(idempotencyStore.claimCalls()).isEqualTo(claimsAfterSuccess);
        assertThat(recordByKey("release-body-success")).isEqualTo(completed);
        assertThat(reservation(reservationId).status()).isEqualTo("released");
        assertThat(part(oilPartId).reservedQuantity()).isEqualByComparingTo("0.00");
        assertThat(auditsWithAction("spare_part.released")).hasSize(auditsAfterSuccess);
        assertInventoryInvariants();
    }

    @Test
    void fixedSeedRandomOperationsPreserveInventoryInvariants() throws Exception {
        List<Long> acceptedOrders = new ArrayList<>();
        for (int index = 0; index < 16; index++) {
            acceptedOrders.add(seedOrder(1101L + index, "accepted", technicianId, operatorId, "fault-" + index));
        }
        long reservedCloseOrder = seedOrder(1202L, "accepted", technicianId, operatorId, "fault-close-reserved");
        long seededReservation = reserve(reservedCloseOrder, oilPartId, "1.00", "random-setup-reserve");
        seedOrder(reservedCloseOrder, "pending_close", technicianId, operatorId, "fault-close-reserved");
        long emptyCloseOrder = seedOrder(1201L, "pending_close", technicianId, operatorId, "fault-close-empty");
        List<Long> pendingCloseOrders = List.of(emptyCloseOrder, reservedCloseOrder);
        List<Long> partIds = List.of(oilPartId, filterPartId);

        List<String> operations = new ArrayList<>();
        addOperations(operations, "receive", 30);
        addOperations(operations, "reserve", 50);
        addOperations(operations, "issue", 40);
        addOperations(operations, "return", 35);
        addOperations(operations, "release", 25);
        addOperations(operations, "cancel", 12);
        addOperations(operations, "close", 10);
        Collections.shuffle(operations, new Random(20261217L));
        Map<String, Integer> successes = new HashMap<>();
        operations.forEach(name -> successes.put(name, 0));

        for (int step = 0; step < operations.size(); step++) {
            String operation = operations.get(step);
            String keyPrefix = "random-" + operation + "-" + step;
            HttpResponse<String> response = runRandomOperation(operation, step, keyPrefix, partIds,
                    acceptedOrders, pendingCloseOrders);
            if (response != null) {
                assertThat(response.statusCode()).as("step %d %s body=%s",
                        step, operation, response.body()).isIn(200, 201, 400, 404, 409);
                if (response.statusCode() == 200 || response.statusCode() == 201) {
                    successes.merge(operation, 1, Integer::sum);
                }
            }
            assertRandomInventoryState();
        }

        assertThat(successes.get("receive")).as("receive successes %s", successes).isPositive();
        assertThat(successes.get("reserve")).as("reserve successes %s", successes).isPositive();
        assertThat(successes.get("issue")).as("issue successes %s", successes).isPositive();
        assertThat(successes.get("return")).as("return successes %s", successes).isPositive();
        assertThat(successes.get("release")).as("release successes %s", successes).isPositive();
        assertThat(successes.get("cancel")).as("cancel successes %s", successes).isPositive();
        assertThat(successes.get("close")).as("close successes %s", successes).isPositive();
        assertThat(reservation(seededReservation).status()).isIn("active", "partially_issued", "issued", "released", "returned");
    }

    private HttpResponse<String> runRandomOperation(String operation, int step, String keyPrefix,
            List<Long> partIds, List<Long> acceptedOrders, List<Long> pendingCloseOrders)
            throws Exception {
        List<ReservationRecord> reservations = inventoryRepository.allReservations();
        switch (operation) {
            case "receive" -> {
                long partId = partIds.get(randomPart(partIds, step));
                int quantity = (step % 3) + 1;
                return postJson(receivePath(partId), "{\"quantity\":\"" + quantity + ".00\",\"note\":\"随机补货\"}",
                        storekeeperToken, keyPrefix, Map.of());
            }
            case "reserve" -> {
                long orderId = acceptedOrders.get(step % acceptedOrders.size());
                long partId = partIds.get((step / 2) % partIds.size());
                int quantity = (step % 2) + 1;
                return postJson(reservationsPath(orderId),
                        reservationBody(partId, quantity + ".00"), technicianToken, keyPrefix, Map.of());
            }
            case "issue" -> {
                List<ReservationRecord> issuable = reservations.stream()
                        .filter(r -> isOpen(r) && remainingOf(r).signum() > 0).toList();
                if (issuable.isEmpty()) {
                    return null;
                }
                ReservationRecord reservation = issuable.get(step % issuable.size());
                return postJson(reservationPath(reservation.id(), "issue"),
                        mutationBody(wholeQuantity(step, remainingOf(reservation)) + ".00"),
                        storekeeperToken, keyPrefix, Map.of());
            }
            case "return" -> {
                List<ReservationRecord> returnable = reservations.stream()
                        .filter(r -> r.issuedQuantity().subtract(r.returnedQuantity()).signum() > 0)
                        .toList();
                if (returnable.isEmpty()) {
                    return null;
                }
                ReservationRecord reservation = returnable.get(step % returnable.size());
                return postJson(reservationPath(reservation.id(), "return"),
                        mutationBody(wholeQuantity(step, reservation.issuedQuantity()
                                .subtract(reservation.returnedQuantity())) + ".00"),
                        storekeeperToken, keyPrefix, Map.of());
            }
            case "release" -> {
                List<ReservationRecord> releasable = reservations.stream()
                        .filter(r -> isOpen(r) && remainingOf(r).signum() > 0).toList();
                if (releasable.isEmpty()) {
                    return null;
                }
                return postJson(reservationPath(releasable.get(step % releasable.size()).id(), "release"),
                        null, supervisorToken, keyPrefix, Map.of());
            }
            case "cancel" -> {
                long orderId = acceptedOrders.get(step % acceptedOrders.size());
                return postJson(workOrderPath(orderId, "cancel"), "{\"reason\":\"随机取消\"}", supervisorToken, keyPrefix, Map.of());
            }
            case "close" -> {
                long orderId = pendingCloseOrders.get(step % pendingCloseOrders.size());
                return postJson(workOrderPath(orderId, "close"), null, supervisorToken, keyPrefix, Map.of());
            }
            default -> throw new IllegalStateException("unexpected operation " + operation);
        }
    }

    private static boolean isOpen(ReservationRecord reservation) {
        return "active".equals(reservation.status()) || "partially_issued".equals(reservation.status());
    }

    private static void assertNonNegative(BigDecimal... values) {
        for (BigDecimal value : values) {
            assertThat(value).isGreaterThanOrEqualTo(BigDecimal.ZERO);
        }
    }

    private static BigDecimal remainingOf(ReservationRecord reservation) {
        return reservation.quantity().subtract(reservation.issuedQuantity()).subtract(reservation.releasedQuantity());
    }

    private static int wholeQuantity(int step, BigDecimal available) {
        int maxWhole = Math.min(2, available.intValueExact());
        return (step % Math.max(1, maxWhole)) + 1;
    }

    private static int randomPart(List<Long> partIds, int step) {
        return (step / 3) % partIds.size();
    }

    private static void addOperations(List<String> operations, String name, int count) {
        for (int index = 0; index < count; index++) {
            operations.add(name);
        }
    }

    private void assertRandomInventoryState() {
        assertInventoryInvariants();
        List<ReservationRecord> reservations = inventoryRepository.allReservations();
        List<StockMovementRecord> movements = inventoryRepository.allMovements();
        for (SparePartRecord part : inventoryRepository.findSpareParts(1, 100)) {
            assertNonNegative(part.onHandQuantity(), part.reservedQuantity());
            assertThat(part.availableQuantity()).isEqualByComparingTo(part.onHandQuantity().subtract(part.reservedQuantity()));
            assertThat(part.onHandQuantity().subtract(part.reservedQuantity())).isGreaterThanOrEqualTo(BigDecimal.ZERO);
        }
        for (ReservationRecord reservation : reservations) {
            List<StockMovementRecord> reservationMovements = movements.stream()
                    .filter(movement -> movement.reservationId() != null && movement.reservationId() == reservation.id())
                    .toList();
            BigDecimal sumIssue = sumMovementTypes(reservationMovements, "issue");
            BigDecimal sumReturn = sumMovementTypes(reservationMovements, "return");
            assertThat(reservation.issuedQuantity()).as("reservation %d issued vs issue movements",
                    reservation.id()).isEqualByComparingTo(sumIssue);
            assertThat(reservation.returnedQuantity()).as("reservation %d returned vs return movements",
                    reservation.id()).isEqualByComparingTo(sumReturn);
            assertNonNegative(reservation.issuedQuantity(), reservation.releasedQuantity(), reservation.returnedQuantity());
            assertThat(reservation.returnedQuantity()).isLessThanOrEqualTo(reservation.issuedQuantity());
            assertThat(reservation.issuedQuantity().add(reservation.releasedQuantity()))
                    .isLessThanOrEqualTo(reservation.quantity());
            BigDecimal remaining = remainingOf(reservation);
            switch (reservation.status()) {
                case "active" -> {
                    assertThat(reservation.issuedQuantity()).isEqualByComparingTo(BigDecimal.ZERO);
                    assertThat(reservation.releasedQuantity()).isEqualByComparingTo(BigDecimal.ZERO);
                    assertThat(reservation.returnedQuantity()).isEqualByComparingTo(BigDecimal.ZERO);
                    assertThat(remaining).isEqualByComparingTo(reservation.quantity());
                }
                case "partially_issued" -> {
                    assertThat(reservation.issuedQuantity()).isGreaterThan(BigDecimal.ZERO);
                    assertThat(remaining).isGreaterThan(BigDecimal.ZERO);
                }
                case "issued" -> {
                    assertThat(remaining).isEqualByComparingTo(BigDecimal.ZERO);
                    assertThat(reservation.issuedQuantity()).isGreaterThan(BigDecimal.ZERO);
                }
                case "released" -> {
                    assertThat(remaining).isEqualByComparingTo(BigDecimal.ZERO);
                    assertThat(reservation.releasedQuantity()).isGreaterThan(BigDecimal.ZERO);
                }
                case "returned" -> {
                    assertThat(remaining).isEqualByComparingTo(BigDecimal.ZERO);
                    assertThat(reservation.returnedQuantity()).isGreaterThan(BigDecimal.ZERO);
                    assertThat(reservation.returnedQuantity()).isEqualByComparingTo(reservation.issuedQuantity());
                }
                default -> throw new AssertionError("unknown reservation status: " + reservation.status());
            }
            for (StockMovementRecord movement : reservationMovements) {
                assertThat(movement.type()).isIn("issue", "return");
                assertThat(movement.partId()).isEqualTo(reservation.partId());
                assertThat(movement.quantity()).isGreaterThan(BigDecimal.ZERO);
            }
        }
        for (StockMovementRecord movement : movements) {
            assertThat(movement.type()).isIn("receive", "issue", "return");
            assertThat(movement.quantity()).isGreaterThan(BigDecimal.ZERO);
            if (movement.type().equals("receive")) {
                assertThat(movement.reservationId()).isNull();
            } else {
                assertThat(movement.reservationId()).as("issue/return movement must reference reservation").isNotNull();
                assertThat(reservations.stream().anyMatch(reservation ->
                        reservation.id() == movement.reservationId() && reservation.partId() == movement.partId())).isTrue();
            }
        }
    }

    private long reserve(long orderId, long partId, String quantity, String idempotencyKey) throws Exception {
        HttpResponse<String> response = postJson(reservationsPath(orderId),
                reservationBody(partId, quantity), technicianToken, idempotencyKey, Map.of());
        assertStatus(response, 201);
        return longValue(json(response), "id");
    }

    private HttpResponse<String> issue(long reservationId, String quantity, String key) throws Exception {
        return postJson(reservationPath(reservationId, "issue"), mutationBody(quantity), storekeeperToken, key, Map.of());
    }

    private HttpResponse<String> returnStock(long reservationId, String quantity, String key) throws Exception {
        return postJson(reservationPath(reservationId, "return"), mutationBody(quantity), storekeeperToken, key, Map.of());
    }

    private HttpResponse<String> release(long reservationId, String key) throws Exception {
        return postJson(reservationPath(reservationId, "release"), null, supervisorToken, key, Map.of());
    }

    private static String reservationPath(long reservationId, String action) {
        return "/api/reservations/" + reservationId + "/" + action;
    }

    private static String mutationBody(String quantity) {
        return "{\"quantity\":\"" + quantity + "\"}";
    }

    private long seedOrder(long id, String status, Long assignedTo, Long reporterId, String faultTypeCode) {
        return seedOrder(id, status, assignedTo, reporterId, EQUIPMENT_WORKSHOP_1, "workshop_1", faultTypeCode);
    }

    private long seedOrder(long id, String status, Long assignedTo, Long reporterId,
                           long equipmentId, String workshop, String faultTypeCode) {
        workOrderRepository.seedExistingOrder(new WorkOrderRecord(
                id, "WO-20261217-" + String.format("%04d", id), equipmentId, "air_compressor",
                "A", "manual_report", faultTypeCode, null, "urgent", status,
                "CP 工单", "种子工单", false, reporterId, T0));
        Long assignedBy = assignedTo == null ? null : supervisorId;
        workOrderRepository.seedActionState(id, assignedTo, assignedBy, assignedTo == null ? null : T0,
                "accepted".equals(status) || "in_progress".equals(status)
                        || "paused".equals(status) || "returned".equals(status) ? T0 : null,
                T0);
        inventoryRepository.addWorkOrderScope(id, assignedTo, reporterId, equipmentId, workshop);
        boolean hasHistory = workOrderRepository.statusHistory().stream().anyMatch(entry -> entry.workOrderId() == id);
        if (!hasHistory) {
            workOrderRepository.insertInitialStatusHistory(id, status, reporterId, T0);
        }
        return id;
    }

    private void addEquipment(long id, String assetCode, String workshop, String criticality) {
        catalogRepository.addEquipment(new EquipmentRecord(id, assetCode, "空压机 " + assetCode, "air_compressor", workshop, "站房",
                criticality, "running", LocalDate.of(2024, 1, 15), T0, T0));
    }

    private long addPart(String code, String name, String specification, String unit,
                         String onHand, String safetyStock, String unitPrice) {
        return inventoryRepository.addSparePart(code, name, specification, unit, "备件库",
                amount(onHand), amount("0.00"), amount("0.00"), amount("0.00"),
                amount(safetyStock), "CNY", amount(unitPrice), T0, T0);
    }

    private long addPart(String code, String name, String unit, String onHand, String safetyStock, String unitPrice) {
        return inventoryRepository.addSparePart(code, name, unit, amount(onHand),
                amount(safetyStock), "CNY", amount(unitPrice), T0, T0);
    }

    private void receiveStock(long partId, String quantity, String note, Instant at) {
        inventoryRepository.insertStockMovement(partId, null, null, "receive", amount(quantity), storekeeperId, note, at);
    }

    private String reservationBody(long partId, String quantity) {
        return "{\"part_id\":" + partId + ",\"quantity\":\"" + quantity + "\"}";
    }

    private static BigDecimal amount(String value) {
        return new BigDecimal(value);
    }

    private SparePartRecord part(long id) {
        return inventoryRepository.findSparePartById(id).orElseThrow();
    }

    private ReservationRecord reservation(long id) {
        return inventoryRepository.findReservationById(id).orElseThrow();
    }

    private long movementCount(String type) {
        return inventoryRepository.allMovements().stream().filter(movement -> type.equals(movement.type())).count();
    }

    private void assertInventoryInvariants() {
        List<ReservationRecord> reservations = inventoryRepository.allReservations();
        List<StockMovementRecord> movements = inventoryRepository.allMovements();
        for (SparePartRecord part : inventoryRepository.findSpareParts(1, 100)) {
            List<StockMovementRecord> partMovements = movements.stream().filter(movement -> movement.partId() == part.id())
                    .toList();
            BigDecimal sumReceive = sumMovementTypes(partMovements, "receive");
            BigDecimal sumIssue = sumMovementTypes(partMovements, "issue");
            BigDecimal sumReturn = sumMovementTypes(partMovements, "return");
            BigDecimal reservedRemaining = reservations.stream().filter(reservation -> reservation.partId() == part.id()
                            && isOpen(reservation))
                    .map(SparePartsHttpIntegrationTest::remainingOf)
                    .reduce(amount("0.00"), BigDecimal::add);
            assertThat(part.onHandQuantity()).isEqualByComparingTo(sumReceive.subtract(sumIssue).add(sumReturn));
            assertThat(part.issuedQuantity()).isEqualByComparingTo(sumIssue);
            assertThat(part.returnedQuantity()).isEqualByComparingTo(sumReturn);
            assertThat(part.reservedQuantity()).isEqualByComparingTo(reservedRemaining);
            assertThat(part.availableQuantity()).isEqualByComparingTo(part.onHandQuantity().subtract(part.reservedQuantity()));
            assertNonNegative(part.onHandQuantity(), part.reservedQuantity(), part.issuedQuantity(), part.returnedQuantity());
            assertThat(part.onHandQuantity().subtract(part.reservedQuantity())).isGreaterThanOrEqualTo(amount("0.00"));
            assertThat(part.returnedQuantity()).isLessThanOrEqualTo(part.issuedQuantity());
        }
        for (ReservationRecord reservation : reservations) {
            assertThat(reservation.quantity()).isGreaterThan(amount("0.00"));
            assertNonNegative(reservation.issuedQuantity(), reservation.releasedQuantity(), reservation.returnedQuantity());
            assertThat(reservation.returnedQuantity()).isLessThanOrEqualTo(reservation.issuedQuantity());
            assertThat(reservation.issuedQuantity().add(reservation.releasedQuantity()))
                    .isLessThanOrEqualTo(reservation.quantity());
            BigDecimal remaining = remainingOf(reservation);
            if ("released".equals(reservation.status())) {
                assertThat(remaining).isEqualByComparingTo("0.00");
            }
            if (List.of("issued", "released", "returned").contains(reservation.status())) {
                assertThat(remaining).as("terminal reservation %d remaining", reservation.id()).isEqualByComparingTo("0.00");
            }
            if ("returned".equals(reservation.status())) {
                assertThat(reservation.returnedQuantity()).as("returned reservation %d returned==issued", reservation.id())
                        .isEqualByComparingTo(reservation.issuedQuantity());
            }
        }
    }

    private static BigDecimal sumMovementTypes(List<StockMovementRecord> movements, String type) {
        return movements.stream().filter(movement -> type.equals(movement.type())).map(StockMovementRecord::quantity)
                .reduce(new BigDecimal("0.00"), BigDecimal::add);
    }

    private AuditEntry singleAudit(String action, long actorId, String actorRole,
                                   String objectType, long objectId, String traceId) {
        List<AuditEntry> audits = auditsWithAction(action);
        assertThat(audits).hasSize(1);
        AuditEntry audit = audits.getFirst();
        assertThat(audit.actorId()).isEqualTo(actorId);
        assertThat(audit.actorRole()).isEqualTo(actorRole);
        assertThat(audit.objectType()).isEqualTo(objectType);
        assertThat(audit.objectId()).isEqualTo(objectId);
        assertThat(audit.traceId()).isEqualTo(traceId);
        assertThat(audit.createdAt()).isEqualTo(T0);
        return audit;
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

    private static void assertPage(Map<String, Object> body, int page, int size, int total) {
        assertThat(intValue(body, "page")).isEqualTo(page);
        assertThat(intValue(body, "size")).isEqualTo(size);
        assertThat(intValue(body, "total")).isEqualTo(total);
    }

    private static List<HttpResponse<String>> statusResponses(List<HttpResponse<String>> responses, int status) {
        return responses.stream().filter(response -> response.statusCode() == status).toList();
    }

    private static void assertStockAuditBefore(AuditEntry audit, Object... keyValues) {
        assertThat(audit.before().keySet()).containsExactlyInAnyOrder(
                "on_hand_quantity", "reserved_quantity", "available_quantity",
                "issued_quantity", "returned_quantity");
        DomainAssertions.assertFields(audit.before(), keyValues);
    }

    private static void assertReservationAuditBefore(AuditEntry audit, Object... keyValues) {
        assertThat(audit.before().keySet()).containsExactlyInAnyOrder(
                "on_hand_quantity", "reserved_quantity", "available_quantity",
                "issued_quantity", "returned_quantity", "reservation_status",
                "reservation_issued_quantity", "reservation_returned_quantity",
                "reservation_released_quantity");
        DomainAssertions.assertFields(audit.before(), keyValues);
    }

    private static void assertReceiveAuditAfter(AuditEntry audit, Object... keyValues) {
        assertThat(audit.after().keySet()).containsExactlyInAnyOrder("part_id", "quantity", "note", "movement_id",
                "on_hand_quantity", "reserved_quantity", "available_quantity",
                "issued_quantity", "returned_quantity");
        DomainAssertions.assertFields(audit.after(), keyValues);
    }

    private static void assertReserveAuditAfter(AuditEntry audit, Object... keyValues) {
        assertThat(audit.after().keySet()).containsExactlyInAnyOrder(
                "part_id", "reservation_id", "quantity", "reservation_status",
                "on_hand_quantity", "reserved_quantity", "available_quantity",
                "issued_quantity", "returned_quantity");
        DomainAssertions.assertFields(audit.after(), keyValues);
    }

    private static void assertMovementAuditAfter(AuditEntry audit, Object... keyValues) {
        assertThat(audit.after().keySet()).containsExactlyInAnyOrder(
                "on_hand_quantity", "reserved_quantity", "available_quantity",
                "issued_quantity", "returned_quantity", "reservation_status",
                "reservation_issued_quantity", "reservation_returned_quantity",
                "reservation_released_quantity",
                "part_id", "reservation_id", "quantity", "movement_id");
        DomainAssertions.assertFields(audit.after(), keyValues);
    }

    private static void assertReleaseAuditAfter(AuditEntry audit, Object... keyValues) {
        assertThat(audit.after().keySet()).containsExactlyInAnyOrder(
                "on_hand_quantity", "reserved_quantity", "available_quantity",
                "issued_quantity", "returned_quantity", "reservation_status",
                "reservation_issued_quantity", "reservation_returned_quantity",
                "reservation_released_quantity",
                "part_id", "reservation_id", "quantity");
        DomainAssertions.assertFields(audit.after(), keyValues);
    }

    private void assertPartQty(long partId, String... fieldValues) {
        SparePartRecord part = part(partId);
        for (int index = 0; index < fieldValues.length; index += 2) {
            String field = fieldValues[index];
            BigDecimal actual = switch (field) {
                case "on_hand" -> part.onHandQuantity();
                case "reserved" -> part.reservedQuantity();
                case "available" -> part.availableQuantity();
                case "issued" -> part.issuedQuantity();
                case "returned" -> part.returnedQuantity();
                default -> throw new IllegalArgumentException("unknown part field " + field);
            };
            assertThat(actual).as("part %d %s", partId, field).isEqualByComparingTo(fieldValues[index + 1]);
        }
    }

    private void assertReservationState(long reservationId, String... fieldValues) {
        ReservationRecord reservation = reservation(reservationId);
        for (int index = 0; index < fieldValues.length; index += 2) {
            String field = fieldValues[index];
            String expected = fieldValues[index + 1];
            switch (field) {
                case "status" -> assertThat(reservation.status()).as("reservation %d status", reservationId).isEqualTo(expected);
                case "quantity" -> assertThat(reservation.quantity()).isEqualByComparingTo(expected);
                case "issued" -> assertThat(reservation.issuedQuantity()).isEqualByComparingTo(expected);
                case "released" -> assertThat(reservation.releasedQuantity()).isEqualByComparingTo(expected);
                case "returned" -> assertThat(reservation.returnedQuantity()).isEqualByComparingTo(expected);
                default -> throw new IllegalArgumentException("unknown reservation field " + field);
            }
        }
    }

    private void setPartQuantities(long partId, String onHand, String reserved, String issued, String returned, Instant at) {
        inventoryRepository.setSparePartQuantities(partId,
                amount(onHand), amount(reserved), amount(issued), amount(returned), at);
    }

    private static String reservationsPath(long orderId) {
        return "/api/work-orders/" + orderId + "/reservations";
    }

    private static String receivePath(long partId) {
        return "/api/spare-parts/" + partId + "/receive";
    }

    private static String workOrderPath(long orderId, String action) {
        return "/api/work-orders/" + orderId + "/" + action;
    }

    private static String sparePartPath(long partId, String action) {
        return "/api/spare-parts/" + partId + "/" + action;
    }

    private IdempotencyRecord recordByEndpoint(String endpoint) {
        return idempotencyStore.allRecords().stream().filter(record -> record.endpoint().equals(endpoint))
                .findFirst().orElseThrow();
    }

    private IdempotencyRecord recordByKey(String key) {
        return idempotencyStore.allRecords().stream().filter(record -> record.idempotencyKey().equals(key))
                .findFirst().orElseThrow();
    }

    private IdempotencyRecord record(String endpoint, String key) {
        return idempotencyStore.allRecords().stream().filter(record -> record.endpoint().equals(endpoint)
                        && record.idempotencyKey().equals(key))
                .findFirst().orElseThrow();
    }
}
