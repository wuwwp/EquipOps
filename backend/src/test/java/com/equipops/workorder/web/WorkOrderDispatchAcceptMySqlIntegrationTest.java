package com.equipops.workorder.web;

import static org.assertj.core.api.Assertions.assertThat;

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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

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
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import com.equipops.bootstrap.DatabaseSeeder;
import com.equipops.shared.canonical.HashService;
import com.equipops.shared.security.JwtTokenService;
import com.equipops.shared.security.Role;
import com.equipops.testsupport.MutableClock;

import tools.jackson.databind.json.JsonMapper;

/**
 * Real MySQL 8.4 verification of dispatch and accept transitions: row locking,
 * conditional updates, status history, audit rows, idempotency, first-only
 * accepted_at and concurrent accept C-01/C-01b. Skipped when Docker is not
 * available.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "JWT_SECRET=mysql-dispatch-jwt-secret-at-least-32-bytes-long"
        })
@Import(WorkOrderDispatchAcceptMySqlIntegrationTest.TestClockConfig.class)
class WorkOrderDispatchAcceptMySqlIntegrationTest {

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

    @BeforeEach
    void resetDatabaseAndClock() throws Exception {
        clock.setInstant(T0);
        cleanupBusinessRows();
        DatabaseSeeder.seed(dataSource, PASSWORD);
        insertTechnician("technician2", "另一维修工", true);
        insertTechnician("technician3", "禁用维修工", false);
    }

    @Test
    void dispatchAndAcceptPersistMysqlRowsAuditHistoryAndIdempotency() throws Exception {
        long operatorId = userId("operator1");
        long technicianId = userId("technician1");
        long otherTechnicianId = userId("technician2");
        long supervisorId = userId("supervisor1");
        String operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        String technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        String supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        long workOrderId = createManualWorkOrder(operatorToken, "CP-01-001", "overheat", "设备高温");
        String dispatchPath = "/api/work-orders/" + workOrderId + "/dispatch";
        String dispatchBody = technicianBody(technicianId);

        HttpResponse<String> dispatched = postJson(dispatchPath, dispatchBody, supervisorToken,
                "mysql-dispatch-0001", Map.of("X-Trace-Id", "trace-mysql-dispatch-0001"));
        assertThat(dispatched.statusCode()).isEqualTo(200);
        assertThat(dispatched.headers().firstValue("Idempotent-Replay")).isEmpty();
        Map<String, Object> dispatchedBody = json(dispatched);
        assertThat(dispatchedBody.keySet()).containsExactlyInAnyOrder(
                "work_order_id", "order_no", "status", "assigned_to",
                "assigned_at", "accepted_at", "updated_at");
        assertThat(((Number) dispatchedBody.get("work_order_id")).longValue()).isEqualTo(workOrderId);
        assertThat(dispatchedBody.get("order_no")).isEqualTo("WO-20261217-0001");
        assertThat(dispatchedBody.get("status")).isEqualTo("assigned");
        assertThat(((Number) dispatchedBody.get("assigned_to")).longValue()).isEqualTo(technicianId);
        assertThat(dispatchedBody.get("assigned_at")).isEqualTo("2026-12-17T01:00:00Z");
        assertThat(dispatchedBody.get("accepted_at")).isNull();
        assertThat(dispatchedBody.get("updated_at")).isEqualTo("2026-12-17T01:00:00Z");

        Map<String, Object> workOrder = jdbcTemplate.queryForMap(
                "select * from work_order where id = ?", workOrderId);
        assertThat(workOrder.get("status")).isEqualTo("assigned");
        assertThat(((Number) workOrder.get("assigned_to")).longValue()).isEqualTo(technicianId);
        assertThat(((Number) workOrder.get("assigned_by")).longValue()).isEqualTo(supervisorId);
        assertThat(timestamp(workOrder.get("assigned_at"))).isEqualTo(T0);
        assertThat(workOrder.get("accepted_at")).isNull();
        assertThat(timestamp(workOrder.get("updated_at"))).isEqualTo(T0);
        assertThat(workOrder.get("due_response_at")).isNull();
        assertThat(workOrder.get("due_resolve_at")).isNull();
        assertThat(workOrder.get("response_sla_result")).isEqualTo("pending");
        assertThat(workOrder.get("resolve_sla_result")).isEqualTo("pending");

        List<Map<String, Object>> histories = historyRows(workOrderId);
        assertThat(histories).hasSize(2);
        Map<String, Object> firstHistory = histories.get(0);
        assertThat(firstHistory.get("from_status")).isNull();
        assertThat(firstHistory.get("to_status")).isEqualTo("pending_dispatch");
        assertThat(((Number) firstHistory.get("operator_id")).longValue()).isEqualTo(operatorId);
        assertThat(timestamp(firstHistory.get("entered_at"))).isEqualTo(T0);
        assertThat(timestamp(firstHistory.get("left_at"))).isEqualTo(T0);
        Map<String, Object> secondHistory = histories.get(1);
        assertThat(secondHistory.get("from_status")).isEqualTo("pending_dispatch");
        assertThat(secondHistory.get("to_status")).isEqualTo("assigned");
        assertThat(((Number) secondHistory.get("operator_id")).longValue()).isEqualTo(supervisorId);
        assertThat(secondHistory.get("reason")).isNull();
        assertThat(timestamp(secondHistory.get("entered_at"))).isEqualTo(T0);
        assertThat(secondHistory.get("left_at")).isNull();

        Map<String, Object> dispatchAudit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'work_order.dispatched' and object_id = ?", workOrderId);
        assertThat(((Number) dispatchAudit.get("actor_id")).longValue()).isEqualTo(supervisorId);
        assertThat(dispatchAudit.get("actor_role")).isEqualTo("supervisor");
        assertThat(dispatchAudit.get("object_type")).isEqualTo("work_order");
        assertThat(dispatchAudit.get("trace_id")).isEqualTo("trace-mysql-dispatch-0001");
        assertThat((String) dispatchAudit.get("ip")).isNotBlank();
        assertThat(timestamp(dispatchAudit.get("created_at"))).isEqualTo(T0);
        Map<String, Object> dispatchBefore = parseJson(dispatchAudit.get("before"));
        assertThat(dispatchBefore).containsEntry("status", "pending_dispatch");
        assertThat(dispatchBefore.get("assigned_to")).isNull();
        Map<String, Object> dispatchAfter = parseJson(dispatchAudit.get("after"));
        assertThat(dispatchAfter.keySet()).containsExactlyInAnyOrder(
                "status", "assigned_to", "assigned_by", "assigned_at");
        assertThat(dispatchAfter.get("status")).isEqualTo("assigned");
        assertThat(((Number) dispatchAfter.get("assigned_to")).longValue()).isEqualTo(technicianId);
        assertThat(((Number) dispatchAfter.get("assigned_by")).longValue()).isEqualTo(supervisorId);
        assertThat(dispatchAfter.get("assigned_at")).isEqualTo("2026-12-17T01:00:00Z");

        Map<String, Object> dispatchIdempotency = jdbcTemplate.queryForMap(
                "select * from idempotency_record where actor_id = ? "
                        + "and endpoint = 'POST /api/work-orders/{id}/dispatch' "
                        + "and idempotency_key = 'mysql-dispatch-0001'", supervisorId);
        assertThat(dispatchIdempotency.get("state")).isEqualTo("completed");
        assertThat(dispatchIdempotency.get("request_hash")).isEqualTo(
                HashService.requestHash("POST", dispatchPath, null, dispatchBody));
        assertThat(((Number) dispatchIdempotency.get("response_status")).intValue()).isEqualTo(200);
        assertThat(jsonText(dispatchIdempotency.get("response_body"))).contains("WO-20261217-0001");
        assertThat(timestamp(dispatchIdempotency.get("completed_at"))).isEqualTo(T0);
        assertThat(timestamp(dispatchIdempotency.get("expires_at"))).isEqualTo(T0.plusSeconds(86400));

        HttpResponse<String> dispatchReplay = postJson(dispatchPath,
                "{ \"technician_id\" : " + technicianId + " }", supervisorToken,
                "mysql-dispatch-0001", Map.of());
        assertThat(dispatchReplay.statusCode()).isEqualTo(200);
        assertThat(dispatchReplay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(dispatchReplay)).isEqualTo(dispatchedBody);
        assertThat(historyRows(workOrderId)).hasSize(2);
        assertThat(countWhere("audit_log", "action = 'work_order.dispatched'")).isEqualTo(1);

        HttpResponse<String> dispatchConflict = postJson(dispatchPath,
                technicianBody(otherTechnicianId), supervisorToken, "mysql-dispatch-0001", Map.of());
        assertThat(dispatchConflict.statusCode()).isEqualTo(409);
        assertThat(json(dispatchConflict).get("code")).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
        assertThat(jdbcTemplate.queryForObject(
                "select assigned_to from work_order where id = ?", Long.class, workOrderId))
                .isEqualTo(technicianId);

        HttpResponse<String> missingDispatchKey = postJson(dispatchPath, dispatchBody,
                supervisorToken, null, Map.of());
        assertThat(missingDispatchKey.statusCode()).isEqualTo(400);
        assertThat(json(missingDispatchKey).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");

        String acceptPath = "/api/work-orders/" + workOrderId + "/accept";
        HttpResponse<String> accepted = postJson(acceptPath, null, technicianToken,
                "mysql-accept-0001", Map.of("X-Trace-Id", "trace-mysql-accept-0001"));
        assertThat(accepted.statusCode()).isEqualTo(200);
        assertThat(accepted.headers().firstValue("Idempotent-Replay")).isEmpty();
        Map<String, Object> acceptedBody = json(accepted);
        assertThat(acceptedBody.keySet()).containsExactlyInAnyOrder(
                "work_order_id", "order_no", "status", "assigned_to",
                "assigned_at", "accepted_at", "updated_at");
        assertThat(acceptedBody.get("status")).isEqualTo("accepted");
        assertThat(((Number) acceptedBody.get("assigned_to")).longValue()).isEqualTo(technicianId);
        assertThat(acceptedBody.get("assigned_at")).isEqualTo("2026-12-17T01:00:00Z");
        assertThat(acceptedBody.get("accepted_at")).isEqualTo("2026-12-17T01:00:00Z");
        assertThat(acceptedBody.get("updated_at")).isEqualTo("2026-12-17T01:00:00Z");

        Map<String, Object> acceptedOrder = jdbcTemplate.queryForMap(
                "select * from work_order where id = ?", workOrderId);
        assertThat(acceptedOrder.get("status")).isEqualTo("accepted");
        assertThat(((Number) acceptedOrder.get("assigned_to")).longValue()).isEqualTo(technicianId);
        assertThat(timestamp(acceptedOrder.get("accepted_at"))).isEqualTo(T0);
        assertThat(timestamp(acceptedOrder.get("updated_at"))).isEqualTo(T0);
        assertThat(acceptedOrder.get("response_sla_result")).isEqualTo("pending");

        List<Map<String, Object>> historiesAfterAccept = historyRows(workOrderId);
        assertThat(historiesAfterAccept).hasSize(3);
        assertThat(timestamp(historiesAfterAccept.get(1).get("left_at"))).isEqualTo(T0);
        Map<String, Object> acceptedHistory = historiesAfterAccept.get(2);
        assertThat(acceptedHistory.get("from_status")).isEqualTo("assigned");
        assertThat(acceptedHistory.get("to_status")).isEqualTo("accepted");
        assertThat(((Number) acceptedHistory.get("operator_id")).longValue()).isEqualTo(technicianId);
        assertThat(timestamp(acceptedHistory.get("entered_at"))).isEqualTo(T0);
        assertThat(acceptedHistory.get("left_at")).isNull();

        Map<String, Object> acceptAudit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'work_order.accepted' and object_id = ?", workOrderId);
        assertThat(((Number) acceptAudit.get("actor_id")).longValue()).isEqualTo(technicianId);
        assertThat(acceptAudit.get("actor_role")).isEqualTo("technician");
        assertThat(acceptAudit.get("object_type")).isEqualTo("work_order");
        assertThat(acceptAudit.get("trace_id")).isEqualTo("trace-mysql-accept-0001");
        assertThat(timestamp(acceptAudit.get("created_at"))).isEqualTo(T0);
        Map<String, Object> acceptBefore = parseJson(acceptAudit.get("before"));
        assertThat(acceptBefore).containsEntry("status", "assigned");
        assertThat(acceptBefore.get("accepted_at")).isNull();
        Map<String, Object> acceptAfter = parseJson(acceptAudit.get("after"));
        assertThat(acceptAfter).containsEntry("status", "accepted");
        assertThat(acceptAfter.get("accepted_at")).isEqualTo("2026-12-17T01:00:00Z");

        Map<String, Object> acceptIdempotency = jdbcTemplate.queryForMap(
                "select * from idempotency_record where actor_id = ? "
                        + "and endpoint = 'POST /api/work-orders/{id}/accept' "
                        + "and idempotency_key = 'mysql-accept-0001'", technicianId);
        assertThat(acceptIdempotency.get("state")).isEqualTo("completed");
        assertThat(acceptIdempotency.get("request_hash")).isEqualTo(
                HashService.requestHash("POST", acceptPath, null, null));
        assertThat(((Number) acceptIdempotency.get("response_status")).intValue()).isEqualTo(200);
        assertThat(timestamp(acceptIdempotency.get("completed_at"))).isEqualTo(T0);

        HttpResponse<String> acceptReplay = postJson(acceptPath, null, technicianToken,
                "mysql-accept-0001", Map.of());
        assertThat(acceptReplay.statusCode()).isEqualTo(200);
        assertThat(acceptReplay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(acceptReplay)).isEqualTo(acceptedBody);
        assertThat(historyRows(workOrderId)).hasSize(3);
        assertThat(countWhere("audit_log", "action = 'work_order.accepted'")).isEqualTo(1);

        HttpResponse<String> missingAcceptKey = postJson(acceptPath, null, technicianToken, null, Map.of());
        assertThat(missingAcceptKey.statusCode()).isEqualTo(400);
        assertThat(json(missingAcceptKey).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        assertThat(jdbcTemplate.queryForObject(
                "select status from work_order where id = ?", String.class, workOrderId))
                .isEqualTo("accepted");
    }

    @Test
    void rolesValidationOwnershipAcceptedAtFirstWriteAndRejectedAuditInMysql() throws Exception {
        long operatorId = userId("operator1");
        long technicianId = userId("technician1");
        long otherTechnicianId = userId("technician2");
        long disabledTechnicianId = userId("technician3");
        long supervisorId = userId("supervisor1");
        long storekeeperId = userId("storekeeper1");
        String operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        String technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        String otherTechnicianToken = token(
                otherTechnicianId, "technician2", Role.TECHNICIAN, "workshop_1");
        String supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        String storekeeperToken = token(storekeeperId, "storekeeper1", Role.STOREKEEPER, null);
        long workOrderId = createManualWorkOrder(operatorToken, "CP-01-001", "overheat", "设备高温");
        String dispatchPath = "/api/work-orders/" + workOrderId + "/dispatch";

        for (String nonSupervisorToken : List.of(operatorToken, technicianToken, storekeeperToken)) {
            HttpResponse<String> forbidden = postJson(dispatchPath, technicianBody(technicianId),
                    nonSupervisorToken, "mysql-forbid-0001", Map.of());
            assertThat(forbidden.statusCode()).isEqualTo(403);
            assertThat(json(forbidden).get("code")).isEqualTo("FORBIDDEN");
        }
        List<String> invalidBodies = List.of(
                "{}",
                "{\"technician_id\":0}",
                "{\"technician_id\":-1}",
                "{\"technician_id\":\"abc\"}",
                "{\"technician_id\":" + technicianId + ",\"extra\":true}",
                "{");
        for (String invalidBody : invalidBodies) {
            HttpResponse<String> invalid = postJson(dispatchPath, invalidBody,
                    supervisorToken, "mysql-invalid-0001", Map.of());
            assertThat(invalid.statusCode()).as(invalidBody).isEqualTo(400);
            assertThat(json(invalid).get("code")).isEqualTo("VALIDATION_ERROR");
        }
        for (long invalidTechnicianId : List.of(operatorId, supervisorId, disabledTechnicianId, 99999L)) {
            HttpResponse<String> invalidTechnician = postJson(dispatchPath,
                    technicianBody(invalidTechnicianId), supervisorToken, "mysql-invalid-0002", Map.of());
            assertThat(invalidTechnician.statusCode()).isEqualTo(400);
            assertThat(json(invalidTechnician).get("code")).isEqualTo("VALIDATION_ERROR");
        }
        HttpResponse<String> missingOrder = postJson("/api/work-orders/99999/dispatch",
                technicianBody(technicianId), supervisorToken, "mysql-missing-0001", Map.of());
        assertThat(missingOrder.statusCode()).isEqualTo(404);
        assertThat(json(missingOrder).get("code")).isEqualTo("NOT_FOUND");
        HttpResponse<String> zeroId = postJson("/api/work-orders/0/dispatch",
                technicianBody(technicianId), supervisorToken, "mysql-zero-0001", Map.of());
        assertThat(zeroId.statusCode()).isEqualTo(400);
        assertThat(json(zeroId).get("code")).isEqualTo("VALIDATION_ERROR");

        assertThat(jdbcTemplate.queryForObject(
                "select status from work_order where id = ?", String.class, workOrderId))
                .isEqualTo("pending_dispatch");
        assertThat(historyRows(workOrderId)).hasSize(1);
        assertThat(countWhere("audit_log", "action = 'work_order.dispatched'")).isZero();
        assertThat(countWhere("idempotency_record", "endpoint = 'POST /api/work-orders/{id}/dispatch'"))
                .isZero();

        HttpResponse<String> dispatched = postJson(dispatchPath, technicianBody(technicianId),
                supervisorToken, "mysql-dispatch-0002", Map.of());
        assertThat(dispatched.statusCode()).isEqualTo(200);
        String acceptPath = "/api/work-orders/" + workOrderId + "/accept";

        for (String nonTechnicianToken : List.of(operatorToken, supervisorToken, storekeeperToken)) {
            HttpResponse<String> forbidden = postJson(acceptPath, null, nonTechnicianToken,
                    "mysql-accept-forbid-0001", Map.of());
            assertThat(forbidden.statusCode()).isEqualTo(403);
            assertThat(json(forbidden).get("code")).isEqualTo("FORBIDDEN");
        }

        HttpResponse<String> otherTechnician = postJson(acceptPath, null, otherTechnicianToken,
                "mysql-accept-other-0001", Map.of());
        assertThat(otherTechnician.statusCode()).isEqualTo(404);
        assertThat(json(otherTechnician).get("code")).isEqualTo("NOT_FOUND");
        Map<String, Object> afterOtherTechnician = jdbcTemplate.queryForMap(
                "select status, assigned_to, accepted_at from work_order where id = ?", workOrderId);
        assertThat(afterOtherTechnician.get("status")).isEqualTo("assigned");
        assertThat(((Number) afterOtherTechnician.get("assigned_to")).longValue()).isEqualTo(technicianId);
        assertThat(afterOtherTechnician.get("accepted_at")).isNull();
        assertThat(historyRows(workOrderId)).hasSize(2);
        assertThat(countWhere("audit_log", "action = 'work_order.accepted'")).isZero();
        assertThat(countWhere("audit_log", "action = 'work_order.transition_rejected'")).isZero();

        long pendingOrderId = createManualWorkOrder(operatorToken, "CP-01-002", "noise", "异响");
        HttpResponse<String> notOwn = postJson("/api/work-orders/" + pendingOrderId + "/accept",
                null, technicianToken, "mysql-accept-notown-0001", Map.of());
        assertThat(notOwn.statusCode()).isEqualTo(404);
        assertThat(json(notOwn).get("code")).isEqualTo("NOT_FOUND");
        assertThat(jdbcTemplate.queryForObject(
                "select status from work_order where id = ?", String.class, pendingOrderId))
                .isEqualTo("pending_dispatch");

        long reassignedOrderId = createManualWorkOrder(operatorToken, "CP-01-003", "vibration", "振动大");
        assertThat(postJson("/api/work-orders/" + reassignedOrderId + "/dispatch",
                technicianBody(technicianId), supervisorToken, "mysql-dispatch-0003", Map.of()).statusCode())
                .isEqualTo(200);
        jdbcTemplate.update("update work_order set accepted_at = ? where id = ?",
                LocalDateTime.of(2026, 12, 17, 0, 15, 0), reassignedOrderId);
        HttpResponse<String> reassignedAccept = postJson(
                "/api/work-orders/" + reassignedOrderId + "/accept",
                null, technicianToken, "mysql-accept-reassigned-0001", Map.of());
        assertThat(reassignedAccept.statusCode()).isEqualTo(200);
        Map<String, Object> reassignedBody = json(reassignedAccept);
        assertThat(reassignedBody.get("accepted_at")).isEqualTo("2026-12-17T00:15:00Z");
        assertThat(timestamp(jdbcTemplate.queryForObject(
                "select accepted_at from work_order where id = ?", LocalDateTime.class, reassignedOrderId)))
                .isEqualTo(Instant.parse("2026-12-17T00:15:00Z"));
        Map<String, Object> reassignedAuditBefore = parseJson(jdbcTemplate.queryForObject(
                "select `before` from audit_log where action = 'work_order.accepted' and object_id = ?",
                String.class, reassignedOrderId));
        Map<String, Object> reassignedAuditAfter = parseJson(jdbcTemplate.queryForObject(
                "select `after` from audit_log where action = 'work_order.accepted' and object_id = ?",
                String.class, reassignedOrderId));
        assertThat(reassignedAuditBefore.get("accepted_at")).isEqualTo("2026-12-17T00:15:00Z");
        assertThat(reassignedAuditAfter.get("accepted_at")).isEqualTo("2026-12-17T00:15:00Z");

        HttpResponse<String> accepted = postJson(acceptPath, null, technicianToken,
                "mysql-accept-0002", Map.of());
        assertThat(accepted.statusCode()).isEqualTo(200);
        HttpResponse<String> secondAccept = postJson(acceptPath, null, technicianToken,
                "mysql-accept-0003", Map.of());
        assertThat(secondAccept.statusCode()).isEqualTo(409);
        assertThat(json(secondAccept).get("code")).isEqualTo("INVALID_TRANSITION");
        assertThat(jdbcTemplate.queryForObject(
                "select status from work_order where id = ?", String.class, workOrderId))
                .isEqualTo("accepted");
        assertThat(historyRows(workOrderId)).hasSize(3);
        assertThat(countWhere("audit_log", "action = 'work_order.accepted' and object_id = " + workOrderId))
                .isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from idempotency_record where actor_id = ? "
                        + "and endpoint = 'POST /api/work-orders/{id}/accept' "
                        + "and idempotency_key = 'mysql-accept-0003'", Integer.class, technicianId))
                .isZero();

        Map<String, Object> rejectAcceptAudit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'work_order.transition_rejected' "
                        + "and object_id = ? order by id desc limit 1", workOrderId);
        assertThat(((Number) rejectAcceptAudit.get("actor_id")).longValue()).isEqualTo(technicianId);
        assertThat(rejectAcceptAudit.get("actor_role")).isEqualTo("technician");
        assertThat(rejectAcceptAudit.get("object_type")).isEqualTo("work_order");
        assertThat(parseJson(rejectAcceptAudit.get("before")).get("status")).isEqualTo("accepted");
        Map<String, Object> rejectAcceptAfter = parseJson(rejectAcceptAudit.get("after"));
        assertThat(rejectAcceptAfter.get("attempted_action")).isEqualTo("accept");
        assertThat(rejectAcceptAfter.get("expected_from")).isEqualTo("assigned");
        assertThat(rejectAcceptAfter.get("to_status")).isNull();
        assertThat(rejectAcceptAfter.get("error_code")).isEqualTo("INVALID_TRANSITION");

        HttpResponse<String> rejectedDispatch = postJson(dispatchPath, technicianBody(technicianId),
                supervisorToken, "mysql-dispatch-0004", Map.of());
        assertThat(rejectedDispatch.statusCode()).isEqualTo(409);
        assertThat(json(rejectedDispatch).get("code")).isEqualTo("INVALID_TRANSITION");
        assertThat(countWhere("audit_log", "action = 'work_order.transition_rejected' and object_id = "
                + workOrderId)).isEqualTo(2);
        assertThat(countWhere("audit_log", "action = 'work_order.dispatched' and object_id = " + workOrderId))
                .isEqualTo(1);
    }

    @Test
    void concurrentAcceptC01AndOtherTechnicianC01bInMysql() throws Exception {
        long operatorId = userId("operator1");
        long technicianId = userId("technician1");
        long otherTechnicianId = userId("technician2");
        long supervisorId = userId("supervisor1");
        String operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        String technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        String otherTechnicianToken = token(
                otherTechnicianId, "technician2", Role.TECHNICIAN, "workshop_1");
        String supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        long workOrderId = createManualWorkOrder(operatorToken, "CP-01-001", "overheat", "设备高温");
        assertThat(postJson("/api/work-orders/" + workOrderId + "/dispatch",
                technicianBody(technicianId), supervisorToken, "mysql-c01-dispatch-0001", Map.of()).statusCode())
                .isEqualTo(200);
        String acceptPath = "/api/work-orders/" + workOrderId + "/accept";

        HttpResponse<String> otherTechnician = postJson(acceptPath, null, otherTechnicianToken,
                "mysql-c01b-other-0001", Map.of());
        assertThat(otherTechnician.statusCode()).isEqualTo(404);
        assertThat(json(otherTechnician).get("code")).isEqualTo("NOT_FOUND");
        assertThat(jdbcTemplate.queryForObject(
                "select status from work_order where id = ?", String.class, workOrderId))
                .isEqualTo("assigned");
        assertThat(jdbcTemplate.queryForObject(
                "select assigned_to from work_order where id = ?", Long.class, workOrderId))
                .isEqualTo(technicianId);

        int concurrency = 10;
        ExecutorService pool = Executors.newFixedThreadPool(concurrency);
        CountDownLatch ready = new CountDownLatch(concurrency);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<HttpResponse<String>>> futures = new ArrayList<>();
            for (int i = 0; i < concurrency; i++) {
                String key = "mysql-c01-accept-" + String.format("%02d", i);
                Callable<HttpResponse<String>> task = () -> {
                    ready.countDown();
                    start.await(5, TimeUnit.SECONDS);
                    return postJson(acceptPath, null, technicianToken, key, Map.of());
                };
                futures.add(pool.submit(task));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<HttpResponse<String>> responses = new ArrayList<>();
            for (Future<HttpResponse<String>> future : futures) {
                responses.add(future.get(30, TimeUnit.SECONDS));
            }

            long successCount = responses.stream().filter(response -> response.statusCode() == 200).count();
            long invalidTransitionCount = responses.stream()
                    .filter(response -> response.statusCode() == 409
                            && "INVALID_TRANSITION".equals(json(response).get("code")))
                    .count();
            assertThat(successCount).isEqualTo(1);
            assertThat(invalidTransitionCount).isEqualTo(concurrency - 1);
            assertThat(responses).allSatisfy(response ->
                    assertThat(response.statusCode()).isIn(200, 409));

            Map<String, Object> order = jdbcTemplate.queryForMap(
                    "select status, assigned_to, accepted_at from work_order where id = ?", workOrderId);
            assertThat(order.get("status")).isEqualTo("accepted");
            assertThat(((Number) order.get("assigned_to")).longValue()).isEqualTo(technicianId);
            assertThat(timestamp(order.get("accepted_at"))).isEqualTo(T0);
            assertThat(historyRows(workOrderId)).hasSize(3);
            assertThat(countWhere("work_order_status_history",
                    "work_order_id = " + workOrderId + " and to_status = 'accepted'")).isEqualTo(1);
            assertThat(countWhere("work_order_status_history",
                    "work_order_id = " + workOrderId + " and to_status = 'accepted' and left_at is null"))
                    .isEqualTo(1);
            assertThat(countWhere("audit_log",
                    "action = 'work_order.accepted' and object_id = " + workOrderId)).isEqualTo(1);
            assertThat(countWhere("audit_log",
                    "action = 'work_order.dispatched' and object_id = " + workOrderId)).isEqualTo(1);
            assertThat(countWhere("audit_log",
                    "action = 'work_order.transition_rejected' and object_id = " + workOrderId))
                    .isEqualTo(concurrency - 1);
            assertThat(jdbcTemplate.queryForObject(
                    "select count(*) from idempotency_record where actor_id = ? "
                            + "and endpoint = 'POST /api/work-orders/{id}/accept' and state = 'completed'",
                    Integer.class, technicianId)).isEqualTo(1);
            assertThat(jdbcTemplate.queryForObject(
                    "select count(*) from idempotency_record where state = 'processing'", Integer.class))
                    .isZero();
        } finally {
            pool.shutdownNow();
        }
    }

    private long createManualWorkOrder(String operatorToken, String assetCode,
                                       String faultTypeCode, String description) throws Exception {
        long equipmentId = equipmentId(assetCode);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("equipment_id", equipmentId);
        body.put("fault_type_code", faultTypeCode);
        body.put("description", description);
        body.put("is_downtime", false);
        HttpResponse<String> response = postJson("/api/work-orders",
                jsonMapper.writeValueAsString(body), operatorToken,
                "mysql-create-" + faultTypeCode + "-" + equipmentId, Map.of());
        assertThat(response.statusCode()).isEqualTo(201);
        return ((Number) json(response).get("work_order_id")).longValue();
    }

    private void cleanupBusinessRows() {
        jdbcTemplate.update("delete from stock_movement");
        jdbcTemplate.update("delete from spare_part_reservation");
        jdbcTemplate.update("update spare_part set on_hand_quantity = 0, reserved_quantity = 0, "
                + "issued_quantity = 0, returned_quantity = 0");
        jdbcTemplate.update("delete from work_order_source_event");
        jdbcTemplate.update("delete from work_order_status_history");
        jdbcTemplate.update("delete from downtime_work_order");
        jdbcTemplate.update("delete from downtime");
        jdbcTemplate.update("delete from equipment_event");
        jdbcTemplate.update("delete from idempotency_record");
        jdbcTemplate.update("delete from audit_log");
        jdbcTemplate.update("delete from work_order");
        jdbcTemplate.update("delete from work_order_no_seq");
        jdbcTemplate.update("delete from `user` where username in ('technician2', 'technician3')");
        jdbcTemplate.update("update equipment set status = 'running'");
    }

    private void insertTechnician(String username, String displayName, boolean enabled) {
        jdbcTemplate.update("insert into `user` "
                        + "(username, password_hash, display_name, role, workshop, enabled) "
                        + "select ?, password_hash, ?, 'technician', 'workshop_1', ? "
                        + "from `user` where username = 'technician1'",
                username, displayName, enabled ? 1 : 0);
    }

    private List<Map<String, Object>> historyRows(long workOrderId) {
        return jdbcTemplate.queryForList(
                "select * from work_order_status_history where work_order_id = ? order by id",
                workOrderId);
    }

    private int countWhere(String table, String condition) {
        Integer value = jdbcTemplate.queryForObject(
                "select count(*) from " + table + " where " + condition, Integer.class);
        return value == null ? 0 : value;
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

    private String token(long userId, String username, Role role, String workshop) {
        return jwtTokenService.issue(userId, username, role.code(), workshop).value();
    }

    private String technicianBody(long technicianId) {
        return "{\"technician_id\":" + technicianId + "}";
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

    @TestConfiguration(proxyBeanMethods = false)
    static class TestClockConfig {

        @Bean
        @Primary
        MutableClock mutableClock() {
            return new MutableClock(T0, ZoneOffset.UTC);
        }
    }
}
