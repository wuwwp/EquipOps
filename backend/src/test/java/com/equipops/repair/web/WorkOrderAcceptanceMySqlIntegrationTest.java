package com.equipops.repair.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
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
import com.equipops.repair.AcceptanceActor;
import com.equipops.repair.WorkOrderAcceptanceService;
import com.equipops.shared.canonical.HashService;
import com.equipops.shared.idempotency.CommandResult;
import com.equipops.shared.idempotency.IdempotencyRequest;
import com.equipops.shared.idempotency.IdempotentCommandExecutor;
import com.equipops.shared.idempotency.JdbcIdempotencyStore;
import com.equipops.shared.idempotency.SpringIdempotencyTransactionRunner;
import com.equipops.shared.security.JwtTokenService;
import com.equipops.shared.security.Role;
import com.equipops.shared.web.ApiException;
import com.equipops.testsupport.MutableClock;
import com.equipops.testsupport.OpenApiSchemaValidator;
import com.equipops.testsupport.OwnerExpiringIdempotencyStore;

import tools.jackson.databind.json.JsonMapper;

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
class WorkOrderAcceptanceMySqlIntegrationTest {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");
    private static final Instant T1 = T0.plus(Duration.ofMinutes(5));
    private static final Instant T2 = T0.plus(Duration.ofMinutes(10));
    private static final Instant T3 = T0.plus(Duration.ofMinutes(15));
    private static final Instant T4 = T0.plus(Duration.ofMinutes(18));
    private static final Instant T5 = T0.plus(Duration.ofMinutes(20));
    private static final Instant T6 = T0.plus(Duration.ofMinutes(25));
    private static final Instant T7 = T0.plus(Duration.ofMinutes(28));
    private static final String PASSWORD = "DemoPass123";
    private static final List<String> FULL_BLOCKING = List.of(
            "loto", "energy_isolation", "technician_qualified",
            "work_instruction_approved", "key_equipment_permit");
    private static final List<String> FULL_APPROVAL = List.of(
            "shutdown_window", "emergency_work_escalation");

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
        DatabaseSeeder.seed(dataSource, PASSWORD);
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
        long partId = sparePartId("SP-OIL-001");
        long workOrderId = createManualOrder(operatorToken, "CP-01-001", "overheat", "设备高温", true);
        dispatchOrder(supervisorToken, workOrderId, technicianId);
        acceptOrder(technicianToken, workOrderId);
        confirmAndReleaseOrder(supervisorToken, technicianToken, workOrderId);
        String startPath = "/api/work-orders/" + workOrderId + "/start";
        HttpResponse<String> started = postJson(startPath, startBody(2), technicianToken,
                nextKey("mysql-h-start"), Map.of());
        assertThat(started.statusCode()).isEqualTo(200);
        long cycleId = ((Number) map(json(started).get("repair_cycle")).get("id")).longValue();

        HttpResponse<String> reserved = postJson("/api/work-orders/" + workOrderId + "/reservations",
                reserveBody(partId, "1.00"), technicianToken, nextKey("mysql-h-reserve"), Map.of());
        assertThat(reserved.statusCode()).isEqualTo(201);
        long reservationId = ((Number) json(reserved).get("id")).longValue();
        assertThat(postJson("/api/reservations/" + reservationId + "/issue",
                "{\"quantity\":\"1.00\"}", storekeeperToken, nextKey("mysql-h-issue"), Map.of()).statusCode())
                .isEqualTo(200);
        assertThat(putJson("/api/work-orders/" + workOrderId + "/repair-record",
                repairRecordBody("轴承磨损", "更换轴承", "试运行正常", "1.50"),
                technicianToken, nextKey("mysql-h-record"), Map.of()).statusCode()).isEqualTo(200);

        String submitPath = "/api/work-orders/" + workOrderId + "/submit-acceptance";
        HttpResponse<String> submitMissingKey = postJson(submitPath, null, technicianToken, null, Map.of());
        assertThat(submitMissingKey.statusCode()).isEqualTo(400);
        assertThat(json(submitMissingKey).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        HttpResponse<String> submitInvalidUtf8 = postBytes(submitPath,
                jsonWithInvalidUtf8Byte("{\"x\":\"", "\"}"), technicianToken,
                "mysql-submit-utf8", Map.of());
        assertThat(submitInvalidUtf8.statusCode()).isEqualTo(400);
        assertThat(json(submitInvalidUtf8).get("code")).isEqualTo("VALIDATION_ERROR");
        assertThat(countWhere("idempotency_record", "idempotency_key = 'mysql-submit-utf8'")).isZero();

        clock.setInstant(T1);
        HttpResponse<String> submitted = postJson(submitPath, null, technicianToken,
                "mysql-submit-0001", Map.of("X-Trace-Id", "trace-mysql-submit-0001"));
        assertThat(submitted.statusCode()).isEqualTo(200);
        assertThat(submitted.headers().firstValue("Idempotent-Replay")).isEmpty();
        OpenApiSchemaValidator.validate("WorkOrderActionResult", submitted.body());
        Map<String, Object> submitBody = json(submitted);
        assertThat(submitBody.keySet()).containsExactlyInAnyOrder(
                "work_order_id", "order_no", "status", "updated_at", "repair_cycle");
        assertThat(((Number) submitBody.get("work_order_id")).longValue()).isEqualTo(workOrderId);
        assertThat(submitBody.get("status")).isEqualTo("pending_acceptance");
        assertThat(submitBody.get("updated_at")).isEqualTo("2026-12-17T01:05:00Z");
        assertThat(map(submitBody.get("repair_cycle")).get("ended_at"))
                .isEqualTo("2026-12-17T01:05:00Z");

        Map<String, Object> orderAfterSubmit = jdbcTemplate.queryForMap(
                "select * from work_order where id = ?", workOrderId);
        assertThat(orderAfterSubmit.get("status")).isEqualTo("pending_acceptance");
        assertThat(timestamp(orderAfterSubmit.get("submit_acceptance_at"))).isEqualTo(T1);
        assertThat(timestamp(orderAfterSubmit.get("first_submitted_at"))).isEqualTo(T1);
        assertThat(orderAfterSubmit.get("accepted_acceptance_at")).isNull();
        assertThat(timestamp(orderAfterSubmit.get("start_repair_at"))).isEqualTo(T0);
        assertThat(timestamp(orderAfterSubmit.get("updated_at"))).isEqualTo(T1);
        Map<String, Object> cycleAfterSubmit = jdbcTemplate.queryForMap(
                "select * from repair_cycle where id = ?", cycleId);
        assertThat(timestamp(cycleAfterSubmit.get("ended_at"))).isEqualTo(T1);
        Map<String, Object> equipmentAfterSubmit = jdbcTemplate.queryForMap(
                "select status, updated_at from equipment where id = ?", equipmentId("CP-01-001"));
        assertThat(equipmentAfterSubmit.get("status")).isEqualTo("down");
        assertThat(timestamp(equipmentAfterSubmit.get("updated_at"))).isEqualTo(T1);
        assertThat(jdbcTemplate.queryForObject(
                "select status from downtime where equipment_id = ? and status = 'active'",
                String.class, equipmentId("CP-01-001"))).isEqualTo("active");
        List<Map<String, Object>> historyAfterSubmit = jdbcTemplate.queryForList(
                "select * from work_order_status_history where work_order_id = ? order by id asc",
                workOrderId);
        assertThat(historyAfterSubmit).hasSize(5);
        assertThat(historyAfterSubmit.stream().map(row -> row.get("to_status")).toList())
                .containsExactly("pending_dispatch", "assigned", "accepted", "in_progress",
                        "pending_acceptance");
        assertThat(timestamp(historyAfterSubmit.get(3).get("left_at"))).isEqualTo(T1);
        Map<String, Object> submitHistory = historyAfterSubmit.get(4);
        assertThat(submitHistory.get("from_status")).isEqualTo("in_progress");
        assertThat(((Number) submitHistory.get("operator_id")).longValue()).isEqualTo(technicianId);
        assertThat(timestamp(submitHistory.get("entered_at"))).isEqualTo(T1);
        assertThat(submitHistory.get("left_at")).isNull();

        Map<String, Object> submitAudit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'work_order.submitted_for_acceptance' "
                        + "and object_id = ?", workOrderId);
        assertThat(((Number) submitAudit.get("actor_id")).longValue()).isEqualTo(technicianId);
        assertThat(submitAudit.get("actor_role")).isEqualTo("technician");
        assertThat(submitAudit.get("object_type")).isEqualTo("work_order");
        assertThat(submitAudit.get("trace_id")).isEqualTo("trace-mysql-submit-0001");
        assertThat(timestamp(submitAudit.get("created_at"))).isEqualTo(T1);
        assertThat(parseJson(submitAudit.get("before")))
                .containsExactlyInAnyOrderEntriesOf(Map.of("status", "in_progress"));
        Map<String, Object> submitAfter = parseJson(submitAudit.get("after"));
        assertThat(submitAfter.keySet()).containsExactlyInAnyOrder(
                "status", "repair_cycle_id", "submit_acceptance_at", "first_submitted_at");
        assertThat(submitAfter.get("status")).isEqualTo("pending_acceptance");
        assertThat(((Number) submitAfter.get("repair_cycle_id")).longValue()).isEqualTo(cycleId);
        assertThat(submitAfter.get("submit_acceptance_at")).isEqualTo("2026-12-17T01:05:00Z");
        assertThat(submitAfter.get("first_submitted_at")).isEqualTo("2026-12-17T01:05:00Z");

        Map<String, Object> submitIdempotency = jdbcTemplate.queryForMap(
                "select * from idempotency_record where actor_id = ? "
                        + "and endpoint = 'POST /api/work-orders/{id}/submit-acceptance' "
                        + "and idempotency_key = 'mysql-submit-0001'", technicianId);
        assertThat(submitIdempotency.get("state")).isEqualTo("completed");
        assertThat(submitIdempotency.get("request_hash")).isEqualTo(
                HashService.requestHash("POST", submitPath, null, null));
        assertThat(((Number) submitIdempotency.get("response_status")).intValue()).isEqualTo(200);
        HttpResponse<String> submitReplay = postJson(submitPath, null, technicianToken,
                "mysql-submit-0001", Map.of());
        assertThat(submitReplay.statusCode()).isEqualTo(200);
        assertThat(submitReplay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(submitReplay)).isEqualTo(submitBody);
        assertThat(countWhere("audit_log",
                "action = 'work_order.submitted_for_acceptance' and object_id = " + workOrderId))
                .isEqualTo(1);
        HttpResponse<String> secondSubmit = postJson(submitPath, null, technicianToken,
                "mysql-submit-0002", Map.of());
        assertThat(secondSubmit.statusCode()).isEqualTo(409);
        assertThat(json(secondSubmit).get("code")).isEqualTo("INVALID_TRANSITION");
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
        byte[] invalidUtf8Comment = jsonWithInvalidUtf8Byte(
                "{\"result\":\"passed\",\"comment\":\"验收", "\"}");
        HttpResponse<String> acceptInvalidUtf8 = postBytes(acceptancePath, invalidUtf8Comment,
                operatorToken, "mysql-accept-utf8", Map.of());
        assertThat(acceptInvalidUtf8.statusCode()).isEqualTo(400);
        assertThat(json(acceptInvalidUtf8).get("code")).isEqualTo("VALIDATION_ERROR");
        HttpResponse<String> acceptAttachment = postJson(acceptancePath,
                "{\"result\":\"passed\",\"comment\":\"验收通过\",\"attachments\":[\"a.jpg\"]}",
                operatorToken, "mysql-accept-attach", Map.of());
        assertThat(acceptAttachment.statusCode()).isEqualTo(400);
        assertThat(json(acceptAttachment).get("code")).isEqualTo("VALIDATION_ERROR");
        HttpResponse<String> acceptMissingReason = postJson(acceptancePath,
                "{\"result\":\"rejected\",\"comment\":\"不通过\"}", operatorToken,
                "mysql-accept-noreason", Map.of());
        assertThat(acceptMissingReason.statusCode()).isEqualTo(400);
        assertThat(json(acceptMissingReason).get("code")).isEqualTo("VALIDATION_ERROR");
        assertThat(countWhere("acceptance_record", "work_order_id = " + workOrderId)).isZero();
        assertThat(countWhere("idempotency_record",
                "idempotency_key in ('mysql-accept-utf8', 'mysql-accept-attach', "
                        + "'mysql-accept-noreason')")).isZero();

        // Data scope: foreign-workshop operator gets 404; same-workshop operator gets 409
        // (pending_dispatch) only after the scope check.
        long workshop2OrderId = createManualOrder(supervisorToken, "CP-02-001", "overheat", "二车间", false);
        HttpResponse<String> foreignOperator = postJson(
                "/api/work-orders/" + workshop2OrderId + "/acceptance", acceptBody, operatorToken,
                "mysql-scope-0001", Map.of());
        assertThat(foreignOperator.statusCode()).isEqualTo(404);
        assertThat(json(foreignOperator).get("code")).isEqualTo("NOT_FOUND");
        HttpResponse<String> workshopOperator = postJson(
                "/api/work-orders/" + workshop2OrderId + "/acceptance", acceptBody, operator2Token,
                "mysql-scope-0002", Map.of());
        assertThat(workshopOperator.statusCode()).isEqualTo(409);
        assertThat(json(workshopOperator).get("code")).isEqualTo("INVALID_TRANSITION");
        assertThat(countWhere("acceptance_record", "work_order_id = " + workshop2OrderId)).isZero();

        clock.setInstant(T2);
        HttpResponse<String> accepted = postJson(acceptancePath, acceptBody, operatorToken,
                "mysql-pass-0001", Map.of("X-Trace-Id", "trace-mysql-pass-0001"));
        assertThat(accepted.statusCode()).isEqualTo(200);
        assertThat(accepted.headers().firstValue("Idempotent-Replay")).isEmpty();
        OpenApiSchemaValidator.validate("WorkOrderActionResult", accepted.body());
        Map<String, Object> acceptResponseBody = json(accepted);
        assertThat(acceptResponseBody.keySet()).containsExactlyInAnyOrder(
                "work_order_id", "order_no", "status", "updated_at", "acceptance_record_id");
        assertThat(acceptResponseBody.get("status")).isEqualTo("pending_close");
        assertThat(acceptResponseBody.get("updated_at")).isEqualTo("2026-12-17T01:10:00Z");
        long acceptanceRecordId =
                ((Number) acceptResponseBody.get("acceptance_record_id")).longValue();

        Map<String, Object> acceptanceRow = jdbcTemplate.queryForMap(
                "select * from acceptance_record where id = ?", acceptanceRecordId);
        assertThat(((Number) acceptanceRow.get("work_order_id")).longValue()).isEqualTo(workOrderId);
        assertThat(((Number) acceptanceRow.get("repair_cycle_id")).longValue()).isEqualTo(cycleId);
        assertThat(acceptanceRow.get("result")).isEqualTo("passed");
        assertThat(acceptanceRow.get("comment")).isEqualTo("验收通过");
        assertThat(acceptanceRow.get("rework_reason")).isNull();
        assertThat(((Number) acceptanceRow.get("accepted_by")).longValue()).isEqualTo(operatorId);
        assertThat(timestamp(acceptanceRow.get("accepted_at"))).isEqualTo(T2);
        assertThat(timestamp(acceptanceRow.get("created_at"))).isEqualTo(T2);

        Map<String, Object> orderAfterPass = jdbcTemplate.queryForMap(
                "select * from work_order where id = ?", workOrderId);
        assertThat(orderAfterPass.get("status")).isEqualTo("pending_close");
        assertThat(orderAfterPass.get("active_dedup_key")).isNull();
        assertThat(timestamp(orderAfterPass.get("accepted_acceptance_at"))).isEqualTo(T2);
        assertThat(timestamp(orderAfterPass.get("submit_acceptance_at"))).isEqualTo(T1);
        assertThat(timestamp(orderAfterPass.get("first_submitted_at"))).isEqualTo(T1);
        Map<String, Object> downtimeRow = jdbcTemplate.queryForMap(
                "select * from downtime where equipment_id = ? order by id desc limit 1",
                equipmentId("CP-01-001"));
        assertThat(downtimeRow.get("status")).isEqualTo("ended");
        assertThat(timestamp(downtimeRow.get("ended_at"))).isEqualTo(T2);
        Map<String, Object> equipmentAfterPass = jdbcTemplate.queryForMap(
                "select status, updated_at from equipment where id = ?", equipmentId("CP-01-001"));
        assertThat(equipmentAfterPass.get("status")).isEqualTo("running");
        assertThat(timestamp(equipmentAfterPass.get("updated_at"))).isEqualTo(T2);
        List<Map<String, Object>> historyAfterPass = jdbcTemplate.queryForList(
                "select * from work_order_status_history where work_order_id = ? order by id asc",
                workOrderId);
        assertThat(historyAfterPass).hasSize(6);
        assertThat(timestamp(historyAfterPass.get(4).get("left_at"))).isEqualTo(T2);
        Map<String, Object> passHistory = historyAfterPass.get(5);
        assertThat(passHistory.get("from_status")).isEqualTo("pending_acceptance");
        assertThat(passHistory.get("to_status")).isEqualTo("pending_close");
        assertThat(((Number) passHistory.get("operator_id")).longValue()).isEqualTo(operatorId);
        assertThat(timestamp(passHistory.get("entered_at"))).isEqualTo(T2);
        assertThat(passHistory.get("left_at")).isNull();

        Map<String, Object> passAudit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'work_order.acceptance_passed' "
                        + "and object_id = ?", workOrderId);
        assertThat(((Number) passAudit.get("actor_id")).longValue()).isEqualTo(operatorId);
        assertThat(passAudit.get("actor_role")).isEqualTo("operator");
        assertThat(passAudit.get("object_type")).isEqualTo("work_order");
        assertThat(passAudit.get("trace_id")).isEqualTo("trace-mysql-pass-0001");
        assertThat(timestamp(passAudit.get("created_at"))).isEqualTo(T2);
        assertThat(parseJson(passAudit.get("before")))
                .containsExactlyInAnyOrderEntriesOf(Map.of("status", "pending_acceptance"));
        Map<String, Object> passAfter = parseJson(passAudit.get("after"));
        assertThat(passAfter.keySet()).containsExactlyInAnyOrder(
                "status", "acceptance_record_id", "result", "comment",
                "accepted_acceptance_at", "downtime_ended", "equipment_status");
        assertThat(passAfter.get("status")).isEqualTo("pending_close");
        assertThat(((Number) passAfter.get("acceptance_record_id")).longValue())
                .isEqualTo(acceptanceRecordId);
        assertThat(passAfter.get("result")).isEqualTo("passed");
        assertThat(passAfter.get("comment")).isEqualTo("验收通过");
        assertThat(passAfter.get("accepted_acceptance_at")).isEqualTo("2026-12-17T01:10:00Z");
        assertThat(passAfter.get("downtime_ended")).isEqualTo(true);
        assertThat(passAfter.get("equipment_status")).isEqualTo("running");

        Map<String, Object> passIdempotency = jdbcTemplate.queryForMap(
                "select * from idempotency_record where actor_id = ? "
                        + "and endpoint = 'POST /api/work-orders/{id}/acceptance' "
                        + "and idempotency_key = 'mysql-pass-0001'", operatorId);
        assertThat(passIdempotency.get("state")).isEqualTo("completed");
        assertThat(passIdempotency.get("request_hash")).isEqualTo(
                HashService.requestHash("POST", acceptancePath, null, acceptBody));
        assertThat(((Number) passIdempotency.get("response_status")).intValue()).isEqualTo(200);
        HttpResponse<String> passReplay = postJson(acceptancePath,
                "{\"comment\":\"验收通过\",\"result\":\"passed\"}", operatorToken,
                "mysql-pass-0001", Map.of());
        assertThat(passReplay.statusCode()).isEqualTo(200);
        assertThat(passReplay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(passReplay)).isEqualTo(acceptResponseBody);
        assertThat(countWhere("acceptance_record", "work_order_id = " + workOrderId)).isEqualTo(1);
        assertThat(countWhere("audit_log",
                "action = 'work_order.acceptance_passed' and object_id = " + workOrderId)).isEqualTo(1);
        HttpResponse<String> passTypeError = postJson(acceptancePath,
                "{\"result\":\"passed\",\"comment\":3.0}", operatorToken, "mysql-pass-0001", Map.of());
        assertThat(passTypeError.statusCode()).isEqualTo(400);
        assertThat(json(passTypeError).get("code")).isEqualTo("VALIDATION_ERROR");
        assertThat(countWhere("acceptance_record", "work_order_id = " + workOrderId)).isEqualTo(1);
        assertThat(countWhere("audit_log",
                "action = 'work_order.acceptance_passed' and object_id = " + workOrderId)).isEqualTo(1);
        HttpResponse<String> passConflict = postJson(acceptancePath,
                acceptanceBody("passed", "不同意见", null), operatorToken, "mysql-pass-0001", Map.of());
        assertThat(passConflict.statusCode()).isEqualTo(409);
        assertThat(json(passConflict).get("code")).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");

        long newSameFaultOrderId = createManualOrder(operatorToken, "CP-01-001", "overheat",
                "同故障新报修", false);
        assertThat(newSameFaultOrderId).isNotEqualTo(workOrderId);

        clock.setInstant(T3);
        String closePath = "/api/work-orders/" + workOrderId + "/close";
        assertThat(postJson(closePath, null, supervisorToken, null, Map.of()).statusCode())
                .isEqualTo(400);
        for (String forbiddenToken : List.of(operatorToken, technicianToken, storekeeperToken)) {
            HttpResponse<String> forbidden = postJson(closePath, null, forbiddenToken,
                    "mysql-close-forbid", Map.of());
            assertThat(forbidden.statusCode()).isEqualTo(403);
        }
        HttpResponse<String> closed = postJson(closePath, null, supervisorToken,
                "mysql-close-0001", Map.of("X-Trace-Id", "trace-mysql-close-0001"));
        assertThat(closed.statusCode()).isEqualTo(200);
        assertThat(closed.headers().firstValue("Idempotent-Replay")).isEmpty();
        OpenApiSchemaValidator.validate("WorkOrderActionResult", closed.body());
        Map<String, Object> closedBody = json(closed);
        assertThat(closedBody.keySet()).containsExactlyInAnyOrder(
                "work_order_id", "order_no", "status", "updated_at", "closed_at", "closed_by");
        assertThat(closedBody.get("status")).isEqualTo("completed");
        assertThat(closedBody.get("updated_at")).isEqualTo("2026-12-17T01:15:00Z");
        assertThat(closedBody.get("closed_at")).isEqualTo("2026-12-17T01:15:00Z");
        assertThat(((Number) closedBody.get("closed_by")).longValue()).isEqualTo(supervisorId);
        Map<String, Object> completedRow = jdbcTemplate.queryForMap(
                "select * from work_order where id = ?", workOrderId);
        assertThat(completedRow.get("status")).isEqualTo("completed");
        assertThat(timestamp(completedRow.get("closed_at"))).isEqualTo(T3);
        assertThat(((Number) completedRow.get("closed_by")).longValue()).isEqualTo(supervisorId);
        assertThat(timestamp(completedRow.get("updated_at"))).isEqualTo(T3);
        List<Map<String, Object>> historyAfterClose = jdbcTemplate.queryForList(
                "select * from work_order_status_history where work_order_id = ? order by id asc",
                workOrderId);
        assertThat(historyAfterClose).hasSize(7);
        assertThat(timestamp(historyAfterClose.get(5).get("left_at"))).isEqualTo(T3);
        assertThat(historyAfterClose.get(6).get("from_status")).isEqualTo("pending_close");
        assertThat(historyAfterClose.get(6).get("to_status")).isEqualTo("completed");
        assertThat(((Number) historyAfterClose.get(6).get("operator_id")).longValue())
                .isEqualTo(supervisorId);
        assertThat(timestamp(historyAfterClose.get(6).get("entered_at"))).isEqualTo(T3);
        Map<String, Object> closeAudit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'work_order.closed' and object_id = ?",
                workOrderId);
        assertThat(((Number) closeAudit.get("actor_id")).longValue()).isEqualTo(supervisorId);
        assertThat(closeAudit.get("actor_role")).isEqualTo("supervisor");
        assertThat(closeAudit.get("trace_id")).isEqualTo("trace-mysql-close-0001");
        assertThat(timestamp(closeAudit.get("created_at"))).isEqualTo(T3);
        assertThat(parseJson(closeAudit.get("before")))
                .containsExactlyInAnyOrderEntriesOf(Map.of("status", "pending_close"));
        Map<String, Object> closeAfter = parseJson(closeAudit.get("after"));
        assertThat(closeAfter.keySet()).containsExactlyInAnyOrder(
                "status", "closed_at", "closed_by");
        assertThat(closeAfter.get("status")).isEqualTo("completed");
        assertThat(closeAfter.get("closed_at")).isEqualTo("2026-12-17T01:15:00Z");
        assertThat(((Number) closeAfter.get("closed_by")).longValue()).isEqualTo(supervisorId);
        Map<String, Object> closeIdempotency = jdbcTemplate.queryForMap(
                "select * from idempotency_record where actor_id = ? "
                        + "and endpoint = 'POST /api/work-orders/{id}/close' "
                        + "and idempotency_key = 'mysql-close-0001'", supervisorId);
        assertThat(closeIdempotency.get("state")).isEqualTo("completed");
        assertThat(closeIdempotency.get("request_hash")).isEqualTo(
                HashService.requestHash("POST", closePath, null, null));
        assertThat(((Number) closeIdempotency.get("response_status")).intValue()).isEqualTo(200);
        HttpResponse<String> closeReplay = postJson(closePath, null, supervisorToken,
                "mysql-close-0001", Map.of());
        assertThat(closeReplay.statusCode()).isEqualTo(200);
        assertThat(closeReplay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(closeReplay)).isEqualTo(closedBody);
        HttpResponse<String> secondClose = postJson(closePath, null, supervisorToken,
                "mysql-close-0002", Map.of());
        assertThat(secondClose.statusCode()).isEqualTo(409);
        assertThat(json(secondClose).get("code")).isEqualTo("INVALID_TRANSITION");
        Map<String, Object> closeRejected = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'work_order.transition_rejected' "
                        + "and object_id = ? order by id desc limit 1", workOrderId);
        assertThat(parseJson(closeRejected.get("after")))
                .containsEntry("attempted_action", "close")
                .containsEntry("expected_from", "pending_close");

        Map<String, Object> reservationRow = jdbcTemplate.queryForMap(
                "select * from spare_part_reservation where id = ?", reservationId);
        assertThat(reservationRow.get("status")).isEqualTo("issued");
        assertThat((BigDecimal) reservationRow.get("issued_quantity")).isEqualByComparingTo("1.00");
        assertThat((BigDecimal) reservationRow.get("released_quantity")).isEqualByComparingTo("0.00");
        assertThat((BigDecimal) reservationRow.get("returned_quantity")).isEqualByComparingTo("0.00");
        Map<String, Object> partRow = jdbcTemplate.queryForMap(
                "select * from spare_part where id = ?", partId);
        assertThat((BigDecimal) partRow.get("on_hand_quantity")).isEqualByComparingTo("2.00");
        assertThat((BigDecimal) partRow.get("reserved_quantity")).isEqualByComparingTo("0.00");
        assertThat((BigDecimal) partRow.get("available_quantity")).isEqualByComparingTo("2.00");
        assertThat((BigDecimal) partRow.get("issued_quantity")).isEqualByComparingTo("1.00");
        assertThat((BigDecimal) partRow.get("returned_quantity")).isEqualByComparingTo("0.00");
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
        long firstAcceptanceRecordId = ((Number) rejectedBody.get("acceptance_record_id")).longValue();
        Map<String, Object> firstAcceptanceRow = jdbcTemplate.queryForMap(
                "select * from acceptance_record where id = ?", firstAcceptanceRecordId);
        assertThat(firstAcceptanceRow.get("result")).isEqualTo("rejected");
        assertThat(firstAcceptanceRow.get("comment")).isEqualTo("压力回升过快");
        assertThat(firstAcceptanceRow.get("rework_reason")).isEqualTo("返工排查密封");
        assertThat(((Number) firstAcceptanceRow.get("accepted_by")).longValue()).isEqualTo(operatorId);
        assertThat(timestamp(firstAcceptanceRow.get("accepted_at"))).isEqualTo(T2);

        Map<String, Object> returnedOrder = jdbcTemplate.queryForMap(
                "select * from work_order where id = ?", workOrderId);
        assertThat(returnedOrder.get("status")).isEqualTo("returned");
        assertThat(timestamp(returnedOrder.get("accepted_acceptance_at"))).isEqualTo(T2);
        assertThat(timestamp(returnedOrder.get("submit_acceptance_at"))).isEqualTo(T1);
        assertThat(timestamp(returnedOrder.get("first_submitted_at"))).isEqualTo(T1);
        assertThat(jdbcTemplate.queryForObject(
                "select status from equipment where id = ?", String.class, equipmentId("CP-01-001")))
                .isEqualTo("down");

        List<Map<String, Object>> permitRows = jdbcTemplate.queryForList(
                "select * from safety_permit where work_order_id = ? order by version asc", workOrderId);
        assertThat(permitRows).hasSize(3);
        Map<String, Object> resetPermit = permitRows.get(2);
        assertThat(resetPermit.get("version")).isEqualTo(3);
        assertThat(resetPermit.get("risk_level")).isEqualTo("full");
        assertThat(resetPermit.get("result")).isEqualTo("HOLD");
        assertThat(((Number) resetPermit.get("created_by")).longValue()).isEqualTo(operatorId);
        assertThat(timestamp(resetPermit.get("evaluated_at"))).isEqualTo(T2);
        List<Map<String, Object>> resetChecks = jdbcTemplate.queryForList(
                "select * from safety_permit_check where permit_id = ? order by id asc",
                ((Number) resetPermit.get("id")).longValue());
        assertThat(resetChecks).hasSize(7);
        assertThat(resetChecks.stream().map(row -> row.get("check_code")).toList())
                .containsExactlyInAnyOrderElementsOf(List.of(
                        "loto", "energy_isolation", "technician_qualified",
                        "work_instruction_approved", "key_equipment_permit",
                        "shutdown_window", "emergency_work_escalation"));
        for (Map<String, Object> check : resetChecks) {
            assertThat(check.get("status")).isEqualTo("pending");
            assertThat(check.get("evidence")).isNull();
            assertThat(check.get("submitted_by")).isNull();
            assertThat(check.get("submitted_at")).isNull();
            assertThat(check.get("reviewed_by")).isNull();
            assertThat(check.get("reviewed_at")).isNull();
            assertThat(check.get("review_comment")).isNull();
        }
        Map<String, Object> rejectAudit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'work_order.acceptance_rejected' "
                        + "and object_id = ?", workOrderId);
        assertThat(((Number) rejectAudit.get("actor_id")).longValue()).isEqualTo(operatorId);
        assertThat(rejectAudit.get("actor_role")).isEqualTo("operator");
        assertThat(rejectAudit.get("trace_id")).isEqualTo("trace-mysql-reject-0001");
        assertThat(timestamp(rejectAudit.get("created_at"))).isEqualTo(T2);
        assertThat(parseJson(rejectAudit.get("before")))
                .containsExactlyInAnyOrderEntriesOf(Map.of("status", "pending_acceptance"));
        Map<String, Object> rejectAfter = parseJson(rejectAudit.get("after"));
        assertThat(rejectAfter.keySet()).containsExactlyInAnyOrder(
                "status", "acceptance_record_id", "result", "comment", "rework_reason",
                "new_permit_version", "accepted_acceptance_at", "equipment_status");
        assertThat(rejectAfter.get("status")).isEqualTo("returned");
        assertThat(((Number) rejectAfter.get("acceptance_record_id")).longValue())
                .isEqualTo(firstAcceptanceRecordId);
        assertThat(rejectAfter.get("result")).isEqualTo("rejected");
        assertThat(rejectAfter.get("comment")).isEqualTo("压力回升过快");
        assertThat(rejectAfter.get("rework_reason")).isEqualTo("返工排查密封");
        assertThat(rejectAfter.get("new_permit_version")).isEqualTo(3);
        assertThat(rejectAfter.get("accepted_acceptance_at")).isEqualTo("2026-12-17T01:10:00Z");
        assertThat(rejectAfter.get("equipment_status")).isEqualTo("down");
        List<Map<String, Object>> historyAfterReject = jdbcTemplate.queryForList(
                "select * from work_order_status_history where work_order_id = ? order by id asc",
                workOrderId);
        assertThat(historyAfterReject).hasSize(6);
        assertThat(historyAfterReject.getLast().get("from_status")).isEqualTo("pending_acceptance");
        assertThat(historyAfterReject.getLast().get("to_status")).isEqualTo("returned");

        clock.setInstant(T3);
        assertThat(postJson("/api/work-orders/" + workOrderId + "/safety-confirmations",
                fullConfirmBody(3, fullSatisfiedChecks()), technicianToken,
                "mysql-r-confirm-0001", Map.of()).statusCode()).isEqualTo(200);
        assertThat(postJson("/api/work-orders/" + workOrderId + "/safety-permits/review",
                reviewBody(4, List.of(
                        decision("shutdown_window", "approve", null),
                        decision("emergency_work_escalation", "approve", null))),
                supervisorToken, "mysql-r-review-0001", Map.of()).statusCode()).isEqualTo(200);
        clock.setInstant(T4);
        HttpResponse<String> reworkStarted = postJson(
                "/api/work-orders/" + workOrderId + "/start", startBody(5), technicianToken,
                "mysql-r-start-0002", Map.of());
        assertThat(reworkStarted.statusCode()).isEqualTo(200);
        Map<String, Object> reworkCycleBody = map(json(reworkStarted).get("repair_cycle"));
        assertThat(((Number) reworkCycleBody.get("cycle_no")).intValue()).isEqualTo(2);
        assertThat(reworkCycleBody.get("is_rework")).isEqualTo(true);
        assertThat(reworkCycleBody.get("started_at")).isEqualTo("2026-12-17T01:18:00Z");
        long secondCycleId = ((Number) reworkCycleBody.get("id")).longValue();
        assertThat(jdbcTemplate.queryForObject(
                "select status from equipment where id = ?", String.class, equipmentId("CP-01-001")))
                .isEqualTo("maintenance");
        assertThat(putJson("/api/work-orders/" + workOrderId + "/repair-record",
                repairRecordBody("返工原因", "返工措施", "返工结果", "2.00"), technicianToken,
                "mysql-r-record2-0001", Map.of()).statusCode()).isEqualTo(200);

        clock.setInstant(T5);
        HttpResponse<String> secondSubmit = postJson(
                "/api/work-orders/" + workOrderId + "/submit-acceptance", null, technicianToken,
                "mysql-r-submit-0002", Map.of());
        assertThat(secondSubmit.statusCode()).isEqualTo(200);
        Map<String, Object> orderAfterSecondSubmit = jdbcTemplate.queryForMap(
                "select * from work_order where id = ?", workOrderId);
        assertThat(orderAfterSecondSubmit.get("status")).isEqualTo("pending_acceptance");
        assertThat(timestamp(orderAfterSecondSubmit.get("submit_acceptance_at"))).isEqualTo(T5);
        assertThat(timestamp(orderAfterSecondSubmit.get("first_submitted_at"))).isEqualTo(T1);
        assertThat(timestamp(orderAfterSecondSubmit.get("accepted_acceptance_at"))).isEqualTo(T2);
        List<Map<String, Object>> cycles = jdbcTemplate.queryForList(
                "select * from repair_cycle where work_order_id = ? order by cycle_no asc", workOrderId);
        assertThat(cycles).hasSize(2);
        assertThat(((Number) cycles.get(0).get("id")).longValue()).isEqualTo(firstCycleId);
        assertThat(timestamp(cycles.get(0).get("ended_at"))).isEqualTo(T1);
        assertThat(flag(cycles.get(0).get("is_rework"))).isFalse();
        assertThat(((Number) cycles.get(1).get("id")).longValue()).isEqualTo(secondCycleId);
        assertThat(cycles.get(1).get("cycle_no")).isEqualTo(2);
        assertThat(flag(cycles.get(1).get("is_rework"))).isTrue();
        assertThat(timestamp(cycles.get(1).get("started_at"))).isEqualTo(T4);
        assertThat(timestamp(cycles.get(1).get("ended_at"))).isEqualTo(T5);
        assertThat(countWhere("audit_log",
                "action = 'work_order.submitted_for_acceptance' and object_id = " + workOrderId))
                .isEqualTo(2);

        clock.setInstant(T6);
        HttpResponse<String> passed = postJson("/api/work-orders/" + workOrderId + "/acceptance",
                acceptanceBody("passed", "返工验收通过", null), operatorToken,
                "mysql-r-pass-0001", Map.of());
        assertThat(passed.statusCode()).isEqualTo(200);
        assertThat(json(passed).get("status")).isEqualTo("pending_close");
        long secondAcceptanceRecordId = ((Number) json(passed).get("acceptance_record_id")).longValue();
        assertThat(jdbcTemplate.queryForObject(
                "select repair_cycle_id from acceptance_record where id = ?",
                Long.class, secondAcceptanceRecordId)).isEqualTo(secondCycleId);
        Map<String, Object> downtimeRow = jdbcTemplate.queryForMap(
                "select * from downtime where equipment_id = ? order by id desc limit 1",
                equipmentId("CP-01-001"));
        assertThat(downtimeRow.get("status")).isEqualTo("ended");
        assertThat(timestamp(downtimeRow.get("ended_at"))).isEqualTo(T6);
        assertThat(jdbcTemplate.queryForObject(
                "select status from equipment where id = ?", String.class, equipmentId("CP-01-001")))
                .isEqualTo("running");

        clock.setInstant(T7);
        HttpResponse<String> closed = postJson("/api/work-orders/" + workOrderId + "/close", null,
                supervisorToken, "mysql-r-close-0001", Map.of());
        assertThat(closed.statusCode()).isEqualTo(200);
        Map<String, Object> completedRow = jdbcTemplate.queryForMap(
                "select * from work_order where id = ?", workOrderId);
        assertThat(completedRow.get("status")).isEqualTo("completed");
        assertThat(timestamp(completedRow.get("closed_at"))).isEqualTo(T7);
        assertThat(((Number) completedRow.get("closed_by")).longValue()).isEqualTo(supervisorId);
        List<Map<String, Object>> finalHistory = jdbcTemplate.queryForList(
                "select * from work_order_status_history where work_order_id = ? order by id asc",
                workOrderId);
        assertThat(finalHistory.stream().map(row -> row.get("to_status")).toList())
                .containsExactly("pending_dispatch", "assigned", "accepted", "in_progress",
                        "pending_acceptance", "returned", "in_progress", "pending_acceptance",
                        "pending_close", "completed");
        assertThat(countWhere("acceptance_record", "work_order_id = " + workOrderId)).isEqualTo(2);
        assertThat(countWhere("safety_permit", "work_order_id = " + workOrderId)).isEqualTo(5);
    }

    @Test
    void closeReservationRulesAndC12ConcurrencyInMysql() throws Exception {
        long partId = sparePartId("SP-OIL-001");

        // active reservation blocks close; releasing the remaining reservation unblocks it.
        long activeOrderId = startCInProgressOrder("noise");
        long activeReservationId = reserveOrder(activeOrderId, partId, "1.00");
        submitAndPassC(activeOrderId);
        String activeClosePath = "/api/work-orders/" + activeOrderId + "/close";
        HttpResponse<String> activeClose = postJson(activeClosePath, null, supervisorToken,
                "mysql-c-active-0001", Map.of());
        assertThat(activeClose.statusCode()).isEqualTo(409);
        assertThat(json(activeClose).get("code")).isEqualTo("ACTIVE_RESERVATION_ON_CLOSE");
        assertThat(jdbcTemplate.queryForObject(
                "select status from work_order where id = ?", String.class, activeOrderId))
                .isEqualTo("pending_close");
        assertThat(countWhere("audit_log",
                "action = 'work_order.closed' and object_id = " + activeOrderId)).isZero();
        assertThat(countWhere("idempotency_record",
                "idempotency_key = 'mysql-c-active-0001'")).isZero();
        HttpResponse<String> released = postJson(
                "/api/reservations/" + activeReservationId + "/release", null, supervisorToken,
                "mysql-c-release-0001", Map.of());
        assertThat(released.statusCode()).isEqualTo(200);
        HttpResponse<String> activeClosed = postJson(activeClosePath, null, supervisorToken,
                "mysql-c-active-0002", Map.of());
        assertThat(activeClosed.statusCode()).isEqualTo(200);
        Map<String, Object> activeReservationRow = jdbcTemplate.queryForMap(
                "select * from spare_part_reservation where id = ?", activeReservationId);
        assertThat(activeReservationRow.get("status")).isEqualTo("released");
        assertThat((BigDecimal) activeReservationRow.get("issued_quantity"))
                .isEqualByComparingTo("0.00");
        assertThat((BigDecimal) activeReservationRow.get("released_quantity"))
                .isEqualByComparingTo("1.00");
        assertThat((BigDecimal) activeReservationRow.get("returned_quantity"))
                .isEqualByComparingTo("0.00");

        // partially_issued blocks close; after releasing remaining, issued stock stays consumed.
        long partialOrderId = startCInProgressOrder("overheat");
        long partialReservationId = reserveOrder(partialOrderId, partId, "2.00");
        assertThat(postJson("/api/reservations/" + partialReservationId + "/issue",
                "{\"quantity\":\"1.00\"}", storekeeperToken, nextKey("mysql-c-partial-issue"), Map.of())
                .statusCode()).isEqualTo(200);
        submitAndPassC(partialOrderId);
        String partialClosePath = "/api/work-orders/" + partialOrderId + "/close";
        HttpResponse<String> partialClose = postJson(partialClosePath, null, supervisorToken,
                "mysql-c-partial-0001", Map.of());
        assertThat(partialClose.statusCode()).isEqualTo(409);
        assertThat(json(partialClose).get("code")).isEqualTo("ACTIVE_RESERVATION_ON_CLOSE");
        assertThat(postJson("/api/reservations/" + partialReservationId + "/release", null,
                supervisorToken, "mysql-c-partial-release", Map.of()).statusCode()).isEqualTo(200);
        assertThat(postJson(partialClosePath, null, supervisorToken,
                "mysql-c-partial-0002", Map.of()).statusCode()).isEqualTo(200);
        Map<String, Object> partialReservationRow = jdbcTemplate.queryForMap(
                "select * from spare_part_reservation where id = ?", partialReservationId);
        assertThat(partialReservationRow.get("status")).isEqualTo("released");
        assertThat((BigDecimal) partialReservationRow.get("issued_quantity"))
                .isEqualByComparingTo("1.00");
        assertThat((BigDecimal) partialReservationRow.get("released_quantity"))
                .isEqualByComparingTo("1.00");
        assertThat((BigDecimal) partialReservationRow.get("returned_quantity"))
                .isEqualByComparingTo("0.00");
        Map<String, Object> partAfterPartial = jdbcTemplate.queryForMap(
                "select * from spare_part where id = ?", partId);
        assertThat((BigDecimal) partAfterPartial.get("on_hand_quantity")).isEqualByComparingTo("2.00");
        assertThat((BigDecimal) partAfterPartial.get("reserved_quantity")).isEqualByComparingTo("0.00");
        assertThat((BigDecimal) partAfterPartial.get("issued_quantity")).isEqualByComparingTo("1.00");
        assertThat((BigDecimal) partAfterPartial.get("returned_quantity")).isEqualByComparingTo("0.00");

        // issued reservation does not block close and is not auto-returned.
        long issuedOrderId = startCInProgressOrder("vibration");
        long issuedReservationId = reserveOrder(issuedOrderId, partId, "1.00");
        assertThat(postJson("/api/reservations/" + issuedReservationId + "/issue",
                "{\"quantity\":\"1.00\"}", storekeeperToken, nextKey("mysql-c-issued-issue"), Map.of())
                .statusCode()).isEqualTo(200);
        submitAndPassC(issuedOrderId);
        HttpResponse<String> issuedClose = postJson(
                "/api/work-orders/" + issuedOrderId + "/close", null, supervisorToken,
                "mysql-c-issued-close", Map.of());
        assertThat(issuedClose.statusCode()).isEqualTo(200);
        Map<String, Object> issuedReservationRow = jdbcTemplate.queryForMap(
                "select * from spare_part_reservation where id = ?", issuedReservationId);
        assertThat(issuedReservationRow.get("status")).isEqualTo("issued");
        assertThat((BigDecimal) issuedReservationRow.get("issued_quantity"))
                .isEqualByComparingTo("1.00");
        assertThat((BigDecimal) issuedReservationRow.get("released_quantity"))
                .isEqualByComparingTo("0.00");
        assertThat((BigDecimal) issuedReservationRow.get("returned_quantity"))
                .isEqualByComparingTo("0.00");
        Map<String, Object> partAfterIssued = jdbcTemplate.queryForMap(
                "select * from spare_part where id = ?", partId);
        assertThat((BigDecimal) partAfterIssued.get("on_hand_quantity")).isEqualByComparingTo("1.00");
        assertThat((BigDecimal) partAfterIssued.get("reserved_quantity")).isEqualByComparingTo("0.00");
        assertThat((BigDecimal) partAfterIssued.get("issued_quantity")).isEqualByComparingTo("2.00");
        assertThat((BigDecimal) partAfterIssued.get("returned_quantity")).isEqualByComparingTo("0.00");
        assertThat(countWhere("stock_movement",
                "part_id = " + partId + " and `type` = 'issue'")).isEqualTo(2);
        assertThat(countWhere("stock_movement",
                "part_id = " + partId + " and `type` = 'return'")).isZero();

        // C-12: 10 concurrent closes with different keys -> exactly one success.
        long concurrentOrderId = startCInProgressOrder("noise");
        submitAndPassC(concurrentOrderId);
        String closePath = "/api/work-orders/" + concurrentOrderId + "/close";
        int concurrency = 10;
        ExecutorService pool = Executors.newFixedThreadPool(concurrency);
        CountDownLatch ready = new CountDownLatch(concurrency);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Callable<HttpResponse<String>>> tasks = new ArrayList<>();
            for (int i = 0; i < concurrency; i++) {
                String key = "mysql-c12-close-" + String.format("%04d", i);
                tasks.add(() -> {
                    ready.countDown();
                    start.await(5, TimeUnit.SECONDS);
                    return postJson(closePath, null, supervisorToken, key, Map.of());
                });
            }
            List<Future<HttpResponse<String>>> futures = new ArrayList<>();
            for (Callable<HttpResponse<String>> task : tasks) {
                futures.add(pool.submit(task));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<HttpResponse<String>> responses = new ArrayList<>();
            for (Future<HttpResponse<String>> future : futures) {
                responses.add(future.get(30, TimeUnit.SECONDS));
            }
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
            assertThat(jdbcTemplate.queryForObject(
                    "select count(*) from work_order_status_history where work_order_id = ? "
                            + "and to_status = 'completed'", Integer.class, concurrentOrderId))
                    .isEqualTo(1);
            assertThat(jdbcTemplate.queryForObject(
                    "select count(*) from idempotency_record where endpoint = "
                            + "'POST /api/work-orders/{id}/close' and idempotency_key like "
                            + "'mysql-c12-close-%' and state = 'completed'", Integer.class))
                    .isEqualTo(1);
            assertThat(countWhere("idempotency_record",
                    "endpoint = 'POST /api/work-orders/{id}/close' and idempotency_key like "
                            + "'mysql-c12-close-%'")).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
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
        return ((Number) json(reserved).get("id")).longValue();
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
                faultStore,
                new SpringIdempotencyTransactionRunner(transactionManager),
                jsonMapper,
                clock);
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

        Map<String, Object> orderAfter = jdbcTemplate.queryForMap(
                "select * from work_order where id = ?", workOrderId);
        assertThat(orderAfter.get("status")).isEqualTo("pending_acceptance");
        assertThat(orderAfter.get("accepted_acceptance_at")).isNull();
        assertThat(timestamp(orderAfter.get("updated_at"))).isEqualTo(T1);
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
        assertThat(idem.get("state")).isEqualTo("processing");
        assertThat(idem.get("owner_token")).isEqualTo("takeover-owner-token");
        assertThat(idem.get("response_status")).isNull();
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
        HttpResponse<String> confirm = postJson(
                "/api/work-orders/" + workOrderId + "/safety-confirmations",
                fullConfirmBody(0, fullSatisfiedChecks()), technicianToken,
                nextKey("mysql-confirm"), Map.of());
        assertThat(confirm.statusCode()).isEqualTo(200);
        HttpResponse<String> review = postJson(
                "/api/work-orders/" + workOrderId + "/safety-permits/review",
                reviewBody(1, List.of(
                        decision("shutdown_window", "approve", null),
                        decision("emergency_work_escalation", "approve", null))),
                supervisorToken, nextKey("mysql-review"), Map.of());
        assertThat(review.statusCode()).isEqualTo(200);
    }

    private void acceptOrder(String technicianToken, long workOrderId) throws Exception {
        HttpResponse<String> accept = postJson("/api/work-orders/" + workOrderId + "/accept",
                null, technicianToken, nextKey("mysql-accept"), Map.of());
        assertThat(accept.statusCode()).isEqualTo(200);
    }

    private void dispatchOrder(String supervisorToken, long workOrderId, long technicianId) throws Exception {
        HttpResponse<String> dispatch = postJson("/api/work-orders/" + workOrderId + "/dispatch",
                "{\"technician_id\":" + technicianId + "}", supervisorToken,
                nextKey("mysql-dispatch"), Map.of());
        assertThat(dispatch.statusCode()).isEqualTo(200);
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

    private void insertUser(String username, String displayName, String role, String workshop) {
        jdbcTemplate.update("insert into `user` "
                        + "(username, password_hash, display_name, role, workshop, enabled) "
                        + "select ?, password_hash, ?, ?, ?, 1 from `user` where username = 'technician1'",
                username, displayName, role, workshop);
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
        jdbcTemplate.update("delete from `user` where username in ('technician2', 'operator2', 'supervisor2')");
        jdbcTemplate.update("update equipment set status = 'running'");
    }

    private String nextKey(String prefix) {
        return prefix + "-" + String.format("%04d", keySequence.incrementAndGet());
    }

    private String token(long userId, String username, Role role, String workshop) {
        return jwtTokenService.issue(userId, username, role.code(), workshop).value();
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

    private static byte[] jsonWithInvalidUtf8Byte(String prefix, String suffix) {
        byte[] prefixBytes = prefix.getBytes(StandardCharsets.UTF_8);
        byte[] suffixBytes = suffix.getBytes(StandardCharsets.UTF_8);
        byte[] result = Arrays.copyOf(prefixBytes, prefixBytes.length + 1 + suffixBytes.length);
        result[prefixBytes.length] = (byte) 0xFF;
        System.arraycopy(suffixBytes, 0, result, prefixBytes.length + 1, suffixBytes.length);
        return result;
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

    private HttpResponse<String> putJson(String path, String body, String bearerToken,
                                         String idempotencyKey, Map<String, String> headers) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(
                URI.create("http://localhost:" + port + path));
        if (body == null) {
            builder.PUT(HttpRequest.BodyPublishers.noBody());
        } else {
            builder.header("Content-Type", "application/json")
                    .PUT(HttpRequest.BodyPublishers.ofString(body));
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

    @SuppressWarnings("unchecked")
    private Map<String, Object> json(HttpResponse<String> response) {
        return jsonMapper.readValue(response.body(), Map.class);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> map(Object value) {
        return (Map<String, Object>) value;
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

    private int countWhere(String table, String condition) {
        Integer value = jdbcTemplate.queryForObject(
                "select count(*) from " + table + " where " + condition, Integer.class);
        return value == null ? 0 : value;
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

    private static boolean flag(Object value) {
        if (value instanceof Boolean bool) {
            return bool;
        }
        if (value instanceof Number number) {
            return number.intValue() != 0;
        }
        return Boolean.parseBoolean(String.valueOf(value));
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
