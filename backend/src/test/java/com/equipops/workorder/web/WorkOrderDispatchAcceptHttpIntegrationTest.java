package com.equipops.workorder.web;

import static com.equipops.testsupport.TestValues.*;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.equipops.shared.audit.AuditEntry;
import com.equipops.shared.canonical.HashService;
import com.equipops.shared.idempotency.IdempotencyRecord;
import com.equipops.shared.security.Role;
import com.equipops.testsupport.InMemoryHttpTestSupport;
import com.equipops.testsupport.InMemoryWorkOrderRepository.StatusHistoryEntry;
import com.equipops.testsupport.QueryIntegrationTestConfig;
import com.equipops.workorder.WorkOrderRepository.WorkOrderActionState;
import com.equipops.workorder.WorkOrderRepository.WorkOrderRecord;
import com.equipops.testsupport.JsonAssertions;
import com.equipops.testsupport.DomainAssertions;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                        + "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration,"
                        + "com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration",
                "JWT_SECRET=test-dispatch-jwt-secret-at-least-32-bytes-long"
        })
@Import(QueryIntegrationTestConfig.class)
class WorkOrderDispatchAcceptHttpIntegrationTest extends InMemoryHttpTestSupport {

    private static final long EQUIPMENT_CP01_001 = 100L;
    private static final long EQUIPMENT_CP01_002 = 200L;
    private static final long EQUIPMENT_CP01_003 = 300L;

    @MockitoBean
    private JdbcTemplate jdbcTemplate;

    private long operatorId;
    private long technicianId;
    private long otherTechnicianId;
    private long disabledTechnicianId;
    private long supervisorId;
    private long storekeeperId;
    private String operatorToken;
    private String technicianToken;
    private String otherTechnicianToken;
    private String supervisorToken;
    private String storekeeperToken;

    @BeforeEach
    void seedFixtures() {
        operatorId = addUser("operator1", "演示操作工", Role.OPERATOR, "workshop_1");
        technicianId = addUser("technician1", "演示维修工", Role.TECHNICIAN, "workshop_1");
        otherTechnicianId = addUser("technician2", "另一维修工", Role.TECHNICIAN, "workshop_1");
        disabledTechnicianId = userRepository.addUser(
                "technician3", "禁用维修工", "DemoPass123", Role.TECHNICIAN, "workshop_1", false);
        supervisorId = addUser("supervisor1", "演示维修主管", Role.SUPERVISOR, null);
        storekeeperId = addUser("storekeeper1", "演示备件员", Role.STOREKEEPER, null);
        operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        otherTechnicianToken = token(otherTechnicianId, "technician2", Role.TECHNICIAN, "workshop_1");
        supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        storekeeperToken = token(storekeeperId, "storekeeper1", Role.STOREKEEPER, null);

        catalogRepository.addEquipment(equipment(EQUIPMENT_CP01_001, "CP-01-001", "1号空压机", "A"));
        catalogRepository.addEquipment(equipment(EQUIPMENT_CP01_002, "CP-01-002", "2号空压机", "C"));
        catalogRepository.addEquipment(equipment(EQUIPMENT_CP01_003, "CP-01-003", "3号空压机", "B"));
        catalogRepository.addFaultType(faultType(
                "overheat", "排气温度高", "urgent", "E057", "高温", "排气温度高"), true);
        catalogRepository.addFaultType(faultType(
                "noise", "异常噪声", "medium", "E034", "异响", "噪声"), true);
    }

    @Test
    void dispatchTransitionsPendingToAssignedWithPermissionValidationHistoryAuditAndIdempotency()
            throws Exception {
        long workOrderId = createManualWorkOrder(EQUIPMENT_CP01_001, "overheat", "设备高温");
        String dispatchPath = "/api/work-orders/" + workOrderId + "/dispatch";

        HttpResponse<String> unauthorized = postJson(dispatchPath, technicianBody(technicianId),
                null, "dispatch-unauth-0001", Map.of());
        assertError(unauthorized, 401, "AUTH_INVALID_CREDENTIALS");

        for (String nonSupervisorToken : List.of(operatorToken, technicianToken, storekeeperToken)) {
            HttpResponse<String> forbidden = postJson(dispatchPath, technicianBody(technicianId),
                    nonSupervisorToken, "dispatch-forbid-0001");
            assertError(forbidden, 403, "FORBIDDEN");
        }

        List<String> invalidBodies = List.of(
                "{}",
                "{\"technician_id\":0}",
                "{\"technician_id\":-1}",
                "{\"technician_id\":\"abc\"}",
                "{\"technician_id\":" + technicianId + ",\"extra\":true}",
                "{\"technician_id\":" + technicianId + ",\"technician_id\":" + technicianId + "}",
                "{");
        for (String invalidBody : invalidBodies) {
            HttpResponse<String> invalid = postJson(dispatchPath, invalidBody,
                    supervisorToken, "dispatch-valid-0001");
            assertError(invalid, 400, "VALIDATION_ERROR", invalidBody);
        }
        HttpResponse<String> missingBody = postJson(dispatchPath, null,
                supervisorToken, "dispatch-valid-0002");
        assertError(missingBody, 400, "VALIDATION_ERROR");

        for (long invalidTechnicianId : List.of(operatorId, supervisorId, 99999L, disabledTechnicianId)) {
            HttpResponse<String> invalidTechnician = postJson(dispatchPath,
                    technicianBody(invalidTechnicianId), supervisorToken, "dispatch-tech-0001");
            assertError(invalidTechnician, 400, "VALIDATION_ERROR");
        }

        HttpResponse<String> missingKey = postJson(dispatchPath, technicianBody(technicianId),
                supervisorToken, null);
        assertError(missingKey, 400, "IDEMPOTENCY_KEY_REQUIRED");
        HttpResponse<String> shortKey = postJson(dispatchPath, technicianBody(technicianId),
                supervisorToken, "short");
        assertError(shortKey, 400, "IDEMPOTENCY_KEY_REQUIRED");

        HttpResponse<String> missingOrder = postJson("/api/work-orders/99999/dispatch",
                technicianBody(technicianId), supervisorToken, "dispatch-missing-0001");
        assertError(missingOrder, 404, "NOT_FOUND");
        HttpResponse<String> zeroId = postJson("/api/work-orders/0/dispatch",
                technicianBody(technicianId), supervisorToken, "dispatch-zero-0001");
        assertError(zeroId, 400, "VALIDATION_ERROR");
        HttpResponse<String> badPathId = postJson("/api/work-orders/abc/dispatch",
                technicianBody(technicianId), supervisorToken, "dispatch-abc-0001");
        assertError(badPathId, 400, "VALIDATION_ERROR");

        WorkOrderActionState unchanged = workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow();
        assertThat(unchanged.status()).isEqualTo("pending_dispatch");
        assertThat(unchanged.assignedTo()).isNull();
        assertThat(workOrderRepository.statusHistory()).containsExactly(
                new StatusHistoryEntry(workOrderId, null, "pending_dispatch", operatorId, T0, null));
        assertThat(auditRecorder.entries()).extracting(AuditEntry::action).containsExactly("work_order.created");
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> record.endpoint().equals("POST /api/work-orders/{id}/dispatch"));

        String dispatchBody = technicianBody(technicianId);
        HttpResponse<String> dispatched = postJson(dispatchPath, dispatchBody, supervisorToken,
                "dispatch-key-0001", Map.of("X-Trace-Id", "trace-dispatch-0001"));
        assertThat(dispatched.headers().firstValue("Idempotent-Replay")).isEmpty();
        Map<String, Object> dispatchedBody = assertJson(dispatched, 200);
        assertThat(dispatchedBody.keySet()).containsExactlyInAnyOrder(
                "work_order_id", "order_no", "status", "assigned_to",
                "assigned_at", "accepted_at", "updated_at");
        JsonAssertions.assertFields(dispatchedBody,
                "work_order_id", workOrderId, "order_no", "WO-20261217-0001",
                "status", "assigned", "assigned_to", technicianId,
                "assigned_at", "2026-12-17T01:00:00Z", "accepted_at", null,
                "updated_at", "2026-12-17T01:00:00Z");

        WorkOrderActionState assigned = workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow();
        assertThat(assigned.status()).isEqualTo("assigned");
        assertThat(assigned.assignedTo()).isEqualTo(technicianId);
        assertThat(assigned.assignedBy()).isEqualTo(supervisorId);
        assertThat(assigned.assignedAt()).isEqualTo(T0);
        assertThat(assigned.acceptedAt()).isNull();
        assertThat(assigned.updatedAt()).isEqualTo(T0);
        assertThat(workOrderRepository.statusHistory()).containsExactly(
                new StatusHistoryEntry(workOrderId, null, "pending_dispatch", operatorId, T0, T0),
                new StatusHistoryEntry(workOrderId, "pending_dispatch", "assigned", supervisorId, T0, null));

        List<AuditEntry> dispatchAudits = auditsWithAction("work_order.dispatched");
        assertThat(dispatchAudits).hasSize(1);
        AuditEntry dispatchAudit = dispatchAudits.getFirst();
        DomainAssertions.assertValues(dispatchAudit.actorId(), supervisorId,
                dispatchAudit.actorRole(), "supervisor",
                dispatchAudit.objectType(), "work_order",
                dispatchAudit.objectId(), workOrderId,
                dispatchAudit.traceId(), "trace-dispatch-0001",
                dispatchAudit.createdAt(), T0);
        assertThat(dispatchAudit.ip()).isNotBlank();
        assertThat(dispatchAudit.before())
                .containsEntry("status", "pending_dispatch")
                .containsEntry("assigned_to", null);
        assertThat(dispatchAudit.after().keySet()).containsExactlyInAnyOrder(
                "status", "assigned_to", "assigned_by", "assigned_at");
        assertThat(dispatchAudit.after())
                .containsEntry("status", "assigned")
                .containsEntry("assigned_to", technicianId)
                .containsEntry("assigned_by", supervisorId)
                .containsEntry("assigned_at", T0);

        IdempotencyRecord dispatchRecord = idempotencyStore.allRecords().stream()
                .filter(record -> record.endpoint().equals("POST /api/work-orders/{id}/dispatch"))
                .findFirst().orElseThrow();
        DomainAssertions.assertValues(dispatchRecord.endpoint(), "POST /api/work-orders/{id}/dispatch",
                dispatchRecord.idempotencyKey(), "dispatch-key-0001",
                dispatchRecord.responseStatus(), 200);
        assertThat(dispatchRecord.requestHash()).isEqualTo(HashService.requestHash(
                "POST", dispatchPath, null, dispatchBody));

        String reorderedBody = "{ \"technician_id\" : " + technicianId + " }";
        HttpResponse<String> replay = postJson(dispatchPath, reorderedBody, supervisorToken,
                "dispatch-key-0001");
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(assertJson(replay, 200)).isEqualTo(dispatchedBody);
        assertThat(auditsWithAction("work_order.dispatched")).hasSize(1);
        assertThat(workOrderRepository.statusHistory()).hasSize(2);

        HttpResponse<String> conflict = postJson(dispatchPath, technicianBody(otherTechnicianId),
                supervisorToken, "dispatch-key-0001");
        assertError(conflict, 409, "IDEMPOTENCY_KEY_CONFLICT");
        assertThat(workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow().assignedTo())
                .isEqualTo(technicianId);
        HttpResponse<String> invalidUtf8Replay = postBytes(dispatchPath,
                jsonWithInvalidUtf8Byte("{\"technician_id\":\"", "\"}"),
                supervisorToken, "dispatch-key-0001", Map.of());
        assertError(invalidUtf8Replay, 400, "VALIDATION_ERROR");
        HttpResponse<String> typeErrorReplay = postJson(dispatchPath,
                "{\"technician_id\":\"abc\"}", supervisorToken, "dispatch-key-0001");
        assertError(typeErrorReplay, 400, "VALIDATION_ERROR");
        assertThat(workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow().assignedTo())
                .isEqualTo(technicianId);
        assertThat(auditsWithAction("work_order.dispatched")).hasSize(1);

        HttpResponse<String> secondDispatch = postJson(dispatchPath, technicianBody(otherTechnicianId),
                supervisorToken, "dispatch-key-0002");
        assertError(secondDispatch, 409, "INVALID_TRANSITION");
        assertThat(workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow().assignedTo())
                .isEqualTo(technicianId);
        assertThat(workOrderRepository.statusHistory()).hasSize(2);
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> record.idempotencyKey().equals("dispatch-key-0002"));
        List<AuditEntry> rejectedAudits = auditsWithAction("work_order.transition_rejected");
        assertThat(rejectedAudits).hasSize(1);
        AuditEntry rejectedAudit = rejectedAudits.getFirst();
        DomainAssertions.assertValues(rejectedAudit.actorId(), supervisorId,
                rejectedAudit.actorRole(), "supervisor",
                rejectedAudit.objectType(), "work_order",
                rejectedAudit.objectId(), workOrderId);
        assertThat(rejectedAudit.before()).containsEntry("status", "assigned");
        assertThat(rejectedAudit.after())
                .containsEntry("attempted_action", "dispatch")
                .containsEntry("expected_from", "pending_dispatch")
                .containsEntry("to_status", null)
                .containsEntry("error_code", "INVALID_TRANSITION");
    }

    @Test
    void acceptRequiresAssignedTechnicianWriteOnceAcceptedAtHistoryAuditAndIdempotency() throws Exception {
        long workOrderId = createManualWorkOrder(EQUIPMENT_CP01_001, "overheat", "设备高温");
        assertThat(dispatch(workOrderId, technicianId, "dispatch-setup-0001").statusCode()).isEqualTo(200);
        String acceptPath = "/api/work-orders/" + workOrderId + "/accept";

        for (String nonTechnicianToken : List.of(operatorToken, supervisorToken, storekeeperToken)) {
            HttpResponse<String> forbidden = postJson(acceptPath, null, nonTechnicianToken,
                    "accept-forbid-0001");
            assertError(forbidden, 403, "FORBIDDEN");
        }

        HttpResponse<String> otherTechnician = postJson(acceptPath, null, otherTechnicianToken,
                "accept-other-0001");
        assertError(otherTechnician, 404, "NOT_FOUND");
        WorkOrderActionState stillAssigned = workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow();
        assertThat(stillAssigned.status()).isEqualTo("assigned");
        assertThat(stillAssigned.assignedTo()).isEqualTo(technicianId);
        assertThat(stillAssigned.acceptedAt()).isNull();
        assertThat(workOrderRepository.statusHistory()).hasSize(2);
        assertThat(auditsWithAction("work_order.accepted")).isEmpty();
        assertThat(auditsWithAction("work_order.transition_rejected")).isEmpty();

        assertError(postJson(acceptPath, null, technicianToken, null),
                400, "IDEMPOTENCY_KEY_REQUIRED");
        assertError(postJson(acceptPath, null, technicianToken, "short"),
                400, "IDEMPOTENCY_KEY_REQUIRED");

        assertError(postJson("/api/work-orders/99999/accept", null, technicianToken, "accept-missing-0001"),
                404, "NOT_FOUND");
        assertError(postJson("/api/work-orders/0/accept", null, technicianToken, "accept-zero-0001"),
                400, "VALIDATION_ERROR");
        assertError(postJson("/api/work-orders/abc/accept", null, technicianToken, "accept-abc-0001"),
                400, "VALIDATION_ERROR");

        HttpResponse<String> accepted = postJson(acceptPath, null, technicianToken,
                "accept-key-0001", Map.of("X-Trace-Id", "trace-accept-0001"));
        assertThat(accepted.headers().firstValue("Idempotent-Replay")).isEmpty();
        Map<String, Object> acceptedBody = assertJson(accepted, 200);
        assertThat(acceptedBody.keySet()).containsExactlyInAnyOrder(
                "work_order_id", "order_no", "status", "assigned_to",
                "assigned_at", "accepted_at", "updated_at");
        JsonAssertions.assertFields(acceptedBody,
                "work_order_id", workOrderId, "order_no", "WO-20261217-0001",
                "status", "accepted", "assigned_to", technicianId,
                "assigned_at", "2026-12-17T01:00:00Z", "accepted_at", "2026-12-17T01:00:00Z",
                "updated_at", "2026-12-17T01:00:00Z");

        WorkOrderActionState acceptedState = workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow();
        assertThat(acceptedState.status()).isEqualTo("accepted");
        assertThat(acceptedState.assignedTo()).isEqualTo(technicianId);
        assertThat(acceptedState.assignedAt()).isEqualTo(T0);
        assertThat(acceptedState.acceptedAt()).isEqualTo(T0);
        assertThat(acceptedState.updatedAt()).isEqualTo(T0);
        assertThat(workOrderRepository.statusHistory()).containsExactly(
                new StatusHistoryEntry(workOrderId, null, "pending_dispatch", operatorId, T0, T0),
                new StatusHistoryEntry(workOrderId, "pending_dispatch", "assigned", supervisorId, T0, T0),
                new StatusHistoryEntry(workOrderId, "assigned", "accepted", technicianId, T0, null));

        List<AuditEntry> acceptAudits = auditsWithAction("work_order.accepted");
        assertThat(acceptAudits).hasSize(1);
        AuditEntry acceptAudit = acceptAudits.getFirst();
        DomainAssertions.assertValues(acceptAudit.actorId(), technicianId,
                acceptAudit.actorRole(), "technician",
                acceptAudit.objectType(), "work_order",
                acceptAudit.objectId(), workOrderId,
                acceptAudit.traceId(), "trace-accept-0001",
                acceptAudit.createdAt(), T0);
        assertThat(acceptAudit.ip()).isNotBlank();
        assertThat(acceptAudit.before())
                .containsEntry("status", "assigned")
                .containsEntry("accepted_at", null);
        assertThat(acceptAudit.after())
                .containsEntry("status", "accepted")
                .containsEntry("accepted_at", T0);

        IdempotencyRecord acceptRecord = idempotencyStore.allRecords().stream()
                .filter(record -> record.idempotencyKey().equals("accept-key-0001"))
                .findFirst().orElseThrow();
        DomainAssertions.assertValues(acceptRecord.endpoint(), "POST /api/work-orders/{id}/accept",
                acceptRecord.responseStatus(), 200);
        assertThat(acceptRecord.requestHash()).isEqualTo(HashService.requestHash(
                "POST", acceptPath, null, null));

        HttpResponse<String> replay = postJson(acceptPath, null, technicianToken, "accept-key-0001");
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(assertJson(replay, 200)).isEqualTo(acceptedBody);
        assertThat(auditsWithAction("work_order.accepted")).hasSize(1);
        assertThat(historyFor(workOrderId)).hasSize(3);
        HttpResponse<String> invalidUtf8Replay = postBytes(acceptPath,
                jsonWithInvalidUtf8Byte("{\"x\":\"", "\"}"), technicianToken,
                "accept-key-0001", Map.of());
        assertError(invalidUtf8Replay, 400, "VALIDATION_ERROR");
        assertThat(workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow().acceptedAt())
                .isEqualTo(T0);
        assertThat(auditsWithAction("work_order.accepted")).hasSize(1);

        long secondWorkOrderId = createManualWorkOrder(EQUIPMENT_CP01_002, "noise", "异响");
        assertThat(dispatch(secondWorkOrderId, technicianId, "dispatch-setup-0002").statusCode()).isEqualTo(200);
        HttpResponse<String> conflict = postJson("/api/work-orders/" + secondWorkOrderId + "/accept",
                null, technicianToken, "accept-key-0001");
        assertError(conflict, 409, "IDEMPOTENCY_KEY_CONFLICT");
        assertThat(workOrderRepository.findByIdForUpdate(secondWorkOrderId).orElseThrow().status())
                .isEqualTo("assigned");

        clock.advance(Duration.ofMinutes(5));
        HttpResponse<String> secondAccept = postJson(acceptPath, null, technicianToken,
                "accept-key-0002");
        assertError(secondAccept, 409, "INVALID_TRANSITION");
        WorkOrderActionState afterRejected = workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow();
        assertThat(afterRejected.status()).isEqualTo("accepted");
        assertThat(afterRejected.acceptedAt()).isEqualTo(T0);
        assertThat(afterRejected.updatedAt()).isEqualTo(T0);
        assertThat(historyFor(workOrderId)).hasSize(3);
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> record.idempotencyKey().equals("accept-key-0002"));
        List<AuditEntry> rejectedAudits = auditsWithAction("work_order.transition_rejected");
        assertThat(rejectedAudits).hasSize(1);
        AuditEntry rejectedAudit = rejectedAudits.getFirst();
        DomainAssertions.assertValues(rejectedAudit.actorId(), technicianId,
                rejectedAudit.actorRole(), "technician",
                rejectedAudit.objectId(), workOrderId);
        assertThat(rejectedAudit.before()).containsEntry("status", "accepted");
        assertThat(rejectedAudit.after())
                .containsEntry("attempted_action", "accept")
                .containsEntry("expected_from", "assigned")
                .containsEntry("to_status", null)
                .containsEntry("error_code", "INVALID_TRANSITION");
        assertThat(rejectedAudit.createdAt()).isEqualTo(Instant.parse("2026-12-17T01:05:00Z"));
    }

    @Test
    void acceptRejectsReporterTechnicianWhenAssignedToAnotherTechnician() throws Exception {
        long reporterOrderId = createManualWorkOrder(
                EQUIPMENT_CP01_002, "noise", "维修工本人报修", technicianToken);
        assertThat(dispatch(reporterOrderId, otherTechnicianId, "dispatch-reporter-0001").statusCode())
                .isEqualTo(200);
        String reporterAcceptPath = "/api/work-orders/" + reporterOrderId + "/accept";
        assertThat(get("/api/work-orders/" + reporterOrderId, technicianToken).statusCode())
                .isEqualTo(200);
        assertError(postJson(reporterAcceptPath, null, technicianToken, "accept-reporter-0001"),
                404, "NOT_FOUND");

        WorkOrderActionState stillAssigned = workOrderRepository.findByIdForUpdate(reporterOrderId)
                .orElseThrow();
        assertThat(stillAssigned.status()).isEqualTo("assigned");
        assertThat(stillAssigned.assignedTo()).isEqualTo(otherTechnicianId);
        assertThat(stillAssigned.acceptedAt()).isNull();
        assertThat(historyFor(reporterOrderId)).hasSize(2);
        assertThat(auditsWithAction("work_order.accepted")).isEmpty();
        assertThat(auditsWithAction("work_order.transition_rejected")).isEmpty();
        assertThat(idempotencyStore.allRecords()).noneMatch(record ->
                record.idempotencyKey().equals("accept-reporter-0001"));
    }

    @Test
    void acceptKeepsFirstAcceptedAtWhenReassignedOrderCarriesPreviousAcceptedAt() throws Exception {
        Instant previousAcceptedAt = Instant.parse("2026-12-17T00:15:00Z");
        Instant reassignedAt = Instant.parse("2026-12-17T00:50:00Z");
        long seededOrderId = 500L;
        workOrderRepository.seedExistingOrder(new WorkOrderRecord(
                seededOrderId, "WO-20261217-0500", EQUIPMENT_CP01_003, "air_compressor", "B",
                "manual_report", "overheat", null, "urgent", "assigned",
                "CP-01-003 排气温度高", "转单后的工单", false, operatorId, previousAcceptedAt));
        workOrderRepository.seedActionState(
                seededOrderId, technicianId, supervisorId, reassignedAt, previousAcceptedAt, reassignedAt);
        workOrderRepository.insertInitialStatusHistory(seededOrderId, "assigned", null, previousAcceptedAt);

        HttpResponse<String> response = postJson(
                "/api/work-orders/" + seededOrderId + "/accept",
                null, technicianToken, "accept-reassign-0001");
        Map<String, Object> body = assertJson(response, 200);
        JsonAssertions.assertFields(body,
                "status", "accepted", "assigned_to", technicianId,
                "assigned_at", "2026-12-17T00:50:00Z", "accepted_at", "2026-12-17T00:15:00Z",
                "updated_at", "2026-12-17T01:00:00Z");

        WorkOrderActionState state = workOrderRepository.findByIdForUpdate(seededOrderId).orElseThrow();
        assertThat(state.status()).isEqualTo("accepted");
        assertThat(state.acceptedAt()).isEqualTo(previousAcceptedAt);
        assertThat(state.updatedAt()).isEqualTo(T0);

        List<AuditEntry> acceptAudits = auditsWithAction("work_order.accepted");
        assertThat(acceptAudits).hasSize(1);
        AuditEntry audit = acceptAudits.getFirst();
        assertThat(audit.before())
                .containsEntry("status", "assigned")
                .containsEntry("accepted_at", previousAcceptedAt);
        assertThat(audit.after())
                .containsEntry("status", "accepted")
                .containsEntry("accepted_at", previousAcceptedAt);
    }

    @Test
    void acceptRejectsNonEmptyBodiesForNewAndCompletedKeysBeforeClaim() throws Exception {
        long workOrderId = createManualWorkOrder(EQUIPMENT_CP01_001, "overheat", "接单无请求体");
        assertThat(dispatch(workOrderId, technicianId, "dispatch-body-setup").statusCode())
                .isEqualTo(200);
        String path = "/api/work-orders/" + workOrderId + "/accept";
        List<String> invalidBodies = List.of(
                "{",
                "{\"a\":1,\"a\":2}",
                "{\"foo\":\"bar\"}",
                "   ");

        int claimsBefore = idempotencyStore.claimCalls();
        int sequence = 0;
        for (String invalidBody : invalidBodies) {
            HttpResponse<String> response = postJson(path, invalidBody, technicianToken,
                    "accept-body-new-" + (++sequence));
            assertError(response, 400, "VALIDATION_ERROR", invalidBody);
        }
        assertThat(idempotencyStore.claimCalls()).isEqualTo(claimsBefore);
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> record.idempotencyKey().startsWith("accept-body-new-"));
        assertThat(workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow().status())
                .isEqualTo("assigned");
        assertThat(auditsWithAction("work_order.accepted")).isEmpty();

        HttpResponse<String> accepted = postJson(path, null, technicianToken, "accept-body-success");
        assertThat(accepted.statusCode()).isEqualTo(200);
        IdempotencyRecord completed = idempotencyStore.allRecords().stream()
                .filter(record -> "accept-body-success".equals(record.idempotencyKey()))
                .findFirst().orElseThrow();
        int claimsAfterSuccess = idempotencyStore.claimCalls();
        int auditsAfterSuccess = auditsWithAction("work_order.accepted").size();
        for (String invalidBody : invalidBodies) {
            HttpResponse<String> response = postJson(path, invalidBody, technicianToken,
                    "accept-body-success");
            assertError(response, 400, "VALIDATION_ERROR", invalidBody);
        }
        assertThat(idempotencyStore.claimCalls()).isEqualTo(claimsAfterSuccess);
        assertThat(idempotencyStore.allRecords().stream()
                .filter(record -> "accept-body-success".equals(record.idempotencyKey()))
                .findFirst().orElseThrow()).isEqualTo(completed);
        assertThat(workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow().status())
                .isEqualTo("accepted");
        assertThat(auditsWithAction("work_order.accepted")).hasSize(auditsAfterSuccess);
    }

    private long createManualWorkOrder(long equipmentId, String faultTypeCode, String description)
            throws Exception {
        return createManualWorkOrder(equipmentId, faultTypeCode, description, operatorToken);
    }

    private long createManualWorkOrder(long equipmentId, String faultTypeCode, String description,
                                       String reporterToken) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("equipment_id", equipmentId);
        body.put("fault_type_code", faultTypeCode);
        body.put("description", description);
        body.put("is_downtime", false);
        HttpResponse<String> response = postJson("/api/work-orders",
                jsonMapper.writeValueAsString(body), reporterToken, nextKey("create"));
        assertThat(response.statusCode()).isEqualTo(201);
        return longValue(json(response), "work_order_id");
    }

    private HttpResponse<String> dispatch(long workOrderId, long technicianId, String key) throws Exception {
        return postJson("/api/work-orders/" + workOrderId + "/dispatch",
                technicianBody(technicianId), supervisorToken, key);
    }

    @Override
    protected String nextKey(String prefix) {
        return prefix + "-key-" + String.format("%04d", keySequence.incrementAndGet());
    }

    private String technicianBody(long technicianId) {
        return "{\"technician_id\":" + technicianId + "}";
    }

    private List<StatusHistoryEntry> historyFor(long workOrderId) {
        return workOrderRepository.statusHistory().stream()
                .filter(entry -> entry.workOrderId() == workOrderId)
                .toList();
    }

    private Map<String, Object> assertJson(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).isEqualTo(status);
        return json(response);
    }
}
