package com.equipops.inventory.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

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

import com.equipops.catalog.CatalogRepository.EquipmentRecord;
import com.equipops.inventory.InventoryRepository.ReservationRecord;
import com.equipops.inventory.InventoryRepository.SparePartRecord;
import com.equipops.inventory.InventoryRepository.StockMovementRecord;
import com.equipops.shared.audit.AuditEntry;
import com.equipops.shared.canonical.HashService;
import com.equipops.shared.idempotency.IdempotencyConstants;
import com.equipops.shared.idempotency.IdempotencyRecord;
import com.equipops.shared.security.JwtTokenService;
import com.equipops.shared.security.Role;
import com.equipops.testsupport.InMemoryCatalogRepository;
import com.equipops.testsupport.InMemoryDowntimeRepository;
import com.equipops.testsupport.InMemoryIdempotencyStore;
import com.equipops.testsupport.InMemoryIntakeRepository;
import com.equipops.testsupport.InMemoryInventoryRepository;
import com.equipops.testsupport.InMemoryPermitRepository;
import com.equipops.testsupport.InMemoryRepairRepository;
import com.equipops.testsupport.InMemoryUserRepository;
import com.equipops.testsupport.InMemoryWorkOrderRepository;
import com.equipops.testsupport.MutableClock;
import com.equipops.testsupport.OpenApiSchemaValidator;
import com.equipops.testsupport.RecordingAuditRecorder;
import com.equipops.testsupport.TestTransactionRunner;
import com.equipops.workorder.WorkOrderRepository.WorkOrderRecord;

import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                        + "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration,"
                        + "com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration",
                "JWT_SECRET=test-spare-parts-jwt-secret-at-least-32-bytes"
        })
@Import(SparePartsHttpIntegrationTest.TestConfig.class)
class SparePartsHttpIntegrationTest {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");
    private static final Instant T0_PLUS_5M = T0.plusSeconds(300);
    private static final long EQUIPMENT_WORKSHOP_1 = 100L;
    private static final long EQUIPMENT_WORKSHOP_2 = 200L;

    @LocalServerPort
    private int port;

    private final HttpClient httpClient = HttpClient.newHttpClient();
    private final AtomicInteger keySequence = new AtomicInteger();

    @Autowired
    private MutableClock clock;

    @Autowired
    private InMemoryCatalogRepository catalogRepository;

    @Autowired
    private InMemoryUserRepository userRepository;

    @Autowired
    private InMemoryWorkOrderRepository workOrderRepository;

    @Autowired
    private InMemoryIntakeRepository intakeRepository;

    @Autowired
    private InMemoryDowntimeRepository downtimeRepository;

    @Autowired
    private InMemoryPermitRepository permitRepository;

    @Autowired
    private InMemoryRepairRepository repairRepository;

    @Autowired
    private InMemoryInventoryRepository inventoryRepository;

    @Autowired
    private RecordingAuditRecorder auditRecorder;

    @Autowired
    private InMemoryIdempotencyStore idempotencyStore;

    @Autowired
    private TestTransactionRunner transactionRunner;

    @Autowired
    private JwtTokenService jwtTokenService;

    @Autowired
    private JsonMapper jsonMapper;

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
    void resetData() {
        clock.setInstant(T0);
        keySequence.set(0);
        catalogRepository.clear();
        userRepository.clear();
        workOrderRepository.clear();
        intakeRepository.clear();
        downtimeRepository.clear();
        permitRepository.clear();
        repairRepository.clear();
        inventoryRepository.clear();
        auditRecorder.clear();
        idempotencyStore.clear();
        transactionRunner.clear();

        operatorId = userRepository.addUser(
                "operator1", "演示操作工", "DemoPass123", Role.OPERATOR, "workshop_1", true);
        otherOperatorId = userRepository.addUser(
                "operator2", "二车间操作工", "DemoPass123", Role.OPERATOR, "workshop_2", true);
        technicianId = userRepository.addUser(
                "technician1", "演示维修工", "DemoPass123", Role.TECHNICIAN, "workshop_1", true);
        otherTechnicianId = userRepository.addUser(
                "technician2", "另一维修工", "DemoPass123", Role.TECHNICIAN, "workshop_1", true);
        supervisorId = userRepository.addUser(
                "supervisor1", "演示维修主管", "DemoPass123", Role.SUPERVISOR, null, true);
        storekeeperId = userRepository.addUser(
                "storekeeper1", "演示备件员", "DemoPass123", Role.STOREKEEPER, null, true);
        operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        otherOperatorToken = token(otherOperatorId, "operator2", Role.OPERATOR, "workshop_2");
        technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        otherTechnicianToken = token(otherTechnicianId, "technician2", Role.TECHNICIAN, "workshop_1");
        supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        storekeeperToken = token(storekeeperId, "storekeeper1", Role.STOREKEEPER, null);

        catalogRepository.addEquipment(equipment(EQUIPMENT_WORKSHOP_1, "CP-01-001", "workshop_1", "A"));
        catalogRepository.addEquipment(equipment(EQUIPMENT_WORKSHOP_2, "CP-02-001", "workshop_2", "B"));

        oilPartId = inventoryRepository.addSparePart(
                "SP-OIL-001", "空压机油", "20L/桶", "桶", "备件库",
                new BigDecimal("3.00"), new BigDecimal("0.00"), new BigDecimal("0.00"),
                new BigDecimal("0.00"), new BigDecimal("2.00"), "CNY", new BigDecimal("320.00"),
                T0, T0);
        filterPartId = inventoryRepository.addSparePart(
                "SP-FILTER-001", "空气滤芯", "标准件", "个", "备件库",
                new BigDecimal("0.00"), new BigDecimal("0.00"), new BigDecimal("0.00"),
                new BigDecimal("0.00"), new BigDecimal("2.00"), "CNY", new BigDecimal("120.00"),
                T0, T0);
        inventoryRepository.insertStockMovement(oilPartId, null, null, "receive",
                new BigDecimal("3.00"), storekeeperId, "期初库存", T0.minusSeconds(3600));
    }

    @Test
    void sparePartReadsAndWorkOrderReservationProjectionsHonorRolesScopeAndPagination() throws Exception {
        HttpResponse<String> unauthorizedList = get("/api/spare-parts", null);
        assertThat(unauthorizedList.statusCode()).isEqualTo(401);

        HttpResponse<String> operatorList = get("/api/spare-parts", operatorToken);
        assertThat(operatorList.statusCode()).isEqualTo(403);
        assertThat(json(operatorList).get("code")).isEqualTo("FORBIDDEN");

        HttpResponse<String> technicianList = get("/api/spare-parts", technicianToken);
        assertThat(technicianList.statusCode()).isEqualTo(200);
        Map<String, Object> technicianListBody = json(technicianList);
        assertThat(technicianListBody.keySet()).containsExactlyInAnyOrder("items", "page", "size", "total");
        assertThat(((Number) technicianListBody.get("page")).intValue()).isEqualTo(1);
        assertThat(((Number) technicianListBody.get("size")).intValue()).isEqualTo(20);
        assertThat(((Number) technicianListBody.get("total")).intValue()).isEqualTo(2);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> technicianItems =
                (List<Map<String, Object>>) technicianListBody.get("items");
        assertThat(technicianItems).hasSize(2);
        assertThat(technicianItems).allSatisfy(item -> assertThat(item.keySet()).containsExactlyInAnyOrder(
                "id", "part_code", "name", "unit", "available_quantity"));
        assertThat(technicianItems).anySatisfy(item -> {
            assertThat(((Number) item.get("id")).longValue()).isEqualTo(oilPartId);
            assertThat(item.get("part_code")).isEqualTo("SP-OIL-001");
            assertThat(item.get("name")).isEqualTo("空压机油");
            assertThat(item.get("unit")).isEqualTo("桶");
            assertThat(item.get("available_quantity")).isEqualTo("3.00");
        });
        assertThat(technicianItems).anySatisfy(item -> {
            assertThat(((Number) item.get("id")).longValue()).isEqualTo(filterPartId);
            assertThat(item.get("available_quantity")).isEqualTo("0.00");
        });

        HttpResponse<String> supervisorFirstPage = get("/api/spare-parts?page=1&size=1", supervisorToken);
        assertThat(supervisorFirstPage.statusCode()).isEqualTo(200);
        Map<String, Object> supervisorFirstBody = json(supervisorFirstPage);
        assertThat(((Number) supervisorFirstBody.get("page")).intValue()).isEqualTo(1);
        assertThat(((Number) supervisorFirstBody.get("size")).intValue()).isEqualTo(1);
        assertThat(((Number) supervisorFirstBody.get("total")).intValue()).isEqualTo(2);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> firstPageItems =
                (List<Map<String, Object>>) supervisorFirstBody.get("items");
        assertThat(firstPageItems).hasSize(1);
        Map<String, Object> oilItem = firstPageItems.getFirst();
        assertThat(oilItem.keySet()).containsExactlyInAnyOrder(
                "id", "part_code", "name", "specification", "unit", "warehouse",
                "on_hand_quantity", "reserved_quantity", "available_quantity",
                "issued_quantity", "returned_quantity", "safety_stock", "currency",
                "unit_price", "created_at", "updated_at");
        assertThat(((Number) oilItem.get("id")).longValue()).isEqualTo(oilPartId);
        assertThat(oilItem.get("part_code")).isEqualTo("SP-OIL-001");
        assertThat(oilItem.get("name")).isEqualTo("空压机油");
        assertThat(oilItem.get("specification")).isEqualTo("20L/桶");
        assertThat(oilItem.get("unit")).isEqualTo("桶");
        assertThat(oilItem.get("warehouse")).isEqualTo("备件库");
        assertThat(oilItem.get("on_hand_quantity")).isEqualTo("3.00");
        assertThat(oilItem.get("reserved_quantity")).isEqualTo("0.00");
        assertThat(oilItem.get("available_quantity")).isEqualTo("3.00");
        assertThat(oilItem.get("issued_quantity")).isEqualTo("0.00");
        assertThat(oilItem.get("returned_quantity")).isEqualTo("0.00");
        assertThat(oilItem.get("safety_stock")).isEqualTo("2.00");
        assertThat(oilItem.get("currency")).isEqualTo("CNY");
        assertThat(oilItem.get("unit_price")).isEqualTo("320.00");
        assertThat(oilItem.get("created_at")).isEqualTo("2026-12-17T01:00:00Z");
        assertThat(oilItem.get("updated_at")).isEqualTo("2026-12-17T01:00:00Z");

        HttpResponse<String> supervisorSecondPage = get("/api/spare-parts?page=2&size=1", supervisorToken);
        assertThat(supervisorSecondPage.statusCode()).isEqualTo(200);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> secondPageItems =
                (List<Map<String, Object>>) json(supervisorSecondPage).get("items");
        assertThat(secondPageItems).hasSize(1);
        assertThat(secondPageItems.getFirst().get("part_code")).isEqualTo("SP-FILTER-001");

        HttpResponse<String> storekeeperList = get("/api/spare-parts", storekeeperToken);
        assertThat(storekeeperList.statusCode()).isEqualTo(200);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> storekeeperItems =
                (List<Map<String, Object>>) json(storekeeperList).get("items");
        assertThat(storekeeperItems).allSatisfy(item -> assertThat(item.keySet()).contains(
                "unit_price", "currency", "on_hand_quantity"));

        for (String invalidQuery : List.of("page=0", "size=0", "size=101", "page=abc")) {
            HttpResponse<String> invalid = get("/api/spare-parts?" + invalidQuery, supervisorToken);
            assertThat(invalid.statusCode()).as(invalidQuery).isEqualTo(400);
            assertThat(json(invalid).get("code")).isEqualTo("VALIDATION_ERROR");
        }

        assertThat(get("/api/spare-parts/" + oilPartId + "/movements", null).statusCode()).isEqualTo(401);
        assertThat(get("/api/spare-parts/" + oilPartId + "/movements", operatorToken).statusCode()).isEqualTo(403);
        assertThat(get("/api/spare-parts/" + oilPartId + "/movements", technicianToken).statusCode()).isEqualTo(403);
        HttpResponse<String> missingPartMovements = get("/api/spare-parts/99999/movements", supervisorToken);
        assertThat(missingPartMovements.statusCode()).isEqualTo(404);
        assertThat(json(missingPartMovements).get("code")).isEqualTo("NOT_FOUND");
        assertThat(get("/api/spare-parts/0/movements", supervisorToken).statusCode()).isEqualTo(400);
        assertThat(get("/api/spare-parts/abc/movements", supervisorToken).statusCode()).isEqualTo(400);
        assertThat(get("/api/spare-parts/" + oilPartId + "/movements?size=101", supervisorToken)
                .statusCode()).isEqualTo(400);

        HttpResponse<String> emptyMovements = get("/api/spare-parts/" + filterPartId + "/movements", supervisorToken);
        assertThat(emptyMovements.statusCode()).isEqualTo(200);
        assertThat(((Number) json(emptyMovements).get("total")).intValue()).isZero();
        assertThat((List<?>) json(emptyMovements).get("items")).isEmpty();

        inventoryRepository.setSparePartQuantities(filterPartId,
                new BigDecimal("1.00"), new BigDecimal("0.00"), new BigDecimal("0.00"),
                new BigDecimal("0.00"), T0.plusSeconds(60));
        long movementId = inventoryRepository.insertStockMovement(
                filterPartId, null, null, "receive", new BigDecimal("1.00"), storekeeperId, "测试补货", T0.plusSeconds(60));
        HttpResponse<String> movements = get("/api/spare-parts/" + filterPartId + "/movements", storekeeperToken);
        assertThat(movements.statusCode()).isEqualTo(200);
        Map<String, Object> movementsBody = json(movements);
        assertThat(movementsBody.keySet()).containsExactlyInAnyOrder("items", "page", "size", "total");
        assertThat(((Number) movementsBody.get("page")).intValue()).isEqualTo(1);
        assertThat(((Number) movementsBody.get("size")).intValue()).isEqualTo(20);
        assertThat(((Number) movementsBody.get("total")).intValue()).isEqualTo(1);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> movementItems =
                (List<Map<String, Object>>) movementsBody.get("items");
        assertThat(movementItems).hasSize(1);
        Map<String, Object> movementItem = movementItems.getFirst();
        assertThat(movementItem.keySet()).containsExactlyInAnyOrder(
                "id", "part_id", "work_order_id", "reservation_id", "type",
                "quantity", "operator_id", "note", "created_at");
        assertThat(((Number) movementItem.get("id")).longValue()).isEqualTo(movementId);
        assertThat(((Number) movementItem.get("part_id")).longValue()).isEqualTo(filterPartId);
        assertThat(movementItem.get("work_order_id")).isNull();
        assertThat(movementItem.get("reservation_id")).isNull();
        assertThat(movementItem.get("type")).isEqualTo("receive");
        assertThat(movementItem.get("quantity")).isEqualTo("1.00");
        assertThat(((Number) movementItem.get("operator_id")).longValue()).isEqualTo(storekeeperId);
        assertThat(movementItem.get("note")).isEqualTo("测试补货");
        assertThat(movementItem.get("created_at")).isEqualTo("2026-12-17T01:01:00Z");

        long orderWorkshop1 = seedOrder(101L, "accepted", technicianId, operatorId,
                EQUIPMENT_WORKSHOP_1, "workshop_1", "overheat");
        long orderWorkshop2 = seedOrder(102L, "in_progress", technicianId, otherOperatorId,
                EQUIPMENT_WORKSHOP_2, "workshop_2", "noise");
        long orderSelfReported = seedOrder(103L, "returned", technicianId, otherTechnicianId,
                EQUIPMENT_WORKSHOP_1, "workshop_1", "vibration");

        HttpResponse<String> reserved = postJson("/api/work-orders/" + orderWorkshop1 + "/reservations",
                reservationBody(oilPartId, "1.00"), technicianToken, "projection-reserve-0001", Map.of());
        assertThat(reserved.statusCode()).isEqualTo(201);
        long reservationId = ((Number) json(reserved).get("id")).longValue();
        inventoryRepository.setSparePartQuantities(oilPartId,
                new BigDecimal("2.50"), new BigDecimal("0.50"), new BigDecimal("0.50"),
                new BigDecimal("0.00"), T0.plusSeconds(30));
        inventoryRepository.setReservationProgress(reservationId,
                new BigDecimal("0.50"), new BigDecimal("0.00"), new BigDecimal("0.00"),
                "partially_issued", T0.plusSeconds(30));
        inventoryRepository.insertStockMovement(oilPartId, orderWorkshop1, reservationId, "issue",
                new BigDecimal("0.50"), storekeeperId, "测试发料", T0.plusSeconds(30));

        assertThat(get("/api/work-orders/" + orderWorkshop1 + "/reservations", null).statusCode()).isEqualTo(401);
        assertThat(get("/api/work-orders/0/reservations", supervisorToken).statusCode()).isEqualTo(400);
        assertThat(get("/api/work-orders/abc/reservations", supervisorToken).statusCode()).isEqualTo(400);
        HttpResponse<String> missingOrder = get("/api/work-orders/99999/reservations", supervisorToken);
        assertThat(missingOrder.statusCode()).isEqualTo(404);
        assertThat(json(missingOrder).get("code")).isEqualTo("NOT_FOUND");

        HttpResponse<String> supervisorReservations =
                get("/api/work-orders/" + orderWorkshop1 + "/reservations", supervisorToken);
        assertThat(supervisorReservations.statusCode()).isEqualTo(200);
        Map<String, Object> supervisorReservationsBody = json(supervisorReservations);
        assertThat(supervisorReservationsBody.keySet()).containsExactlyInAnyOrder("reservations", "movements");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> supervisorReservationItems =
                (List<Map<String, Object>>) supervisorReservationsBody.get("reservations");
        assertThat(supervisorReservationItems).hasSize(1);
        Map<String, Object> fullReservation = supervisorReservationItems.getFirst();
        assertThat(fullReservation.keySet()).containsExactlyInAnyOrder(
                "id", "work_order_id", "part_id", "part_code", "name", "unit",
                "quantity", "issued_quantity", "released_quantity", "returned_quantity",
                "status", "created_by", "created_at", "updated_at", "unit_price", "currency");
        assertThat(((Number) fullReservation.get("id")).longValue()).isEqualTo(reservationId);
        assertThat(((Number) fullReservation.get("work_order_id")).longValue()).isEqualTo(orderWorkshop1);
        assertThat(((Number) fullReservation.get("part_id")).longValue()).isEqualTo(oilPartId);
        assertThat(fullReservation.get("part_code")).isEqualTo("SP-OIL-001");
        assertThat(fullReservation.get("name")).isEqualTo("空压机油");
        assertThat(fullReservation.get("unit")).isEqualTo("桶");
        assertThat(fullReservation.get("quantity")).isEqualTo("1.00");
        assertThat(fullReservation.get("issued_quantity")).isEqualTo("0.50");
        assertThat(fullReservation.get("released_quantity")).isEqualTo("0.00");
        assertThat(fullReservation.get("returned_quantity")).isEqualTo("0.00");
        assertThat(fullReservation.get("status")).isEqualTo("partially_issued");
        assertThat(((Number) fullReservation.get("created_by")).longValue()).isEqualTo(technicianId);
        assertThat(fullReservation.get("created_at")).isEqualTo("2026-12-17T01:00:00Z");
        assertThat(fullReservation.get("updated_at")).isEqualTo("2026-12-17T01:00:30Z");
        assertThat(fullReservation.get("unit_price")).isEqualTo("320.00");
        assertThat(fullReservation.get("currency")).isEqualTo("CNY");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> supervisorMovementItems =
                (List<Map<String, Object>>) supervisorReservationsBody.get("movements");
        assertThat(supervisorMovementItems).hasSize(1);
        assertThat(supervisorMovementItems.getFirst().keySet()).containsExactlyInAnyOrder(
                "id", "part_id", "work_order_id", "reservation_id", "type",
                "quantity", "operator_id", "note", "created_at");
        assertThat(supervisorMovementItems.getFirst().get("type")).isEqualTo("issue");
        assertThat(supervisorMovementItems.getFirst().get("quantity")).isEqualTo("0.50");

        HttpResponse<String> storekeeperReservations =
                get("/api/work-orders/" + orderWorkshop1 + "/reservations", storekeeperToken);
        assertThat(storekeeperReservations.statusCode()).isEqualTo(200);
        assertThat(json(storekeeperReservations)).isEqualTo(supervisorReservationsBody);

        HttpResponse<String> technicianReservations =
                get("/api/work-orders/" + orderWorkshop1 + "/reservations", technicianToken);
        assertThat(technicianReservations.statusCode()).isEqualTo(200);
        Map<String, Object> technicianReservationsBody = json(technicianReservations);
        assertThat(technicianReservationsBody.keySet()).containsExactlyInAnyOrder("reservations", "movements");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> technicianReservationItems =
                (List<Map<String, Object>>) technicianReservationsBody.get("reservations");
        assertThat(technicianReservationItems).hasSize(1);
        assertThat(technicianReservationItems.getFirst().keySet()).containsExactlyInAnyOrder(
                "id", "work_order_id", "part_id", "part_code", "name", "unit",
                "quantity", "issued_quantity", "released_quantity", "returned_quantity",
                "status", "created_by", "created_at", "updated_at");
        assertThat(technicianReservationItems.getFirst()).doesNotContainKeys("unit_price", "currency");
        assertThat((List<?>) technicianReservationsBody.get("movements")).hasSize(1);

        HttpResponse<String> operatorReservations =
                get("/api/work-orders/" + orderWorkshop1 + "/reservations", operatorToken);
        assertThat(operatorReservations.statusCode()).isEqualTo(200);
        Map<String, Object> operatorReservationsBody = json(operatorReservations);
        assertThat(operatorReservationsBody.keySet()).containsExactly("reservations");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> operatorReservationItems =
                (List<Map<String, Object>>) operatorReservationsBody.get("reservations");
        assertThat(operatorReservationItems).hasSize(1);
        assertThat(operatorReservationItems.getFirst().keySet()).containsExactlyInAnyOrder(
                "id", "part_code", "name", "unit", "quantity",
                "issued_quantity", "returned_quantity", "released_quantity", "status");
        assertThat(operatorReservationItems.getFirst().get("quantity")).isEqualTo("1.00");
        assertThat(operatorReservationItems.getFirst().get("issued_quantity")).isEqualTo("0.50");
        assertThat(operatorReservationItems.getFirst().get("status")).isEqualTo("partially_issued");

        assertThat(get("/api/work-orders/" + orderWorkshop1 + "/reservations", otherOperatorToken)
                .statusCode()).isEqualTo(404);
        assertThat(get("/api/work-orders/" + orderWorkshop1 + "/reservations", otherTechnicianToken)
                .statusCode()).isEqualTo(404);
        assertThat(get("/api/work-orders/" + orderWorkshop2 + "/reservations", operatorToken)
                .statusCode()).isEqualTo(404);
        assertThat(get("/api/work-orders/" + orderWorkshop2 + "/reservations", otherOperatorToken)
                .statusCode()).isEqualTo(200);
        assertThat(get("/api/work-orders/" + orderWorkshop2 + "/reservations", technicianToken)
                .statusCode()).isEqualTo(200);
        assertThat(get("/api/work-orders/" + orderWorkshop2 + "/reservations", otherTechnicianToken)
                .statusCode()).isEqualTo(404);
        assertThat(get("/api/work-orders/" + orderSelfReported + "/reservations", otherTechnicianToken)
                .statusCode()).isEqualTo(200);
        assertThat(json(get("/api/work-orders/" + orderSelfReported + "/reservations",
                otherTechnicianToken)).keySet()).containsExactlyInAnyOrder("reservations", "movements");
        assertThat(get("/api/work-orders/" + orderSelfReported + "/reservations", operatorToken)
                .statusCode()).isEqualTo(200);
        assertThat(json(get("/api/work-orders/" + orderSelfReported + "/reservations",
                operatorToken)).keySet()).containsExactly("reservations");
        assertInventoryInvariants();
    }

    @Test
    void receiveValidatesStrictlyWritesMovementAuditSupportsIdempotencyAndDoesNotResumeWorkOrder()
            throws Exception {
        long pausedOrderId = seedOrder(201L, "paused", technicianId, operatorId,
                EQUIPMENT_WORKSHOP_1, "workshop_1", "overheat");
        String receivePath = "/api/spare-parts/" + filterPartId + "/receive";
        String validBody = "{\"quantity\":\"2.00\",\"note\":\"补货\"}";

        HttpResponse<String> unauthorized = postJson(receivePath, validBody, null, "receive-unauth-0001", Map.of());
        assertThat(unauthorized.statusCode()).isEqualTo(401);
        for (String forbiddenToken : List.of(operatorToken, technicianToken, supervisorToken)) {
            HttpResponse<String> forbidden = postJson(receivePath, validBody, forbiddenToken,
                    "receive-forbid-0001", Map.of());
            assertThat(forbidden.statusCode()).isEqualTo(403);
            assertThat(json(forbidden).get("code")).isEqualTo("FORBIDDEN");
        }
        assertThat(postJson("/api/spare-parts/0/receive", validBody, storekeeperToken,
                "receive-path-0001", Map.of()).statusCode()).isEqualTo(400);
        assertThat(postJson("/api/spare-parts/abc/receive", validBody, storekeeperToken,
                "receive-path-0002", Map.of()).statusCode()).isEqualTo(400);
        HttpResponse<String> missingPart = postJson("/api/spare-parts/99999/receive", validBody,
                storekeeperToken, "receive-missing-0001", Map.of());
        assertThat(missingPart.statusCode()).isEqualTo(404);
        assertThat(json(missingPart).get("code")).isEqualTo("NOT_FOUND");

        List<String> invalidBodies = List.of(
                "{",
                "[]",
                "{}",
                "{\"quantity\":1}",
                "{\"quantity\":\"1\",\"note\":1}",
                "{\"quantity\":\"1\",\"note\":true}",
                "{\"quantity\":\"1\",\"extra\":1}",
                "{\"quantity\":\"0\"}",
                "{\"quantity\":\"-1\"}",
                "{\"quantity\":\"1e2\"}",
                "{\"quantity\":\"1.234\"}",
                "{\"quantity\":\"10000000000.00\"}",
                "{\"quantity\":\"9999999999.999\"}",
                "{\"quantity\":null}",
                "{\"quantity\":true}",
                "{\"quantity\":1.5}",
                "{\"quantity\":\"1\",\"quantity\":\"2\"}",
                "{\"quantity\":\"1\",\"note\":\"" + "a".repeat(256) + "\"}",
                "{\"quantity\":\"1\",\"note\":\"" + "😀".repeat(256) + "\"}");
        int invalidIndex = 0;
        for (String invalidBody : invalidBodies) {
            HttpResponse<String> invalid = postJson(receivePath, invalidBody, storekeeperToken,
                    "receive-invalid-0001", Map.of());
            assertThat(invalid.statusCode()).as("invalid body #%d", invalidIndex).isEqualTo(400);
            assertThat(json(invalid).get("code")).as("invalid body #%d", invalidIndex)
                    .isEqualTo("VALIDATION_ERROR");
            invalidIndex++;
        }
        HttpResponse<String> missingBody = postJson(receivePath, null, storekeeperToken,
                "receive-invalid-0002", Map.of());
        assertThat(missingBody.statusCode()).isEqualTo(400);
        assertThat(json(missingBody).get("code")).isEqualTo("VALIDATION_ERROR");
        HttpResponse<String> missingKey = postJson(receivePath, validBody, storekeeperToken, null, Map.of());
        assertThat(missingKey.statusCode()).isEqualTo(400);
        assertThat(json(missingKey).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        HttpResponse<String> shortKey = postJson(receivePath, validBody, storekeeperToken, "short", Map.of());
        assertThat(shortKey.statusCode()).isEqualTo(400);
        assertThat(json(shortKey).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");

        assertThat(inventoryRepository.findSparePartById(filterPartId).orElseThrow().onHandQuantity())
                .isEqualByComparingTo("0.00");
        assertThat(inventoryRepository.findSparePartById(oilPartId).orElseThrow().onHandQuantity())
                .isEqualByComparingTo("3.00");
        assertThat(inventoryRepository.countMovementsByPartId(filterPartId)).isZero();
        assertThat(inventoryRepository.countMovementsByPartId(oilPartId)).isEqualTo(1);
        assertThat(auditsWithAction("spare_part.received")).isEmpty();
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> record.endpoint().equals("POST /api/spare-parts/{id}/receive"));

        HttpResponse<String> received = postJson(receivePath, validBody, storekeeperToken,
                "receive-key-0001", Map.of("X-Trace-Id", "trace-receive-0001"));
        assertThat(received.statusCode()).isEqualTo(200);
        assertThat(received.headers().firstValue("Idempotent-Replay")).isEmpty();
        Map<String, Object> receivedBody = json(received);
        assertThat(receivedBody.keySet()).containsExactlyInAnyOrder("spare_part", "movement");
        Map<String, Object> receivedPart = map(receivedBody.get("spare_part"));
        assertThat(receivedPart.keySet()).containsExactlyInAnyOrder(
                "id", "part_code", "name", "specification", "unit", "warehouse",
                "on_hand_quantity", "reserved_quantity", "available_quantity",
                "issued_quantity", "returned_quantity", "safety_stock", "currency",
                "unit_price", "created_at", "updated_at");
        assertThat(((Number) receivedPart.get("id")).longValue()).isEqualTo(filterPartId);
        assertThat(receivedPart.get("part_code")).isEqualTo("SP-FILTER-001");
        assertThat(receivedPart.get("on_hand_quantity")).isEqualTo("2.00");
        assertThat(receivedPart.get("reserved_quantity")).isEqualTo("0.00");
        assertThat(receivedPart.get("available_quantity")).isEqualTo("2.00");
        assertThat(receivedPart.get("issued_quantity")).isEqualTo("0.00");
        assertThat(receivedPart.get("returned_quantity")).isEqualTo("0.00");
        assertThat(receivedPart.get("updated_at")).isEqualTo("2026-12-17T01:00:00Z");
        Map<String, Object> receivedMovement = map(receivedBody.get("movement"));
        long movementId = ((Number) receivedMovement.get("id")).longValue();
        assertThat(receivedMovement.keySet()).containsExactlyInAnyOrder(
                "id", "part_id", "work_order_id", "reservation_id", "type",
                "quantity", "operator_id", "note", "created_at");
        assertThat(((Number) receivedMovement.get("part_id")).longValue()).isEqualTo(filterPartId);
        assertThat(receivedMovement.get("work_order_id")).isNull();
        assertThat(receivedMovement.get("reservation_id")).isNull();
        assertThat(receivedMovement.get("type")).isEqualTo("receive");
        assertThat(receivedMovement.get("quantity")).isEqualTo("2.00");
        assertThat(((Number) receivedMovement.get("operator_id")).longValue()).isEqualTo(storekeeperId);
        assertThat(receivedMovement.get("note")).isEqualTo("补货");
        assertThat(receivedMovement.get("created_at")).isEqualTo("2026-12-17T01:00:00Z");

        List<AuditEntry> receiveAudits = auditsWithAction("spare_part.received");
        assertThat(receiveAudits).hasSize(1);
        AuditEntry receiveAudit = receiveAudits.getFirst();
        assertThat(receiveAudit.actorId()).isEqualTo(storekeeperId);
        assertThat(receiveAudit.actorRole()).isEqualTo("storekeeper");
        assertThat(receiveAudit.objectType()).isEqualTo("spare_part");
        assertThat(receiveAudit.objectId()).isEqualTo(filterPartId);
        assertThat(receiveAudit.traceId()).isEqualTo("trace-receive-0001");
        assertThat(receiveAudit.ip()).isNotBlank();
        assertThat(receiveAudit.createdAt()).isEqualTo(T0);
        assertThat(receiveAudit.before().keySet()).containsExactlyInAnyOrder(
                "on_hand_quantity", "reserved_quantity", "available_quantity",
                "issued_quantity", "returned_quantity");
        assertThat(receiveAudit.before())
                .containsEntry("on_hand_quantity", new BigDecimal("0.00"))
                .containsEntry("available_quantity", new BigDecimal("0.00"));
        assertThat(receiveAudit.after().keySet()).containsExactlyInAnyOrder(
                "part_id", "quantity", "note", "movement_id",
                "on_hand_quantity", "reserved_quantity", "available_quantity",
                "issued_quantity", "returned_quantity");
        assertThat(receiveAudit.after())
                .containsEntry("part_id", filterPartId)
                .containsEntry("quantity", new BigDecimal("2.00"))
                .containsEntry("note", "补货")
                .containsEntry("movement_id", movementId)
                .containsEntry("on_hand_quantity", new BigDecimal("2.00"))
                .containsEntry("available_quantity", new BigDecimal("2.00"));

        IdempotencyRecord receiveRecord = idempotencyStore.allRecords().stream()
                .filter(record -> record.endpoint().equals("POST /api/spare-parts/{id}/receive"))
                .findFirst().orElseThrow();
        assertThat(receiveRecord.actorId()).isEqualTo(storekeeperId);
        assertThat(receiveRecord.idempotencyKey()).isEqualTo("receive-key-0001");
        assertThat(receiveRecord.responseStatus()).isEqualTo(200);
        assertThat(receiveRecord.requestHash()).isEqualTo(
                HashService.requestHash("POST", receivePath, null, validBody));

        String reorderedBody = "{ \"note\" : \"补货\" , \"quantity\" : \"2.00\" }";
        HttpResponse<String> replay = postJson(receivePath, reorderedBody, storekeeperToken,
                "receive-key-0001", Map.of());
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(replay)).isEqualTo(receivedBody);
        assertThat(inventoryRepository.findSparePartById(filterPartId).orElseThrow().onHandQuantity())
                .isEqualByComparingTo("2.00");
        assertThat(auditsWithAction("spare_part.received")).hasSize(1);

        HttpResponse<String> conflict = postJson(receivePath, "{\"quantity\":\"1.00\"}", storekeeperToken,
                "receive-key-0001", Map.of());
        assertThat(conflict.statusCode()).isEqualTo(409);
        assertThat(json(conflict).get("code")).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");

        HttpResponse<String> failedForRetry = postJson(receivePath, "{\"quantity\":\"0\"}", storekeeperToken,
                "receive-retry-0001", Map.of());
        assertThat(failedForRetry.statusCode()).isEqualTo(400);
        assertThat(idempotencyStore.allRecords().stream()
                .noneMatch(record -> record.idempotencyKey().equals("receive-retry-0001"))).isTrue();
        HttpResponse<String> retried = postJson(receivePath, "{\"quantity\":\"0.5\"}", storekeeperToken,
                "receive-retry-0001", Map.of());
        assertThat(retried.statusCode()).isEqualTo(200);
        assertThat(retried.headers().firstValue("Idempotent-Replay")).isEmpty();
        Map<String, Object> retriedMovement = map(json(retried).get("movement"));
        assertThat(retriedMovement.get("quantity")).isEqualTo("0.50");
        assertThat(retriedMovement.get("note")).isNull();
        assertThat(retriedMovement.get("created_at")).isEqualTo("2026-12-17T01:00:00Z");

        clock.setInstant(T0_PLUS_5M);
        HttpResponse<String> thirdReceive = postJson(receivePath,
                "{\"quantity\":\"1.230\",\"note\":\"\"}", storekeeperToken, "receive-key-0002", Map.of());
        assertThat(thirdReceive.statusCode()).isEqualTo(200);
        Map<String, Object> thirdMovement = map(json(thirdReceive).get("movement"));
        assertThat(thirdMovement.get("quantity")).isEqualTo("1.23");
        assertThat(thirdMovement.get("note")).isEqualTo("");
        assertThat(thirdMovement.get("created_at")).isEqualTo("2026-12-17T01:05:00Z");
        assertThat(json(thirdReceive).get("spare_part")).isNotNull();
        Map<String, Object> thirdPart = map(json(thirdReceive).get("spare_part"));
        assertThat(thirdPart.get("on_hand_quantity")).isEqualTo("3.73");
        assertThat(thirdPart.get("available_quantity")).isEqualTo("3.73");

        List<AuditEntry> allReceiveAudits = auditsWithAction("spare_part.received");
        assertThat(allReceiveAudits).hasSize(3);
        AuditEntry thirdAudit = allReceiveAudits.get(2);
        assertThat(thirdAudit.before()).containsEntry("on_hand_quantity", new BigDecimal("2.50"));
        assertThat(thirdAudit.after())
                .containsEntry("on_hand_quantity", new BigDecimal("3.73"))
                .containsEntry("note", "")
                .containsEntry("quantity", new BigDecimal("1.23"));

        assertThat(inventoryRepository.countMovementsByPartId(filterPartId)).isEqualTo(3);
        assertThat(inventoryRepository.countMovementsByPartId(oilPartId)).isEqualTo(1);
        assertThat(workOrderRepository.findByIdForUpdate(pausedOrderId).orElseThrow().status())
                .isEqualTo("paused");
        assertInventoryInvariants();
        SparePartRecord filterAfter = inventoryRepository.findSparePartById(filterPartId).orElseThrow();
        BigDecimal totalReceived = inventoryRepository.allMovements().stream()
                .filter(movement -> movement.partId() == filterPartId && "receive".equals(movement.type()))
                .map(StockMovementRecord::quantity)
                .reduce(new BigDecimal("0.00"), BigDecimal::add);
        assertThat(filterAfter.onHandQuantity()).isEqualByComparingTo(totalReceived);
        assertThat(filterAfter.reservedQuantity()).isEqualByComparingTo("0.00");
        assertThat(filterAfter.availableQuantity()).isEqualByComparingTo(filterAfter.onHandQuantity());
    }

    @Test
    void reservationValidatesOwnershipStatesAndStockWithAtomicUpsertAuditAndIdempotency() throws Exception {
        long acceptedOrder = seedOrder(301L, "accepted", technicianId, operatorId,
                EQUIPMENT_WORKSHOP_1, "workshop_1", "overheat");
        String reservePath = "/api/work-orders/" + acceptedOrder + "/reservations";
        String reserveBody = reservationBody(oilPartId, "1.5");

        HttpResponse<String> unauthorized = postJson(reservePath, reserveBody, null, "reserve-unauth-0001", Map.of());
        assertThat(unauthorized.statusCode()).isEqualTo(401);
        for (String forbiddenToken : List.of(operatorToken, supervisorToken, storekeeperToken)) {
            HttpResponse<String> forbidden = postJson(reservePath, reserveBody, forbiddenToken,
                    "reserve-forbid-0001", Map.of());
            assertThat(forbidden.statusCode()).isEqualTo(403);
            assertThat(json(forbidden).get("code")).isEqualTo("FORBIDDEN");
        }
        HttpResponse<String> otherTechnician = postJson(reservePath, reserveBody, otherTechnicianToken,
                "reserve-other-0001", Map.of());
        assertThat(otherTechnician.statusCode()).isEqualTo(404);
        assertThat(json(otherTechnician).get("code")).isEqualTo("NOT_FOUND");
        HttpResponse<String> missingOrder = postJson("/api/work-orders/99999/reservations", reserveBody,
                technicianToken, "reserve-missing-0001", Map.of());
        assertThat(missingOrder.statusCode()).isEqualTo(404);
        assertThat(postJson("/api/work-orders/0/reservations", reserveBody, technicianToken,
                "reserve-zero-0001", Map.of()).statusCode()).isEqualTo(400);
        assertThat(postJson("/api/work-orders/abc/reservations", reserveBody, technicianToken,
                "reserve-abc-0001", Map.of()).statusCode()).isEqualTo(400);
        HttpResponse<String> missingKey = postJson(reservePath, reserveBody, technicianToken, null, Map.of());
        assertThat(missingKey.statusCode()).isEqualTo(400);
        assertThat(json(missingKey).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");

        List<String> invalidBodies = List.of(
                "{",
                "[]",
                "{}",
                "{\"part_id\":" + oilPartId + "}",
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
                "{\"part_id\":" + oilPartId + ",\"part_id\":" + oilPartId + ",\"quantity\":\"1.00\"}");
        int invalidIndex = 0;
        for (String invalidBody : invalidBodies) {
            HttpResponse<String> invalid = postJson(reservePath, invalidBody, technicianToken,
                    "reserve-invalid-0001", Map.of());
            assertThat(invalid.statusCode()).as("invalid body #%d", invalidIndex).isEqualTo(400);
            assertThat(json(invalid).get("code")).as("invalid body #%d", invalidIndex)
                    .isEqualTo("VALIDATION_ERROR");
            invalidIndex++;
        }
        HttpResponse<String> missingBody = postJson(reservePath, null, technicianToken,
                "reserve-invalid-0002", Map.of());
        assertThat(missingBody.statusCode()).isEqualTo(400);
        assertThat(json(missingBody).get("code")).isEqualTo("VALIDATION_ERROR");

        assertThat(inventoryRepository.allReservations()).isEmpty();
        assertThat(inventoryRepository.findSparePartById(oilPartId).orElseThrow().reservedQuantity())
                .isEqualByComparingTo("0.00");
        assertThat(auditsWithAction("spare_part.reserved")).isEmpty();
        assertThat(auditsWithAction("work_order.transition_rejected")).isEmpty();
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> record.endpoint().equals("POST /api/work-orders/{id}/reservations"));

        int statusIndex = 0;
        for (String invalidStatus : List.of(
                "assigned", "pending_acceptance", "pending_close", "completed", "cancelled")) {
            long orderId = seedOrder(400L + statusIndex, invalidStatus, technicianId, operatorId,
                    EQUIPMENT_WORKSHOP_1, "workshop_1", "overheat");
            HttpResponse<String> rejected = postJson("/api/work-orders/" + orderId + "/reservations",
                    reserveBody, technicianToken, "reserve-state-" + statusIndex, Map.of());
            assertThat(rejected.statusCode()).as(invalidStatus).isEqualTo(409);
            assertThat(json(rejected).get("code")).as(invalidStatus).isEqualTo("INVALID_TRANSITION");
            AuditEntry rejectedAudit = auditsWithAction("work_order.transition_rejected").getLast();
            assertThat(rejectedAudit.before()).containsEntry("status", invalidStatus);
            assertThat(rejectedAudit.after())
                    .containsEntry("attempted_action", "reserve")
                    .containsEntry("expected_from", "accepted/in_progress/paused/returned")
                    .containsEntry("to_status", null)
                    .containsEntry("error_code", "INVALID_TRANSITION");
            statusIndex++;
        }
        long selfReportedPending = seedOrder(410L, "pending_dispatch", null, technicianId,
                EQUIPMENT_WORKSHOP_1, "workshop_1", "noise");
        HttpResponse<String> selfReportedRejected = postJson(
                "/api/work-orders/" + selfReportedPending + "/reservations",
                reserveBody, technicianToken, "reserve-state-self", Map.of());
        assertThat(selfReportedRejected.statusCode()).isEqualTo(404);
        assertThat(json(selfReportedRejected).get("code")).isEqualTo("NOT_FOUND");
        assertThat(auditsWithAction("work_order.transition_rejected")).hasSize(statusIndex);
        assertThat(inventoryRepository.allReservations()).isEmpty();
        assertThat(inventoryRepository.findSparePartById(oilPartId).orElseThrow().reservedQuantity())
                .isEqualByComparingTo("0.00");
        assertThat(auditsWithAction("spare_part.reserved")).isEmpty();

        HttpResponse<String> reserved = postJson(reservePath, reserveBody, technicianToken,
                "reserve-key-0001", Map.of("X-Trace-Id", "trace-reserve-0001"));
        assertThat(reserved.statusCode()).isEqualTo(201);
        assertThat(reserved.headers().firstValue("Idempotent-Replay")).isEmpty();
        Map<String, Object> reservedBody = json(reserved);
        assertThat(reservedBody.keySet()).containsExactlyInAnyOrder(
                "id", "work_order_id", "part_id", "part_code", "name", "unit",
                "quantity", "issued_quantity", "released_quantity", "returned_quantity",
                "status", "created_by", "created_at", "updated_at");
        assertThat(reservedBody).doesNotContainKeys("unit_price", "currency");
        long reservationId = ((Number) reservedBody.get("id")).longValue();
        assertThat(((Number) reservedBody.get("work_order_id")).longValue()).isEqualTo(acceptedOrder);
        assertThat(((Number) reservedBody.get("part_id")).longValue()).isEqualTo(oilPartId);
        assertThat(reservedBody.get("part_code")).isEqualTo("SP-OIL-001");
        assertThat(reservedBody.get("name")).isEqualTo("空压机油");
        assertThat(reservedBody.get("unit")).isEqualTo("桶");
        assertThat(reservedBody.get("quantity")).isEqualTo("1.50");
        assertThat(reservedBody.get("issued_quantity")).isEqualTo("0.00");
        assertThat(reservedBody.get("released_quantity")).isEqualTo("0.00");
        assertThat(reservedBody.get("returned_quantity")).isEqualTo("0.00");
        assertThat(reservedBody.get("status")).isEqualTo("active");
        assertThat(((Number) reservedBody.get("created_by")).longValue()).isEqualTo(technicianId);
        assertThat(reservedBody.get("created_at")).isEqualTo("2026-12-17T01:00:00Z");
        assertThat(reservedBody.get("updated_at")).isEqualTo("2026-12-17T01:00:00Z");

        SparePartRecord oilAfterReserve = inventoryRepository.findSparePartById(oilPartId).orElseThrow();
        assertThat(oilAfterReserve.onHandQuantity()).isEqualByComparingTo("3.00");
        assertThat(oilAfterReserve.reservedQuantity()).isEqualByComparingTo("1.50");
        assertThat(oilAfterReserve.availableQuantity()).isEqualByComparingTo("1.50");
        assertThat(oilAfterReserve.updatedAt()).isEqualTo(T0);

        List<AuditEntry> reservedAudits = auditsWithAction("spare_part.reserved");
        assertThat(reservedAudits).hasSize(1);
        AuditEntry reservedAudit = reservedAudits.getFirst();
        assertThat(reservedAudit.actorId()).isEqualTo(technicianId);
        assertThat(reservedAudit.actorRole()).isEqualTo("technician");
        assertThat(reservedAudit.objectType()).isEqualTo("work_order");
        assertThat(reservedAudit.objectId()).isEqualTo(acceptedOrder);
        assertThat(reservedAudit.traceId()).isEqualTo("trace-reserve-0001");
        assertThat(reservedAudit.createdAt()).isEqualTo(T0);
        assertThat(reservedAudit.before().keySet()).containsExactlyInAnyOrder(
                "on_hand_quantity", "reserved_quantity", "available_quantity",
                "issued_quantity", "returned_quantity");
        assertThat(reservedAudit.before())
                .containsEntry("on_hand_quantity", new BigDecimal("3.00"))
                .containsEntry("reserved_quantity", new BigDecimal("0.00"))
                .containsEntry("available_quantity", new BigDecimal("3.00"));
        assertThat(reservedAudit.after().keySet()).containsExactlyInAnyOrder(
                "part_id", "reservation_id", "quantity", "reservation_status",
                "on_hand_quantity", "reserved_quantity", "available_quantity",
                "issued_quantity", "returned_quantity");
        assertThat(reservedAudit.after())
                .containsEntry("part_id", oilPartId)
                .containsEntry("reservation_id", reservationId)
                .containsEntry("quantity", new BigDecimal("1.50"))
                .containsEntry("reservation_status", "active")
                .containsEntry("on_hand_quantity", new BigDecimal("3.00"))
                .containsEntry("reserved_quantity", new BigDecimal("1.50"))
                .containsEntry("available_quantity", new BigDecimal("1.50"));

        IdempotencyRecord reserveRecord = idempotencyStore.allRecords().stream()
                .filter(record -> record.endpoint().equals("POST /api/work-orders/{id}/reservations"))
                .findFirst().orElseThrow();
        assertThat(reserveRecord.actorId()).isEqualTo(technicianId);
        assertThat(reserveRecord.idempotencyKey()).isEqualTo("reserve-key-0001");
        assertThat(reserveRecord.responseStatus()).isEqualTo(201);
        assertThat(reserveRecord.requestHash()).isEqualTo(
                HashService.requestHash("POST", reservePath, null, reserveBody));

        String reorderedBody = "{\"quantity\":\"1.5\",\"part_id\":" + oilPartId + "}";
        HttpResponse<String> replay = postJson(reservePath, reorderedBody, technicianToken,
                "reserve-key-0001", Map.of());
        assertThat(replay.statusCode()).isEqualTo(201);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        Map<String, Object> replayBody = json(replay);
        assertThat(replayBody).isEqualTo(reservedBody);
        assertThat(replayBody.keySet()).doesNotContain("unit_price", "currency");
        assertThat(inventoryRepository.allReservations()).hasSize(1);
        assertThat(auditsWithAction("spare_part.reserved")).hasSize(1);
        assertThat(inventoryRepository.findSparePartById(oilPartId).orElseThrow().reservedQuantity())
                .isEqualByComparingTo("1.50");

        HttpResponse<String> invalidTypeReplay = postJson(reservePath,
                "{\"part_id\":" + oilPartId + ".0,\"quantity\":\"1.50\"}",
                technicianToken, "reserve-key-0001", Map.of());
        assertThat(invalidTypeReplay.statusCode()).isEqualTo(400);
        assertThat(json(invalidTypeReplay).get("code")).isEqualTo("VALIDATION_ERROR");
        IdempotencyRecord untouchedReserveRecord = idempotencyStore.allRecords().stream()
                .filter(record -> record.endpoint().equals("POST /api/work-orders/{id}/reservations")
                        && record.idempotencyKey().equals("reserve-key-0001"))
                .findFirst().orElseThrow();
        assertThat(untouchedReserveRecord.state()).isEqualTo("completed");
        assertThat(untouchedReserveRecord.responseStatus()).isEqualTo(201);
        assertThat(untouchedReserveRecord.responseBody()).contains("SP-OIL-001");
        assertThat(untouchedReserveRecord.requestHash()).isEqualTo(
                HashService.requestHash("POST", reservePath, null, reserveBody));
        assertThat(inventoryRepository.allReservations()).hasSize(1);
        assertThat(auditsWithAction("spare_part.reserved")).hasSize(1);
        assertThat(inventoryRepository.findSparePartById(oilPartId).orElseThrow().reservedQuantity())
                .isEqualByComparingTo("1.50");

        HttpResponse<String> conflict = postJson(reservePath, reservationBody(filterPartId, "1.00"),
                technicianToken, "reserve-key-0001", Map.of());
        assertThat(conflict.statusCode()).isEqualTo(409);
        assertThat(json(conflict).get("code")).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");

        HttpResponse<String> insufficient = postJson(reservePath, reservationBody(filterPartId, "1.00"),
                technicianToken, "reserve-stock-0001", Map.of());
        assertThat(insufficient.statusCode()).isEqualTo(409);
        assertThat(json(insufficient).get("code")).isEqualTo("INSUFFICIENT_STOCK");
        assertThat(inventoryRepository.allReservations()).hasSize(1);
        assertThat(inventoryRepository.findSparePartById(filterPartId).orElseThrow().reservedQuantity())
                .isEqualByComparingTo("0.00");
        assertThat(auditsWithAction("spare_part.reserved")).hasSize(1);
        assertThat(auditsWithAction("work_order.transition_rejected")).hasSize(statusIndex);
        assertThat(idempotencyStore.allRecords().stream()
                .noneMatch(record -> record.idempotencyKey().equals("reserve-stock-0001"))).isTrue();

        HttpResponse<String> receiveForRetry = postJson("/api/spare-parts/" + filterPartId + "/receive",
                "{\"quantity\":\"3.00\",\"note\":\"补货\"}", storekeeperToken, "reserve-receive-0001", Map.of());
        assertThat(receiveForRetry.statusCode()).isEqualTo(200);
        HttpResponse<String> retriedReserve = postJson(reservePath, reservationBody(filterPartId, "1.00"),
                technicianToken, "reserve-stock-0001", Map.of());
        assertThat(retriedReserve.statusCode()).isEqualTo(201);
        assertThat(retriedReserve.headers().firstValue("Idempotent-Replay")).isEmpty();
        assertThat(inventoryRepository.findSparePartById(filterPartId).orElseThrow().reservedQuantity())
                .isEqualByComparingTo("1.00");

        HttpResponse<String> partialInsufficient = postJson(reservePath, reservationBody(oilPartId, "2.00"),
                technicianToken, "reserve-stock-0002", Map.of());
        assertThat(partialInsufficient.statusCode()).isEqualTo(409);
        assertThat(json(partialInsufficient).get("code")).isEqualTo("INSUFFICIENT_STOCK");
        assertThat(inventoryRepository.findSparePartById(oilPartId).orElseThrow().reservedQuantity())
                .isEqualByComparingTo("1.50");

        int allowedIndex = 0;
        for (String allowedStatus : List.of("in_progress", "paused", "returned")) {
            long orderId = seedOrder(500L + allowedIndex, allowedStatus, technicianId, operatorId,
                    EQUIPMENT_WORKSHOP_1, "workshop_1", "noise");
            HttpResponse<String> allowed = postJson("/api/work-orders/" + orderId + "/reservations",
                    reservationBody(filterPartId, "0.50"), technicianToken,
                    "reserve-allowed-" + allowedIndex, Map.of());
            assertThat(allowed.statusCode()).as(allowedStatus).isEqualTo(201);
            allowedIndex++;
        }
        SparePartRecord filterAfter = inventoryRepository.findSparePartById(filterPartId).orElseThrow();
        assertThat(filterAfter.onHandQuantity()).isEqualByComparingTo("3.00");
        assertThat(filterAfter.reservedQuantity()).isEqualByComparingTo("2.50");
        assertThat(filterAfter.availableQuantity()).isEqualByComparingTo("0.50");
        assertThat(inventoryRepository.allReservations()).hasSize(5);
        assertThat(auditsWithAction("spare_part.reserved")).hasSize(5);
        assertInventoryInvariants();
    }

    @Test
    void concurrentReservationsRespectAvailableStockC02() throws Exception {
        long c02PartId = inventoryRepository.addSparePart(
                "SP-C02-001", "竞争件", null, "个", "备件库",
                new BigDecimal("1.00"), new BigDecimal("0.00"), new BigDecimal("0.00"),
                new BigDecimal("0.00"), new BigDecimal("0.00"), "CNY", new BigDecimal("10.00"),
                T0, T0);
        inventoryRepository.insertStockMovement(c02PartId, null, null, "receive",
                new BigDecimal("1.00"), storekeeperId, "期初库存", T0.minusSeconds(3600));
        long orderId = seedOrder(601L, "accepted", technicianId, operatorId,
                EQUIPMENT_WORKSHOP_1, "workshop_1", "overheat");
        String path = "/api/work-orders/" + orderId + "/reservations";
        String body = reservationBody(c02PartId, "1.00");
        int concurrency = 10;
        ExecutorService pool = Executors.newFixedThreadPool(concurrency);
        CountDownLatch ready = new CountDownLatch(concurrency);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<HttpResponse<String>>> futures = new ArrayList<>();
            for (int i = 0; i < concurrency; i++) {
                String key = "reserve-c02-" + String.format("%02d", i);
                Callable<HttpResponse<String>> task = () -> {
                    ready.countDown();
                    start.await(5, TimeUnit.SECONDS);
                    return postJson(path, body, technicianToken, key, Map.of());
                };
                futures.add(pool.submit(task));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<HttpResponse<String>> responses = new ArrayList<>();
            for (Future<HttpResponse<String>> future : futures) {
                responses.add(future.get(30, TimeUnit.SECONDS));
            }
            long createdCount = responses.stream().filter(response -> response.statusCode() == 201).count();
            long conflictCount = responses.stream()
                    .filter(response -> response.statusCode() == 409
                            && "INSUFFICIENT_STOCK".equals(json(response).get("code")))
                    .count();
            assertThat(createdCount).isEqualTo(1);
            assertThat(conflictCount).isEqualTo(concurrency - 1);
            assertThat(responses).allSatisfy(response ->
                    assertThat(response.statusCode()).isIn(201, 409));

            SparePartRecord c02Part = inventoryRepository.findSparePartById(c02PartId).orElseThrow();
            assertThat(c02Part.onHandQuantity()).isEqualByComparingTo("1.00");
            assertThat(c02Part.reservedQuantity()).isEqualByComparingTo("1.00");
            assertThat(c02Part.availableQuantity()).isEqualByComparingTo("0.00");
            List<ReservationRecord> reservations =
                    inventoryRepository.findReservationsByWorkOrderId(orderId);
            assertThat(reservations).hasSize(1);
            assertThat(reservations.getFirst().status()).isEqualTo("active");
            assertThat(reservations.getFirst().quantity()).isEqualByComparingTo("1.00");
            assertThat(auditsWithAction("spare_part.reserved")).hasSize(1);
            assertInventoryInvariants();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentReceiveSameKeyC11AndDifferentKeysC14() throws Exception {
        String oilPath = "/api/spare-parts/" + oilPartId + "/receive";
        String sameKeyBody = "{\"quantity\":\"1.00\",\"note\":\"并发1\"}";
        int concurrency = 10;
        ExecutorService pool = Executors.newFixedThreadPool(concurrency);
        try {
            CountDownLatch readyC11 = new CountDownLatch(concurrency);
            CountDownLatch startC11 = new CountDownLatch(1);
            List<Future<HttpResponse<String>>> c11Futures = new ArrayList<>();
            for (int i = 0; i < concurrency; i++) {
                Callable<HttpResponse<String>> task = () -> {
                    readyC11.countDown();
                    startC11.await(5, TimeUnit.SECONDS);
                    return postJson(oilPath, sameKeyBody, storekeeperToken, "receive-c11-0001", Map.of());
                };
                c11Futures.add(pool.submit(task));
            }
            assertThat(readyC11.await(5, TimeUnit.SECONDS)).isTrue();
            startC11.countDown();
            List<HttpResponse<String>> c11Responses = new ArrayList<>();
            for (Future<HttpResponse<String>> future : c11Futures) {
                c11Responses.add(future.get(30, TimeUnit.SECONDS));
            }
            assertThat(c11Responses).allSatisfy(response ->
                    assertThat(response.statusCode()).isIn(200, 409));
            List<HttpResponse<String>> c11Successes = c11Responses.stream()
                    .filter(response -> response.statusCode() == 200)
                    .toList();
            List<HttpResponse<String>> firstSuccesses = c11Successes.stream()
                    .filter(response -> response.headers().firstValue("Idempotent-Replay").isEmpty())
                    .toList();
            assertThat(firstSuccesses).hasSize(1);
            HttpResponse<String> firstSuccess = firstSuccesses.getFirst();
            List<HttpResponse<String>> replays = c11Successes.stream()
                    .filter(response -> response.headers().firstValue("Idempotent-Replay")
                            .map("true"::equals).orElse(false))
                    .toList();
            assertThat(replays).hasSize(c11Successes.size() - 1);
            assertThat(replays).allSatisfy(response -> assertThat(response.body()).isEqualTo(firstSuccess.body()));
            assertThat(c11Responses.stream().filter(response -> response.statusCode() == 409).toList())
                    .allSatisfy(response ->
                            assertThat(json(response).get("code")).isEqualTo("IDEMPOTENCY_IN_PROGRESS"));
            SparePartRecord oilAfterC11 = inventoryRepository.findSparePartById(oilPartId).orElseThrow();
            assertThat(oilAfterC11.onHandQuantity()).isEqualByComparingTo("4.00");
            assertThat(inventoryRepository.findMovementsByPartId(oilPartId, 1, 100)).hasSize(2);
            assertThat(inventoryRepository.countMovementsByPartId(oilPartId)).isEqualTo(2);
            assertThat(auditsWithAction("spare_part.received")).hasSize(1);
            assertThat(idempotencyStore.allRecords().stream()
                    .filter(record -> record.endpoint().equals("POST /api/spare-parts/{id}/receive")
                            && record.idempotencyKey().equals("receive-c11-0001")))
                    .hasSize(1);

            String filterPath = "/api/spare-parts/" + filterPartId + "/receive";
            String c14Body = "{\"quantity\":\"1.00\",\"note\":\"并发2\"}";
            CountDownLatch readyC14 = new CountDownLatch(concurrency);
            CountDownLatch startC14 = new CountDownLatch(1);
            List<Future<HttpResponse<String>>> c14Futures = new ArrayList<>();
            for (int i = 0; i < concurrency; i++) {
                String key = "receive-c14-" + String.format("%02d", i);
                Callable<HttpResponse<String>> task = () -> {
                    readyC14.countDown();
                    startC14.await(5, TimeUnit.SECONDS);
                    return postJson(filterPath, c14Body, storekeeperToken, key, Map.of());
                };
                c14Futures.add(pool.submit(task));
            }
            assertThat(readyC14.await(5, TimeUnit.SECONDS)).isTrue();
            startC14.countDown();
            List<HttpResponse<String>> c14Responses = new ArrayList<>();
            for (Future<HttpResponse<String>> future : c14Futures) {
                c14Responses.add(future.get(30, TimeUnit.SECONDS));
            }
            assertThat(c14Responses).allSatisfy(response -> assertThat(response.statusCode()).isEqualTo(200));
            SparePartRecord filterAfterC14 = inventoryRepository.findSparePartById(filterPartId).orElseThrow();
            assertThat(filterAfterC14.onHandQuantity()).isEqualByComparingTo("10.00");
            assertThat(filterAfterC14.availableQuantity()).isEqualByComparingTo("10.00");
            assertThat(inventoryRepository.countMovementsByPartId(filterPartId)).isEqualTo(concurrency);
            assertThat(auditsWithAction("spare_part.received")).hasSize(1 + concurrency);
            assertInventoryInvariants();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void storekeeperReservationViewRequiresReservationOrMovementAssociation() throws Exception {
        long noAssociation = seedOrder(701L, "accepted", technicianId, operatorId,
                EQUIPMENT_WORKSHOP_1, "workshop_1", "noise");
        HttpResponse<String> supervisorEmpty = get(
                "/api/work-orders/" + noAssociation + "/reservations", supervisorToken);
        assertThat(supervisorEmpty.statusCode()).isEqualTo(200);
        assertThat(mapList(json(supervisorEmpty).get("reservations"))).isEmpty();
        assertThat(mapList(json(supervisorEmpty).get("movements"))).isEmpty();
        HttpResponse<String> storekeeperEmpty = get(
                "/api/work-orders/" + noAssociation + "/reservations", storekeeperToken);
        assertThat(storekeeperEmpty.statusCode()).isEqualTo(404);
        assertThat(json(storekeeperEmpty).get("code")).isEqualTo("NOT_FOUND");

        long reservationOnly = seedOrder(702L, "accepted", technicianId, operatorId,
                EQUIPMENT_WORKSHOP_1, "workshop_1", "noise");
        HttpResponse<String> reserved = postJson(
                "/api/work-orders/" + reservationOnly + "/reservations",
                reservationBody(oilPartId, "0.25"), technicianToken,
                "assoc-reserve-0001", Map.of());
        assertThat(reserved.statusCode()).isEqualTo(201);
        HttpResponse<String> reservationOnlyView = get(
                "/api/work-orders/" + reservationOnly + "/reservations", storekeeperToken);
        assertThat(reservationOnlyView.statusCode()).isEqualTo(200);
        assertThat(mapList(json(reservationOnlyView).get("reservations"))).hasSize(1);
        assertThat(mapList(json(reservationOnlyView).get("movements"))).isEmpty();

        long movementOnly = seedOrder(703L, "accepted", technicianId, operatorId,
                EQUIPMENT_WORKSHOP_1, "workshop_1", "noise");
        inventoryRepository.setSparePartQuantities(oilPartId,
                new BigDecimal("2.75"), new BigDecimal("0.25"), new BigDecimal("0.25"),
                new BigDecimal("0.00"), T0.plusSeconds(30));
        inventoryRepository.insertStockMovement(oilPartId, movementOnly, null, "issue",
                new BigDecimal("0.25"), storekeeperId, "仅流水关联", T0.plusSeconds(30));
        HttpResponse<String> movementOnlyView = get(
                "/api/work-orders/" + movementOnly + "/reservations", storekeeperToken);
        assertThat(movementOnlyView.statusCode()).isEqualTo(200);
        assertThat(mapList(json(movementOnlyView).get("reservations"))).isEmpty();
        List<Map<String, Object>> movementOnlyMovements = mapList(json(movementOnlyView).get("movements"));
        assertThat(movementOnlyMovements).hasSize(1);
        assertThat(((Number) movementOnlyMovements.getFirst().get("work_order_id")).longValue())
                .isEqualTo(movementOnly);
        assertInventoryInvariants();
    }

    @Test
    void invalidUtf8IsRejectedWithNoSideEffectsForReceiveAndReserve() throws Exception {
        long acceptedOrder = seedOrder(801L, "accepted", technicianId, operatorId,
                EQUIPMENT_WORKSHOP_1, "workshop_1", "overheat");

        byte[] invalidReceiveBody = jsonWithInvalidUtf8Byte(
                "{\"quantity\":\"2.00\",\"note\":\"", "\"}");
        HttpResponse<String> receiveResponse = postBytes(
                "/api/spare-parts/" + filterPartId + "/receive", invalidReceiveBody,
                storekeeperToken, "utf8-receive-0001", Map.of());
        assertThat(receiveResponse.statusCode()).isEqualTo(400);
        assertThat(json(receiveResponse).get("code")).isEqualTo("VALIDATION_ERROR");

        byte[] invalidReserveBody = jsonWithInvalidUtf8Byte(
                "{\"part_id\":" + oilPartId + ",\"quantity\":\"1.00", "\"}");
        HttpResponse<String> reserveResponse = postBytes(
                "/api/work-orders/" + acceptedOrder + "/reservations", invalidReserveBody,
                technicianToken, "utf8-reserve-0001", Map.of());
        assertThat(reserveResponse.statusCode()).isEqualTo(400);
        assertThat(json(reserveResponse).get("code")).isEqualTo("VALIDATION_ERROR");

        assertThat(inventoryRepository.findSparePartById(filterPartId).orElseThrow().onHandQuantity())
                .isEqualByComparingTo("0.00");
        assertThat(inventoryRepository.findSparePartById(oilPartId).orElseThrow().reservedQuantity())
                .isEqualByComparingTo("0.00");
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
                new BigDecimal("1.00"), storekeeperId, "不一致夹具", T0.minusSeconds(10));
        HttpResponse<String> receiveResponse = postJson(
                "/api/spare-parts/" + filterPartId + "/receive",
                "{\"quantity\":\"2.00\"}", storekeeperToken, "rollback-receive-0001", Map.of());
        assertThat(receiveResponse.statusCode()).isEqualTo(500);
        assertThat(json(receiveResponse).get("code")).isEqualTo("INTERNAL_ERROR");
        OpenApiSchemaValidator.validate("ErrorResponse", receiveResponse.body());
        assertThat(inventoryRepository.findSparePartById(filterPartId).orElseThrow().onHandQuantity())
                .isEqualByComparingTo("0.00");
        assertThat(inventoryRepository.countMovementsByPartId(filterPartId)).isEqualTo(1);
        assertThat(auditsWithAction("spare_part.received")).isEmpty();
        assertThat(idempotencyStore.allRecords().stream()
                .noneMatch(record -> "rollback-receive-0001".equals(record.idempotencyKey()))).isTrue();

        long acceptedOrder = seedOrder(802L, "accepted", technicianId, operatorId,
                EQUIPMENT_WORKSHOP_1, "workshop_1", "overheat");
        inventoryRepository.insertReservation(acceptedOrder, oilPartId, new BigDecimal("1.00"),
                technicianId, T0, T0);
        HttpResponse<String> reserveResponse = postJson(
                "/api/work-orders/" + acceptedOrder + "/reservations",
                reservationBody(oilPartId, "0.50"), technicianToken,
                "rollback-reserve-0001", Map.of());
        assertThat(reserveResponse.statusCode()).isEqualTo(500);
        assertThat(json(reserveResponse).get("code")).isEqualTo("INTERNAL_ERROR");
        OpenApiSchemaValidator.validate("ErrorResponse", reserveResponse.body());
        assertThat(inventoryRepository.allReservations()).hasSize(1);
        assertThat(inventoryRepository.findSparePartById(oilPartId).orElseThrow().reservedQuantity())
                .isEqualByComparingTo("0.00");
        assertThat(inventoryRepository.findSparePartById(oilPartId).orElseThrow().onHandQuantity())
                .isEqualByComparingTo("3.00");
        assertThat(auditsWithAction("spare_part.reserved")).isEmpty();
        assertThat(idempotencyStore.allRecords().stream()
                .noneMatch(record -> "rollback-reserve-0001".equals(record.idempotencyKey()))).isTrue();

        // Re-sync the deliberately broken fixtures so the shared invariant check can run.
        inventoryRepository.setSparePartQuantities(filterPartId,
                new BigDecimal("1.00"), new BigDecimal("0.00"), new BigDecimal("0.00"),
                new BigDecimal("0.00"), T0);
        inventoryRepository.setSparePartQuantities(oilPartId,
                new BigDecimal("3.00"), new BigDecimal("1.00"), new BigDecimal("0.00"),
                new BigDecimal("0.00"), T0);
        assertInventoryInvariants();
    }

    @Test
    void expiredIdempotencyKeysAfter24HoursAreTreatedAsNewRequests() throws Exception {
        String receivePath = "/api/spare-parts/" + filterPartId + "/receive";
        String receiveBody1 = "{\"quantity\":\"2.00\",\"note\":\"首单\"}";
        HttpResponse<String> firstReceive = postJson(receivePath, receiveBody1, storekeeperToken,
                "expiry-receive-0001", Map.of());
        assertThat(firstReceive.statusCode()).isEqualTo(200);
        assertThat(firstReceive.headers().firstValue("Idempotent-Replay")).isEmpty();
        HttpResponse<String> replayReceive = postJson(receivePath, receiveBody1, storekeeperToken,
                "expiry-receive-0001", Map.of());
        assertThat(replayReceive.statusCode()).isEqualTo(200);
        assertThat(replayReceive.headers().firstValue("Idempotent-Replay")).contains("true");

        clock.setInstant(T0.plus(IdempotencyConstants.RETENTION_DURATION).plusSeconds(1));
        storekeeperToken = token(storekeeperId, "storekeeper1", Role.STOREKEEPER, null);
        technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        String receiveBody2 = "{\"quantity\":\"1.00\",\"note\":\"过期后新请求\"}";
        HttpResponse<String> renewedReceive = postJson(receivePath, receiveBody2, storekeeperToken,
                "expiry-receive-0001", Map.of());
        assertThat(renewedReceive.statusCode()).isEqualTo(200);
        assertThat(renewedReceive.headers().firstValue("Idempotent-Replay")).isEmpty();
        Map<String, Object> renewedMovement = map(json(renewedReceive).get("movement"));
        assertThat(renewedMovement.get("quantity")).isEqualTo("1.00");
        assertThat(renewedMovement.get("note")).isEqualTo("过期后新请求");
        assertThat(inventoryRepository.findSparePartById(filterPartId).orElseThrow().onHandQuantity())
                .isEqualByComparingTo("3.00");
        assertThat(inventoryRepository.countMovementsByPartId(filterPartId)).isEqualTo(2);
        assertThat(auditsWithAction("spare_part.received")).hasSize(2);
        IdempotencyRecord renewedReceiveRecord = idempotencyStore.allRecords().stream()
                .filter(record -> record.endpoint().equals("POST /api/spare-parts/{id}/receive")
                        && record.idempotencyKey().equals("expiry-receive-0001"))
                .findFirst().orElseThrow();
        assertThat(renewedReceiveRecord.requestHash()).isEqualTo(
                HashService.requestHash("POST", receivePath, null, receiveBody2));
        assertThat(renewedReceiveRecord.expiresAt())
                .isEqualTo(clock.instant().plus(IdempotencyConstants.RETENTION_DURATION));

        long acceptedOrder = seedOrder(803L, "accepted", technicianId, operatorId,
                EQUIPMENT_WORKSHOP_1, "workshop_1", "overheat");
        String reservePath = "/api/work-orders/" + acceptedOrder + "/reservations";
        String reserveBody1 = reservationBody(oilPartId, "0.50");
        HttpResponse<String> firstReserve = postJson(reservePath, reserveBody1, technicianToken,
                "expiry-reserve-0001", Map.of());
        assertThat(firstReserve.statusCode()).isEqualTo(201);
        assertThat(firstReserve.headers().firstValue("Idempotent-Replay")).isEmpty();
        long firstReservationId = ((Number) json(firstReserve).get("id")).longValue();
        HttpResponse<String> replayReserve = postJson(reservePath, reserveBody1, technicianToken,
                "expiry-reserve-0001", Map.of());
        assertThat(replayReserve.statusCode()).isEqualTo(201);
        assertThat(replayReserve.headers().firstValue("Idempotent-Replay")).contains("true");

        clock.setInstant(clock.instant().plus(IdempotencyConstants.RETENTION_DURATION).plusSeconds(1));
        storekeeperToken = token(storekeeperId, "storekeeper1", Role.STOREKEEPER, null);
        technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        String reserveBody2 = reservationBody(oilPartId, "0.25");
        HttpResponse<String> renewedReserve = postJson(reservePath, reserveBody2, technicianToken,
                "expiry-reserve-0001", Map.of());
        assertThat(renewedReserve.statusCode()).isEqualTo(201);
        assertThat(renewedReserve.headers().firstValue("Idempotent-Replay")).isEmpty();
        long renewedReservationId = ((Number) json(renewedReserve).get("id")).longValue();
        assertThat(renewedReservationId).isNotEqualTo(firstReservationId);
        assertThat(inventoryRepository.findSparePartById(oilPartId).orElseThrow().reservedQuantity())
                .isEqualByComparingTo("0.75");
        assertThat(inventoryRepository.allReservations()).hasSize(2);
        assertThat(auditsWithAction("spare_part.reserved")).hasSize(2);
        IdempotencyRecord renewedReserveRecord = idempotencyStore.allRecords().stream()
                .filter(record -> record.endpoint().equals("POST /api/work-orders/{id}/reservations")
                        && record.idempotencyKey().equals("expiry-reserve-0001"))
                .findFirst().orElseThrow();
        assertThat(renewedReserveRecord.requestHash()).isEqualTo(
                HashService.requestHash("POST", reservePath, null, reserveBody2));
        assertThat(renewedReserveRecord.expiresAt())
                .isEqualTo(clock.instant().plus(IdempotencyConstants.RETENTION_DURATION));
        assertInventoryInvariants();
    }

    @Test
    void emptySparePartPageMatchesOpenApiSchemaForBothRoleProjections() throws Exception {
        HttpResponse<String> supervisorPage = get("/api/spare-parts?page=3&size=1", supervisorToken);
        assertThat(supervisorPage.statusCode()).isEqualTo(200);
        Map<String, Object> supervisorBody = json(supervisorPage);
        assertThat(((Number) supervisorBody.get("page")).intValue()).isEqualTo(3);
        assertThat(((Number) supervisorBody.get("size")).intValue()).isEqualTo(1);
        assertThat(((Number) supervisorBody.get("total")).intValue()).isEqualTo(2);
        assertThat((List<?>) supervisorBody.get("items")).isEmpty();
        OpenApiSchemaValidator.validate("SparePartListResponse", supervisorPage.body());

        HttpResponse<String> technicianPage = get("/api/spare-parts?page=3&size=1", technicianToken);
        assertThat(technicianPage.statusCode()).isEqualTo(200);
        Map<String, Object> technicianBody = json(technicianPage);
        assertThat(((Number) technicianBody.get("page")).intValue()).isEqualTo(3);
        assertThat(((Number) technicianBody.get("size")).intValue()).isEqualTo(1);
        assertThat(((Number) technicianBody.get("total")).intValue()).isEqualTo(2);
        assertThat((List<?>) technicianBody.get("items")).isEmpty();
        OpenApiSchemaValidator.validate("SparePartListResponse", technicianPage.body());
        assertInventoryInvariants();
    }

    @Test
    void issueValidatesRolesBodyStockAndWritesPartialFullAuditAndIdempotency() throws Exception {
        long orderId = seedOrder(901L, "accepted", technicianId, operatorId,
                EQUIPMENT_WORKSHOP_1, "workshop_1", "overheat");
        long reservationId = reserve(orderId, oilPartId, "2.00", "issue-setup-reserve");
        String path = "/api/reservations/" + reservationId + "/issue";

        assertThat(postJson(path, mutationBody("1.00"), null, "issue-unauth-0001", Map.of()).statusCode())
                .isEqualTo(401);
        for (String forbiddenToken : List.of(operatorToken, technicianToken, supervisorToken)) {
            HttpResponse<String> forbidden = postJson(path, mutationBody("1.00"), forbiddenToken,
                    "issue-forbid-0001", Map.of());
            assertThat(forbidden.statusCode()).isEqualTo(403);
            assertThat(json(forbidden).get("code")).isEqualTo("FORBIDDEN");
        }
        assertThat(postJson("/api/reservations/0/issue", mutationBody("1.00"), storekeeperToken,
                "issue-path-0001", Map.of()).statusCode()).isEqualTo(400);
        assertThat(postJson("/api/reservations/abc/issue", mutationBody("1.00"), storekeeperToken,
                "issue-path-0002", Map.of()).statusCode()).isEqualTo(400);
        HttpResponse<String> missing = postJson("/api/reservations/99999/issue", mutationBody("1.00"),
                storekeeperToken, "issue-missing-0001", Map.of());
        assertThat(missing.statusCode()).isEqualTo(404);
        assertThat(json(missing).get("code")).isEqualTo("NOT_FOUND");
        HttpResponse<String> missingKey = postJson(path, mutationBody("1.00"), storekeeperToken, null, Map.of());
        assertThat(missingKey.statusCode()).isEqualTo(400);
        assertThat(json(missingKey).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");

        List<String> invalidBodies = List.of(
                "{", "[]", "{}",
                "{\"quantity\":\"0\"}",
                "{\"quantity\":\"-1\"}",
                "{\"quantity\":\"1.234\"}",
                "{\"quantity\":\"1e2\"}",
                "{\"quantity\":1}",
                "{\"quantity\":null}",
                "{\"quantity\":\"1\",\"extra\":true}",
                "{\"quantity\":\"1\",\"quantity\":\"2\"}",
                "{\"quantity\":\"10000000000.00\"}");
        for (String invalidBody : invalidBodies) {
            HttpResponse<String> invalid = postJson(path, invalidBody, storekeeperToken,
                    "issue-invalid-0001", Map.of());
            assertThat(invalid.statusCode()).as(invalidBody).isEqualTo(400);
            assertThat(json(invalid).get("code")).as(invalidBody).isEqualTo("VALIDATION_ERROR");
        }
        HttpResponse<String> missingBody = postJson(path, null, storekeeperToken,
                "issue-invalid-0002", Map.of());
        assertThat(missingBody.statusCode()).isEqualTo(400);
        byte[] invalidUtf8 = jsonWithInvalidUtf8Byte("{\"quantity\":\"1.00", "\"}");
        HttpResponse<String> invalidUtf8Response = postBytes(path, invalidUtf8, storekeeperToken,
                "issue-utf8-0001", Map.of());
        assertThat(invalidUtf8Response.statusCode()).isEqualTo(400);
        assertThat(json(invalidUtf8Response).get("code")).isEqualTo("VALIDATION_ERROR");

        assertThat(auditsWithAction("spare_part.issued")).isEmpty();
        assertThat(inventoryRepository.countMovementsByPartId(oilPartId)).isEqualTo(1);
        assertThat(inventoryRepository.findSparePartById(oilPartId).orElseThrow().onHandQuantity())
                .isEqualByComparingTo("3.00");
        assertThat(inventoryRepository.findSparePartById(oilPartId).orElseThrow().reservedQuantity())
                .isEqualByComparingTo("2.00");
        assertThat(idempotencyStore.allRecords()).noneMatch(
                record -> record.endpoint().equals("POST /api/reservations/{id}/issue"));

        String issueBody = mutationBody("1.00");
        HttpResponse<String> issued = postJson(path, issueBody, storekeeperToken,
                "issue-key-0001", Map.of("X-Trace-Id", "trace-issue-0001"));
        assertThat(issued.statusCode()).isEqualTo(200);
        assertThat(issued.headers().firstValue("Idempotent-Replay")).isEmpty();
        OpenApiSchemaValidator.validate("ReservationMutationResponse", issued.body());
        Map<String, Object> issuedBody = json(issued);
        assertThat(issuedBody.keySet()).containsExactlyInAnyOrder("reservation", "movement", "spare_part");
        Map<String, Object> issuedReservation = map(issuedBody.get("reservation"));
        assertThat(issuedReservation.keySet()).containsExactlyInAnyOrder(
                "id", "work_order_id", "part_id", "part_code", "name", "unit",
                "quantity", "issued_quantity", "released_quantity", "returned_quantity",
                "status", "created_by", "created_at", "updated_at", "unit_price", "currency");
        assertThat(((Number) issuedReservation.get("id")).longValue()).isEqualTo(reservationId);
        assertThat(issuedReservation.get("quantity")).isEqualTo("2.00");
        assertThat(issuedReservation.get("issued_quantity")).isEqualTo("1.00");
        assertThat(issuedReservation.get("released_quantity")).isEqualTo("0.00");
        assertThat(issuedReservation.get("returned_quantity")).isEqualTo("0.00");
        assertThat(issuedReservation.get("status")).isEqualTo("partially_issued");
        assertThat(issuedReservation.get("updated_at")).isEqualTo("2026-12-17T01:00:00Z");
        Map<String, Object> issuedMovement = map(issuedBody.get("movement"));
        long issueMovementId = ((Number) issuedMovement.get("id")).longValue();
        assertThat(issuedMovement.keySet()).containsExactlyInAnyOrder(
                "id", "part_id", "work_order_id", "reservation_id", "type",
                "quantity", "operator_id", "note", "created_at");
        assertThat(((Number) issuedMovement.get("part_id")).longValue()).isEqualTo(oilPartId);
        assertThat(((Number) issuedMovement.get("work_order_id")).longValue()).isEqualTo(orderId);
        assertThat(((Number) issuedMovement.get("reservation_id")).longValue()).isEqualTo(reservationId);
        assertThat(issuedMovement.get("type")).isEqualTo("issue");
        assertThat(issuedMovement.get("quantity")).isEqualTo("1.00");
        assertThat(((Number) issuedMovement.get("operator_id")).longValue()).isEqualTo(storekeeperId);
        assertThat(issuedMovement.get("note")).isNull();
        assertThat(issuedMovement.get("created_at")).isEqualTo("2026-12-17T01:00:00Z");
        Map<String, Object> issuedPart = map(issuedBody.get("spare_part"));
        assertThat(issuedPart.get("on_hand_quantity")).isEqualTo("2.00");
        assertThat(issuedPart.get("reserved_quantity")).isEqualTo("1.00");
        assertThat(issuedPart.get("available_quantity")).isEqualTo("1.00");
        assertThat(issuedPart.get("issued_quantity")).isEqualTo("1.00");
        assertThat(issuedPart.get("returned_quantity")).isEqualTo("0.00");
        assertThat(issuedPart.get("updated_at")).isEqualTo("2026-12-17T01:00:00Z");

        List<AuditEntry> issuedAudits = auditsWithAction("spare_part.issued");
        assertThat(issuedAudits).hasSize(1);
        AuditEntry issuedAudit = issuedAudits.getFirst();
        assertThat(issuedAudit.actorId()).isEqualTo(storekeeperId);
        assertThat(issuedAudit.actorRole()).isEqualTo("storekeeper");
        assertThat(issuedAudit.objectType()).isEqualTo("work_order");
        assertThat(issuedAudit.objectId()).isEqualTo(orderId);
        assertThat(issuedAudit.traceId()).isEqualTo("trace-issue-0001");
        assertThat(issuedAudit.ip()).isNotBlank();
        assertThat(issuedAudit.createdAt()).isEqualTo(T0);
        assertThat(issuedAudit.before().keySet()).containsExactlyInAnyOrder(
                "on_hand_quantity", "reserved_quantity", "available_quantity",
                "issued_quantity", "returned_quantity", "reservation_status",
                "reservation_issued_quantity", "reservation_returned_quantity",
                "reservation_released_quantity");
        assertThat(issuedAudit.before())
                .containsEntry("on_hand_quantity", new BigDecimal("3.00"))
                .containsEntry("reserved_quantity", new BigDecimal("2.00"))
                .containsEntry("available_quantity", new BigDecimal("1.00"))
                .containsEntry("issued_quantity", new BigDecimal("0.00"))
                .containsEntry("returned_quantity", new BigDecimal("0.00"))
                .containsEntry("reservation_issued_quantity", new BigDecimal("0.00"))
                .containsEntry("reservation_returned_quantity", new BigDecimal("0.00"))
                .containsEntry("reservation_released_quantity", new BigDecimal("0.00"))
                .containsEntry("reservation_status", "active");
        assertThat(issuedAudit.after().keySet()).containsExactlyInAnyOrder(
                "on_hand_quantity", "reserved_quantity", "available_quantity",
                "issued_quantity", "returned_quantity", "reservation_status",
                "reservation_issued_quantity", "reservation_returned_quantity",
                "reservation_released_quantity",
                "part_id", "reservation_id", "quantity", "movement_id");
        assertThat(issuedAudit.after())
                .containsEntry("part_id", oilPartId)
                .containsEntry("reservation_id", reservationId)
                .containsEntry("quantity", new BigDecimal("1.00"))
                .containsEntry("movement_id", issueMovementId)
                .containsEntry("reservation_status", "partially_issued")
                .containsEntry("issued_quantity", new BigDecimal("1.00"))
                .containsEntry("returned_quantity", new BigDecimal("0.00"))
                .containsEntry("reservation_issued_quantity", new BigDecimal("1.00"))
                .containsEntry("reservation_returned_quantity", new BigDecimal("0.00"))
                .containsEntry("reservation_released_quantity", new BigDecimal("0.00"))
                .containsEntry("on_hand_quantity", new BigDecimal("2.00"))
                .containsEntry("reserved_quantity", new BigDecimal("1.00"))
                .containsEntry("available_quantity", new BigDecimal("1.00"));

        IdempotencyRecord issueRecord = idempotencyStore.allRecords().stream()
                .filter(record -> record.endpoint().equals("POST /api/reservations/{id}/issue"))
                .findFirst().orElseThrow();
        assertThat(issueRecord.actorId()).isEqualTo(storekeeperId);
        assertThat(issueRecord.idempotencyKey()).isEqualTo("issue-key-0001");
        assertThat(issueRecord.responseStatus()).isEqualTo(200);
        assertThat(issueRecord.requestHash()).isEqualTo(
                HashService.requestHash("POST", path, null, issueBody));

        HttpResponse<String> replay = postJson(path, "{ \"quantity\" : \"1.00\" }", storekeeperToken,
                "issue-key-0001", Map.of());
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(replay)).isEqualTo(issuedBody);
        assertThat(auditsWithAction("spare_part.issued")).hasSize(1);
        assertThat(inventoryRepository.countMovementsByPartId(oilPartId)).isEqualTo(2);

        HttpResponse<String> conflict = postJson(path, mutationBody("0.50"), storekeeperToken,
                "issue-key-0001", Map.of());
        assertThat(conflict.statusCode()).isEqualTo(409);
        assertThat(json(conflict).get("code")).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");

        HttpResponse<String> exceeded = postJson(path, mutationBody("1.50"), storekeeperToken,
                "issue-retry-0001", Map.of());
        assertThat(exceeded.statusCode()).isEqualTo(409);
        assertThat(json(exceeded).get("code")).isEqualTo("RESERVATION_EXCEEDED");
        assertThat(idempotencyStore.allRecords().stream()
                .noneMatch(record -> record.idempotencyKey().equals("issue-retry-0001"))).isTrue();
        assertThat(inventoryRepository.findSparePartById(oilPartId).orElseThrow().issuedQuantity())
                .isEqualByComparingTo("1.00");
        assertThat(auditsWithAction("spare_part.issued")).hasSize(1);

        HttpResponse<String> fullIssue = postJson(path, mutationBody("1.00"), storekeeperToken,
                "issue-retry-0001", Map.of());
        assertThat(fullIssue.statusCode()).isEqualTo(200);
        assertThat(fullIssue.headers().firstValue("Idempotent-Replay")).isEmpty();
        Map<String, Object> fullReservation = map(json(fullIssue).get("reservation"));
        assertThat(fullReservation.get("issued_quantity")).isEqualTo("2.00");
        assertThat(fullReservation.get("status")).isEqualTo("issued");
        Map<String, Object> fullPart = map(json(fullIssue).get("spare_part"));
        assertThat(fullPart.get("on_hand_quantity")).isEqualTo("1.00");
        assertThat(fullPart.get("reserved_quantity")).isEqualTo("0.00");
        assertThat(fullPart.get("available_quantity")).isEqualTo("1.00");
        assertThat(fullPart.get("issued_quantity")).isEqualTo("2.00");
        List<AuditEntry> twoIssues = auditsWithAction("spare_part.issued");
        assertThat(twoIssues).hasSize(2);
        assertThat(twoIssues.get(1).before()).containsEntry("reservation_status", "partially_issued");
        assertThat(twoIssues.get(1).after()).containsEntry("reservation_status", "issued");

        HttpResponse<String> afterFull = postJson(path, mutationBody("0.50"), storekeeperToken,
                "issue-after-full-0001", Map.of());
        assertThat(afterFull.statusCode()).isEqualTo(409);
        assertThat(json(afterFull).get("code")).isEqualTo("RESERVATION_EXCEEDED");
        assertThat(auditsWithAction("spare_part.issued")).hasSize(2);
        assertThat(inventoryRepository.countMovementsByPartId(oilPartId)).isEqualTo(3);

        long shortageOrder = seedOrder(902L, "accepted", technicianId, operatorId,
                EQUIPMENT_WORKSHOP_1, "workshop_1", "noise");
        long shortageReservation = reserve(shortageOrder, oilPartId, "1.00", "issue-shortage-reserve");
        inventoryRepository.setSparePartQuantities(oilPartId,
                new BigDecimal("0.00"), new BigDecimal("1.00"),
                new BigDecimal("2.00"), new BigDecimal("0.00"), T0);
        HttpResponse<String> insufficient = postJson(
                "/api/reservations/" + shortageReservation + "/issue", mutationBody("1.00"),
                storekeeperToken, "issue-insufficient-0001", Map.of());
        assertThat(insufficient.statusCode()).isEqualTo(409);
        assertThat(json(insufficient).get("code")).isEqualTo("INSUFFICIENT_STOCK");
        assertThat(auditsWithAction("spare_part.issued")).hasSize(2);
        assertThat(inventoryRepository.findReservationById(shortageReservation).orElseThrow().status())
                .isEqualTo("active");
        assertThat(idempotencyStore.allRecords().stream()
                .noneMatch(record -> record.idempotencyKey().equals("issue-insufficient-0001"))).isTrue();
        inventoryRepository.setSparePartQuantities(oilPartId,
                new BigDecimal("1.00"), new BigDecimal("1.00"),
                new BigDecimal("2.00"), new BigDecimal("0.00"), T0);
        assertInventoryInvariants();
    }

    @Test
    void returnValidatesRolesStatesQuantitiesAndSupportsReleasedToReturned() throws Exception {
        long orderId = seedOrder(911L, "accepted", technicianId, operatorId,
                EQUIPMENT_WORKSHOP_1, "workshop_1", "overheat");
        long reservationId = reserve(orderId, oilPartId, "2.00", "return-setup-reserve");
        HttpResponse<String> setupIssue = postJson(
                "/api/reservations/" + reservationId + "/issue", mutationBody("1.00"),
                storekeeperToken, "return-setup-issue", Map.of());
        assertThat(setupIssue.statusCode()).isEqualTo(200);
        String path = "/api/reservations/" + reservationId + "/return";

        assertThat(postJson(path, mutationBody("0.50"), null, "return-unauth-0001", Map.of()).statusCode())
                .isEqualTo(401);
        for (String forbiddenToken : List.of(operatorToken, technicianToken, supervisorToken)) {
            HttpResponse<String> forbidden = postJson(path, mutationBody("0.50"), forbiddenToken,
                    "return-forbid-0001", Map.of());
            assertThat(forbidden.statusCode()).isEqualTo(403);
            assertThat(json(forbidden).get("code")).isEqualTo("FORBIDDEN");
        }
        assertThat(postJson("/api/reservations/0/return", mutationBody("0.50"), storekeeperToken,
                "return-path-0001", Map.of()).statusCode()).isEqualTo(400);
        assertThat(postJson("/api/reservations/abc/return", mutationBody("0.50"), storekeeperToken,
                "return-path-0002", Map.of()).statusCode()).isEqualTo(400);
        assertThat(postJson("/api/reservations/99999/return", mutationBody("0.50"), storekeeperToken,
                "return-missing-0001", Map.of()).statusCode()).isEqualTo(404);
        HttpResponse<String> missingKey = postJson(path, mutationBody("0.50"), storekeeperToken, null, Map.of());
        assertThat(missingKey.statusCode()).isEqualTo(400);
        assertThat(json(missingKey).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        for (String invalidBody : List.of("{}", "{\"quantity\":\"0\"}", "{\"quantity\":\"-1\"}",
                "{\"quantity\":\"0.501\"}", "{\"quantity\":1}", "{\"quantity\":\"0.5\",\"extra\":1}")) {
            HttpResponse<String> invalid = postJson(path, invalidBody, storekeeperToken,
                    "return-invalid-0001", Map.of());
            assertThat(invalid.statusCode()).as(invalidBody).isEqualTo(400);
            assertThat(json(invalid).get("code")).as(invalidBody).isEqualTo("VALIDATION_ERROR");
        }
        assertThat(auditsWithAction("spare_part.returned")).isEmpty();
        assertThat(inventoryRepository.findSparePartById(oilPartId).orElseThrow().returnedQuantity())
                .isEqualByComparingTo("0.00");

        String firstBody = mutationBody("0.50");
        HttpResponse<String> firstReturn = postJson(path, firstBody, storekeeperToken,
                "return-key-0001", Map.of("X-Trace-Id", "trace-return-0001"));
        assertThat(firstReturn.statusCode()).isEqualTo(200);
        assertThat(firstReturn.headers().firstValue("Idempotent-Replay")).isEmpty();
        OpenApiSchemaValidator.validate("ReservationMutationResponse", firstReturn.body());
        Map<String, Object> firstBodyJson = json(firstReturn);
        Map<String, Object> firstReservation = map(firstBodyJson.get("reservation"));
        assertThat(firstReservation.get("issued_quantity")).isEqualTo("1.00");
        assertThat(firstReservation.get("returned_quantity")).isEqualTo("0.50");
        assertThat(firstReservation.get("released_quantity")).isEqualTo("0.00");
        assertThat(firstReservation.get("status")).isEqualTo("partially_issued");
        Map<String, Object> firstMovement = map(firstBodyJson.get("movement"));
        long firstMovementId = ((Number) firstMovement.get("id")).longValue();
        assertThat(firstMovement.get("type")).isEqualTo("return");
        assertThat(firstMovement.get("quantity")).isEqualTo("0.50");
        assertThat(((Number) firstMovement.get("work_order_id")).longValue()).isEqualTo(orderId);
        assertThat(((Number) firstMovement.get("reservation_id")).longValue()).isEqualTo(reservationId);
        assertThat(((Number) firstMovement.get("operator_id")).longValue()).isEqualTo(storekeeperId);
        Map<String, Object> firstPart = map(firstBodyJson.get("spare_part"));
        assertThat(firstPart.get("on_hand_quantity")).isEqualTo("2.50");
        assertThat(firstPart.get("reserved_quantity")).isEqualTo("1.00");
        assertThat(firstPart.get("available_quantity")).isEqualTo("1.50");
        assertThat(firstPart.get("issued_quantity")).isEqualTo("1.00");
        assertThat(firstPart.get("returned_quantity")).isEqualTo("0.50");

        List<AuditEntry> returnedAudits = auditsWithAction("spare_part.returned");
        assertThat(returnedAudits).hasSize(1);
        AuditEntry firstAudit = returnedAudits.getFirst();
        assertThat(firstAudit.actorId()).isEqualTo(storekeeperId);
        assertThat(firstAudit.actorRole()).isEqualTo("storekeeper");
        assertThat(firstAudit.objectType()).isEqualTo("work_order");
        assertThat(firstAudit.objectId()).isEqualTo(orderId);
        assertThat(firstAudit.traceId()).isEqualTo("trace-return-0001");
        assertThat(firstAudit.createdAt()).isEqualTo(T0);
        assertThat(firstAudit.before().keySet()).containsExactlyInAnyOrder(
                "on_hand_quantity", "reserved_quantity", "available_quantity",
                "issued_quantity", "returned_quantity", "reservation_status",
                "reservation_issued_quantity", "reservation_returned_quantity",
                "reservation_released_quantity");
        assertThat(firstAudit.before())
                .containsEntry("on_hand_quantity", new BigDecimal("2.00"))
                .containsEntry("reserved_quantity", new BigDecimal("1.00"))
                .containsEntry("available_quantity", new BigDecimal("1.00"))
                .containsEntry("reservation_status", "partially_issued")
                .containsEntry("reservation_issued_quantity", new BigDecimal("1.00"))
                .containsEntry("reservation_returned_quantity", new BigDecimal("0.00"))
                .containsEntry("reservation_released_quantity", new BigDecimal("0.00"))
                .containsEntry("returned_quantity", new BigDecimal("0.00"));
        assertThat(firstAudit.after().keySet()).containsExactlyInAnyOrder(
                "on_hand_quantity", "reserved_quantity", "available_quantity",
                "issued_quantity", "returned_quantity", "reservation_status",
                "reservation_issued_quantity", "reservation_returned_quantity",
                "reservation_released_quantity",
                "part_id", "reservation_id", "quantity", "movement_id");
        assertThat(firstAudit.after())
                .containsEntry("part_id", oilPartId)
                .containsEntry("reservation_id", reservationId)
                .containsEntry("quantity", new BigDecimal("0.50"))
                .containsEntry("movement_id", firstMovementId)
                .containsEntry("reservation_status", "partially_issued")
                .containsEntry("returned_quantity", new BigDecimal("0.50"))
                .containsEntry("reservation_issued_quantity", new BigDecimal("1.00"))
                .containsEntry("reservation_returned_quantity", new BigDecimal("0.50"))
                .containsEntry("reservation_released_quantity", new BigDecimal("0.00"))
                .containsEntry("on_hand_quantity", new BigDecimal("2.50"))
                .containsEntry("available_quantity", new BigDecimal("1.50"));

        HttpResponse<String> replay = postJson(path, "{ \"quantity\" : \"0.50\" }", storekeeperToken,
                "return-key-0001", Map.of());
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(replay)).isEqualTo(firstBodyJson);
        HttpResponse<String> conflict = postJson(path, mutationBody("0.25"), storekeeperToken,
                "return-key-0001", Map.of());
        assertThat(conflict.statusCode()).isEqualTo(409);
        assertThat(json(conflict).get("code")).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
        assertThat(auditsWithAction("spare_part.returned")).hasSize(1);
        HttpResponse<String> invalidReturnUtf8 = postBytes(path,
                jsonWithInvalidUtf8Byte("{\"quantity\":\"0.5", "\"}"),
                storekeeperToken, "return-key-0001", Map.of());
        assertThat(invalidReturnUtf8.statusCode()).isEqualTo(400);
        assertThat(json(invalidReturnUtf8).get("code")).isEqualTo("VALIDATION_ERROR");
        assertThat(auditsWithAction("spare_part.returned")).hasSize(1);
        assertThat(inventoryRepository.findSparePartById(oilPartId).orElseThrow().returnedQuantity())
                .isEqualByComparingTo("0.50");

        HttpResponse<String> overReturn = postJson(path, mutationBody("0.75"), storekeeperToken,
                "return-over-0001", Map.of());
        assertThat(overReturn.statusCode()).isEqualTo(409);
        assertThat(json(overReturn).get("code")).isEqualTo("RETURN_EXCEEDED");
        assertThat(idempotencyStore.allRecords().stream()
                .noneMatch(record -> record.idempotencyKey().equals("return-over-0001"))).isTrue();
        assertThat(auditsWithAction("spare_part.returned")).hasSize(1);

        HttpResponse<String> secondReturn = postJson(path, mutationBody("0.50"), storekeeperToken,
                "return-key-0002", Map.of());
        assertThat(secondReturn.statusCode()).isEqualTo(200);
        Map<String, Object> secondReservation = map(json(secondReturn).get("reservation"));
        assertThat(secondReservation.get("returned_quantity")).isEqualTo("1.00");
        assertThat(secondReservation.get("released_quantity")).isEqualTo("1.00");
        assertThat(secondReservation.get("status")).isEqualTo("returned");
        List<AuditEntry> twoReturns = auditsWithAction("spare_part.returned");
        assertThat(twoReturns).hasSize(2);
        AuditEntry secondReturnAudit = twoReturns.get(1);
        assertThat(secondReturnAudit.before())
                .containsEntry("reservation_released_quantity", new BigDecimal("0.00"));
        assertThat(secondReturnAudit.after())
                .containsEntry("reservation_released_quantity", new BigDecimal("1.00"));
        Map<String, Object> secondPart = map(json(secondReturn).get("spare_part"));
        assertThat(secondPart.get("on_hand_quantity")).isEqualTo("3.00");
        assertThat(secondPart.get("reserved_quantity")).isEqualTo("0.00");
        assertThat(secondPart.get("available_quantity")).isEqualTo("3.00");
        assertThat(secondPart.get("returned_quantity")).isEqualTo("1.00");
        HttpResponse<String> afterReturned = postJson(path, mutationBody("0.25"), storekeeperToken,
                "return-after-0001", Map.of());
        assertThat(afterReturned.statusCode()).isEqualTo(409);
        assertThat(json(afterReturned).get("code")).isEqualTo("RETURN_EXCEEDED");

        long order2 = seedOrder(912L, "accepted", technicianId, operatorId,
                EQUIPMENT_WORKSHOP_1, "workshop_1", "noise");
        long reservation2 = reserve(order2, oilPartId, "1.00", "return2-setup-reserve");
        assertThat(postJson("/api/reservations/" + reservation2 + "/issue", mutationBody("1.00"),
                storekeeperToken, "return2-setup-issue", Map.of()).statusCode()).isEqualTo(200);
        HttpResponse<String> partialOfIssued = postJson("/api/reservations/" + reservation2 + "/return",
                mutationBody("0.25"), storekeeperToken, "return2-partial-0001", Map.of());
        assertThat(partialOfIssued.statusCode()).isEqualTo(200);
        assertThat(map(json(partialOfIssued).get("reservation")).get("status")).isEqualTo("issued");
        assertThat(map(json(partialOfIssued).get("reservation")).get("returned_quantity")).isEqualTo("0.25");
        HttpResponse<String> fullOfIssued = postJson("/api/reservations/" + reservation2 + "/return",
                mutationBody("0.75"), storekeeperToken, "return2-full-0001", Map.of());
        assertThat(fullOfIssued.statusCode()).isEqualTo(200);
        assertThat(map(json(fullOfIssued).get("reservation")).get("status")).isEqualTo("returned");
        assertThat(map(json(fullOfIssued).get("reservation")).get("released_quantity")).isEqualTo("0.00");
        assertThat(map(json(fullOfIssued).get("spare_part")).get("on_hand_quantity")).isEqualTo("3.00");

        long activeOrder = seedOrder(913L, "accepted", technicianId, operatorId,
                EQUIPMENT_WORKSHOP_1, "workshop_1", "vibration");
        long activeReservation = reserve(activeOrder, oilPartId, "1.00", "return-active-reserve");
        HttpResponse<String> activeReturn = postJson("/api/reservations/" + activeReservation + "/return",
                mutationBody("0.50"), storekeeperToken, "return-active-0001", Map.of());
        assertThat(activeReturn.statusCode()).isEqualTo(409);
        assertThat(json(activeReturn).get("code")).isEqualTo("RETURN_EXCEEDED");
        assertThat(inventoryRepository.findReservationById(activeReservation).orElseThrow().status())
                .isEqualTo("active");

        long releasedOrder = seedOrder(914L, "accepted", technicianId, operatorId,
                EQUIPMENT_WORKSHOP_1, "workshop_1", "overheat");
        long releasedReservation = reserve(releasedOrder, oilPartId, "2.00", "return-released-reserve");
        assertThat(postJson("/api/reservations/" + releasedReservation + "/issue", mutationBody("1.00"),
                storekeeperToken, "return-released-issue", Map.of()).statusCode()).isEqualTo(200);
        HttpResponse<String> released = postJson("/api/reservations/" + releasedReservation + "/release",
                null, supervisorToken, "return-released-release", Map.of());
        assertThat(released.statusCode()).isEqualTo(200);
        assertThat(map(json(released).get("reservation")).get("status")).isEqualTo("released");
        HttpResponse<String> releasedReturn = postJson(
                "/api/reservations/" + releasedReservation + "/return", mutationBody("1.00"),
                storekeeperToken, "return-released-return", Map.of());
        assertThat(releasedReturn.statusCode()).isEqualTo(200);
        Map<String, Object> releasedReturnedReservation = map(json(releasedReturn).get("reservation"));
        assertThat(releasedReturnedReservation.get("status")).isEqualTo("returned");
        assertThat(releasedReturnedReservation.get("released_quantity")).isEqualTo("1.00");
        assertThat(releasedReturnedReservation.get("issued_quantity")).isEqualTo("1.00");
        assertThat(releasedReturnedReservation.get("returned_quantity")).isEqualTo("1.00");
        assertThat(auditsWithAction("spare_part.returned")).hasSize(5);
        assertInventoryInvariants();
    }

    @Test
    void releaseReleasesOnlyRemainingSupportsIdempotencyAndRejectsRepeatedOrWrongState() throws Exception {
        long orderId = seedOrder(921L, "accepted", technicianId, operatorId,
                EQUIPMENT_WORKSHOP_1, "workshop_1", "overheat");
        long reservationId = reserve(orderId, oilPartId, "2.00", "release-setup-reserve");
        String path = "/api/reservations/" + reservationId + "/release";

        assertThat(postJson(path, null, null, "release-unauth-0001", Map.of()).statusCode()).isEqualTo(401);
        for (String forbiddenToken : List.of(operatorToken, technicianToken, storekeeperToken)) {
            HttpResponse<String> forbidden = postJson(path, null, forbiddenToken, "release-forbid-0001", Map.of());
            assertThat(forbidden.statusCode()).isEqualTo(403);
            assertThat(json(forbidden).get("code")).isEqualTo("FORBIDDEN");
        }
        assertThat(postJson("/api/reservations/0/release", null, supervisorToken,
                "release-path-0001", Map.of()).statusCode()).isEqualTo(400);
        assertThat(postJson("/api/reservations/abc/release", null, supervisorToken,
                "release-path-0002", Map.of()).statusCode()).isEqualTo(400);
        assertThat(postJson("/api/reservations/99999/release", null, supervisorToken,
                "release-missing-0001", Map.of()).statusCode()).isEqualTo(404);
        HttpResponse<String> missingKey = postJson(path, null, supervisorToken, null, Map.of());
        assertThat(missingKey.statusCode()).isEqualTo(400);
        assertThat(json(missingKey).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        assertThat(auditsWithAction("spare_part.released")).isEmpty();
        assertThat(inventoryRepository.findSparePartById(oilPartId).orElseThrow().reservedQuantity())
                .isEqualByComparingTo("2.00");

        HttpResponse<String> released = postJson(path, null, supervisorToken,
                "release-key-0001", Map.of("X-Trace-Id", "trace-release-0001"));
        assertThat(released.statusCode()).isEqualTo(200);
        assertThat(released.headers().firstValue("Idempotent-Replay")).isEmpty();
        OpenApiSchemaValidator.validate("ReservationMutationResponse", released.body());
        Map<String, Object> releasedBody = json(released);
        assertThat(releasedBody.keySet()).containsExactlyInAnyOrder("reservation", "movement", "spare_part");
        assertThat(releasedBody.get("movement")).isNull();
        Map<String, Object> releasedReservation = map(releasedBody.get("reservation"));
        assertThat(releasedReservation.get("status")).isEqualTo("released");
        assertThat(releasedReservation.get("quantity")).isEqualTo("2.00");
        assertThat(releasedReservation.get("issued_quantity")).isEqualTo("0.00");
        assertThat(releasedReservation.get("released_quantity")).isEqualTo("2.00");
        assertThat(releasedReservation.get("returned_quantity")).isEqualTo("0.00");
        Map<String, Object> releasedPart = map(releasedBody.get("spare_part"));
        assertThat(releasedPart.get("on_hand_quantity")).isEqualTo("3.00");
        assertThat(releasedPart.get("reserved_quantity")).isEqualTo("0.00");
        assertThat(releasedPart.get("available_quantity")).isEqualTo("3.00");
        assertThat(releasedPart.get("issued_quantity")).isEqualTo("0.00");
        assertThat(releasedPart.get("returned_quantity")).isEqualTo("0.00");

        List<AuditEntry> releasedAudits = auditsWithAction("spare_part.released");
        assertThat(releasedAudits).hasSize(1);
        AuditEntry releaseAudit = releasedAudits.getFirst();
        assertThat(releaseAudit.actorId()).isEqualTo(supervisorId);
        assertThat(releaseAudit.actorRole()).isEqualTo("supervisor");
        assertThat(releaseAudit.objectType()).isEqualTo("work_order");
        assertThat(releaseAudit.objectId()).isEqualTo(orderId);
        assertThat(releaseAudit.traceId()).isEqualTo("trace-release-0001");
        assertThat(releaseAudit.createdAt()).isEqualTo(T0);
        assertThat(releaseAudit.before().keySet()).containsExactlyInAnyOrder(
                "on_hand_quantity", "reserved_quantity", "available_quantity",
                "issued_quantity", "returned_quantity", "reservation_status",
                "reservation_issued_quantity", "reservation_returned_quantity",
                "reservation_released_quantity");
        assertThat(releaseAudit.before())
                .containsEntry("on_hand_quantity", new BigDecimal("3.00"))
                .containsEntry("reserved_quantity", new BigDecimal("2.00"))
                .containsEntry("available_quantity", new BigDecimal("1.00"))
                .containsEntry("issued_quantity", new BigDecimal("0.00"))
                .containsEntry("returned_quantity", new BigDecimal("0.00"))
                .containsEntry("reservation_issued_quantity", new BigDecimal("0.00"))
                .containsEntry("reservation_returned_quantity", new BigDecimal("0.00"))
                .containsEntry("reservation_released_quantity", new BigDecimal("0.00"))
                .containsEntry("reservation_status", "active");
        assertThat(releaseAudit.after().keySet()).containsExactlyInAnyOrder(
                "on_hand_quantity", "reserved_quantity", "available_quantity",
                "issued_quantity", "returned_quantity", "reservation_status",
                "reservation_issued_quantity", "reservation_returned_quantity",
                "reservation_released_quantity",
                "part_id", "reservation_id", "quantity");
        assertThat(releaseAudit.after())
                .containsEntry("part_id", oilPartId)
                .containsEntry("reservation_id", reservationId)
                .containsEntry("quantity", new BigDecimal("2.00"))
                .containsEntry("reservation_issued_quantity", new BigDecimal("0.00"))
                .containsEntry("reservation_returned_quantity", new BigDecimal("0.00"))
                .containsEntry("reservation_released_quantity", new BigDecimal("2.00"))
                .containsEntry("reservation_status", "released")
                .containsEntry("on_hand_quantity", new BigDecimal("3.00"))
                .containsEntry("reserved_quantity", new BigDecimal("0.00"))
                .containsEntry("available_quantity", new BigDecimal("3.00"));

        HttpResponse<String> replay = postJson(path, null, supervisorToken, "release-key-0001", Map.of());
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(replay)).isEqualTo(releasedBody);
        assertThat(auditsWithAction("spare_part.released")).hasSize(1);

        HttpResponse<String> repeated = postJson(path, null, supervisorToken,
                "release-key-0002", Map.of());
        assertThat(repeated.statusCode()).isEqualTo(409);
        assertThat(json(repeated).get("code")).isEqualTo("INVALID_TRANSITION");
        assertThat(idempotencyStore.allRecords().stream()
                .noneMatch(record -> "release-key-0002".equals(record.idempotencyKey()))).isTrue();
        assertThat(auditsWithAction("spare_part.released")).hasSize(1);
        assertThat(inventoryRepository.findSparePartById(oilPartId).orElseThrow().reservedQuantity())
                .isEqualByComparingTo("0.00");

        long order2 = seedOrder(922L, "accepted", technicianId, operatorId,
                EQUIPMENT_WORKSHOP_1, "workshop_1", "noise");
        long reservation2 = reserve(order2, oilPartId, "1.00", "release2-setup-reserve");
        HttpResponse<String> pathConflict = postJson("/api/reservations/" + reservation2 + "/release",
                null, supervisorToken, "release-key-0001", Map.of());
        assertThat(pathConflict.statusCode()).isEqualTo(409);
        assertThat(json(pathConflict).get("code")).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");

        long partialOrder = seedOrder(923L, "accepted", technicianId, operatorId,
                EQUIPMENT_WORKSHOP_1, "workshop_1", "overheat");
        long partialReservation = reserve(partialOrder, oilPartId, "2.00", "release3-setup-reserve");
        assertThat(postJson("/api/reservations/" + partialReservation + "/issue", mutationBody("1.00"),
                storekeeperToken, "release3-setup-issue", Map.of()).statusCode()).isEqualTo(200);
        HttpResponse<String> partialRelease = postJson(
                "/api/reservations/" + partialReservation + "/release", null, supervisorToken,
                "release3-key-0001", Map.of());
        assertThat(partialRelease.statusCode()).isEqualTo(200);
        Map<String, Object> partialReservationBody = map(json(partialRelease).get("reservation"));
        assertThat(partialReservationBody.get("status")).isEqualTo("released");
        assertThat(partialReservationBody.get("issued_quantity")).isEqualTo("1.00");
        assertThat(partialReservationBody.get("released_quantity")).isEqualTo("1.00");
        Map<String, Object> partialPartBody = map(json(partialRelease).get("spare_part"));
        assertThat(partialPartBody.get("on_hand_quantity")).isEqualTo("2.00");
        assertThat(partialPartBody.get("reserved_quantity")).isEqualTo("1.00");
        assertThat(partialPartBody.get("available_quantity")).isEqualTo("1.00");
        assertThat(partialPartBody.get("issued_quantity")).isEqualTo("1.00");
        HttpResponse<String> repeatedPartial = postJson(
                "/api/reservations/" + partialReservation + "/release", null, supervisorToken,
                "release3-key-0002", Map.of());
        assertThat(repeatedPartial.statusCode()).isEqualTo(409);
        assertThat(auditsWithAction("spare_part.released")).hasSize(2);

        long issuedOrder = seedOrder(924L, "accepted", technicianId, operatorId,
                EQUIPMENT_WORKSHOP_1, "workshop_1", "vibration");
        long issuedReservation = reserve(issuedOrder, oilPartId, "1.00", "release4-setup-reserve");
        assertThat(postJson("/api/reservations/" + issuedReservation + "/issue", mutationBody("1.00"),
                storekeeperToken, "release4-setup-issue", Map.of()).statusCode()).isEqualTo(200);
        HttpResponse<String> issuedRelease = postJson(
                "/api/reservations/" + issuedReservation + "/release", null, supervisorToken,
                "release4-key-0001", Map.of());
        assertThat(issuedRelease.statusCode()).isEqualTo(409);
        assertThat(json(issuedRelease).get("code")).isEqualTo("INVALID_TRANSITION");
        assertThat(inventoryRepository.findReservationById(issuedReservation).orElseThrow().status())
                .isEqualTo("issued");
        assertInventoryInvariants();
    }

    @Test
    void concurrentIssueAndReturnRespectAtomicGuardsC03C05C16() throws Exception {
        long c03Order = seedOrder(931L, "accepted", technicianId, operatorId,
                EQUIPMENT_WORKSHOP_1, "workshop_1", "overheat");
        long c03Reservation = reserve(c03Order, oilPartId, "1.00", "c03-setup-reserve");
        String c03Path = "/api/reservations/" + c03Reservation + "/issue";
        List<HttpResponse<String>> c03Responses = runConcurrently(2, index ->
                () -> postJson(c03Path, mutationBody("1.00"), storekeeperToken,
                        "c03-issue-key-" + index, Map.of()));
        assertThat(c03Responses.stream().filter(response -> response.statusCode() == 200).count())
                .isEqualTo(1);
        List<HttpResponse<String>> c03Conflicts = c03Responses.stream()
                .filter(response -> response.statusCode() == 409).toList();
        assertThat(c03Conflicts).hasSize(1);
        assertThat(json(c03Conflicts.getFirst()).get("code")).isEqualTo("RESERVATION_EXCEEDED");
        assertThat(inventoryRepository.findSparePartById(oilPartId).orElseThrow().onHandQuantity())
                .isEqualByComparingTo("2.00");
        assertThat(inventoryRepository.findSparePartById(oilPartId).orElseThrow().reservedQuantity())
                .isEqualByComparingTo("0.00");
        assertThat(inventoryRepository.findSparePartById(oilPartId).orElseThrow().issuedQuantity())
                .isEqualByComparingTo("1.00");
        assertThat(inventoryRepository.findReservationById(c03Reservation).orElseThrow().status())
                .isEqualTo("issued");
        assertThat(inventoryRepository.allMovements().stream()
                .filter(movement -> "issue".equals(movement.type())).count()).isEqualTo(1);
        assertThat(auditsWithAction("spare_part.issued")).hasSize(1);

        long c05Order = seedOrder(932L, "accepted", technicianId, operatorId,
                EQUIPMENT_WORKSHOP_1, "workshop_1", "noise");
        long c05Reservation = reserve(c05Order, oilPartId, "1.00", "c05-setup-reserve");
        String c05Path = "/api/reservations/" + c05Reservation + "/issue";
        List<HttpResponse<String>> c05Responses = runConcurrently(10, index ->
                () -> postJson(c05Path, mutationBody("1.00"), storekeeperToken,
                        "c05-issue-key-" + index, Map.of()));
        assertThat(c05Responses.stream().filter(response -> response.statusCode() == 200).count())
                .isEqualTo(1);
        List<HttpResponse<String>> c05Conflicts = c05Responses.stream()
                .filter(response -> response.statusCode() == 409).toList();
        assertThat(c05Conflicts).hasSize(9);
        assertThat(c05Conflicts).allSatisfy(response ->
                assertThat(json(response).get("code")).isEqualTo("RESERVATION_EXCEEDED"));
        SparePartRecord c05Part = inventoryRepository.findSparePartById(oilPartId).orElseThrow();
        assertThat(c05Part.onHandQuantity()).isEqualByComparingTo("1.00");
        assertThat(c05Part.reservedQuantity()).isEqualByComparingTo("0.00");
        assertThat(c05Part.availableQuantity()).isEqualByComparingTo("1.00");
        assertThat(c05Part.issuedQuantity()).isEqualByComparingTo("2.00");
        assertThat(inventoryRepository.allMovements().stream()
                .filter(movement -> "issue".equals(movement.type())).count()).isEqualTo(2);
        assertThat(auditsWithAction("spare_part.issued")).hasSize(2);

        long c16Order = seedOrder(933L, "accepted", technicianId, operatorId,
                EQUIPMENT_WORKSHOP_1, "workshop_1", "overheat");
        long c16Reservation = reserve(c16Order, oilPartId, "1.00", "c16-setup-reserve");
        assertThat(postJson("/api/reservations/" + c16Reservation + "/issue", mutationBody("1.00"),
                storekeeperToken, "c16-setup-issue", Map.of()).statusCode()).isEqualTo(200);
        String c16Path = "/api/reservations/" + c16Reservation + "/return";
        List<HttpResponse<String>> c16Responses = runConcurrently(2, index ->
                () -> postJson(c16Path, mutationBody("1.00"), storekeeperToken,
                        "c16-return-key-" + index, Map.of()));
        assertThat(c16Responses.stream().filter(response -> response.statusCode() == 200).count())
                .isEqualTo(1);
        List<HttpResponse<String>> c16Conflicts = c16Responses.stream()
                .filter(response -> response.statusCode() == 409).toList();
        assertThat(c16Conflicts).hasSize(1);
        assertThat(json(c16Conflicts.getFirst()).get("code")).isEqualTo("RETURN_EXCEEDED");
        SparePartRecord c16Part = inventoryRepository.findSparePartById(oilPartId).orElseThrow();
        assertThat(c16Part.onHandQuantity()).isEqualByComparingTo("1.00");
        assertThat(c16Part.returnedQuantity()).isEqualByComparingTo("1.00");
        assertThat(c16Part.issuedQuantity()).isEqualByComparingTo("3.00");
        assertThat(c16Part.reservedQuantity()).isEqualByComparingTo("0.00");
        ReservationRecord c16ReservationAfter =
                inventoryRepository.findReservationById(c16Reservation).orElseThrow();
        assertThat(c16ReservationAfter.status()).isEqualTo("returned");
        assertThat(c16ReservationAfter.returnedQuantity()).isEqualByComparingTo("1.00");
        assertThat(inventoryRepository.allMovements().stream()
                .filter(movement -> "return".equals(movement.type())).count()).isEqualTo(1);
        assertThat(auditsWithAction("spare_part.returned")).hasSize(1);
        assertInventoryInvariants();
    }

    @Test
    void concurrentIssueAndReleaseAreMutuallyExclusiveC15() throws Exception {
        long orderId = seedOrder(941L, "accepted", technicianId, operatorId,
                EQUIPMENT_WORKSHOP_1, "workshop_1", "overheat");
        long reservationId = reserve(orderId, oilPartId, "2.00", "c15-setup-reserve");
        assertThat(postJson("/api/reservations/" + reservationId + "/issue", mutationBody("1.00"),
                storekeeperToken, "c15-setup-issue", Map.of()).statusCode()).isEqualTo(200);
        String issuePath = "/api/reservations/" + reservationId + "/issue";
        String releasePath = "/api/reservations/" + reservationId + "/release";
        List<HttpResponse<String>> responses = runConcurrently(2, index -> index == 0
                ? () -> postJson(issuePath, mutationBody("1.00"), storekeeperToken,
                        "c15-issue-key-0001", Map.of())
                : () -> postJson(releasePath, null, supervisorToken,
                        "c15-release-key-0001", Map.of()));
        HttpResponse<String> issueResponse = responses.getFirst();
        HttpResponse<String> releaseResponse = responses.get(1);
        assertThat(List.of(issueResponse.statusCode(), releaseResponse.statusCode()))
                .containsExactlyInAnyOrder(200, 409);
        assertThat(inventoryRepository.findSparePartById(oilPartId).orElseThrow().reservedQuantity())
                .isEqualByComparingTo("0.00");
        ReservationRecord reservation = inventoryRepository.findReservationById(reservationId).orElseThrow();
        assertThat(reservation.quantity()
                .subtract(reservation.issuedQuantity())
                .subtract(reservation.releasedQuantity())).isEqualByComparingTo("0.00");
        if (issueResponse.statusCode() == 200) {
            assertThat(json(releaseResponse).get("code")).isEqualTo("INVALID_TRANSITION");
            assertThat(reservation.status()).isEqualTo("issued");
            assertThat(reservation.issuedQuantity()).isEqualByComparingTo("2.00");
            assertThat(reservation.releasedQuantity()).isEqualByComparingTo("0.00");
            SparePartRecord part = inventoryRepository.findSparePartById(oilPartId).orElseThrow();
            assertThat(part.onHandQuantity()).isEqualByComparingTo("1.00");
            assertThat(part.issuedQuantity()).isEqualByComparingTo("2.00");
            assertThat(auditsWithAction("spare_part.issued")).hasSize(2);
            assertThat(auditsWithAction("spare_part.released")).isEmpty();
        } else {
            assertThat(json(issueResponse).get("code")).isEqualTo("RESERVATION_EXCEEDED");
            assertThat(reservation.status()).isEqualTo("released");
            assertThat(reservation.issuedQuantity()).isEqualByComparingTo("1.00");
            assertThat(reservation.releasedQuantity()).isEqualByComparingTo("1.00");
            SparePartRecord part = inventoryRepository.findSparePartById(oilPartId).orElseThrow();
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
        long partId = inventoryRepository.addSparePart("SP-BIG-001", "大数备件", "个",
                new BigDecimal("0.00"), new BigDecimal("2.00"), "CNY", new BigDecimal("1.00"), T0, T0);
        long orderId = seedOrder(951L, "accepted", technicianId, operatorId,
                EQUIPMENT_WORKSHOP_1, "workshop_1", "overheat");
        HttpResponse<String> receiveOne = postJson("/api/spare-parts/" + partId + "/receive",
                "{\"quantity\":\"1.00\"}", storekeeperToken, "big-receive-0001", Map.of());
        assertThat(receiveOne.statusCode()).isEqualTo(200);
        long reservationId = reserve(orderId, partId, "1.00", "big-reserve-0001");
        assertThat(postJson("/api/reservations/" + reservationId + "/issue",
                "{\"quantity\":\"1.00\"}", storekeeperToken, "big-issue-0001", Map.of())
                .statusCode()).isEqualTo(200);
        HttpResponse<String> receiveBig = postJson("/api/spare-parts/" + partId + "/receive",
                "{\"quantity\":\"9999999999.99\"}", storekeeperToken, "big-receive-0002", Map.of());
        assertThat(receiveBig.statusCode()).isEqualTo(200);
        assertThat(inventoryRepository.findSparePartById(partId).orElseThrow().onHandQuantity())
                .isEqualByComparingTo("9999999999.99");

        HttpResponse<String> cancelled = postJson("/api/work-orders/" + orderId + "/cancel",
                "{\"reason\":\"取消自动退库\"}", supervisorToken, "big-cancel-0001", Map.of());
        assertThat(cancelled.statusCode()).isEqualTo(200);
        SparePartRecord afterCancel = inventoryRepository.findSparePartById(partId).orElseThrow();
        assertThat(afterCancel.onHandQuantity()).isEqualByComparingTo("10000000000.99");
        assertThat(afterCancel.reservedQuantity()).isEqualByComparingTo("0.00");
        assertThat(afterCancel.availableQuantity()).isEqualByComparingTo("10000000000.99");
        assertThat(afterCancel.issuedQuantity()).isEqualByComparingTo("1.00");
        assertThat(afterCancel.returnedQuantity()).isEqualByComparingTo("1.00");
        assertThat(inventoryRepository.findReservationById(reservationId).orElseThrow().status())
                .isEqualTo("returned");

        HttpResponse<String> secondBig = postJson("/api/spare-parts/" + partId + "/receive",
                "{\"quantity\":\"9999999999.99\"}", storekeeperToken, "big-receive-0003", Map.of());
        assertThat(secondBig.statusCode()).isEqualTo(200);
        assertThat(inventoryRepository.findSparePartById(partId).orElseThrow().onHandQuantity())
                .isEqualByComparingTo("20000000000.98");
        assertInventoryInvariants();
    }

    @Test
    void receiveAtCumulativeUpperBoundarySucceedsAndOverflowReturnsStockLimitExceeded()
            throws Exception {
        BigDecimal max = new BigDecimal("999999999999999999.99");
        BigDecimal nearMax = max.subtract(new BigDecimal("0.01"));
        long partId = inventoryRepository.addSparePart("SP-LIMIT-001", "上限备件", "个",
                nearMax, new BigDecimal("0.00"), "CNY", new BigDecimal("1.00"), T0, T0);
        inventoryRepository.insertStockMovement(partId, null, null, "receive",
                nearMax, storekeeperId, "期初库存", T0.minusSeconds(3600));

        HttpResponse<String> atLimit = postJson("/api/spare-parts/" + partId + "/receive",
                "{\"quantity\":\"0.01\"}", storekeeperToken, "limit-receive-0001", Map.of());
        assertThat(atLimit.statusCode()).isEqualTo(200);
        assertThat(inventoryRepository.findSparePartById(partId).orElseThrow().onHandQuantity())
                .isEqualByComparingTo(max);
        long movementsAfterSuccess = inventoryRepository.countMovementsByPartId(partId);
        int auditsAfterSuccess = auditsWithAction("spare_part.received").size();

        HttpResponse<String> overflow = postJson("/api/spare-parts/" + partId + "/receive",
                "{\"quantity\":\"0.01\"}", storekeeperToken, "limit-receive-0002", Map.of());
        assertThat(overflow.statusCode()).isEqualTo(409);
        assertThat(json(overflow).get("code")).isEqualTo("STOCK_LIMIT_EXCEEDED");
        assertThat(json(overflow).get("message")).isEqualTo("库存累计数量超出上限");
        assertThat(inventoryRepository.findSparePartById(partId).orElseThrow().onHandQuantity())
                .isEqualByComparingTo(max);
        assertThat(inventoryRepository.countMovementsByPartId(partId)).isEqualTo(movementsAfterSuccess);
        assertThat(auditsWithAction("spare_part.received")).hasSize(auditsAfterSuccess);
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> "limit-receive-0002".equals(record.idempotencyKey()));
        assertInventoryInvariants();
    }

    @Test
    void reservationAuditsKeepStockFieldsAndPrefixedReservationFieldsSeparate() throws Exception {
        long partId = inventoryRepository.addSparePart("SP-AUD-001", "审计分离件", "个",
                new BigDecimal("3.00"), new BigDecimal("0.00"), "CNY", new BigDecimal("1.00"), T0, T0);
        inventoryRepository.insertStockMovement(partId, null, null, "receive",
                new BigDecimal("3.00"), storekeeperId, "期初库存", T0.minusSeconds(3600));
        long orderId = seedOrder(961L, "accepted", technicianId, operatorId,
                EQUIPMENT_WORKSHOP_1, "workshop_1", "overheat");
        long firstReservation = reserve(orderId, partId, "1.00", "audit-r1-reserve");
        assertThat(postJson("/api/reservations/" + firstReservation + "/issue",
                "{\"quantity\":\"1.00\"}", storekeeperToken, "audit-r1-issue", Map.of())
                .statusCode()).isEqualTo(200);
        long secondReservation = reserve(orderId, partId, "1.00", "audit-r2-reserve");
        assertThat(postJson("/api/reservations/" + secondReservation + "/issue",
                "{\"quantity\":\"1.00\"}", storekeeperToken, "audit-r2-issue", Map.of())
                .statusCode()).isEqualTo(200);

        List<AuditEntry> issueAudits = auditsWithAction("spare_part.issued");
        assertThat(issueAudits).hasSize(2);
        AuditEntry secondIssue = issueAudits.get(1);
        assertThat(secondIssue.before())
                .containsEntry("issued_quantity", new BigDecimal("1.00"))
                .containsEntry("reservation_issued_quantity", new BigDecimal("0.00"))
                .containsEntry("reservation_returned_quantity", new BigDecimal("0.00"))
                .containsEntry("reservation_released_quantity", new BigDecimal("0.00"))
                .containsEntry("reservation_status", "active")
                .containsEntry("on_hand_quantity", new BigDecimal("2.00"));
        assertThat(secondIssue.after())
                .containsEntry("issued_quantity", new BigDecimal("2.00"))
                .containsEntry("reservation_issued_quantity", new BigDecimal("1.00"))
                .containsEntry("reservation_returned_quantity", new BigDecimal("0.00"))
                .containsEntry("reservation_released_quantity", new BigDecimal("0.00"))
                .containsEntry("reservation_status", "issued")
                .containsEntry("on_hand_quantity", new BigDecimal("1.00"));
        assertThat(secondIssue.after()).doesNotContainKeys("released_quantity", "reservation_issued");

        assertThat(postJson("/api/reservations/" + secondReservation + "/return",
                "{\"quantity\":\"0.50\"}", storekeeperToken, "audit-r2-return", Map.of())
                .statusCode()).isEqualTo(200);
        AuditEntry returnAudit = auditsWithAction("spare_part.returned").getLast();
        assertThat(returnAudit.before())
                .containsEntry("issued_quantity", new BigDecimal("2.00"))
                .containsEntry("returned_quantity", new BigDecimal("0.00"))
                .containsEntry("reservation_issued_quantity", new BigDecimal("1.00"))
                .containsEntry("reservation_returned_quantity", new BigDecimal("0.00"))
                .containsEntry("reservation_released_quantity", new BigDecimal("0.00"));
        assertThat(returnAudit.after())
                .containsEntry("issued_quantity", new BigDecimal("2.00"))
                .containsEntry("returned_quantity", new BigDecimal("0.50"))
                .containsEntry("reservation_issued_quantity", new BigDecimal("1.00"))
                .containsEntry("reservation_returned_quantity", new BigDecimal("0.50"))
                .containsEntry("reservation_released_quantity", new BigDecimal("0.00"));

        long cancelOrder = seedOrder(962L, "accepted", technicianId, operatorId,
                EQUIPMENT_WORKSHOP_1, "workshop_1", "noise");
        long cancelReservation = reserve(cancelOrder, partId, "1.00", "audit-cancel-reserve");
        assertThat(postJson("/api/reservations/" + cancelReservation + "/issue",
                "{\"quantity\":\"0.50\"}", storekeeperToken, "audit-cancel-issue", Map.of())
                .statusCode()).isEqualTo(200);
        assertThat(postJson("/api/work-orders/" + cancelOrder + "/cancel",
                "{\"reason\":\"审计取消\"}", supervisorToken, "audit-cancel-0001", Map.of())
                .statusCode()).isEqualTo(200);
        AuditEntry releasedAudit = auditsWithAction("spare_part.released").getLast();
        assertThat(releasedAudit.after())
                .containsEntry("on_hand_quantity", new BigDecimal("1.00"))
                .containsEntry("reserved_quantity", new BigDecimal("0.00"))
                .containsEntry("issued_quantity", new BigDecimal("2.50"))
                .containsEntry("returned_quantity", new BigDecimal("0.50"))
                .containsEntry("reservation_issued_quantity", new BigDecimal("0.50"))
                .containsEntry("reservation_returned_quantity", new BigDecimal("0.00"))
                .containsEntry("reservation_released_quantity", new BigDecimal("0.50"))
                .containsEntry("reservation_status", "released");
        AuditEntry autoReturnAudit = auditsWithAction("spare_part.returned").getLast();
        assertThat(autoReturnAudit.after())
                .containsEntry("on_hand_quantity", new BigDecimal("1.50"))
                .containsEntry("reserved_quantity", new BigDecimal("0.00"))
                .containsEntry("issued_quantity", new BigDecimal("2.50"))
                .containsEntry("returned_quantity", new BigDecimal("1.00"))
                .containsEntry("reservation_issued_quantity", new BigDecimal("0.50"))
                .containsEntry("reservation_returned_quantity", new BigDecimal("0.50"))
                .containsEntry("reservation_released_quantity", new BigDecimal("0.50"))
                .containsEntry("reservation_status", "returned");
        assertInventoryInvariants();
    }

    @Test
    void releaseRejectsNonEmptyBodiesForNewAndCompletedKeysBeforeClaim() throws Exception {
        long orderId = seedOrder(971L, "accepted", technicianId, operatorId,
                EQUIPMENT_WORKSHOP_1, "workshop_1", "overheat");
        long reservationId = reserve(orderId, oilPartId, "1.00", "release-body-setup");
        String path = "/api/reservations/" + reservationId + "/release";
        List<String> invalidBodies = List.of(
                "{",
                "{\"a\":1,\"a\":2}",
                "{\"foo\":\"bar\"}",
                "   ");

        int claimsBefore = idempotencyStore.claimCalls();
        int index = 0;
        for (String invalidBody : invalidBodies) {
            HttpResponse<String> response = postJson(path, invalidBody, supervisorToken,
                    "release-body-new-" + (++index), Map.of());
            assertThat(response.statusCode()).as(invalidBody).isEqualTo(400);
            assertThat(json(response).get("code")).as(invalidBody).isEqualTo("VALIDATION_ERROR");
        }
        assertThat(idempotencyStore.claimCalls()).isEqualTo(claimsBefore);
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> record.idempotencyKey().startsWith("release-body-new-"));
        assertThat(inventoryRepository.findReservationById(reservationId).orElseThrow().status())
                .isEqualTo("active");
        assertThat(auditsWithAction("spare_part.released")).isEmpty();

        HttpResponse<String> released = postJson(path, null, supervisorToken,
                "release-body-success", Map.of());
        assertThat(released.statusCode()).isEqualTo(200);
        IdempotencyRecord completed = idempotencyStore.allRecords().stream()
                .filter(record -> "release-body-success".equals(record.idempotencyKey()))
                .findFirst().orElseThrow();
        int claimsAfterSuccess = idempotencyStore.claimCalls();
        int auditsAfterSuccess = auditsWithAction("spare_part.released").size();
        for (String invalidBody : invalidBodies) {
            HttpResponse<String> response = postJson(path, invalidBody, supervisorToken,
                    "release-body-success", Map.of());
            assertThat(response.statusCode()).as(invalidBody).isEqualTo(400);
            assertThat(json(response).get("code")).as(invalidBody).isEqualTo("VALIDATION_ERROR");
        }
        assertThat(idempotencyStore.claimCalls()).isEqualTo(claimsAfterSuccess);
        IdempotencyRecord unchanged = idempotencyStore.allRecords().stream()
                .filter(record -> "release-body-success".equals(record.idempotencyKey()))
                .findFirst().orElseThrow();
        assertThat(unchanged).isEqualTo(completed);
        assertThat(inventoryRepository.findReservationById(reservationId).orElseThrow().status())
                .isEqualTo("released");
        assertThat(inventoryRepository.findSparePartById(oilPartId).orElseThrow().reservedQuantity())
                .isEqualByComparingTo("0.00");
        assertThat(auditsWithAction("spare_part.released")).hasSize(auditsAfterSuccess);
        assertInventoryInvariants();
    }

    @Test
    void fixedSeedRandomOperationsPreserveInventoryInvariants() throws Exception {
        List<Long> acceptedOrders = new ArrayList<>();
        for (int index = 0; index < 16; index++) {
            acceptedOrders.add(seedOrder(1101L + index, "accepted", technicianId, operatorId,
                    EQUIPMENT_WORKSHOP_1, "workshop_1", "fault-" + index));
        }
        long reservedCloseOrder = seedOrder(1202L, "accepted", technicianId, operatorId,
                EQUIPMENT_WORKSHOP_1, "workshop_1", "fault-close-reserved");
        long seededReservation = reserve(reservedCloseOrder, oilPartId, "1.00", "random-setup-reserve");
        seedOrder(reservedCloseOrder, "pending_close", technicianId, operatorId,
                EQUIPMENT_WORKSHOP_1, "workshop_1", "fault-close-reserved");
        long emptyCloseOrder = seedOrder(1201L, "pending_close", technicianId, operatorId,
                EQUIPMENT_WORKSHOP_1, "workshop_1", "fault-close-empty");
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
        java.util.Collections.shuffle(operations, new Random(20261217L));
        Map<String, Integer> successes = new HashMap<>();
        operations.forEach(name -> successes.put(name, 0));

        for (int step = 0; step < operations.size(); step++) {
            String operation = operations.get(step);
            String keyPrefix = "random-" + operation + "-" + step;
            HttpResponse<String> response = null;
            switch (operation) {
                case "receive" -> {
                    long partId = partIds.get(randomPart(partIds, step));
                    int quantity = (step % 3) + 1;
                    response = postJson("/api/spare-parts/" + partId + "/receive",
                            "{\"quantity\":\"" + quantity + ".00\",\"note\":\"随机补货\"}",
                            storekeeperToken, keyPrefix, Map.of());
                }
                case "reserve" -> {
                    long orderId = acceptedOrders.get(step % acceptedOrders.size());
                    long partId = partIds.get((step / 2) % partIds.size());
                    int quantity = (step % 2) + 1;
                    response = postJson("/api/work-orders/" + orderId + "/reservations",
                            reservationBody(partId, quantity + ".00"),
                            technicianToken, keyPrefix, Map.of());
                }
                case "issue" -> {
                    List<ReservationRecord> issuable = inventoryRepository.allReservations().stream()
                            .filter(reservation -> ("active".equals(reservation.status())
                                    || "partially_issued".equals(reservation.status()))
                                    && reservation.quantity()
                                    .subtract(reservation.issuedQuantity())
                                    .subtract(reservation.releasedQuantity()).signum() > 0)
                            .toList();
                    if (!issuable.isEmpty()) {
                        ReservationRecord reservation = issuable.get(step % issuable.size());
                        BigDecimal remaining = reservation.quantity()
                                .subtract(reservation.issuedQuantity())
                                .subtract(reservation.releasedQuantity());
                        int maxWhole = Math.min(2, remaining.intValue());
                        int quantity = (step % Math.max(1, maxWhole)) + 1;
                        response = postJson("/api/reservations/" + reservation.id() + "/issue",
                                mutationBody(quantity + ".00"), storekeeperToken, keyPrefix, Map.of());
                    }
                }
                case "return" -> {
                    List<ReservationRecord> returnable = inventoryRepository.allReservations().stream()
                            .filter(reservation -> reservation.issuedQuantity()
                                    .subtract(reservation.returnedQuantity()).signum() > 0)
                            .toList();
                    if (!returnable.isEmpty()) {
                        ReservationRecord reservation = returnable.get(step % returnable.size());
                        BigDecimal unreturned = reservation.issuedQuantity()
                                .subtract(reservation.returnedQuantity());
                        int maxWhole = Math.min(2, unreturned.intValue());
                        int quantity = (step % Math.max(1, maxWhole)) + 1;
                        response = postJson("/api/reservations/" + reservation.id() + "/return",
                                mutationBody(quantity + ".00"), storekeeperToken, keyPrefix, Map.of());
                    }
                }
                case "release" -> {
                    List<ReservationRecord> releasable = inventoryRepository.allReservations().stream()
                            .filter(reservation -> "active".equals(reservation.status())
                                    || "partially_issued".equals(reservation.status()))
                            .filter(reservation -> reservation.quantity()
                                    .subtract(reservation.issuedQuantity())
                                    .subtract(reservation.releasedQuantity()).signum() > 0)
                            .toList();
                    if (!releasable.isEmpty()) {
                        ReservationRecord reservation = releasable.get(step % releasable.size());
                        response = postJson("/api/reservations/" + reservation.id() + "/release",
                                null, supervisorToken, keyPrefix, Map.of());
                    }
                }
                case "cancel" -> {
                    long orderId = acceptedOrders.get(step % acceptedOrders.size());
                    response = postJson("/api/work-orders/" + orderId + "/cancel",
                            "{\"reason\":\"随机取消\"}", supervisorToken, keyPrefix, Map.of());
                }
                case "close" -> {
                    long orderId = pendingCloseOrders.get(step % pendingCloseOrders.size());
                    response = postJson("/api/work-orders/" + orderId + "/close",
                            null, supervisorToken, keyPrefix, Map.of());
                }
                default -> throw new IllegalStateException("unexpected operation " + operation);
            }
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
        assertThat(inventoryRepository.findReservationById(seededReservation).orElseThrow().status())
                .isIn("active", "partially_issued", "issued", "released", "returned");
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
            assertThat(part.onHandQuantity()).isGreaterThanOrEqualTo(BigDecimal.ZERO);
            assertThat(part.reservedQuantity()).isGreaterThanOrEqualTo(BigDecimal.ZERO);
            assertThat(part.availableQuantity()).isEqualByComparingTo(
                    part.onHandQuantity().subtract(part.reservedQuantity()));
            assertThat(part.onHandQuantity().subtract(part.reservedQuantity()))
                    .isGreaterThanOrEqualTo(BigDecimal.ZERO);
        }
        for (ReservationRecord reservation : reservations) {
            List<StockMovementRecord> reservationMovements = movements.stream()
                    .filter(movement -> movement.reservationId() != null
                            && movement.reservationId() == reservation.id())
                    .toList();
            BigDecimal sumIssue = sumMovementTypes(reservationMovements, "issue");
            BigDecimal sumReturn = sumMovementTypes(reservationMovements, "return");
            assertThat(reservation.issuedQuantity()).as("reservation %d issued vs issue movements",
                    reservation.id()).isEqualByComparingTo(sumIssue);
            assertThat(reservation.returnedQuantity()).as("reservation %d returned vs return movements",
                    reservation.id()).isEqualByComparingTo(sumReturn);
            assertThat(reservation.issuedQuantity()).isGreaterThanOrEqualTo(BigDecimal.ZERO);
            assertThat(reservation.releasedQuantity()).isGreaterThanOrEqualTo(BigDecimal.ZERO);
            assertThat(reservation.returnedQuantity()).isGreaterThanOrEqualTo(BigDecimal.ZERO);
            assertThat(reservation.returnedQuantity()).isLessThanOrEqualTo(reservation.issuedQuantity());
            assertThat(reservation.issuedQuantity().add(reservation.releasedQuantity()))
                    .isLessThanOrEqualTo(reservation.quantity());
            BigDecimal remaining = reservation.quantity()
                    .subtract(reservation.issuedQuantity())
                    .subtract(reservation.releasedQuantity());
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
                    assertThat(reservation.returnedQuantity())
                            .isEqualByComparingTo(reservation.issuedQuantity());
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
                assertThat(movement.reservationId()).as("issue/return movement must reference reservation")
                        .isNotNull();
                assertThat(reservations.stream().anyMatch(reservation ->
                        reservation.id() == movement.reservationId()
                                && reservation.partId() == movement.partId())).isTrue();
            }
        }
    }

    private long reserve(long orderId, long partId, String quantity, String idempotencyKey) throws Exception {
        HttpResponse<String> response = postJson("/api/work-orders/" + orderId + "/reservations",
                reservationBody(partId, quantity), technicianToken, idempotencyKey, Map.of());
        assertThat(response.statusCode()).isEqualTo(201);
        return ((Number) json(response).get("id")).longValue();
    }

    private static String mutationBody(String quantity) {
        return "{\"quantity\":\"" + quantity + "\"}";
    }

    private List<HttpResponse<String>> runConcurrently(int count,
            java.util.function.IntFunction<Callable<HttpResponse<String>>> taskFactory) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(count);
        try {
            CountDownLatch ready = new CountDownLatch(count);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<HttpResponse<String>>> futures = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                Callable<HttpResponse<String>> action = taskFactory.apply(i);
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await(5, TimeUnit.SECONDS);
                    return action.call();
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<HttpResponse<String>> responses = new ArrayList<>();
            for (Future<HttpResponse<String>> future : futures) {
                responses.add(future.get(30, TimeUnit.SECONDS));
            }
            return responses;
        } finally {
            pool.shutdownNow();
        }
    }

    private long seedOrder(long id, String status, Long assignedTo, Long reporterId,
                           long equipmentId, String workshop, String faultTypeCode) {
        workOrderRepository.seedExistingOrder(new WorkOrderRecord(
                id, "WO-20261217-" + String.format("%04d", id), equipmentId, "air_compressor",
                "A", "manual_report", faultTypeCode, null, "urgent", status,
                "CP 工单", "种子工单", false, reporterId, T0));
        Long assignedBy = assignedTo == null ? null : supervisorId;
        workOrderRepository.seedActionState(
                id, assignedTo, assignedBy,
                assignedTo == null ? null : T0,
                "accepted".equals(status) || "in_progress".equals(status)
                        || "paused".equals(status) || "returned".equals(status) ? T0 : null,
                T0);
        inventoryRepository.addWorkOrderScope(id, assignedTo, reporterId, equipmentId, workshop);
        boolean hasHistory = workOrderRepository.statusHistory().stream()
                .anyMatch(entry -> entry.workOrderId() == id);
        if (!hasHistory) {
            workOrderRepository.insertInitialStatusHistory(id, status, reporterId, T0);
        }
        return id;
    }

    private EquipmentRecord equipment(long id, String assetCode, String workshop, String criticality) {
        return new EquipmentRecord(
                id, assetCode, "空压机 " + assetCode, "air_compressor", workshop, "站房",
                criticality, "running", LocalDate.of(2024, 1, 15), T0, T0);
    }

    private String reservationBody(long partId, String quantity) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("part_id", partId);
        body.put("quantity", quantity);
        return jsonMapper.writeValueAsString(body);
    }

    private void assertInventoryInvariants() {
        List<ReservationRecord> reservations = inventoryRepository.allReservations();
        List<StockMovementRecord> movements = inventoryRepository.allMovements();
        for (SparePartRecord part : inventoryRepository.findSpareParts(1, 100)) {
            List<StockMovementRecord> partMovements = movements.stream()
                    .filter(movement -> movement.partId() == part.id())
                    .toList();
            BigDecimal sumReceive = sumMovementTypes(partMovements, "receive");
            BigDecimal sumIssue = sumMovementTypes(partMovements, "issue");
            BigDecimal sumReturn = sumMovementTypes(partMovements, "return");
            BigDecimal reservedRemaining = reservations.stream()
                    .filter(reservation -> reservation.partId() == part.id()
                            && ("active".equals(reservation.status())
                                    || "partially_issued".equals(reservation.status())))
                    .map(reservation -> reservation.quantity()
                            .subtract(reservation.issuedQuantity())
                            .subtract(reservation.releasedQuantity()))
                    .reduce(new BigDecimal("0.00"), BigDecimal::add);
            assertThat(part.onHandQuantity()).isEqualByComparingTo(
                    sumReceive.subtract(sumIssue).add(sumReturn));
            assertThat(part.issuedQuantity()).isEqualByComparingTo(sumIssue);
            assertThat(part.returnedQuantity()).isEqualByComparingTo(sumReturn);
            assertThat(part.reservedQuantity()).isEqualByComparingTo(reservedRemaining);
            assertThat(part.availableQuantity()).isEqualByComparingTo(
                    part.onHandQuantity().subtract(part.reservedQuantity()));
            assertThat(part.onHandQuantity().subtract(part.reservedQuantity()))
                    .isGreaterThanOrEqualTo(new BigDecimal("0.00"));
            assertThat(part.onHandQuantity()).isGreaterThanOrEqualTo(new BigDecimal("0.00"));
            assertThat(part.reservedQuantity()).isGreaterThanOrEqualTo(new BigDecimal("0.00"));
            assertThat(part.issuedQuantity()).isGreaterThanOrEqualTo(new BigDecimal("0.00"));
            assertThat(part.returnedQuantity()).isGreaterThanOrEqualTo(new BigDecimal("0.00"));
            assertThat(part.returnedQuantity()).isLessThanOrEqualTo(part.issuedQuantity());
        }
        for (ReservationRecord reservation : reservations) {
            assertThat(reservation.quantity()).isGreaterThan(new BigDecimal("0.00"));
            assertThat(reservation.issuedQuantity()).isGreaterThanOrEqualTo(new BigDecimal("0.00"));
            assertThat(reservation.releasedQuantity()).isGreaterThanOrEqualTo(new BigDecimal("0.00"));
            assertThat(reservation.returnedQuantity()).isGreaterThanOrEqualTo(new BigDecimal("0.00"));
            assertThat(reservation.returnedQuantity())
                    .isLessThanOrEqualTo(reservation.issuedQuantity());
            assertThat(reservation.issuedQuantity().add(reservation.releasedQuantity()))
                    .isLessThanOrEqualTo(reservation.quantity());
            if ("released".equals(reservation.status())) {
                assertThat(reservation.quantity()
                        .subtract(reservation.issuedQuantity())
                        .subtract(reservation.releasedQuantity()))
                        .isEqualByComparingTo("0.00");
            }
            BigDecimal remaining = reservation.quantity()
                    .subtract(reservation.issuedQuantity())
                    .subtract(reservation.releasedQuantity());
            if ("issued".equals(reservation.status())
                    || "released".equals(reservation.status())
                    || "returned".equals(reservation.status())) {
                assertThat(remaining).as("terminal reservation %d remaining", reservation.id())
                        .isEqualByComparingTo("0.00");
            }
            if ("returned".equals(reservation.status())) {
                assertThat(reservation.returnedQuantity())
                        .as("returned reservation %d returned==issued", reservation.id())
                        .isEqualByComparingTo(reservation.issuedQuantity());
            }
        }
    }

    private static BigDecimal sumMovementTypes(List<StockMovementRecord> movements, String type) {
        return movements.stream()
                .filter(movement -> type.equals(movement.type()))
                .map(StockMovementRecord::quantity)
                .reduce(new BigDecimal("0.00"), BigDecimal::add);
    }

    private List<AuditEntry> auditsWithAction(String action) {
        return auditRecorder.entries().stream()
                .filter(entry -> entry.action().equals(action))
                .toList();
    }

    private String token(long userId, String username, Role role, String workshop) {
        return jwtTokenService.issue(userId, username, role.code(), workshop).value();
    }

    private HttpResponse<String> get(String path, String bearerToken) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(
                URI.create("http://localhost:" + port + path)).GET();
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postJson(String path, String body, String bearerToken,
                                          String idempotencyKey, Map<String, String> headers) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(
                URI.create("http://localhost:" + port + path));
        if (body == null) {
            builder.POST(HttpRequest.BodyPublishers.noBody());
        } else {
            builder.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body));
        }
        if (idempotencyKey != null) {
            builder.header("Idempotency-Key", idempotencyKey);
        }
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        headers.forEach(builder::header);
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postBytes(String path, byte[] body, String bearerToken,
                                           String idempotencyKey, Map<String, String> headers) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        if (idempotencyKey != null) {
            builder.header("Idempotency-Key", idempotencyKey);
        }
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        headers.forEach(builder::header);
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static byte[] jsonWithInvalidUtf8Byte(String prefix, String suffix) {
        byte[] prefixBytes = prefix.getBytes(StandardCharsets.UTF_8);
        byte[] suffixBytes = suffix.getBytes(StandardCharsets.UTF_8);
        byte[] result = Arrays.copyOf(prefixBytes, prefixBytes.length + 1 + suffixBytes.length);
        result[prefixBytes.length] = (byte) 0xFF;
        System.arraycopy(suffixBytes, 0, result, prefixBytes.length + 1, suffixBytes.length);
        return result;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> json(HttpResponse<String> response) {
        return jsonMapper.readValue(response.body(), Map.class);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> map(Object value) {
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> mapList(Object value) {
        return (List<Map<String, Object>>) value;
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TestConfig {

        @Bean
        @Primary
        MutableClock mutableClock() {
            return new MutableClock(T0, ZoneOffset.UTC);
        }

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
        InMemoryWorkOrderRepository inMemoryWorkOrderRepository() {
            return new InMemoryWorkOrderRepository();
        }

        @Bean
        @Primary
        InMemoryIntakeRepository inMemoryIntakeRepository() {
            return new InMemoryIntakeRepository();
        }

        @Bean
        @Primary
        InMemoryDowntimeRepository inMemoryDowntimeRepository(
                InMemoryWorkOrderRepository workOrderRepository,
                InMemoryCatalogRepository catalogRepository) {
            return new InMemoryDowntimeRepository(workOrderRepository, catalogRepository);
        }

        @Bean
        @Primary
        InMemoryPermitRepository inMemoryPermitRepository(InMemoryWorkOrderRepository workOrderRepository,
                                                          InMemoryCatalogRepository catalogRepository) {
            return new InMemoryPermitRepository(workOrderRepository, catalogRepository);
        }

        @Bean
        @Primary
        InMemoryRepairRepository inMemoryRepairRepository() {
            return new InMemoryRepairRepository();
        }

        @Bean
        @Primary
        InMemoryInventoryRepository inMemoryInventoryRepository() {
            return new InMemoryInventoryRepository();
        }

        @Bean
        @Primary
        RecordingAuditRecorder recordingAuditRecorder() {
            return new RecordingAuditRecorder();
        }

        @Bean
        @Primary
        InMemoryIdempotencyStore inMemoryIdempotencyStore() {
            return new InMemoryIdempotencyStore();
        }

        @Bean
        @Primary
        TestTransactionRunner testTransactionRunner(InMemoryInventoryRepository inventoryRepository,
                                                    RecordingAuditRecorder auditRecorder) {
            return new TestTransactionRunner(inventoryRepository, auditRecorder);
        }
    }
}
