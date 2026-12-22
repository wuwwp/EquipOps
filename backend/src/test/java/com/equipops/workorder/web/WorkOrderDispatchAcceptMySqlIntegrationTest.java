package com.equipops.workorder.web;

import static com.equipops.testsupport.TestValues.*;
import static org.assertj.core.api.Assertions.assertThat;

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
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import com.equipops.shared.canonical.HashService;
import com.equipops.shared.security.Role;
import com.equipops.testsupport.MutableClock;
import com.equipops.testsupport.MySqlTestSupport;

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
class WorkOrderDispatchAcceptMySqlIntegrationTest extends MySqlTestSupport {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");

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

    @BeforeEach
    void resetDatabaseAndClock() throws Exception {
        clock.setInstant(T0);
        cleanupBusinessRows();
        seedDatabase();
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
        assertThat(dispatched.headers().firstValue("Idempotent-Replay")).isEmpty();
        Map<String, Object> dispatchedBody = assertJson(dispatched, 200);
        assertThat(dispatchedBody.keySet()).containsExactlyInAnyOrder(
                "work_order_id", "order_no", "status", "assigned_to",
                "assigned_at", "accepted_at", "updated_at");
        assertFields(dispatchedBody,
                "work_order_id", workOrderId, "order_no", "WO-20261217-0001",
                "status", "assigned", "assigned_to", technicianId,
                "assigned_at", "2026-12-17T01:00:00Z", "accepted_at", null,
                "updated_at", "2026-12-17T01:00:00Z");

        Map<String, Object> workOrder = jdbcTemplate.queryForMap(
                "select * from work_order where id = ?", workOrderId);
        assertFields(workOrder,
                "status", "assigned", "assigned_to", technicianId,
                "assigned_by", supervisorId, "assigned_at", T0,
                "accepted_at", null, "updated_at", T0,
                "due_response_at", null, "due_resolve_at", null,
                "response_sla_result", "pending", "resolve_sla_result", "pending");

        List<Map<String, Object>> histories = historyRows(workOrderId);
        assertThat(histories).hasSize(2);
        Map<String, Object> firstHistory = histories.get(0);
        assertFields(firstHistory,
                "from_status", null, "to_status", "pending_dispatch",
                "operator_id", operatorId, "entered_at", T0, "left_at", T0);
        Map<String, Object> secondHistory = histories.get(1);
        assertFields(secondHistory,
                "from_status", "pending_dispatch", "to_status", "assigned",
                "operator_id", supervisorId, "reason", null,
                "entered_at", T0, "left_at", null);

        Map<String, Object> dispatchAudit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'work_order.dispatched' and object_id = ?", workOrderId);
        assertFields(dispatchAudit,
                "actor_id", supervisorId, "actor_role", "supervisor",
                "object_type", "work_order", "trace_id", "trace-mysql-dispatch-0001",
                "created_at", T0);
        assertThat((String) dispatchAudit.get("ip")).isNotBlank();
        Map<String, Object> dispatchBefore = parseJson(dispatchAudit.get("before"));
        assertThat(dispatchBefore).containsEntry("status", "pending_dispatch");
        assertThat(dispatchBefore.get("assigned_to")).isNull();
        Map<String, Object> dispatchAfter = parseJson(dispatchAudit.get("after"));
        assertThat(dispatchAfter.keySet()).containsExactlyInAnyOrder(
                "status", "assigned_to", "assigned_by", "assigned_at");
        assertFields(dispatchAfter,
                "status", "assigned", "assigned_to", technicianId,
                "assigned_by", supervisorId, "assigned_at", "2026-12-17T01:00:00Z");

        Map<String, Object> dispatchIdempotency = jdbcTemplate.queryForMap(
                "select * from idempotency_record where actor_id = ? "
                        + "and endpoint = 'POST /api/work-orders/{id}/dispatch' "
                        + "and idempotency_key = 'mysql-dispatch-0001'", supervisorId);
        assertFields(dispatchIdempotency,
                "state", "completed", "response_status", 200,
                "completed_at", T0, "expires_at", T0.plusSeconds(86400));
        assertThat(dispatchIdempotency.get("request_hash")).isEqualTo(
                HashService.requestHash("POST", dispatchPath, null, dispatchBody));
        assertThat(jsonText(dispatchIdempotency.get("response_body"))).contains("WO-20261217-0001");

        HttpResponse<String> dispatchReplay = postJson(dispatchPath,
                "{ \"technician_id\" : " + technicianId + " }", supervisorToken,
                "mysql-dispatch-0001", Map.of());
        assertThat(dispatchReplay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(assertJson(dispatchReplay, 200)).isEqualTo(dispatchedBody);
        assertThat(historyRows(workOrderId)).hasSize(2);
        assertThat(countWhere("audit_log", "action = 'work_order.dispatched'")).isEqualTo(1);

        HttpResponse<String> dispatchConflict = postJson(dispatchPath,
                technicianBody(otherTechnicianId), supervisorToken, "mysql-dispatch-0001", Map.of());
        assertError(dispatchConflict, 409, "IDEMPOTENCY_KEY_CONFLICT");
        assertThat(jdbcTemplate.queryForObject(
                "select assigned_to from work_order where id = ?", Long.class, workOrderId))
                .isEqualTo(technicianId);

        HttpResponse<String> missingDispatchKey = postJson(dispatchPath, dispatchBody,
                supervisorToken, null, Map.of());
        assertError(missingDispatchKey, 400, "IDEMPOTENCY_KEY_REQUIRED");

        String acceptPath = "/api/work-orders/" + workOrderId + "/accept";
        HttpResponse<String> accepted = postJson(acceptPath, null, technicianToken,
                "mysql-accept-0001", Map.of("X-Trace-Id", "trace-mysql-accept-0001"));
        assertThat(accepted.headers().firstValue("Idempotent-Replay")).isEmpty();
        Map<String, Object> acceptedBody = assertJson(accepted, 200);
        assertThat(acceptedBody.keySet()).containsExactlyInAnyOrder(
                "work_order_id", "order_no", "status", "assigned_to",
                "assigned_at", "accepted_at", "updated_at");
        assertFields(acceptedBody,
                "status", "accepted", "assigned_to", technicianId,
                "assigned_at", "2026-12-17T01:00:00Z", "accepted_at", "2026-12-17T01:00:00Z",
                "updated_at", "2026-12-17T01:00:00Z");

        Map<String, Object> acceptedOrder = jdbcTemplate.queryForMap(
                "select * from work_order where id = ?", workOrderId);
        assertFields(acceptedOrder,
                "status", "accepted", "assigned_to", technicianId,
                "accepted_at", T0, "updated_at", T0,
                "response_sla_result", "pending");

        List<Map<String, Object>> historiesAfterAccept = historyRows(workOrderId);
        assertThat(historiesAfterAccept).hasSize(3);
        assertThat(timestamp(historiesAfterAccept.get(1).get("left_at"))).isEqualTo(T0);
        Map<String, Object> acceptedHistory = historiesAfterAccept.get(2);
        assertFields(acceptedHistory,
                "from_status", "assigned", "to_status", "accepted",
                "operator_id", technicianId, "entered_at", T0, "left_at", null);

        Map<String, Object> acceptAudit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'work_order.accepted' and object_id = ?", workOrderId);
        assertFields(acceptAudit,
                "actor_id", technicianId, "actor_role", "technician",
                "object_type", "work_order", "trace_id", "trace-mysql-accept-0001",
                "created_at", T0);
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
        assertFields(acceptIdempotency,
                "state", "completed", "response_status", 200, "completed_at", T0);
        assertThat(acceptIdempotency.get("request_hash")).isEqualTo(
                HashService.requestHash("POST", acceptPath, null, null));

        HttpResponse<String> acceptReplay = postJson(acceptPath, null, technicianToken,
                "mysql-accept-0001", Map.of());
        assertThat(acceptReplay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(assertJson(acceptReplay, 200)).isEqualTo(acceptedBody);
        assertThat(historyRows(workOrderId)).hasSize(3);
        assertThat(countWhere("audit_log", "action = 'work_order.accepted'")).isEqualTo(1);

        HttpResponse<String> missingAcceptKey = postJson(acceptPath, null, technicianToken, null, Map.of());
        assertError(missingAcceptKey, 400, "IDEMPOTENCY_KEY_REQUIRED");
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
            assertError(forbidden, 403, "FORBIDDEN");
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
            assertError(invalid, 400, "VALIDATION_ERROR", invalidBody);
        }
        for (long invalidTechnicianId : List.of(operatorId, supervisorId, disabledTechnicianId, 99999L)) {
            HttpResponse<String> invalidTechnician = postJson(dispatchPath,
                    technicianBody(invalidTechnicianId), supervisorToken, "mysql-invalid-0002", Map.of());
            assertError(invalidTechnician, 400, "VALIDATION_ERROR");
        }
        HttpResponse<String> missingOrder = postJson("/api/work-orders/99999/dispatch",
                technicianBody(technicianId), supervisorToken, "mysql-missing-0001", Map.of());
        assertError(missingOrder, 404, "NOT_FOUND");
        HttpResponse<String> zeroId = postJson("/api/work-orders/0/dispatch",
                technicianBody(technicianId), supervisorToken, "mysql-zero-0001", Map.of());
        assertError(zeroId, 400, "VALIDATION_ERROR");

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
            assertError(forbidden, 403, "FORBIDDEN");
        }

        HttpResponse<String> otherTechnician = postJson(acceptPath, null, otherTechnicianToken,
                "mysql-accept-other-0001", Map.of());
        assertError(otherTechnician, 404, "NOT_FOUND");
        Map<String, Object> afterOtherTechnician = jdbcTemplate.queryForMap(
                "select status, assigned_to, accepted_at from work_order where id = ?", workOrderId);
        assertFields(afterOtherTechnician,
                "status", "assigned",
                "assigned_to", technicianId,
                "accepted_at", null);
        assertThat(historyRows(workOrderId)).hasSize(2);
        assertThat(countWhere("audit_log", "action = 'work_order.accepted'")).isZero();
        assertThat(countWhere("audit_log", "action = 'work_order.transition_rejected'")).isZero();

        long pendingOrderId = createManualWorkOrder(operatorToken, "CP-01-002", "noise", "异响");
        HttpResponse<String> notOwn = postJson("/api/work-orders/" + pendingOrderId + "/accept",
                null, technicianToken, "mysql-accept-notown-0001", Map.of());
        assertError(notOwn, 404, "NOT_FOUND");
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
        Map<String, Object> reassignedBody = assertJson(reassignedAccept, 200);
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
        assertError(secondAccept, 409, "INVALID_TRANSITION");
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
        assertFields(rejectAcceptAudit,
                "actor_id", technicianId,
                "actor_role", "technician",
                "object_type", "work_order");
        assertThat(parseJson(rejectAcceptAudit.get("before")).get("status")).isEqualTo("accepted");
        assertFields(parseJson(rejectAcceptAudit.get("after")),
                "attempted_action", "accept",
                "expected_from", "assigned",
                "to_status", null,
                "error_code", "INVALID_TRANSITION");

        HttpResponse<String> rejectedDispatch = postJson(dispatchPath, technicianBody(technicianId),
                supervisorToken, "mysql-dispatch-0004", Map.of());
        assertError(rejectedDispatch, 409, "INVALID_TRANSITION");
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
        assertError(otherTechnician, 404, "NOT_FOUND");
        assertThat(jdbcTemplate.queryForObject(
                "select status from work_order where id = ?", String.class, workOrderId))
                .isEqualTo("assigned");
        assertThat(jdbcTemplate.queryForObject(
                "select assigned_to from work_order where id = ?", Long.class, workOrderId))
                .isEqualTo(technicianId);

        int concurrency = 10;
        List<HttpResponse<String>> responses = runConcurrently(concurrency, index -> {
            String key = "mysql-c01-accept-" + String.format("%02d", index);
            return () -> postJson(acceptPath, null, technicianToken, key, Map.of());
        });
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
        assertFields(order, "status", "accepted", "assigned_to", technicianId, "accepted_at", T0);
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

    private String technicianBody(long technicianId) {
        return "{\"technician_id\":" + technicianId + "}";
    }

    private Map<String, Object> assertJson(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).isEqualTo(status);
        return json(response);
    }

    private void assertError(HttpResponse<String> response, int status, String code, String label) {
        assertThat(response.statusCode()).as(label).isEqualTo(status);
        assertThat(json(response).get("code")).as(label).isEqualTo(code);
    }

    private void assertFields(Map<String, Object> actual, Object... keyValues) {
        for (int index = 0; index < keyValues.length; index += 2) {
            String key = (String) keyValues[index];
            Object expected = keyValues[index + 1];
            Object value = actual.get(key);
            if (expected == null) {
                assertThat(value).as(key).isNull();
            } else if (expected instanceof Boolean expectedFlag) {
                assertThat(flag(value)).as(key).isEqualTo(expectedFlag);
            } else if (expected instanceof Instant instant) {
                assertThat(timestamp(value)).as(key).isEqualTo(instant);
            } else if (expected instanceof Number expectedNumber && value instanceof Number valueNumber
                    && isIntegral(expectedNumber) && isIntegral(valueNumber)) {
                assertThat(valueNumber.longValue()).as(key).isEqualTo(expectedNumber.longValue());
            } else {
                assertThat(actual).containsEntry(key, expected);
            }
        }
    }

    private static boolean isIntegral(Number number) {
        return number instanceof Byte || number instanceof Short
                || number instanceof Integer || number instanceof Long;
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
