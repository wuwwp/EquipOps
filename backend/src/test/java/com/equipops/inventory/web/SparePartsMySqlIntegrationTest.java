package com.equipops.inventory.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import com.equipops.bootstrap.DatabaseSeeder;
import com.equipops.inventory.InventoryActor;
import com.equipops.inventory.InventoryService;
import com.equipops.shared.canonical.HashService;
import com.equipops.shared.idempotency.CommandResult;
import com.equipops.shared.idempotency.IdempotencyClaimRequest;
import com.equipops.shared.idempotency.IdempotencyClaimResult;
import com.equipops.shared.idempotency.IdempotencyConstants;
import com.equipops.shared.idempotency.IdempotencyRecord;
import com.equipops.shared.idempotency.IdempotencyRequest;
import com.equipops.shared.idempotency.IdempotencyResult;
import com.equipops.shared.idempotency.IdempotencyStore;
import com.equipops.shared.idempotency.IdempotentCommandExecutor;
import com.equipops.shared.idempotency.JdbcIdempotencyStore;
import com.equipops.shared.idempotency.SpringIdempotencyTransactionRunner;
import com.equipops.shared.security.JwtTokenService;
import com.equipops.shared.security.Role;
import com.equipops.shared.web.ApiException;
import com.equipops.testsupport.MutableClock;

import tools.jackson.databind.json.JsonMapper;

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
class SparePartsMySqlIntegrationTest {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");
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

    private final HttpClient httpClient = HttpClient.newHttpClient();

    @Autowired
    private MutableClock clock;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private JwtTokenService jwtTokenService;

    @Autowired
    private JsonMapper jsonMapper;

    @Autowired
    private InventoryService inventoryService;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @BeforeEach
    void resetDatabaseAndClock() throws Exception {
        clock.setInstant(T0);
        cleanupBusinessRows();
        DatabaseSeeder.seed(dataSource, PASSWORD);
    }

    @Test
    void openingSeedAndReadEndpointsUseMysqlRowsWithRoleProjections() throws Exception {
        DatabaseSeeder.seed(dataSource, PASSWORD);
        DatabaseSeeder.seed(dataSource, PASSWORD);
        long operatorId = userId("operator1");
        long technicianId = userId("technician1");
        long supervisorId = userId("supervisor1");
        long storekeeperId = userId("storekeeper1");
        long oilId = partId("SP-OIL-001");
        long filterId = partId("SP-FILTER-001");
        String operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        String technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        String supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        String storekeeperToken = token(storekeeperId, "storekeeper1", Role.STOREKEEPER, null);

        assertThat(countWhere("stock_movement", "1 = 1")).isEqualTo(1);
        assertThat(countWhere("audit_log", "action = 'spare_part.received'")).isEqualTo(1);
        Map<String, Object> openingMovement = jdbcTemplate.queryForMap(
                "select m.*, p.part_code from stock_movement m "
                        + "join spare_part p on p.id = m.part_id");
        long openingMovementId = ((Number) openingMovement.get("id")).longValue();
        assertThat(openingMovement.get("part_code")).isEqualTo("SP-OIL-001");
        assertThat(openingMovement.get("work_order_id")).isNull();
        assertThat(openingMovement.get("reservation_id")).isNull();
        assertThat(openingMovement.get("type")).isEqualTo("receive");
        assertThat((BigDecimal) openingMovement.get("quantity")).isEqualByComparingTo("3.00");
        assertThat(((Number) openingMovement.get("operator_id")).longValue()).isEqualTo(storekeeperId);
        assertThat(openingMovement.get("note")).isEqualTo("期初库存");
        assertThat(countWhere("stock_movement", "part_id = " + filterId)).isZero();
        Map<String, Object> openingAudit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'spare_part.received'");
        assertThat(((Number) openingAudit.get("actor_id")).longValue()).isEqualTo(storekeeperId);
        assertThat(openingAudit.get("actor_role")).isEqualTo("storekeeper");
        assertThat(openingAudit.get("object_type")).isEqualTo("spare_part");
        assertThat(((Number) openingAudit.get("object_id")).longValue()).isEqualTo(oilId);
        Map<String, Object> openingAfter = parseJson(openingAudit.get("after"));
        assertThat(((Number) openingAfter.get("part_id")).longValue()).isEqualTo(oilId);
        assertThat(((Number) openingAfter.get("movement_id")).longValue()).isEqualTo(openingMovementId);
        assertThat(openingAfter)
                .containsEntry("quantity", "3.00")
                .containsEntry("note", "期初库存")
                .containsEntry("on_hand_quantity", "3.00")
                .containsEntry("reserved_quantity", "0.00")
                .containsEntry("available_quantity", "3.00");
        Map<String, Object> oilPart = jdbcTemplate.queryForMap(
                "select * from spare_part where id = ?", oilId);
        assertThat((BigDecimal) oilPart.get("on_hand_quantity")).isEqualByComparingTo("3.00");
        assertThat((BigDecimal) oilPart.get("reserved_quantity")).isEqualByComparingTo("0.00");
        assertThat((BigDecimal) oilPart.get("available_quantity")).isEqualByComparingTo("3.00");
        Map<String, Object> filterPart = jdbcTemplate.queryForMap(
                "select * from spare_part where id = ?", filterId);
        assertThat((BigDecimal) filterPart.get("on_hand_quantity")).isEqualByComparingTo("0.00");
        assertThat((BigDecimal) filterPart.get("available_quantity")).isEqualByComparingTo("0.00");
        assertInventoryInvariants();

        assertThat(get("/api/spare-parts", null).statusCode()).isEqualTo(401);
        HttpResponse<String> operatorList = get("/api/spare-parts", operatorToken);
        assertThat(operatorList.statusCode()).isEqualTo(403);
        assertThat(json(operatorList).get("code")).isEqualTo("FORBIDDEN");

        HttpResponse<String> technicianList = get("/api/spare-parts", technicianToken);
        assertThat(technicianList.statusCode()).isEqualTo(200);
        Map<String, Object> technicianBody = json(technicianList);
        assertThat(((Number) technicianBody.get("total")).intValue()).isEqualTo(2);
        assertThat(((Number) technicianBody.get("page")).intValue()).isEqualTo(1);
        assertThat(((Number) technicianBody.get("size")).intValue()).isEqualTo(20);
        List<Map<String, Object>> technicianItems = mapList(technicianBody.get("items"));
        assertThat(technicianItems).hasSize(2);
        assertThat(technicianItems).allSatisfy(item -> assertThat(item.keySet()).containsExactlyInAnyOrder(
                "id", "part_code", "name", "unit", "available_quantity"));
        assertThat(technicianItems).anySatisfy(item -> {
            assertThat(item.get("part_code")).isEqualTo("SP-OIL-001");
            assertThat(item.get("available_quantity")).isEqualTo("3.00");
        });
        assertThat(technicianItems).anySatisfy(item -> {
            assertThat(item.get("part_code")).isEqualTo("SP-FILTER-001");
            assertThat(item.get("available_quantity")).isEqualTo("0.00");
        });

        HttpResponse<String> supervisorList = get("/api/spare-parts?page=1&size=1", supervisorToken);
        assertThat(supervisorList.statusCode()).isEqualTo(200);
        Map<String, Object> supervisorBody = json(supervisorList);
        assertThat(((Number) supervisorBody.get("page")).intValue()).isEqualTo(1);
        assertThat(((Number) supervisorBody.get("size")).intValue()).isEqualTo(1);
        assertThat(((Number) supervisorBody.get("total")).intValue()).isEqualTo(2);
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

        HttpResponse<String> allSupervisor = get("/api/spare-parts", supervisorToken);
        assertThat(allSupervisor.statusCode()).isEqualTo(200);
        List<Map<String, Object>> allItems = mapList(json(allSupervisor).get("items"));
        assertThat(allItems).anySatisfy(item -> {
            assertThat(((Number) item.get("id")).longValue()).isEqualTo(oilId);
            assertThat(item.get("part_code")).isEqualTo("SP-OIL-001");
            assertThat(item.get("name")).isEqualTo("空压机油");
            assertThat(item.get("specification")).isEqualTo("20L/桶");
            assertThat(item.get("unit")).isEqualTo("桶");
            assertThat(item.get("warehouse")).isEqualTo("备件库");
            assertThat(item.get("on_hand_quantity")).isEqualTo("3.00");
            assertThat(item.get("reserved_quantity")).isEqualTo("0.00");
            assertThat(item.get("available_quantity")).isEqualTo("3.00");
            assertThat(item.get("issued_quantity")).isEqualTo("0.00");
            assertThat(item.get("returned_quantity")).isEqualTo("0.00");
            assertThat(item.get("safety_stock")).isEqualTo("2.00");
            assertThat(item.get("currency")).isEqualTo("CNY");
            assertThat(item.get("unit_price")).isEqualTo("320.00");
        });
        HttpResponse<String> storekeeperList = get("/api/spare-parts", storekeeperToken);
        assertThat(storekeeperList.statusCode()).isEqualTo(200);
        assertThat(mapList(json(storekeeperList).get("items"))).allSatisfy(item ->
                assertThat(item.keySet()).contains("unit_price", "currency"));

        for (String invalidQuery : List.of("page=0", "size=0", "size=101", "page=abc")) {
            HttpResponse<String> invalid = get("/api/spare-parts?" + invalidQuery, supervisorToken);
            assertThat(invalid.statusCode()).as(invalidQuery).isEqualTo(400);
            assertThat(json(invalid).get("code")).isEqualTo("VALIDATION_ERROR");
        }

        assertThat(get("/api/spare-parts/" + oilId + "/movements", null).statusCode()).isEqualTo(401);
        assertThat(get("/api/spare-parts/" + oilId + "/movements", technicianToken).statusCode()).isEqualTo(403);
        assertThat(get("/api/spare-parts/" + oilId + "/movements", operatorToken).statusCode()).isEqualTo(403);
        HttpResponse<String> missingMovements = get("/api/spare-parts/99999/movements", supervisorToken);
        assertThat(missingMovements.statusCode()).isEqualTo(404);
        assertThat(json(missingMovements).get("code")).isEqualTo("NOT_FOUND");
        assertThat(get("/api/spare-parts/0/movements", supervisorToken).statusCode()).isEqualTo(400);
        assertThat(get("/api/spare-parts/abc/movements", supervisorToken).statusCode()).isEqualTo(400);
        assertThat(get("/api/spare-parts/" + oilId + "/movements?size=101", supervisorToken)
                .statusCode()).isEqualTo(400);

        HttpResponse<String> movements = get("/api/spare-parts/" + oilId + "/movements", supervisorToken);
        assertThat(movements.statusCode()).isEqualTo(200);
        Map<String, Object> movementsBody = json(movements);
        assertThat(movementsBody.keySet()).containsExactlyInAnyOrder("items", "page", "size", "total");
        assertThat(((Number) movementsBody.get("total")).intValue()).isEqualTo(1);
        List<Map<String, Object>> movementItems = mapList(movementsBody.get("items"));
        assertThat(movementItems).hasSize(1);
        Map<String, Object> movementItem = movementItems.getFirst();
        assertThat(movementItem.keySet()).containsExactlyInAnyOrder(
                "id", "part_id", "work_order_id", "reservation_id", "type",
                "quantity", "operator_id", "note", "created_at");
        assertThat(((Number) movementItem.get("id")).longValue()).isEqualTo(openingMovementId);
        assertThat(((Number) movementItem.get("part_id")).longValue()).isEqualTo(oilId);
        assertThat(movementItem.get("work_order_id")).isNull();
        assertThat(movementItem.get("reservation_id")).isNull();
        assertThat(movementItem.get("type")).isEqualTo("receive");
        assertThat(movementItem.get("quantity")).isEqualTo("3.00");
        assertThat(((Number) movementItem.get("operator_id")).longValue()).isEqualTo(storekeeperId);
        assertThat(movementItem.get("note")).isEqualTo("期初库存");
        assertThat(movementItem.get("created_at")).isNotNull();
        assertThat(countWhere("stock_movement", "part_id = " + oilId
                + " and `type` = 'receive' and quantity = 3.00 and note = '期初库存'")).isEqualTo(1);
        assertThat(countWhere("stock_movement", "part_id = " + filterId)).isZero();

        HttpResponse<String> filterMovements = get("/api/spare-parts/" + filterId + "/movements", storekeeperToken);
        assertThat(filterMovements.statusCode()).isEqualTo(200);
        assertThat(((Number) json(filterMovements).get("total")).intValue()).isZero();
        assertThat(mapList(json(filterMovements).get("items"))).isEmpty();
    }

    @Test
    void receiveWritesMysqlMovementAuditIdempotencyAndConcurrentC11C14() throws Exception {
        long operatorId = userId("operator1");
        long technicianId = userId("technician1");
        long supervisorId = userId("supervisor1");
        long storekeeperId = userId("storekeeper1");
        long oilId = partId("SP-OIL-001");
        long filterId = partId("SP-FILTER-001");
        String operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        String technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        String supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        String storekeeperToken = token(storekeeperId, "storekeeper1", Role.STOREKEEPER, null);
        String filterPath = "/api/spare-parts/" + filterId + "/receive";
        String filterBody = "{\"quantity\":\"2.00\",\"note\":\"补货\"}";

        assertThat(postJson(filterPath, filterBody, null, "mysql-receive-unauth", Map.of()).statusCode())
                .isEqualTo(401);
        for (String forbiddenToken : List.of(operatorToken, technicianToken, supervisorToken)) {
            HttpResponse<String> forbidden = postJson(filterPath, filterBody, forbiddenToken,
                    "mysql-receive-forbid", Map.of());
            assertThat(forbidden.statusCode()).isEqualTo(403);
            assertThat(json(forbidden).get("code")).isEqualTo("FORBIDDEN");
        }
        HttpResponse<String> missingKey = postJson(filterPath, filterBody, storekeeperToken, null, Map.of());
        assertThat(missingKey.statusCode()).isEqualTo(400);
        assertThat(json(missingKey).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        List<String> invalidBodies = List.of(
                "{}",
                "{\"quantity\":\"0\"}",
                "{\"quantity\":\"-1\"}",
                "{\"quantity\":\"1.234\"}",
                "{\"quantity\":\"1e2\"}",
                "{\"quantity\":1}",
                "{\"quantity\":\"1\",\"note\":1}",
                "{\"quantity\":\"1\",\"extra\":true}",
                "{\"quantity\":\"1\",\"quantity\":\"2\"}");
        for (String invalidBody : invalidBodies) {
            HttpResponse<String> invalid = postJson(filterPath, invalidBody, storekeeperToken,
                    "mysql-receive-invalid", Map.of());
            assertThat(invalid.statusCode()).as(invalidBody).isEqualTo(400);
            assertThat(json(invalid).get("code")).as(invalidBody).isEqualTo("VALIDATION_ERROR");
        }
        assertThat(postJson("/api/spare-parts/99999/receive", filterBody, storekeeperToken,
                "mysql-receive-missing", Map.of()).statusCode()).isEqualTo(404);
        assertThat(postJson("/api/spare-parts/0/receive", filterBody, storekeeperToken,
                "mysql-receive-zero", Map.of()).statusCode()).isEqualTo(400);
        assertThat(countWhere("stock_movement", "part_id = " + filterId)).isZero();
        assertThat(countWhere("audit_log", "action = 'spare_part.received'")).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from idempotency_record where endpoint = 'POST /api/spare-parts/{id}/receive'",
                Integer.class)).isZero();

        HttpResponse<String> received = postJson(filterPath, filterBody, storekeeperToken,
                "mysql-receive-0001", Map.of("X-Trace-Id", "trace-mysql-receive-0001"));
        assertThat(received.statusCode()).isEqualTo(200);
        assertThat(received.headers().firstValue("Idempotent-Replay")).isEmpty();
        Map<String, Object> receivedBody = json(received);
        assertThat(receivedBody.keySet()).containsExactlyInAnyOrder("spare_part", "movement");
        Map<String, Object> receivedPart = map(receivedBody.get("spare_part"));
        assertThat(receivedPart.get("part_code")).isEqualTo("SP-FILTER-001");
        assertThat(receivedPart.get("on_hand_quantity")).isEqualTo("2.00");
        assertThat(receivedPart.get("reserved_quantity")).isEqualTo("0.00");
        assertThat(receivedPart.get("available_quantity")).isEqualTo("2.00");
        Map<String, Object> receivedMovement = map(receivedBody.get("movement"));
        long movementId = ((Number) receivedMovement.get("id")).longValue();
        assertThat(receivedMovement)
                .containsEntry("type", "receive")
                .containsEntry("quantity", "2.00")
                .containsEntry("note", "补货")
                .containsEntry("created_at", "2026-12-17T01:00:00Z");
        assertThat(receivedMovement.get("work_order_id")).isNull();
        assertThat(receivedMovement.get("reservation_id")).isNull();
        assertThat(((Number) receivedMovement.get("operator_id")).longValue()).isEqualTo(storekeeperId);

        Map<String, Object> filterRow = jdbcTemplate.queryForMap(
                "select * from spare_part where id = ?", filterId);
        assertThat((BigDecimal) filterRow.get("on_hand_quantity")).isEqualByComparingTo("2.00");
        assertThat((BigDecimal) filterRow.get("reserved_quantity")).isEqualByComparingTo("0.00");
        assertThat((BigDecimal) filterRow.get("available_quantity")).isEqualByComparingTo("2.00");
        assertThat(timestamp(filterRow.get("updated_at"))).isEqualTo(T0);
        Map<String, Object> filterMovementRow = jdbcTemplate.queryForMap(
                "select * from stock_movement where id = ?", movementId);
        assertThat(((Number) filterMovementRow.get("part_id")).longValue()).isEqualTo(filterId);
        assertThat(filterMovementRow.get("work_order_id")).isNull();
        assertThat(filterMovementRow.get("reservation_id")).isNull();
        assertThat(filterMovementRow.get("type")).isEqualTo("receive");
        assertThat((BigDecimal) filterMovementRow.get("quantity")).isEqualByComparingTo("2.00");
        assertThat(((Number) filterMovementRow.get("operator_id")).longValue()).isEqualTo(storekeeperId);
        assertThat(filterMovementRow.get("note")).isEqualTo("补货");
        assertThat(timestamp(filterMovementRow.get("created_at"))).isEqualTo(T0);

        Map<String, Object> filterAudit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'spare_part.received' and object_id = ?", filterId);
        assertThat(((Number) filterAudit.get("actor_id")).longValue()).isEqualTo(storekeeperId);
        assertThat(filterAudit.get("actor_role")).isEqualTo("storekeeper");
        assertThat(filterAudit.get("object_type")).isEqualTo("spare_part");
        assertThat(filterAudit.get("trace_id")).isEqualTo("trace-mysql-receive-0001");
        assertThat(filterAudit.get("ip")).isNotNull();
        assertThat(timestamp(filterAudit.get("created_at"))).isEqualTo(T0);
        Map<String, Object> filterBefore = parseJson(filterAudit.get("before"));
        Map<String, Object> filterAfter = parseJson(filterAudit.get("after"));
        assertThat(filterBefore)
                .containsEntry("on_hand_quantity", "0.00")
                .containsEntry("available_quantity", "0.00")
                .containsEntry("reserved_quantity", "0.00");
        assertThat(((Number) filterAfter.get("part_id")).longValue()).isEqualTo(filterId);
        assertThat(((Number) filterAfter.get("movement_id")).longValue()).isEqualTo(movementId);
        assertThat(filterAfter)
                .containsEntry("quantity", "2.00")
                .containsEntry("note", "补货")
                .containsEntry("on_hand_quantity", "2.00")
                .containsEntry("reserved_quantity", "0.00")
                .containsEntry("available_quantity", "2.00");

        Map<String, Object> idem = jdbcTemplate.queryForMap(
                "select * from idempotency_record where actor_id = ? "
                        + "and endpoint = 'POST /api/spare-parts/{id}/receive' "
                        + "and idempotency_key = 'mysql-receive-0001'", storekeeperId);
        assertThat(idem.get("state")).isEqualTo("completed");
        assertThat(idem.get("request_hash")).isEqualTo(
                HashService.requestHash("POST", filterPath, null, filterBody));
        assertThat(((Number) idem.get("response_status")).intValue()).isEqualTo(200);
        assertThat(jsonText(idem.get("response_body"))).contains("SP-FILTER-001");
        assertThat(timestamp(idem.get("completed_at"))).isEqualTo(T0);
        assertThat(timestamp(idem.get("expires_at"))).isEqualTo(T0.plusSeconds(86400));

        String reordered = "{ \"note\" : \"补货\", \"quantity\" : \"2.00\" }";
        HttpResponse<String> replay = postJson(filterPath, reordered, storekeeperToken,
                "mysql-receive-0001", Map.of());
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(replay)).isEqualTo(receivedBody);
        assertThat(countWhere("stock_movement", "part_id = " + filterId)).isEqualTo(1);
        assertThat(countWhere("audit_log", "action = 'spare_part.received' and object_id = " + filterId))
                .isEqualTo(1);
        HttpResponse<String> conflict = postJson(filterPath, "{\"quantity\":\"1.00\"}", storekeeperToken,
                "mysql-receive-0001", Map.of());
        assertThat(conflict.statusCode()).isEqualTo(409);
        assertThat(json(conflict).get("code")).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");

        String oilPath = "/api/spare-parts/" + oilId + "/receive";
        String c11Body = "{\"quantity\":\"1.00\",\"note\":\"并发1\"}";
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
                    return postJson(oilPath, c11Body, storekeeperToken, "mysql-c11-receive-0001", Map.of());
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
            List<HttpResponse<String>> c11Replays = c11Successes.stream()
                    .filter(response -> response.headers().firstValue("Idempotent-Replay")
                            .map("true"::equals).orElse(false))
                    .toList();
            assertThat(c11Replays).hasSize(c11Successes.size() - 1);
            assertThat(c11Replays).allSatisfy(response ->
                    assertThat(response.body()).isEqualTo(firstSuccess.body()));
            assertThat(c11Responses.stream().filter(response -> response.statusCode() == 409).toList())
                    .allSatisfy(response ->
                            assertThat(json(response).get("code")).isEqualTo("IDEMPOTENCY_IN_PROGRESS"));
            assertThat(jdbcTemplate.queryForObject(
                    "select on_hand_quantity from spare_part where id = ?", BigDecimal.class, oilId))
                    .isEqualByComparingTo("4.00");
            assertThat(countWhere("stock_movement", "part_id = " + oilId)).isEqualTo(2);
            assertThat(countWhere("audit_log", "action = 'spare_part.received' and object_id = " + oilId))
                    .isEqualTo(2);
            assertThat(jdbcTemplate.queryForObject(
                    "select count(*) from idempotency_record where actor_id = ? "
                            + "and endpoint = 'POST /api/spare-parts/{id}/receive' "
                            + "and idempotency_key = 'mysql-c11-receive-0001' and state = 'completed'",
                    Integer.class, storekeeperId)).isEqualTo(1);

            String c14Body = "{\"quantity\":\"1.00\",\"note\":\"并发2\"}";
            CountDownLatch readyC14 = new CountDownLatch(concurrency);
            CountDownLatch startC14 = new CountDownLatch(1);
            List<Future<HttpResponse<String>>> c14Futures = new ArrayList<>();
            for (int i = 0; i < concurrency; i++) {
                String key = "mysql-c14-receive-" + String.format("%02d", i);
                Callable<HttpResponse<String>> task = () -> {
                    readyC14.countDown();
                    startC14.await(5, TimeUnit.SECONDS);
                    return postJson(oilPath, c14Body, storekeeperToken, key, Map.of());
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
        } finally {
            pool.shutdownNow();
        }
        Map<String, Object> oilAfter = jdbcTemplate.queryForMap(
                "select * from spare_part where id = ?", oilId);
        assertThat((BigDecimal) oilAfter.get("on_hand_quantity")).isEqualByComparingTo("14.00");
        assertThat((BigDecimal) oilAfter.get("reserved_quantity")).isEqualByComparingTo("0.00");
        assertThat((BigDecimal) oilAfter.get("available_quantity")).isEqualByComparingTo("14.00");
        assertThat(countWhere("stock_movement", "part_id = " + oilId)).isEqualTo(12);
        assertThat(countWhere("audit_log", "action = 'spare_part.received' and object_id = " + oilId))
                .isEqualTo(12);
        assertThat(countWhere("audit_log", "action = 'spare_part.received' and object_id = " + filterId))
                .isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from idempotency_record where state = 'processing'", Integer.class))
                .isZero();
        assertInventoryInvariants();
    }

    @Test
    void reservationsMysqlRowsProjectionsIdempotencyTransitionAuditAndC02() throws Exception {
        long operatorId = userId("operator1");
        long technicianId = userId("technician1");
        long supervisorId = userId("supervisor1");
        long storekeeperId = userId("storekeeper1");
        insertUser("technician2", "另一维修工", "technician", "workshop_1");
        long otherTechnicianId = userId("technician2");
        long oilId = partId("SP-OIL-001");
        long filterId = partId("SP-FILTER-001");
        String operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        String technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        String otherTechnicianToken = token(otherTechnicianId, "technician2", Role.TECHNICIAN, "workshop_1");
        String supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        String storekeeperToken = token(storekeeperId, "storekeeper1", Role.STOREKEEPER, null);

        long acceptedOrderId = createAcceptedOrder(
                operatorToken, supervisorToken, technicianToken, technicianId,
                "CP-01-001", "overheat", "设备高温", "res-0001");
        String reservePath = "/api/work-orders/" + acceptedOrderId + "/reservations";
        String reserveBody = reservationBody(oilId, "1.50");

        assertThat(postJson(reservePath, reserveBody, null, "mysql-reserve-unauth", Map.of()).statusCode())
                .isEqualTo(401);
        for (String forbiddenToken : List.of(operatorToken, supervisorToken, storekeeperToken)) {
            HttpResponse<String> forbidden = postJson(reservePath, reserveBody, forbiddenToken,
                    "mysql-reserve-forbid", Map.of());
            assertThat(forbidden.statusCode()).isEqualTo(403);
            assertThat(json(forbidden).get("code")).isEqualTo("FORBIDDEN");
        }
        HttpResponse<String> otherTechnician = postJson(reservePath, reserveBody, otherTechnicianToken,
                "mysql-reserve-other", Map.of());
        assertThat(otherTechnician.statusCode()).isEqualTo(404);
        assertThat(json(otherTechnician).get("code")).isEqualTo("NOT_FOUND");
        HttpResponse<String> missingKey = postJson(reservePath, reserveBody, technicianToken, null, Map.of());
        assertThat(missingKey.statusCode()).isEqualTo(400);
        assertThat(json(missingKey).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        List<String> invalidBodies = List.of(
                "{}",
                "{\"part_id\":" + oilId + "}",
                "{\"part_id\":0,\"quantity\":\"1.00\"}",
                "{\"part_id\":" + oilId + ",\"quantity\":\"0\"}",
                "{\"part_id\":" + oilId + ",\"quantity\":\"1.234\"}",
                "{\"part_id\":" + oilId + ",\"quantity\":1.0}",
                "{\"part_id\":" + oilId + ",\"quantity\":\"1.00\",\"extra\":true}");
        for (String invalidBody : invalidBodies) {
            HttpResponse<String> invalid = postJson(reservePath, invalidBody, technicianToken,
                    "mysql-reserve-invalid", Map.of());
            assertThat(invalid.statusCode()).as(invalidBody).isEqualTo(400);
            assertThat(json(invalid).get("code")).as(invalidBody).isEqualTo("VALIDATION_ERROR");
        }
        assertThat(postJson("/api/work-orders/0/reservations", reserveBody, technicianToken,
                "mysql-reserve-zero", Map.of()).statusCode()).isEqualTo(400);
        assertThat(postJson("/api/work-orders/99999/reservations", reserveBody, technicianToken,
                "mysql-reserve-missing", Map.of()).statusCode()).isEqualTo(404);

        long assignedOrderId = createManualOrder(operatorToken, "CP-01-003", "vibration", "已派单未接单");
        HttpResponse<String> assignedDispatch = postJson(
                "/api/work-orders/" + assignedOrderId + "/dispatch",
                "{\"technician_id\":" + technicianId + "}", supervisorToken,
                "mysql-reserve-dispatch-0001", Map.of());
        assertThat(assignedDispatch.statusCode()).isEqualTo(200);
        HttpResponse<String> assignedReserve = postJson(
                "/api/work-orders/" + assignedOrderId + "/reservations", reserveBody, technicianToken,
                "mysql-reserve-state-assigned", Map.of());
        assertThat(assignedReserve.statusCode()).isEqualTo(409);
        assertThat(json(assignedReserve).get("code")).isEqualTo("INVALID_TRANSITION");
        Map<String, Object> assignedRejectAudit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'work_order.transition_rejected' "
                        + "and object_id = ?", assignedOrderId);
        assertThat(parseJson(assignedRejectAudit.get("before")).get("status")).isEqualTo("assigned");
        Map<String, Object> assignedRejectAfter = parseJson(assignedRejectAudit.get("after"));
        assertThat(assignedRejectAfter)
                .containsEntry("attempted_action", "reserve")
                .containsEntry("expected_from", "accepted/in_progress/paused/returned")
                .containsEntry("error_code", "INVALID_TRANSITION");
        assertThat(assignedRejectAfter.get("to_status")).isNull();

        long selfReportedOrderId = createManualOrder(technicianToken, "CP-01-002", "noise", "维修工自报");
        assertThat(jdbcTemplate.queryForObject(
                "select status from work_order where id = ?", String.class, selfReportedOrderId))
                .isEqualTo("pending_dispatch");
        HttpResponse<String> pendingReserve = postJson(
                "/api/work-orders/" + selfReportedOrderId + "/reservations", reserveBody, technicianToken,
                "mysql-reserve-state-pending", Map.of());
        assertThat(pendingReserve.statusCode()).isEqualTo(404);
        assertThat(json(pendingReserve).get("code")).isEqualTo("NOT_FOUND");
        assertThat(countWhere("audit_log",
                "action = 'work_order.transition_rejected' and object_id = " + selfReportedOrderId))
                .isZero();
        assertThat(countWhere("spare_part_reservation", "1 = 1")).isZero();
        assertThat(jdbcTemplate.queryForObject(
                "select reserved_quantity from spare_part where id = ?", BigDecimal.class, oilId))
                .isEqualByComparingTo("0.00");
        assertThat(countWhere("audit_log", "action = 'spare_part.reserved'")).isZero();

        HttpResponse<String> reserved = postJson(reservePath, reserveBody, technicianToken,
                "mysql-reserve-0001", Map.of("X-Trace-Id", "trace-mysql-reserve-0001"));
        assertThat(reserved.statusCode()).isEqualTo(201);
        assertThat(reserved.headers().firstValue("Idempotent-Replay")).isEmpty();
        Map<String, Object> reservedBody = json(reserved);
        assertThat(reservedBody.keySet()).containsExactlyInAnyOrder(
                "id", "work_order_id", "part_id", "part_code", "name", "unit",
                "quantity", "issued_quantity", "released_quantity", "returned_quantity",
                "status", "created_by", "created_at", "updated_at");
        assertThat(reservedBody).doesNotContainKeys("unit_price", "currency");
        long reservationId = ((Number) reservedBody.get("id")).longValue();
        assertThat(((Number) reservedBody.get("work_order_id")).longValue()).isEqualTo(acceptedOrderId);
        assertThat(((Number) reservedBody.get("part_id")).longValue()).isEqualTo(oilId);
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

        Map<String, Object> oilAfter = jdbcTemplate.queryForMap(
                "select * from spare_part where id = ?", oilId);
        assertThat((BigDecimal) oilAfter.get("on_hand_quantity")).isEqualByComparingTo("3.00");
        assertThat((BigDecimal) oilAfter.get("reserved_quantity")).isEqualByComparingTo("1.50");
        assertThat((BigDecimal) oilAfter.get("available_quantity")).isEqualByComparingTo("1.50");
        assertThat(timestamp(oilAfter.get("updated_at"))).isEqualTo(T0);
        Map<String, Object> reservationRow = jdbcTemplate.queryForMap(
                "select * from spare_part_reservation where id = ?", reservationId);
        assertThat(((Number) reservationRow.get("work_order_id")).longValue()).isEqualTo(acceptedOrderId);
        assertThat(((Number) reservationRow.get("part_id")).longValue()).isEqualTo(oilId);
        assertThat((BigDecimal) reservationRow.get("quantity")).isEqualByComparingTo("1.50");
        assertThat((BigDecimal) reservationRow.get("issued_quantity")).isEqualByComparingTo("0.00");
        assertThat((BigDecimal) reservationRow.get("released_quantity")).isEqualByComparingTo("0.00");
        assertThat((BigDecimal) reservationRow.get("returned_quantity")).isEqualByComparingTo("0.00");
        assertThat(reservationRow.get("status")).isEqualTo("active");
        assertThat(((Number) reservationRow.get("created_by")).longValue()).isEqualTo(technicianId);
        assertThat(timestamp(reservationRow.get("created_at"))).isEqualTo(T0);
        assertThat(timestamp(reservationRow.get("updated_at"))).isEqualTo(T0);

        Map<String, Object> reservedAudit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'spare_part.reserved' and object_id = ?",
                acceptedOrderId);
        assertThat(((Number) reservedAudit.get("actor_id")).longValue()).isEqualTo(technicianId);
        assertThat(reservedAudit.get("actor_role")).isEqualTo("technician");
        assertThat(reservedAudit.get("object_type")).isEqualTo("work_order");
        assertThat(reservedAudit.get("trace_id")).isEqualTo("trace-mysql-reserve-0001");
        assertThat(timestamp(reservedAudit.get("created_at"))).isEqualTo(T0);
        Map<String, Object> reservedBefore = parseJson(reservedAudit.get("before"));
        Map<String, Object> reservedAfter = parseJson(reservedAudit.get("after"));
        assertThat(reservedBefore)
                .containsEntry("on_hand_quantity", "3.00")
                .containsEntry("reserved_quantity", "0.00")
                .containsEntry("available_quantity", "3.00");
        assertThat(((Number) reservedAfter.get("part_id")).longValue()).isEqualTo(oilId);
        assertThat(((Number) reservedAfter.get("reservation_id")).longValue()).isEqualTo(reservationId);
        assertThat(reservedAfter)
                .containsEntry("quantity", "1.50")
                .containsEntry("reservation_status", "active")
                .containsEntry("on_hand_quantity", "3.00")
                .containsEntry("reserved_quantity", "1.50")
                .containsEntry("available_quantity", "1.50");

        Map<String, Object> idem = jdbcTemplate.queryForMap(
                "select * from idempotency_record where actor_id = ? "
                        + "and endpoint = 'POST /api/work-orders/{id}/reservations' "
                        + "and idempotency_key = 'mysql-reserve-0001'", technicianId);
        assertThat(idem.get("state")).isEqualTo("completed");
        assertThat(idem.get("request_hash")).isEqualTo(
                HashService.requestHash("POST", reservePath, null, reserveBody));
        assertThat(((Number) idem.get("response_status")).intValue()).isEqualTo(201);
        assertThat(jsonText(idem.get("response_body"))).contains("SP-OIL-001");
        assertThat(timestamp(idem.get("completed_at"))).isEqualTo(T0);

        String reordered = "{\"quantity\":\"1.50\",\"part_id\":" + oilId + "}";
        HttpResponse<String> replay = postJson(reservePath, reordered, technicianToken,
                "mysql-reserve-0001", Map.of());
        assertThat(replay.statusCode()).isEqualTo(201);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        Map<String, Object> replayBody = json(replay);
        assertThat(replayBody).isEqualTo(reservedBody);
        assertThat(replayBody.keySet()).doesNotContain("unit_price", "currency");
        assertThat(countWhere("spare_part_reservation", "work_order_id = " + acceptedOrderId)).isEqualTo(1);
        assertThat(countWhere("audit_log", "action = 'spare_part.reserved'")).isEqualTo(1);

        HttpResponse<String> invalidTypeReplay = postJson(reservePath,
                "{\"part_id\":" + oilId + ".0,\"quantity\":\"1.50\"}",
                technicianToken, "mysql-reserve-0001", Map.of());
        assertThat(invalidTypeReplay.statusCode()).isEqualTo(400);
        assertThat(json(invalidTypeReplay).get("code")).isEqualTo("VALIDATION_ERROR");
        Map<String, Object> intactIdem = jdbcTemplate.queryForMap(
                "select * from idempotency_record where actor_id = ? "
                        + "and endpoint = 'POST /api/work-orders/{id}/reservations' "
                        + "and idempotency_key = 'mysql-reserve-0001'", technicianId);
        assertThat(intactIdem.get("state")).isEqualTo("completed");
        assertThat(((Number) intactIdem.get("response_status")).intValue()).isEqualTo(201);
        assertThat(jsonText(intactIdem.get("response_body"))).contains("SP-OIL-001");
        assertThat(intactIdem.get("request_hash")).isEqualTo(
                HashService.requestHash("POST", reservePath, null, reserveBody));
        assertThat(countWhere("spare_part_reservation", "work_order_id = " + acceptedOrderId)).isEqualTo(1);
        assertThat(countWhere("audit_log", "action = 'spare_part.reserved'")).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "select reserved_quantity from spare_part where id = ?", BigDecimal.class, oilId))
                .isEqualByComparingTo("1.50");

        HttpResponse<String> conflict = postJson(reservePath, reservationBody(filterId, "1.00"),
                technicianToken, "mysql-reserve-0001", Map.of());
        assertThat(conflict.statusCode()).isEqualTo(409);
        assertThat(json(conflict).get("code")).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");

        HttpResponse<String> insufficient = postJson(reservePath, reservationBody(filterId, "1.00"),
                technicianToken, "mysql-reserve-stock", Map.of());
        assertThat(insufficient.statusCode()).isEqualTo(409);
        assertThat(json(insufficient).get("code")).isEqualTo("INSUFFICIENT_STOCK");
        assertThat(countWhere("spare_part_reservation", "work_order_id = " + acceptedOrderId)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "select reserved_quantity from spare_part where id = ?", BigDecimal.class, filterId))
                .isEqualByComparingTo("0.00");
        assertThat(countWhere("audit_log", "action = 'spare_part.reserved'")).isEqualTo(1);
        assertThat(countWhere("idempotency_record",
                "endpoint = 'POST /api/work-orders/{id}/reservations' "
                        + "and idempotency_key = 'mysql-reserve-stock'")).isZero();

        HttpResponse<String> receiveFilter = postJson("/api/spare-parts/" + filterId + "/receive",
                "{\"quantity\":\"3.00\",\"note\":\"补货\"}", storekeeperToken,
                "mysql-reserve-receive-filter", Map.of());
        assertThat(receiveFilter.statusCode()).isEqualTo(200);
        HttpResponse<String> retriedReserve = postJson(reservePath, reservationBody(filterId, "1.00"),
                technicianToken, "mysql-reserve-stock", Map.of());
        assertThat(retriedReserve.statusCode()).isEqualTo(201);
        assertThat(retriedReserve.headers().firstValue("Idempotent-Replay")).isEmpty();
        assertThat(jdbcTemplate.queryForObject(
                "select reserved_quantity from spare_part where id = ?", BigDecimal.class, filterId))
                .isEqualByComparingTo("1.00");
        assertThat(countWhere("audit_log", "action = 'spare_part.reserved'")).isEqualTo(2);

        long otherWorkshopOrderId = insertOtherWorkshopOrder("CP-02-001", technicianId);
        HttpResponse<String> supervisorView = get(
                "/api/work-orders/" + acceptedOrderId + "/reservations", supervisorToken);
        assertThat(supervisorView.statusCode()).isEqualTo(200);
        Map<String, Object> supervisorViewBody = json(supervisorView);
        assertThat(supervisorViewBody.keySet()).containsExactlyInAnyOrder("reservations", "movements");
        List<Map<String, Object>> supervisorReservations = mapList(supervisorViewBody.get("reservations"));
        assertThat(supervisorReservations).hasSize(2);
        assertThat(supervisorReservations).allSatisfy(item ->
                assertThat(item.keySet()).contains("unit_price", "currency", "work_order_id", "part_id"));
        assertThat(mapList(supervisorViewBody.get("movements"))).isEmpty();
        HttpResponse<String> storekeeperView = get(
                "/api/work-orders/" + acceptedOrderId + "/reservations", storekeeperToken);
        assertThat(storekeeperView.statusCode()).isEqualTo(200);
        assertThat(json(storekeeperView)).isEqualTo(supervisorViewBody);

        HttpResponse<String> technicianView = get(
                "/api/work-orders/" + acceptedOrderId + "/reservations", technicianToken);
        assertThat(technicianView.statusCode()).isEqualTo(200);
        Map<String, Object> technicianViewBody = json(technicianView);
        assertThat(technicianViewBody.keySet()).containsExactlyInAnyOrder("reservations", "movements");
        List<Map<String, Object>> technicianReservations = mapList(technicianViewBody.get("reservations"));
        assertThat(technicianReservations).hasSize(2);
        assertThat(technicianReservations).allSatisfy(item -> {
            assertThat(item.keySet()).containsExactlyInAnyOrder(
                    "id", "work_order_id", "part_id", "part_code", "name", "unit",
                    "quantity", "issued_quantity", "released_quantity", "returned_quantity",
                    "status", "created_by", "created_at", "updated_at");
        });
        assertThat(mapList(technicianViewBody.get("movements"))).isEmpty();

        HttpResponse<String> operatorView = get(
                "/api/work-orders/" + acceptedOrderId + "/reservations", operatorToken);
        assertThat(operatorView.statusCode()).isEqualTo(200);
        Map<String, Object> operatorViewBody = json(operatorView);
        assertThat(operatorViewBody.keySet()).containsExactly("reservations");
        List<Map<String, Object>> operatorReservations = mapList(operatorViewBody.get("reservations"));
        assertThat(operatorReservations).hasSize(2);
        assertThat(operatorReservations).allSatisfy(item ->
                assertThat(item.keySet()).containsExactlyInAnyOrder(
                        "id", "part_code", "name", "unit", "quantity",
                        "issued_quantity", "returned_quantity", "released_quantity", "status"));

        assertThat(get("/api/work-orders/" + otherWorkshopOrderId + "/reservations", operatorToken)
                .statusCode()).isEqualTo(404);
        assertThat(get("/api/work-orders/" + otherWorkshopOrderId + "/reservations", supervisorToken)
                .statusCode()).isEqualTo(200);
        assertThat(get("/api/work-orders/" + acceptedOrderId + "/reservations", null).statusCode())
                .isEqualTo(401);
        assertThat(get("/api/work-orders/0/reservations", supervisorToken).statusCode()).isEqualTo(400);
        assertThat(get("/api/work-orders/99999/reservations", supervisorToken).statusCode()).isEqualTo(404);

        jdbcTemplate.update("insert into spare_part "
                + "(part_code, name, specification, unit, warehouse, safety_stock, currency, unit_price) "
                + "values ('SP-C02-001', '竞争件', '标准件', '个', '备件库', 0, 'CNY', 10.00)");
        long c02PartId = partId("SP-C02-001");
        HttpResponse<String> c02Receive = postJson("/api/spare-parts/" + c02PartId + "/receive",
                "{\"quantity\":\"1.00\",\"note\":\"补货\"}", storekeeperToken,
                "mysql-c02-receive", Map.of());
        assertThat(c02Receive.statusCode()).isEqualTo(200);
        String c02Body = reservationBody(c02PartId, "1.00");
        int concurrency = 10;
        ExecutorService pool = Executors.newFixedThreadPool(concurrency);
        try {
            CountDownLatch ready = new CountDownLatch(concurrency);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<HttpResponse<String>>> futures = new ArrayList<>();
            for (int i = 0; i < concurrency; i++) {
                String key = "mysql-c02-reserve-" + String.format("%02d", i);
                Callable<HttpResponse<String>> task = () -> {
                    ready.countDown();
                    start.await(5, TimeUnit.SECONDS);
                    return postJson(reservePath, c02Body, technicianToken, key, Map.of());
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
        } finally {
            pool.shutdownNow();
        }
        Map<String, Object> c02Part = jdbcTemplate.queryForMap(
                "select * from spare_part where id = ?", c02PartId);
        assertThat((BigDecimal) c02Part.get("on_hand_quantity")).isEqualByComparingTo("1.00");
        assertThat((BigDecimal) c02Part.get("reserved_quantity")).isEqualByComparingTo("1.00");
        assertThat((BigDecimal) c02Part.get("available_quantity")).isEqualByComparingTo("0.00");
        assertThat(countWhere("spare_part_reservation", "part_id = " + c02PartId)).isEqualTo(1);
        assertThat(countWhere("spare_part_reservation",
                "part_id = " + c02PartId + " and status = 'active'")).isEqualTo(1);
        assertThat(countWhere("audit_log", "action = 'spare_part.reserved'")).isEqualTo(3);
        assertThat(countWhere("audit_log",
                "action = 'work_order.transition_rejected' and object_id = " + assignedOrderId))
                .isEqualTo(1);
        assertThat(countWhere("audit_log",
                "action = 'work_order.transition_rejected' and object_id = " + selfReportedOrderId))
                .isZero();
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from idempotency_record where state = 'processing'", Integer.class))
                .isZero();
        assertInventoryInvariants();
    }

    @Test
    void reservationViewStorekeeperRequiresAssociationInMysql() throws Exception {
        long operatorId = userId("operator1");
        long technicianId = userId("technician1");
        long supervisorId = userId("supervisor1");
        long storekeeperId = userId("storekeeper1");
        long oilId = partId("SP-OIL-001");
        String operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        String technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        String supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        String storekeeperToken = token(storekeeperId, "storekeeper1", Role.STOREKEEPER, null);

        long noAssociationOrderId = createAcceptedOrder(
                operatorToken, supervisorToken, technicianToken, technicianId,
                "CP-01-001", "overheat", "无关联", "scope-none");
        HttpResponse<String> supervisorEmpty = get(
                "/api/work-orders/" + noAssociationOrderId + "/reservations", supervisorToken);
        assertThat(supervisorEmpty.statusCode()).isEqualTo(200);
        assertThat(mapList(json(supervisorEmpty).get("reservations"))).isEmpty();
        assertThat(mapList(json(supervisorEmpty).get("movements"))).isEmpty();
        HttpResponse<String> storekeeperEmpty = get(
                "/api/work-orders/" + noAssociationOrderId + "/reservations", storekeeperToken);
        assertThat(storekeeperEmpty.statusCode()).isEqualTo(404);
        assertThat(json(storekeeperEmpty).get("code")).isEqualTo("NOT_FOUND");

        long reservationOnlyOrderId = createAcceptedOrder(
                operatorToken, supervisorToken, technicianToken, technicianId,
                "CP-01-002", "noise", "仅预占", "scope-res");
        HttpResponse<String> reserved = postJson(
                "/api/work-orders/" + reservationOnlyOrderId + "/reservations",
                reservationBody(oilId, "0.25"), technicianToken,
                "mysql-scope-reserve-0001", Map.of());
        assertThat(reserved.statusCode()).isEqualTo(201);
        HttpResponse<String> reservationOnlyView = get(
                "/api/work-orders/" + reservationOnlyOrderId + "/reservations", storekeeperToken);
        assertThat(reservationOnlyView.statusCode()).isEqualTo(200);
        assertThat(mapList(json(reservationOnlyView).get("reservations"))).hasSize(1);
        assertThat(mapList(json(reservationOnlyView).get("movements"))).isEmpty();

        long movementOnlyOrderId = createAcceptedOrder(
                operatorToken, supervisorToken, technicianToken, technicianId,
                "CP-01-003", "vibration", "仅流水", "scope-mov");
        LocalDateTime movementTime = LocalDateTime.ofInstant(T0.plusSeconds(30), ZoneOffset.UTC);
        jdbcTemplate.update("insert into stock_movement "
                        + "(part_id, work_order_id, reservation_id, `type`, quantity, operator_id, note, created_at) "
                        + "values (?, ?, null, 'issue', 0.25, ?, '仅流水关联', ?)",
                oilId, movementOnlyOrderId, storekeeperId, movementTime);
        jdbcTemplate.update("update spare_part set on_hand_quantity = on_hand_quantity - 0.25, "
                + "issued_quantity = issued_quantity + 0.25 where id = ?", oilId);
        HttpResponse<String> movementOnlyView = get(
                "/api/work-orders/" + movementOnlyOrderId + "/reservations", storekeeperToken);
        assertThat(movementOnlyView.statusCode()).isEqualTo(200);
        assertThat(mapList(json(movementOnlyView).get("reservations"))).isEmpty();
        List<Map<String, Object>> movementOnlyMovements = mapList(json(movementOnlyView).get("movements"));
        assertThat(movementOnlyMovements).hasSize(1);
        assertThat(((Number) movementOnlyMovements.getFirst().get("work_order_id")).longValue())
                .isEqualTo(movementOnlyOrderId);
        assertInventoryInvariants();
    }

    @Test
    void invalidUtf8IsRejectedWithNoSideEffectsInMysql() throws Exception {
        long operatorId = userId("operator1");
        long technicianId = userId("technician1");
        long supervisorId = userId("supervisor1");
        long storekeeperId = userId("storekeeper1");
        long oilId = partId("SP-OIL-001");
        long filterId = partId("SP-FILTER-001");
        String operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        String technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        String supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        String storekeeperToken = token(storekeeperId, "storekeeper1", Role.STOREKEEPER, null);
        long acceptedOrderId = createAcceptedOrder(
                operatorToken, supervisorToken, technicianToken, technicianId,
                "CP-01-001", "overheat", "utf8", "utf8");
        long initialMovements = countWhere("stock_movement", "1 = 1");
        long initialAudits = countWhere("audit_log", "1 = 1");

        byte[] invalidReceive = jsonWithInvalidUtf8Byte("{\"quantity\":\"2.00\",\"note\":\"", "\"}");
        HttpResponse<String> receiveResponse = postBytes(
                "/api/spare-parts/" + filterId + "/receive", invalidReceive,
                storekeeperToken, "mysql-utf8-receive-0001", Map.of());
        assertThat(receiveResponse.statusCode()).isEqualTo(400);
        assertThat(json(receiveResponse).get("code")).isEqualTo("VALIDATION_ERROR");

        byte[] invalidReserve = jsonWithInvalidUtf8Byte(
                "{\"part_id\":" + oilId + ",\"quantity\":\"1.00", "\"}");
        HttpResponse<String> reserveResponse = postBytes(
                "/api/work-orders/" + acceptedOrderId + "/reservations", invalidReserve,
                technicianToken, "mysql-utf8-reserve-0001", Map.of());
        assertThat(reserveResponse.statusCode()).isEqualTo(400);
        assertThat(json(reserveResponse).get("code")).isEqualTo("VALIDATION_ERROR");

        assertThat((BigDecimal) jdbcTemplate.queryForObject(
                "select on_hand_quantity from spare_part where id = ?", BigDecimal.class, filterId))
                .isEqualByComparingTo("0.00");
        assertThat((BigDecimal) jdbcTemplate.queryForObject(
                "select reserved_quantity from spare_part where id = ?", BigDecimal.class, oilId))
                .isEqualByComparingTo("0.00");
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
        long operatorId = userId("operator1");
        long technicianId = userId("technician1");
        long supervisorId = userId("supervisor1");
        long storekeeperId = userId("storekeeper1");
        long oilId = partId("SP-OIL-001");
        long filterId = partId("SP-FILTER-001");
        String operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        String technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        String supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        String storekeeperToken = token(storekeeperId, "storekeeper1", Role.STOREKEEPER, null);

        jdbcTemplate.update("insert into stock_movement "
                        + "(part_id, work_order_id, reservation_id, `type`, quantity, operator_id, note, created_at) "
                        + "values (?, null, null, 'receive', 1.00, ?, '不一致夹具', ?)",
                filterId, storekeeperId,
                LocalDateTime.ofInstant(T0.minusSeconds(10), ZoneOffset.UTC));
        HttpResponse<String> receiveResponse = postJson(
                "/api/spare-parts/" + filterId + "/receive",
                "{\"quantity\":\"2.00\"}", storekeeperToken,
                "mysql-rollback-receive-0001", Map.of());
        assertThat(receiveResponse.statusCode()).isEqualTo(500);
        assertThat(json(receiveResponse).get("code")).isEqualTo("INTERNAL_ERROR");
        assertThat((BigDecimal) jdbcTemplate.queryForObject(
                "select on_hand_quantity from spare_part where id = ?", BigDecimal.class, filterId))
                .isEqualByComparingTo("0.00");
        assertThat(countWhere("stock_movement", "part_id = " + filterId)).isEqualTo(1);
        assertThat(countWhere("audit_log",
                "action = 'spare_part.received' and object_id = " + filterId)).isZero();
        assertThat(countWhere("idempotency_record",
                "idempotency_key = 'mysql-rollback-receive-0001'")).isZero();

        long acceptedOrderId = createAcceptedOrder(
                operatorToken, supervisorToken, technicianToken, technicianId,
                "CP-01-002", "noise", "回滚", "rollback");
        LocalDateTime now = LocalDateTime.ofInstant(T0, ZoneOffset.UTC);
        jdbcTemplate.update("insert into spare_part_reservation "
                        + "(work_order_id, part_id, quantity, issued_quantity, released_quantity, "
                        + "returned_quantity, status, created_by, created_at, updated_at) "
                        + "values (?, ?, 1.00, 0, 0, 0, 'active', ?, ?, ?)",
                acceptedOrderId, oilId, technicianId, now, now);
        HttpResponse<String> reserveResponse = postJson(
                "/api/work-orders/" + acceptedOrderId + "/reservations",
                reservationBody(oilId, "0.50"), technicianToken,
                "mysql-rollback-reserve-0001", Map.of());
        assertThat(reserveResponse.statusCode()).isEqualTo(500);
        assertThat(json(reserveResponse).get("code")).isEqualTo("INTERNAL_ERROR");
        assertThat(countWhere("spare_part_reservation", "work_order_id = " + acceptedOrderId))
                .isEqualTo(1);
        assertThat((BigDecimal) jdbcTemplate.queryForObject(
                "select reserved_quantity from spare_part where id = ?", BigDecimal.class, oilId))
                .isEqualByComparingTo("0.00");
        assertThat((BigDecimal) jdbcTemplate.queryForObject(
                "select on_hand_quantity from spare_part where id = ?", BigDecimal.class, oilId))
                .isEqualByComparingTo("3.00");
        assertThat(countWhere("audit_log", "action = 'spare_part.reserved'")).isZero();
        assertThat(countWhere("idempotency_record",
                "idempotency_key = 'mysql-rollback-reserve-0001'")).isZero();

        jdbcTemplate.update("update spare_part set on_hand_quantity = 1.00 where id = ?", filterId);
        jdbcTemplate.update("update spare_part set reserved_quantity = 1.00 where id = ?", oilId);
        assertInventoryInvariants();
    }

    @Test
    void idempotencyExpiryAfter24HoursCreatesNewRequestsInMysql() throws Exception {
        long operatorId = userId("operator1");
        long technicianId = userId("technician1");
        long supervisorId = userId("supervisor1");
        long storekeeperId = userId("storekeeper1");
        long oilId = partId("SP-OIL-001");
        long filterId = partId("SP-FILTER-001");
        String operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        String technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        String supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        String storekeeperToken = token(storekeeperId, "storekeeper1", Role.STOREKEEPER, null);
        long acceptedOrderId = createAcceptedOrder(
                operatorToken, supervisorToken, technicianToken, technicianId,
                "CP-01-001", "overheat", "过期", "expiry");

        String receivePath = "/api/spare-parts/" + filterId + "/receive";
        String receiveBody1 = "{\"quantity\":\"2.00\",\"note\":\"首单\"}";
        HttpResponse<String> firstReceive = postJson(receivePath, receiveBody1, storekeeperToken,
                "mysql-expiry-receive-0001", Map.of());
        assertThat(firstReceive.statusCode()).isEqualTo(200);
        HttpResponse<String> replayReceive = postJson(receivePath, receiveBody1, storekeeperToken,
                "mysql-expiry-receive-0001", Map.of());
        assertThat(replayReceive.statusCode()).isEqualTo(200);
        assertThat(replayReceive.headers().firstValue("Idempotent-Replay")).contains("true");

        clock.setInstant(T0.plus(IdempotencyConstants.RETENTION_DURATION).plusSeconds(1));
        storekeeperToken = token(storekeeperId, "storekeeper1", Role.STOREKEEPER, null);
        technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        String receiveBody2 = "{\"quantity\":\"1.00\",\"note\":\"过期后新请求\"}";
        HttpResponse<String> renewedReceive = postJson(receivePath, receiveBody2, storekeeperToken,
                "mysql-expiry-receive-0001", Map.of());
        assertThat(renewedReceive.statusCode()).isEqualTo(200);
        assertThat(renewedReceive.headers().firstValue("Idempotent-Replay")).isEmpty();
        assertThat(countWhere("stock_movement", "part_id = " + filterId)).isEqualTo(2);
        assertThat(countWhere("audit_log",
                "action = 'spare_part.received' and object_id = " + filterId)).isEqualTo(2);
        Map<String, Object> renewedReceiveIdem = jdbcTemplate.queryForMap(
                "select * from idempotency_record where actor_id = ? "
                        + "and endpoint = 'POST /api/spare-parts/{id}/receive' "
                        + "and idempotency_key = 'mysql-expiry-receive-0001'", storekeeperId);
        assertThat(renewedReceiveIdem.get("request_hash")).isEqualTo(
                HashService.requestHash("POST", receivePath, null, receiveBody2));
        assertThat(timestamp(renewedReceiveIdem.get("expires_at")))
                .isEqualTo(clock.instant().plus(IdempotencyConstants.RETENTION_DURATION));

        String reservePath = "/api/work-orders/" + acceptedOrderId + "/reservations";
        String reserveBody1 = reservationBody(oilId, "0.50");
        HttpResponse<String> firstReserve = postJson(reservePath, reserveBody1, technicianToken,
                "mysql-expiry-reserve-0001", Map.of());
        assertThat(firstReserve.statusCode()).isEqualTo(201);
        HttpResponse<String> replayReserve = postJson(reservePath, reserveBody1, technicianToken,
                "mysql-expiry-reserve-0001", Map.of());
        assertThat(replayReserve.statusCode()).isEqualTo(201);
        assertThat(replayReserve.headers().firstValue("Idempotent-Replay")).contains("true");

        clock.setInstant(clock.instant().plus(IdempotencyConstants.RETENTION_DURATION).plusSeconds(1));
        storekeeperToken = token(storekeeperId, "storekeeper1", Role.STOREKEEPER, null);
        technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        String reserveBody2 = reservationBody(oilId, "0.25");
        HttpResponse<String> renewedReserve = postJson(reservePath, reserveBody2, technicianToken,
                "mysql-expiry-reserve-0001", Map.of());
        assertThat(renewedReserve.statusCode()).isEqualTo(201);
        assertThat(renewedReserve.headers().firstValue("Idempotent-Replay")).isEmpty();
        assertThat(countWhere("spare_part_reservation", "part_id = " + oilId)).isEqualTo(2);
        assertThat(countWhere("audit_log", "action = 'spare_part.reserved'")).isEqualTo(2);
        assertThat((BigDecimal) jdbcTemplate.queryForObject(
                "select reserved_quantity from spare_part where id = ?", BigDecimal.class, oilId))
                .isEqualByComparingTo("0.75");
        Map<String, Object> renewedReserveIdem = jdbcTemplate.queryForMap(
                "select * from idempotency_record where actor_id = ? "
                        + "and endpoint = 'POST /api/work-orders/{id}/reservations' "
                        + "and idempotency_key = 'mysql-expiry-reserve-0001'", technicianId);
        assertThat(renewedReserveIdem.get("request_hash")).isEqualTo(
                HashService.requestHash("POST", reservePath, null, reserveBody2));
        assertThat(timestamp(renewedReserveIdem.get("expires_at")))
                .isEqualTo(clock.instant().plus(IdempotencyConstants.RETENTION_DURATION));
        assertInventoryInvariants();
    }

    @Test
    void fencingOwnerLostRollsBackReceiveAndReserveInMysql() throws Exception {
        long operatorId = userId("operator1");
        long technicianId = userId("technician1");
        long supervisorId = userId("supervisor1");
        long storekeeperId = userId("storekeeper1");
        long oilId = partId("SP-OIL-001");
        long filterId = partId("SP-FILTER-001");
        String operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        String technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        String supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        long acceptedOrderId = createAcceptedOrder(
                operatorToken, supervisorToken, technicianToken, technicianId,
                "CP-01-001", "overheat", "fencing", "fencing");

        FaultInjectingIdempotencyStore faultStore = new FaultInjectingIdempotencyStore(
                new JdbcIdempotencyStore(jdbcTemplate), dataSource);
        IdempotentCommandExecutor executor = new IdempotentCommandExecutor(
                faultStore,
                new SpringIdempotencyTransactionRunner(transactionManager),
                jsonMapper,
                clock);

        InventoryActor storekeeper = new InventoryActor(storekeeperId, "storekeeper", null);
        String receiveBody = "{\"quantity\":\"2.00\",\"note\":\"fencing\"}";
        String receivePath = "/api/spare-parts/" + filterId + "/receive";
        IdempotencyRequest receiveRequest = new IdempotencyRequest(
                storekeeperId, SparePartController.RECEIVE_ENDPOINT, "mysql-fence-receive-0001",
                "POST", receivePath, null, receiveBody);
        faultStore.armOwnerExpiryOnNextComplete();
        ApiException receiveOwnerLost = assertThrowsApi(() -> executor.execute(
                receiveRequest, StockMutationResponse.class,
                context -> new CommandResult<>(200, StockMutationResponse.from(
                        inventoryService.receive(filterId, receiveBody, storekeeper, "127.0.0.1")))));
        assertThat(receiveOwnerLost.status()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(receiveOwnerLost.code()).isEqualTo("IDEMPOTENCY_OWNER_LOST");
        assertThat((BigDecimal) jdbcTemplate.queryForObject(
                "select on_hand_quantity from spare_part where id = ?", BigDecimal.class, filterId))
                .isEqualByComparingTo("0.00");
        assertThat(countWhere("stock_movement", "part_id = " + filterId)).isZero();
        assertThat(countWhere("audit_log",
                "action = 'spare_part.received' and object_id = " + filterId)).isZero();
        Map<String, Object> receiveProcessing = jdbcTemplate.queryForMap(
                "select * from idempotency_record where actor_id = ? and endpoint = ? "
                        + "and idempotency_key = 'mysql-fence-receive-0001'",
                storekeeperId, SparePartController.RECEIVE_ENDPOINT);
        assertThat(receiveProcessing.get("state")).isEqualTo("processing");
        assertThat(receiveProcessing.get("owner_token")).isEqualTo("takeover-owner-token");

        IdempotencyResult<StockMutationResponse> receiveResult = executor.execute(
                receiveRequest, StockMutationResponse.class,
                context -> new CommandResult<>(200, StockMutationResponse.from(
                        inventoryService.receive(filterId, receiveBody, storekeeper, "127.0.0.1"))));
        assertThat(receiveResult.status()).isEqualTo(200);
        assertThat(receiveResult.replayed()).isFalse();
        assertThat((BigDecimal) jdbcTemplate.queryForObject(
                "select on_hand_quantity from spare_part where id = ?", BigDecimal.class, filterId))
                .isEqualByComparingTo("2.00");
        assertThat(countWhere("stock_movement", "part_id = " + filterId)).isEqualTo(1);
        assertThat(countWhere("audit_log",
                "action = 'spare_part.received' and object_id = " + filterId)).isEqualTo(1);
        Map<String, Object> receiveCompleted = jdbcTemplate.queryForMap(
                "select * from idempotency_record where actor_id = ? and endpoint = ? "
                        + "and idempotency_key = 'mysql-fence-receive-0001'",
                storekeeperId, SparePartController.RECEIVE_ENDPOINT);
        assertThat(receiveCompleted.get("state")).isEqualTo("completed");
        assertThat(receiveCompleted.get("owner_token")).isNotEqualTo("takeover-owner-token");
        assertThat(((Number) receiveCompleted.get("response_status")).intValue()).isEqualTo(200);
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
                        inventoryService.reserve(acceptedOrderId, reserveBody, technician, "127.0.0.1")
                                .reservation()))));
        assertThat(reserveOwnerLost.status()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(reserveOwnerLost.code()).isEqualTo("IDEMPOTENCY_OWNER_LOST");
        assertThat((BigDecimal) jdbcTemplate.queryForObject(
                "select reserved_quantity from spare_part where id = ?", BigDecimal.class, oilId))
                .isEqualByComparingTo("0.00");
        assertThat(countWhere("spare_part_reservation", "part_id = " + oilId)).isZero();
        assertThat(countWhere("audit_log", "action = 'spare_part.reserved'")).isZero();
        Map<String, Object> reserveProcessing = jdbcTemplate.queryForMap(
                "select * from idempotency_record where actor_id = ? and endpoint = ? "
                        + "and idempotency_key = 'mysql-fence-reserve-0001'",
                technicianId, ReservationController.CREATE_ENDPOINT);
        assertThat(reserveProcessing.get("state")).isEqualTo("processing");
        assertThat(reserveProcessing.get("owner_token")).isEqualTo("takeover-owner-token");

        IdempotencyResult<ReservationTechnicianResponse> reserveResult = executor.execute(
                reserveRequest, ReservationTechnicianResponse.class,
                context -> new CommandResult<>(201, ReservationTechnicianResponse.from(
                        inventoryService.reserve(acceptedOrderId, reserveBody, technician, "127.0.0.1")
                                .reservation())));
        assertThat(reserveResult.status()).isEqualTo(201);
        assertThat(reserveResult.replayed()).isFalse();
        assertThat((BigDecimal) jdbcTemplate.queryForObject(
                "select reserved_quantity from spare_part where id = ?", BigDecimal.class, oilId))
                .isEqualByComparingTo("1.50");
        assertThat(countWhere("spare_part_reservation", "part_id = " + oilId)).isEqualTo(1);
        assertThat(countWhere("audit_log", "action = 'spare_part.reserved'")).isEqualTo(1);
        Map<String, Object> reserveCompleted = jdbcTemplate.queryForMap(
                "select * from idempotency_record where actor_id = ? and endpoint = ? "
                        + "and idempotency_key = 'mysql-fence-reserve-0001'",
                technicianId, ReservationController.CREATE_ENDPOINT);
        assertThat(reserveCompleted.get("state")).isEqualTo("completed");
        assertThat(reserveCompleted.get("owner_token")).isNotEqualTo("takeover-owner-token");
        assertThat(((Number) reserveCompleted.get("response_status")).intValue()).isEqualTo(201);
        assertThat(jsonText(reserveCompleted.get("response_body"))).contains("SP-OIL-001");
        assertInventoryInvariants();
    }

    private long createManualOrder(String reporterToken, String assetCode,
                                   String faultTypeCode, String description) throws Exception {
        long equipmentId = equipmentId(assetCode);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("equipment_id", equipmentId);
        body.put("fault_type_code", faultTypeCode);
        body.put("description", description);
        body.put("is_downtime", false);
        String jsonBody = jsonMapper.writeValueAsString(body);
        HttpResponse<String> response = postJson("/api/work-orders", jsonBody, reporterToken,
                "mysql-create-" + assetCode + "-" + faultTypeCode, Map.of());
        assertThat(response.statusCode()).isEqualTo(201);
        return ((Number) json(response).get("work_order_id")).longValue();
    }

    private long createAcceptedOrder(String operatorToken, String supervisorToken, String technicianToken,
                                     long technicianId, String assetCode, String faultTypeCode,
                                     String description, String suffix) throws Exception {
        long workOrderId = createManualOrder(operatorToken, assetCode, faultTypeCode, description + suffix);
        HttpResponse<String> dispatched = postJson("/api/work-orders/" + workOrderId + "/dispatch",
                "{\"technician_id\":" + technicianId + "}", supervisorToken,
                "mysql-order-dispatch-" + suffix, Map.of());
        assertThat(dispatched.statusCode()).isEqualTo(200);
        HttpResponse<String> accepted = postJson("/api/work-orders/" + workOrderId + "/accept",
                null, technicianToken, "mysql-order-accept-" + suffix, Map.of());
        assertThat(accepted.statusCode()).isEqualTo(200);
        return workOrderId;
    }

    private long insertOtherWorkshopOrder(String assetCode, long assignedTo) {
        long equipmentId = equipmentId(assetCode);
        jdbcTemplate.update("insert into work_order "
                        + "(order_no, equipment_id, equipment_type, sla_class, source_type, fault_type_code, "
                        + "priority, status, title, assigned_to, dedup_key) "
                        + "values ('WO-MYSQL-OTHER-0001', ?, 'air_compressor', 'B', 'manual_report', "
                        + "'noise', 'medium', 'accepted', '二车间工单', ?, 'mysql:other:1')",
                equipmentId, assignedTo);
        Long id = jdbcTemplate.queryForObject(
                "select id from work_order where order_no = 'WO-MYSQL-OTHER-0001'", Long.class);
        return id == null ? 0L : id;
    }

    private void insertUser(String username, String displayName, String role, String workshop) {
        jdbcTemplate.update("insert into `user` "
                        + "(username, password_hash, display_name, role, workshop, enabled) "
                        + "select ?, password_hash, ?, ?, ?, 1 from `user` where username = 'technician1'",
                username, displayName, role, workshop);
    }

    private void assertInventoryInvariants() {
        List<Map<String, Object>> parts = jdbcTemplate.queryForList("select * from spare_part order by id");
        for (Map<String, Object> part : parts) {
            long partId = ((Number) part.get("id")).longValue();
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
            assertThat(reserved).as("I-02 reserved part %d", partId)
                    .isEqualByComparingTo(remainingReservations == null
                            ? BigDecimal.ZERO : remainingReservations);
            assertThat(available).as("I-06 available part %d", partId)
                    .isEqualByComparingTo(onHand.subtract(reserved));
            BigDecimal netFlow = jdbcTemplate.queryForObject(
                    "select coalesce(sum(case `type` when 'receive' then quantity "
                            + "when 'issue' then -quantity when 'return' then quantity else 0 end), 0) "
                            + "from stock_movement where part_id = ?",
                    BigDecimal.class, partId);
            assertThat(onHand).as("I-01/I-03 on_hand part %d", partId)
                    .isEqualByComparingTo(netFlow == null ? BigDecimal.ZERO : netFlow);
            BigDecimal issuedFlows = jdbcTemplate.queryForObject(
                    "select coalesce(sum(quantity), 0) from stock_movement "
                            + "where part_id = ? and `type` = 'issue'", BigDecimal.class, partId);
            BigDecimal returnedFlows = jdbcTemplate.queryForObject(
                    "select coalesce(sum(quantity), 0) from stock_movement "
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
        Integer badReservations = jdbcTemplate.queryForObject(
                "select count(*) from spare_part_reservation "
                        + "where quantity <= 0 or issued_quantity < 0 or released_quantity < 0 "
                        + "or returned_quantity < 0 "
                        + "or issued_quantity + released_quantity > quantity "
                        + "or returned_quantity > issued_quantity", Integer.class);
        assertThat(badReservations).isZero();
        Integer releasedWithRemaining = jdbcTemplate.queryForObject(
                "select count(*) from spare_part_reservation "
                        + "where status = 'released' "
                        + "and quantity - issued_quantity - released_quantity <> 0", Integer.class);
        assertThat(releasedWithRemaining).isZero();
    }

    private Long partId(String partCode) {
        return jdbcTemplate.queryForObject(
                "select id from spare_part where part_code = ?", Long.class, partCode);
    }

    private long equipmentId(String assetCode) {
        Long id = jdbcTemplate.queryForObject(
                "select id from equipment where asset_code = ?", Long.class, assetCode);
        return id == null ? 0L : id;
    }

    private long userId(String username) {
        Long id = jdbcTemplate.queryForObject(
                "select id from `user` where username = ?", Long.class, username);
        return id == null ? 0L : id;
    }

    private int countWhere(String table, String condition) {
        Integer value = jdbcTemplate.queryForObject(
                "select count(*) from " + table + " where " + condition, Integer.class);
        return value == null ? 0 : value;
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

    private static <T> ApiException assertThrowsApi(Supplier<T> action) {
        Throwable thrown = catchThrowable(action::get);
        assertThat(thrown).isInstanceOf(ApiException.class);
        return (ApiException) thrown;
    }

    private static final class FaultInjectingIdempotencyStore implements IdempotencyStore {

        private final IdempotencyStore delegate;
        private final DataSource dataSource;
        private final AtomicBoolean expireOwnerOnNextComplete = new AtomicBoolean(false);

        private FaultInjectingIdempotencyStore(IdempotencyStore delegate, DataSource dataSource) {
            this.delegate = delegate;
            this.dataSource = dataSource;
        }

        private void armOwnerExpiryOnNextComplete() {
            expireOwnerOnNextComplete.set(true);
        }

        @Override
        public IdempotencyClaimResult claim(IdempotencyClaimRequest request) {
            return delegate.claim(request);
        }

        @Override
        public boolean complete(long actorId, String endpoint, String idempotencyKey, String ownerToken,
                                int responseStatus, String responseBody, Instant completedAt) {
            if (expireOwnerOnNextComplete.compareAndSet(true, false)) {
                try (Connection connection = dataSource.getConnection();
                     var statement = connection.prepareStatement(
                             "update idempotency_record set owner_token = ?, lease_expires_at = ? "
                                     + "where actor_id = ? and endpoint = ? and idempotency_key = ? "
                                     + "and state = 'processing'")) {
                    statement.setString(1, "takeover-owner-token");
                    statement.setObject(2, LocalDateTime.ofInstant(
                            completedAt.minusSeconds(3600), ZoneOffset.UTC));
                    statement.setLong(3, actorId);
                    statement.setString(4, endpoint);
                    statement.setString(5, idempotencyKey);
                    int updated = statement.executeUpdate();
                    if (updated != 1) {
                        throw new IllegalStateException("Fault injection failed to expire owner token");
                    }
                } catch (Exception exception) {
                    throw new IllegalStateException("Fault injection failed", exception);
                }
            }
            return delegate.complete(
                    actorId, endpoint, idempotencyKey, ownerToken, responseStatus, responseBody, completedAt);
        }

        @Override
        public boolean deleteProcessing(long actorId, String endpoint, String idempotencyKey, String ownerToken) {
            return delegate.deleteProcessing(actorId, endpoint, idempotencyKey, ownerToken);
        }

        @Override
        public Optional<IdempotencyRecord> findByScope(long actorId, String endpoint, String idempotencyKey) {
            return delegate.findByScope(actorId, endpoint, idempotencyKey);
        }
    }

    private String reservationBody(long partId, String quantity) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("part_id", partId);
        body.put("quantity", quantity);
        return jsonMapper.writeValueAsString(body);
    }

    private void cleanupBusinessRows() {
        jdbcTemplate.update("delete from stock_movement");
        jdbcTemplate.update("delete from spare_part_reservation");
        jdbcTemplate.update("delete from repair_record");
        jdbcTemplate.update("delete from repair_cycle");
        jdbcTemplate.update("delete from safety_permit_check");
        jdbcTemplate.update("delete from safety_permit");
        jdbcTemplate.update("delete from work_order_source_event");
        jdbcTemplate.update("delete from work_order_status_history");
        jdbcTemplate.update("delete from downtime_work_order");
        jdbcTemplate.update("delete from downtime");
        jdbcTemplate.update("delete from equipment_event");
        jdbcTemplate.update("delete from idempotency_record");
        jdbcTemplate.update("delete from audit_log");
        jdbcTemplate.update("delete from work_order");
        jdbcTemplate.update("delete from work_order_no_seq");
        jdbcTemplate.update("delete from `user` where username in ('technician2', 'operator2', 'supervisor2')");
        jdbcTemplate.update("delete from spare_part where part_code not in ('SP-OIL-001', 'SP-FILTER-001')");
        jdbcTemplate.update("update spare_part set on_hand_quantity = 0, reserved_quantity = 0, "
                + "issued_quantity = 0, returned_quantity = 0");
        jdbcTemplate.update("update equipment set status = 'running'");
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

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseJson(Object raw) {
        if (raw == null) {
            return Map.of();
        }
        return jsonMapper.readValue(jsonText(raw), Map.class);
    }

    private static String jsonText(Object raw) {
        if (raw instanceof byte[] bytes) {
            return new String(bytes, StandardCharsets.UTF_8);
        }
        return String.valueOf(raw);
    }

    private static Instant timestamp(Object value) {
        if (value instanceof LocalDateTime localDateTime) {
            return localDateTime.toInstant(ZoneOffset.UTC);
        }
        if (value instanceof Timestamp timestamp) {
            return timestamp.toLocalDateTime().toInstant(ZoneOffset.UTC);
        }
        if (value instanceof OffsetDateTime offsetDateTime) {
            return offsetDateTime.toInstant();
        }
        throw new IllegalArgumentException("Unsupported timestamp value: " + value);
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
