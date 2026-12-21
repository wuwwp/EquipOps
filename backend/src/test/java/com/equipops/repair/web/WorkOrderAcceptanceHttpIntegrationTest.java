package com.equipops.repair.web;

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

import com.equipops.catalog.CatalogRepository.ActiveDowntimeRecord;
import com.equipops.catalog.CatalogRepository.EquipmentRecord;
import com.equipops.catalog.CatalogRepository.FaultTypeDetailRecord;
import com.equipops.downtime.DowntimeRepository;
import com.equipops.downtime.DowntimeRepository.DowntimeRecord;
import com.equipops.inventory.InventoryRepository.ReservationRecord;
import com.equipops.inventory.InventoryRepository.SparePartRecord;
import com.equipops.inventory.InventoryRepository.StockMovementRecord;
import com.equipops.permit.PermitRepository.PermitCheckRecord;
import com.equipops.permit.PermitRepository.PermitRecord;
import com.equipops.repair.RepairRepository.AcceptanceRecordRecord;
import com.equipops.repair.RepairRepository.RepairCycleRecord;
import com.equipops.repair.RepairRepository.RepairRecordRecord;
import com.equipops.shared.audit.AuditEntry;
import com.equipops.shared.canonical.HashService;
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
import com.equipops.testsupport.InMemoryWorkOrderRepository.StatusHistoryEntry;
import com.equipops.testsupport.MutableClock;
import com.equipops.testsupport.OpenApiSchemaValidator;
import com.equipops.testsupport.RecordingAuditRecorder;
import com.equipops.testsupport.TestTransactionRunner;
import com.equipops.workorder.WorkOrderRepository.WorkOrderLifecycleState;
import com.equipops.workorder.WorkOrderRepository.WorkOrderRecord;

import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                        + "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration,"
                        + "com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration",
                "JWT_SECRET=test-acceptance-jwt-secret-at-least-32-bytes-long"
        })
@Import(WorkOrderAcceptanceHttpIntegrationTest.TestConfig.class)
class WorkOrderAcceptanceHttpIntegrationTest {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");
    private static final Instant T1 = T0.plus(Duration.ofMinutes(5));
    private static final Instant T2 = T0.plus(Duration.ofMinutes(10));
    private static final Instant T3 = T0.plus(Duration.ofMinutes(15));
    private static final Instant T4 = T0.plus(Duration.ofMinutes(20));
    private static final Instant T5 = T0.plus(Duration.ofMinutes(25));
    private static final Instant T6 = T0.plus(Duration.ofMinutes(28));
    private static final long EQUIPMENT_A = 100L;
    private static final long EQUIPMENT_C = 200L;
    private static final long EQUIPMENT_B = 300L;
    private static final long EQUIPMENT_W2 = 400L;
    private static final List<String> FULL_BLOCKING = List.of(
            "loto", "energy_isolation", "technician_qualified",
            "work_instruction_approved", "key_equipment_permit");
    private static final List<String> FULL_APPROVAL = List.of(
            "shutdown_window", "emergency_work_escalation");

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
    private long operator2Id;
    private long technicianId;
    private long otherTechnicianId;
    private long supervisorId;
    private long storekeeperId;
    private String operatorToken;
    private String operator2Token;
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
        permitRepository.clear();
        repairRepository.clear();
        inventoryRepository.clear();
        auditRecorder.clear();
        idempotencyStore.clear();
        transactionRunner.clear();

        operatorId = userRepository.addUser(
                "operator1", "演示操作工", "DemoPass123", Role.OPERATOR, "workshop_1", true);
        operator2Id = userRepository.addUser(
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
        operator2Token = token(operator2Id, "operator2", Role.OPERATOR, "workshop_2");
        technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        otherTechnicianToken = token(otherTechnicianId, "technician2", Role.TECHNICIAN, "workshop_1");
        supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        storekeeperToken = token(storekeeperId, "storekeeper1", Role.STOREKEEPER, null);

        catalogRepository.addEquipment(equipment(EQUIPMENT_A, "CP-01-001", "1号空压机", "A", "workshop_1"));
        catalogRepository.addEquipment(equipment(EQUIPMENT_C, "CP-01-002", "2号空压机", "C", "workshop_1"));
        catalogRepository.addEquipment(equipment(EQUIPMENT_B, "CP-01-003", "3号空压机", "B", "workshop_1"));
        catalogRepository.addEquipment(equipment(EQUIPMENT_W2, "CP-02-001", "二车间空压机", "A", "workshop_2"));
        catalogRepository.addFaultType(new FaultTypeDetailRecord(
                "overheat", "排气温度高", "urgent", "air_compressor",
                List.of("E057", "高温", "排气温度高")), true);
        catalogRepository.addFaultType(new FaultTypeDetailRecord(
                "noise", "异常噪声", "medium", "air_compressor",
                List.of("E034", "异响", "噪声")), true);
        catalogRepository.addFaultType(new FaultTypeDetailRecord(
                "vibration", "振动异常", "medium", "air_compressor",
                List.of("E058", "振动大", "振动异常")), true);
    }

    @Test
    void e2e01SubmitAcceptancePassCloseHappyPath() throws Exception {
        long partId = inventoryRepository.addSparePart("SP-OIL-001", "空压机油", "桶",
                new BigDecimal("3.00"), new BigDecimal("2.00"), "CNY", new BigDecimal("320.00"), T0, T0);
        inventoryRepository.insertStockMovement(partId, null, null, "receive",
                new BigDecimal("3.00"), storekeeperId, "期初库存", T0);
        long workOrderId = createManualOrder(EQUIPMENT_A, "overheat", "设备高温", true, operatorToken);
        syncActiveDowntimeToCatalog(EQUIPMENT_A, workOrderId);
        DowntimeRecord downtime = downtimeRepository.downtimes().getFirst();
        assertThat(downtime.status()).isEqualTo("active");
        String orderNo = workOrderRepository.findById(workOrderId).orElseThrow().orderNo();

        dispatchAndAccept(workOrderId);
        confirmAndRelease(workOrderId, false);
        HttpResponse<String> started = postJson("/api/work-orders/" + workOrderId + "/start",
                "{\"expected_permit_version\":2}", technicianToken, nextKey("e2e-start"), Map.of());
        assertThat(started.statusCode()).isEqualTo(200);
        long cycleId = ((Number) map(json(started).get("repair_cycle")).get("id")).longValue();

        HttpResponse<String> reserved = postJson("/api/work-orders/" + workOrderId + "/reservations",
                reserveBody(partId, "1.00"), technicianToken, nextKey("e2e-reserve"), Map.of());
        assertThat(reserved.statusCode()).isEqualTo(201);
        long reservationId = ((Number) json(reserved).get("id")).longValue();
        assertThat(postJson("/api/reservations/" + reservationId + "/issue",
                "{\"quantity\":\"1.00\"}", storekeeperToken, nextKey("e2e-issue"), Map.of()).statusCode())
                .isEqualTo(200);
        assertThat(putJson("/api/work-orders/" + workOrderId + "/repair-record",
                repairRecordBody("轴承磨损", "更换轴承", "试运行正常", "1.50"),
                technicianToken, nextKey("e2e-record"), Map.of()).statusCode()).isEqualTo(200);

        Instant submitAt = T1;
        clock.setInstant(submitAt);
        String submitPath = "/api/work-orders/" + workOrderId + "/submit-acceptance";
        HttpResponse<String> submitUnauth = postJson(submitPath, null, null, "e2e-submit-unauth", Map.of());
        assertThat(submitUnauth.statusCode()).isEqualTo(401);
        for (String forbiddenToken : List.of(operatorToken, supervisorToken, storekeeperToken)) {
            HttpResponse<String> forbidden = postJson(submitPath, null, forbiddenToken,
                    "e2e-submit-forbid", Map.of());
            assertThat(forbidden.statusCode()).isEqualTo(403);
            assertThat(json(forbidden).get("code")).isEqualTo("FORBIDDEN");
        }
        HttpResponse<String> otherTechnician = postJson(submitPath, null, otherTechnicianToken,
                "e2e-submit-other", Map.of());
        assertThat(otherTechnician.statusCode()).isEqualTo(404);
        HttpResponse<String> missingOrder = postJson("/api/work-orders/99999/submit-acceptance", null,
                technicianToken, "e2e-submit-missing", Map.of());
        assertThat(missingOrder.statusCode()).isEqualTo(404);
        HttpResponse<String> zeroId = postJson("/api/work-orders/0/submit-acceptance", null,
                technicianToken, "e2e-submit-zero", Map.of());
        assertThat(zeroId.statusCode()).isEqualTo(400);
        HttpResponse<String> missingKey = postJson(submitPath, null, technicianToken, null, Map.of());
        assertThat(missingKey.statusCode()).isEqualTo(400);
        assertThat(json(missingKey).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        HttpResponse<String> invalidUtf8Submit = postBytes(submitPath,
                jsonWithInvalidUtf8Byte("{\"x\":\"", "\"}"), technicianToken,
                "e2e-submit-utf8", Map.of());
        assertThat(invalidUtf8Submit.statusCode()).isEqualTo(400);
        assertThat(json(invalidUtf8Submit).get("code")).isEqualTo("VALIDATION_ERROR");
        assertThat(workOrderRepository.findLifecycleForUpdate(workOrderId).orElseThrow().status())
                .isEqualTo("in_progress");
        assertThat(repairRepository.findLatestCycle(workOrderId).orElseThrow().endedAt()).isNull();
        assertThat(auditsWithAction("work_order.submitted_for_acceptance")).isEmpty();
        assertThat(idempotencyStore.allRecords()).noneMatch(record ->
                record.endpoint().equals("POST /api/work-orders/{id}/submit-acceptance"));

        HttpResponse<String> submitted = postJson(submitPath, null, technicianToken,
                "e2e-submit-0001", Map.of("X-Trace-Id", "trace-e2e-submit-0001"));
        assertThat(submitted.statusCode()).isEqualTo(200);
        assertThat(submitted.headers().firstValue("Idempotent-Replay")).isEmpty();
        OpenApiSchemaValidator.validate("WorkOrderActionResult", submitted.body());
        Map<String, Object> submitBody = json(submitted);
        assertThat(submitBody.keySet()).containsExactlyInAnyOrder(
                "work_order_id", "order_no", "status", "updated_at", "repair_cycle");
        assertThat(((Number) submitBody.get("work_order_id")).longValue()).isEqualTo(workOrderId);
        assertThat(submitBody.get("order_no")).isEqualTo(orderNo);
        assertThat(submitBody.get("status")).isEqualTo("pending_acceptance");
        assertThat(submitBody.get("updated_at")).isEqualTo("2026-12-17T01:05:00Z");
        Map<String, Object> submittedCycle = map(submitBody.get("repair_cycle"));
        assertThat(((Number) submittedCycle.get("id")).longValue()).isEqualTo(cycleId);
        assertThat(((Number) submittedCycle.get("cycle_no")).intValue()).isEqualTo(1);
        assertThat(submittedCycle.get("started_at")).isEqualTo("2026-12-17T01:00:00Z");
        assertThat(submittedCycle.get("ended_at")).isEqualTo("2026-12-17T01:05:00Z");
        assertThat(((Number) submittedCycle.get("pause_seconds")).longValue()).isZero();
        assertThat(submittedCycle.get("is_rework")).isEqualTo(false);
        assertThat(submittedCycle.get("created_at")).isEqualTo("2026-12-17T01:00:00Z");
        Map<String, Object> submittedRecord = map(submittedCycle.get("repair_record"));
        assertThat(submittedRecord.get("cause")).isEqualTo("轴承磨损");
        assertThat(submittedRecord.get("labor_hours")).isEqualTo("1.50");

        RepairCycleRecord endedCycle = repairRepository.findLatestCycle(workOrderId).orElseThrow();
        assertThat(endedCycle.endedAt()).isEqualTo(submitAt);
        WorkOrderLifecycleState submittedState =
                workOrderRepository.findLifecycleForUpdate(workOrderId).orElseThrow();
        assertThat(submittedState.status()).isEqualTo("pending_acceptance");
        assertThat(submittedState.submitAcceptanceAt()).isEqualTo(submitAt);
        assertThat(submittedState.firstSubmittedAt()).isEqualTo(submitAt);
        assertThat(submittedState.acceptedAcceptanceAt()).isNull();
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_A).orElseThrow().status())
                .isEqualTo("down");
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_A).orElseThrow().updatedAt())
                .isEqualTo(submitAt);
        List<StatusHistoryEntry> historyAfterSubmit = historyFor(workOrderId);
        assertThat(historyAfterSubmit).hasSize(5);
        assertThat(historyAfterSubmit.stream().map(StatusHistoryEntry::toStatus).toList())
                .containsExactly("pending_dispatch", "assigned", "accepted", "in_progress",
                        "pending_acceptance");
        assertThat(historyAfterSubmit.get(3).leftAt()).isEqualTo(submitAt);
        assertThat(historyAfterSubmit.get(4)).isEqualTo(new StatusHistoryEntry(
                workOrderId, "in_progress", "pending_acceptance", technicianId, submitAt, null));

        AuditEntry submitAudit = auditsWithAction("work_order.submitted_for_acceptance").getFirst();
        assertThat(submitAudit.actorId()).isEqualTo(technicianId);
        assertThat(submitAudit.actorRole()).isEqualTo("technician");
        assertThat(submitAudit.objectType()).isEqualTo("work_order");
        assertThat(submitAudit.objectId()).isEqualTo(workOrderId);
        assertThat(submitAudit.before()).containsExactlyInAnyOrderEntriesOf(
                Map.of("status", "in_progress"));
        assertThat(submitAudit.after().keySet()).containsExactlyInAnyOrder(
                "status", "repair_cycle_id", "submit_acceptance_at", "first_submitted_at");
        assertThat(submitAudit.after())
                .containsEntry("status", "pending_acceptance")
                .containsEntry("repair_cycle_id", cycleId)
                .containsEntry("submit_acceptance_at", submitAt)
                .containsEntry("first_submitted_at", submitAt);
        assertThat(submitAudit.traceId()).isEqualTo("trace-e2e-submit-0001");
        assertThat(submitAudit.ip()).isNotBlank();
        assertThat(submitAudit.createdAt()).isEqualTo(submitAt);

        IdempotencyRecord submitRecord = idempotencyStore.allRecords().stream()
                .filter(record -> record.endpoint().equals("POST /api/work-orders/{id}/submit-acceptance"))
                .filter(record -> record.idempotencyKey().equals("e2e-submit-0001"))
                .findFirst().orElseThrow();
        assertThat(submitRecord.actorId()).isEqualTo(technicianId);
        assertThat(submitRecord.responseStatus()).isEqualTo(200);
        assertThat(submitRecord.requestHash()).isEqualTo(
                HashService.requestHash("POST", submitPath, null, null));
        HttpResponse<String> submitReplay = postJson(submitPath, null, technicianToken,
                "e2e-submit-0001", Map.of());
        assertThat(submitReplay.statusCode()).isEqualTo(200);
        assertThat(submitReplay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(submitReplay)).isEqualTo(submitBody);
        HttpResponse<String> submitInvalidUtf8OnCompletedKey = postBytes(submitPath,
                jsonWithInvalidUtf8Byte("{\"x\":\"", "\"}"), technicianToken,
                "e2e-submit-0001", Map.of());
        assertThat(submitInvalidUtf8OnCompletedKey.statusCode()).isEqualTo(400);
        assertThat(json(submitInvalidUtf8OnCompletedKey).get("code")).isEqualTo("VALIDATION_ERROR");
        assertThat(auditsWithAction("work_order.submitted_for_acceptance")).hasSize(1);
        assertThat(repairRepository.findLatestCycle(workOrderId).orElseThrow().endedAt())
                .isEqualTo(submitAt);
        assertThat(auditsWithAction("work_order.submitted_for_acceptance")).hasSize(1);
        HttpResponse<String> secondSubmit = postJson(submitPath, null, technicianToken,
                "e2e-submit-0002", Map.of());
        assertThat(secondSubmit.statusCode()).isEqualTo(409);
        assertThat(json(secondSubmit).get("code")).isEqualTo("INVALID_TRANSITION");
        AuditEntry submitRejectedAudit = auditsWithAction("work_order.transition_rejected").getLast();
        assertThat(submitRejectedAudit.before()).containsEntry("status", "pending_acceptance");
        assertThat(submitRejectedAudit.after())
                .containsEntry("attempted_action", "submit_acceptance")
                .containsEntry("expected_from", "in_progress")
                .containsEntry("to_status", null)
                .containsEntry("error_code", "INVALID_TRANSITION");

        Instant acceptAt = T2;
        clock.setInstant(acceptAt);
        String acceptancePath = "/api/work-orders/" + workOrderId + "/acceptance";
        String acceptBody = acceptanceBody("passed", "验收通过", null);
        HttpResponse<String> missingAcceptKey = postJson(acceptancePath, acceptBody, operatorToken,
                null, Map.of());
        assertThat(missingAcceptKey.statusCode()).isEqualTo(400);
        assertThat(json(missingAcceptKey).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        HttpResponse<String> outOfScope = postJson(acceptancePath, acceptBody, operator2Token,
                "e2e-accept-scope", Map.of());
        assertThat(outOfScope.statusCode()).isEqualTo(404);
        assertThat(repairRepository.allAcceptanceRecords()).isEmpty();

        HttpResponse<String> accepted = postJson(acceptancePath, acceptBody, operatorToken,
                "e2e-pass-0001", Map.of("X-Trace-Id", "trace-e2e-pass-0001"));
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
        AcceptanceRecordRecord acceptanceRecord = repairRepository
                .findAcceptanceRecordByCycle(cycleId).orElseThrow();
        assertThat(acceptanceRecord.id()).isEqualTo(acceptanceRecordId);
        assertThat(acceptanceRecord.workOrderId()).isEqualTo(workOrderId);
        assertThat(acceptanceRecord.result()).isEqualTo("passed");
        assertThat(acceptanceRecord.comment()).isEqualTo("验收通过");
        assertThat(acceptanceRecord.reworkReason()).isNull();
        assertThat(acceptanceRecord.acceptedBy()).isEqualTo(operatorId);
        assertThat(acceptanceRecord.acceptedAt()).isEqualTo(acceptAt);
        assertThat(acceptanceRecord.createdAt()).isEqualTo(acceptAt);

        WorkOrderLifecycleState passedState =
                workOrderRepository.findLifecycleForUpdate(workOrderId).orElseThrow();
        assertThat(passedState.status()).isEqualTo("pending_close");
        assertThat(passedState.acceptedAcceptanceAt()).isEqualTo(acceptAt);
        assertThat(passedState.submitAcceptanceAt()).isEqualTo(submitAt);
        assertThat(passedState.firstSubmittedAt()).isEqualTo(submitAt);
        assertThat(passedState.closedAt()).isNull();
        assertThat(downtimeRepository.downtimes().getFirst().status()).isEqualTo("ended");
        assertThat(downtimeRepository.downtimes().getFirst().endedAt()).isEqualTo(acceptAt);
        assertThat(catalogRepository.findActiveDowntime(EQUIPMENT_A)).isEmpty();
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_A).orElseThrow().status())
                .isEqualTo("running");
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_A).orElseThrow().updatedAt())
                .isEqualTo(acceptAt);
        List<StatusHistoryEntry> historyAfterPass = historyFor(workOrderId);
        assertThat(historyAfterPass).hasSize(6);
        assertThat(historyAfterPass.get(4).leftAt()).isEqualTo(acceptAt);
        assertThat(historyAfterPass.get(5)).isEqualTo(new StatusHistoryEntry(
                workOrderId, "pending_acceptance", "pending_close", operatorId, acceptAt, null));

        AuditEntry passAudit = auditsWithAction("work_order.acceptance_passed").getFirst();
        assertThat(passAudit.actorId()).isEqualTo(operatorId);
        assertThat(passAudit.actorRole()).isEqualTo("operator");
        assertThat(passAudit.objectType()).isEqualTo("work_order");
        assertThat(passAudit.objectId()).isEqualTo(workOrderId);
        assertThat(passAudit.before()).containsExactlyInAnyOrderEntriesOf(
                Map.of("status", "pending_acceptance"));
        assertThat(passAudit.after().keySet()).containsExactlyInAnyOrder(
                "status", "acceptance_record_id", "result", "comment",
                "accepted_acceptance_at", "downtime_ended", "equipment_status");
        assertThat(passAudit.after())
                .containsEntry("status", "pending_close")
                .containsEntry("acceptance_record_id", acceptanceRecordId)
                .containsEntry("result", "passed")
                .containsEntry("comment", "验收通过")
                .containsEntry("accepted_acceptance_at", acceptAt)
                .containsEntry("downtime_ended", true)
                .containsEntry("equipment_status", "running");
        assertThat(passAudit.traceId()).isEqualTo("trace-e2e-pass-0001");
        assertThat(passAudit.createdAt()).isEqualTo(acceptAt);

        IdempotencyRecord passRecord = idempotencyStore.allRecords().stream()
                .filter(record -> record.endpoint().equals("POST /api/work-orders/{id}/acceptance"))
                .filter(record -> record.idempotencyKey().equals("e2e-pass-0001"))
                .findFirst().orElseThrow();
        assertThat(passRecord.actorId()).isEqualTo(operatorId);
        assertThat(passRecord.responseStatus()).isEqualTo(200);
        assertThat(passRecord.requestHash()).isEqualTo(
                HashService.requestHash("POST", acceptancePath, null, acceptBody));
        HttpResponse<String> passReplay = postJson(acceptancePath,
                "{\"comment\":\"验收通过\",\"result\":\"passed\"}", operatorToken,
                "e2e-pass-0001", Map.of());
        assertThat(passReplay.statusCode()).isEqualTo(200);
        assertThat(passReplay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(passReplay)).isEqualTo(acceptResponseBody);
        assertThat(repairRepository.allAcceptanceRecords()).hasSize(1);
        assertThat(auditsWithAction("work_order.acceptance_passed")).hasSize(1);
        HttpResponse<String> passTypeError = postJson(acceptancePath,
                "{\"result\":\"passed\",\"comment\":3.0}", operatorToken, "e2e-pass-0001", Map.of());
        assertThat(passTypeError.statusCode()).isEqualTo(400);
        assertThat(json(passTypeError).get("code")).isEqualTo("VALIDATION_ERROR");
        assertThat(repairRepository.allAcceptanceRecords()).hasSize(1);
        assertThat(auditsWithAction("work_order.acceptance_passed")).hasSize(1);
        HttpResponse<String> passConflict = postJson(acceptancePath,
                acceptanceBody("passed", "其他意见", null), operatorToken, "e2e-pass-0001", Map.of());
        assertThat(passConflict.statusCode()).isEqualTo(409);
        assertThat(json(passConflict).get("code")).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");

        // pending_close releases active_dedup_key immediately (before close).
        long newOrderId = createManualOrder(EQUIPMENT_A, "overheat", "同故障新报修", false, operatorToken);
        assertThat(newOrderId).isNotEqualTo(workOrderId);
        assertThat(workOrderRepository.findById(newOrderId).orElseThrow().status())
                .isEqualTo("pending_dispatch");
        HttpResponse<String> submitConflictOnOtherPath = postJson(
                "/api/work-orders/" + newOrderId + "/submit-acceptance", null, technicianToken,
                "e2e-submit-0001", Map.of());
        assertThat(submitConflictOnOtherPath.statusCode()).isEqualTo(409);
        assertThat(json(submitConflictOnOtherPath).get("code")).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
        assertThat(workOrderRepository.findById(newOrderId).orElseThrow().status())
                .isEqualTo("pending_dispatch");

        Instant closeAt = T3;
        clock.setInstant(closeAt);
        String closePath = "/api/work-orders/" + workOrderId + "/close";
        HttpResponse<String> missingCloseKey = postJson(closePath, null, supervisorToken, null, Map.of());
        assertThat(missingCloseKey.statusCode()).isEqualTo(400);
        assertThat(json(missingCloseKey).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        HttpResponse<String> closeInvalidUtf8 = postBytes(closePath,
                jsonWithInvalidUtf8Byte("{\"x\":\"", "\"}"), supervisorToken,
                "e2e-close-utf8-0001", Map.of());
        assertThat(closeInvalidUtf8.statusCode()).isEqualTo(400);
        assertThat(json(closeInvalidUtf8).get("code")).isEqualTo("VALIDATION_ERROR");
        assertThat(idempotencyStore.allRecords().stream()
                .noneMatch(record -> "e2e-close-utf8-0001".equals(record.idempotencyKey()))).isTrue();
        assertThat(workOrderRepository.findLifecycleForUpdate(workOrderId).orElseThrow().status())
                .isEqualTo("pending_close");
        for (String forbiddenToken : List.of(operatorToken, technicianToken, storekeeperToken)) {
            HttpResponse<String> forbidden = postJson(closePath, null, forbiddenToken,
                    "e2e-close-forbid", Map.of());
            assertThat(forbidden.statusCode()).isEqualTo(403);
            assertThat(json(forbidden).get("code")).isEqualTo("FORBIDDEN");
        }
        HttpResponse<String> closed = postJson(closePath, null, supervisorToken,
                "e2e-close-0001", Map.of("X-Trace-Id", "trace-e2e-close-0001"));
        assertThat(closed.statusCode()).isEqualTo(200);
        assertThat(closed.headers().firstValue("Idempotent-Replay")).isEmpty();
        OpenApiSchemaValidator.validate("WorkOrderActionResult", closed.body());
        Map<String, Object> closedBody = json(closed);
        assertThat(closedBody.keySet()).containsExactlyInAnyOrder(
                "work_order_id", "order_no", "status", "updated_at", "closed_at", "closed_by");
        assertThat(((Number) closedBody.get("work_order_id")).longValue()).isEqualTo(workOrderId);
        assertThat(closedBody.get("order_no")).isEqualTo(orderNo);
        assertThat(closedBody.get("status")).isEqualTo("completed");
        assertThat(closedBody.get("updated_at")).isEqualTo("2026-12-17T01:15:00Z");
        assertThat(closedBody.get("closed_at")).isEqualTo("2026-12-17T01:15:00Z");
        assertThat(((Number) closedBody.get("closed_by")).longValue()).isEqualTo(supervisorId);

        WorkOrderLifecycleState completedState =
                workOrderRepository.findLifecycleForUpdate(workOrderId).orElseThrow();
        assertThat(completedState.status()).isEqualTo("completed");
        assertThat(completedState.closedAt()).isEqualTo(closeAt);
        assertThat(completedState.closedBy()).isEqualTo(supervisorId);
        List<StatusHistoryEntry> historyAfterClose = historyFor(workOrderId);
        assertThat(historyAfterClose).hasSize(7);
        assertThat(historyAfterClose.get(5).leftAt()).isEqualTo(closeAt);
        assertThat(historyAfterClose.get(6)).isEqualTo(new StatusHistoryEntry(
                workOrderId, "pending_close", "completed", supervisorId, closeAt, null));

        AuditEntry closeAudit = auditsWithAction("work_order.closed").getFirst();
        assertThat(closeAudit.actorId()).isEqualTo(supervisorId);
        assertThat(closeAudit.actorRole()).isEqualTo("supervisor");
        assertThat(closeAudit.objectType()).isEqualTo("work_order");
        assertThat(closeAudit.objectId()).isEqualTo(workOrderId);
        assertThat(closeAudit.before()).containsExactlyInAnyOrderEntriesOf(
                Map.of("status", "pending_close"));
        assertThat(closeAudit.after()).containsExactlyInAnyOrderEntriesOf(Map.of(
                "status", "completed", "closed_at", closeAt, "closed_by", supervisorId));
        assertThat(closeAudit.traceId()).isEqualTo("trace-e2e-close-0001");
        assertThat(closeAudit.createdAt()).isEqualTo(closeAt);
        IdempotencyRecord closeRecord = idempotencyStore.allRecords().stream()
                .filter(record -> record.endpoint().equals("POST /api/work-orders/{id}/close"))
                .filter(record -> record.idempotencyKey().equals("e2e-close-0001"))
                .findFirst().orElseThrow();
        assertThat(closeRecord.actorId()).isEqualTo(supervisorId);
        assertThat(closeRecord.responseStatus()).isEqualTo(200);
        assertThat(closeRecord.requestHash()).isEqualTo(
                HashService.requestHash("POST", closePath, null, null));
        HttpResponse<String> closeReplay = postJson(closePath, null, supervisorToken,
                "e2e-close-0001", Map.of());
        assertThat(closeReplay.statusCode()).isEqualTo(200);
        assertThat(closeReplay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(closeReplay)).isEqualTo(closedBody);
        assertThat(auditsWithAction("work_order.closed")).hasSize(1);
        HttpResponse<String> closeConflictOnOtherPath = postJson(
                "/api/work-orders/" + newOrderId + "/close", null, supervisorToken,
                "e2e-close-0001", Map.of());
        assertThat(closeConflictOnOtherPath.statusCode()).isEqualTo(409);
        assertThat(json(closeConflictOnOtherPath).get("code")).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
        assertThat(workOrderRepository.findById(newOrderId).orElseThrow().status())
                .isEqualTo("pending_dispatch");
        HttpResponse<String> secondClose = postJson(closePath, null, supervisorToken,
                "e2e-close-0002", Map.of());
        assertThat(secondClose.statusCode()).isEqualTo(409);
        assertThat(json(secondClose).get("code")).isEqualTo("INVALID_TRANSITION");
        AuditEntry closeRejectedAudit = auditsWithAction("work_order.transition_rejected").getLast();
        assertThat(closeRejectedAudit.before()).containsEntry("status", "completed");
        assertThat(closeRejectedAudit.after())
                .containsEntry("attempted_action", "close")
                .containsEntry("expected_from", "pending_close");

        ReservationRecord reservation =
                inventoryRepository.findReservationById(reservationId).orElseThrow();
        assertThat(reservation.status()).isEqualTo("issued");
        assertThat(reservation.quantity()).isEqualByComparingTo("1.00");
        assertThat(reservation.issuedQuantity()).isEqualByComparingTo("1.00");
        assertThat(reservation.releasedQuantity()).isEqualByComparingTo("0.00");
        assertThat(reservation.returnedQuantity()).isEqualByComparingTo("0.00");
        SparePartRecord part = inventoryRepository.findSparePartById(partId).orElseThrow();
        assertThat(part.onHandQuantity()).isEqualByComparingTo("2.00");
        assertThat(part.reservedQuantity()).isEqualByComparingTo("0.00");
        assertThat(part.availableQuantity()).isEqualByComparingTo("2.00");
        assertThat(part.issuedQuantity()).isEqualByComparingTo("1.00");
        assertThat(part.returnedQuantity()).isEqualByComparingTo("0.00");
        List<StockMovementRecord> movements = inventoryRepository.allMovements();
        assertThat(movements).extracting(StockMovementRecord::type)
                .containsExactly("receive", "issue");
        assertThat(movements.getFirst().workOrderId()).isNull();
        assertThat(movements.get(1).workOrderId()).isEqualTo(workOrderId);
        assertThat(movements.get(1).reservationId()).isEqualTo(reservationId);
        assertThat(auditsWithAction("work_order.acceptance_passed")).hasSize(1);
        assertThat(auditsWithAction("work_order.acceptance_rejected")).isEmpty();
        assertThat(auditsWithAction("spare_part.returned")).isEmpty();
    }

    @Test
    void acceptanceRejectedCreatesReturnedPermitHoldAndReworkCycle() throws Exception {
        long workOrderId = preparePendingAcceptanceOrder(EQUIPMENT_A, "overheat", true);
        long firstCycleId = repairRepository.findLatestCycle(workOrderId).orElseThrow().id();
        Instant firstSubmitAt = T1;
        assertThat(workOrderRepository.findLifecycleForUpdate(workOrderId).orElseThrow().submitAcceptanceAt())
                .isEqualTo(firstSubmitAt);
        assertThat(workOrderRepository.findLifecycleForUpdate(workOrderId).orElseThrow().firstSubmittedAt())
                .isEqualTo(firstSubmitAt);

        Instant rejectAt = T2;
        clock.setInstant(rejectAt);
        String acceptancePath = "/api/work-orders/" + workOrderId + "/acceptance";
        String rejectBody = acceptanceBody("rejected", "测试不达标", "压力回升过快");
        HttpResponse<String> rejected = postJson(acceptancePath, rejectBody, operatorToken,
                "e2e-reject-0001", Map.of("X-Trace-Id", "trace-reject-0001"));
        assertThat(rejected.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("WorkOrderActionResult", rejected.body());
        Map<String, Object> rejectedBody = json(rejected);
        assertThat(rejectedBody.keySet()).containsExactlyInAnyOrder(
                "work_order_id", "order_no", "status", "updated_at", "acceptance_record_id");
        assertThat(rejectedBody.get("status")).isEqualTo("returned");
        assertThat(rejectedBody.get("updated_at")).isEqualTo("2026-12-17T01:10:00Z");
        long acceptanceRecordId = ((Number) rejectedBody.get("acceptance_record_id")).longValue();

        AcceptanceRecordRecord record = repairRepository
                .findAcceptanceRecordByCycle(firstCycleId).orElseThrow();
        assertThat(record.id()).isEqualTo(acceptanceRecordId);
        assertThat(record.workOrderId()).isEqualTo(workOrderId);
        assertThat(record.repairCycleId()).isEqualTo(firstCycleId);
        assertThat(record.result()).isEqualTo("rejected");
        assertThat(record.comment()).isEqualTo("测试不达标");
        assertThat(record.reworkReason()).isEqualTo("压力回升过快");
        assertThat(record.acceptedBy()).isEqualTo(operatorId);
        assertThat(record.acceptedAt()).isEqualTo(rejectAt);
        assertThat(record.createdAt()).isEqualTo(rejectAt);

        WorkOrderLifecycleState rejectedState =
                workOrderRepository.findLifecycleForUpdate(workOrderId).orElseThrow();
        assertThat(rejectedState.status()).isEqualTo("returned");
        assertThat(rejectedState.submitAcceptanceAt()).isEqualTo(firstSubmitAt);
        assertThat(rejectedState.firstSubmittedAt()).isEqualTo(firstSubmitAt);
        assertThat(rejectedState.acceptedAcceptanceAt()).isEqualTo(rejectAt);
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_A).orElseThrow().status())
                .isEqualTo("down");
        PermitRecord resetPermit = permitRepository.findLatestPermit(workOrderId).orElseThrow();
        assertThat(resetPermit.version()).isEqualTo(3);
        assertThat(resetPermit.result()).isEqualTo("HOLD");
        assertThat(resetPermit.riskLevel()).isEqualTo("full");
        assertThat(resetPermit.createdBy()).isEqualTo(operatorId);
        assertThat(resetPermit.evaluatedAt()).isEqualTo(rejectAt);
        assertThat(resetPermit.checks()).hasSize(7);
        assertThat(resetPermit.checks()).allSatisfy(check -> {
            assertThat(check.status()).isEqualTo("pending");
            assertThat(check.evidence()).isNull();
            assertThat(check.submittedBy()).isNull();
            assertThat(check.submittedAt()).isNull();
            assertThat(check.reviewedBy()).isNull();
            assertThat(check.reviewedAt()).isNull();
            assertThat(check.reviewComment()).isNull();
        });
        assertThat(resetPermit.checks()).extracting(PermitCheckRecord::checkCode)
                .containsExactlyInAnyOrderElementsOf(
                        List.of("loto", "energy_isolation", "technician_qualified",
                                "work_instruction_approved", "key_equipment_permit",
                                "shutdown_window", "emergency_work_escalation"));

        AuditEntry rejectAudit = auditsWithAction("work_order.acceptance_rejected").getFirst();
        assertThat(rejectAudit.actorId()).isEqualTo(operatorId);
        assertThat(rejectAudit.actorRole()).isEqualTo("operator");
        assertThat(rejectAudit.objectType()).isEqualTo("work_order");
        assertThat(rejectAudit.objectId()).isEqualTo(workOrderId);
        assertThat(rejectAudit.before()).containsExactlyInAnyOrderEntriesOf(
                Map.of("status", "pending_acceptance"));
        assertThat(rejectAudit.after().keySet()).containsExactlyInAnyOrder(
                "status", "acceptance_record_id", "result", "comment", "rework_reason",
                "new_permit_version", "accepted_acceptance_at", "equipment_status");
        assertThat(rejectAudit.after())
                .containsEntry("status", "returned")
                .containsEntry("acceptance_record_id", acceptanceRecordId)
                .containsEntry("result", "rejected")
                .containsEntry("comment", "测试不达标")
                .containsEntry("rework_reason", "压力回升过快")
                .containsEntry("new_permit_version", 3)
                .containsEntry("accepted_acceptance_at", rejectAt)
                .containsEntry("equipment_status", "down");
        assertThat(rejectAudit.traceId()).isEqualTo("trace-reject-0001");
        assertThat(rejectAudit.createdAt()).isEqualTo(rejectAt);

        List<StatusHistoryEntry> historyAfterReject = historyFor(workOrderId);
        StatusHistoryEntry returnedEntry = historyAfterReject.getLast();
        assertThat(returnedEntry).isEqualTo(new StatusHistoryEntry(
                workOrderId, "pending_acceptance", "returned", operatorId, rejectAt, null));
        assertThat(historyAfterReject.get(historyAfterReject.size() - 2).leftAt()).isEqualTo(rejectAt);

        // E2E-03 rework: re-confirm -> re-review -> start new cycle -> record -> submit -> pass -> close
        Instant reworkConfirmAt = T0.plus(Duration.ofMinutes(12));
        clock.setInstant(reworkConfirmAt);
        assertThat(postJson("/api/work-orders/" + workOrderId + "/safety-confirmations",
                fullConfirmBody(3, fullSatisfiedChecks()), technicianToken,
                "e2e-rework-confirm-0001", Map.of()).statusCode()).isEqualTo(200);
        assertThat(postJson("/api/work-orders/" + workOrderId + "/safety-permits/review",
                reviewBody(4, List.of(
                        decision("shutdown_window", "approve", null),
                        decision("emergency_work_escalation", "approve", null))),
                supervisorToken, "e2e-rework-review-0001", Map.of()).statusCode()).isEqualTo(200);

        Instant reworkStartAt = T3;
        clock.setInstant(reworkStartAt);
        HttpResponse<String> reworkStarted = postJson(
                "/api/work-orders/" + workOrderId + "/start", "{\"expected_permit_version\":5}",
                technicianToken, "e2e-rework-start-0001", Map.of());
        assertThat(reworkStarted.statusCode()).isEqualTo(200);
        Map<String, Object> reworkCycle = map(json(reworkStarted).get("repair_cycle"));
        assertThat(((Number) reworkCycle.get("cycle_no")).intValue()).isEqualTo(2);
        assertThat(reworkCycle.get("is_rework")).isEqualTo(true);
        assertThat(reworkCycle.get("started_at")).isEqualTo("2026-12-17T01:15:00Z");
        long secondCycleId = ((Number) reworkCycle.get("id")).longValue();
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_A).orElseThrow().status())
                .isEqualTo("maintenance");

        assertThat(putJson("/api/work-orders/" + workOrderId + "/repair-record",
                repairRecordBody("返工排查", "更换密封件", "复测合格", "2.00"),
                technicianToken, "e2e-rework-record-0001", Map.of()).statusCode()).isEqualTo(200);

        Instant secondSubmitAt = T4;
        clock.setInstant(secondSubmitAt);
        HttpResponse<String> secondSubmit = postJson(
                "/api/work-orders/" + workOrderId + "/submit-acceptance", null,
                technicianToken, "e2e-rework-submit-0001", Map.of());
        assertThat(secondSubmit.statusCode()).isEqualTo(200);
        WorkOrderLifecycleState afterSecondSubmit =
                workOrderRepository.findLifecycleForUpdate(workOrderId).orElseThrow();
        assertThat(afterSecondSubmit.status()).isEqualTo("pending_acceptance");
        assertThat(afterSecondSubmit.submitAcceptanceAt()).isEqualTo(secondSubmitAt);
        assertThat(afterSecondSubmit.firstSubmittedAt()).isEqualTo(firstSubmitAt);
        assertThat(afterSecondSubmit.acceptedAcceptanceAt()).isEqualTo(rejectAt);
        RepairCycleRecord cycle2 = repairRepository.findLatestCycle(workOrderId).orElseThrow();
        assertThat(cycle2.id()).isEqualTo(secondCycleId);
        assertThat(cycle2.cycleNo()).isEqualTo(2);
        assertThat(cycle2.isRework()).isTrue();
        assertThat(cycle2.endedAt()).isEqualTo(secondSubmitAt);
        assertThat(repairRepository.findLatestCycle(workOrderId).orElseThrow().id())
                .isNotEqualTo(firstCycleId);

        Instant passAt = T5;
        clock.setInstant(passAt);
        HttpResponse<String> passed = postJson("/api/work-orders/" + workOrderId + "/acceptance",
                acceptanceBody("passed", "返工验收通过", null), operatorToken,
                "e2e-rework-pass-0001", Map.of());
        assertThat(passed.statusCode()).isEqualTo(200);
        assertThat(json(passed).get("status")).isEqualTo("pending_close");
        long secondAcceptanceRecordId = ((Number) json(passed).get("acceptance_record_id")).longValue();
        assertThat(repairRepository.findAcceptanceRecordByCycle(secondCycleId).orElseThrow().id())
                .isEqualTo(secondAcceptanceRecordId);
        assertThat(downtimeRepository.downtimes().getFirst().status()).isEqualTo("ended");
        assertThat(downtimeRepository.downtimes().getFirst().endedAt()).isEqualTo(passAt);
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_A).orElseThrow().status())
                .isEqualTo("running");
        AuditEntry passAudit = auditsWithAction("work_order.acceptance_passed").getFirst();
        assertThat(passAudit.after())
                .containsEntry("status", "pending_close")
                .containsEntry("result", "passed")
                .containsEntry("comment", "返工验收通过")
                .containsEntry("downtime_ended", true)
                .containsEntry("equipment_status", "running")
                .containsEntry("accepted_acceptance_at", passAt);

        Instant closeAt = T6;
        clock.setInstant(closeAt);
        HttpResponse<String> closed = postJson("/api/work-orders/" + workOrderId + "/close", null,
                supervisorToken, "e2e-close-0001", Map.of("X-Trace-Id", "trace-close-0001"));
        assertThat(closed.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("WorkOrderActionResult", closed.body());
        Map<String, Object> closedBody = json(closed);
        assertThat(closedBody.keySet()).containsExactlyInAnyOrder(
                "work_order_id", "order_no", "status", "updated_at", "closed_at", "closed_by");
        assertThat(closedBody.get("status")).isEqualTo("completed");
        assertThat(closedBody.get("closed_at")).isEqualTo("2026-12-17T01:28:00Z");
        assertThat(((Number) closedBody.get("closed_by")).longValue()).isEqualTo(supervisorId);
        WorkOrderLifecycleState completedState =
                workOrderRepository.findLifecycleForUpdate(workOrderId).orElseThrow();
        assertThat(completedState.status()).isEqualTo("completed");
        assertThat(completedState.closedAt()).isEqualTo(closeAt);
        assertThat(completedState.closedBy()).isEqualTo(supervisorId);
        AuditEntry closeAudit = auditsWithAction("work_order.closed").getFirst();
        assertThat(closeAudit.actorId()).isEqualTo(supervisorId);
        assertThat(closeAudit.actorRole()).isEqualTo("supervisor");
        assertThat(closeAudit.before()).containsExactlyInAnyOrderEntriesOf(
                Map.of("status", "pending_close"));
        assertThat(closeAudit.after()).containsExactlyInAnyOrderEntriesOf(Map.of(
                "status", "completed", "closed_at", closeAt, "closed_by", supervisorId));
        assertThat(closeAudit.traceId()).isEqualTo("trace-close-0001");
        assertThat(historyFor(workOrderId).stream().map(StatusHistoryEntry::toStatus).toList())
                .containsSubsequence("returned", "in_progress", "pending_acceptance",
                        "pending_close", "completed");
    }

    @Test
    void acceptanceValidationScopeAttachmentsAndIdempotencyPrecedence() throws Exception {
        long workOrderId = preparePendingAcceptanceOrder(EQUIPMENT_A, "overheat", false);
        long cycleId = repairRepository.findLatestCycle(workOrderId).orElseThrow().id();
        String acceptancePath = "/api/work-orders/" + workOrderId + "/acceptance";
        String validBody = acceptanceBody("passed", "验收通过", null);

        HttpResponse<String> unauthorized = postJson(acceptancePath, validBody, null, "acc-unauth-0001", Map.of());
        assertThat(unauthorized.statusCode()).isEqualTo(401);
        for (String forbiddenToken : List.of(technicianToken, supervisorToken, storekeeperToken)) {
            HttpResponse<String> forbidden = postJson(acceptancePath, validBody, forbiddenToken,
                    "acc-forbid-0001", Map.of());
            assertThat(forbidden.statusCode()).isEqualTo(403);
            assertThat(json(forbidden).get("code")).isEqualTo("FORBIDDEN");
        }
        HttpResponse<String> missingOrder = postJson("/api/work-orders/99999/acceptance", validBody,
                operatorToken, "acc-missing-0001", Map.of());
        assertThat(missingOrder.statusCode()).isEqualTo(404);
        HttpResponse<String> zeroId = postJson("/api/work-orders/0/acceptance", validBody,
                operatorToken, "acc-zero-0001", Map.of());
        assertThat(zeroId.statusCode()).isEqualTo(400);

        List<String> invalidBodies = List.of(
                "{}",
                "{\"result\":\"other\"}",
                "{\"result\":123}",
                "{\"result\":null}",
                "{\"result\":\"passed\",\"comment\":123}",
                "{\"result\":\"passed\",\"comment\":true}",
                "{\"result\":\"passed\",\"comment\":[]}",
                "{\"result\":\"passed\",\"rework_reason\":123}",
                "{\"result\":\"rejected\"}",
                "{\"result\":\"rejected\",\"rework_reason\":null}",
                "{\"result\":\"rejected\",\"rework_reason\":\"\"}",
                "{\"result\":\"rejected\",\"rework_reason\":\"   \"}",
                "{\"result\":\"rejected\",\"rework_reason\":123}",
                "{\"result\":\"passed\",\"attachments\":[]}",
                "{\"result\":\"passed\",\"file\":\"x.jpg\"}",
                "{\"result\":\"passed\",\"extra\":true}",
                "[",
                "null");
        for (String invalidBody : invalidBodies) {
            HttpResponse<String> invalid = postJson(acceptancePath, invalidBody, operatorToken,
                    "acc-valid-0001", Map.of());
            assertThat(invalid.statusCode()).as(invalidBody).isEqualTo(400);
            assertThat(json(invalid).get("code")).as(invalidBody).isEqualTo("VALIDATION_ERROR");
        }
        HttpResponse<String> missingBody = postJson(acceptancePath, null, operatorToken,
                "acc-valid-0002", Map.of());
        assertThat(missingBody.statusCode()).isEqualTo(400);
        assertThat(json(missingBody).get("code")).isEqualTo("VALIDATION_ERROR");

        HttpResponse<String> missingKey = postJson(acceptancePath, validBody, operatorToken, null, Map.of());
        assertThat(missingKey.statusCode()).isEqualTo(400);
        assertThat(json(missingKey).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        byte[] invalidUtf8Comment = jsonWithInvalidUtf8Byte(
                "{\"result\":\"passed\",\"comment\":\"验收", "\"}");
        HttpResponse<String> invalidUtf8NoKey = postBytes(acceptancePath, invalidUtf8Comment,
                operatorToken, null, Map.of());
        assertThat(invalidUtf8NoKey.statusCode()).isEqualTo(400);
        assertThat(json(invalidUtf8NoKey).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        HttpResponse<String> invalidUtf8 = postBytes(acceptancePath, invalidUtf8Comment,
                operatorToken, "acc-utf8-0001", Map.of());
        assertThat(invalidUtf8.statusCode()).isEqualTo(400);
        assertThat(json(invalidUtf8).get("code")).isEqualTo("VALIDATION_ERROR");
        byte[] invalidUtf8Rework = jsonWithInvalidUtf8Byte(
                "{\"result\":\"rejected\",\"rework_reason\":\"返工", "\"}");
        HttpResponse<String> invalidUtf8ReworkResponse = postBytes(acceptancePath, invalidUtf8Rework,
                operatorToken, "acc-utf8-0002", Map.of());
        assertThat(invalidUtf8ReworkResponse.statusCode()).isEqualTo(400);
        assertThat(json(invalidUtf8ReworkResponse).get("code")).isEqualTo("VALIDATION_ERROR");
        HttpResponse<String> multipart = postMultipart(acceptancePath, operatorToken, "acc-multi-0001");
        assertThat(multipart.statusCode()).isEqualTo(415);
        assertThat(json(multipart).get("code")).isEqualTo("UNSUPPORTED_MEDIA_TYPE");

        assertThat(repairRepository.allAcceptanceRecords()).isEmpty();
        assertThat(workOrderRepository.findLifecycleForUpdate(workOrderId).orElseThrow().status())
                .isEqualTo("pending_acceptance");
        assertThat(auditsWithAction("work_order.acceptance_passed")).isEmpty();
        assertThat(auditsWithAction("work_order.acceptance_rejected")).isEmpty();
        assertThat(auditsWithAction("work_order.transition_rejected")).isEmpty();
        assertThat(idempotencyStore.allRecords()).noneMatch(
                record -> record.endpoint().equals("POST /api/work-orders/{id}/acceptance"));

        // Role/data scope: foreign workshop operator gets 404; own-reported cross-workshop allowed.
        long foreignOrderId = seedPendingAcceptanceOrder(
                801L, "WO-20261217-0801", EQUIPMENT_W2, "overheat", "A",
                supervisorId, technicianId, 11L);
        seedEndedCycleAndRecord(foreignOrderId, 11L);
        HttpResponse<String> foreignAcceptance = postJson(
                "/api/work-orders/" + foreignOrderId + "/acceptance",
                acceptanceBody("passed", null, null), operatorToken, "acc-scope-0001", Map.of());
        assertThat(foreignAcceptance.statusCode()).isEqualTo(404);
        assertThat(json(foreignAcceptance).get("code")).isEqualTo("NOT_FOUND");
        assertThat(repairRepository.allAcceptanceRecords()).isEmpty();

        long ownReportedForeignOrderId = seedPendingAcceptanceOrder(
                802L, "WO-20261217-0802", EQUIPMENT_W2, "noise", "A",
                operatorId, technicianId, 12L);
        seedEndedCycleAndRecord(ownReportedForeignOrderId, 12L);
        HttpResponse<String> ownReportedAcceptance = postJson(
                "/api/work-orders/" + ownReportedForeignOrderId + "/acceptance",
                acceptanceBody("passed", null, null), operatorToken, "acc-scope-0002", Map.of());
        assertThat(ownReportedAcceptance.statusCode()).isEqualTo(200);
        assertThat(json(ownReportedAcceptance).get("status")).isEqualTo("pending_close");

        long workshop2OrderId = seedPendingAcceptanceOrder(
                803L, "WO-20261217-0803", EQUIPMENT_W2, "vibration", "A",
                supervisorId, technicianId, 13L);
        seedEndedCycleAndRecord(workshop2OrderId, 13L);
        HttpResponse<String> workshop2Acceptance = postJson(
                "/api/work-orders/" + workshop2OrderId + "/acceptance",
                acceptanceBody("passed", null, null), operator2Token, "acc-scope-0003", Map.of());
        assertThat(workshop2Acceptance.statusCode()).isEqualTo(200);

        // Idempotency on the first pending_acceptance order.
        String key = "acc-idem-0001";
        HttpResponse<String> first = postJson(acceptancePath, validBody, operatorToken, key,
                Map.of("X-Trace-Id", "trace-acc-0001"));
        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(first.headers().firstValue("Idempotent-Replay")).isEmpty();
        Map<String, Object> firstBody = json(first);
        long acceptanceRecordId = ((Number) firstBody.get("acceptance_record_id")).longValue();
        assertThat(firstBody.get("status")).isEqualTo("pending_close");
        AcceptanceRecordRecord saved = repairRepository.findAcceptanceRecordByCycle(cycleId).orElseThrow();
        assertThat(saved.id()).isEqualTo(acceptanceRecordId);
        assertThat(saved.result()).isEqualTo("passed");
        assertThat(saved.comment()).isEqualTo("验收通过");
        assertThat(saved.reworkReason()).isNull();
        assertThat(repairRepository.allAcceptanceRecords()).hasSize(3);
        IdempotencyRecord idempotencyRecord = idempotencyStore.allRecords().stream()
                .filter(record -> record.endpoint().equals("POST /api/work-orders/{id}/acceptance"))
                .filter(record -> record.idempotencyKey().equals(key))
                .findFirst().orElseThrow();
        assertThat(idempotencyRecord.actorId()).isEqualTo(operatorId);
        assertThat(idempotencyRecord.responseStatus()).isEqualTo(200);
        assertThat(idempotencyRecord.requestHash()).isEqualTo(
                HashService.requestHash("POST", acceptancePath, null, validBody));

        HttpResponse<String> replay = postJson(acceptancePath,
                "{\"comment\":\"验收通过\",\"result\":\"passed\"}", operatorToken, key, Map.of());
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(replay)).isEqualTo(firstBody);
        assertThat(repairRepository.allAcceptanceRecords()).hasSize(3);
        assertThat(auditsWithAction("work_order.acceptance_passed")).hasSize(3);

        HttpResponse<String> typeErrorReplay = postJson(acceptancePath,
                "{\"result\":\"passed\",\"comment\":3.0}", operatorToken, key, Map.of());
        assertThat(typeErrorReplay.statusCode()).isEqualTo(400);
        assertThat(json(typeErrorReplay).get("code")).isEqualTo("VALIDATION_ERROR");
        HttpResponse<String> unknownFieldReplay = postJson(acceptancePath,
                "{\"result\":\"passed\",\"comment\":\"验收通过\",\"extra\":3.0}",
                operatorToken, key, Map.of());
        assertThat(unknownFieldReplay.statusCode()).isEqualTo(400);
        assertThat(json(unknownFieldReplay).get("code")).isEqualTo("VALIDATION_ERROR");
        assertThat(repairRepository.allAcceptanceRecords()).hasSize(3);
        assertThat(auditsWithAction("work_order.acceptance_passed")).hasSize(3);

        HttpResponse<String> conflict = postJson(acceptancePath,
                acceptanceBody("passed", "不同意见", null), operatorToken, key, Map.of());
        assertThat(conflict.statusCode()).isEqualTo(409);
        assertThat(json(conflict).get("code")).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");

        HttpResponse<String> secondAcceptance = postJson(acceptancePath, validBody, operatorToken,
                "acc-idem-0002", Map.of());
        assertThat(secondAcceptance.statusCode()).isEqualTo(409);
        assertThat(json(secondAcceptance).get("code")).isEqualTo("INVALID_TRANSITION");
        AuditEntry rejectedTransition = auditsWithAction("work_order.transition_rejected").getLast();
        assertThat(rejectedTransition.before()).containsEntry("status", "pending_close");
        assertThat(rejectedTransition.after())
                .containsEntry("attempted_action", "acceptance")
                .containsEntry("expected_from", "pending_acceptance")
                .containsEntry("to_status", null)
                .containsEntry("error_code", "INVALID_TRANSITION");
        assertThat(repairRepository.allAcceptanceRecords()).hasSize(3);
    }

    @Test
    void submitAcceptanceRequiresCompleteRecordAndOwnership() throws Exception {
        long workOrderId = createManualOrder(EQUIPMENT_C, "overheat", "提交验收", false, operatorToken);
        dispatchAndAccept(workOrderId);
        String submitPath = "/api/work-orders/" + workOrderId + "/submit-acceptance";
        HttpResponse<String> wrongState = postJson(submitPath, null, technicianToken,
                "submit-state-0001", Map.of());
        assertThat(wrongState.statusCode()).isEqualTo(409);
        assertThat(json(wrongState).get("code")).isEqualTo("INVALID_TRANSITION");
        AuditEntry wrongStateAudit = auditsWithAction("work_order.transition_rejected").getLast();
        assertThat(wrongStateAudit.before()).containsEntry("status", "accepted");
        assertThat(wrongStateAudit.after())
                .containsEntry("attempted_action", "submit_acceptance")
                .containsEntry("expected_from", "in_progress");

        assertThat(postJson("/api/work-orders/" + workOrderId + "/safety-confirmations",
                cConfirmBody(0, true, "已挂牌"), technicianToken,
                "submit-confirm-0001", Map.of()).statusCode()).isEqualTo(200);
        HttpResponse<String> started = postJson("/api/work-orders/" + workOrderId + "/start",
                startBody(1), technicianToken, "submit-start-0001", Map.of());
        assertThat(started.statusCode()).isEqualTo(200);
        long cycleId = ((Number) map(json(started).get("repair_cycle")).get("id")).longValue();
        assertThat(historyFor(workOrderId)).hasSize(4);

        clock.setInstant(T1);
        for (String forbiddenToken : List.of(operatorToken, supervisorToken, storekeeperToken)) {
            HttpResponse<String> forbidden = postJson(submitPath, null, forbiddenToken,
                    "submit-forbid-0001", Map.of());
            assertThat(forbidden.statusCode()).isEqualTo(403);
            assertThat(json(forbidden).get("code")).isEqualTo("FORBIDDEN");
        }
        HttpResponse<String> otherTechnician = postJson(submitPath, null, otherTechnicianToken,
                "submit-other-0001", Map.of());
        assertThat(otherTechnician.statusCode()).isEqualTo(404);
        assertThat(json(otherTechnician).get("code")).isEqualTo("NOT_FOUND");
        HttpResponse<String> missingOrder = postJson("/api/work-orders/99999/submit-acceptance",
                null, technicianToken, "submit-missing-0001", Map.of());
        assertThat(missingOrder.statusCode()).isEqualTo(404);
        HttpResponse<String> zeroId = postJson("/api/work-orders/0/submit-acceptance", null,
                technicianToken, "submit-zero-0001", Map.of());
        assertThat(zeroId.statusCode()).isEqualTo(400);
        HttpResponse<String> missingKey = postJson(submitPath, null, technicianToken, null, Map.of());
        assertThat(missingKey.statusCode()).isEqualTo(400);
        assertThat(json(missingKey).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        HttpResponse<String> invalidUtf8 = postBytes(submitPath,
                jsonWithInvalidUtf8Byte("{\"a\":\"", "\"}"), technicianToken,
                "submit-utf8-0001", Map.of());
        assertThat(invalidUtf8.statusCode()).isEqualTo(400);
        assertThat(json(invalidUtf8).get("code")).isEqualTo("VALIDATION_ERROR");

        HttpResponse<String> noRecord = postJson(submitPath, null, technicianToken,
                "submit-norecord-0001", Map.of());
        assertThat(noRecord.statusCode()).isEqualTo(409);
        assertThat(json(noRecord).get("code")).isEqualTo("INVALID_TRANSITION");
        assertThat(workOrderRepository.findLifecycleForUpdate(workOrderId).orElseThrow().status())
                .isEqualTo("in_progress");
        assertThat(repairRepository.findLatestCycle(workOrderId).orElseThrow().endedAt()).isNull();
        assertThat(repairRepository.findLatestCycle(workOrderId).orElseThrow().id()).isEqualTo(cycleId);
        assertThat(historyFor(workOrderId)).hasSize(4);
        assertThat(auditsWithAction("work_order.submitted_for_acceptance")).isEmpty();
        assertThat(auditsWithAction("work_order.transition_rejected")).hasSize(1);
        assertThat(idempotencyStore.allRecords()).noneMatch(record ->
                record.endpoint().equals("POST /api/work-orders/{id}/submit-acceptance"));

        assertThat(putJson("/api/work-orders/" + workOrderId + "/repair-record",
                repairRecordBody("原因", "措施", "结果", "1.00"), technicianToken,
                "submit-record-0001", Map.of()).statusCode()).isEqualTo(200);
        HttpResponse<String> submitted = postJson(submitPath, null, technicianToken,
                "submit-key-0001", Map.of("X-Trace-Id", "trace-submit-0001"));
        assertThat(submitted.statusCode()).isEqualTo(200);
        Map<String, Object> submittedBody = json(submitted);
        assertThat(submittedBody.get("status")).isEqualTo("pending_acceptance");
        assertThat(submittedBody.get("updated_at")).isEqualTo("2026-12-17T01:05:00Z");
        WorkOrderLifecycleState state =
                workOrderRepository.findLifecycleForUpdate(workOrderId).orElseThrow();
        assertThat(state.status()).isEqualTo("pending_acceptance");
        assertThat(state.submitAcceptanceAt()).isEqualTo(T1);
        assertThat(state.firstSubmittedAt()).isEqualTo(T1);
        assertThat(repairRepository.findLatestCycle(workOrderId).orElseThrow().endedAt())
                .isEqualTo(T1);
        AuditEntry audit = auditsWithAction("work_order.submitted_for_acceptance").getFirst();
        assertThat(audit.actorId()).isEqualTo(technicianId);
        assertThat(audit.before()).containsExactlyInAnyOrderEntriesOf(Map.of("status", "in_progress"));
        assertThat(audit.after()).containsEntry("repair_cycle_id", cycleId)
                .containsEntry("submit_acceptance_at", T1)
                .containsEntry("first_submitted_at", T1);
        assertThat(audit.traceId()).isEqualTo("trace-submit-0001");

        HttpResponse<String> replay = postJson(submitPath, null, technicianToken,
                "submit-key-0001", Map.of());
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(replay)).isEqualTo(submittedBody);
        assertThat(auditsWithAction("work_order.submitted_for_acceptance")).hasSize(1);
        HttpResponse<String> secondSubmit = postJson(submitPath, null, technicianToken,
                "submit-key-0002", Map.of());
        assertThat(secondSubmit.statusCode()).isEqualTo(409);
        assertThat(json(secondSubmit).get("code")).isEqualTo("INVALID_TRANSITION");
        assertThat(auditsWithAction("work_order.transition_rejected")).hasSize(2);
    }

    @Test
    void closeRejectsActiveOrPartiallyIssuedReservationsAndKeepsIssued() throws Exception {
        long partId = inventoryRepository.addSparePart("SP-OIL-001", "空压机油", "桶",
                new BigDecimal("10.00"), new BigDecimal("2.00"), "CNY", new BigDecimal("320.00"), T0, T0);
        long activeOrderId = seedPendingCloseOrder(901L, "WO-20261217-0901", EQUIPMENT_A, "overheat");
        long activeReservationId = inventoryRepository.insertReservation(
                activeOrderId, partId, new BigDecimal("1.00"), technicianId, T0, T0);
        assertThat(inventoryRepository.reserveQuantity(partId, new BigDecimal("1.00"), T0)).isEqualTo(1);

        HttpResponse<String> activeClose = postJson(
                "/api/work-orders/" + activeOrderId + "/close", null, supervisorToken,
                "close-active-0001", Map.of());
        assertThat(activeClose.statusCode()).isEqualTo(409);
        assertThat(json(activeClose).get("code")).isEqualTo("ACTIVE_RESERVATION_ON_CLOSE");
        assertThat(workOrderRepository.findLifecycleForUpdate(activeOrderId).orElseThrow().status())
                .isEqualTo("pending_close");
        assertThat(auditsWithAction("work_order.closed")).isEmpty();
        assertThat(idempotencyStore.allRecords()).noneMatch(
                record -> record.idempotencyKey().equals("close-active-0001"));

        // released reservation (no issued quantity) does not block close.
        inventoryRepository.setReservationProgress(activeReservationId,
                BigDecimal.ZERO, new BigDecimal("1.00"), BigDecimal.ZERO, "released", T0);
        assertThat(inventoryRepository.reduceReserved(partId, new BigDecimal("1.00"), T0)).isEqualTo(1);
        HttpResponse<String> releasedClose = postJson(
                "/api/work-orders/" + activeOrderId + "/close", null, supervisorToken,
                "close-released-0001", Map.of());
        assertThat(releasedClose.statusCode()).isEqualTo(200);
        assertThat(json(releasedClose).get("status")).isEqualTo("completed");

        // partially_issued blocks close; releasing remaining does not auto-return issued stock.
        long partialOrderId = seedPendingCloseOrder(902L, "WO-20261217-0902", EQUIPMENT_A, "noise");
        long partialReservationId = inventoryRepository.insertReservation(
                partialOrderId, partId, new BigDecimal("2.00"), technicianId, T0, T0);
        inventoryRepository.reserveQuantity(partId, new BigDecimal("2.00"), T0);
        inventoryRepository.setReservationProgress(partialReservationId,
                new BigDecimal("1.00"), BigDecimal.ZERO, BigDecimal.ZERO, "partially_issued", T0);
        inventoryRepository.setSparePartQuantities(partId,
                new BigDecimal("9.00"), new BigDecimal("1.00"), new BigDecimal("1.00"),
                BigDecimal.ZERO, T0);
        HttpResponse<String> partialClose = postJson(
                "/api/work-orders/" + partialOrderId + "/close", null, supervisorToken,
                "close-partial-0001", Map.of());
        assertThat(partialClose.statusCode()).isEqualTo(409);
        assertThat(json(partialClose).get("code")).isEqualTo("ACTIVE_RESERVATION_ON_CLOSE");
        inventoryRepository.setReservationProgress(partialReservationId,
                new BigDecimal("1.00"), new BigDecimal("1.00"), BigDecimal.ZERO, "released", T0);
        inventoryRepository.setSparePartQuantities(partId,
                new BigDecimal("9.00"), BigDecimal.ZERO, new BigDecimal("1.00"), BigDecimal.ZERO, T0);
        HttpResponse<String> partialReleasedClose = postJson(
                "/api/work-orders/" + partialOrderId + "/close", null, supervisorToken,
                "close-partial-0002", Map.of());
        assertThat(partialReleasedClose.statusCode()).isEqualTo(200);
        ReservationRecord releasedReservation =
                inventoryRepository.findReservationById(partialReservationId).orElseThrow();
        assertThat(releasedReservation.status()).isEqualTo("released");
        assertThat(releasedReservation.issuedQuantity()).isEqualByComparingTo("1.00");
        assertThat(releasedReservation.returnedQuantity()).isEqualByComparingTo("0.00");
        SparePartRecord partAfterPartial = inventoryRepository.findSparePartById(partId).orElseThrow();
        assertThat(partAfterPartial.onHandQuantity()).isEqualByComparingTo("9.00");
        assertThat(partAfterPartial.issuedQuantity()).isEqualByComparingTo("1.00");
        assertThat(partAfterPartial.returnedQuantity()).isEqualByComparingTo("0.00");
        assertThat(inventoryRepository.allMovements()).isEmpty();

        // issued reservation does not block close and is not returned automatically.
        long issuedOrderId = seedPendingCloseOrder(903L, "WO-20261217-0903", EQUIPMENT_A, "vibration");
        long issuedReservationId = inventoryRepository.insertReservation(
                issuedOrderId, partId, new BigDecimal("1.00"), technicianId, T0, T0);
        inventoryRepository.setReservationProgress(issuedReservationId,
                new BigDecimal("1.00"), BigDecimal.ZERO, BigDecimal.ZERO, "issued", T0);
        inventoryRepository.setSparePartQuantities(partId,
                new BigDecimal("8.00"), BigDecimal.ZERO, new BigDecimal("2.00"), BigDecimal.ZERO, T0);
        HttpResponse<String> issuedClose = postJson(
                "/api/work-orders/" + issuedOrderId + "/close", null, supervisorToken,
                "close-issued-0001", Map.of());
        assertThat(issuedClose.statusCode()).isEqualTo(200);
        ReservationRecord issuedReservation =
                inventoryRepository.findReservationById(issuedReservationId).orElseThrow();
        assertThat(issuedReservation.status()).isEqualTo("issued");
        assertThat(issuedReservation.issuedQuantity()).isEqualByComparingTo("1.00");
        assertThat(issuedReservation.returnedQuantity()).isEqualByComparingTo("0.00");
        SparePartRecord partAfterIssued = inventoryRepository.findSparePartById(partId).orElseThrow();
        assertThat(partAfterIssued.onHandQuantity()).isEqualByComparingTo("8.00");
        assertThat(partAfterIssued.issuedQuantity()).isEqualByComparingTo("2.00");
        assertThat(partAfterIssued.returnedQuantity()).isEqualByComparingTo("0.00");
        assertThat(inventoryRepository.allMovements()).isEmpty();

        // role checks on close
        for (String forbiddenToken : List.of(operatorToken, technicianToken, storekeeperToken)) {
            HttpResponse<String> forbidden = postJson(
                    "/api/work-orders/" + issuedOrderId + "/close", null, forbiddenToken,
                    "close-forbid-0001", Map.of());
            assertThat(forbidden.statusCode()).isEqualTo(403);
        }
        HttpResponse<String> missingOrder = postJson("/api/work-orders/99999/close", null,
                supervisorToken, "close-missing-0001", Map.of());
        assertThat(missingOrder.statusCode()).isEqualTo(404);
        HttpResponse<String> missingKey = postJson("/api/work-orders/" + issuedOrderId + "/close",
                null, supervisorToken, null, Map.of());
        assertThat(missingKey.statusCode()).isEqualTo(400);
        assertThat(json(missingKey).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
    }

    @Test
    void concurrentCloseOnlyOneSucceedsC12() throws Exception {
        long workOrderId = seedPendingCloseOrder(910L, "WO-20261217-0910", EQUIPMENT_A, "overheat");
        String closePath = "/api/work-orders/" + workOrderId + "/close";
        int concurrency = 10;
        ExecutorService pool = Executors.newFixedThreadPool(concurrency);
        CountDownLatch ready = new CountDownLatch(concurrency);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Callable<HttpResponse<String>>> tasks = new ArrayList<>();
            for (int i = 0; i < concurrency; i++) {
                String key = "c12-close-" + String.format("%04d", i);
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
            assertThat(workOrderRepository.findLifecycleForUpdate(workOrderId).orElseThrow().status())
                    .isEqualTo("completed");
            assertThat(auditsWithAction("work_order.closed")).hasSize(1);
            long completedHistory = historyFor(workOrderId).stream()
                    .filter(entry -> "completed".equals(entry.toStatus()))
                    .count();
            assertThat(completedHistory).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void auditTruncatesLongAcceptanceText() throws Exception {
        long workOrderId = seedPendingAcceptanceOrder(
                920L, "WO-20261217-0920", EQUIPMENT_A, "overheat", "A", operatorId, technicianId, 21L);
        seedEndedCycleAndRecord(workOrderId, 21L);
        String longComment = "😀".repeat(600);
        String longReason = "测".repeat(600);
        HttpResponse<String> rejected = postJson(
                "/api/work-orders/" + workOrderId + "/acceptance",
                acceptanceBody("rejected", longComment, longReason), operatorToken,
                "acc-long-0001", Map.of());
        assertThat(rejected.statusCode()).isEqualTo(200);
        AuditEntry audit = auditsWithAction("work_order.acceptance_rejected").getFirst();
        String auditComment = (String) audit.after().get("comment");
        String auditReason = (String) audit.after().get("rework_reason");
        assertThat(auditComment.codePointCount(0, auditComment.length())).isEqualTo(500);
        assertThat(auditComment).isEqualTo("😀".repeat(500));
        assertThat(auditReason.codePointCount(0, auditReason.length())).isEqualTo(500);
        assertThat(auditReason).isEqualTo("测".repeat(500));
        assertThat(audit.after().get("truncated_fields"))
                .isEqualTo(List.of("comment", "rework_reason"));
        AcceptanceRecordRecord stored = repairRepository
                .findAcceptanceRecordByCycle(repairRepository.findLatestCycle(workOrderId).orElseThrow().id())
                .orElseThrow();
        assertThat(stored.comment()).isEqualTo(longComment);
        assertThat(stored.reworkReason()).isEqualTo(longReason);
    }

    @Test
    void acceptancePassedWithoutLinkedActiveDowntimeLeavesEquipmentStatusAndUpdatedAtUnchanged()
            throws Exception {
        Instant pinned = T0.minusSeconds(300);
        List<EquipmentAcceptanceCase> cases = List.of(
                new EquipmentAcceptanceCase(EQUIPMENT_A, "running", true, operatorToken, "overheat"),
                new EquipmentAcceptanceCase(EQUIPMENT_B, "down", false, operatorToken, "noise"),
                new EquipmentAcceptanceCase(EQUIPMENT_C, "maintenance", true, operatorToken, "noise"),
                new EquipmentAcceptanceCase(EQUIPMENT_W2, "retired", true, operator2Token, "noise"));
        long cycleId = 300L;
        for (int index = 0; index < cases.size(); index++) {
            EquipmentAcceptanceCase item = cases.get(index);
            catalogRepository.updateEquipmentStatus(item.equipmentId(), item.status(), pinned);
            if (item.withUnlinkedDowntime()) {
                long downtimeId = downtimeRepository.create(new DowntimeRepository.NewDowntime(
                        item.equipmentId(), T0.minusSeconds(60), "其他工单停机",
                        "manual_report", "active", T0));
                downtimeRepository.linkWorkOrder(downtimeId, 9999L, "primary", T0);
            }
            long workOrderId = seedPendingAcceptanceOrder(
                    2000L + index, "WO-20261217-" + String.format("%04d", 2000 + index),
                    item.equipmentId(), item.faultTypeCode(), "A", operatorId, technicianId, cycleId);
            seedEndedCycleAndRecord(workOrderId, cycleId);
            HttpResponse<String> passed = postJson(
                    "/api/work-orders/" + workOrderId + "/acceptance",
                    acceptanceBody("passed", "未关联停机验收通过", null),
                    item.operatorToken(), nextKey("unlinked-acceptance"), Map.of());
            assertThat(passed.statusCode()).as(item.status()).isEqualTo(200);
            var equipment = catalogRepository.findEquipmentById(item.equipmentId()).orElseThrow();
            assertThat(equipment.status()).as(item.status()).isEqualTo(item.status());
            assertThat(equipment.updatedAt()).as(item.status()).isEqualTo(pinned);
            if (item.withUnlinkedDowntime()) {
                assertThat(downtimeRepository.downtimes().stream()
                        .filter(downtime -> downtime.equipmentId() == item.equipmentId()))
                        .isNotEmpty()
                        .allSatisfy(downtime -> assertThat(downtime.status()).isEqualTo("active"));
            }
            cycleId++;
        }
    }

    private record EquipmentAcceptanceCase(long equipmentId, String status,
                                           boolean withUnlinkedDowntime, String operatorToken,
                                           String faultTypeCode) {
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

    private HttpResponse<String> postMultipart(String path, String bearerToken,
                                               String idempotencyKey) throws Exception {
        String boundary = "----EquipOpsBoundary";
        String body = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"a.jpg\"\r\n"
                + "Content-Type: image/jpeg\r\n\r\n"
                + "fake-image-bytes\r\n"
                + "--" + boundary + "--\r\n";
        HttpRequest.Builder builder = HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + path))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .header("Idempotency-Key", idempotencyKey);
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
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

    private List<StatusHistoryEntry> historyFor(long workOrderId) {
        return workOrderRepository.statusHistory().stream()
                .filter(entry -> entry.workOrderId() == workOrderId)
                .toList();
    }

    private List<AuditEntry> auditsWithAction(String action) {
        return auditRecorder.entries().stream()
                .filter(entry -> entry.action().equals(action))
                .toList();
    }

    private EquipmentRecord equipment(long id, String assetCode, String name, String criticality,
                                      String workshop) {
        return new EquipmentRecord(
                id, assetCode, name, "air_compressor", workshop, "动力站房", criticality,
                "running", LocalDate.of(2024, 1, 15), T0, T0);
    }

    private String token(long userId, String username, Role role, String workshop) {
        return jwtTokenService.issue(userId, username, role.code(), workshop).value();
    }

    @Test
    void submitAcceptanceRejectsNonEmptyBodiesForNewAndCompletedKeysBeforeClaim() throws Exception {
        long workOrderId = createManualOrder(EQUIPMENT_C, "overheat", "提交验收无请求体",
                false, operatorToken);
        dispatchAndAccept(workOrderId);
        confirmAndRelease(workOrderId, true);
        assertThat(postJson("/api/work-orders/" + workOrderId + "/start", startBody(1),
                technicianToken, "submit-body-start", Map.of()).statusCode()).isEqualTo(200);
        assertThat(putJson("/api/work-orders/" + workOrderId + "/repair-record",
                repairRecordBody("原因", "措施", "结果", "1.00"), technicianToken,
                "submit-body-record", Map.of()).statusCode()).isEqualTo(200);
        String path = "/api/work-orders/" + workOrderId + "/submit-acceptance";
        List<String> invalidBodies = List.of(
                "{",
                "{\"a\":1,\"a\":2}",
                "{\"foo\":\"bar\"}",
                "   ");

        int claimsBefore = idempotencyStore.claimCalls();
        int sequence = 0;
        for (String invalidBody : invalidBodies) {
            HttpResponse<String> response = postJson(path, invalidBody, technicianToken,
                    "submit-body-new-" + (++sequence), Map.of());
            assertThat(response.statusCode()).as(invalidBody).isEqualTo(400);
            assertThat(json(response).get("code")).as(invalidBody).isEqualTo("VALIDATION_ERROR");
        }
        assertThat(idempotencyStore.claimCalls()).isEqualTo(claimsBefore);
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> record.idempotencyKey().startsWith("submit-body-new-"));
        assertThat(workOrderRepository.findLifecycleForUpdate(workOrderId).orElseThrow().status())
                .isEqualTo("in_progress");
        assertThat(repairRepository.findLatestCycle(workOrderId).orElseThrow().endedAt()).isNull();
        assertThat(auditsWithAction("work_order.submitted_for_acceptance")).isEmpty();

        HttpResponse<String> submitted = postJson(path, null, technicianToken,
                "submit-body-success", Map.of());
        assertThat(submitted.statusCode()).isEqualTo(200);
        IdempotencyRecord completed = idempotencyStore.allRecords().stream()
                .filter(record -> "submit-body-success".equals(record.idempotencyKey()))
                .findFirst().orElseThrow();
        int claimsAfterSuccess = idempotencyStore.claimCalls();
        int auditsAfterSuccess = auditsWithAction("work_order.submitted_for_acceptance").size();
        for (String invalidBody : invalidBodies) {
            HttpResponse<String> response = postJson(path, invalidBody, technicianToken,
                    "submit-body-success", Map.of());
            assertThat(response.statusCode()).as(invalidBody).isEqualTo(400);
            assertThat(json(response).get("code")).as(invalidBody).isEqualTo("VALIDATION_ERROR");
        }
        assertThat(idempotencyStore.claimCalls()).isEqualTo(claimsAfterSuccess);
        assertThat(idempotencyStore.allRecords().stream()
                .filter(record -> "submit-body-success".equals(record.idempotencyKey()))
                .findFirst().orElseThrow()).isEqualTo(completed);
        assertThat(workOrderRepository.findLifecycleForUpdate(workOrderId).orElseThrow().status())
                .isEqualTo("pending_acceptance");
        assertThat(repairRepository.findLatestCycle(workOrderId).orElseThrow().endedAt())
                .isEqualTo(T0);
        assertThat(auditsWithAction("work_order.submitted_for_acceptance"))
                .hasSize(auditsAfterSuccess);
    }

    @Test
    void closeRejectsNonEmptyBodiesForNewAndCompletedKeysBeforeClaim() throws Exception {
        long workOrderId = seedPendingCloseOrder(
                810L, "WO-20261217-0810", EQUIPMENT_A, "overheat");
        String path = "/api/work-orders/" + workOrderId + "/close";
        List<String> invalidBodies = List.of(
                "{",
                "{\"a\":1,\"a\":2}",
                "{\"foo\":\"bar\"}",
                "   ");

        int claimsBefore = idempotencyStore.claimCalls();
        int sequence = 0;
        for (String invalidBody : invalidBodies) {
            HttpResponse<String> response = postJson(path, invalidBody, supervisorToken,
                    "close-body-new-" + (++sequence), Map.of());
            assertThat(response.statusCode()).as(invalidBody).isEqualTo(400);
            assertThat(json(response).get("code")).as(invalidBody).isEqualTo("VALIDATION_ERROR");
        }
        assertThat(idempotencyStore.claimCalls()).isEqualTo(claimsBefore);
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> record.idempotencyKey().startsWith("close-body-new-"));
        assertThat(workOrderRepository.findLifecycleForUpdate(workOrderId).orElseThrow().status())
                .isEqualTo("pending_close");
        assertThat(auditsWithAction("work_order.closed")).isEmpty();

        HttpResponse<String> closed = postJson(path, null, supervisorToken,
                "close-body-success", Map.of());
        assertThat(closed.statusCode()).isEqualTo(200);
        IdempotencyRecord completed = idempotencyStore.allRecords().stream()
                .filter(record -> "close-body-success".equals(record.idempotencyKey()))
                .findFirst().orElseThrow();
        int claimsAfterSuccess = idempotencyStore.claimCalls();
        int auditsAfterSuccess = auditsWithAction("work_order.closed").size();
        for (String invalidBody : invalidBodies) {
            HttpResponse<String> response = postJson(path, invalidBody, supervisorToken,
                    "close-body-success", Map.of());
            assertThat(response.statusCode()).as(invalidBody).isEqualTo(400);
            assertThat(json(response).get("code")).as(invalidBody).isEqualTo("VALIDATION_ERROR");
        }
        assertThat(idempotencyStore.claimCalls()).isEqualTo(claimsAfterSuccess);
        assertThat(idempotencyStore.allRecords().stream()
                .filter(record -> "close-body-success".equals(record.idempotencyKey()))
                .findFirst().orElseThrow()).isEqualTo(completed);
        assertThat(workOrderRepository.findLifecycleForUpdate(workOrderId).orElseThrow().status())
                .isEqualTo("completed");
        assertThat(auditsWithAction("work_order.closed")).hasSize(auditsAfterSuccess);
    }

    private void dispatchAndAccept(long workOrderId) throws Exception {
        HttpResponse<String> dispatch = postJson("/api/work-orders/" + workOrderId + "/dispatch",
                "{\"technician_id\":" + technicianId + "}", supervisorToken, nextKey("setup-dispatch"), Map.of());
        assertThat(dispatch.statusCode()).isEqualTo(200);
        HttpResponse<String> accept = postJson("/api/work-orders/" + workOrderId + "/accept",
                null, technicianToken, nextKey("setup-accept"), Map.of());
        assertThat(accept.statusCode()).isEqualTo(200);
    }

    private void confirmAndRelease(long workOrderId, boolean simplified) throws Exception {
        HttpResponse<String> confirm = postJson(
                "/api/work-orders/" + workOrderId + "/safety-confirmations",
                simplified ? cConfirmBody(0, true, "已挂牌") : fullConfirmBody(0, fullSatisfiedChecks()),
                technicianToken, nextKey("setup-confirm"), Map.of());
        assertThat(confirm.statusCode()).isEqualTo(200);
        if (!simplified) {
            HttpResponse<String> review = postJson(
                    "/api/work-orders/" + workOrderId + "/safety-permits/review",
                    reviewBody(1, List.of(
                            decision("shutdown_window", "approve", null),
                            decision("emergency_work_escalation", "approve", null))),
                    supervisorToken, nextKey("setup-review"), Map.of());
            assertThat(review.statusCode()).isEqualTo(200);
        }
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

    private String repairRecordBody(String cause, String measures, String testResult, String laborHours) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("cause", cause);
        body.put("measures", measures);
        body.put("test_result", testResult);
        body.put("labor_hours", laborHours);
        return jsonMapper.writeValueAsString(body);
    }

    private String startBody(int expectedPermitVersion) {
        return "{\"expected_permit_version\":" + expectedPermitVersion + "}";
    }

    private String reserveBody(long partId, String quantity) {
        return "{\"part_id\":" + partId + ",\"quantity\":\"" + quantity + "\"}";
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

    private String nextKey(String prefix) {
        return prefix + "-" + String.format("%04d", keySequence.incrementAndGet());
    }

    private long createManualOrder(long equipmentId, String faultTypeCode, String description,
                                   boolean downtime, String reporterToken) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("equipment_id", equipmentId);
        body.put("fault_type_code", faultTypeCode);
        body.put("description", description);
        body.put("is_downtime", downtime);
        HttpResponse<String> response = postJson("/api/work-orders",
                jsonMapper.writeValueAsString(body), reporterToken, nextKey("create"), Map.of());
        assertThat(response.statusCode()).isEqualTo(201);
        return ((Number) json(response).get("work_order_id")).longValue();
    }

    private long preparePendingAcceptanceOrder(long equipmentId, String faultTypeCode,
                                               boolean downtime)
            throws Exception {
        long workOrderId = createManualOrder(equipmentId, faultTypeCode, "验收场景", downtime, operatorToken);
        if (downtime) {
            syncActiveDowntimeToCatalog(equipmentId, workOrderId);
        }
        dispatchAndAccept(workOrderId);
        boolean isC = equipmentId == EQUIPMENT_C;
        confirmAndRelease(workOrderId, isC);
        int permitVersion = isC ? 1 : 2;
        HttpResponse<String> started = postJson("/api/work-orders/" + workOrderId + "/start",
                startBody(permitVersion), technicianToken, nextKey("prep-start"), Map.of());
        assertThat(started.statusCode()).isEqualTo(200);
        assertThat(putJson("/api/work-orders/" + workOrderId + "/repair-record",
                repairRecordBody("原因", "措施", "结果", "1.00"), technicianToken,
                nextKey("prep-record"), Map.of()).statusCode()).isEqualTo(200);
        clock.setInstant(T1);
        HttpResponse<String> submitted = postJson(
                "/api/work-orders/" + workOrderId + "/submit-acceptance", null, technicianToken,
                nextKey("prep-submit"), Map.of());
        assertThat(submitted.statusCode()).isEqualTo(200);
        return workOrderId;
    }

    private void syncActiveDowntimeToCatalog(long equipmentId, long workOrderId) {
        DowntimeRecord active = downtimeRepository.downtimes().stream()
                .filter(d -> d.equipmentId() == equipmentId && "active".equals(d.status()))
                .findFirst().orElseThrow();
        catalogRepository.addActiveDowntime(equipmentId,
                new ActiveDowntimeRecord(active.id(), active.startedAt(), active.reason(), "active"));
        catalogRepository.linkActiveDowntimeWorkOrder(equipmentId, workOrderId);
    }

    private long seedPendingAcceptanceOrder(long id, String orderNo, long equipmentId, String faultTypeCode,
                                            String slaClass, Long reporterId, long technicianId,
                                            long cycleId) {
        workOrderRepository.seedExistingOrder(new WorkOrderRecord(
                id, orderNo, equipmentId, "air_compressor", slaClass, "manual_report",
                faultTypeCode, null, "urgent", "pending_acceptance", "验收种子工单",
                "种子", false, reporterId, T0));
        workOrderRepository.seedActionState(
                id, technicianId, supervisorId, T0, T0, T0, T0);
        workOrderRepository.insertInitialStatusHistory(id, "pending_acceptance", technicianId, T0);
        return id;
    }

    private void seedEndedCycleAndRecord(long workOrderId, long cycleId) {
        repairRepository.seedCycle(cycleId, workOrderId, 1, T0, T0.plusSeconds(60),
                0L, false, T0);
        repairRepository.insertRepairRecord(workOrderId, cycleId, "原因", "措施", "结果",
                new BigDecimal("1.00"), technicianId, T0, T0, T0);
    }

    private long seedPendingCloseOrder(long id, String orderNo, long equipmentId, String faultTypeCode) {
        workOrderRepository.seedExistingOrder(new WorkOrderRecord(
                id, orderNo, equipmentId, "air_compressor", "A", "manual_report",
                faultTypeCode, null, "urgent", "pending_close", "关单种子工单",
                "种子", false, operatorId, T0));
        workOrderRepository.seedActionState(id, technicianId, supervisorId, T0, T0, T0, T0);
        workOrderRepository.insertInitialStatusHistory(id, "pending_close", operatorId, T0);
        return id;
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
