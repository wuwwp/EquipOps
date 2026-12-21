package com.equipops.workorder.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
import com.equipops.catalog.CatalogRepository.FaultTypeDetailRecord;
import com.equipops.shared.audit.AuditEntry;
import com.equipops.shared.canonical.HashService;
import com.equipops.shared.idempotency.IdempotencyRecord;
import com.equipops.shared.security.JwtTokenService;
import com.equipops.shared.security.Role;
import com.equipops.testsupport.InMemoryCatalogRepository;
import com.equipops.testsupport.InMemoryDowntimeRepository;
import com.equipops.testsupport.InMemoryIdempotencyStore;
import com.equipops.testsupport.InMemoryIntakeRepository;
import com.equipops.testsupport.InMemoryUserRepository;
import com.equipops.testsupport.InMemoryWorkOrderRepository;
import com.equipops.testsupport.InMemoryWorkOrderRepository.StatusHistoryEntry;
import com.equipops.testsupport.MutableClock;
import com.equipops.testsupport.RecordingAuditRecorder;
import com.equipops.testsupport.TestTransactionRunner;
import com.equipops.workorder.WorkOrderRepository.WorkOrderActionState;
import com.equipops.workorder.WorkOrderRepository.WorkOrderRecord;

import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                        + "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration,"
                        + "com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration",
                "JWT_SECRET=test-dispatch-jwt-secret-at-least-32-bytes-long"
        })
@Import(WorkOrderDispatchAcceptHttpIntegrationTest.TestConfig.class)
class WorkOrderDispatchAcceptHttpIntegrationTest {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");
    private static final long EQUIPMENT_CP01_001 = 100L;
    private static final long EQUIPMENT_CP01_002 = 200L;
    private static final long EQUIPMENT_CP01_003 = 300L;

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
    void resetData() {
        clock.setInstant(T0);
        keySequence.set(0);
        catalogRepository.clear();
        userRepository.clear();
        workOrderRepository.clear();
        intakeRepository.clear();
        downtimeRepository.clear();
        auditRecorder.clear();
        idempotencyStore.clear();
        transactionRunner.clear();

        operatorId = userRepository.addUser(
                "operator1", "演示操作工", "DemoPass123", Role.OPERATOR, "workshop_1", true);
        technicianId = userRepository.addUser(
                "technician1", "演示维修工", "DemoPass123", Role.TECHNICIAN, "workshop_1", true);
        otherTechnicianId = userRepository.addUser(
                "technician2", "另一维修工", "DemoPass123", Role.TECHNICIAN, "workshop_1", true);
        disabledTechnicianId = userRepository.addUser(
                "technician3", "禁用维修工", "DemoPass123", Role.TECHNICIAN, "workshop_1", false);
        supervisorId = userRepository.addUser(
                "supervisor1", "演示维修主管", "DemoPass123", Role.SUPERVISOR, null, true);
        storekeeperId = userRepository.addUser(
                "storekeeper1", "演示备件员", "DemoPass123", Role.STOREKEEPER, null, true);
        operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        otherTechnicianToken = token(otherTechnicianId, "technician2", Role.TECHNICIAN, "workshop_1");
        supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        storekeeperToken = token(storekeeperId, "storekeeper1", Role.STOREKEEPER, null);

        catalogRepository.addEquipment(equipment(EQUIPMENT_CP01_001, "CP-01-001", "1号空压机", "A"));
        catalogRepository.addEquipment(equipment(EQUIPMENT_CP01_002, "CP-01-002", "2号空压机", "C"));
        catalogRepository.addEquipment(equipment(EQUIPMENT_CP01_003, "CP-01-003", "3号空压机", "B"));

        catalogRepository.addFaultType(new FaultTypeDetailRecord(
                "overheat", "排气温度高", "urgent", "air_compressor",
                List.of("E057", "高温", "排气温度高")), true);
        catalogRepository.addFaultType(new FaultTypeDetailRecord(
                "noise", "异常噪声", "medium", "air_compressor",
                List.of("E034", "异响", "噪声")), true);
    }

    @Test
    void dispatchTransitionsPendingToAssignedWithPermissionValidationHistoryAuditAndIdempotency()
            throws Exception {
        long workOrderId = createManualWorkOrder(EQUIPMENT_CP01_001, "overheat", "设备高温");
        String dispatchPath = "/api/work-orders/" + workOrderId + "/dispatch";

        HttpResponse<String> unauthorized = postJson(dispatchPath, technicianBody(technicianId),
                null, "dispatch-unauth-0001", Map.of());
        assertThat(unauthorized.statusCode()).isEqualTo(401);
        assertThat(json(unauthorized).get("code")).isEqualTo("AUTH_INVALID_CREDENTIALS");

        for (String nonSupervisorToken : List.of(operatorToken, technicianToken, storekeeperToken)) {
            HttpResponse<String> forbidden = postJson(dispatchPath, technicianBody(technicianId),
                    nonSupervisorToken, "dispatch-forbid-0001", Map.of());
            assertThat(forbidden.statusCode()).isEqualTo(403);
            assertThat(json(forbidden).get("code")).isEqualTo("FORBIDDEN");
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
                    supervisorToken, "dispatch-valid-0001", Map.of());
            assertThat(invalid.statusCode()).as(invalidBody).isEqualTo(400);
            assertThat(json(invalid).get("code")).isEqualTo("VALIDATION_ERROR");
        }
        HttpResponse<String> missingBody = postJson(dispatchPath, null,
                supervisorToken, "dispatch-valid-0002", Map.of());
        assertThat(missingBody.statusCode()).isEqualTo(400);
        assertThat(json(missingBody).get("code")).isEqualTo("VALIDATION_ERROR");

        for (long invalidTechnicianId : List.of(operatorId, supervisorId, 99999L, disabledTechnicianId)) {
            HttpResponse<String> invalidTechnician = postJson(dispatchPath,
                    technicianBody(invalidTechnicianId), supervisorToken, "dispatch-tech-0001", Map.of());
            assertThat(invalidTechnician.statusCode()).isEqualTo(400);
            assertThat(json(invalidTechnician).get("code")).isEqualTo("VALIDATION_ERROR");
        }

        HttpResponse<String> missingKey = postJson(dispatchPath, technicianBody(technicianId),
                supervisorToken, null, Map.of());
        assertThat(missingKey.statusCode()).isEqualTo(400);
        assertThat(json(missingKey).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        HttpResponse<String> shortKey = postJson(dispatchPath, technicianBody(technicianId),
                supervisorToken, "short", Map.of());
        assertThat(shortKey.statusCode()).isEqualTo(400);
        assertThat(json(shortKey).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");

        HttpResponse<String> missingOrder = postJson("/api/work-orders/99999/dispatch",
                technicianBody(technicianId), supervisorToken, "dispatch-missing-0001", Map.of());
        assertThat(missingOrder.statusCode()).isEqualTo(404);
        assertThat(json(missingOrder).get("code")).isEqualTo("NOT_FOUND");
        HttpResponse<String> zeroId = postJson("/api/work-orders/0/dispatch",
                technicianBody(technicianId), supervisorToken, "dispatch-zero-0001", Map.of());
        assertThat(zeroId.statusCode()).isEqualTo(400);
        assertThat(json(zeroId).get("code")).isEqualTo("VALIDATION_ERROR");
        HttpResponse<String> badPathId = postJson("/api/work-orders/abc/dispatch",
                technicianBody(technicianId), supervisorToken, "dispatch-abc-0001", Map.of());
        assertThat(badPathId.statusCode()).isEqualTo(400);
        assertThat(json(badPathId).get("code")).isEqualTo("VALIDATION_ERROR");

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
        assertThat(dispatchAudit.actorId()).isEqualTo(supervisorId);
        assertThat(dispatchAudit.actorRole()).isEqualTo("supervisor");
        assertThat(dispatchAudit.objectType()).isEqualTo("work_order");
        assertThat(dispatchAudit.objectId()).isEqualTo(workOrderId);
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
        assertThat(dispatchAudit.traceId()).isEqualTo("trace-dispatch-0001");
        assertThat(dispatchAudit.ip()).isNotBlank();
        assertThat(dispatchAudit.createdAt()).isEqualTo(T0);

        IdempotencyRecord dispatchRecord = idempotencyStore.allRecords().stream()
                .filter(record -> record.endpoint().equals("POST /api/work-orders/{id}/dispatch"))
                .findFirst().orElseThrow();
        assertThat(dispatchRecord.endpoint()).isEqualTo("POST /api/work-orders/{id}/dispatch");
        assertThat(dispatchRecord.idempotencyKey()).isEqualTo("dispatch-key-0001");
        assertThat(dispatchRecord.responseStatus()).isEqualTo(200);
        assertThat(dispatchRecord.requestHash()).isEqualTo(HashService.requestHash(
                "POST", dispatchPath, null, dispatchBody));

        String reorderedBody = "{ \"technician_id\" : " + technicianId + " }";
        HttpResponse<String> replay = postJson(dispatchPath, reorderedBody, supervisorToken,
                "dispatch-key-0001", Map.of());
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(replay)).isEqualTo(dispatchedBody);
        assertThat(auditsWithAction("work_order.dispatched")).hasSize(1);
        assertThat(workOrderRepository.statusHistory()).hasSize(2);

        HttpResponse<String> conflict = postJson(dispatchPath, technicianBody(otherTechnicianId),
                supervisorToken, "dispatch-key-0001", Map.of());
        assertThat(conflict.statusCode()).isEqualTo(409);
        assertThat(json(conflict).get("code")).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
        assertThat(workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow().assignedTo())
                .isEqualTo(technicianId);
        HttpResponse<String> invalidUtf8Replay = postBytes(dispatchPath,
                jsonWithInvalidUtf8Byte("{\"technician_id\":\"", "\"}"),
                supervisorToken, "dispatch-key-0001", Map.of());
        assertThat(invalidUtf8Replay.statusCode()).isEqualTo(400);
        assertThat(json(invalidUtf8Replay).get("code")).isEqualTo("VALIDATION_ERROR");
        HttpResponse<String> typeErrorReplay = postJson(dispatchPath,
                "{\"technician_id\":\"abc\"}", supervisorToken, "dispatch-key-0001", Map.of());
        assertThat(typeErrorReplay.statusCode()).isEqualTo(400);
        assertThat(json(typeErrorReplay).get("code")).isEqualTo("VALIDATION_ERROR");
        assertThat(workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow().assignedTo())
                .isEqualTo(technicianId);
        assertThat(auditsWithAction("work_order.dispatched")).hasSize(1);

        HttpResponse<String> secondDispatch = postJson(dispatchPath, technicianBody(otherTechnicianId),
                supervisorToken, "dispatch-key-0002", Map.of());
        assertThat(secondDispatch.statusCode()).isEqualTo(409);
        assertThat(json(secondDispatch).get("code")).isEqualTo("INVALID_TRANSITION");
        assertThat(workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow().assignedTo())
                .isEqualTo(technicianId);
        assertThat(workOrderRepository.statusHistory()).hasSize(2);
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> record.idempotencyKey().equals("dispatch-key-0002"));
        List<AuditEntry> rejectedAudits = auditsWithAction("work_order.transition_rejected");
        assertThat(rejectedAudits).hasSize(1);
        AuditEntry rejectedAudit = rejectedAudits.getFirst();
        assertThat(rejectedAudit.actorId()).isEqualTo(supervisorId);
        assertThat(rejectedAudit.actorRole()).isEqualTo("supervisor");
        assertThat(rejectedAudit.objectType()).isEqualTo("work_order");
        assertThat(rejectedAudit.objectId()).isEqualTo(workOrderId);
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
                    "accept-forbid-0001", Map.of());
            assertThat(forbidden.statusCode()).isEqualTo(403);
            assertThat(json(forbidden).get("code")).isEqualTo("FORBIDDEN");
        }

        HttpResponse<String> otherTechnician = postJson(acceptPath, null, otherTechnicianToken,
                "accept-other-0001", Map.of());
        assertThat(otherTechnician.statusCode()).isEqualTo(404);
        assertThat(json(otherTechnician).get("code")).isEqualTo("NOT_FOUND");
        WorkOrderActionState stillAssigned = workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow();
        assertThat(stillAssigned.status()).isEqualTo("assigned");
        assertThat(stillAssigned.assignedTo()).isEqualTo(technicianId);
        assertThat(stillAssigned.acceptedAt()).isNull();
        assertThat(workOrderRepository.statusHistory()).hasSize(2);
        assertThat(auditsWithAction("work_order.accepted")).isEmpty();
        assertThat(auditsWithAction("work_order.transition_rejected")).isEmpty();

        HttpResponse<String> missingKey = postJson(acceptPath, null, technicianToken, null, Map.of());
        assertThat(missingKey.statusCode()).isEqualTo(400);
        assertThat(json(missingKey).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        HttpResponse<String> shortKey = postJson(acceptPath, null, technicianToken, "short", Map.of());
        assertThat(shortKey.statusCode()).isEqualTo(400);
        assertThat(json(shortKey).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");

        HttpResponse<String> missingOrder = postJson("/api/work-orders/99999/accept", null,
                technicianToken, "accept-missing-0001", Map.of());
        assertThat(missingOrder.statusCode()).isEqualTo(404);
        assertThat(json(missingOrder).get("code")).isEqualTo("NOT_FOUND");
        HttpResponse<String> zeroId = postJson("/api/work-orders/0/accept", null,
                technicianToken, "accept-zero-0001", Map.of());
        assertThat(zeroId.statusCode()).isEqualTo(400);
        assertThat(json(zeroId).get("code")).isEqualTo("VALIDATION_ERROR");
        HttpResponse<String> badPathId = postJson("/api/work-orders/abc/accept", null,
                technicianToken, "accept-abc-0001", Map.of());
        assertThat(badPathId.statusCode()).isEqualTo(400);
        assertThat(json(badPathId).get("code")).isEqualTo("VALIDATION_ERROR");

        HttpResponse<String> accepted = postJson(acceptPath, null, technicianToken,
                "accept-key-0001", Map.of("X-Trace-Id", "trace-accept-0001"));
        assertThat(accepted.statusCode()).isEqualTo(200);
        assertThat(accepted.headers().firstValue("Idempotent-Replay")).isEmpty();
        Map<String, Object> acceptedBody = json(accepted);
        assertThat(acceptedBody.keySet()).containsExactlyInAnyOrder(
                "work_order_id", "order_no", "status", "assigned_to",
                "assigned_at", "accepted_at", "updated_at");
        assertThat(((Number) acceptedBody.get("work_order_id")).longValue()).isEqualTo(workOrderId);
        assertThat(acceptedBody.get("order_no")).isEqualTo("WO-20261217-0001");
        assertThat(acceptedBody.get("status")).isEqualTo("accepted");
        assertThat(((Number) acceptedBody.get("assigned_to")).longValue()).isEqualTo(technicianId);
        assertThat(acceptedBody.get("assigned_at")).isEqualTo("2026-12-17T01:00:00Z");
        assertThat(acceptedBody.get("accepted_at")).isEqualTo("2026-12-17T01:00:00Z");
        assertThat(acceptedBody.get("updated_at")).isEqualTo("2026-12-17T01:00:00Z");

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
        assertThat(acceptAudit.actorId()).isEqualTo(technicianId);
        assertThat(acceptAudit.actorRole()).isEqualTo("technician");
        assertThat(acceptAudit.objectType()).isEqualTo("work_order");
        assertThat(acceptAudit.objectId()).isEqualTo(workOrderId);
        assertThat(acceptAudit.before())
                .containsEntry("status", "assigned")
                .containsEntry("accepted_at", null);
        assertThat(acceptAudit.after())
                .containsEntry("status", "accepted")
                .containsEntry("accepted_at", T0);
        assertThat(acceptAudit.traceId()).isEqualTo("trace-accept-0001");
        assertThat(acceptAudit.ip()).isNotBlank();
        assertThat(acceptAudit.createdAt()).isEqualTo(T0);

        IdempotencyRecord acceptRecord = idempotencyStore.allRecords().stream()
                .filter(record -> record.idempotencyKey().equals("accept-key-0001"))
                .findFirst().orElseThrow();
        assertThat(acceptRecord.endpoint()).isEqualTo("POST /api/work-orders/{id}/accept");
        assertThat(acceptRecord.responseStatus()).isEqualTo(200);
        assertThat(acceptRecord.requestHash()).isEqualTo(HashService.requestHash(
                "POST", acceptPath, null, null));

        HttpResponse<String> replay = postJson(acceptPath, null, technicianToken,
                "accept-key-0001", Map.of());
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(replay)).isEqualTo(acceptedBody);
        assertThat(auditsWithAction("work_order.accepted")).hasSize(1);
        assertThat(historyFor(workOrderId)).hasSize(3);
        HttpResponse<String> invalidUtf8Replay = postBytes(acceptPath,
                jsonWithInvalidUtf8Byte("{\"x\":\"", "\"}"), technicianToken,
                "accept-key-0001", Map.of());
        assertThat(invalidUtf8Replay.statusCode()).isEqualTo(400);
        assertThat(json(invalidUtf8Replay).get("code")).isEqualTo("VALIDATION_ERROR");
        assertThat(workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow().acceptedAt())
                .isEqualTo(T0);
        assertThat(auditsWithAction("work_order.accepted")).hasSize(1);

        long secondWorkOrderId = createManualWorkOrder(EQUIPMENT_CP01_002, "noise", "异响");
        assertThat(dispatch(secondWorkOrderId, technicianId, "dispatch-setup-0002").statusCode()).isEqualTo(200);
        HttpResponse<String> conflict = postJson("/api/work-orders/" + secondWorkOrderId + "/accept",
                null, technicianToken, "accept-key-0001", Map.of());
        assertThat(conflict.statusCode()).isEqualTo(409);
        assertThat(json(conflict).get("code")).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
        assertThat(workOrderRepository.findByIdForUpdate(secondWorkOrderId).orElseThrow().status())
                .isEqualTo("assigned");

        clock.advance(java.time.Duration.ofMinutes(5));
        HttpResponse<String> secondAccept = postJson(acceptPath, null, technicianToken,
                "accept-key-0002", Map.of());
        assertThat(secondAccept.statusCode()).isEqualTo(409);
        assertThat(json(secondAccept).get("code")).isEqualTo("INVALID_TRANSITION");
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
        assertThat(rejectedAudit.actorId()).isEqualTo(technicianId);
        assertThat(rejectedAudit.actorRole()).isEqualTo("technician");
        assertThat(rejectedAudit.objectId()).isEqualTo(workOrderId);
        assertThat(rejectedAudit.before()).containsEntry("status", "accepted");
        assertThat(rejectedAudit.after())
                .containsEntry("attempted_action", "accept")
                .containsEntry("expected_from", "assigned")
                .containsEntry("to_status", null)
                .containsEntry("error_code", "INVALID_TRANSITION");
        assertThat(rejectedAudit.createdAt()).isEqualTo(Instant.parse("2026-12-17T01:05:00Z"));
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
                null, technicianToken, "accept-reassign-0001", Map.of());

        assertThat(response.statusCode()).isEqualTo(200);
        Map<String, Object> body = json(response);
        assertThat(body.get("status")).isEqualTo("accepted");
        assertThat(body.get("assigned_to")).isEqualTo((int) technicianId);
        assertThat(body.get("assigned_at")).isEqualTo("2026-12-17T00:50:00Z");
        assertThat(body.get("accepted_at")).isEqualTo("2026-12-17T00:15:00Z");
        assertThat(body.get("updated_at")).isEqualTo("2026-12-17T01:00:00Z");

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
                    "accept-body-new-" + (++sequence), Map.of());
            assertThat(response.statusCode()).as(invalidBody).isEqualTo(400);
            assertThat(json(response).get("code")).as(invalidBody).isEqualTo("VALIDATION_ERROR");
        }
        assertThat(idempotencyStore.claimCalls()).isEqualTo(claimsBefore);
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> record.idempotencyKey().startsWith("accept-body-new-"));
        assertThat(workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow().status())
                .isEqualTo("assigned");
        assertThat(auditsWithAction("work_order.accepted")).isEmpty();

        HttpResponse<String> accepted = postJson(path, null, technicianToken,
                "accept-body-success", Map.of());
        assertThat(accepted.statusCode()).isEqualTo(200);
        IdempotencyRecord completed = idempotencyStore.allRecords().stream()
                .filter(record -> "accept-body-success".equals(record.idempotencyKey()))
                .findFirst().orElseThrow();
        int claimsAfterSuccess = idempotencyStore.claimCalls();
        int auditsAfterSuccess = auditsWithAction("work_order.accepted").size();
        for (String invalidBody : invalidBodies) {
            HttpResponse<String> response = postJson(path, invalidBody, technicianToken,
                    "accept-body-success", Map.of());
            assertThat(response.statusCode()).as(invalidBody).isEqualTo(400);
            assertThat(json(response).get("code")).as(invalidBody).isEqualTo("VALIDATION_ERROR");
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
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("equipment_id", equipmentId);
        body.put("fault_type_code", faultTypeCode);
        body.put("description", description);
        body.put("is_downtime", false);
        HttpResponse<String> response = postJson("/api/work-orders",
                jsonMapper.writeValueAsString(body), operatorToken, nextKey("create"), Map.of());
        assertThat(response.statusCode()).isEqualTo(201);
        return ((Number) json(response).get("work_order_id")).longValue();
    }

    private HttpResponse<String> dispatch(long workOrderId, long technicianId, String key) throws Exception {
        return postJson("/api/work-orders/" + workOrderId + "/dispatch",
                technicianBody(technicianId), supervisorToken, key, Map.of());
    }

    private String nextKey(String prefix) {
        return prefix + "-key-" + String.format("%04d", keySequence.incrementAndGet());
    }

    private String technicianBody(long technicianId) {
        return "{\"technician_id\":" + technicianId + "}";
    }

    private List<AuditEntry> auditsWithAction(String action) {
        return auditRecorder.entries().stream()
                .filter(entry -> entry.action().equals(action))
                .toList();
    }

    private List<StatusHistoryEntry> historyFor(long workOrderId) {
        return workOrderRepository.statusHistory().stream()
                .filter(entry -> entry.workOrderId() == workOrderId)
                .toList();
    }

    private EquipmentRecord equipment(long id, String assetCode, String name, String criticality) {
        return new EquipmentRecord(
                id, assetCode, name, "air_compressor", "workshop_1", "动力站房", criticality,
                "running", LocalDate.of(2024, 1, 15), T0, T0);
    }

    private String token(long userId, String username, Role role, String workshop) {
        return jwtTokenService.issue(userId, username, role.code(), workshop).value();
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
        TestTransactionRunner testTransactionRunner() {
            return new TestTransactionRunner();
        }
    }
}
