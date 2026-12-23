package com.equipops.repair.web;

import static com.equipops.testsupport.TestValues.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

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
import com.equipops.shared.security.Role;
import com.equipops.testsupport.MutableClock;
import com.equipops.testsupport.MySqlTestSupport;
import com.equipops.testsupport.OpenApiSchemaValidator;
import com.equipops.workorder.WorkOrderActor;
import com.equipops.workorder.WorkOrderRepository;
import com.equipops.testsupport.JsonAssertions;
import com.equipops.testsupport.JdbcRowAssertions;
import com.equipops.testsupport.TestValues;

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
class WorkOrderCancelMySqlIntegrationTest extends MySqlTestSupport {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");
    private static final Instant T1 = T0.plusSeconds(300);
    private static final Instant T2 = T0.plusSeconds(600);
    private static final Instant T3 = T0.plusSeconds(900);
    private static final Instant T5 = T0.plusSeconds(1500);
    private static final Instant T6 = T0.plusSeconds(1800);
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

    @Autowired
    private MutableClock clock;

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
        seedDatabase();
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
            assertError(postJson(path, validBody, forbiddenToken, nextKey("mysql-cancel-forbid"), Map.of()),
                    403, "FORBIDDEN");
        }
        assertThat(countWhere("idempotency_record", "endpoint = '" + CANCEL_ENDPOINT + "'")).isZero();
        assertError(postJson(path, validBody, supervisorToken, null, Map.of()),
                400, "IDEMPOTENCY_KEY_REQUIRED");

        dispatchOrder(workOrderId);
        acceptOrder(workOrderId);
        confirmC(workOrderId);

        clock.setInstant(T2);
        HttpResponse<String> paused = postJson("/api/work-orders/" + workOrderId + "/pause",
                "{\"reason\":\"waiting_parts\",\"note\":\"等空气滤芯\",\"parts\":[{\"part_id\":"
                        + partId("SP-OIL-001") + ",\"quantity\":\"1.00\"}]}", technicianToken,
                nextKey("mysql-cancel-pause"), Map.of());
        assertThat(paused.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("PauseWorkOrderResponse", paused.body());
        Map<String, Object> pauseBefore = pauseRow(workOrderId);
        JdbcRowAssertions.assertFields(pauseBefore, "ended_at", null);
        assertTimestamps(pauseBefore, "started_at", T2);
        assertThat(countWhere("work_order_pause_part",
                "pause_id = " + longValue(pauseBefore, "id"))).isEqualTo(1);
        assertThat(countWhere("repair_cycle", "work_order_id = " + workOrderId)).isZero();

        byte[] invalidUtf8Body = jsonWithInvalidUtf8Byte("{\"reason\":\"撤销", "\"}");
        assertError(postBytes(path, invalidUtf8Body, supervisorToken, null, Map.of()),
                400, "IDEMPOTENCY_KEY_REQUIRED");
        assertError(postBytes(path, invalidUtf8Body, supervisorToken,
                "mysql-cancel-utf8-0001", Map.of()), 400, "VALIDATION_ERROR");
        assertThat(countWhere("idempotency_record",
                "idempotency_key = 'mysql-cancel-utf8-0001'")).isZero();
        assertThat(countWhere("audit_log", "action = 'work_order.cancelled'")).isZero();
        JdbcRowAssertions.assertFields(workOrderRow(workOrderId), "status", "paused");
        assertThat(countWhere("work_order_pause",
                "work_order_id = " + workOrderId + " and ended_at is null")).isEqualTo(1);

        clock.setInstant(T5);
        HttpResponse<String> cancelled = postJson(path, validBody, supervisorToken,
                "mysql-cancel-0001", Map.of("X-Trace-Id", "trace-mysql-cancel-0001"));
        assertThat(cancelled.statusCode()).isEqualTo(200);
        assertThat(cancelled.headers().firstValue("Idempotent-Replay")).isEmpty();
        OpenApiSchemaValidator.validate("CancelWorkOrderResponse", cancelled.body());
        Map<String, Object> cancelBody = json(cancelled);
        assertKeys(cancelBody, "work_order_id", "order_no", "status", "updated_at", "cancel_reason",
                "released_reservation_ids", "pending_returns");
        JsonAssertions.assertFields(cancelBody, "work_order_id", workOrderId, "status", "cancelled",
                "updated_at", "2026-12-17T01:25:00Z", "cancel_reason", "工单撤销",
                "released_reservation_ids", List.of(), "pending_returns", List.of());

        Map<String, Object> orderRow = workOrderRow(workOrderId);
        JdbcRowAssertions.assertFields(orderRow, "status", "cancelled", "cancel_reason", "工单撤销",
                "paused_from_status", "accepted", "pause_reason", "waiting_parts",
                "pause_note", "等空气滤芯", "active_dedup_key", null, "start_repair_at", null,
                "submit_acceptance_at", null, "first_submitted_at", null,
                "accepted_acceptance_at", null, "closed_at", null);
        assertTimestamps(orderRow, "updated_at", T5, "pause_started_at", T2, "pause_ended_at", T5);

        Map<String, Object> pauseRow = pauseRow(workOrderId);
        JdbcRowAssertions.assertFields(pauseRow, "paused_from_status", "accepted", "reason", "waiting_parts",
                "note", "等空气滤芯", "duration_seconds", 900L);
        assertTimestamps(pauseRow, "started_at", T2, "ended_at", T5);
        assertThat(countWhere("work_order_pause",
                "work_order_id = " + workOrderId + " and ended_at is null")).isZero();
        assertThat(countWhere("work_order_pause", "work_order_id = " + workOrderId)).isEqualTo(1);
        assertThat(countWhere("repair_cycle", "work_order_id = " + workOrderId)).isZero();

        List<Map<String, Object>> history = historyRows(workOrderId);
        assertThat(history.stream().map(row -> row.get("to_status")).toList())
                .containsExactly("pending_dispatch", "assigned", "accepted", "paused", "cancelled");
        assertTimestamps(history.get(3), "left_at", T5);
        Map<String, Object> cancelHistory = history.get(4);
        JdbcRowAssertions.assertFields(cancelHistory, "from_status", "paused", "operator_id", supervisorId,
                "left_at", null);
        assertTimestamps(cancelHistory, "entered_at", T5);

        long equipmentId = equipmentId("CP-01-002");
        Map<String, Object> downtimeRow = latestDowntimeRow(equipmentId);
        JdbcRowAssertions.assertFields(downtimeRow, "status", "ended");
        assertTimestamps(downtimeRow, "started_at", T0, "ended_at", T5);
        assertThat(jdbcTemplate.queryForMap(
                "select * from downtime_work_order where work_order_id = ?", workOrderId)
                .get("relation_type")).isEqualTo("primary");
        Map<String, Object> equipmentRow = equipmentRow(equipmentId);
        JdbcRowAssertions.assertFields(equipmentRow, "status", "running");
        assertTimestamps(equipmentRow, "updated_at", T5);

        Map<String, Object> cancelAudit = auditRow("work_order.cancelled", workOrderId);
        JdbcRowAssertions.assertFields(cancelAudit, "actor_id", supervisorId, "actor_role", "supervisor",
                "object_type", "work_order", "trace_id", "trace-mysql-cancel-0001");
        assertTimestamps(cancelAudit, "created_at", T5);
        assertThat(parseJson(cancelAudit.get("before")))
                .containsExactlyInAnyOrderEntriesOf(Map.of("status", "paused"));
        Map<String, Object> cancelAfter = parseJson(cancelAudit.get("after"));
        assertKeys(cancelAfter, "status", "cancel_reason", "pause_closed", "released_reservation_ids",
                "pending_returns", "downtime_result", "equipment_status");
        JsonAssertions.assertFields(cancelAfter, "status", "cancelled", "cancel_reason", "工单撤销",
                "pause_closed", true, "released_reservation_ids", List.of(), "pending_returns", List.of(),
                "downtime_result", "ended", "equipment_status", "running");

        Map<String, Object> idemRecord = idempotencyRow(supervisorId, "mysql-cancel-0001");
        JdbcRowAssertions.assertFields(idemRecord, "state", "completed", "response_status", 200,
                "request_hash", HashService.requestHash("POST", path, null, validBody));
        assertThat(jsonText(idemRecord.get("response_body"))).contains("cancelled");

        HttpResponse<String> replay = postJson(path, "{ \"reason\" : \"工单撤销\" }",
                supervisorToken, "mysql-cancel-0001", Map.of());
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(replay)).isEqualTo(cancelBody);
        assertThat(countWhere("audit_log", "action = 'work_order.cancelled'")).isEqualTo(1);
        assertThat(countWhere("work_order_pause", "work_order_id = " + workOrderId)).isEqualTo(1);

        for (String invalidReplayBody : List.of("{\"reason\":123}", "{\"reason\":{\"x\":1}}")) {
            assertError(postJson(path, invalidReplayBody, supervisorToken,
                    "mysql-cancel-0001", Map.of()), 400, "VALIDATION_ERROR");
        }
        Map<String, Object> idemAfterInvalid = jdbcTemplate.queryForMap(
                "select state, response_status from idempotency_record where actor_id = ? "
                        + "and endpoint = ? and idempotency_key = 'mysql-cancel-0001'",
                supervisorId, CANCEL_ENDPOINT);
        JdbcRowAssertions.assertFields(idemAfterInvalid, "state", "completed", "response_status", 200);
        assertError(postJson(path, "{\"reason\":\"另一个原因\"}", supervisorToken,
                "mysql-cancel-0001", Map.of()), 409, "IDEMPOTENCY_KEY_CONFLICT");
        assertError(postJson(path, "{\"reason\":\"再次取消\"}", supervisorToken,
                "mysql-cancel-0002", Map.of()), 409, "INVALID_TRANSITION");
        assertThat(countWhere("audit_log", "action = 'work_order.transition_rejected'")).isEqualTo(1);
        assertThat(countWhere("idempotency_record",
                "idempotency_key = 'mysql-cancel-0002'")).isZero();

        clock.setInstant(T6);
        long newOrderId = createManualOrder(operatorToken, "CP-01-002", "overheat", "取消后重新报修", false);
        assertThat(newOrderId).isNotEqualTo(workOrderId);
        Map<String, Object> newOrderRow = jdbcTemplate.queryForMap(
                "select status, active_dedup_key from work_order where id = ?", newOrderId);
        JdbcRowAssertions.assertFields(newOrderRow, "status", "pending_dispatch");
        assertThat(newOrderRow.get("active_dedup_key")).isNotNull();
        assertThat(countWhere("downtime",
                "equipment_id = " + equipmentId + " and status = 'active'")).isZero();
    }

    @Test
    void cancelClosureReleasesRemainingKeepsIssuedPendingReturnAndEnumeratesReturnTasks() throws Exception {
        long partId = partId("SP-OIL-001");
        long workOrderId = createManualOrder(operatorToken, "CP-01-002", "noise",
                "已接单部分发料后取消", true);
        clock.setInstant(T1);
        dispatchOrder(workOrderId);
        acceptOrder(workOrderId);
        clock.setInstant(T2);
        long reservationId = reserve(workOrderId, partId, "2.00");
        clock.setInstant(T3);
        assertThat(issueReservation(reservationId, "1.00", nextKey("mysql-caseA-issue"))
                .statusCode()).isEqualTo(200);

        clock.setInstant(T5);
        HttpResponse<String> cancelled = postJson(
                "/api/work-orders/" + workOrderId + "/cancel",
                "{\"reason\":\"重复报修，取消\"}", supervisorToken,
                "mysql-caseA-cancel-0001", Map.of("X-Trace-Id", "trace-mysql-caseA-cancel"));
        assertThat(cancelled.statusCode()).isEqualTo(200);
        assertThat(json(cancelled).get("status")).isEqualTo("cancelled");

        Map<String, Object> orderRow = workOrderRow(workOrderId);
        JdbcRowAssertions.assertFields(orderRow, "status", "cancelled", "cancel_reason", "重复报修，取消",
                "active_dedup_key", null, "paused_from_status", null, "pause_reason", null,
                "pause_note", null, "pause_started_at", null, "pause_ended_at", null);
        assertTimestamps(orderRow, "updated_at", T5);

        JdbcRowAssertions.assertFields(partRow(partId), "on_hand_quantity", decimal("2.00"), "reserved_quantity", decimal("0.00"),
                "available_quantity", decimal("2.00"), "issued_quantity", decimal("1.00"), "returned_quantity", decimal("0.00"));

        Map<String, Object> reservationRow = reservationRow(reservationId);
        JdbcRowAssertions.assertFields(reservationRow, "status", "released", "quantity", decimal("2.00"),
                "issued_quantity", decimal("1.00"), "released_quantity", decimal("1.00"), "returned_quantity", decimal("0.00"));
        assertTimestamps(reservationRow, "updated_at", T5);
        assertThat(countWhere("spare_part_reservation",
                "work_order_id = " + workOrderId + " and status in ('active', 'partially_issued')"))
                .isZero();

        List<Map<String, Object>> movements = jdbcTemplate.queryForList(
                "select * from stock_movement where part_id = ? order by id asc", partId);
        assertThat(movements.stream().map(row -> row.get("type")).toList())
                .containsExactly("receive", "issue");

        Map<String, Object> releaseAudit = auditRow("spare_part.released", workOrderId);
        JdbcRowAssertions.assertFields(releaseAudit, "actor_id", supervisorId, "actor_role", "supervisor",
                "object_type", "work_order");
        assertTimestamps(releaseAudit, "created_at", T5);
        Map<String, Object> releaseAfter = parseJson(releaseAudit.get("after"));
        JsonAssertions.assertFields(releaseAfter, "part_id", partId, "reservation_id", reservationId,
                "quantity", "1.00", "reservation_released_quantity", "1.00",
                "reservation_issued_quantity", "1.00", "reservation_returned_quantity", "0.00",
                "reservation_status", "released", "reserved_quantity", "0.00",
                "on_hand_quantity", "2.00");

        assertThat(countWhere("audit_log",
                "action = 'spare_part.returned' and object_id = " + workOrderId)).isZero();

        Map<String, Object> cancelAudit = auditRow("work_order.cancelled", workOrderId);
        assertThat(parseJson(cancelAudit.get("before")))
                .containsExactlyInAnyOrderEntriesOf(Map.of("status", "accepted"));
        Map<String, Object> cancelAfter = parseJson(cancelAudit.get("after"));
        assertKeys(cancelAfter, "status", "cancel_reason", "pause_closed", "released_reservation_ids",
                "pending_returns", "downtime_result", "equipment_status");
        JsonAssertions.assertFields(cancelAfter, "status", "cancelled", "cancel_reason", "重复报修，取消",
                "pause_closed", false, "downtime_result", "ended", "equipment_status", "running");
        assertThat((List<?>) cancelAfter.get("released_reservation_ids")).hasSize(1);
        assertThat(TestValues.integralLong(((List<?>) cancelAfter.get("released_reservation_ids")).getFirst(), "released_reservation_ids[0]"))
                .isEqualTo(reservationId);
        List<?> pendingReturns = (List<?>) cancelAfter.get("pending_returns");
        assertThat(pendingReturns).hasSize(1);
        JsonAssertions.assertFields(map(pendingReturns.getFirst()), "reservation_id", reservationId,
                "part_id", partId, "part_code", "SP-OIL-001", "part_name", "空压机油",
                "unit", "桶", "quantity", "1.00");

        HttpResponse<String> tasksResponse = get("/api/spare-parts/return-tasks?page=1&size=20",
                storekeeperToken);
        assertThat(tasksResponse.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("ReturnTaskListResponse", tasksResponse.body());
        Map<String, Object> tasks = json(tasksResponse);
        JsonAssertions.assertFields(tasks, "page", 1, "size", 20, "total", 1);
        assertThat((List<?>) tasks.get("items")).hasSize(1);
        JsonAssertions.assertFields(map(((List<?>) tasks.get("items")).getFirst()),
                "reservation_id", reservationId, "work_order_id", workOrderId,
                "part_code", "SP-OIL-001", "part_name", "空压机油", "unit", "桶",
                "issued_quantity", "1.00", "returned_quantity", "0.00",
                "pending_return_quantity", "1.00");

        assertThat(returnReservation(reservationId, "1.00", nextKey("mysql-caseA-return"))
                .statusCode()).isEqualTo(200);
        JdbcRowAssertions.assertFields(partRow(partId), "on_hand_quantity", decimal("3.00"), "reserved_quantity", decimal("0.00"),
                "available_quantity", decimal("3.00"), "issued_quantity", decimal("1.00"), "returned_quantity", decimal("1.00"));
        JdbcRowAssertions.assertFields(reservationRow(reservationId), "status", "returned",
                "issued_quantity", decimal("1.00"), "released_quantity", decimal("1.00"), "returned_quantity", decimal("1.00"));
        List<Map<String, Object>> movementsAfterReturn = jdbcTemplate.queryForList(
                "select * from stock_movement where part_id = ? order by id asc", partId);
        assertThat(movementsAfterReturn.stream().map(row -> row.get("type")).toList())
                .containsExactly("receive", "issue", "return");
        Map<String, Object> returnMovement = movementsAfterReturn.get(2);
        JdbcRowAssertions.assertFields(returnMovement, "quantity", decimal("1.00"), "work_order_id", workOrderId,
                "reservation_id", reservationId, "operator_id", storekeeperId, "note", null);
        Map<String, Object> returnAudit = auditRow("spare_part.returned", workOrderId);
        JdbcRowAssertions.assertFields(returnAudit, "actor_id", storekeeperId, "actor_role", "storekeeper",
                "object_type", "work_order");
        Map<String, Object> returnAfter = parseJson(returnAudit.get("after"));
        JsonAssertions.assertFields(returnAfter, "part_id", partId, "reservation_id", reservationId,
                "quantity", "1.00", "reservation_status", "returned",
                "reservation_issued_quantity", "1.00", "reservation_returned_quantity", "1.00",
                "reservation_released_quantity", "1.00", "returned_quantity", "1.00",
                "on_hand_quantity", "3.00", "reserved_quantity", "0.00");
        assertThat(longValue(returnAfter, "movement_id"))
                .isEqualTo(longValue(returnMovement, "id"));
        Map<String, Object> tasksAfterReturn = json(get(
                "/api/spare-parts/return-tasks?page=1&size=20", storekeeperToken));
        JsonAssertions.assertFields(tasksAfterReturn, "total", 0);

        long equipmentId = equipmentId("CP-01-002");
        Map<String, Object> downtimeRow = latestDowntimeRow(equipmentId);
        JdbcRowAssertions.assertFields(downtimeRow, "status", "ended");
        assertTimestamps(downtimeRow, "ended_at", T5);
        Map<String, Object> equipmentRow = equipmentRow(equipmentId);
        JdbcRowAssertions.assertFields(equipmentRow, "status", "running");
        assertTimestamps(equipmentRow, "updated_at", T5);
        assertThat(historyRows(workOrderId).stream().map(row -> row.get("to_status")).toList())
                .containsExactly("pending_dispatch", "assigned", "accepted", "cancelled");
        assertInventoryInvariants(partId);

        Map<String, Object> idemRecord = idempotencyRow(supervisorId, "mysql-caseA-cancel-0001");
        JdbcRowAssertions.assertFields(idemRecord, "state", "completed", "response_status", 200);
    }

    @Test
    void cancelClosureCoversActivePartiallyIssuedIssuedReleasedTogether() throws Exception {
        long oilId = partId("SP-OIL-001");
        long filterId = partId("SP-FILTER-001");
        assertThat(postJson("/api/spare-parts/" + filterId + "/receive",
                "{\"quantity\":\"3.00\",\"note\":\"测试入库\"}", storekeeperToken,
                nextKey("mysql-combo-receive"), Map.of()).statusCode()).isEqualTo(200);

        long workOrderId = createManualOrder(operatorToken, "CP-01-002", "overheat",
                "组合取消", false);
        dispatchOrder(workOrderId);
        acceptOrder(workOrderId);

        long activeId = reserve(workOrderId, oilId, "1.00");
        long partialId = reserve(workOrderId, oilId, "2.00");
        assertThat(issueReservation(partialId, "1.00", nextKey("mysql-combo-issue"))
                .statusCode()).isEqualTo(200);
        long issuedId = reserve(workOrderId, filterId, "1.00");
        assertThat(issueReservation(issuedId, "1.00", nextKey("mysql-combo-issue"))
                .statusCode()).isEqualTo(200);
        long releasedWithIssueId = reserve(workOrderId, filterId, "2.00");
        assertThat(issueReservation(releasedWithIssueId, "1.00", nextKey("mysql-combo-issue"))
                .statusCode()).isEqualTo(200);
        assertThat(releaseReservation(releasedWithIssueId, nextKey("mysql-combo-release"))
                .statusCode()).isEqualTo(200);
        long releasedNoIssueId = reserve(workOrderId, filterId, "1.00");
        assertThat(releaseReservation(releasedNoIssueId, nextKey("mysql-combo-release"))
                .statusCode()).isEqualTo(200);

        clock.setInstant(T5);
        assertThat(postJson("/api/work-orders/" + workOrderId + "/cancel",
                "{\"reason\":\"组合取消\"}", supervisorToken,
                nextKey("mysql-combo-cancel"), Map.of()).statusCode()).isEqualTo(200);

        JdbcRowAssertions.assertFields(reservationRow(activeId), "status", "released", "issued_quantity", decimal("0.00"),
                "released_quantity", decimal("1.00"), "returned_quantity", decimal("0.00"));
        JdbcRowAssertions.assertFields(reservationRow(partialId), "status", "released", "issued_quantity", decimal("1.00"),
                "released_quantity", decimal("1.00"), "returned_quantity", decimal("0.00"));
        JdbcRowAssertions.assertFields(reservationRow(issuedId), "status", "issued", "issued_quantity", decimal("1.00"),
                "released_quantity", decimal("0.00"), "returned_quantity", decimal("0.00"));
        JdbcRowAssertions.assertFields(reservationRow(releasedWithIssueId), "status", "released",
                "issued_quantity", decimal("1.00"), "released_quantity", decimal("1.00"), "returned_quantity", decimal("0.00"));
        JdbcRowAssertions.assertFields(reservationRow(releasedNoIssueId), "status", "released",
                "issued_quantity", decimal("0.00"), "released_quantity", decimal("1.00"), "returned_quantity", decimal("0.00"));
        assertThat(countWhere("spare_part_reservation",
                "work_order_id = " + workOrderId + " and status in ('active', 'partially_issued')"))
                .isZero();

        JdbcRowAssertions.assertFields(partRow(oilId), "on_hand_quantity", decimal("2.00"), "reserved_quantity", decimal("0.00"),
                "available_quantity", decimal("2.00"), "issued_quantity", decimal("1.00"), "returned_quantity", decimal("0.00"));
        JdbcRowAssertions.assertFields(partRow(filterId), "on_hand_quantity", decimal("1.00"), "reserved_quantity", decimal("0.00"),
                "available_quantity", decimal("1.00"), "issued_quantity", decimal("2.00"), "returned_quantity", decimal("0.00"));

        assertThat(jdbcTemplate.queryForList(
                "select * from stock_movement where part_id = ? order by id asc", oilId)
                .stream().map(row -> row.get("type")).toList())
                .containsExactly("receive", "issue");
        List<Map<String, Object>> filterMovements = jdbcTemplate.queryForList(
                "select * from stock_movement where part_id = ? order by id asc", filterId);
        assertThat(filterMovements.stream().map(row -> row.get("type")).toList())
                .containsExactly("receive", "issue", "issue");

        Map<String, Object> cancelAudit = auditRow("work_order.cancelled", workOrderId);
        Map<String, Object> cancelAfter = parseJson(cancelAudit.get("after"));
        List<?> releasedIds = (List<?>) cancelAfter.get("released_reservation_ids");
        assertThat(releasedIds).hasSize(2);
        assertThat(TestValues.integralLong(releasedIds.get(0), "released_reservation_ids[0]")).isEqualTo(activeId);
        assertThat(TestValues.integralLong(releasedIds.get(1), "released_reservation_ids[1]")).isEqualTo(partialId);
        List<?> pendingReturns = (List<?>) cancelAfter.get("pending_returns");
        assertThat(pendingReturns).hasSize(3);
        JsonAssertions.assertFields(map(pendingReturns.get(0)), "reservation_id", partialId, "quantity", "1.00");
        JsonAssertions.assertFields(map(pendingReturns.get(1)), "reservation_id", issuedId, "quantity", "1.00");
        JsonAssertions.assertFields(map(pendingReturns.get(2)), "reservation_id", releasedWithIssueId,
                "quantity", "1.00");
        JsonAssertions.assertFields(cancelAfter, "pause_closed", false, "downtime_result", "none",
                "equipment_status", "running");
        assertThat(countWhere("audit_log",
                "action = 'spare_part.returned' and object_id = " + workOrderId)).isZero();
        assertThat(countWhere("audit_log",
                "action = 'spare_part.released' and object_id = " + workOrderId)).isEqualTo(4);
        Map<String, Object> tasks = json(get("/api/spare-parts/return-tasks?page=1&size=20",
                storekeeperToken));
        JsonAssertions.assertFields(tasks, "total", 3);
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
        assertThat(postJson("/api/work-orders/" + earliestLinkedId + "/start",
                "{\"expected_permit_version\":1}", technicianToken,
                nextKey("mysql-promote-start"), Map.of()).statusCode()).isEqualTo(200);
        long equipmentId = equipmentId("CP-01-002");
        long downtimeId = jdbcTemplate.queryForObject(
                "select id from downtime where equipment_id = ? and status = 'active'",
                Long.class, equipmentId);
        assertThat(jdbcTemplate.queryForObject("select status from equipment where id = ?",
                String.class, equipmentId)).isEqualTo("maintenance");

        clock.setInstant(T5);
        assertThat(postJson("/api/work-orders/" + primaryId + "/cancel",
                "{\"reason\":\"取消主工单\"}", supervisorToken,
                nextKey("mysql-promote-cancel"), Map.of()).statusCode()).isEqualTo(200);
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
        Map<String, Object> primaryCancelAfter = parseJson(auditRow("work_order.cancelled", primaryId)
                .get("after"));
        JsonAssertions.assertFields(primaryCancelAfter, "downtime_result", "primary_reassigned",
                "equipment_status", "maintenance", "pause_closed", false);

        assertThat(postJson("/api/work-orders/" + laterLinkedId + "/cancel",
                "{\"reason\":\"取消关联工单\"}", supervisorToken,
                nextKey("mysql-promote-cancel"), Map.of()).statusCode()).isEqualTo(200);
        assertThat(downtimeRelations(downtimeId))
                .containsEntry(primaryId, "linked")
                .containsEntry(earliestLinkedId, "primary")
                .containsEntry(laterLinkedId, "linked");
        assertThat(countWhere("downtime_work_order",
                "downtime_id = " + downtimeId + " and relation_type = 'primary'")).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("select status from downtime where id = ?",
                String.class, downtimeId)).isEqualTo("active");
        Map<String, Object> linkedCancelAfter = parseJson(auditRow("work_order.cancelled", laterLinkedId)
                .get("after"));
        JsonAssertions.assertFields(linkedCancelAfter, "downtime_result", "active", "equipment_status", "maintenance");

        long endedOrderId = createManualOrder(operatorToken, "CP-01-003", "overheat", "已结束停机", true);
        long endedEquipmentId = equipmentId("CP-01-003");
        long endedDowntimeId = jdbcTemplate.queryForObject(
                "select id from downtime where equipment_id = ? and status = 'active'",
                Long.class, endedEquipmentId);
        jdbcTemplate.update("update downtime set status = 'ended', ended_at = ? where id = ?",
                LocalDateTime.ofInstant(T5, ZoneOffset.UTC), endedDowntimeId);
        clock.setInstant(T6);
        assertThat(postJson("/api/work-orders/" + endedOrderId + "/cancel",
                "{\"reason\":\"不复活已结束停机\"}", supervisorToken,
                nextKey("mysql-ended-cancel"), Map.of()).statusCode()).isEqualTo(200);
        Map<String, Object> endedDowntime = jdbcTemplate.queryForMap(
                "select * from downtime where id = ?", endedDowntimeId);
        JdbcRowAssertions.assertFields(endedDowntime, "status", "ended");
        assertTimestamps(endedDowntime, "ended_at", T5);
        assertThat(downtimeRelations(endedDowntimeId))
                .containsExactlyInAnyOrderEntriesOf(Map.of(endedOrderId, "primary"));
        assertThat(jdbcTemplate.queryForObject("select status from equipment where id = ?",
                String.class, endedEquipmentId)).isEqualTo("down");
        Map<String, Object> endedCancelAfter = parseJson(
                auditRow("work_order.cancelled", endedOrderId).get("after"));
        JsonAssertions.assertFields(endedCancelAfter, "downtime_result", "none", "equipment_status", "down");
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
        List<HttpResponse<String>> responses = runConcurrently(2, index -> () -> index == 0
                ? postJson("/api/work-orders/" + primaryId + "/cancel",
                        "{\"reason\":\"并发取消主工单\"}", supervisorToken, "mysql-c18-cancel-0001", Map.of())
                : postJson("/api/work-orders", createJson, operatorToken,
                        "mysql-c18-create-0001", Map.of()));
        HttpResponse<String> cancelResponse = responses.get(0);
        HttpResponse<String> createResponse = responses.get(1);
        assertThat(cancelResponse.statusCode()).isEqualTo(200);
        assertThat(createResponse.statusCode()).isEqualTo(201);
        long newOrderId = longValue(json(createResponse), "work_order_id");

        JdbcRowAssertions.assertFields(workOrderRow(primaryId), "status", "cancelled");
        JdbcRowAssertions.assertFields(workOrderRow(newOrderId), "status", "pending_dispatch");
        Map<String, Object> downtimeRow = jdbcTemplate.queryForMap(
                "select * from downtime where id = ?", downtimeId);
        Map<Long, String> relations = downtimeRelations(downtimeId);
        if ("active".equals(downtimeRow.get("status"))) {
            assertThat(downtimeRow).containsEntry("ended_at", null);
            assertThat(relations).containsEntry(primaryId, "linked")
                    .containsEntry(newOrderId, "primary");
            assertThat(countWhere("downtime_work_order",
                    "downtime_id = " + downtimeId + " and relation_type = 'primary'")).isEqualTo(1);
            assertThat(jdbcTemplate.queryForObject("select status from equipment where id = ?",
                    String.class, equipmentId)).isEqualTo("down");
            assertThat(parseJson(auditRow("work_order.cancelled", primaryId).get("after")))
                    .containsEntry("downtime_result", "primary_reassigned");
        } else {
            assertThat(downtimeRow.get("status")).isEqualTo("ended");
            assertTimestamps(downtimeRow, "ended_at", T1);
            assertThat(relations).containsEntry(primaryId, "primary");
            assertThat(relations).doesNotContainKey(newOrderId);
            assertThat(countWhere("downtime_work_order",
                    "downtime_id = " + downtimeId + " and relation_type = 'primary'")).isEqualTo(1);
            assertThat(countWhere("downtime",
                    "equipment_id = " + equipmentId + " and status = 'active'")).isZero();
            assertThat(jdbcTemplate.queryForObject("select status from equipment where id = ?",
                    String.class, equipmentId)).isEqualTo("running");
            assertThat(parseJson(auditRow("work_order.cancelled", primaryId).get("after")))
                    .containsEntry("downtime_result", "ended");
        }
    }

    @Test
    void concurrentCancelAndIssueOrdersSeriallyC19() throws Exception {
        long partId = partId("SP-OIL-001");
        long workOrderId = createManualOrder(operatorToken, "CP-01-002", "noise",
                "并发取消与发料", true);
        dispatchOrder(workOrderId);
        acceptOrder(workOrderId);
        long reservationId = reserve(workOrderId, partId, "2.00");
        assertThat(issueReservation(reservationId, "1.00", nextKey("mysql-c19-issue-setup"))
                .statusCode()).isEqualTo(200);

        clock.setInstant(T1);
        List<HttpResponse<String>> responses = runConcurrently(2, index -> () -> index == 0
                ? postJson("/api/work-orders/" + workOrderId + "/cancel",
                        "{\"reason\":\"并发取消\"}", supervisorToken, "mysql-c19-cancel-0001", Map.of())
                : postJson("/api/reservations/" + reservationId + "/issue",
                        "{\"quantity\":\"1.00\"}", storekeeperToken, "mysql-c19-issue-0001", Map.of()));
        HttpResponse<String> cancelResponse = responses.get(0);
        HttpResponse<String> issueResponse = responses.get(1);
        assertThat(cancelResponse.statusCode()).isEqualTo(200);
        boolean issueSucceeded = issueResponse.statusCode() == 200;
        if (!issueSucceeded) {
            assertError(issueResponse, 409, "RESERVATION_EXCEEDED");
        }

        JdbcRowAssertions.assertFields(workOrderRow(workOrderId), "status", "cancelled",
                "cancel_reason", "并发取消", "active_dedup_key", null);
        BigDecimal expectedIssued = issueSucceeded ? decimal("2.00") : decimal("1.00");
        BigDecimal expectedReleased = issueSucceeded ? decimal("0.00") : decimal("1.00");
        JdbcRowAssertions.assertFields(reservationRow(reservationId),
                "status", issueSucceeded ? "issued" : "released",
                "issued_quantity", expectedIssued, "returned_quantity", decimal("0.00"),
                "released_quantity", expectedReleased);
        assertThat(countWhere("spare_part_reservation",
                "work_order_id = " + workOrderId + " and status in ('active', 'partially_issued')"))
                .isZero();

        JdbcRowAssertions.assertFields(partRow(partId), "on_hand_quantity",
                issueSucceeded ? decimal("1.00") : decimal("2.00"), "reserved_quantity", decimal("0.00"),
                "available_quantity", issueSucceeded ? decimal("1.00") : decimal("2.00"),
                "issued_quantity", expectedIssued, "returned_quantity", decimal("0.00"));

        List<Map<String, Object>> movements = jdbcTemplate.queryForList(
                "select * from stock_movement where part_id = ? order by id asc", partId);
        assertThat(movements.stream().filter(row -> "receive".equals(row.get("type"))).count())
                .isEqualTo(1);
        assertThat(movements.stream().filter(row -> "issue".equals(row.get("type"))).count())
                .isEqualTo(issueSucceeded ? 2 : 1);
        assertThat(movements.stream().filter(row -> "return".equals(row.get("type"))).count()).isZero();
        Map<String, Object> cancelResponseBody = json(cancelResponse);
        List<?> pendingReturns = (List<?>) cancelResponseBody.get("pending_returns");
        assertThat(pendingReturns).hasSize(1);
        JsonAssertions.assertFields(map(pendingReturns.getFirst()),
                "reservation_id", reservationId, "part_id", partId, "quantity", expectedIssued.toPlainString());

        assertThat(countWhere("audit_log",
                "action = 'work_order.cancelled' and object_id = " + workOrderId)).isEqualTo(1);
        assertThat(countWhere("audit_log",
                "action = 'spare_part.returned' and object_id = " + workOrderId)).isZero();
        assertThat(countWhere("audit_log",
                "action = 'spare_part.issued' and object_id = " + workOrderId))
                .isEqualTo(issueSucceeded ? 2 : 1);
        if (!issueSucceeded) {
            assertThat(countWhere("idempotency_record",
                    "idempotency_key = 'mysql-c19-issue-0001'")).isZero();
        }
        long equipmentId = equipmentId("CP-01-002");
        Map<String, Object> downtimeRow = latestDowntimeRow(equipmentId);
        JdbcRowAssertions.assertFields(downtimeRow, "status", "ended");
        assertTimestamps(downtimeRow, "ended_at", T1);
        assertThat(jdbcTemplate.queryForObject("select status from equipment where id = ?",
                String.class, equipmentId)).isEqualTo("running");
        assertInventoryInvariants(partId);
    }

    @Test
    void cancelRollsBackAllRepositoriesWhenDowntimePrimaryPromotionFailsInMysql() throws Exception {
        long partId = partId("SP-OIL-001");
        clock.setInstant(T1);
        long primaryOrderId = createManualOrder(operatorToken, "CP-01-002", "overheat",
                "回滚主工单", true);
        long linkedOrderId = createManualOrder(operatorToken, "CP-01-002", "noise",
                "回滚关联工单", false);
        dispatchOrder(primaryOrderId);
        acceptOrder(primaryOrderId);
        confirmC(primaryOrderId);
        clock.setInstant(T2);
        assertThat(postJson("/api/work-orders/" + primaryOrderId + "/pause",
                "{\"reason\":\"waiting_parts\",\"note\":\"等件\",\"parts\":[{\"part_id\":"
                        + partId + ",\"quantity\":\"1.00\"}]}", technicianToken,
                nextKey("mysql-rollback-pause"), Map.of()).statusCode()).isEqualTo(200);
        clock.setInstant(T3);
        long reservationId = reserve(primaryOrderId, partId, "2.00");
        assertThat(issueReservation(reservationId, "1.00", nextKey("mysql-rollback-issue"))
                .statusCode()).isEqualTo(200);

        Map<String, Object> orderBefore = workOrderRow(primaryOrderId);
        Map<String, Object> pauseBefore = pauseRow(primaryOrderId);
        Map<String, Object> reservationBefore = reservationRow(reservationId);
        Map<String, Object> partBefore = partRow(partId);
        long equipmentId = equipmentId("CP-01-002");
        Map<String, Object> equipmentBefore = equipmentRow(equipmentId);
        List<Map<String, Object>> historyBefore = historyRows(primaryOrderId);
        List<Map<String, Object>> movementsBefore = jdbcTemplate.queryForList(
                "select * from stock_movement where part_id = ? order by id asc", partId);
        List<Map<String, Object>> downtimeRowsBefore = jdbcTemplate.queryForList(
                "select * from downtime where equipment_id = ? order by id asc", equipmentId);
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

        Map<String, Object> orderAfter = workOrderRow(primaryOrderId);
        assertThat(orderAfter.get("status")).isEqualTo(orderBefore.get("status")).isEqualTo("paused");
        JdbcRowAssertions.assertFields(orderAfter, "cancel_reason", null);
        assertTimestamps(orderAfter, "updated_at", timestamp(orderBefore.get("updated_at")));
        Map<String, Object> pauseAfter = pauseRow(primaryOrderId);
        JdbcRowAssertions.assertFields(pauseAfter, "ended_at", null, "duration_seconds", null);
        assertTimestamps(pauseAfter, "started_at", timestamp(pauseBefore.get("started_at")));
        Map<String, Object> reservationAfter = reservationRow(reservationId);
        JdbcRowAssertions.assertFields(reservationAfter, "status", "partially_issued", "issued_quantity", decimal("1.00"),
                "released_quantity", decimal("0.00"), "returned_quantity", decimal("0.00"));
        assertTimestamps(reservationAfter, "updated_at", timestamp(reservationBefore.get("updated_at")));
        Map<String, Object> partAfter = partRow(partId);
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
                "select * from downtime where equipment_id = ? order by id asc", equipmentId);
        assertThat(downtimeRowsAfter).hasSize(downtimeRowsBefore.size());
        assertThat(downtimeRowsAfter.stream().map(row -> row.get("status")).toList())
                .containsOnly("active");
        List<Map<String, Object>> relationsAfter = jdbcTemplate.queryForList(
                "select * from downtime_work_order order by id asc");
        assertThat(relationsAfter).hasSize(relationsBefore.size());
        Map<Long, String> relationTypes = new LinkedHashMap<>();
        for (Map<String, Object> row : relationsAfter) {
            relationTypes.put(longValue(row, "work_order_id"), (String) row.get("relation_type"));
        }
        assertThat(relationTypes).containsEntry(primaryOrderId, "primary")
                .containsEntry(linkedOrderId, "linked");
        assertThat(catalogRepository.findEquipmentById(equipmentId).orElseThrow().status())
                .isEqualTo(equipmentBefore.get("status"))
                .isEqualTo("down");
        assertThat(historyRows(primaryOrderId)).hasSize(historyBefore.size());
        assertThat(countWhere("audit_log", "1 = 1")).isEqualTo(auditCountBefore);
        assertThat(countWhere("audit_log", "action = 'work_order.cancelled'")).isZero();
        assertThat(countWhere("audit_log", "action = 'spare_part.released'")).isZero();
        assertThat(countWhere("audit_log", "action = 'spare_part.returned'")).isZero();
        assertThat(countWhere("idempotency_record", "1 = 1")).isEqualTo(idemCountBefore);
        assertInventoryInvariants(partId);
    }

    @Test
    void cancelLockSqlDoesNotLockReturnedReservationSparePartRowInMysql() throws Exception {
        long oilId = partId("SP-OIL-001");
        long filterId = partId("SP-FILTER-001");
        long workOrderId = createManualOrder(operatorToken, "CP-01-002", "noise",
                "锁范围探针", false);
        dispatchOrder(workOrderId);
        acceptOrder(workOrderId);
        assertThat(postJson("/api/spare-parts/" + filterId + "/receive",
                "{\"quantity\":\"1.00\"}", storekeeperToken,
                nextKey("mysql-probe-receive"), Map.of()).statusCode()).isEqualTo(200);
        long returnedReservation = reserve(workOrderId, oilId, "1.00");
        assertThat(issueReservation(returnedReservation, "1.00", nextKey("mysql-probe-issue"))
                .statusCode()).isEqualTo(200);
        assertThat(returnReservation(returnedReservation, "1.00", nextKey("mysql-probe-return"))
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

    private static void assertKeys(Map<String, Object> map, String... keys) {
        assertThat(map.keySet()).containsExactlyInAnyOrder(keys);
    }

    private void assertTimestamps(Map<String, Object> map, Object... keyValues) {
        assertThat(keyValues.length % 2).as("key/value pairs").isZero();
        for (int i = 0; i < keyValues.length; i += 2) {
            String key = (String) keyValues[i];
            assertThat(timestamp(map.get(key))).as(key).isEqualTo(keyValues[i + 1]);
        }
    }

    private Map<String, Object> workOrderRow(long workOrderId) {
        return jdbcTemplate.queryForMap("select * from work_order where id = ?", workOrderId);
    }

    private Map<String, Object> pauseRow(long workOrderId) {
        return jdbcTemplate.queryForMap(
                "select * from work_order_pause where work_order_id = ?", workOrderId);
    }

    private Map<String, Object> reservationRow(long reservationId) {
        return jdbcTemplate.queryForMap(
                "select * from spare_part_reservation where id = ?", reservationId);
    }

    private Map<String, Object> partRow(long partId) {
        return jdbcTemplate.queryForMap("select * from spare_part where id = ?", partId);
    }

    private Map<String, Object> equipmentRow(long equipmentId) {
        return jdbcTemplate.queryForMap(
                "select status, updated_at from equipment where id = ?", equipmentId);
    }

    private Map<String, Object> latestDowntimeRow(long equipmentId) {
        return jdbcTemplate.queryForMap(
                "select * from downtime where equipment_id = ? order by id desc limit 1", equipmentId);
    }

    private List<Map<String, Object>> historyRows(long workOrderId) {
        return jdbcTemplate.queryForList(
                "select * from work_order_status_history where work_order_id = ? order by id asc",
                workOrderId);
    }

    private Map<String, Object> auditRow(String action, long workOrderId) {
        return jdbcTemplate.queryForMap(
                "select * from audit_log where action = ? and object_id = ?", action, workOrderId);
    }

    private Map<String, Object> idempotencyRow(long actorId, String key) {
        return jdbcTemplate.queryForMap(
                "select * from idempotency_record where actor_id = ? and endpoint = ? "
                        + "and idempotency_key = ?", actorId, CANCEL_ENDPOINT, key);
    }

    private Map<Long, String> downtimeRelations(long downtimeId) {
        Map<Long, String> relations = new LinkedHashMap<>();
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "select work_order_id, relation_type from downtime_work_order where downtime_id = ?",
                downtimeId);
        for (Map<String, Object> row : rows) {
            relations.put(longValue(row, "work_order_id"), (String) row.get("relation_type"));
        }
        return relations;
    }

    private void assertInventoryInvariants(long partId) {
        Map<String, Object> part = partRow(partId);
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
        assertThat(postJson("/api/work-orders/" + workOrderId + "/dispatch",
                "{\"technician_id\":" + technicianId + "}", supervisorToken,
                nextKey("mysql-dispatch"), Map.of()).statusCode()).isEqualTo(200);
    }

    private void acceptOrder(long workOrderId) throws Exception {
        assertThat(postJson("/api/work-orders/" + workOrderId + "/accept",
                null, technicianToken, nextKey("mysql-accept"), Map.of()).statusCode()).isEqualTo(200);
    }

    private void confirmC(long workOrderId) throws Exception {
        assertThat(postJson("/api/work-orders/" + workOrderId + "/safety-confirmations",
                cConfirmBody(0, true, "已挂牌"), technicianToken,
                nextKey("mysql-confirm"), Map.of()).statusCode()).isEqualTo(200);
    }

    private long reserve(long workOrderId, long partId, String quantity) throws Exception {
        HttpResponse<String> reserved = postJson("/api/work-orders/" + workOrderId + "/reservations",
                "{\"part_id\":" + partId + ",\"quantity\":\"" + quantity + "\"}",
                technicianToken, nextKey("mysql-reserve"), Map.of());
        assertThat(reserved.statusCode()).isEqualTo(201);
        return longValue(json(reserved), "id");
    }

    private HttpResponse<String> issueReservation(long reservationId, String quantity, String key)
            throws Exception {
        return postJson("/api/reservations/" + reservationId + "/issue",
                "{\"quantity\":\"" + quantity + "\"}", storekeeperToken, key, Map.of());
    }

    private HttpResponse<String> returnReservation(long reservationId, String quantity, String key)
            throws Exception {
        return postJson("/api/reservations/" + reservationId + "/return",
                "{\"quantity\":\"" + quantity + "\"}", storekeeperToken, key, Map.of());
    }

    private HttpResponse<String> releaseReservation(long reservationId, String key) throws Exception {
        return postJson("/api/reservations/" + reservationId + "/release", null, supervisorToken, key, Map.of());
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

    private static BigDecimal decimal(String value) {
        return new BigDecimal(value);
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
        return longValue(json(response), "work_order_id");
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
