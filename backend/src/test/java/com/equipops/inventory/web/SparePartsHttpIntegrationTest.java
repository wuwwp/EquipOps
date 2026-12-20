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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
        InMemoryDowntimeRepository inMemoryDowntimeRepository() {
            return new InMemoryDowntimeRepository();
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
