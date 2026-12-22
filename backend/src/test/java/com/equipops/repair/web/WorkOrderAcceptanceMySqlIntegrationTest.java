package com.equipops.repair.web;

import static com.equipops.testsupport.TestValues.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.math.BigDecimal;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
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
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import com.equipops.repair.AcceptanceActor;
import com.equipops.repair.WorkOrderAcceptanceService;
import com.equipops.shared.canonical.HashService;
import com.equipops.shared.idempotency.CommandResult;
import com.equipops.shared.idempotency.IdempotencyRequest;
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
 * Real MySQL 8.4 verification of submit-acceptance, operator acceptance and
 * supervisor close: persisted rows, audit/history, idempotency, permit reset,
 * downtime/equipment effects, reservation close rules and C-12 concurrent close.
 * Skipped when Docker is not available.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "JWT_SECRET=mysql-acceptance-jwt-secret-at-least-32-bytes-long"
        })
@Import(WorkOrderAcceptanceMySqlIntegrationTest.TestClockConfig.class)
class WorkOrderAcceptanceMySqlIntegrationTest extends MySqlTestSupport {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");
    private static final Instant T1 = T0.plus(Duration.ofMinutes(5));
    private static final Instant T2 = T0.plus(Duration.ofMinutes(10));
    private static final Instant T3 = T0.plus(Duration.ofMinutes(15));
    private static final Instant T4 = T0.plus(Duration.ofMinutes(18));
    private static final Instant T5 = T0.plus(Duration.ofMinutes(20));
    private static final Instant T6 = T0.plus(Duration.ofMinutes(25));
    private static final Instant T7 = T0.plus(Duration.ofMinutes(28));
    private static final List<String> FULL_BLOCKING = List.of(
            "loto", "energy_isolation", "technician_qualified",
            "work_instruction_approved", "key_equipment_permit");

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
    private WorkOrderAcceptanceService workOrderAcceptanceService;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private long operatorId;
    private long operator2Id;
    private long technicianId;
    private long supervisorId;
    private long storekeeperId;
    private String operatorToken;
    private String operator2Token;
    private String technicianToken;
    private String supervisorToken;
    private String storekeeperToken;

    @BeforeEach
    void resetDatabaseAndClock() throws Exception {
        clock.setInstant(T0);
        keySequence.set(0);
        cleanupBusinessRows();
        seedDatabase();
        insertUser("operator2", "二车间操作工", "operator", "workshop_2");
        insertUser("technician2", "另一维修工", "technician", "workshop_1");
        operatorId = userId("operator1");
        operator2Id = userId("operator2");
        technicianId = userId("technician1");
        supervisorId = userId("supervisor1");
        storekeeperId = userId("storekeeper1");
        operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        operator2Token = token(operator2Id, "operator2", Role.OPERATOR, "workshop_2");
        technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        storekeeperToken = token(storekeeperId, "storekeeper1", Role.STOREKEEPER, null);
    }

    @Test
    void submitAcceptanceAcceptanceClosePersistsRowsAuditIdempotencyAndStock() throws Exception {
        long partId = partId("SP-OIL-001");
        long workOrderId = createManualOrder(operatorToken, "CP-01-001", "overheat", "设备高温", true);
        dispatchOrder(supervisorToken, workOrderId, technicianId);
        acceptOrder(technicianToken, workOrderId);
        confirmAndReleaseOrder(supervisorToken, technicianToken, workOrderId);
        String startPath = "/api/work-orders/" + workOrderId + "/start";
        HttpResponse<String> started = postJson(startPath, startBody(2), technicianToken,
                nextKey("mysql-h-start"), Map.of());
        assertThat(started.statusCode()).isEqualTo(200);
        long cycleId = longValue(map(json(started).get("repair_cycle")), "id");

        HttpResponse<String> reserved = postJson("/api/work-orders/" + workOrderId + "/reservations",
                reserveBody(partId, "1.00"), technicianToken, nextKey("mysql-h-reserve"), Map.of());
        assertThat(reserved.statusCode()).isEqualTo(201);
        long reservationId = longValue(json(reserved), "id");
        assertThat(postJson("/api/reservations/" + reservationId + "/issue",
                "{\"quantity\":\"1.00\"}", storekeeperToken, nextKey("mysql-h-issue"), Map.of()).statusCode())
                .isEqualTo(200);
        assertThat(putJson("/api/work-orders/" + workOrderId + "/repair-record",
                repairRecordBody("轴承磨损", "更换轴承", "试运行正常", "1.50"),
                technicianToken, nextKey("mysql-h-record"), Map.of()).statusCode()).isEqualTo(200);

        String submitPath = "/api/work-orders/" + workOrderId + "/submit-acceptance";
        assertError(postJson(submitPath, null, technicianToken, null, Map.of()),
                400, "IDEMPOTENCY_KEY_REQUIRED");
        assertError(postBytes(submitPath, jsonWithInvalidUtf8Byte("{\"x\":\"", "\"}"),
                technicianToken, "mysql-submit-utf8", Map.of()), 400, "VALIDATION_ERROR");
        assertThat(countWhere("idempotency_record", "idempotency_key = 'mysql-submit-utf8'")).isZero();

        clock.setInstant(T1);
        HttpResponse<String> submitted = postJson(submitPath, null, technicianToken,
                "mysql-submit-0001", Map.of("X-Trace-Id", "trace-mysql-submit-0001"));
        assertThat(submitted.statusCode()).isEqualTo(200);
        assertThat(submitted.headers().firstValue("Idempotent-Replay")).isEmpty();
        OpenApiSchemaValidator.validate("WorkOrderActionResult", submitted.body());
        Map<String, Object> submitBody = json(submitted);
        assertKeys(submitBody, "work_order_id", "order_no", "status", "updated_at", "repair_cycle");
        JsonAssertions.assertFields(submitBody, "work_order_id", workOrderId, "status", "pending_acceptance",
                "updated_at", "2026-12-17T01:05:00Z");
        JsonAssertions.assertFields(map(submitBody.get("repair_cycle")), "ended_at", "2026-12-17T01:05:00Z");

        Map<String, Object> orderAfterSubmit = workOrderRow(workOrderId);
        JdbcRowAssertions.assertFields(orderAfterSubmit, "status", "pending_acceptance", "accepted_acceptance_at", null);
        assertTimestamps(orderAfterSubmit, "submit_acceptance_at", T1, "first_submitted_at", T1,
                "start_repair_at", T0, "updated_at", T1);
        Map<String, Object> cycleAfterSubmit = jdbcTemplate.queryForMap(
                "select * from repair_cycle where id = ?", cycleId);
        assertTimestamps(cycleAfterSubmit, "ended_at", T1);
        Map<String, Object> equipmentAfterSubmit = equipmentRow(equipmentId("CP-01-001"));
        JdbcRowAssertions.assertFields(equipmentAfterSubmit, "status", "down");
        assertTimestamps(equipmentAfterSubmit, "updated_at", T1);
        assertThat(jdbcTemplate.queryForObject(
                "select status from downtime where equipment_id = ? and status = 'active'",
                String.class, equipmentId("CP-01-001"))).isEqualTo("active");
        List<Map<String, Object>> historyAfterSubmit = historyRows(workOrderId);
        assertThat(historyAfterSubmit).hasSize(5);
        assertThat(historyAfterSubmit.stream().map(row -> row.get("to_status")).toList())
                .containsExactly("pending_dispatch", "assigned", "accepted", "in_progress",
                        "pending_acceptance");
        assertTimestamps(historyAfterSubmit.get(3), "left_at", T1);
        Map<String, Object> submitHistory = historyAfterSubmit.get(4);
        JdbcRowAssertions.assertFields(submitHistory, "from_status", "in_progress", "operator_id", technicianId,
                "left_at", null);
        assertTimestamps(submitHistory, "entered_at", T1);

        Map<String, Object> submitAudit = auditRow("work_order.submitted_for_acceptance", workOrderId);
        JdbcRowAssertions.assertFields(submitAudit, "actor_id", technicianId, "actor_role", "technician",
                "object_type", "work_order", "trace_id", "trace-mysql-submit-0001");
        assertTimestamps(submitAudit, "created_at", T1);
        assertThat(parseJson(submitAudit.get("before")))
                .containsExactlyInAnyOrderEntriesOf(Map.of("status", "in_progress"));
        Map<String, Object> submitAfter = parseJson(submitAudit.get("after"));
        assertKeys(submitAfter, "status", "repair_cycle_id", "submit_acceptance_at", "first_submitted_at");
        JsonAssertions.assertFields(submitAfter, "status", "pending_acceptance", "repair_cycle_id", cycleId,
                "submit_acceptance_at", "2026-12-17T01:05:00Z",
                "first_submitted_at", "2026-12-17T01:05:00Z");

        Map<String, Object> submitIdempotency = idempotencyRow(technicianId,
                "POST /api/work-orders/{id}/submit-acceptance", "mysql-submit-0001");
        JdbcRowAssertions.assertFields(submitIdempotency, "state", "completed", "response_status", 200,
                "request_hash", HashService.requestHash("POST", submitPath, null, null));
        HttpResponse<String> submitReplay = postJson(submitPath, null, technicianToken,
                "mysql-submit-0001", Map.of());
        assertThat(submitReplay.statusCode()).isEqualTo(200);
        assertThat(submitReplay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(submitReplay)).isEqualTo(submitBody);
        assertThat(countWhere("audit_log",
                "action = 'work_order.submitted_for_acceptance' and object_id = " + workOrderId))
                .isEqualTo(1);
        assertError(postJson(submitPath, null, technicianToken, "mysql-submit-0002", Map.of()),
                409, "INVALID_TRANSITION");
        Map<String, Object> submitRejected = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'work_order.transition_rejected' "
                        + "and object_id = ? order by id desc limit 1", workOrderId);
        assertThat(parseJson(submitRejected.get("after")))
                .containsEntry("attempted_action", "submit_acceptance")
                .containsEntry("expected_from", "in_progress");

        String acceptancePath = "/api/work-orders/" + workOrderId + "/acceptance";
        String acceptBody = acceptanceBody("passed", "验收通过", null);
        assertThat(postJson(acceptancePath, acceptBody, operatorToken, null, Map.of()).statusCode())
                .isEqualTo(400);
        assertError(postBytes(acceptancePath, jsonWithInvalidUtf8Byte(
                "{\"result\":\"passed\",\"comment\":\"验收", "\"}"),
                operatorToken, "mysql-accept-utf8", Map.of()), 400, "VALIDATION_ERROR");
        assertError(postJson(acceptancePath,
                "{\"result\":\"passed\",\"comment\":\"验收通过\",\"attachments\":[\"a.jpg\"]}",
                operatorToken, "mysql-accept-attach", Map.of()), 400, "VALIDATION_ERROR");
        assertError(postJson(acceptancePath,
                "{\"result\":\"rejected\",\"comment\":\"不通过\"}", operatorToken,
                "mysql-accept-noreason", Map.of()), 400, "VALIDATION_ERROR");
        assertThat(countWhere("acceptance_record", "work_order_id = " + workOrderId)).isZero();
        assertThat(countWhere("idempotency_record",
                "idempotency_key in ('mysql-accept-utf8', 'mysql-accept-attach', "
                        + "'mysql-accept-noreason')")).isZero();

        // Data scope: foreign-workshop operator gets 404; same-workshop operator gets 409
        // (pending_dispatch) only after the scope check.
        long workshop2OrderId = createManualOrder(supervisorToken, "CP-02-001", "overheat", "二车间", false);
        assertError(postJson("/api/work-orders/" + workshop2OrderId + "/acceptance",
                acceptBody, operatorToken, "mysql-scope-0001", Map.of()), 404, "NOT_FOUND");
        assertError(postJson("/api/work-orders/" + workshop2OrderId + "/acceptance",
                acceptBody, operator2Token, "mysql-scope-0002", Map.of()), 409, "INVALID_TRANSITION");
        assertThat(countWhere("acceptance_record", "work_order_id = " + workshop2OrderId)).isZero();

        clock.setInstant(T2);
        HttpResponse<String> accepted = postJson(acceptancePath, acceptBody, operatorToken,
                "mysql-pass-0001", Map.of("X-Trace-Id", "trace-mysql-pass-0001"));
        assertThat(accepted.statusCode()).isEqualTo(200);
        assertThat(accepted.headers().firstValue("Idempotent-Replay")).isEmpty();
        OpenApiSchemaValidator.validate("WorkOrderActionResult", accepted.body());
        Map<String, Object> acceptResponseBody = json(accepted);
        assertKeys(acceptResponseBody, "work_order_id", "order_no", "status", "updated_at",
                "acceptance_record_id");
        JsonAssertions.assertFields(acceptResponseBody, "status", "pending_close", "updated_at", "2026-12-17T01:10:00Z");
        long acceptanceRecordId = longValue(acceptResponseBody, "acceptance_record_id");

        Map<String, Object> acceptanceRow = jdbcTemplate.queryForMap(
                "select * from acceptance_record where id = ?", acceptanceRecordId);
        JdbcRowAssertions.assertFields(acceptanceRow, "work_order_id", workOrderId, "repair_cycle_id", cycleId,
                "result", "passed", "comment", "验收通过", "rework_reason", null, "accepted_by", operatorId);
        assertTimestamps(acceptanceRow, "accepted_at", T2, "created_at", T2);

        Map<String, Object> orderAfterPass = workOrderRow(workOrderId);
        JdbcRowAssertions.assertFields(orderAfterPass, "status", "pending_close", "active_dedup_key", null);
        assertTimestamps(orderAfterPass, "accepted_acceptance_at", T2,
                "submit_acceptance_at", T1, "first_submitted_at", T1);
        Map<String, Object> downtimeRow = latestDowntimeRow("CP-01-001");
        JdbcRowAssertions.assertFields(downtimeRow, "status", "ended");
        assertTimestamps(downtimeRow, "ended_at", T2);
        Map<String, Object> equipmentAfterPass = equipmentRow(equipmentId("CP-01-001"));
        JdbcRowAssertions.assertFields(equipmentAfterPass, "status", "running");
        assertTimestamps(equipmentAfterPass, "updated_at", T2);
        List<Map<String, Object>> historyAfterPass = historyRows(workOrderId);
        assertThat(historyAfterPass).hasSize(6);
        assertTimestamps(historyAfterPass.get(4), "left_at", T2);
        Map<String, Object> passHistory = historyAfterPass.get(5);
        JdbcRowAssertions.assertFields(passHistory, "from_status", "pending_acceptance", "to_status", "pending_close",
                "operator_id", operatorId, "left_at", null);
        assertTimestamps(passHistory, "entered_at", T2);

        Map<String, Object> passAudit = auditRow("work_order.acceptance_passed", workOrderId);
        JdbcRowAssertions.assertFields(passAudit, "actor_id", operatorId, "actor_role", "operator",
                "object_type", "work_order", "trace_id", "trace-mysql-pass-0001");
        assertTimestamps(passAudit, "created_at", T2);
        assertThat(parseJson(passAudit.get("before")))
                .containsExactlyInAnyOrderEntriesOf(Map.of("status", "pending_acceptance"));
        Map<String, Object> passAfter = parseJson(passAudit.get("after"));
        assertKeys(passAfter, "status", "acceptance_record_id", "result", "comment",
                "accepted_acceptance_at", "downtime_ended", "equipment_status");
        JsonAssertions.assertFields(passAfter, "status", "pending_close", "acceptance_record_id", acceptanceRecordId,
                "result", "passed", "comment", "验收通过", "accepted_acceptance_at",
                "2026-12-17T01:10:00Z", "downtime_ended", true, "equipment_status", "running");

        Map<String, Object> passIdempotency = idempotencyRow(operatorId,
                "POST /api/work-orders/{id}/acceptance", "mysql-pass-0001");
        JdbcRowAssertions.assertFields(passIdempotency, "state", "completed", "response_status", 200,
                "request_hash", HashService.requestHash("POST", acceptancePath, null, acceptBody));
        HttpResponse<String> passReplay = postJson(acceptancePath,
                "{\"comment\":\"验收通过\",\"result\":\"passed\"}", operatorToken,
                "mysql-pass-0001", Map.of());
        assertThat(passReplay.statusCode()).isEqualTo(200);
        assertThat(passReplay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(passReplay)).isEqualTo(acceptResponseBody);
        assertThat(countWhere("acceptance_record", "work_order_id = " + workOrderId)).isEqualTo(1);
        assertThat(countWhere("audit_log",
                "action = 'work_order.acceptance_passed' and object_id = " + workOrderId)).isEqualTo(1);
        assertError(postJson(acceptancePath, "{\"result\":\"passed\",\"comment\":3.0}",
                operatorToken, "mysql-pass-0001", Map.of()), 400, "VALIDATION_ERROR");
        assertThat(countWhere("acceptance_record", "work_order_id = " + workOrderId)).isEqualTo(1);
        assertThat(countWhere("audit_log",
                "action = 'work_order.acceptance_passed' and object_id = " + workOrderId)).isEqualTo(1);
        assertError(postJson(acceptancePath, acceptanceBody("passed", "不同意见", null),
                operatorToken, "mysql-pass-0001", Map.of()), 409, "IDEMPOTENCY_KEY_CONFLICT");

        long newSameFaultOrderId = createManualOrder(operatorToken, "CP-01-001", "overheat",
                "同故障新报修", false);
        assertThat(newSameFaultOrderId).isNotEqualTo(workOrderId);

        clock.setInstant(T3);
        String closePath = "/api/work-orders/" + workOrderId + "/close";
        assertThat(postJson(closePath, null, supervisorToken, null, Map.of()).statusCode())
                .isEqualTo(400);
        for (String forbiddenToken : List.of(operatorToken, technicianToken, storekeeperToken)) {
            assertThat(postJson(closePath, null, forbiddenToken, "mysql-close-forbid", Map.of())
                    .statusCode()).isEqualTo(403);
        }
        HttpResponse<String> closed = postJson(closePath, null, supervisorToken,
                "mysql-close-0001", Map.of("X-Trace-Id", "trace-mysql-close-0001"));
        assertThat(closed.statusCode()).isEqualTo(200);
        assertThat(closed.headers().firstValue("Idempotent-Replay")).isEmpty();
        OpenApiSchemaValidator.validate("WorkOrderActionResult", closed.body());
        Map<String, Object> closedBody = json(closed);
        assertKeys(closedBody, "work_order_id", "order_no", "status", "updated_at", "closed_at", "closed_by");
        JsonAssertions.assertFields(closedBody, "status", "completed", "updated_at", "2026-12-17T01:15:00Z",
                "closed_at", "2026-12-17T01:15:00Z", "closed_by", supervisorId);
        Map<String, Object> completedRow = workOrderRow(workOrderId);
        JdbcRowAssertions.assertFields(completedRow, "status", "completed", "closed_by", supervisorId);
        assertTimestamps(completedRow, "closed_at", T3, "updated_at", T3);
        List<Map<String, Object>> historyAfterClose = historyRows(workOrderId);
        assertThat(historyAfterClose).hasSize(7);
        assertTimestamps(historyAfterClose.get(5), "left_at", T3);
        Map<String, Object> closeHistory = historyAfterClose.get(6);
        JdbcRowAssertions.assertFields(closeHistory, "from_status", "pending_close", "to_status", "completed",
                "operator_id", supervisorId);
        assertTimestamps(closeHistory, "entered_at", T3);
        Map<String, Object> closeAudit = auditRow("work_order.closed", workOrderId);
        JdbcRowAssertions.assertFields(closeAudit, "actor_id", supervisorId, "actor_role", "supervisor",
                "trace_id", "trace-mysql-close-0001");
        assertTimestamps(closeAudit, "created_at", T3);
        assertThat(parseJson(closeAudit.get("before")))
                .containsExactlyInAnyOrderEntriesOf(Map.of("status", "pending_close"));
        Map<String, Object> closeAfter = parseJson(closeAudit.get("after"));
        assertKeys(closeAfter, "status", "closed_at", "closed_by");
        JsonAssertions.assertFields(closeAfter, "status", "completed", "closed_at", "2026-12-17T01:15:00Z",
                "closed_by", supervisorId);
        Map<String, Object> closeIdempotency = idempotencyRow(supervisorId,
                "POST /api/work-orders/{id}/close", "mysql-close-0001");
        JdbcRowAssertions.assertFields(closeIdempotency, "state", "completed", "response_status", 200,
                "request_hash", HashService.requestHash("POST", closePath, null, null));
        HttpResponse<String> closeReplay = postJson(closePath, null, supervisorToken,
                "mysql-close-0001", Map.of());
        assertThat(closeReplay.statusCode()).isEqualTo(200);
        assertThat(closeReplay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(closeReplay)).isEqualTo(closedBody);
        assertError(postJson(closePath, null, supervisorToken, "mysql-close-0002", Map.of()),
                409, "INVALID_TRANSITION");
        Map<String, Object> closeRejected = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'work_order.transition_rejected' "
                        + "and object_id = ? order by id desc limit 1", workOrderId);
        assertThat(parseJson(closeRejected.get("after")))
                .containsEntry("attempted_action", "close")
                .containsEntry("expected_from", "pending_close");

        Map<String, Object> reservationRow = jdbcTemplate.queryForMap(
                "select * from spare_part_reservation where id = ?", reservationId);
        JdbcRowAssertions.assertFields(reservationRow, "status", "issued", "issued_quantity", decimal("1.00"),
                "released_quantity", decimal("0.00"), "returned_quantity", decimal("0.00"));
        Map<String, Object> partRow = jdbcTemplate.queryForMap(
                "select * from spare_part where id = ?", partId);
        JdbcRowAssertions.assertFields(partRow, "on_hand_quantity", decimal("2.00"), "reserved_quantity", decimal("0.00"),
                "available_quantity", decimal("2.00"), "issued_quantity", decimal("1.00"), "returned_quantity", decimal("0.00"));
        assertThat(countWhere("stock_movement",
                "work_order_id = " + workOrderId + " and `type` = 'issue'")).isEqualTo(1);
        assertThat(countWhere("stock_movement",
                "work_order_id = " + workOrderId + " and `type` = 'return'")).isZero();
    }

    @Test
    void rejectionCreatesNewHoldPermitAndReworkCycleInMysql() throws Exception {
        long workOrderId = createManualOrder(operatorToken, "CP-01-001", "noise", "返工场景", true);
        dispatchOrder(supervisorToken, workOrderId, technicianId);
        acceptOrder(technicianToken, workOrderId);
        confirmAndReleaseOrder(supervisorToken, technicianToken, workOrderId);
        assertThat(postJson("/api/work-orders/" + workOrderId + "/start", startBody(2),
                technicianToken, nextKey("mysql-r-start"), Map.of()).statusCode()).isEqualTo(200);
        long firstCycleId = jdbcTemplate.queryForObject(
                "select id from repair_cycle where work_order_id = ? and cycle_no = 1",
                Long.class, workOrderId);
        assertThat(putJson("/api/work-orders/" + workOrderId + "/repair-record",
                repairRecordBody("首轮原因", "首轮措施", "首轮结果", "1.00"), technicianToken,
                nextKey("mysql-r-record1"), Map.of()).statusCode()).isEqualTo(200);

        clock.setInstant(T1);
        assertThat(postJson("/api/work-orders/" + workOrderId + "/submit-acceptance", null,
                technicianToken, "mysql-r-submit-0001", Map.of()).statusCode()).isEqualTo(200);

        clock.setInstant(T2);
        HttpResponse<String> rejected = postJson("/api/work-orders/" + workOrderId + "/acceptance",
                acceptanceBody("rejected", "压力回升过快", "返工排查密封"), operatorToken,
                "mysql-r-reject-0001", Map.of("X-Trace-Id", "trace-mysql-reject-0001"));
        assertThat(rejected.statusCode()).isEqualTo(200);
        Map<String, Object> rejectedBody = json(rejected);
        assertThat(rejectedBody.get("status")).isEqualTo("returned");
        long firstAcceptanceRecordId = longValue(rejectedBody, "acceptance_record_id");
        Map<String, Object> firstAcceptanceRow = jdbcTemplate.queryForMap(
                "select * from acceptance_record where id = ?", firstAcceptanceRecordId);
        JdbcRowAssertions.assertFields(firstAcceptanceRow, "result", "rejected", "comment", "压力回升过快",
                "rework_reason", "返工排查密封", "accepted_by", operatorId);
        assertTimestamps(firstAcceptanceRow, "accepted_at", T2);

        Map<String, Object> returnedOrder = workOrderRow(workOrderId);
        JdbcRowAssertions.assertFields(returnedOrder, "status", "returned");
        assertTimestamps(returnedOrder, "accepted_acceptance_at", T2,
                "submit_acceptance_at", T1, "first_submitted_at", T1);
        assertThat(jdbcTemplate.queryForObject(
                "select status from equipment where id = ?", String.class, equipmentId("CP-01-001")))
                .isEqualTo("down");

        List<Map<String, Object>> permitRows = jdbcTemplate.queryForList(
                "select * from safety_permit where work_order_id = ? order by version asc", workOrderId);
        assertThat(permitRows).hasSize(3);
        Map<String, Object> resetPermit = permitRows.get(2);
        JdbcRowAssertions.assertFields(resetPermit, "version", 3, "risk_level", "full", "result", "HOLD",
                "created_by", operatorId);
        assertTimestamps(resetPermit, "evaluated_at", T2);
        List<Map<String, Object>> resetChecks = jdbcTemplate.queryForList(
                "select * from safety_permit_check where permit_id = ? order by id asc",
                longValue(resetPermit, "id"));
        assertThat(resetChecks).hasSize(7);
        assertThat(resetChecks.stream().map(row -> row.get("check_code")).toList())
                .containsExactlyInAnyOrderElementsOf(List.of(
                        "loto", "energy_isolation", "technician_qualified",
                        "work_instruction_approved", "key_equipment_permit",
                        "shutdown_window", "emergency_work_escalation"));
        for (Map<String, Object> check : resetChecks) {
            JdbcRowAssertions.assertFields(check, "status", "pending", "evidence", null, "submitted_by", null,
                    "submitted_at", null, "reviewed_by", null, "reviewed_at", null, "review_comment", null);
        }
        Map<String, Object> rejectAudit = auditRow("work_order.acceptance_rejected", workOrderId);
        JdbcRowAssertions.assertFields(rejectAudit, "actor_id", operatorId, "actor_role", "operator",
                "trace_id", "trace-mysql-reject-0001");
        assertTimestamps(rejectAudit, "created_at", T2);
        assertThat(parseJson(rejectAudit.get("before")))
                .containsExactlyInAnyOrderEntriesOf(Map.of("status", "pending_acceptance"));
        Map<String, Object> rejectAfter = parseJson(rejectAudit.get("after"));
        assertKeys(rejectAfter, "status", "acceptance_record_id", "result", "comment",
                "rework_reason", "new_permit_version", "accepted_acceptance_at", "equipment_status");
        JsonAssertions.assertFields(rejectAfter, "status", "returned", "acceptance_record_id", firstAcceptanceRecordId,
                "result", "rejected", "comment", "压力回升过快", "rework_reason", "返工排查密封",
                "new_permit_version", 3, "accepted_acceptance_at", "2026-12-17T01:10:00Z",
                "equipment_status", "down");
        List<Map<String, Object>> historyAfterReject = historyRows(workOrderId);
        assertThat(historyAfterReject).hasSize(6);
        JdbcRowAssertions.assertFields(historyAfterReject.getLast(), "from_status", "pending_acceptance",
                "to_status", "returned");

        clock.setInstant(T3);
        assertThat(postJson("/api/work-orders/" + workOrderId + "/safety-confirmations",
                fullConfirmBody(3, fullSatisfiedChecks()), technicianToken,
                "mysql-r-confirm-0001", Map.of()).statusCode()).isEqualTo(200);
        assertThat(postJson("/api/work-orders/" + workOrderId + "/safety-permits/review",
                reviewBody(4, fullApprovalDecisions()), supervisorToken,
                "mysql-r-review-0001", Map.of()).statusCode()).isEqualTo(200);
        clock.setInstant(T4);
        HttpResponse<String> reworkStarted = postJson(
                "/api/work-orders/" + workOrderId + "/start", startBody(5), technicianToken,
                "mysql-r-start-0002", Map.of());
        assertThat(reworkStarted.statusCode()).isEqualTo(200);
        Map<String, Object> reworkCycleBody = map(json(reworkStarted).get("repair_cycle"));
        JsonAssertions.assertFields(reworkCycleBody, "cycle_no", 2, "is_rework", true,
                "started_at", "2026-12-17T01:18:00Z");
        long secondCycleId = longValue(reworkCycleBody, "id");
        assertThat(jdbcTemplate.queryForObject(
                "select status from equipment where id = ?", String.class, equipmentId("CP-01-001")))
                .isEqualTo("maintenance");
        assertThat(putJson("/api/work-orders/" + workOrderId + "/repair-record",
                repairRecordBody("返工原因", "返工措施", "返工结果", "2.00"), technicianToken,
                "mysql-r-record2-0001", Map.of()).statusCode()).isEqualTo(200);

        clock.setInstant(T5);
        assertThat(postJson("/api/work-orders/" + workOrderId + "/submit-acceptance", null,
                technicianToken, "mysql-r-submit-0002", Map.of()).statusCode()).isEqualTo(200);
        Map<String, Object> orderAfterSecondSubmit = workOrderRow(workOrderId);
        JdbcRowAssertions.assertFields(orderAfterSecondSubmit, "status", "pending_acceptance");
        assertTimestamps(orderAfterSecondSubmit, "submit_acceptance_at", T5,
                "first_submitted_at", T1, "accepted_acceptance_at", T2);
        List<Map<String, Object>> cycles = jdbcTemplate.queryForList(
                "select * from repair_cycle where work_order_id = ? order by cycle_no asc", workOrderId);
        assertThat(cycles).hasSize(2);
        JdbcRowAssertions.assertFields(cycles.get(0), "id", firstCycleId, "cycle_no", 1);
        assertTimestamps(cycles.get(0), "ended_at", T1);
        JdbcRowAssertions.assertBooleanColumn(cycles.get(0), "is_rework", false);
        JdbcRowAssertions.assertFields(cycles.get(1), "id", secondCycleId, "cycle_no", 2);
        JdbcRowAssertions.assertBooleanColumn(cycles.get(1), "is_rework", true);
        assertTimestamps(cycles.get(1), "started_at", T4, "ended_at", T5);
        assertThat(countWhere("audit_log",
                "action = 'work_order.submitted_for_acceptance' and object_id = " + workOrderId))
                .isEqualTo(2);

        clock.setInstant(T6);
        HttpResponse<String> passed = postJson("/api/work-orders/" + workOrderId + "/acceptance",
                acceptanceBody("passed", "返工验收通过", null), operatorToken,
                "mysql-r-pass-0001", Map.of());
        assertThat(passed.statusCode()).isEqualTo(200);
        Map<String, Object> passedBody = json(passed);
        assertThat(passedBody.get("status")).isEqualTo("pending_close");
        long secondAcceptanceRecordId = longValue(passedBody, "acceptance_record_id");
        assertThat(jdbcTemplate.queryForObject(
                "select repair_cycle_id from acceptance_record where id = ?",
                Long.class, secondAcceptanceRecordId)).isEqualTo(secondCycleId);
        Map<String, Object> downtimeRow = latestDowntimeRow("CP-01-001");
        JdbcRowAssertions.assertFields(downtimeRow, "status", "ended");
        assertTimestamps(downtimeRow, "ended_at", T6);
        assertThat(jdbcTemplate.queryForObject(
                "select status from equipment where id = ?", String.class, equipmentId("CP-01-001")))
                .isEqualTo("running");

        clock.setInstant(T7);
        HttpResponse<String> closed = postJson("/api/work-orders/" + workOrderId + "/close", null,
                supervisorToken, "mysql-r-close-0001", Map.of());
        assertThat(closed.statusCode()).isEqualTo(200);
        Map<String, Object> completedRow = workOrderRow(workOrderId);
        JdbcRowAssertions.assertFields(completedRow, "status", "completed", "closed_by", supervisorId);
        assertTimestamps(completedRow, "closed_at", T7);
        List<Map<String, Object>> finalHistory = historyRows(workOrderId);
        assertThat(finalHistory.stream().map(row -> row.get("to_status")).toList())
                .containsExactly("pending_dispatch", "assigned", "accepted", "in_progress",
                        "pending_acceptance", "returned", "in_progress", "pending_acceptance",
                        "pending_close", "completed");
        assertThat(countWhere("acceptance_record", "work_order_id = " + workOrderId)).isEqualTo(2);
        assertThat(countWhere("safety_permit", "work_order_id = " + workOrderId)).isEqualTo(5);
    }

    @Test
    void closeReservationRulesAndC12ConcurrencyInMysql() throws Exception {
        long partId = partId("SP-OIL-001");

        // active reservation blocks close; releasing the remaining reservation unblocks it.
        long activeOrderId = startCInProgressOrder("noise");
        long activeReservationId = reserveOrder(activeOrderId, partId, "1.00");
        submitAndPassC(activeOrderId);
        String activeClosePath = "/api/work-orders/" + activeOrderId + "/close";
        assertError(postJson(activeClosePath, null, supervisorToken,
                "mysql-c-active-0001", Map.of()), 409, "ACTIVE_RESERVATION_ON_CLOSE");
        assertThat(jdbcTemplate.queryForObject(
                "select status from work_order where id = ?", String.class, activeOrderId))
                .isEqualTo("pending_close");
        assertThat(countWhere("audit_log",
                "action = 'work_order.closed' and object_id = " + activeOrderId)).isZero();
        assertThat(countWhere("idempotency_record",
                "idempotency_key = 'mysql-c-active-0001'")).isZero();
        assertThat(postJson("/api/reservations/" + activeReservationId + "/release", null,
                supervisorToken, "mysql-c-release-0001", Map.of()).statusCode()).isEqualTo(200);
        assertThat(postJson(activeClosePath, null, supervisorToken,
                "mysql-c-active-0002", Map.of()).statusCode()).isEqualTo(200);
        JdbcRowAssertions.assertFields(reservationRow(activeReservationId), "status", "released",
                "issued_quantity", decimal("0.00"), "released_quantity", decimal("1.00"), "returned_quantity", decimal("0.00"));

        // partially_issued blocks close; after releasing remaining, issued stock stays consumed.
        long partialOrderId = startCInProgressOrder("overheat");
        long partialReservationId = reserveOrder(partialOrderId, partId, "2.00");
        assertThat(postJson("/api/reservations/" + partialReservationId + "/issue",
                "{\"quantity\":\"1.00\"}", storekeeperToken, nextKey("mysql-c-partial-issue"), Map.of())
                .statusCode()).isEqualTo(200);
        submitAndPassC(partialOrderId);
        String partialClosePath = "/api/work-orders/" + partialOrderId + "/close";
        assertError(postJson(partialClosePath, null, supervisorToken,
                "mysql-c-partial-0001", Map.of()), 409, "ACTIVE_RESERVATION_ON_CLOSE");
        assertThat(postJson("/api/reservations/" + partialReservationId + "/release", null,
                supervisorToken, "mysql-c-partial-release", Map.of()).statusCode()).isEqualTo(200);
        assertThat(postJson(partialClosePath, null, supervisorToken,
                "mysql-c-partial-0002", Map.of()).statusCode()).isEqualTo(200);
        JdbcRowAssertions.assertFields(reservationRow(partialReservationId), "status", "released",
                "issued_quantity", decimal("1.00"), "released_quantity", decimal("1.00"), "returned_quantity", decimal("0.00"));
        JdbcRowAssertions.assertFields(partRow(partId), "on_hand_quantity", decimal("2.00"), "reserved_quantity", decimal("0.00"),
                "issued_quantity", decimal("1.00"), "returned_quantity", decimal("0.00"));

        // issued reservation does not block close and is not auto-returned.
        long issuedOrderId = startCInProgressOrder("vibration");
        long issuedReservationId = reserveOrder(issuedOrderId, partId, "1.00");
        assertThat(postJson("/api/reservations/" + issuedReservationId + "/issue",
                "{\"quantity\":\"1.00\"}", storekeeperToken, nextKey("mysql-c-issued-issue"), Map.of())
                .statusCode()).isEqualTo(200);
        submitAndPassC(issuedOrderId);
        assertThat(postJson("/api/work-orders/" + issuedOrderId + "/close", null,
                supervisorToken, "mysql-c-issued-close", Map.of()).statusCode()).isEqualTo(200);
        JdbcRowAssertions.assertFields(reservationRow(issuedReservationId), "status", "issued",
                "issued_quantity", decimal("1.00"), "released_quantity", decimal("0.00"), "returned_quantity", decimal("0.00"));
        JdbcRowAssertions.assertFields(partRow(partId), "on_hand_quantity", decimal("1.00"), "reserved_quantity", decimal("0.00"),
                "issued_quantity", decimal("2.00"), "returned_quantity", decimal("0.00"));
        assertThat(countWhere("stock_movement",
                "part_id = " + partId + " and `type` = 'issue'")).isEqualTo(2);
        assertThat(countWhere("stock_movement",
                "part_id = " + partId + " and `type` = 'return'")).isZero();

        // C-12: 10 concurrent closes with different keys -> exactly one success.
        long concurrentOrderId = startCInProgressOrder("noise");
        submitAndPassC(concurrentOrderId);
        String closePath = "/api/work-orders/" + concurrentOrderId + "/close";
        int concurrency = 10;
        List<HttpResponse<String>> responses = runConcurrently(concurrency, index -> () -> postJson(
                closePath, null, supervisorToken,
                "mysql-c12-close-" + String.format("%04d", index), Map.of()));
        long successes = responses.stream().filter(r -> r.statusCode() == 200).count();
        long conflicts = responses.stream()
                .filter(r -> r.statusCode() == 409
                        && "INVALID_TRANSITION".equals(json(r).get("code")))
                .count();
        assertThat(successes).isEqualTo(1);
        assertThat(conflicts).isEqualTo(concurrency - 1);
        assertThat(jdbcTemplate.queryForObject(
                "select status from work_order where id = ?", String.class, concurrentOrderId))
                .isEqualTo("completed");
        assertThat(countWhere("audit_log",
                "action = 'work_order.closed' and object_id = " + concurrentOrderId)).isEqualTo(1);
        assertThat(countWhere("work_order_status_history",
                "work_order_id = " + concurrentOrderId + " and to_status = 'completed'")).isEqualTo(1);
        assertThat(countWhere("idempotency_record",
                "endpoint = 'POST /api/work-orders/{id}/close' and idempotency_key like "
                        + "'mysql-c12-close-%' and state = 'completed'")).isEqualTo(1);
        assertThat(countWhere("idempotency_record",
                "endpoint = 'POST /api/work-orders/{id}/close' and idempotency_key like "
                        + "'mysql-c12-close-%'")).isEqualTo(1);
    }

    @Test
    void rejectionRollsBackAcceptanceAndNewPermitWhenIdempotencyCompletionLosesOwnership()
            throws Exception {
        long workOrderId = createManualOrder(operatorToken, "CP-01-001", "overheat", "拒收回滚", true);
        dispatchOrder(supervisorToken, workOrderId, technicianId);
        acceptOrder(technicianToken, workOrderId);
        confirmAndReleaseOrder(supervisorToken, technicianToken, workOrderId);
        assertThat(postJson("/api/work-orders/" + workOrderId + "/start", startBody(2),
                technicianToken, nextKey("mysql-f11-start"), Map.of()).statusCode()).isEqualTo(200);
        assertThat(putJson("/api/work-orders/" + workOrderId + "/repair-record",
                repairRecordBody("原因", "措施", "结果", "1.00"), technicianToken,
                nextKey("mysql-f11-record"), Map.of()).statusCode()).isEqualTo(200);
        clock.setInstant(T1);
        assertThat(postJson("/api/work-orders/" + workOrderId + "/submit-acceptance", null,
                technicianToken, nextKey("mysql-f11-submit"), Map.of()).statusCode()).isEqualTo(200);

        int permitsBefore = countWhere("safety_permit", "work_order_id = " + workOrderId);
        int checksBefore = countWhere("safety_permit_check",
                "permit_id in (select id from safety_permit where work_order_id = " + workOrderId + ")");
        int historyBefore = countWhere("work_order_status_history",
                "work_order_id = " + workOrderId);
        int auditBefore = countWhere("audit_log", "1 = 1");
        clock.setInstant(T2);

        OwnerExpiringIdempotencyStore faultStore = new OwnerExpiringIdempotencyStore(
                new JdbcIdempotencyStore(jdbcTemplate), dataSource);
        IdempotentCommandExecutor executor = new IdempotentCommandExecutor(
                faultStore, new SpringIdempotencyTransactionRunner(transactionManager),
                jsonMapper, clock);
        String body = acceptanceBody("rejected", "压力异常", "重新排查");
        String path = "/api/work-orders/" + workOrderId + "/acceptance";
        String key = "mysql-f11-reject-0001";
        IdempotencyRequest request = new IdempotencyRequest(
                operatorId, WorkOrderAcceptanceController.ACCEPTANCE_ENDPOINT, key,
                "POST", path, null, body);
        faultStore.armOwnerExpiryOnNextComplete();
        Throwable thrown = catchThrowable(() -> executor.execute(
                request, AcceptanceResponse.class, context -> new CommandResult<>(
                        200, AcceptanceResponse.from(workOrderAcceptanceService.recordAcceptance(
                                workOrderId, body,
                                new AcceptanceActor(operatorId, "operator", "workshop_1"),
                                "127.0.0.1")))));
        assertThat(thrown).isInstanceOf(ApiException.class);
        ApiException error = (ApiException) thrown;
        assertThat(error.status()).isEqualTo(org.springframework.http.HttpStatus.CONFLICT);
        assertThat(error.code()).isEqualTo("IDEMPOTENCY_OWNER_LOST");

        Map<String, Object> orderAfter = workOrderRow(workOrderId);
        JdbcRowAssertions.assertFields(orderAfter, "status", "pending_acceptance", "accepted_acceptance_at", null);
        assertTimestamps(orderAfter, "updated_at", T1);
        assertThat(countWhere("acceptance_record", "work_order_id = " + workOrderId)).isZero();
        assertThat(countWhere("safety_permit", "work_order_id = " + workOrderId))
                .isEqualTo(permitsBefore);
        assertThat(countWhere("safety_permit_check",
                "permit_id in (select id from safety_permit where work_order_id = " + workOrderId + ")"))
                .isEqualTo(checksBefore);
        assertThat(jdbcTemplate.queryForObject(
                "select max(version) from safety_permit where work_order_id = ?",
                Integer.class, workOrderId)).isEqualTo(2);
        assertThat(countWhere("work_order_status_history", "work_order_id = " + workOrderId))
                .isEqualTo(historyBefore);
        assertThat(countWhere("audit_log", "1 = 1")).isEqualTo(auditBefore);
        assertThat(countWhere("audit_log",
                "action = 'work_order.acceptance_rejected' and object_id = " + workOrderId)).isZero();
        Map<String, Object> idem = jdbcTemplate.queryForMap(
                "select * from idempotency_record where actor_id = ? and endpoint = ? "
                        + "and idempotency_key = ?",
                operatorId, WorkOrderAcceptanceController.ACCEPTANCE_ENDPOINT, key);
        JdbcRowAssertions.assertFields(idem, "state", "processing", "owner_token", "takeover-owner-token",
                "response_status", null);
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

    private Map<String, Object> equipmentRow(long equipmentId) {
        return jdbcTemplate.queryForMap(
                "select status, updated_at from equipment where id = ?", equipmentId);
    }

    private Map<String, Object> latestDowntimeRow(String assetCode) {
        return jdbcTemplate.queryForMap(
                "select * from downtime where equipment_id = ? order by id desc limit 1",
                equipmentId(assetCode));
    }

    private Map<String, Object> reservationRow(long reservationId) {
        return jdbcTemplate.queryForMap(
                "select * from spare_part_reservation where id = ?", reservationId);
    }

    private Map<String, Object> partRow(long partId) {
        return jdbcTemplate.queryForMap("select * from spare_part where id = ?", partId);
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

    private Map<String, Object> idempotencyRow(long actorId, String endpoint, String key) {
        return jdbcTemplate.queryForMap(
                "select * from idempotency_record where actor_id = ? and endpoint = ? "
                        + "and idempotency_key = ?", actorId, endpoint, key);
    }

    private void insertUser(String username, String displayName, String role, String workshop) {
        jdbcTemplate.update("insert into `user` "
                        + "(username, password_hash, display_name, role, workshop, enabled) "
                        + "select ?, password_hash, ?, ?, ?, 1 from `user` where username = 'technician1'",
                username, displayName, role, workshop);
    }

    private long startCInProgressOrder(String faultTypeCode) throws Exception {
        long workOrderId = createManualOrder(operatorToken, "CP-01-002", faultTypeCode, "C 类流程", false);
        dispatchOrder(supervisorToken, workOrderId, technicianId);
        acceptOrder(technicianToken, workOrderId);
        assertThat(postJson("/api/work-orders/" + workOrderId + "/safety-confirmations",
                cConfirmBody(0, true, "已挂牌"), technicianToken,
                nextKey("mysql-c-confirm"), Map.of()).statusCode()).isEqualTo(200);
        assertThat(postJson("/api/work-orders/" + workOrderId + "/start", startBody(1),
                technicianToken, nextKey("mysql-c-start"), Map.of()).statusCode()).isEqualTo(200);
        return workOrderId;
    }

    private long reserveOrder(long workOrderId, long partId, String quantity) throws Exception {
        HttpResponse<String> reserved = postJson("/api/work-orders/" + workOrderId + "/reservations",
                reserveBody(partId, quantity), technicianToken, nextKey("mysql-c-reserve"), Map.of());
        assertThat(reserved.statusCode()).isEqualTo(201);
        return longValue(json(reserved), "id");
    }

    private void submitAndPassC(long workOrderId) throws Exception {
        assertThat(putJson("/api/work-orders/" + workOrderId + "/repair-record",
                repairRecordBody("原因", "措施", "结果", "1.00"), technicianToken,
                nextKey("mysql-c-record"), Map.of()).statusCode()).isEqualTo(200);
        assertThat(postJson("/api/work-orders/" + workOrderId + "/submit-acceptance", null,
                technicianToken, nextKey("mysql-c-submit"), Map.of()).statusCode()).isEqualTo(200);
        assertThat(postJson("/api/work-orders/" + workOrderId + "/acceptance",
                acceptanceBody("passed", "C 类验收通过", null), operatorToken,
                nextKey("mysql-c-pass"), Map.of()).statusCode()).isEqualTo(200);
    }

    private void confirmAndReleaseOrder(String supervisorToken, String technicianToken,
                                        long workOrderId) throws Exception {
        assertThat(postJson("/api/work-orders/" + workOrderId + "/safety-confirmations",
                fullConfirmBody(0, fullSatisfiedChecks()), technicianToken,
                nextKey("mysql-confirm"), Map.of()).statusCode()).isEqualTo(200);
        assertThat(postJson("/api/work-orders/" + workOrderId + "/safety-permits/review",
                reviewBody(1, fullApprovalDecisions()), supervisorToken,
                nextKey("mysql-review"), Map.of()).statusCode()).isEqualTo(200);
    }

    private void acceptOrder(String technicianToken, long workOrderId) throws Exception {
        assertThat(postJson("/api/work-orders/" + workOrderId + "/accept",
                null, technicianToken, nextKey("mysql-accept"), Map.of()).statusCode()).isEqualTo(200);
    }

    private void dispatchOrder(String supervisorToken, long workOrderId, long technicianId) throws Exception {
        assertThat(postJson("/api/work-orders/" + workOrderId + "/dispatch",
                "{\"technician_id\":" + technicianId + "}", supervisorToken,
                nextKey("mysql-dispatch"), Map.of()).statusCode()).isEqualTo(200);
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

    private String startBody(int expectedPermitVersion) {
        return "{\"expected_permit_version\":" + expectedPermitVersion + "}";
    }

    private String reserveBody(long partId, String quantity) {
        return "{\"part_id\":" + partId + ",\"quantity\":\"" + quantity + "\"}";
    }

    private String acceptanceBody(String result, String comment, String reworkReason) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("result", result);
        if (comment != null) {
            body.put("comment", comment);
        }
        if (reworkReason != null) {
            body.put("rework_reason", reworkReason);
        }
        return jsonMapper.writeValueAsString(body);
    }

    private List<Map<String, Object>> fullApprovalDecisions() {
        return List.of(
                decision("shutdown_window", "approve", null),
                decision("emergency_work_escalation", "approve", null));
    }

    private Map<String, Object> check(String code, boolean satisfied, String evidence) {
        Map<String, Object> check = new LinkedHashMap<>();
        check.put("check_code", code);
        check.put("satisfied", satisfied);
        if (evidence != null) {
            check.put("evidence", evidence);
        }
        return check;
    }

    private List<Map<String, Object>> fullSatisfiedChecks() {
        List<Map<String, Object>> checks = new ArrayList<>();
        for (String code : FULL_BLOCKING) {
            checks.add(check(code, true, code + "-证据"));
        }
        return checks;
    }

    private String fullConfirmBody(int expectedVersion, List<Map<String, Object>> checks) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("expected_version", expectedVersion);
        body.put("checks", checks);
        return jsonMapper.writeValueAsString(body);
    }

    private String cConfirmBody(int expectedVersion, boolean satisfied, String evidence) {
        return fullConfirmBody(expectedVersion, List.of(check("loto", satisfied, evidence)));
    }

    private Map<String, Object> decision(String code, String decision, String comment) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("check_code", code);
        item.put("decision", decision);
        if (comment != null) {
            item.put("comment", comment);
        }
        return item;
    }

    private String reviewBody(int expectedVersion, List<Map<String, Object>> decisions) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("expected_version", expectedVersion);
        body.put("decisions", decisions);
        return jsonMapper.writeValueAsString(body);
    }

    private String repairRecordBody(String cause, String measures, String testResult, String laborHours) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("cause", cause);
        body.put("measures", measures);
        body.put("test_result", testResult);
        body.put("labor_hours", laborHours);
        return jsonMapper.writeValueAsString(body);
    }

    private static BigDecimal decimal(String value) {
        return new BigDecimal(value);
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
