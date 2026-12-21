package com.equipops.repair.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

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
import java.util.concurrent.atomic.AtomicInteger;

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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import com.equipops.bootstrap.DatabaseSeeder;
import com.equipops.catalog.CatalogRepository;
import com.equipops.downtime.DowntimeRepository;
import com.equipops.downtime.DowntimeRepository.DowntimeRecord;
import com.equipops.downtime.DowntimeRepository.NewDowntime;
import com.equipops.inventory.InventoryService;
import com.equipops.repair.RepairRepository;
import com.equipops.repair.WorkOrderCancelService;
import com.equipops.shared.audit.AuditRecorder;
import com.equipops.shared.canonical.HashService;
import com.equipops.shared.idempotency.SpringIdempotencyTransactionRunner;
import com.equipops.shared.security.JwtTokenService;
import com.equipops.shared.security.Role;
import com.equipops.testsupport.MutableClock;
import com.equipops.testsupport.OpenApiSchemaValidator;
import com.equipops.workorder.WorkOrderActor;
import com.equipops.workorder.WorkOrderRepository;

import tools.jackson.databind.json.JsonMapper;

/**
 * Real MySQL 8.4 verification of work-order cancellation: locked rows,
 * persisted work_order/pause/reservation/movement/downtime/audit/idempotency
 * rows, stock invariants and C-08/C-18/C-19 concurrency. Skipped when Docker
 * is not available.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "JWT_SECRET=mysql-cancel-jwt-secret-at-least-32-bytes-long"
        })
@Import(WorkOrderCancelMySqlIntegrationTest.TestClockConfig.class)
class WorkOrderCancelMySqlIntegrationTest {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");
    private static final Instant T1 = T0.plusSeconds(300);
    private static final Instant T2 = T0.plusSeconds(600);
    private static final Instant T3 = T0.plusSeconds(900);
    private static final Instant T5 = T0.plusSeconds(1500);
    private static final Instant T6 = T0.plusSeconds(1800);
    private static final String PASSWORD = "DemoPass123";
    private static final String CANCEL_ENDPOINT = "POST /api/work-orders/{id}/cancel";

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
    private final AtomicInteger keySequence = new AtomicInteger();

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
    private WorkOrderRepository workOrderRepository;

    @Autowired
    private CatalogRepository catalogRepository;

    @Autowired
    private DowntimeRepository downtimeRepository;

    @Autowired
    private RepairRepository repairRepository;

    @Autowired
    private InventoryService inventoryService;

    @Autowired
    private AuditRecorder auditRecorder;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private long operatorId;
    private long technicianId;
    private long supervisorId;
    private long storekeeperId;
    private String operatorToken;
    private String technicianToken;
    private String supervisorToken;
    private String storekeeperToken;

    @BeforeEach
    void resetDatabaseAndClock() throws Exception {
        clock.setInstant(T0);
        keySequence.set(0);
        cleanupBusinessRows();
        DatabaseSeeder.seed(dataSource, PASSWORD);
        operatorId = userId("operator1");
        technicianId = userId("technician1");
        supervisorId = userId("supervisor1");
        storekeeperId = userId("storekeeper1");
        operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        storekeeperToken = token(storekeeperId, "storekeeper1", Role.STOREKEEPER, null);
    }

    @Test
    void cancelPausedOrderPersistsPauseSnapshotDowntimeAuditIdempotencyAndC08() throws Exception {
        long workOrderId = createManualOrder(operatorToken, "CP-01-002", "overheat", "暂停中取消", true);
        String path = "/api/work-orders/" + workOrderId + "/cancel";
        String validBody = "{\"reason\":\"工单撤销\"}";

        for (String forbiddenToken : List.of(operatorToken, technicianToken, storekeeperToken)) {
            HttpResponse<String> forbidden = postJson(path, validBody, forbiddenToken,
                    nextKey("mysql-cancel-forbid"), Map.of());
            assertThat(forbidden.statusCode()).isEqualTo(403);
            assertThat(json(forbidden).get("code")).isEqualTo("FORBIDDEN");
        }
        assertThat(countWhere("idempotency_record", "endpoint = '" + CANCEL_ENDPOINT + "'")).isZero();

        HttpResponse<String> missingKey = postJson(path, validBody, supervisorToken, null, Map.of());
        assertThat(missingKey.statusCode()).isEqualTo(400);
        assertThat(json(missingKey).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");

        dispatchOrder(workOrderId);
        acceptOrder(workOrderId);
        confirmC(workOrderId);

        clock.setInstant(T2);
        HttpResponse<String> paused = postJson("/api/work-orders/" + workOrderId + "/pause",
                "{\"reason\":\"waiting_parts\",\"note\":\"等空气滤芯\"}", technicianToken,
                nextKey("mysql-cancel-pause"), Map.of());
        assertThat(paused.statusCode()).isEqualTo(200);
        Map<String, Object> pauseBefore = jdbcTemplate.queryForMap(
                "select * from work_order_pause where work_order_id = ?", workOrderId);
        assertThat(timestamp(pauseBefore.get("started_at"))).isEqualTo(T2);
        assertThat(pauseBefore.get("ended_at")).isNull();
        assertThat(countWhere("repair_cycle", "work_order_id = " + workOrderId)).isZero();

        byte[] invalidUtf8Body = jsonWithInvalidUtf8Byte("{\"reason\":\"撤销", "\"}");
        HttpResponse<String> invalidUtf8NoKey = postBytes(path, invalidUtf8Body, supervisorToken,
                null, Map.of());
        assertThat(invalidUtf8NoKey.statusCode()).isEqualTo(400);
        assertThat(json(invalidUtf8NoKey).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        HttpResponse<String> invalidUtf8 = postBytes(path, invalidUtf8Body, supervisorToken,
                "mysql-cancel-utf8-0001", Map.of());
        assertThat(invalidUtf8.statusCode()).isEqualTo(400);
        assertThat(json(invalidUtf8).get("code")).isEqualTo("VALIDATION_ERROR");
        assertThat(countWhere("idempotency_record", "idempotency_key = 'mysql-cancel-utf8-0001'")).isZero();
        assertThat(countWhere("audit_log", "action = 'work_order.cancelled'")).isZero();
        assertThat(jdbcTemplate.queryForObject("select status from work_order where id = ?",
                String.class, workOrderId)).isEqualTo("paused");
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from work_order_pause where work_order_id = ? and ended_at is null",
                Integer.class, workOrderId)).isEqualTo(1);

        clock.setInstant(T5);
        HttpResponse<String> cancelled = postJson(path, validBody, supervisorToken,
                "mysql-cancel-0001", Map.of("X-Trace-Id", "trace-mysql-cancel-0001"));
        assertThat(cancelled.statusCode()).isEqualTo(200);
        assertThat(cancelled.headers().firstValue("Idempotent-Replay")).isEmpty();
        OpenApiSchemaValidator.validate("WorkOrderActionResult", cancelled.body());
        Map<String, Object> cancelBody = json(cancelled);
        assertThat(cancelBody.keySet()).containsExactlyInAnyOrder(
                "work_order_id", "order_no", "status", "updated_at", "cancel_reason");
        assertThat(((Number) cancelBody.get("work_order_id")).longValue()).isEqualTo(workOrderId);
        assertThat(cancelBody.get("status")).isEqualTo("cancelled");
        assertThat(cancelBody.get("updated_at")).isEqualTo("2026-12-17T01:25:00Z");
        assertThat(cancelBody.get("cancel_reason")).isEqualTo("工单撤销");

        Map<String, Object> orderRow = jdbcTemplate.queryForMap(
                "select * from work_order where id = ?", workOrderId);
        assertThat(orderRow.get("status")).isEqualTo("cancelled");
        assertThat(orderRow.get("cancel_reason")).isEqualTo("工单撤销");
        assertThat(timestamp(orderRow.get("updated_at"))).isEqualTo(T5);
        assertThat(timestamp(orderRow.get("pause_started_at"))).isEqualTo(T2);
        assertThat(timestamp(orderRow.get("pause_ended_at"))).isEqualTo(T5);
        assertThat(orderRow.get("paused_from_status")).isEqualTo("accepted");
        assertThat(orderRow.get("pause_reason")).isEqualTo("waiting_parts");
        assertThat(orderRow.get("pause_note")).isEqualTo("等空气滤芯");
        assertThat(orderRow.get("active_dedup_key")).isNull();
        assertThat(orderRow.get("start_repair_at")).isNull();
        assertThat(orderRow.get("submit_acceptance_at")).isNull();
        assertThat(orderRow.get("first_submitted_at")).isNull();
        assertThat(orderRow.get("accepted_acceptance_at")).isNull();
        assertThat(orderRow.get("closed_at")).isNull();

        Map<String, Object> pauseRow = jdbcTemplate.queryForMap(
                "select * from work_order_pause where work_order_id = ?", workOrderId);
        assertThat(pauseRow.get("paused_from_status")).isEqualTo("accepted");
        assertThat(pauseRow.get("reason")).isEqualTo("waiting_parts");
        assertThat(pauseRow.get("note")).isEqualTo("等空气滤芯");
        assertThat(timestamp(pauseRow.get("started_at"))).isEqualTo(T2);
        assertThat(timestamp(pauseRow.get("ended_at"))).isEqualTo(T5);
        assertThat(((Number) pauseRow.get("duration_seconds")).longValue()).isEqualTo(900L);
        assertThat(countWhere("work_order_pause",
                "work_order_id = " + workOrderId + " and ended_at is null")).isZero();
        assertThat(countWhere("work_order_pause", "work_order_id = " + workOrderId)).isEqualTo(1);
        assertThat(countWhere("repair_cycle", "work_order_id = " + workOrderId)).isZero();

        List<Map<String, Object>> history = jdbcTemplate.queryForList(
                "select * from work_order_status_history where work_order_id = ? order by id asc",
                workOrderId);
        assertThat(history.stream().map(row -> row.get("to_status")).toList())
                .containsExactly("pending_dispatch", "assigned", "accepted", "paused", "cancelled");
        assertThat(timestamp(history.get(3).get("left_at"))).isEqualTo(T5);
        Map<String, Object> cancelHistory = history.get(4);
        assertThat(cancelHistory.get("from_status")).isEqualTo("paused");
        assertThat(((Number) cancelHistory.get("operator_id")).longValue()).isEqualTo(supervisorId);
        assertThat(timestamp(cancelHistory.get("entered_at"))).isEqualTo(T5);
        assertThat(cancelHistory.get("left_at")).isNull();

        long equipmentId = equipmentId("CP-01-002");
        Map<String, Object> downtimeRow = jdbcTemplate.queryForMap(
                "select * from downtime where equipment_id = ? order by id desc limit 1", equipmentId);
        assertThat(downtimeRow.get("status")).isEqualTo("ended");
        assertThat(timestamp(downtimeRow.get("started_at"))).isEqualTo(T0);
        assertThat(timestamp(downtimeRow.get("ended_at"))).isEqualTo(T5);
        Map<String, Object> linkRow = jdbcTemplate.queryForMap(
                "select * from downtime_work_order where work_order_id = ?", workOrderId);
        assertThat(linkRow.get("relation_type")).isEqualTo("primary");
        Map<String, Object> equipmentRow = jdbcTemplate.queryForMap(
                "select status, updated_at from equipment where id = ?", equipmentId);
        assertThat(equipmentRow.get("status")).isEqualTo("running");
        assertThat(timestamp(equipmentRow.get("updated_at"))).isEqualTo(T5);

        Map<String, Object> cancelAudit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'work_order.cancelled' and object_id = ?",
                workOrderId);
        assertThat(((Number) cancelAudit.get("actor_id")).longValue()).isEqualTo(supervisorId);
        assertThat(cancelAudit.get("actor_role")).isEqualTo("supervisor");
        assertThat(cancelAudit.get("object_type")).isEqualTo("work_order");
        assertThat(cancelAudit.get("trace_id")).isEqualTo("trace-mysql-cancel-0001");
        assertThat(timestamp(cancelAudit.get("created_at"))).isEqualTo(T5);
        Map<String, Object> cancelBefore = parseJson(cancelAudit.get("before"));
        Map<String, Object> cancelAfter = parseJson(cancelAudit.get("after"));
        assertThat(cancelBefore).containsExactlyInAnyOrderEntriesOf(Map.of("status", "paused"));
        assertThat(cancelAfter.keySet()).containsExactlyInAnyOrder(
                "status", "cancel_reason", "pause_closed", "released_reservation_ids",
                "auto_returned", "downtime_result", "equipment_status");
        assertThat(cancelAfter)
                .containsEntry("status", "cancelled")
                .containsEntry("cancel_reason", "工单撤销")
                .containsEntry("pause_closed", true)
                .containsEntry("released_reservation_ids", List.of())
                .containsEntry("auto_returned", List.of())
                .containsEntry("downtime_result", "ended")
                .containsEntry("equipment_status", "running");

        Map<String, Object> idemRecord = jdbcTemplate.queryForMap(
                "select * from idempotency_record where actor_id = ? and endpoint = ? "
                        + "and idempotency_key = 'mysql-cancel-0001'",
                supervisorId, CANCEL_ENDPOINT);
        assertThat(idemRecord.get("state")).isEqualTo("completed");
        assertThat(((Number) idemRecord.get("response_status")).intValue()).isEqualTo(200);
        assertThat(idemRecord.get("request_hash")).isEqualTo(
                HashService.requestHash("POST", path, null, validBody));
        assertThat(jsonText(idemRecord.get("response_body"))).contains("cancelled");

        HttpResponse<String> replay = postJson(path, "{ \"reason\" : \"工单撤销\" }",
                supervisorToken, "mysql-cancel-0001", Map.of());
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(replay)).isEqualTo(cancelBody);
        assertThat(countWhere("audit_log", "action = 'work_order.cancelled'")).isEqualTo(1);
        assertThat(countWhere("work_order_pause", "work_order_id = " + workOrderId)).isEqualTo(1);

        for (String invalidReplayBody : List.of("{\"reason\":123}", "{\"reason\":{\"x\":1}}")) {
            HttpResponse<String> invalidReplay = postJson(path, invalidReplayBody, supervisorToken,
                    "mysql-cancel-0001", Map.of());
            assertThat(invalidReplay.statusCode()).isEqualTo(400);
            assertThat(json(invalidReplay).get("code")).isEqualTo("VALIDATION_ERROR");
        }
        Map<String, Object> idemAfterInvalid = jdbcTemplate.queryForMap(
                "select state, response_status from idempotency_record where actor_id = ? "
                        + "and endpoint = ? and idempotency_key = 'mysql-cancel-0001'",
                supervisorId, CANCEL_ENDPOINT);
        assertThat(idemAfterInvalid.get("state")).isEqualTo("completed");
        assertThat(((Number) idemAfterInvalid.get("response_status")).intValue()).isEqualTo(200);
        HttpResponse<String> conflict = postJson(path, "{\"reason\":\"另一个原因\"}",
                supervisorToken, "mysql-cancel-0001", Map.of());
        assertThat(conflict.statusCode()).isEqualTo(409);
        assertThat(json(conflict).get("code")).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
        HttpResponse<String> repeatWithNewKey = postJson(path, "{\"reason\":\"再次取消\"}",
                supervisorToken, "mysql-cancel-0002", Map.of());
        assertThat(repeatWithNewKey.statusCode()).isEqualTo(409);
        assertThat(json(repeatWithNewKey).get("code")).isEqualTo("INVALID_TRANSITION");
        assertThat(countWhere("audit_log", "action = 'work_order.transition_rejected'")).isEqualTo(1);
        assertThat(countWhere("idempotency_record",
                "idempotency_key = 'mysql-cancel-0002'")).isZero();

        clock.setInstant(T6);
        long newOrderId = createManualOrder(operatorToken, "CP-01-002", "overheat", "取消后重新报修", false);
        assertThat(newOrderId).isNotEqualTo(workOrderId);
        Map<String, Object> newOrderRow = jdbcTemplate.queryForMap(
                "select status, active_dedup_key from work_order where id = ?", newOrderId);
        assertThat(newOrderRow.get("status")).isEqualTo("pending_dispatch");
        assertThat(newOrderRow.get("active_dedup_key")).isNotNull();
        assertThat(countWhere("downtime",
                "equipment_id = " + equipmentId + " and status = 'active'")).isZero();
    }

    @Test
    void cancelClosureReleasesAndReturnsReservationsPersistsRowsAndInvariants() throws Exception {
        long partId = sparePartId("SP-OIL-001");
        long workOrderId = createManualOrder(operatorToken, "CP-01-002", "noise",
                "已接单部分发料后取消", true);
        clock.setInstant(T1);
        dispatchOrder(workOrderId);
        acceptOrder(workOrderId);
        clock.setInstant(T2);
        long reservationId = reserve(workOrderId, partId, "2.00");
        clock.setInstant(T3);
        assertThat(postJson("/api/reservations/" + reservationId + "/issue",
                "{\"quantity\":\"1.00\"}", storekeeperToken, nextKey("mysql-caseA-issue"), Map.of())
                .statusCode()).isEqualTo(200);

        clock.setInstant(T5);
        HttpResponse<String> cancelled = postJson(
                "/api/work-orders/" + workOrderId + "/cancel",
                "{\"reason\":\"重复报修，取消\"}", supervisorToken,
                "mysql-caseA-cancel-0001", Map.of("X-Trace-Id", "trace-mysql-caseA-cancel"));
        assertThat(cancelled.statusCode()).isEqualTo(200);
        assertThat(json(cancelled).get("status")).isEqualTo("cancelled");

        Map<String, Object> orderRow = jdbcTemplate.queryForMap(
                "select * from work_order where id = ?", workOrderId);
        assertThat(orderRow.get("status")).isEqualTo("cancelled");
        assertThat(orderRow.get("cancel_reason")).isEqualTo("重复报修，取消");
        assertThat(orderRow.get("active_dedup_key")).isNull();
        assertThat(orderRow.get("paused_from_status")).isNull();
        assertThat(orderRow.get("pause_reason")).isNull();
        assertThat(orderRow.get("pause_note")).isNull();
        assertThat(orderRow.get("pause_started_at")).isNull();
        assertThat(orderRow.get("pause_ended_at")).isNull();
        assertThat(timestamp(orderRow.get("updated_at"))).isEqualTo(T5);

        Map<String, Object> partRow = jdbcTemplate.queryForMap(
                "select * from spare_part where id = ?", partId);
        assertThat((BigDecimal) partRow.get("on_hand_quantity")).isEqualByComparingTo("3.00");
        assertThat((BigDecimal) partRow.get("reserved_quantity")).isEqualByComparingTo("0.00");
        assertThat((BigDecimal) partRow.get("available_quantity")).isEqualByComparingTo("3.00");
        assertThat((BigDecimal) partRow.get("issued_quantity")).isEqualByComparingTo("1.00");
        assertThat((BigDecimal) partRow.get("returned_quantity")).isEqualByComparingTo("1.00");

        Map<String, Object> reservationRow = jdbcTemplate.queryForMap(
                "select * from spare_part_reservation where id = ?", reservationId);
        assertThat(reservationRow.get("status")).isEqualTo("returned");
        assertThat((BigDecimal) reservationRow.get("quantity")).isEqualByComparingTo("2.00");
        assertThat((BigDecimal) reservationRow.get("issued_quantity")).isEqualByComparingTo("1.00");
        assertThat((BigDecimal) reservationRow.get("released_quantity")).isEqualByComparingTo("1.00");
        assertThat((BigDecimal) reservationRow.get("returned_quantity")).isEqualByComparingTo("1.00");
        assertThat(timestamp(reservationRow.get("updated_at"))).isEqualTo(T5);
        assertThat(countWhere("spare_part_reservation",
                "work_order_id = " + workOrderId + " and status in ('active', 'partially_issued')"))
                .isZero();

        List<Map<String, Object>> movements = jdbcTemplate.queryForList(
                "select * from stock_movement where part_id = ? order by id asc", partId);
        assertThat(movements.stream().map(row -> row.get("type")).toList())
                .containsExactly("receive", "issue", "return");
        Map<String, Object> returnMovement = movements.get(2);
        assertThat((BigDecimal) returnMovement.get("quantity")).isEqualByComparingTo("1.00");
        assertThat(((Number) returnMovement.get("work_order_id")).longValue()).isEqualTo(workOrderId);
        assertThat(((Number) returnMovement.get("reservation_id")).longValue()).isEqualTo(reservationId);
        assertThat(((Number) returnMovement.get("operator_id")).longValue()).isEqualTo(supervisorId);
        assertThat(returnMovement.get("note")).isNull();
        assertThat(timestamp(returnMovement.get("created_at"))).isEqualTo(T5);

        Map<String, Object> releaseAudit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'spare_part.released' and object_id = ?",
                workOrderId);
        assertThat(((Number) releaseAudit.get("actor_id")).longValue()).isEqualTo(supervisorId);
        assertThat(releaseAudit.get("actor_role")).isEqualTo("supervisor");
        assertThat(releaseAudit.get("object_type")).isEqualTo("work_order");
        assertThat(timestamp(releaseAudit.get("created_at"))).isEqualTo(T5);
        Map<String, Object> releaseAfter = parseJson(releaseAudit.get("after"));
        assertThat(((Number) releaseAfter.get("part_id")).longValue()).isEqualTo(partId);
        assertThat(((Number) releaseAfter.get("reservation_id")).longValue()).isEqualTo(reservationId);
        assertThat(releaseAfter)
                .containsEntry("quantity", "1.00")
                .containsEntry("reservation_released_quantity", "1.00")
                .containsEntry("reservation_issued_quantity", "1.00")
                .containsEntry("reservation_returned_quantity", "0.00")
                .containsEntry("reservation_status", "released")
                .containsEntry("reserved_quantity", "0.00")
                .containsEntry("on_hand_quantity", "2.00");

        Map<String, Object> returnAudit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'spare_part.returned' and object_id = ?",
                workOrderId);
        assertThat(((Number) returnAudit.get("actor_id")).longValue()).isEqualTo(supervisorId);
        assertThat(returnAudit.get("actor_role")).isEqualTo("supervisor");
        assertThat(returnAudit.get("object_type")).isEqualTo("work_order");
        assertThat(timestamp(returnAudit.get("created_at"))).isEqualTo(T5);
        Map<String, Object> returnAfter = parseJson(returnAudit.get("after"));
        assertThat(((Number) returnAfter.get("part_id")).longValue()).isEqualTo(partId);
        assertThat(((Number) returnAfter.get("reservation_id")).longValue()).isEqualTo(reservationId);
        assertThat(returnAfter)
                .containsEntry("quantity", "1.00")
                .containsEntry("reservation_status", "returned")
                .containsEntry("reservation_issued_quantity", "1.00")
                .containsEntry("reservation_returned_quantity", "1.00")
                .containsEntry("reservation_released_quantity", "1.00")
                .containsEntry("returned_quantity", "1.00")
                .containsEntry("on_hand_quantity", "3.00")
                .containsEntry("reserved_quantity", "0.00");
        assertThat(((Number) returnAfter.get("movement_id")).longValue())
                .isEqualTo(((Number) returnMovement.get("id")).longValue());

        Map<String, Object> cancelAudit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'work_order.cancelled' and object_id = ?",
                workOrderId);
        Map<String, Object> cancelBefore = parseJson(cancelAudit.get("before"));
        Map<String, Object> cancelAfter = parseJson(cancelAudit.get("after"));
        assertThat(cancelBefore).containsExactlyInAnyOrderEntriesOf(Map.of("status", "accepted"));
        assertThat(cancelAfter.keySet()).containsExactlyInAnyOrder(
                "status", "cancel_reason", "pause_closed", "released_reservation_ids",
                "auto_returned", "downtime_result", "equipment_status");
        assertThat(cancelAfter)
                .containsEntry("status", "cancelled")
                .containsEntry("cancel_reason", "重复报修，取消")
                .containsEntry("pause_closed", false)
                .containsEntry("downtime_result", "ended")
                .containsEntry("equipment_status", "running");
        assertThat((List<?>) cancelAfter.get("released_reservation_ids")).hasSize(1);
        assertThat(((Number) ((List<?>) cancelAfter.get("released_reservation_ids")).getFirst()).longValue())
                .isEqualTo(reservationId);
        List<?> autoReturned = (List<?>) cancelAfter.get("auto_returned");
        assertThat(autoReturned).hasSize(1);
        Map<String, Object> autoReturnedEntry = (Map<String, Object>) autoReturned.getFirst();
        assertThat(((Number) autoReturnedEntry.get("reservation_id")).longValue())
                .isEqualTo(reservationId);
        assertThat(autoReturnedEntry.get("quantity")).isEqualTo("1.00");

        long equipmentId = equipmentId("CP-01-002");
        Map<String, Object> downtimeRow = jdbcTemplate.queryForMap(
                "select * from downtime where equipment_id = ? order by id desc limit 1", equipmentId);
        assertThat(downtimeRow.get("status")).isEqualTo("ended");
        assertThat(timestamp(downtimeRow.get("ended_at"))).isEqualTo(T5);
        Map<String, Object> equipmentRow = jdbcTemplate.queryForMap(
                "select status, updated_at from equipment where id = ?", equipmentId);
        assertThat(equipmentRow.get("status")).isEqualTo("running");
        assertThat(timestamp(equipmentRow.get("updated_at"))).isEqualTo(T5);
        List<Map<String, Object>> history = jdbcTemplate.queryForList(
                "select * from work_order_status_history where work_order_id = ? order by id asc",
                workOrderId);
        assertThat(history.stream().map(row -> row.get("to_status")).toList())
                .containsExactly("pending_dispatch", "assigned", "accepted", "cancelled");
        assertInventoryInvariants(partId);

        Map<String, Object> idemRecord = jdbcTemplate.queryForMap(
                "select * from idempotency_record where actor_id = ? and endpoint = ? "
                        + "and idempotency_key = 'mysql-caseA-cancel-0001'",
                supervisorId, CANCEL_ENDPOINT);
        assertThat(idemRecord.get("state")).isEqualTo("completed");
        assertThat(((Number) idemRecord.get("response_status")).intValue()).isEqualTo(200);
    }

    @Test
    void cancelClosureCoversActivePartiallyIssuedIssuedReleasedTogether() throws Exception {
        long oilId = sparePartId("SP-OIL-001");
        long filterId = sparePartId("SP-FILTER-001");
        HttpResponse<String> received = postJson("/api/spare-parts/" + filterId + "/receive",
                "{\"quantity\":\"3.00\",\"note\":\"测试入库\"}", storekeeperToken,
                nextKey("mysql-combo-receive"), Map.of());
        assertThat(received.statusCode()).isEqualTo(200);

        long workOrderId = createManualOrder(operatorToken, "CP-01-002", "overheat",
                "组合取消", false);
        dispatchOrder(workOrderId);
        acceptOrder(workOrderId);

        long activeId = reserve(workOrderId, oilId, "1.00");
        long partialId = reserve(workOrderId, oilId, "2.00");
        assertThat(postJson("/api/reservations/" + partialId + "/issue",
                "{\"quantity\":\"1.00\"}", storekeeperToken, nextKey("mysql-combo-issue"), Map.of())
                .statusCode()).isEqualTo(200);
        long issuedId = reserve(workOrderId, filterId, "1.00");
        assertThat(postJson("/api/reservations/" + issuedId + "/issue",
                "{\"quantity\":\"1.00\"}", storekeeperToken, nextKey("mysql-combo-issue"), Map.of())
                .statusCode()).isEqualTo(200);
        long releasedWithIssueId = reserve(workOrderId, filterId, "2.00");
        assertThat(postJson("/api/reservations/" + releasedWithIssueId + "/issue",
                "{\"quantity\":\"1.00\"}", storekeeperToken, nextKey("mysql-combo-issue"), Map.of())
                .statusCode()).isEqualTo(200);
        assertThat(postJson("/api/reservations/" + releasedWithIssueId + "/release",
                null, supervisorToken, nextKey("mysql-combo-release"), Map.of()).statusCode())
                .isEqualTo(200);
        long releasedNoIssueId = reserve(workOrderId, filterId, "1.00");
        assertThat(postJson("/api/reservations/" + releasedNoIssueId + "/release",
                null, supervisorToken, nextKey("mysql-combo-release"), Map.of()).statusCode())
                .isEqualTo(200);

        clock.setInstant(T5);
        HttpResponse<String> cancelled = postJson(
                "/api/work-orders/" + workOrderId + "/cancel",
                "{\"reason\":\"组合取消\"}", supervisorToken, nextKey("mysql-combo-cancel"), Map.of());
        assertThat(cancelled.statusCode()).isEqualTo(200);

        assertThat(reservationRow(activeId))
                .containsEntry("status", "released");
        Map<String, Object> activeRow = reservationRow(activeId);
        assertThat((BigDecimal) activeRow.get("issued_quantity")).isEqualByComparingTo("0.00");
        assertThat((BigDecimal) activeRow.get("released_quantity")).isEqualByComparingTo("1.00");
        assertThat((BigDecimal) activeRow.get("returned_quantity")).isEqualByComparingTo("0.00");
        Map<String, Object> partialRow = reservationRow(partialId);
        assertThat(partialRow.get("status")).isEqualTo("returned");
        assertThat((BigDecimal) partialRow.get("issued_quantity")).isEqualByComparingTo("1.00");
        assertThat((BigDecimal) partialRow.get("released_quantity")).isEqualByComparingTo("1.00");
        assertThat((BigDecimal) partialRow.get("returned_quantity")).isEqualByComparingTo("1.00");
        Map<String, Object> issuedRow = reservationRow(issuedId);
        assertThat(issuedRow.get("status")).isEqualTo("returned");
        assertThat((BigDecimal) issuedRow.get("issued_quantity")).isEqualByComparingTo("1.00");
        assertThat((BigDecimal) issuedRow.get("released_quantity")).isEqualByComparingTo("0.00");
        assertThat((BigDecimal) issuedRow.get("returned_quantity")).isEqualByComparingTo("1.00");
        Map<String, Object> releasedWithIssueRow = reservationRow(releasedWithIssueId);
        assertThat(releasedWithIssueRow.get("status")).isEqualTo("returned");
        assertThat((BigDecimal) releasedWithIssueRow.get("issued_quantity")).isEqualByComparingTo("1.00");
        assertThat((BigDecimal) releasedWithIssueRow.get("released_quantity")).isEqualByComparingTo("1.00");
        assertThat((BigDecimal) releasedWithIssueRow.get("returned_quantity")).isEqualByComparingTo("1.00");
        Map<String, Object> releasedNoIssueRow = reservationRow(releasedNoIssueId);
        assertThat(releasedNoIssueRow.get("status")).isEqualTo("released");
        assertThat((BigDecimal) releasedNoIssueRow.get("issued_quantity")).isEqualByComparingTo("0.00");
        assertThat((BigDecimal) releasedNoIssueRow.get("released_quantity")).isEqualByComparingTo("1.00");
        assertThat((BigDecimal) releasedNoIssueRow.get("returned_quantity")).isEqualByComparingTo("0.00");
        assertThat(countWhere("spare_part_reservation",
                "work_order_id = " + workOrderId + " and status in ('active', 'partially_issued')"))
                .isZero();

        Map<String, Object> oilRow = jdbcTemplate.queryForMap(
                "select * from spare_part where id = ?", oilId);
        assertThat((BigDecimal) oilRow.get("on_hand_quantity")).isEqualByComparingTo("3.00");
        assertThat((BigDecimal) oilRow.get("reserved_quantity")).isEqualByComparingTo("0.00");
        assertThat((BigDecimal) oilRow.get("available_quantity")).isEqualByComparingTo("3.00");
        assertThat((BigDecimal) oilRow.get("issued_quantity")).isEqualByComparingTo("1.00");
        assertThat((BigDecimal) oilRow.get("returned_quantity")).isEqualByComparingTo("1.00");
        Map<String, Object> filterRow = jdbcTemplate.queryForMap(
                "select * from spare_part where id = ?", filterId);
        assertThat((BigDecimal) filterRow.get("on_hand_quantity")).isEqualByComparingTo("3.00");
        assertThat((BigDecimal) filterRow.get("reserved_quantity")).isEqualByComparingTo("0.00");
        assertThat((BigDecimal) filterRow.get("available_quantity")).isEqualByComparingTo("3.00");
        assertThat((BigDecimal) filterRow.get("issued_quantity")).isEqualByComparingTo("2.00");
        assertThat((BigDecimal) filterRow.get("returned_quantity")).isEqualByComparingTo("2.00");

        assertThat(jdbcTemplate.queryForList(
                "select * from stock_movement where part_id = ? order by id asc", oilId)
                .stream().map(row -> row.get("type")).toList())
                .containsExactly("receive", "issue", "return");
        List<Map<String, Object>> filterMovements = jdbcTemplate.queryForList(
                "select * from stock_movement where part_id = ? order by id asc", filterId);
        assertThat(filterMovements.stream().map(row -> row.get("type")).toList())
                .containsExactly("receive", "issue", "issue", "return", "return");
        for (Map<String, Object> movement : filterMovements) {
            if ("return".equals(movement.get("type"))) {
                assertThat(((Number) movement.get("operator_id")).longValue()).isEqualTo(supervisorId);
                assertThat(((Number) movement.get("work_order_id")).longValue()).isEqualTo(workOrderId);
                assertThat(timestamp(movement.get("created_at"))).isEqualTo(T5);
            }
        }

        Map<String, Object> cancelAudit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'work_order.cancelled' and object_id = ?",
                workOrderId);
        Map<String, Object> cancelAfter = parseJson(cancelAudit.get("after"));
        List<?> releasedIds = (List<?>) cancelAfter.get("released_reservation_ids");
        assertThat(releasedIds).hasSize(2);
        assertThat(((Number) releasedIds.get(0)).longValue()).isEqualTo(activeId);
        assertThat(((Number) releasedIds.get(1)).longValue()).isEqualTo(partialId);
        List<?> autoReturned = (List<?>) cancelAfter.get("auto_returned");
        assertThat(autoReturned).hasSize(3);
        assertThat(((Number) ((Map<String, Object>) autoReturned.get(0)).get("reservation_id")).longValue())
                .isEqualTo(partialId);
        assertThat(((Map<String, Object>) autoReturned.get(0)).get("quantity")).isEqualTo("1.00");
        assertThat(((Number) ((Map<String, Object>) autoReturned.get(1)).get("reservation_id")).longValue())
                .isEqualTo(issuedId);
        assertThat(((Map<String, Object>) autoReturned.get(1)).get("quantity")).isEqualTo("1.00");
        assertThat(((Number) ((Map<String, Object>) autoReturned.get(2)).get("reservation_id")).longValue())
                .isEqualTo(releasedWithIssueId);
        assertThat(((Map<String, Object>) autoReturned.get(2)).get("quantity")).isEqualTo("1.00");
        assertThat(cancelAfter)
                .containsEntry("pause_closed", false)
                .containsEntry("downtime_result", "none")
                .containsEntry("equipment_status", "running");
        assertThat(countWhere("audit_log", "action = 'spare_part.returned' and object_id = " + workOrderId))
                .isEqualTo(3);
        assertThat(countWhere("audit_log", "action = 'spare_part.released' and object_id = " + workOrderId))
                .isEqualTo(4);
        assertInventoryInvariants(oilId);
        assertInventoryInvariants(filterId);
    }

    @Test
    void cancelDowntimePrimaryPromotionLinkedCancelAndEndedDowntimeUnchanged() throws Exception {
        long primaryId = createManualOrder(operatorToken, "CP-01-002", "overheat", "主工单", true);
        clock.setInstant(T1);
        long earliestLinkedId = createManualOrder(operatorToken, "CP-01-002", "noise", "最早关联", false);
        clock.setInstant(T2);
        long laterLinkedId = createManualOrder(operatorToken, "CP-01-002", "vibration", "较晚关联", false);
        dispatchOrder(earliestLinkedId);
        acceptOrder(earliestLinkedId);
        confirmC(earliestLinkedId);
        clock.setInstant(T3);
        HttpResponse<String> started = postJson(
                "/api/work-orders/" + earliestLinkedId + "/start",
                "{\"expected_permit_version\":1}", technicianToken, nextKey("mysql-promote-start"), Map.of());
        assertThat(started.statusCode()).isEqualTo(200);
        long equipmentId = equipmentId("CP-01-002");
        long downtimeId = jdbcTemplate.queryForObject(
                "select id from downtime where equipment_id = ? and status = 'active'",
                Long.class, equipmentId);
        assertThat(jdbcTemplate.queryForObject("select status from equipment where id = ?",
                String.class, equipmentId)).isEqualTo("maintenance");

        clock.setInstant(T5);
        HttpResponse<String> cancelPrimary = postJson(
                "/api/work-orders/" + primaryId + "/cancel",
                "{\"reason\":\"取消主工单\"}", supervisorToken, nextKey("mysql-promote-cancel"), Map.of());
        assertThat(cancelPrimary.statusCode()).isEqualTo(200);
        assertThat(downtimeRelations(downtimeId))
                .containsEntry(primaryId, "linked")
                .containsEntry(earliestLinkedId, "primary")
                .containsEntry(laterLinkedId, "linked");
        assertThat(countWhere("downtime_work_order",
                "downtime_id = " + downtimeId + " and relation_type = 'primary'")).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("select status from downtime where id = ?",
                String.class, downtimeId)).isEqualTo("active");
        assertThat(jdbcTemplate.queryForObject("select status from equipment where id = ?",
                String.class, equipmentId)).isEqualTo("maintenance");
        Map<String, Object> primaryCancelAudit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'work_order.cancelled' and object_id = ?",
                primaryId);
        Map<String, Object> primaryCancelAfter = parseJson(primaryCancelAudit.get("after"));
        assertThat(primaryCancelAfter)
                .containsEntry("downtime_result", "primary_reassigned")
                .containsEntry("equipment_status", "maintenance")
                .containsEntry("pause_closed", false);

        HttpResponse<String> cancelLinked = postJson(
                "/api/work-orders/" + laterLinkedId + "/cancel",
                "{\"reason\":\"取消关联工单\"}", supervisorToken, nextKey("mysql-promote-cancel"), Map.of());
        assertThat(cancelLinked.statusCode()).isEqualTo(200);
        assertThat(downtimeRelations(downtimeId))
                .containsEntry(primaryId, "linked")
                .containsEntry(earliestLinkedId, "primary")
                .containsEntry(laterLinkedId, "linked");
        assertThat(countWhere("downtime_work_order",
                "downtime_id = " + downtimeId + " and relation_type = 'primary'")).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("select status from downtime where id = ?",
                String.class, downtimeId)).isEqualTo("active");
        Map<String, Object> linkedCancelAudit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'work_order.cancelled' and object_id = ?",
                laterLinkedId);
        Map<String, Object> linkedCancelAfter = parseJson(linkedCancelAudit.get("after"));
        assertThat(linkedCancelAfter)
                .containsEntry("downtime_result", "active")
                .containsEntry("equipment_status", "maintenance");

        long endedOrderId = createManualOrder(operatorToken, "CP-01-003", "overheat", "已结束停机", true);
        long endedEquipmentId = equipmentId("CP-01-003");
        long endedDowntimeId = jdbcTemplate.queryForObject(
                "select id from downtime where equipment_id = ? and status = 'active'",
                Long.class, endedEquipmentId);
        jdbcTemplate.update("update downtime set status = 'ended', ended_at = ? where id = ?",
                LocalDateTime.ofInstant(T5, ZoneOffset.UTC), endedDowntimeId);
        clock.setInstant(T6);
        HttpResponse<String> cancelEnded = postJson(
                "/api/work-orders/" + endedOrderId + "/cancel",
                "{\"reason\":\"不复活已结束停机\"}", supervisorToken,
                nextKey("mysql-ended-cancel"), Map.of());
        assertThat(cancelEnded.statusCode()).isEqualTo(200);
        Map<String, Object> endedDowntime = jdbcTemplate.queryForMap(
                "select * from downtime where id = ?", endedDowntimeId);
        assertThat(endedDowntime.get("status")).isEqualTo("ended");
        assertThat(timestamp(endedDowntime.get("ended_at"))).isEqualTo(T5);
        assertThat(downtimeRelations(endedDowntimeId))
                .containsExactlyInAnyOrderEntriesOf(Map.of(endedOrderId, "primary"));
        assertThat(jdbcTemplate.queryForObject("select status from equipment where id = ?",
                String.class, endedEquipmentId)).isEqualTo("down");
        Map<String, Object> endedCancelAudit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'work_order.cancelled' and object_id = ?",
                endedOrderId);
        Map<String, Object> endedCancelAfter = parseJson(endedCancelAudit.get("after"));
        assertThat(endedCancelAfter)
                .containsEntry("downtime_result", "none")
                .containsEntry("equipment_status", "down");
    }

    @Test
    void concurrentCancelPrimaryAndCreateLinkedOrderC18() throws Exception {
        long primaryId = createManualOrder(operatorToken, "CP-01-002", "overheat", "并发主工单", true);
        long equipmentId = equipmentId("CP-01-002");
        long downtimeId = jdbcTemplate.queryForObject(
                "select id from downtime where equipment_id = ? and status = 'active'",
                Long.class, equipmentId);
        clock.setInstant(T1);
        Map<String, Object> createBody = new LinkedHashMap<>();
        createBody.put("equipment_id", equipmentId);
        createBody.put("fault_type_code", "noise");
        createBody.put("description", "并发新建关联工单");
        createBody.put("is_downtime", false);
        String createJson = jsonMapper.writeValueAsString(createBody);

        int concurrency = 2;
        ExecutorService pool = Executors.newFixedThreadPool(concurrency);
        CountDownLatch ready = new CountDownLatch(concurrency);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Callable<HttpResponse<String>> cancelTask = () -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return postJson("/api/work-orders/" + primaryId + "/cancel",
                        "{\"reason\":\"并发取消主工单\"}", supervisorToken, "mysql-c18-cancel-0001", Map.of());
            };
            Callable<HttpResponse<String>> createTask = () -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return postJson("/api/work-orders", createJson, operatorToken,
                        "mysql-c18-create-0001", Map.of());
            };
            Future<HttpResponse<String>> cancelFuture = pool.submit(cancelTask);
            Future<HttpResponse<String>> createFuture = pool.submit(createTask);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            HttpResponse<String> cancelResponse = cancelFuture.get(30, TimeUnit.SECONDS);
            HttpResponse<String> createResponse = createFuture.get(30, TimeUnit.SECONDS);
            assertThat(cancelResponse.statusCode()).isEqualTo(200);
            assertThat(createResponse.statusCode()).isEqualTo(201);
            long newOrderId = ((Number) json(createResponse).get("work_order_id")).longValue();

            assertThat(jdbcTemplate.queryForObject("select status from work_order where id = ?",
                    String.class, primaryId)).isEqualTo("cancelled");
            assertThat(jdbcTemplate.queryForObject("select status from work_order where id = ?",
                    String.class, newOrderId)).isEqualTo("pending_dispatch");
            Map<String, Object> downtimeRow = jdbcTemplate.queryForMap(
                    "select * from downtime where id = ?", downtimeId);
            Map<Long, String> relations = downtimeRelations(downtimeId);
            if ("active".equals(downtimeRow.get("status"))) {
                assertThat(downtimeRow.get("ended_at")).isNull();
                assertThat(relations).containsEntry(primaryId, "linked")
                        .containsEntry(newOrderId, "primary");
                assertThat(countWhere("downtime_work_order",
                        "downtime_id = " + downtimeId + " and relation_type = 'primary'")).isEqualTo(1);
                assertThat(jdbcTemplate.queryForObject("select status from equipment where id = ?",
                        String.class, equipmentId)).isEqualTo("down");
                Map<String, Object> cancelAudit = jdbcTemplate.queryForMap(
                        "select * from audit_log where action = 'work_order.cancelled' and object_id = ?",
                        primaryId);
                assertThat(parseJson(cancelAudit.get("after")))
                        .containsEntry("downtime_result", "primary_reassigned");
            } else {
                assertThat(downtimeRow.get("status")).isEqualTo("ended");
                assertThat(timestamp(downtimeRow.get("ended_at"))).isEqualTo(T1);
                assertThat(relations).containsEntry(primaryId, "primary");
                assertThat(relations).doesNotContainKey(newOrderId);
                assertThat(countWhere("downtime_work_order",
                        "downtime_id = " + downtimeId + " and relation_type = 'primary'")).isEqualTo(1);
                assertThat(countWhere("downtime",
                        "equipment_id = " + equipmentId + " and status = 'active'")).isZero();
                assertThat(jdbcTemplate.queryForObject("select status from equipment where id = ?",
                        String.class, equipmentId)).isEqualTo("running");
                Map<String, Object> cancelAudit = jdbcTemplate.queryForMap(
                        "select * from audit_log where action = 'work_order.cancelled' and object_id = ?",
                        primaryId);
                assertThat(parseJson(cancelAudit.get("after")))
                        .containsEntry("downtime_result", "ended");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentCancelAndIssueOrdersSeriallyC19() throws Exception {
        long partId = sparePartId("SP-OIL-001");
        long workOrderId = createManualOrder(operatorToken, "CP-01-002", "noise",
                "并发取消与发料", true);
        dispatchOrder(workOrderId);
        acceptOrder(workOrderId);
        long reservationId = reserve(workOrderId, partId, "2.00");
        assertThat(postJson("/api/reservations/" + reservationId + "/issue",
                "{\"quantity\":\"1.00\"}", storekeeperToken, nextKey("mysql-c19-issue-setup"), Map.of())
                .statusCode()).isEqualTo(200);

        clock.setInstant(T1);
        int concurrency = 2;
        ExecutorService pool = Executors.newFixedThreadPool(concurrency);
        CountDownLatch ready = new CountDownLatch(concurrency);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Callable<HttpResponse<String>> cancelTask = () -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return postJson("/api/work-orders/" + workOrderId + "/cancel",
                        "{\"reason\":\"并发取消\"}", supervisorToken, "mysql-c19-cancel-0001", Map.of());
            };
            Callable<HttpResponse<String>> issueTask = () -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return postJson("/api/reservations/" + reservationId + "/issue",
                        "{\"quantity\":\"1.00\"}", storekeeperToken, "mysql-c19-issue-0001", Map.of());
            };
            Future<HttpResponse<String>> cancelFuture = pool.submit(cancelTask);
            Future<HttpResponse<String>> issueFuture = pool.submit(issueTask);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            HttpResponse<String> cancelResponse = cancelFuture.get(30, TimeUnit.SECONDS);
            HttpResponse<String> issueResponse = issueFuture.get(30, TimeUnit.SECONDS);
            assertThat(cancelResponse.statusCode()).isEqualTo(200);
            boolean issueSucceeded = issueResponse.statusCode() == 200;
            if (!issueSucceeded) {
                assertThat(issueResponse.statusCode()).isEqualTo(409);
                assertThat(json(issueResponse).get("code")).isEqualTo("RESERVATION_EXCEEDED");
            }

            Map<String, Object> orderRow = jdbcTemplate.queryForMap(
                    "select * from work_order where id = ?", workOrderId);
            assertThat(orderRow.get("status")).isEqualTo("cancelled");
            assertThat(orderRow.get("cancel_reason")).isEqualTo("并发取消");
            assertThat(orderRow.get("active_dedup_key")).isNull();
            String expectedIssued = issueSucceeded ? "2.00" : "1.00";
            String expectedReleased = issueSucceeded ? "0.00" : "1.00";
            Map<String, Object> reservationRow = jdbcTemplate.queryForMap(
                    "select * from spare_part_reservation where id = ?", reservationId);
            assertThat(reservationRow.get("status")).isEqualTo("returned");
            assertThat((BigDecimal) reservationRow.get("issued_quantity"))
                    .isEqualByComparingTo(expectedIssued);
            assertThat((BigDecimal) reservationRow.get("returned_quantity"))
                    .isEqualByComparingTo(expectedIssued);
            assertThat((BigDecimal) reservationRow.get("released_quantity"))
                    .isEqualByComparingTo(expectedReleased);
            assertThat(countWhere("spare_part_reservation",
                    "work_order_id = " + workOrderId + " and status in ('active', 'partially_issued')"))
                    .isZero();
            assertThat(countWhere("spare_part_reservation",
                    "work_order_id = " + workOrderId + " and issued_quantity <> returned_quantity"))
                    .isZero();

            Map<String, Object> partRow = jdbcTemplate.queryForMap(
                    "select * from spare_part where id = ?", partId);
            assertThat((BigDecimal) partRow.get("on_hand_quantity")).isEqualByComparingTo("3.00");
            assertThat((BigDecimal) partRow.get("reserved_quantity")).isEqualByComparingTo("0.00");
            assertThat((BigDecimal) partRow.get("available_quantity")).isEqualByComparingTo("3.00");
            assertThat((BigDecimal) partRow.get("issued_quantity")).isEqualByComparingTo(expectedIssued);
            assertThat((BigDecimal) partRow.get("returned_quantity")).isEqualByComparingTo(expectedIssued);

            List<Map<String, Object>> movements = jdbcTemplate.queryForList(
                    "select * from stock_movement where part_id = ? order by id asc", partId);
            assertThat(movements.stream().filter(row -> "receive".equals(row.get("type"))).count())
                    .isEqualTo(1);
            assertThat(movements.stream().filter(row -> "issue".equals(row.get("type"))).count())
                    .isEqualTo(issueSucceeded ? 2 : 1);
            List<Map<String, Object>> returns = movements.stream()
                    .filter(row -> "return".equals(row.get("type"))).toList();
            assertThat(returns).hasSize(1);
            Map<String, Object> returnMovement = returns.getFirst();
            assertThat((BigDecimal) returnMovement.get("quantity")).isEqualByComparingTo(expectedIssued);
            assertThat(((Number) returnMovement.get("operator_id")).longValue()).isEqualTo(supervisorId);
            assertThat(((Number) returnMovement.get("work_order_id")).longValue()).isEqualTo(workOrderId);
            assertThat(((Number) returnMovement.get("reservation_id")).longValue()).isEqualTo(reservationId);
            assertThat(timestamp(returnMovement.get("created_at"))).isEqualTo(T1);

            assertThat(countWhere("audit_log",
                    "action = 'work_order.cancelled' and object_id = " + workOrderId)).isEqualTo(1);
            assertThat(countWhere("audit_log",
                    "action = 'spare_part.returned' and object_id = " + workOrderId)).isEqualTo(1);
            assertThat(countWhere("audit_log",
                    "action = 'spare_part.issued' and object_id = " + workOrderId))
                    .isEqualTo(issueSucceeded ? 2 : 1);
            if (!issueSucceeded) {
                assertThat(countWhere("idempotency_record",
                        "idempotency_key = 'mysql-c19-issue-0001'")).isZero();
            }
            long equipmentId = equipmentId("CP-01-002");
            Map<String, Object> downtimeRow = jdbcTemplate.queryForMap(
                    "select * from downtime where equipment_id = ? order by id desc limit 1", equipmentId);
            assertThat(downtimeRow.get("status")).isEqualTo("ended");
            assertThat(timestamp(downtimeRow.get("ended_at"))).isEqualTo(T1);
            assertThat(jdbcTemplate.queryForObject("select status from equipment where id = ?",
                    String.class, equipmentId)).isEqualTo("running");
            assertInventoryInvariants(partId);
        } finally {
            pool.shutdownNow();
        }
    }

    private Map<String, Object> reservationRow(long reservationId) {
        return jdbcTemplate.queryForMap(
                "select * from spare_part_reservation where id = ?", reservationId);
    }

    private Map<Long, String> downtimeRelations(long downtimeId) {
        Map<Long, String> relations = new LinkedHashMap<>();
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "select work_order_id, relation_type from downtime_work_order where downtime_id = ?",
                downtimeId);
        for (Map<String, Object> row : rows) {
            relations.put(((Number) row.get("work_order_id")).longValue(),
                    (String) row.get("relation_type"));
        }
        return relations;
    }

    @Test
    void cancelRollsBackAllRepositoriesWhenDowntimePrimaryPromotionFailsInMysql() throws Exception {
        long partId = sparePartId("SP-OIL-001");
        clock.setInstant(T1);
        long primaryOrderId = createManualOrder(operatorToken, "CP-01-002", "overheat",
                "回滚主工单", true);
        long linkedOrderId = createManualOrder(operatorToken, "CP-01-002", "noise",
                "回滚关联工单", false);
        dispatchOrder(primaryOrderId);
        acceptOrder(primaryOrderId);
        confirmC(primaryOrderId);
        clock.setInstant(T2);
        HttpResponse<String> paused = postJson(
                "/api/work-orders/" + primaryOrderId + "/pause",
                "{\"reason\":\"waiting_parts\",\"note\":\"等件\"}", technicianToken,
                nextKey("mysql-rollback-pause"), Map.of());
        assertThat(paused.statusCode()).isEqualTo(200);
        clock.setInstant(T3);
        long reservationId = reserve(primaryOrderId, partId, "2.00");
        assertThat(postJson("/api/reservations/" + reservationId + "/issue",
                "{\"quantity\":\"1.00\"}", storekeeperToken, nextKey("mysql-rollback-issue"), Map.of())
                .statusCode()).isEqualTo(200);

        Map<String, Object> orderBefore = jdbcTemplate.queryForMap(
                "select * from work_order where id = ?", primaryOrderId);
        Map<String, Object> pauseBefore = jdbcTemplate.queryForMap(
                "select * from work_order_pause where work_order_id = ?", primaryOrderId);
        Map<String, Object> reservationBefore = jdbcTemplate.queryForMap(
                "select * from spare_part_reservation where id = ?", reservationId);
        Map<String, Object> partBefore = jdbcTemplate.queryForMap(
                "select * from spare_part where id = ?", partId);
        Map<String, Object> equipmentBefore = jdbcTemplate.queryForMap(
                "select status, updated_at from equipment where id = ?",
                equipmentId("CP-01-002"));
        List<Map<String, Object>> historyBefore = jdbcTemplate.queryForList(
                "select * from work_order_status_history where work_order_id = ? order by id asc",
                primaryOrderId);
        List<Map<String, Object>> movementsBefore = jdbcTemplate.queryForList(
                "select * from stock_movement where part_id = ? order by id asc", partId);
        List<Map<String, Object>> downtimeRowsBefore = jdbcTemplate.queryForList(
                "select * from downtime where equipment_id = ? order by id asc",
                equipmentId("CP-01-002"));
        List<Map<String, Object>> relationsBefore = jdbcTemplate.queryForList(
                "select * from downtime_work_order order by id asc");
        int auditCountBefore = countWhere("audit_log", "1 = 1");
        int idemCountBefore = countWhere("idempotency_record", "1 = 1");

        FaultInjectingDowntimeRepository faultDowntime =
                new FaultInjectingDowntimeRepository(downtimeRepository, "primary");
        WorkOrderCancelService cancelService = new WorkOrderCancelService(
                workOrderRepository, catalogRepository, faultDowntime, repairRepository,
                inventoryService, auditRecorder, clock);
        clock.setInstant(T5);
        SpringIdempotencyTransactionRunner runner =
                new SpringIdempotencyTransactionRunner(transactionManager);
        assertThatThrownBy(() -> runner.inReadCommitted(() -> {
            cancelService.cancel(primaryOrderId, "{\"reason\":\"回滚验证\"}",
                    new WorkOrderActor(supervisorId, "supervisor"), "127.0.0.1");
            return null;
        })).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("注入的停机主工单提升失败");

        Map<String, Object> orderAfter = jdbcTemplate.queryForMap(
                "select * from work_order where id = ?", primaryOrderId);
        assertThat(orderAfter.get("status")).isEqualTo(orderBefore.get("status")).isEqualTo("paused");
        assertThat(orderAfter.get("cancel_reason")).isNull();
        assertThat(timestamp(orderAfter.get("updated_at")))
                .isEqualTo(timestamp(orderBefore.get("updated_at")));
        Map<String, Object> pauseAfter = jdbcTemplate.queryForMap(
                "select * from work_order_pause where work_order_id = ?", primaryOrderId);
        assertThat(pauseAfter.get("ended_at")).isNull();
        assertThat(pauseAfter.get("duration_seconds")).isNull();
        assertThat(timestamp(pauseAfter.get("started_at")))
                .isEqualTo(timestamp(pauseBefore.get("started_at")));
        Map<String, Object> reservationAfter = jdbcTemplate.queryForMap(
                "select * from spare_part_reservation where id = ?", reservationId);
        assertThat(reservationAfter.get("status")).isEqualTo("partially_issued");
        assertThat((BigDecimal) reservationAfter.get("issued_quantity")).isEqualByComparingTo("1.00");
        assertThat((BigDecimal) reservationAfter.get("released_quantity")).isEqualByComparingTo("0.00");
        assertThat((BigDecimal) reservationAfter.get("returned_quantity")).isEqualByComparingTo("0.00");
        assertThat(timestamp(reservationAfter.get("updated_at")))
                .isEqualTo(timestamp(reservationBefore.get("updated_at")));
        Map<String, Object> partAfter = jdbcTemplate.queryForMap(
                "select * from spare_part where id = ?", partId);
        assertThat((BigDecimal) partAfter.get("on_hand_quantity"))
                .isEqualByComparingTo((BigDecimal) partBefore.get("on_hand_quantity"));
        assertThat((BigDecimal) partAfter.get("reserved_quantity"))
                .isEqualByComparingTo((BigDecimal) partBefore.get("reserved_quantity"));
        assertThat((BigDecimal) partAfter.get("issued_quantity"))
                .isEqualByComparingTo((BigDecimal) partBefore.get("issued_quantity"));
        assertThat((BigDecimal) partAfter.get("returned_quantity"))
                .isEqualByComparingTo((BigDecimal) partBefore.get("returned_quantity"));
        assertThat(jdbcTemplate.queryForList(
                "select * from stock_movement where part_id = ? order by id asc", partId))
                .hasSize(movementsBefore.size());
        List<Map<String, Object>> downtimeRowsAfter = jdbcTemplate.queryForList(
                "select * from downtime where equipment_id = ? order by id asc",
                equipmentId("CP-01-002"));
        assertThat(downtimeRowsAfter).hasSize(downtimeRowsBefore.size());
        assertThat(downtimeRowsAfter.stream().map(row -> row.get("status")).toList())
                .containsOnly("active");
        List<Map<String, Object>> relationsAfter = jdbcTemplate.queryForList(
                "select * from downtime_work_order order by id asc");
        assertThat(relationsAfter).hasSize(relationsBefore.size());
        Map<Long, String> relationTypes = new LinkedHashMap<>();
        for (Map<String, Object> row : relationsAfter) {
            relationTypes.put(((Number) row.get("work_order_id")).longValue(),
                    (String) row.get("relation_type"));
        }
        assertThat(relationTypes).containsEntry(primaryOrderId, "primary")
                .containsEntry(linkedOrderId, "linked");
        assertThat(catalogRepository.findEquipmentById(equipmentId("CP-01-002")).orElseThrow().status())
                .isEqualTo(equipmentBefore.get("status"))
                .isEqualTo("down");
        assertThat(jdbcTemplate.queryForList(
                "select * from work_order_status_history where work_order_id = ? order by id asc",
                primaryOrderId)).hasSize(historyBefore.size());
        assertThat(countWhere("audit_log", "1 = 1")).isEqualTo(auditCountBefore);
        assertThat(countWhere("audit_log", "action = 'work_order.cancelled'")).isZero();
        assertThat(countWhere("audit_log", "action = 'spare_part.released'")).isZero();
        assertThat(countWhere("audit_log", "action = 'spare_part.returned'")).isZero();
        assertThat(countWhere("idempotency_record", "1 = 1")).isEqualTo(idemCountBefore);
        assertInventoryInvariants(partId);
    }

    @Test
    void cancelLockSqlDoesNotLockReturnedReservationSparePartRowInMysql() throws Exception {
        long oilId = sparePartId("SP-OIL-001");
        long filterId = sparePartId("SP-FILTER-001");
        long workOrderId = createManualOrder(operatorToken, "CP-01-002", "noise",
                "锁范围探针", false);
        dispatchOrder(workOrderId);
        acceptOrder(workOrderId);
        assertThat(postJson("/api/spare-parts/" + filterId + "/receive",
                "{\"quantity\":\"1.00\"}", storekeeperToken, nextKey("mysql-probe-receive"), Map.of())
                .statusCode()).isEqualTo(200);
        long returnedReservation = reserve(workOrderId, oilId, "1.00");
        assertThat(postJson("/api/reservations/" + returnedReservation + "/issue",
                "{\"quantity\":\"1.00\"}", storekeeperToken, nextKey("mysql-probe-issue"), Map.of())
                .statusCode()).isEqualTo(200);
        assertThat(postJson("/api/reservations/" + returnedReservation + "/return",
                "{\"quantity\":\"1.00\"}", storekeeperToken, nextKey("mysql-probe-return"), Map.of())
                .statusCode()).isEqualTo(200);
        long activeReservation = reserve(workOrderId, filterId, "1.00");

        ExecutorService pool = Executors.newSingleThreadExecutor();
        Connection probe = dataSource.getConnection();
        try {
            probe.setAutoCommit(false);
            try (var statement = probe.prepareStatement(
                    "select id from spare_part where id = ? for update")) {
                statement.setLong(1, oilId);
                try (var resultSet = statement.executeQuery()) {
                    assertThat(resultSet.next()).isTrue();
                }
            }
            Future<HttpResponse<String>> cancelFuture = pool.submit(() -> postJson(
                    "/api/work-orders/" + workOrderId + "/cancel",
                    "{\"reason\":\"探针取消\"}", supervisorToken,
                    nextKey("mysql-probe-cancel"), Map.of()));
            HttpResponse<String> cancelled = cancelFuture.get(10, TimeUnit.SECONDS);
            assertThat(cancelled.statusCode()).isEqualTo(200);
            assertThat(jdbcTemplate.queryForObject(
                    "select status from spare_part_reservation where id = ?",
                    String.class, returnedReservation)).isEqualTo("returned");
            assertThat(jdbcTemplate.queryForObject(
                    "select status from spare_part_reservation where id = ?",
                    String.class, activeReservation)).isEqualTo("released");
        } finally {
            probe.rollback();
            probe.close();
            pool.shutdownNow();
        }
    }

    private static final class FaultInjectingDowntimeRepository implements DowntimeRepository {

        private final DowntimeRepository delegate;
        private final String failingRelationType;
        private boolean failNext = true;

        private FaultInjectingDowntimeRepository(DowntimeRepository delegate, String failingRelationType) {
            this.delegate = delegate;
            this.failingRelationType = failingRelationType;
        }

        @Override
        public Optional<DowntimeRecord> findActiveByEquipmentIdForUpdate(long equipmentId) {
            return delegate.findActiveByEquipmentIdForUpdate(equipmentId);
        }

        @Override
        public long create(NewDowntime downtime) {
            return delegate.create(downtime);
        }

        @Override
        public void updateStartedAt(long downtimeId, Instant startedAt) {
            delegate.updateStartedAt(downtimeId, startedAt);
        }

        @Override
        public boolean existsLink(long downtimeId, long workOrderId) {
            return delegate.existsLink(downtimeId, workOrderId);
        }

        @Override
        public void linkWorkOrder(long downtimeId, long workOrderId, String relationType, Instant createdAt) {
            delegate.linkWorkOrder(downtimeId, workOrderId, relationType, createdAt);
        }

        @Override
        public boolean hasOtherActiveWorkOrder(long downtimeId, long excludedWorkOrderId) {
            return delegate.hasOtherActiveWorkOrder(downtimeId, excludedWorkOrderId);
        }

        @Override
        public boolean hasActiveDowntime(long equipmentId) {
            return delegate.hasActiveDowntime(equipmentId);
        }

        @Override
        public boolean hasActiveDowntimeLinkedToWorkOrder(long equipmentId, long workOrderId) {
            return delegate.hasActiveDowntimeLinkedToWorkOrder(equipmentId, workOrderId);
        }

        @Override
        public boolean hasActiveDowntimeLinkedInProgress(long equipmentId) {
            return delegate.hasActiveDowntimeLinkedInProgress(equipmentId);
        }

        @Override
        public boolean hasOtherActiveLinkedInProgress(long equipmentId, long excludedWorkOrderId) {
            return delegate.hasOtherActiveLinkedInProgress(equipmentId, excludedWorkOrderId);
        }

        @Override
        public Optional<String> findRelationType(long downtimeId, long workOrderId) {
            return delegate.findRelationType(downtimeId, workOrderId);
        }

        @Override
        public List<Long> findActiveLinkedWorkOrderIds(long downtimeId, long excludedWorkOrderId) {
            return delegate.findActiveLinkedWorkOrderIds(downtimeId, excludedWorkOrderId);
        }

        @Override
        public int updateRelationType(long downtimeId, long workOrderId, String relationType) {
            if (failNext && failingRelationType.equals(relationType)) {
                failNext = false;
                throw new IllegalStateException("注入的停机主工单提升失败");
            }
            return delegate.updateRelationType(downtimeId, workOrderId, relationType);
        }

        @Override
        public int endActiveDowntime(long downtimeId, Instant endedAt) {
            return delegate.endActiveDowntime(downtimeId, endedAt);
        }
    }

    private void assertInventoryInvariants(long partId) {
        Map<String, Object> part = jdbcTemplate.queryForMap(
                "select * from spare_part where id = ?", partId);
        BigDecimal received = BigDecimal.ZERO;
        BigDecimal issued = BigDecimal.ZERO;
        BigDecimal returned = BigDecimal.ZERO;
        for (Map<String, Object> movement : jdbcTemplate.queryForList(
                "select `type`, quantity from stock_movement where part_id = ?", partId)) {
            BigDecimal quantity = (BigDecimal) movement.get("quantity");
            switch ((String) movement.get("type")) {
                case "receive" -> received = received.add(quantity);
                case "issue" -> issued = issued.add(quantity);
                case "return" -> returned = returned.add(quantity);
                default -> throw new AssertionError("unknown movement type " + movement.get("type"));
            }
        }
        BigDecimal reservedRemaining = BigDecimal.ZERO;
        for (Map<String, Object> reservation : jdbcTemplate.queryForList(
                "select * from spare_part_reservation where part_id = ?", partId)) {
            BigDecimal quantity = (BigDecimal) reservation.get("quantity");
            BigDecimal issuedQuantity = (BigDecimal) reservation.get("issued_quantity");
            BigDecimal releasedQuantity = (BigDecimal) reservation.get("released_quantity");
            BigDecimal returnedQuantity = (BigDecimal) reservation.get("returned_quantity");
            String status = (String) reservation.get("status");
            assertThat(quantity).isGreaterThan(BigDecimal.ZERO);
            assertThat(issuedQuantity).isGreaterThanOrEqualTo(BigDecimal.ZERO);
            assertThat(releasedQuantity).isGreaterThanOrEqualTo(BigDecimal.ZERO);
            assertThat(returnedQuantity).isGreaterThanOrEqualTo(BigDecimal.ZERO);
            assertThat(returnedQuantity).isLessThanOrEqualTo(issuedQuantity);
            assertThat(issuedQuantity.add(releasedQuantity)).isLessThanOrEqualTo(quantity);
            BigDecimal remaining = quantity.subtract(issuedQuantity).subtract(releasedQuantity);
            if ("issued".equals(status) || "released".equals(status) || "returned".equals(status)) {
                assertThat(remaining).isEqualByComparingTo("0.00");
            }
            if ("returned".equals(status)) {
                assertThat(returnedQuantity).isEqualByComparingTo(issuedQuantity);
            }
            if ("active".equals(status) || "partially_issued".equals(status)) {
                reservedRemaining = reservedRemaining.add(remaining);
            }
        }
        BigDecimal onHand = (BigDecimal) part.get("on_hand_quantity");
        BigDecimal reserved = (BigDecimal) part.get("reserved_quantity");
        BigDecimal available = (BigDecimal) part.get("available_quantity");
        BigDecimal partIssued = (BigDecimal) part.get("issued_quantity");
        BigDecimal partReturned = (BigDecimal) part.get("returned_quantity");
        assertThat(onHand).isEqualByComparingTo(received.subtract(issued).add(returned));
        assertThat(reserved).isEqualByComparingTo(reservedRemaining);
        assertThat(available).isEqualByComparingTo(onHand.subtract(reserved));
        assertThat(partIssued).isEqualByComparingTo(issued);
        assertThat(partReturned).isEqualByComparingTo(returned);
        assertThat(onHand).isGreaterThanOrEqualTo(BigDecimal.ZERO);
        assertThat(reserved).isGreaterThanOrEqualTo(BigDecimal.ZERO);
        assertThat(available).isGreaterThanOrEqualTo(BigDecimal.ZERO);
        assertThat(partReturned).isLessThanOrEqualTo(partIssued);
    }

    private void dispatchOrder(long workOrderId) throws Exception {
        HttpResponse<String> dispatch = postJson("/api/work-orders/" + workOrderId + "/dispatch",
                "{\"technician_id\":" + technicianId + "}", supervisorToken,
                nextKey("mysql-dispatch"), Map.of());
        assertThat(dispatch.statusCode()).isEqualTo(200);
    }

    private void acceptOrder(long workOrderId) throws Exception {
        HttpResponse<String> accept = postJson("/api/work-orders/" + workOrderId + "/accept",
                null, technicianToken, nextKey("mysql-accept"), Map.of());
        assertThat(accept.statusCode()).isEqualTo(200);
    }

    private void confirmC(long workOrderId) throws Exception {
        HttpResponse<String> confirm = postJson(
                "/api/work-orders/" + workOrderId + "/safety-confirmations",
                cConfirmBody(0, true, "已挂牌"), technicianToken, nextKey("mysql-confirm"), Map.of());
        assertThat(confirm.statusCode()).isEqualTo(200);
    }

    private long reserve(long workOrderId, long partId, String quantity) throws Exception {
        HttpResponse<String> reserved = postJson("/api/work-orders/" + workOrderId + "/reservations",
                "{\"part_id\":" + partId + ",\"quantity\":\"" + quantity + "\"}",
                technicianToken, nextKey("mysql-reserve"), Map.of());
        assertThat(reserved.statusCode()).isEqualTo(201);
        return ((Number) json(reserved).get("id")).longValue();
    }

    private String cConfirmBody(int expectedVersion, boolean satisfied, String evidence) {
        Map<String, Object> check = new LinkedHashMap<>();
        check.put("check_code", "loto");
        check.put("satisfied", satisfied);
        check.put("evidence", evidence);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("expected_version", expectedVersion);
        body.put("checks", List.of(check));
        return jsonMapper.writeValueAsString(body);
    }

    private long createManualOrder(String reporterToken, String assetCode, String faultTypeCode,
                                   String description, boolean downtime) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("equipment_id", equipmentId(assetCode));
        body.put("fault_type_code", faultTypeCode);
        body.put("description", description);
        body.put("is_downtime", downtime);
        HttpResponse<String> response = postJson("/api/work-orders",
                jsonMapper.writeValueAsString(body), reporterToken, nextKey("mysql-create"), Map.of());
        assertThat(response.statusCode()).isEqualTo(201);
        return ((Number) json(response).get("work_order_id")).longValue();
    }

    private long userId(String username) {
        Long id = jdbcTemplate.queryForObject("select id from `user` where username = ?", Long.class, username);
        return id == null ? 0L : id;
    }

    private long equipmentId(String assetCode) {
        Long id = jdbcTemplate.queryForObject(
                "select id from equipment where asset_code = ?", Long.class, assetCode);
        return id == null ? 0L : id;
    }

    private long sparePartId(String partCode) {
        Long id = jdbcTemplate.queryForObject(
                "select id from spare_part where part_code = ?", Long.class, partCode);
        return id == null ? 0L : id;
    }

    private int countWhere(String table, String condition) {
        Integer value = jdbcTemplate.queryForObject(
                "select count(*) from " + table + " where " + condition, Integer.class);
        return value == null ? 0 : value;
    }

    private void cleanupBusinessRows() {
        jdbcTemplate.update("delete from acceptance_record");
        jdbcTemplate.update("delete from stock_movement");
        jdbcTemplate.update("delete from spare_part_reservation");
        jdbcTemplate.update("update spare_part set on_hand_quantity = 0, reserved_quantity = 0, "
                + "issued_quantity = 0, returned_quantity = 0");
        jdbcTemplate.update("delete from repair_record");
        jdbcTemplate.update("delete from repair_cycle");
        jdbcTemplate.update("delete from work_order_pause");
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
        jdbcTemplate.update("update equipment set status = 'running'");
    }

    private String nextKey(String prefix) {
        return prefix + "-" + String.format("%04d", keySequence.incrementAndGet());
    }

    private String token(long userId, String username, Role role, String workshop) {
        return jwtTokenService.issue(userId, username, role.code(), workshop).value();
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

    @SuppressWarnings("unchecked")
    private Map<String, Object> json(HttpResponse<String> response) {
        return jsonMapper.readValue(response.body(), Map.class);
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

    private static byte[] jsonWithInvalidUtf8Byte(String prefix, String suffix) {
        byte[] prefixBytes = prefix.getBytes(StandardCharsets.UTF_8);
        byte[] suffixBytes = suffix.getBytes(StandardCharsets.UTF_8);
        byte[] result = Arrays.copyOf(prefixBytes, prefixBytes.length + 1 + suffixBytes.length);
        result[prefixBytes.length] = (byte) 0xFF;
        System.arraycopy(suffixBytes, 0, result, prefixBytes.length + 1, suffixBytes.length);
        return result;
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
