package com.equipops.repair.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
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

import com.equipops.catalog.CatalogRepository.ActiveDowntimeRecord;
import com.equipops.catalog.CatalogRepository.EquipmentRecord;
import com.equipops.catalog.CatalogRepository.FaultTypeDetailRecord;
import com.equipops.repair.RepairRepository.RepairCycleRecord;
import com.equipops.shared.audit.AuditEntry;
import com.equipops.shared.canonical.HashService;
import com.equipops.shared.idempotency.IdempotencyRecord;
import com.equipops.shared.security.JwtTokenService;
import com.equipops.shared.security.Role;
import com.equipops.testsupport.InMemoryCatalogRepository;
import com.equipops.testsupport.InMemoryDowntimeRepository;
import com.equipops.testsupport.InMemoryIdempotencyStore;
import com.equipops.testsupport.InMemoryIntakeRepository;
import com.equipops.testsupport.InMemoryPermitRepository;
import com.equipops.testsupport.InMemoryRepairRepository;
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
                "JWT_SECRET=test-repair-jwt-secret-at-least-32-bytes-long"
        })
@Import(WorkOrderProgressHttpIntegrationTest.TestConfig.class)
class WorkOrderProgressHttpIntegrationTest {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");
    private static final Instant T0_PLUS_5M = T0.plus(Duration.ofMinutes(5));
    private static final long EQUIPMENT_A = 100L;
    private static final long EQUIPMENT_C = 200L;
    private static final long EQUIPMENT_B = 300L;
    private static final List<String> FULL_BLOCKING = List.of(
            "loto", "energy_isolation", "technician_qualified",
            "work_instruction_approved", "key_equipment_permit");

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
        permitRepository.clear();
        repairRepository.clear();
        auditRecorder.clear();
        idempotencyStore.clear();
        transactionRunner.clear();

        operatorId = userRepository.addUser(
                "operator1", "演示操作工", "DemoPass123", Role.OPERATOR, "workshop_1", true);
        technicianId = userRepository.addUser(
                "technician1", "演示维修工", "DemoPass123", Role.TECHNICIAN, "workshop_1", true);
        otherTechnicianId = userRepository.addUser(
                "technician2", "另一维修工", "DemoPass123", Role.TECHNICIAN, "workshop_1", true);
        supervisorId = userRepository.addUser(
                "supervisor1", "演示维修主管", "DemoPass123", Role.SUPERVISOR, null, true);
        storekeeperId = userRepository.addUser(
                "storekeeper1", "演示备件员", "DemoPass123", Role.STOREKEEPER, null, true);
        operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        otherTechnicianToken = token(otherTechnicianId, "technician2", Role.TECHNICIAN, "workshop_1");
        supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        storekeeperToken = token(storekeeperId, "storekeeper1", Role.STOREKEEPER, null);

        catalogRepository.addEquipment(equipment(EQUIPMENT_A, "CP-01-001", "1号空压机", "A"));
        catalogRepository.addEquipment(equipment(EQUIPMENT_C, "CP-01-002", "2号空压机", "C"));
        catalogRepository.addEquipment(equipment(EQUIPMENT_B, "CP-01-003", "3号空压机", "B"));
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
    void startAcceptedOrderCreatesCycleMaintenanceHistoryAuditAndIdempotency() throws Exception {
        long workOrderId = prepareAcceptedOrder(EQUIPMENT_A, "overheat", "设备高温",
                true, true, 0);
        catalogRepository.addActiveDowntime(EQUIPMENT_A,
                new ActiveDowntimeRecord(1L, T0, "排气温度高", "active"));
        catalogRepository.linkActiveDowntimeWorkOrder(EQUIPMENT_A, workOrderId);
        String startPath = "/api/work-orders/" + workOrderId + "/start";
        String startBody = startBody(2);

        HttpResponse<String> unauthorized = postJson(startPath, startBody, null, "start-unauth-0001", Map.of());
        assertThat(unauthorized.statusCode()).isEqualTo(401);
        for (String nonTechnician : List.of(operatorToken, supervisorToken, storekeeperToken)) {
            HttpResponse<String> forbidden = postJson(startPath, startBody, nonTechnician, "start-forbid-0001", Map.of());
            assertThat(forbidden.statusCode()).isEqualTo(403);
            assertThat(json(forbidden).get("code")).isEqualTo("FORBIDDEN");
        }
        HttpResponse<String> otherTechnician = postJson(startPath, startBody, otherTechnicianToken,
                "start-other-0001", Map.of());
        assertThat(otherTechnician.statusCode()).isEqualTo(404);
        assertThat(json(otherTechnician).get("code")).isEqualTo("NOT_FOUND");
        HttpResponse<String> missingOrder = postJson("/api/work-orders/99999/start", startBody,
                technicianToken, "start-missing-0001", Map.of());
        assertThat(missingOrder.statusCode()).isEqualTo(404);
        HttpResponse<String> zeroId = postJson("/api/work-orders/0/start", startBody,
                technicianToken, "start-zero-0001", Map.of());
        assertThat(zeroId.statusCode()).isEqualTo(400);
        HttpResponse<String> badPath = postJson("/api/work-orders/abc/start", startBody,
                technicianToken, "start-abc-0001", Map.of());
        assertThat(badPath.statusCode()).isEqualTo(400);

        List<String> invalidBodies = List.of(
                "{}",
                "{\"expected_permit_version\":-1}",
                "{\"expected_permit_version\":\"abc\"}",
                "{\"expected_permit_version\":2.75}",
                "{\"expected_permit_version\":2.0}",
                "{\"expected_permit_version\":\"2\"}",
                "{\"expected_permit_version\":true}",
                "{\"expected_permit_version\":null}",
                "{\"expected_permit_version\":2147483648}",
                "{\"expected_permit_version\":2,\"extra\":true}",
                "{");
        for (String invalidBody : invalidBodies) {
            HttpResponse<String> invalid = postJson(startPath, invalidBody, technicianToken,
                    "start-valid-0001", Map.of());
            assertThat(invalid.statusCode()).as(invalidBody).isEqualTo(400);
            assertThat(json(invalid).get("code")).as(invalidBody).isEqualTo("VALIDATION_ERROR");
        }
        HttpResponse<String> missingBody = postJson(startPath, null, technicianToken,
                "start-valid-0002", Map.of());
        assertThat(missingBody.statusCode()).isEqualTo(400);
        assertThat(json(missingBody).get("code")).isEqualTo("VALIDATION_ERROR");
        HttpResponse<String> missingKey = postJson(startPath, startBody, technicianToken, null, Map.of());
        assertThat(missingKey.statusCode()).isEqualTo(400);
        assertThat(json(missingKey).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        assertThat(workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow().status())
                .isEqualTo("accepted");
        assertThat(repairRepository.allCycles()).isEmpty();
        assertThat(historyFor(workOrderId)).hasSize(3);
        assertThat(auditsWithAction("work_order.started")).isEmpty();
        assertThat(auditsWithAction("work_order.start_rejected")).isEmpty();
        assertThat(auditsWithAction("work_order.transition_rejected")).isEmpty();
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> record.endpoint().equals("POST /api/work-orders/{id}/start"));

        HttpResponse<String> staleVersion = postJson(startPath, startBody(1), technicianToken,
                "start-key-0002", Map.of());
        assertThat(staleVersion.statusCode()).isEqualTo(409);
        assertThat(json(staleVersion).get("code")).isEqualTo("PERMIT_VERSION_CONFLICT");
        assertThat(workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow().status())
                .isEqualTo("accepted");
        assertThat(repairRepository.allCycles()).isEmpty();
        assertThat(historyFor(workOrderId)).hasSize(3);
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> record.idempotencyKey().equals("start-key-0002"));
        List<AuditEntry> staleRejectedAudits = startRejectedAuditsFor(workOrderId);
        assertThat(staleRejectedAudits).hasSize(1);
        assertStartRejected(staleRejectedAudits.getFirst(), workOrderId, "accepted",
                "PERMIT_VERSION_CONFLICT", 1, 2, "RELEASE");

        HttpResponse<String> started = postJson(startPath, startBody, technicianToken,
                "start-key-0001", Map.of("X-Trace-Id", "trace-start-0001"));
        assertThat(started.statusCode()).isEqualTo(200);
        assertThat(started.headers().firstValue("Idempotent-Replay")).isEmpty();
        Map<String, Object> startedBody = json(started);
        assertThat(startedBody.keySet()).containsExactlyInAnyOrder(
                "work_order_id", "order_no", "status", "updated_at", "repair_cycle");
        assertThat(((Number) startedBody.get("work_order_id")).longValue()).isEqualTo(workOrderId);
        assertThat(startedBody.get("order_no")).isEqualTo("WO-20261217-0001");
        assertThat(startedBody.get("status")).isEqualTo("in_progress");
        assertThat(startedBody.get("updated_at")).isEqualTo("2026-12-17T01:00:00Z");
        Map<String, Object> cycle = map(startedBody.get("repair_cycle"));
        long cycleId = ((Number) cycle.get("id")).longValue();
        assertThat(cycle.keySet()).containsExactlyInAnyOrder(
                "id", "work_order_id", "cycle_no", "started_at", "ended_at",
                "pause_seconds", "is_rework", "created_at", "repair_record");
        assertThat(((Number) cycle.get("work_order_id")).longValue()).isEqualTo(workOrderId);
        assertThat(((Number) cycle.get("cycle_no")).intValue()).isEqualTo(1);
        assertThat(cycle.get("started_at")).isEqualTo("2026-12-17T01:00:00Z");
        assertThat(cycle.get("ended_at")).isNull();
        assertThat(((Number) cycle.get("pause_seconds")).longValue()).isZero();
        assertThat(cycle.get("is_rework")).isEqualTo(false);
        assertThat(cycle.get("created_at")).isEqualTo("2026-12-17T01:00:00Z");
        assertThat(cycle.get("repair_record")).isNull();

        WorkOrderActionState state = workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow();
        assertThat(state.status()).isEqualTo("in_progress");
        assertThat(state.startRepairAt()).isEqualTo(T0);
        assertThat(state.acceptedAt()).isEqualTo(T0);
        assertThat(state.updatedAt()).isEqualTo(T0);
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_A).orElseThrow().status())
                .isEqualTo("maintenance");
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_A).orElseThrow().updatedAt()).isEqualTo(T0);
        List<StatusHistoryEntry> history = historyFor(workOrderId);
        assertThat(history).hasSize(4);
        assertThat(history.stream().map(StatusHistoryEntry::toStatus).toList())
                .containsExactly("pending_dispatch", "assigned", "accepted", "in_progress");
        assertThat(history.get(2).leftAt()).isEqualTo(T0);
        assertThat(history.get(3)).isEqualTo(new StatusHistoryEntry(
                workOrderId, "accepted", "in_progress", technicianId, T0, null));

        List<AuditEntry> startAudits = auditsWithAction("work_order.started");
        assertThat(startAudits).hasSize(1);
        AuditEntry startAudit = startAudits.getFirst();
        assertThat(startAudit.actorId()).isEqualTo(technicianId);
        assertThat(startAudit.actorRole()).isEqualTo("technician");
        assertThat(startAudit.objectType()).isEqualTo("work_order");
        assertThat(startAudit.objectId()).isEqualTo(workOrderId);
        assertThat(startAudit.before()).containsEntry("status", "accepted");
        assertThat(startAudit.after().keySet()).containsExactlyInAnyOrder(
                "status", "repair_cycle_id", "cycle_no", "is_rework",
                "permit_version", "start_repair_at");
        assertThat(startAudit.after())
                .containsEntry("status", "in_progress")
                .containsEntry("repair_cycle_id", cycleId)
                .containsEntry("cycle_no", 1)
                .containsEntry("is_rework", false)
                .containsEntry("permit_version", 2)
                .containsEntry("start_repair_at", T0);
        assertThat(startAudit.traceId()).isEqualTo("trace-start-0001");
        assertThat(startAudit.ip()).isNotBlank();
        assertThat(startAudit.createdAt()).isEqualTo(T0);

        IdempotencyRecord startRecord = idempotencyStore.allRecords().stream()
                .filter(record -> record.endpoint().equals("POST /api/work-orders/{id}/start"))
                .findFirst().orElseThrow();
        assertThat(startRecord.actorId()).isEqualTo(technicianId);
        assertThat(startRecord.idempotencyKey()).isEqualTo("start-key-0001");
        assertThat(startRecord.responseStatus()).isEqualTo(200);
        assertThat(startRecord.requestHash()).isEqualTo(HashService.requestHash(
                "POST", startPath, null, startBody));

        String reorderedBody = "{\"expected_permit_version\" : 2}";
        HttpResponse<String> replay = postJson(startPath, reorderedBody, technicianToken,
                "start-key-0001", Map.of());
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(replay)).isEqualTo(startedBody);
        assertThat(repairRepository.allCycles()).hasSize(1);
        assertThat(auditsWithAction("work_order.started")).hasSize(1);

        HttpResponse<String> conflict = postJson(startPath, startBody(1), technicianToken,
                "start-key-0001", Map.of());
        assertThat(conflict.statusCode()).isEqualTo(409);
        assertThat(json(conflict).get("code")).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");

        HttpResponse<String> secondStart = postJson(startPath, startBody, technicianToken,
                "start-key-0003", Map.of());
        assertThat(secondStart.statusCode()).isEqualTo(409);
        assertThat(json(secondStart).get("code")).isEqualTo("INVALID_TRANSITION");
        assertThat(repairRepository.allCycles()).hasSize(1);
        List<AuditEntry> rejectedAudits = auditsWithAction("work_order.transition_rejected");
        assertThat(rejectedAudits).hasSize(1);
        assertThat(rejectedAudits.getFirst().before()).containsEntry("status", "in_progress");
        assertThat(rejectedAudits.getFirst().after())
                .containsEntry("attempted_action", "start")
                .containsEntry("expected_from", "accepted/returned")
                .containsEntry("to_status", null)
                .containsEntry("error_code", "INVALID_TRANSITION");
        assertThat(startRejectedAuditsFor(workOrderId)).hasSize(1);
        assertThat(auditsWithAction("work_order.started")).hasSize(1);
    }

    @Test
    void returnedOrderStartsReworkCycleAndPermitGatesAreEnforced() throws Exception {
        Instant earlier = Instant.parse("2026-12-16T23:00:00Z");
        long returnedOrderId = 700L;
        workOrderRepository.seedExistingOrder(new WorkOrderRecord(
                returnedOrderId, "WO-20261216-0700", EQUIPMENT_A, "air_compressor", "A",
                "manual_report", "overheat", null, "urgent", "returned",
                "CP-01-001 排气温度高", "返工工单", false, operatorId, earlier));
        workOrderRepository.seedActionState(
                returnedOrderId, technicianId, supervisorId, earlier, earlier, earlier, earlier);
        repairRepository.seedCycle(1L, returnedOrderId, 1, earlier, earlier.plusSeconds(600),
                0L, false, earlier);

        String confirmPath = "/api/work-orders/" + returnedOrderId + "/safety-confirmations";
        String reviewPath = "/api/work-orders/" + returnedOrderId + "/safety-permits/review";
        assertThat(postJson(confirmPath, fullConfirmBody(0, fullSatisfiedChecks()), technicianToken,
                "rework-confirm-0001", Map.of()).statusCode()).isEqualTo(200);
        assertThat(postJson(reviewPath, reviewBody(1, List.of(
                        decision("shutdown_window", "approve", null),
                        decision("emergency_work_escalation", "approve", null))),
                supervisorToken, "rework-review-0001", Map.of()).statusCode()).isEqualTo(200);

        String startPath = "/api/work-orders/" + returnedOrderId + "/start";
        HttpResponse<String> started = postJson(startPath, startBody(2), technicianToken,
                "rework-start-0001", Map.of());
        assertThat(started.statusCode()).isEqualTo(200);
        Map<String, Object> cycle = map(json(started).get("repair_cycle"));
        assertThat(((Number) cycle.get("cycle_no")).intValue()).isEqualTo(2);
        assertThat(cycle.get("is_rework")).isEqualTo(true);
        assertThat(cycle.get("started_at")).isEqualTo("2026-12-17T01:00:00Z");
        assertThat(((Number) cycle.get("pause_seconds")).longValue()).isZero();
        assertThat(cycle.get("ended_at")).isNull();
        WorkOrderActionState state = workOrderRepository.findByIdForUpdate(returnedOrderId).orElseThrow();
        assertThat(state.status()).isEqualTo("in_progress");
        assertThat(state.startRepairAt()).isEqualTo(T0);
        assertThat(repairRepository.allCycles()).hasSize(2);
        AuditEntry startAudit = auditsWithAction("work_order.started").getFirst();
        assertThat(startAudit.before()).containsEntry("status", "returned");
        assertThat(startAudit.after())
                .containsEntry("cycle_no", 2)
                .containsEntry("is_rework", true)
                .containsEntry("permit_version", 2);
        assertThat(historyFor(returnedOrderId)).containsExactly(
                new StatusHistoryEntry(returnedOrderId, "returned", "in_progress", technicianId, T0, null));

        long noPermitOrderId = prepareAcceptedOrder(EQUIPMENT_B, "noise", "无许可",
                false, false, 0);
        String noPermitStart = "/api/work-orders/" + noPermitOrderId + "/start";
        HttpResponse<String> zeroVersionStart = postJson(noPermitStart, startBody(0), technicianToken,
                "gate-zero-0001", Map.of());
        assertThat(zeroVersionStart.statusCode()).isEqualTo(409);
        assertThat(json(zeroVersionStart).get("code")).isEqualTo("SAFETY_PERMIT_NOT_RELEASED");
        assertThat(workOrderRepository.findByIdForUpdate(noPermitOrderId).orElseThrow().status())
                .isEqualTo("accepted");
        assertThat(cyclesFor(noPermitOrderId)).isEmpty();
        assertThat(historyFor(noPermitOrderId)).hasSize(3);
        List<AuditEntry> noPermitAudits = startRejectedAuditsFor(noPermitOrderId);
        assertThat(noPermitAudits).hasSize(1);
        assertStartRejected(noPermitAudits.getFirst(), noPermitOrderId, "accepted",
                "SAFETY_PERMIT_NOT_RELEASED", 0, 0, null);

        HttpResponse<String> mismatchNoPermit = postJson(noPermitStart, startBody(1), technicianToken,
                "gate-mismatch-0001", Map.of());
        assertThat(mismatchNoPermit.statusCode()).isEqualTo(409);
        assertThat(json(mismatchNoPermit).get("code")).isEqualTo("PERMIT_VERSION_CONFLICT");
        assertThat(workOrderRepository.findByIdForUpdate(noPermitOrderId).orElseThrow().status())
                .isEqualTo("accepted");
        assertThat(cyclesFor(noPermitOrderId)).isEmpty();
        assertThat(historyFor(noPermitOrderId)).hasSize(3);
        noPermitAudits = startRejectedAuditsFor(noPermitOrderId);
        assertThat(noPermitAudits).hasSize(2);
        assertStartRejected(noPermitAudits.get(1), noPermitOrderId, "accepted",
                "PERMIT_VERSION_CONFLICT", 1, 0, null);
        assertThat(repairRepository.allCycles()).hasSize(2);

        long cOrderId = prepareAcceptedOrder(EQUIPMENT_C, "overheat", "C 类", false, false, 0);
        String cConfirm = "/api/work-orders/" + cOrderId + "/safety-confirmations";
        String cStart = "/api/work-orders/" + cOrderId + "/start";
        assertThat(postJson(cConfirm, cConfirmBody(0, false, "未挂牌"), technicianToken,
                "gate-c-0001", Map.of()).statusCode()).isEqualTo(200);
        HttpResponse<String> holdStart = postJson(cStart, startBody(1), technicianToken,
                "gate-c-0002", Map.of());
        assertThat(holdStart.statusCode()).isEqualTo(409);
        assertThat(json(holdStart).get("code")).isEqualTo("SAFETY_PERMIT_NOT_RELEASED");
        assertThat(workOrderRepository.findByIdForUpdate(cOrderId).orElseThrow().status())
                .isEqualTo("accepted");
        assertThat(cyclesFor(cOrderId)).isEmpty();
        assertThat(historyFor(cOrderId)).hasSize(3);
        List<AuditEntry> holdRejectedAudits = startRejectedAuditsFor(cOrderId);
        assertThat(holdRejectedAudits).hasSize(1);
        assertStartRejected(holdRejectedAudits.getFirst(), cOrderId, "accepted",
                "SAFETY_PERMIT_NOT_RELEASED", 1, 1, "HOLD");

        long cOrder2 = prepareAcceptedOrder(EQUIPMENT_C, "noise", "C 类放行", false, false, 0);
        String cConfirm2 = "/api/work-orders/" + cOrder2 + "/safety-confirmations";
        String cStart2 = "/api/work-orders/" + cOrder2 + "/start";
        assertThat(postJson(cConfirm2, cConfirmBody(0, true, "已挂牌"), technicianToken,
                "gate-c2-0001", Map.of()).statusCode()).isEqualTo(200);
        assertThat(postJson(cConfirm2, cConfirmBody(1, false, "重新未挂牌"), technicianToken,
                "gate-c2-0002", Map.of()).statusCode()).isEqualTo(200);
        HttpResponse<String> staleAfterPermitChange = postJson(cStart2, startBody(1), technicianToken,
                "gate-c2-0003", Map.of());
        assertThat(staleAfterPermitChange.statusCode()).isEqualTo(409);
        assertThat(json(staleAfterPermitChange).get("code")).isEqualTo("PERMIT_VERSION_CONFLICT");
        assertThat(workOrderRepository.findByIdForUpdate(cOrder2).orElseThrow().status())
                .isEqualTo("accepted");
        assertThat(cyclesFor(cOrder2)).isEmpty();
        assertThat(historyFor(cOrder2)).hasSize(3);
        List<AuditEntry> cOrder2Audits = startRejectedAuditsFor(cOrder2);
        assertThat(cOrder2Audits).hasSize(1);
        assertStartRejected(cOrder2Audits.getFirst(), cOrder2, "accepted",
                "PERMIT_VERSION_CONFLICT", 1, 2, "HOLD");
        HttpResponse<String> notReleasedCurrent = postJson(cStart2, startBody(2), technicianToken,
                "gate-c2-0004", Map.of());
        assertThat(notReleasedCurrent.statusCode()).isEqualTo(409);
        assertThat(json(notReleasedCurrent).get("code")).isEqualTo("SAFETY_PERMIT_NOT_RELEASED");
        assertThat(workOrderRepository.findByIdForUpdate(cOrder2).orElseThrow().status())
                .isEqualTo("accepted");
        assertThat(cyclesFor(cOrder2)).isEmpty();
        assertThat(historyFor(cOrder2)).hasSize(3);
        cOrder2Audits = startRejectedAuditsFor(cOrder2);
        assertThat(cOrder2Audits).hasSize(2);
        assertStartRejected(cOrder2Audits.get(1), cOrder2, "accepted",
                "SAFETY_PERMIT_NOT_RELEASED", 2, 2, "HOLD");
        assertThat(postJson(cConfirm2, cConfirmBody(2, true, "再次挂牌"), technicianToken,
                "gate-c2-0005", Map.of()).statusCode()).isEqualTo(200);
        HttpResponse<String> cStarted = postJson(cStart2, startBody(3), technicianToken,
                "gate-c2-0006", Map.of());
        assertThat(cStarted.statusCode()).isEqualTo(200);
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_C).orElseThrow().status())
                .isEqualTo("running");
        assertThat(cyclesFor(cOrder2)).hasSize(1);
        assertThat(startRejectedAuditsFor(cOrder2)).hasSize(2);

        long approvalOrderId = prepareAcceptedOrder(EQUIPMENT_B, "vibration", "审批拒绝",
                false, false, 0);
        String approvalConfirm = "/api/work-orders/" + approvalOrderId + "/safety-confirmations";
        String approvalReview = "/api/work-orders/" + approvalOrderId + "/safety-permits/review";
        String approvalStart = "/api/work-orders/" + approvalOrderId + "/start";
        assertThat(postJson(approvalConfirm, fullConfirmBody(0, fullSatisfiedChecks()), technicianToken,
                "gate-approval-0001", Map.of()).statusCode()).isEqualTo(200);
        assertThat(postJson(approvalReview, reviewBody(1, List.of(
                        decision("shutdown_window", "reject", "不同意停机"),
                        decision("emergency_work_escalation", "approve", null))),
                supervisorToken, "gate-approval-0002", Map.of()).statusCode()).isEqualTo(200);
        HttpResponse<String> approvalStartResponse = postJson(approvalStart, startBody(2),
                technicianToken, "gate-approval-0003", Map.of());
        assertThat(approvalStartResponse.statusCode()).isEqualTo(409);
        assertThat(json(approvalStartResponse).get("code")).isEqualTo("SAFETY_PERMIT_NOT_RELEASED");
        assertThat(workOrderRepository.findByIdForUpdate(approvalOrderId).orElseThrow().status())
                .isEqualTo("accepted");
        assertThat(cyclesFor(approvalOrderId)).isEmpty();
        assertThat(historyFor(approvalOrderId)).hasSize(3);
        List<AuditEntry> approvalRejectedAudits = startRejectedAuditsFor(approvalOrderId);
        assertThat(approvalRejectedAudits).hasSize(1);
        assertStartRejected(approvalRejectedAudits.getFirst(), approvalOrderId, "accepted",
                "SAFETY_PERMIT_NOT_RELEASED", 2, 2, "APPROVAL_REQUIRED");

        long assignedOrderId = 710L;
        workOrderRepository.seedExistingOrder(new WorkOrderRecord(
                assignedOrderId, "WO-20261217-0710", EQUIPMENT_B, "air_compressor", "B",
                "manual_report", "overheat", null, "high", "assigned",
                "CP-01-003 排气温度高", "已派单工单", false, operatorId, T0));
        workOrderRepository.seedActionState(
                assignedOrderId, technicianId, supervisorId, T0, null, T0);
        HttpResponse<String> assignedStart = postJson("/api/work-orders/" + assignedOrderId + "/start",
                startBody(0), technicianToken, "gate-assigned-0001", Map.of());
        assertThat(assignedStart.statusCode()).isEqualTo(409);
        assertThat(json(assignedStart).get("code")).isEqualTo("INVALID_TRANSITION");
        AuditEntry lastRejected = auditsWithAction("work_order.transition_rejected").getLast();
        assertThat(lastRejected.before()).containsEntry("status", "assigned");
        assertThat(lastRejected.after()).containsEntry("attempted_action", "start");
    }

    @Test
    void repairRecordUpsertValidationAuditTruncationAndIdempotency() throws Exception {
        long workOrderId = prepareAcceptedOrder(EQUIPMENT_A, "overheat", "设备高温",
                false, true, 2);
        assertThat(postJson("/api/work-orders/" + workOrderId + "/start", startBody(2),
                technicianToken, "record-start-0001", Map.of()).statusCode()).isEqualTo(200);
        String recordPath = "/api/work-orders/" + workOrderId + "/repair-record";
        String firstBody = repairRecordBody("电机过热", "更换轴承并润滑", "运行30分钟温度正常", "1.50");

        HttpResponse<String> unauthorized = putJson(recordPath, firstBody, null, "record-unauth-0001", Map.of());
        assertThat(unauthorized.statusCode()).isEqualTo(401);
        for (String nonTechnician : List.of(operatorToken, supervisorToken, storekeeperToken)) {
            HttpResponse<String> forbidden = putJson(recordPath, firstBody, nonTechnician,
                    "record-forbid-0001", Map.of());
            assertThat(forbidden.statusCode()).isEqualTo(403);
        }
        HttpResponse<String> otherTechnician = putJson(recordPath, firstBody, otherTechnicianToken,
                "record-other-0001", Map.of());
        assertThat(otherTechnician.statusCode()).isEqualTo(404);
        HttpResponse<String> missingOrder = putJson("/api/work-orders/99999/repair-record", firstBody,
                technicianToken, "record-missing-0001", Map.of());
        assertThat(missingOrder.statusCode()).isEqualTo(404);
        HttpResponse<String> zeroId = putJson("/api/work-orders/0/repair-record", firstBody,
                technicianToken, "record-zero-0001", Map.of());
        assertThat(zeroId.statusCode()).isEqualTo(400);
        HttpResponse<String> missingKey = putJson(recordPath, firstBody, technicianToken, null, Map.of());
        assertThat(missingKey.statusCode()).isEqualTo(400);
        assertThat(json(missingKey).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");

        List<String> invalidBodies = List.of(
                "{}",
                repairRecordBody("", "措施", "结果", "1.00"),
                repairRecordBody("   ", "措施", "结果", "1.00"),
                repairRecordBody("原因", null, "结果", "1.00"),
                repairRecordBody("原因", "措施", "", "1.00"),
                "{\"cause\":123,\"measures\":\"措施\",\"test_result\":\"结果\",\"labor_hours\":\"1.00\"}",
                "{\"cause\":true,\"measures\":\"措施\",\"test_result\":\"结果\",\"labor_hours\":\"1.00\"}",
                "{\"cause\":\"原因\",\"measures\":123,\"test_result\":\"结果\",\"labor_hours\":\"1.00\"}",
                "{\"cause\":\"原因\",\"measures\":\"措施\",\"test_result\":null,\"labor_hours\":\"1.00\"}",
                "{\"cause\":\"原因\",\"measures\":\"措施\",\"test_result\":false,\"labor_hours\":\"1.00\"}",
                "{\"cause\":\"原因\",\"measures\":\"措施\",\"test_result\":\"结果\"}",
                "{\"measures\":\"措施\",\"test_result\":\"结果\",\"labor_hours\":\"1.00\"}",
                repairRecordBody("原因", "措施", "结果", "-1.00"),
                repairRecordBody("原因", "措施", "结果", "1.234"),
                repairRecordBody("原因", "措施", "结果", "10000.00"),
                repairRecordBody("原因", "措施", "结果", "1e2"),
                "{\"cause\":\"原因\",\"measures\":\"措施\",\"test_result\":\"结果\",\"labor_hours\":1.5}",
                "{\"cause\":\"原因\",\"measures\":\"措施\",\"test_result\":\"结果\",\"labor_hours\":\"1.50\",\"extra\":1}",
                repairRecordBody("😀".repeat(16384), "措施", "结果", "1.00"),
                repairRecordBody("中".repeat(21846), "措施", "结果", "1.00"),
                "{");
        int invalidIndex = 0;
        for (String invalidBody : invalidBodies) {
            HttpResponse<String> invalid = putJson(recordPath, invalidBody, technicianToken,
                    "record-valid-0001", Map.of());
            assertThat(invalid.statusCode()).as("invalid body #%d", invalidIndex).isEqualTo(400);
            assertThat(json(invalid).get("code")).as("invalid body #%d", invalidIndex)
                    .isEqualTo("VALIDATION_ERROR");
            invalidIndex++;
        }
        HttpResponse<String> missingBody = putJson(recordPath, null, technicianToken,
                "record-valid-0002", Map.of());
        assertThat(missingBody.statusCode()).isEqualTo(400);
        assertThat(repairRepository.allRepairRecords()).isEmpty();
        assertThat(repairRepository.allCycles()).hasSize(1);
        assertThat(historyFor(workOrderId)).hasSize(4);
        assertThat(workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow().status())
                .isEqualTo("in_progress");
        assertThat(auditsWithAction("work_order.repair_record_saved")).isEmpty();
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> record.endpoint().equals("PUT /api/work-orders/{id}/repair-record"));

        long acceptedOrderId = prepareAcceptedOrder(EQUIPMENT_C, "overheat", "已接单未开工",
                false, false, 0);
        HttpResponse<String> wrongState = putJson(
                "/api/work-orders/" + acceptedOrderId + "/repair-record", firstBody,
                technicianToken, "record-state-0001", Map.of());
        assertThat(wrongState.statusCode()).isEqualTo(409);
        assertThat(json(wrongState).get("code")).isEqualTo("INVALID_TRANSITION");
        AuditEntry stateRejected = auditsWithAction("work_order.transition_rejected").getLast();
        assertThat(stateRejected.before()).containsEntry("status", "accepted");
        assertThat(stateRejected.after())
                .containsEntry("attempted_action", "repair_record")
                .containsEntry("expected_from", "in_progress");
        assertThat(repairRepository.allRepairRecords()).isEmpty();

        HttpResponse<String> created = putJson(recordPath, firstBody, technicianToken,
                "record-key-0001", Map.of("X-Trace-Id", "trace-record-0001"));
        assertThat(created.statusCode()).isEqualTo(200);
        assertThat(created.headers().firstValue("Idempotent-Replay")).isEmpty();
        Map<String, Object> createdBody = json(created);
        assertThat(createdBody.keySet()).containsExactlyInAnyOrder(
                "work_order_id", "order_no", "status", "updated_at", "repair_record");
        assertThat(createdBody.get("status")).isEqualTo("in_progress");
        assertThat(createdBody.get("updated_at")).isEqualTo("2026-12-17T01:00:00Z");
        Map<String, Object> createdRecord = map(createdBody.get("repair_record"));
        long recordId = ((Number) createdRecord.get("id")).longValue();
        long cycleId = ((Number) createdRecord.get("repair_cycle_id")).longValue();
        assertThat(createdRecord.keySet()).containsExactlyInAnyOrder(
                "id", "work_order_id", "repair_cycle_id", "cause", "measures",
                "test_result", "labor_hours", "submitted_by", "submitted_at",
                "created_at", "updated_at");
        assertThat(((Number) createdRecord.get("work_order_id")).longValue()).isEqualTo(workOrderId);
        assertThat(createdRecord.get("cause")).isEqualTo("电机过热");
        assertThat(createdRecord.get("measures")).isEqualTo("更换轴承并润滑");
        assertThat(createdRecord.get("test_result")).isEqualTo("运行30分钟温度正常");
        assertThat(createdRecord.get("labor_hours")).isEqualTo("1.50");
        assertThat(((Number) createdRecord.get("submitted_by")).longValue()).isEqualTo(technicianId);
        assertThat(createdRecord.get("submitted_at")).isEqualTo("2026-12-17T01:00:00Z");
        assertThat(createdRecord.get("created_at")).isEqualTo("2026-12-17T01:00:00Z");
        assertThat(createdRecord.get("updated_at")).isEqualTo("2026-12-17T01:00:00Z");

        List<AuditEntry> recordAudits = auditsWithAction("work_order.repair_record_saved");
        assertThat(recordAudits).hasSize(1);
        AuditEntry firstAudit = recordAudits.getFirst();
        assertThat(firstAudit.actorId()).isEqualTo(technicianId);
        assertThat(firstAudit.actorRole()).isEqualTo("technician");
        assertThat(firstAudit.objectType()).isEqualTo("work_order");
        assertThat(firstAudit.objectId()).isEqualTo(workOrderId);
        assertThat(firstAudit.before()).isNull();
        assertThat(firstAudit.after().keySet()).containsExactlyInAnyOrder(
                "repair_record_id", "repair_cycle_id", "cycle_no", "cause",
                "measures", "test_result", "labor_hours");
        assertThat(firstAudit.after())
                .containsEntry("repair_record_id", recordId)
                .containsEntry("repair_cycle_id", cycleId)
                .containsEntry("cycle_no", 1)
                .containsEntry("cause", "电机过热")
                .containsEntry("measures", "更换轴承并润滑")
                .containsEntry("test_result", "运行30分钟温度正常")
                .containsEntry("labor_hours", new BigDecimal("1.50"));
        assertThat(firstAudit.traceId()).isEqualTo("trace-record-0001");
        assertThat(firstAudit.ip()).isNotBlank();
        assertThat(firstAudit.createdAt()).isEqualTo(T0);

        IdempotencyRecord record = idempotencyStore.allRecords().stream()
                .filter(candidate -> candidate.endpoint().equals("PUT /api/work-orders/{id}/repair-record"))
                .findFirst().orElseThrow();
        assertThat(record.actorId()).isEqualTo(technicianId);
        assertThat(record.idempotencyKey()).isEqualTo("record-key-0001");
        assertThat(record.responseStatus()).isEqualTo(200);
        assertThat(record.requestHash()).isEqualTo(HashService.requestHash(
                "PUT", recordPath, null, firstBody));

        String reordered = "{\"labor_hours\":\"1.50\",\"test_result\":\"运行30分钟温度正常\","
                + "\"measures\":\"更换轴承并润滑\",\"cause\":\"电机过热\"}";
        HttpResponse<String> replay = putJson(recordPath, reordered, technicianToken,
                "record-key-0001", Map.of());
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(replay)).isEqualTo(createdBody);
        assertThat(repairRepository.allRepairRecords()).hasSize(1);
        assertThat(auditsWithAction("work_order.repair_record_saved")).hasSize(1);

        HttpResponse<String> conflict = putJson(recordPath,
                repairRecordBody("不同原因", "更换轴承并润滑", "运行30分钟温度正常", "1.50"),
                technicianToken, "record-key-0001", Map.of());
        assertThat(conflict.statusCode()).isEqualTo(409);
        assertThat(json(conflict).get("code")).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");

        clock.setInstant(T0_PLUS_5M);
        HttpResponse<String> updated = putJson(recordPath,
                repairRecordBody("电机过热", "更换轴承、润滑并复测", "运行1小时温度正常", "2.25"),
                technicianToken, "record-key-0002", Map.of("X-Trace-Id", "trace-record-0002"));
        assertThat(updated.statusCode()).isEqualTo(200);
        Map<String, Object> updatedRecord = map(json(updated).get("repair_record"));
        assertThat(((Number) updatedRecord.get("id")).longValue()).isEqualTo(recordId);
        assertThat(updatedRecord.get("labor_hours")).isEqualTo("2.25");
        assertThat(updatedRecord.get("created_at")).isEqualTo("2026-12-17T01:00:00Z");
        assertThat(updatedRecord.get("submitted_at")).isEqualTo("2026-12-17T01:05:00Z");
        assertThat(updatedRecord.get("updated_at")).isEqualTo("2026-12-17T01:05:00Z");
        assertThat(repairRepository.allRepairRecords()).hasSize(1);
        List<AuditEntry> auditsAfterUpdate = auditsWithAction("work_order.repair_record_saved");
        assertThat(auditsAfterUpdate).hasSize(2);
        AuditEntry updateAudit = auditsAfterUpdate.get(1);
        assertThat(updateAudit.before().keySet()).containsExactlyInAnyOrder(
                "repair_record_id", "repair_cycle_id", "cycle_no", "cause",
                "measures", "test_result", "labor_hours");
        assertThat(updateAudit.before())
                .containsEntry("repair_record_id", recordId)
                .containsEntry("cycle_no", 1)
                .containsEntry("cause", "电机过热")
                .containsEntry("measures", "更换轴承并润滑")
                .containsEntry("test_result", "运行30分钟温度正常")
                .containsEntry("labor_hours", new BigDecimal("1.50"));
        assertThat(updateAudit.after())
                .containsEntry("repair_record_id", recordId)
                .containsEntry("measures", "更换轴承、润滑并复测")
                .containsEntry("test_result", "运行1小时温度正常")
                .containsEntry("labor_hours", new BigDecimal("2.25"));
        assertThat(updateAudit.createdAt()).isEqualTo(T0_PLUS_5M);

        String longCause = "😀".repeat(600);
        String longTestResult = "测".repeat(600);
        HttpResponse<String> longText = putJson(recordPath,
                repairRecordBody(longCause, "更换部件", longTestResult, "0.50"),
                technicianToken, "record-key-0003", Map.of());
        assertThat(longText.statusCode()).isEqualTo(200);
        Map<String, Object> longRecord = map(json(longText).get("repair_record"));
        assertThat(longRecord.get("cause")).isEqualTo(longCause);
        assertThat(longRecord.get("test_result")).isEqualTo(longTestResult);
        AuditEntry longAudit = auditsWithAction("work_order.repair_record_saved").getLast();
        String auditCause = (String) longAudit.after().get("cause");
        String auditTestResult = (String) longAudit.after().get("test_result");
        assertThat(auditCause.codePointCount(0, auditCause.length())).isEqualTo(500);
        assertThat(auditCause).isEqualTo("😀".repeat(500));
        assertThat(auditTestResult.codePointCount(0, auditTestResult.length())).isEqualTo(500);
        assertThat(auditTestResult).isEqualTo("测".repeat(500));
        assertThat(longAudit.after().get("measures")).isEqualTo("更换部件");
        assertThat(longAudit.after().get("truncated_fields"))
                .isEqualTo(List.of("cause", "test_result"));
        assertThat(repairRepository.allRepairRecords().getFirst().cause()).isEqualTo(longCause);
        assertThat(repairRepository.allRepairRecords().getFirst().testResult()).isEqualTo(longTestResult);

        HttpResponse<String> failedSave = putJson(recordPath,
                repairRecordBody("重试原因", "重试措施", "重试结果", "-1"),
                technicianToken, "record-retry-0001", Map.of());
        assertThat(failedSave.statusCode()).isEqualTo(400);
        assertThat(idempotencyStore.allRecords())
                .noneMatch(candidate -> candidate.idempotencyKey().equals("record-retry-0001"));
        HttpResponse<String> retriedSave = putJson(recordPath,
                repairRecordBody("重试原因", "重试措施", "重试结果", "1.00"),
                technicianToken, "record-retry-0001", Map.of());
        assertThat(retriedSave.statusCode()).isEqualTo(200);
    }

    @Test
    void maintenanceOnlyForActiveDowntimeLinkedToCurrentWorkOrder() throws Exception {
        long nonDowntimeOrderId = createManualOrder(EQUIPMENT_A, "noise", "不停机工单", false);
        long downtimeOrderId = createManualOrder(EQUIPMENT_A, "overheat", "停机工单", true);
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_A).orElseThrow().status())
                .isEqualTo("down");
        catalogRepository.addActiveDowntime(EQUIPMENT_A,
                new ActiveDowntimeRecord(1L, T0, "排气温度高", "active"));
        catalogRepository.linkActiveDowntimeWorkOrder(EQUIPMENT_A, downtimeOrderId);

        dispatchAndAccept(nonDowntimeOrderId);
        confirmAndRelease(nonDowntimeOrderId, false);
        HttpResponse<String> nonDowntimeStart = postJson(
                "/api/work-orders/" + nonDowntimeOrderId + "/start", startBody(2),
                technicianToken, "linked-start-0001", Map.of());
        assertThat(nonDowntimeStart.statusCode()).isEqualTo(200);
        assertThat(workOrderRepository.findByIdForUpdate(nonDowntimeOrderId).orElseThrow().status())
                .isEqualTo("in_progress");
        assertThat(cyclesFor(nonDowntimeOrderId)).hasSize(1);
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_A).orElseThrow().status())
                .isEqualTo("down");

        dispatchAndAccept(downtimeOrderId);
        confirmAndRelease(downtimeOrderId, false);
        HttpResponse<String> downtimeStart = postJson(
                "/api/work-orders/" + downtimeOrderId + "/start", startBody(2),
                technicianToken, "linked-start-0002", Map.of());
        assertThat(downtimeStart.statusCode()).isEqualTo(200);
        assertThat(workOrderRepository.findByIdForUpdate(downtimeOrderId).orElseThrow().status())
                .isEqualTo("in_progress");
        assertThat(cyclesFor(downtimeOrderId)).hasSize(1);
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_A).orElseThrow().status())
                .isEqualTo("maintenance");
    }

    private void dispatchAndAccept(long workOrderId) throws Exception {
        HttpResponse<String> dispatch = postJson("/api/work-orders/" + workOrderId + "/dispatch",
                "{\"technician_id\":" + technicianId + "}", supervisorToken,
                nextKey("linked-dispatch"), Map.of());
        assertThat(dispatch.statusCode()).isEqualTo(200);
        HttpResponse<String> accept = postJson("/api/work-orders/" + workOrderId + "/accept",
                null, technicianToken, nextKey("linked-accept"), Map.of());
        assertThat(accept.statusCode()).isEqualTo(200);
    }

    private void confirmAndRelease(long workOrderId, boolean simplified) throws Exception {
        HttpResponse<String> confirm = postJson(
                "/api/work-orders/" + workOrderId + "/safety-confirmations",
                simplified ? cConfirmBody(0, true, "已挂牌") : fullConfirmBody(0, fullSatisfiedChecks()),
                technicianToken, nextKey("linked-confirm"), Map.of());
        assertThat(confirm.statusCode()).isEqualTo(200);
        if (!simplified) {
            HttpResponse<String> review = postJson(
                    "/api/work-orders/" + workOrderId + "/safety-permits/review",
                    reviewBody(1, List.of(
                            decision("shutdown_window", "approve", null),
                            decision("emergency_work_escalation", "approve", null))),
                    supervisorToken, nextKey("linked-review"), Map.of());
            assertThat(review.statusCode()).isEqualTo(200);
        }
    }

    private List<RepairCycleRecord> cyclesFor(long workOrderId) {
        return repairRepository.allCycles().stream()
                .filter(cycle -> cycle.workOrderId() == workOrderId)
                .toList();
    }

    private List<AuditEntry> startRejectedAuditsFor(long workOrderId) {
        return auditsWithAction("work_order.start_rejected").stream()
                .filter(entry -> entry.objectId() != null && entry.objectId() == workOrderId)
                .toList();
    }

    private void assertStartRejected(AuditEntry audit, long workOrderId, String currentStatus,
                                     String errorCode, int expectedPermitVersion,
                                     int latestPermitVersion, String permitResult) {
        assertThat(audit.actorId()).isEqualTo(technicianId);
        assertThat(audit.actorRole()).isEqualTo("technician");
        assertThat(audit.objectType()).isEqualTo("work_order");
        assertThat(audit.objectId()).isEqualTo(workOrderId);
        assertThat(audit.before()).containsEntry("status", currentStatus);
        assertThat(audit.after().keySet()).containsExactlyInAnyOrder(
                "attempted_action", "expected_from", "to_status", "error_code",
                "expected_permit_version", "latest_permit_version", "permit_result");
        assertThat(audit.after())
                .containsEntry("attempted_action", "start")
                .containsEntry("expected_from", "accepted/returned")
                .containsEntry("to_status", null)
                .containsEntry("error_code", errorCode)
                .containsEntry("expected_permit_version", expectedPermitVersion)
                .containsEntry("latest_permit_version", latestPermitVersion)
                .containsEntry("permit_result", permitResult);
        assertThat(audit.ip()).isNotBlank();
        assertThat(audit.createdAt()).isEqualTo(T0);
    }

    private long prepareAcceptedOrder(long equipmentId, String faultTypeCode, String description,
                                      boolean downtime, boolean release, int expectedPermitVersion)
            throws Exception {
        long workOrderId = createManualOrder(equipmentId, faultTypeCode, description, downtime);
        HttpResponse<String> dispatch = postJson("/api/work-orders/" + workOrderId + "/dispatch",
                "{\"technician_id\":" + technicianId + "}", supervisorToken,
                nextKey("setup-dispatch"), Map.of());
        assertThat(dispatch.statusCode()).isEqualTo(200);
        HttpResponse<String> accept = postJson("/api/work-orders/" + workOrderId + "/accept",
                null, technicianToken, nextKey("setup-accept"), Map.of());
        assertThat(accept.statusCode()).isEqualTo(200);
        boolean isC = equipmentId == EQUIPMENT_C;
        if (release) {
            assertThat(postJson("/api/work-orders/" + workOrderId + "/safety-confirmations",
                    isC ? cConfirmBody(0, true, "已挂牌") : fullConfirmBody(0, fullSatisfiedChecks()),
                    technicianToken, nextKey("setup-confirm"), Map.of()).statusCode()).isEqualTo(200);
            HttpResponse<String> reviewed = postJson(
                    "/api/work-orders/" + workOrderId + "/safety-permits/review",
                    reviewBody(1, List.of(
                            decision("shutdown_window", "approve", null),
                            decision("emergency_work_escalation", "approve", null))),
                    supervisorToken, nextKey("setup-review"), Map.of());
            if (isC) {
                // C class confirm releases immediately; reviewing it is invalid, so release is version 1.
                assertThat(reviewed.statusCode()).isEqualTo(409);
            } else {
                assertThat(reviewed.statusCode()).isEqualTo(200);
            }
        }
        return workOrderId;
    }

    private long createManualOrder(long equipmentId, String faultTypeCode, String description,
                                   boolean downtime) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("equipment_id", equipmentId);
        body.put("fault_type_code", faultTypeCode);
        body.put("description", description);
        body.put("is_downtime", downtime);
        HttpResponse<String> response = postJson("/api/work-orders",
                jsonMapper.writeValueAsString(body), operatorToken, nextKey("setup-create"), Map.of());
        assertThat(response.statusCode()).isEqualTo(201);
        return ((Number) json(response).get("work_order_id")).longValue();
    }

    private String startBody(int expectedPermitVersion) {
        return "{\"expected_permit_version\":" + expectedPermitVersion + "}";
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

    private String nextKey(String prefix) {
        return prefix + "-" + String.format("%04d", keySequence.incrementAndGet());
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

    private EquipmentRecord equipment(long id, String assetCode, String name, String criticality) {
        return new EquipmentRecord(
                id, assetCode, name, "air_compressor", "workshop_1", "动力站房", criticality,
                "running", LocalDate.of(2024, 1, 15), T0, T0);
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
        InMemoryDowntimeRepository inMemoryDowntimeRepository() {
            return new InMemoryDowntimeRepository();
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
