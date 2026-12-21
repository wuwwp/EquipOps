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
import com.equipops.downtime.DowntimeRepository.DowntimeRecord;
import com.equipops.inventory.InventoryRepository.ReservationRecord;
import com.equipops.inventory.InventoryRepository.SparePartRecord;
import com.equipops.inventory.InventoryRepository.StockMovementRecord;
import com.equipops.repair.RepairRepository.PauseRecord;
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
import com.equipops.testsupport.InMemoryInventoryRepository;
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
        inventoryRepository.clear();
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
        HttpResponse<String> floatReplay = postJson(startPath,
                "{\"expected_permit_version\":2.0}", technicianToken, "start-key-0001", Map.of());
        assertThat(floatReplay.statusCode()).isEqualTo(400);
        assertThat(json(floatReplay).get("code")).isEqualTo("VALIDATION_ERROR");
        assertThat(repairRepository.allCycles()).hasSize(1);
        assertThat(auditsWithAction("work_order.started")).hasSize(1);

        HttpResponse<String> conflict = postJson(startPath, startBody(1), technicianToken,
                "start-key-0001", Map.of());
        assertThat(conflict.statusCode()).isEqualTo(409);
        assertThat(json(conflict).get("code")).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");

        HttpResponse<String> invalidStartUtf8 = postBytes(startPath,
                jsonWithInvalidUtf8Byte("{\"expected_permit_version\":\"", "\"}"),
                technicianToken, "start-key-0001", Map.of());
        assertThat(invalidStartUtf8.statusCode()).isEqualTo(400);
        assertThat(json(invalidStartUtf8).get("code")).isEqualTo("VALIDATION_ERROR");
        assertThat(repairRepository.allCycles()).hasSize(1);
        assertThat(startRejectedAuditsFor(workOrderId)).hasSize(1);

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
        workOrderRepository.insertInitialStatusHistory(returnedOrderId, "returned", null, earlier);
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
                new StatusHistoryEntry(returnedOrderId, null, "returned", null, earlier, T0),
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
        byte[] invalidRecordUtf8 = jsonWithInvalidUtf8Byte(
                "{\"cause\":\"电机", "\",\"measures\":\"更换轴承并润滑\","
                        + "\"test_result\":\"运行30分钟温度正常\",\"labor_hours\":\"1.50\"}");
        HttpResponse<String> invalidUtf8Record = putBytes(recordPath, invalidRecordUtf8,
                technicianToken, "record-utf8-0001", Map.of());
        assertThat(invalidUtf8Record.statusCode()).isEqualTo(400);
        assertThat(json(invalidUtf8Record).get("code")).isEqualTo("VALIDATION_ERROR");
        assertThat(repairRepository.allRepairRecords()).isEmpty();
        assertThat(auditsWithAction("work_order.repair_record_saved")).isEmpty();
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> record.endpoint().equals("PUT /api/work-orders/{id}/repair-record"));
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

    @Test
    void pauseValidatesRequestRolePermitAndWritesPauseRowSnapshotHistoryAudit() throws Exception {
        long workOrderId = prepareAcceptedOrder(EQUIPMENT_A, "overheat", "设备高温", false, true, 0);
        String pausePath = "/api/work-orders/" + workOrderId + "/pause";
        String pauseBody = "{\"reason\":\"waiting_parts\",\"note\":\"等待滤芯\"}";

        HttpResponse<String> unauthorized = postJson(pausePath, pauseBody, null, "pause-unauth-0001", Map.of());
        assertThat(unauthorized.statusCode()).isEqualTo(401);
        for (String nonAllowed : List.of(operatorToken, storekeeperToken)) {
            HttpResponse<String> forbidden = postJson(pausePath, pauseBody, nonAllowed,
                    "pause-forbid-0001", Map.of());
            assertThat(forbidden.statusCode()).isEqualTo(403);
            assertThat(json(forbidden).get("code")).isEqualTo("FORBIDDEN");
        }
        HttpResponse<String> otherTechnician = postJson(pausePath, pauseBody, otherTechnicianToken,
                "pause-other-0001", Map.of());
        assertThat(otherTechnician.statusCode()).isEqualTo(404);
        assertThat(json(otherTechnician).get("code")).isEqualTo("NOT_FOUND");
        HttpResponse<String> missingOrder = postJson("/api/work-orders/99999/pause", pauseBody,
                technicianToken, "pause-missing-0001", Map.of());
        assertThat(missingOrder.statusCode()).isEqualTo(404);
        HttpResponse<String> zeroId = postJson("/api/work-orders/0/pause", pauseBody,
                technicianToken, "pause-zero-0001", Map.of());
        assertThat(zeroId.statusCode()).isEqualTo(400);
        HttpResponse<String> badPath = postJson("/api/work-orders/abc/pause", pauseBody,
                technicianToken, "pause-abc-0001", Map.of());
        assertThat(badPath.statusCode()).isEqualTo(400);

        List<String> invalidBodies = List.of(
                "{}",
                "{\"reason\":\"other\"}",
                "{\"reason\":123}",
                "{\"reason\":null}",
                "{\"note\":\"x\"}",
                "{\"reason\":\"waiting_parts\",\"note\":123}",
                "{\"reason\":\"waiting_parts\",\"note\":true}",
                "{\"reason\":\"waiting_parts\",\"note\":\"" + "中".repeat(201) + "\"}",
                "{\"reason\":\"waiting_parts\",\"note\":\"" + "😀".repeat(201) + "\"}",
                "{\"reason\":\"waiting_parts\",\"extra\":true}",
                "{\"reason\":\"waiting_parts\",\"note\":null,\"extra\":1}",
                "[",
                "null");
        for (String invalidBody : invalidBodies) {
            HttpResponse<String> invalid = postJson(pausePath, invalidBody, technicianToken,
                    "pause-valid-0001", Map.of());
            assertThat(invalid.statusCode()).as(invalidBody).isEqualTo(400);
            assertThat(json(invalid).get("code")).as(invalidBody).isEqualTo("VALIDATION_ERROR");
        }
        HttpResponse<String> missingBody = postJson(pausePath, null, technicianToken,
                "pause-valid-0002", Map.of());
        assertThat(missingBody.statusCode()).isEqualTo(400);
        assertThat(json(missingBody).get("code")).isEqualTo("VALIDATION_ERROR");
        HttpResponse<String> missingKey = postJson(pausePath, pauseBody, technicianToken, null, Map.of());
        assertThat(missingKey.statusCode()).isEqualTo(400);
        assertThat(json(missingKey).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        assertThat(workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow().status())
                .isEqualTo("accepted");
        assertThat(pausesFor(workOrderId)).isEmpty();
        assertThat(historyFor(workOrderId)).hasSize(3);
        assertThat(auditsWithAction("work_order.paused")).isEmpty();
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> record.endpoint().equals("POST /api/work-orders/{id}/pause"));
        byte[] invalidPauseUtf8 = jsonWithInvalidUtf8Byte(
                "{\"reason\":\"waiting_parts\",\"note\":\"", "\"}");
        HttpResponse<String> invalidUtf8NoKey = postBytes(pausePath, invalidPauseUtf8,
                technicianToken, null, Map.of());
        assertThat(invalidUtf8NoKey.statusCode()).isEqualTo(400);
        assertThat(json(invalidUtf8NoKey).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        HttpResponse<String> invalidUtf8Pause = postBytes(pausePath, invalidPauseUtf8,
                technicianToken, "pause-utf8-0001", Map.of());
        assertThat(invalidUtf8Pause.statusCode()).isEqualTo(400);
        assertThat(json(invalidUtf8Pause).get("code")).isEqualTo("VALIDATION_ERROR");
        assertThat(workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow().status())
                .isEqualTo("accepted");
        assertThat(pausesFor(workOrderId)).isEmpty();
        assertThat(auditsWithAction("work_order.paused")).isEmpty();
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> record.endpoint().equals("POST /api/work-orders/{id}/pause"));

        long noPermitOrderId = prepareAcceptedOrder(EQUIPMENT_B, "noise", "无许可", false, false, 0);
        HttpResponse<String> noPermitPause = postJson("/api/work-orders/" + noPermitOrderId + "/pause",
                pauseBody, technicianToken, "pause-nopermit-0001", Map.of());
        assertThat(noPermitPause.statusCode()).isEqualTo(409);
        assertThat(json(noPermitPause).get("code")).isEqualTo("SAFETY_PERMIT_NOT_RELEASED");
        assertThat(workOrderRepository.findByIdForUpdate(noPermitOrderId).orElseThrow().status())
                .isEqualTo("accepted");
        assertThat(pausesFor(noPermitOrderId)).isEmpty();
        assertThat(historyFor(noPermitOrderId)).hasSize(3);
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> record.idempotencyKey().equals("pause-nopermit-0001"));

        long holdOrderId = prepareAcceptedOrder(EQUIPMENT_C, "noise", "C 类阻断", false, false, 0);
        assertThat(postJson("/api/work-orders/" + holdOrderId + "/safety-confirmations",
                cConfirmBody(0, false, "未挂牌"), technicianToken,
                "pause-hold-confirm-0001", Map.of()).statusCode()).isEqualTo(200);
        HttpResponse<String> holdPause = postJson("/api/work-orders/" + holdOrderId + "/pause",
                pauseBody, technicianToken, "pause-hold-0001", Map.of());
        assertThat(holdPause.statusCode()).isEqualTo(409);
        assertThat(json(holdPause).get("code")).isEqualTo("SAFETY_PERMIT_NOT_RELEASED");
        assertThat(workOrderRepository.findByIdForUpdate(holdOrderId).orElseThrow().status())
                .isEqualTo("accepted");
        assertThat(pausesFor(holdOrderId)).isEmpty();

        HttpResponse<String> paused = postJson(pausePath, pauseBody, technicianToken,
                "pause-key-0001", Map.of("X-Trace-Id", "trace-pause-0001"));
        assertThat(paused.statusCode()).isEqualTo(200);
        assertThat(paused.headers().firstValue("Idempotent-Replay")).isEmpty();
        Map<String, Object> pausedBody = json(paused);
        assertThat(pausedBody.keySet()).containsExactlyInAnyOrder(
                "work_order_id", "order_no", "status", "updated_at", "pause_id");
        assertThat(((Number) pausedBody.get("work_order_id")).longValue()).isEqualTo(workOrderId);
        assertThat(pausedBody.get("order_no")).isEqualTo("WO-20261217-0001");
        assertThat(pausedBody.get("status")).isEqualTo("paused");
        assertThat(pausedBody.get("updated_at")).isEqualTo("2026-12-17T01:00:00Z");
        long pauseId = ((Number) pausedBody.get("pause_id")).longValue();
        PauseRecord pauseRow = pausesFor(workOrderId).getFirst();
        assertThat(pauseRow.id()).isEqualTo(pauseId);
        assertThat(pauseRow.workOrderId()).isEqualTo(workOrderId);
        assertThat(pauseRow.pausedFromStatus()).isEqualTo("accepted");
        assertThat(pauseRow.reason()).isEqualTo("waiting_parts");
        assertThat(pauseRow.note()).isEqualTo("等待滤芯");
        assertThat(pauseRow.startedAt()).isEqualTo(T0);
        assertThat(pauseRow.endedAt()).isNull();
        assertThat(pauseRow.durationSeconds()).isNull();
        assertThat(pauseRow.createdAt()).isEqualTo(T0);

        WorkOrderActionState state = workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow();
        assertThat(state.status()).isEqualTo("paused");
        assertThat(state.pausedFromStatus()).isEqualTo("accepted");
        assertThat(state.pauseReason()).isEqualTo("waiting_parts");
        assertThat(state.pauseNote()).isEqualTo("等待滤芯");
        assertThat(state.pauseStartedAt()).isEqualTo(T0);
        assertThat(state.pauseEndedAt()).isNull();
        assertThat(state.startRepairAt()).isNull();
        assertThat(state.acceptedAt()).isEqualTo(T0);
        assertThat(state.updatedAt()).isEqualTo(T0);
        List<StatusHistoryEntry> history = historyFor(workOrderId);
        assertThat(history).hasSize(4);
        assertThat(history.stream().map(StatusHistoryEntry::toStatus).toList())
                .containsExactly("pending_dispatch", "assigned", "accepted", "paused");
        assertThat(history.get(2).leftAt()).isEqualTo(T0);
        assertThat(history.get(3)).isEqualTo(new StatusHistoryEntry(
                workOrderId, "accepted", "paused", technicianId, T0, null));

        List<AuditEntry> pauseAudits = auditsWithAction("work_order.paused");
        assertThat(pauseAudits).hasSize(1);
        AuditEntry pauseAudit = pauseAudits.getFirst();
        assertThat(pauseAudit.actorId()).isEqualTo(technicianId);
        assertThat(pauseAudit.actorRole()).isEqualTo("technician");
        assertThat(pauseAudit.objectType()).isEqualTo("work_order");
        assertThat(pauseAudit.objectId()).isEqualTo(workOrderId);
        assertThat(pauseAudit.before()).containsExactlyInAnyOrderEntriesOf(Map.of("status", "accepted"));
        assertThat(pauseAudit.after().keySet()).containsExactlyInAnyOrder(
                "status", "paused_from_status", "pause_reason", "pause_note",
                "pause_started_at", "pause_id");
        assertThat(pauseAudit.after())
                .containsEntry("status", "paused")
                .containsEntry("paused_from_status", "accepted")
                .containsEntry("pause_reason", "waiting_parts")
                .containsEntry("pause_note", "等待滤芯")
                .containsEntry("pause_started_at", T0)
                .containsEntry("pause_id", pauseId);
        assertThat(pauseAudit.traceId()).isEqualTo("trace-pause-0001");
        assertThat(pauseAudit.ip()).isNotBlank();
        assertThat(pauseAudit.createdAt()).isEqualTo(T0);

        IdempotencyRecord pauseRecord = idempotencyStore.allRecords().stream()
                .filter(record -> record.endpoint().equals("POST /api/work-orders/{id}/pause"))
                .findFirst().orElseThrow();
        assertThat(pauseRecord.actorId()).isEqualTo(technicianId);
        assertThat(pauseRecord.idempotencyKey()).isEqualTo("pause-key-0001");
        assertThat(pauseRecord.responseStatus()).isEqualTo(200);
        assertThat(pauseRecord.requestHash()).isEqualTo(
                HashService.requestHash("POST", pausePath, null, pauseBody));

        String reorderedBody = "{\"note\":\"等待滤芯\",\"reason\":\"waiting_parts\"}";
        HttpResponse<String> replay = postJson(pausePath, reorderedBody, technicianToken,
                "pause-key-0001", Map.of());
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(replay)).isEqualTo(pausedBody);
        assertThat(pausesFor(workOrderId)).hasSize(1);
        assertThat(auditsWithAction("work_order.paused")).hasSize(1);

        HttpResponse<String> conflict = postJson(pausePath,
                "{\"reason\":\"waiting_parts\",\"note\":\"不同\"}", technicianToken,
                "pause-key-0001", Map.of());
        assertThat(conflict.statusCode()).isEqualTo(409);
        assertThat(json(conflict).get("code")).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");

        HttpResponse<String> secondPause = postJson(pausePath, pauseBody, technicianToken,
                "pause-key-0002", Map.of());
        assertThat(secondPause.statusCode()).isEqualTo(409);
        assertThat(json(secondPause).get("code")).isEqualTo("INVALID_TRANSITION");
        assertThat(pausesFor(workOrderId)).hasSize(1);
        assertThat(auditsWithAction("work_order.paused")).hasSize(1);
        List<AuditEntry> rejectedAudits = auditsWithAction("work_order.transition_rejected");
        assertThat(rejectedAudits).hasSize(1);
        assertThat(rejectedAudits.getFirst().before()).containsEntry("status", "paused");
        assertThat(rejectedAudits.getFirst().after())
                .containsEntry("attempted_action", "pause")
                .containsEntry("expected_from", "accepted/in_progress")
                .containsEntry("to_status", null)
                .containsEntry("error_code", "INVALID_TRANSITION");

        long supervisorOrderId = prepareAcceptedOrder(EQUIPMENT_C, "vibration", "主管暂停", false, true, 0);
        HttpResponse<String> supervisorPaused = postJson(
                "/api/work-orders/" + supervisorOrderId + "/pause",
                "{\"reason\":\"waiting_parts\"}", supervisorToken,
                "pause-supervisor-0001", Map.of());
        assertThat(supervisorPaused.statusCode()).isEqualTo(200);
        assertThat(json(supervisorPaused).get("status")).isEqualTo("paused");
        AuditEntry supervisorAudit = auditsWithAction("work_order.paused").getLast();
        assertThat(supervisorAudit.actorId()).isEqualTo(supervisorId);
        assertThat(supervisorAudit.actorRole()).isEqualTo("supervisor");
        assertThat(supervisorAudit.after().keySet()).contains("pause_note");
        assertThat(supervisorAudit.after()).containsEntry("pause_note", null);
        PauseRecord supervisorPause = pausesFor(supervisorOrderId).getFirst();
        assertThat(supervisorPause.note()).isNull();
        assertThat(workOrderRepository.findByIdForUpdate(supervisorOrderId).orElseThrow().status())
                .isEqualTo("paused");

        long longNoteOrderId = prepareAcceptedOrder(EQUIPMENT_C, "overheat", "长备注", false, true, 0);
        Map<String, Object> longNoteBody = new LinkedHashMap<>();
        longNoteBody.put("reason", "waiting_parts");
        longNoteBody.put("note", "😀".repeat(200));
        HttpResponse<String> longNotePause = postJson(
                "/api/work-orders/" + longNoteOrderId + "/pause",
                jsonMapper.writeValueAsString(longNoteBody), technicianToken,
                "pause-longnote-0001", Map.of());
        assertThat(longNotePause.statusCode()).isEqualTo(200);
        assertThat(pausesFor(longNoteOrderId).getFirst().note()).isEqualTo("😀".repeat(200));
    }

    @Test
    void continueRepairFromAcceptedPausedCreatesFirstCycleWithGateChecks() throws Exception {
        long workOrderId = prepareAcceptedOrder(EQUIPMENT_A, "overheat", "等备件", false, true, 0);
        catalogRepository.addActiveDowntime(EQUIPMENT_A,
                new ActiveDowntimeRecord(1L, T0, "排气温度高", "active"));
        catalogRepository.linkActiveDowntimeWorkOrder(EQUIPMENT_A, workOrderId);
        long partId = inventoryRepository.addSparePart("SP-FILTER-001", "空气滤芯", "个",
                new BigDecimal("0.00"), new BigDecimal("2.00"), "CNY", new BigDecimal("15.00"), T0, T0);
        inventoryRepository.insertStockMovement(partId, workOrderId, null, "issue",
                new BigDecimal("1.00"), storekeeperId, null, T0.minusSeconds(60));
        assertThat(postJson("/api/work-orders/" + workOrderId + "/pause",
                "{\"reason\":\"waiting_parts\",\"note\":\"等滤芯\"}", technicianToken,
                "continue-setup-pause-0001", Map.of()).statusCode()).isEqualTo(200);
        String continuePath = "/api/work-orders/" + workOrderId + "/continue-repair";
        String continueBody = startBody(2);

        HttpResponse<String> unauthorized = postJson(continuePath, continueBody, null,
                "continue-unauth-0001", Map.of());
        assertThat(unauthorized.statusCode()).isEqualTo(401);
        for (String nonAllowed : List.of(operatorToken, storekeeperToken)) {
            HttpResponse<String> forbidden = postJson(continuePath, continueBody, nonAllowed,
                    "continue-forbid-0001", Map.of());
            assertThat(forbidden.statusCode()).isEqualTo(403);
            assertThat(json(forbidden).get("code")).isEqualTo("FORBIDDEN");
        }
        HttpResponse<String> otherTechnician = postJson(continuePath, continueBody, otherTechnicianToken,
                "continue-other-0001", Map.of());
        assertThat(otherTechnician.statusCode()).isEqualTo(404);
        assertThat(json(otherTechnician).get("code")).isEqualTo("NOT_FOUND");
        HttpResponse<String> missingOrder = postJson("/api/work-orders/99999/continue-repair",
                continueBody, technicianToken, "continue-missing-0001", Map.of());
        assertThat(missingOrder.statusCode()).isEqualTo(404);
        HttpResponse<String> zeroId = postJson("/api/work-orders/0/continue-repair",
                continueBody, technicianToken, "continue-zero-0001", Map.of());
        assertThat(zeroId.statusCode()).isEqualTo(400);
        HttpResponse<String> badPath = postJson("/api/work-orders/abc/continue-repair",
                continueBody, technicianToken, "continue-abc-0001", Map.of());
        assertThat(badPath.statusCode()).isEqualTo(400);

        List<String> invalidBodies = List.of(
                "{}",
                "{\"expected_permit_version\":-1}",
                "{\"expected_permit_version\":\"2\"}",
                "{\"expected_permit_version\":2.75}",
                "{\"expected_permit_version\":2.0}",
                "{\"expected_permit_version\":true}",
                "{\"expected_permit_version\":null}",
                "{\"expected_permit_version\":2147483648}",
                "{\"expected_permit_version\":2,\"extra\":true}",
                "{");
        for (String invalidBody : invalidBodies) {
            HttpResponse<String> invalid = postJson(continuePath, invalidBody, technicianToken,
                    "continue-valid-0001", Map.of());
            assertThat(invalid.statusCode()).as(invalidBody).isEqualTo(400);
            assertThat(json(invalid).get("code")).as(invalidBody).isEqualTo("VALIDATION_ERROR");
        }
        HttpResponse<String> missingBody = postJson(continuePath, null, technicianToken,
                "continue-valid-0002", Map.of());
        assertThat(missingBody.statusCode()).isEqualTo(400);
        HttpResponse<String> missingKey = postJson(continuePath, continueBody, technicianToken, null, Map.of());
        assertThat(missingKey.statusCode()).isEqualTo(400);
        assertThat(json(missingKey).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        assertThat(workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow().status())
                .isEqualTo("paused");
        assertThat(cyclesFor(workOrderId)).isEmpty();
        assertThat(auditsWithAction("work_order.resumed")).isEmpty();
        assertThat(idempotencyStore.allRecords()).noneMatch(
                record -> record.endpoint().equals("POST /api/work-orders/{id}/continue-repair"));

        HttpResponse<String> wrongVersion = postJson(continuePath, startBody(1), technicianToken,
                "continue-version-0001", Map.of());
        assertThat(wrongVersion.statusCode()).isEqualTo(409);
        assertThat(json(wrongVersion).get("code")).isEqualTo("PERMIT_VERSION_CONFLICT");
        assertThat(workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow().status())
                .isEqualTo("paused");
        assertThat(cyclesFor(workOrderId)).isEmpty();

        permitRepository.insertPermit(workOrderId, 3, "full", "HOLD", T0, supervisorId, T0);
        HttpResponse<String> holdContinue = postJson(continuePath, startBody(3), technicianToken,
                "continue-hold-0001", Map.of());
        assertThat(holdContinue.statusCode()).isEqualTo(409);
        assertThat(json(holdContinue).get("code")).isEqualTo("SAFETY_PERMIT_NOT_RELEASED");
        assertThat(workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow().status())
                .isEqualTo("paused");
        assertThat(cyclesFor(workOrderId)).isEmpty();

        permitRepository.insertPermit(workOrderId, 4, "full", "RELEASE", T0, supervisorId, T0);
        inventoryRepository.insertStockMovement(partId, null, null, "receive",
                new BigDecimal("2.00"), storekeeperId, "补货", T0);
        HttpResponse<String> noIssue = postJson(continuePath, startBody(4), technicianToken,
                "continue-noissue-0001", Map.of());
        assertThat(noIssue.statusCode()).isEqualTo(409);
        assertThat(json(noIssue).get("code")).isEqualTo("CONTINUE_CONDITION_NOT_MET");
        assertThat(workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow().status())
                .isEqualTo("paused");
        assertThat(cyclesFor(workOrderId)).isEmpty();
        assertThat(auditsWithAction("work_order.resumed")).isEmpty();
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> record.idempotencyKey().equals("continue-noissue-0001"));

        inventoryRepository.insertStockMovement(partId, workOrderId, null, "issue",
                new BigDecimal("1.00"), storekeeperId, null, T0);
        Instant continueAt = T0.plusSeconds(120);
        clock.setInstant(continueAt);
        String finalContinueBody = startBody(4);
        HttpResponse<String> continued = postJson(continuePath, finalContinueBody, technicianToken,
                "continue-key-0001", Map.of("X-Trace-Id", "trace-continue-0001"));
        assertThat(continued.statusCode()).isEqualTo(200);
        assertThat(continued.headers().firstValue("Idempotent-Replay")).isEmpty();
        Map<String, Object> continuedBody = json(continued);
        assertThat(continuedBody.keySet()).containsExactlyInAnyOrder(
                "work_order_id", "order_no", "status", "updated_at", "repair_cycle");
        assertThat(((Number) continuedBody.get("work_order_id")).longValue()).isEqualTo(workOrderId);
        assertThat(continuedBody.get("order_no")).isEqualTo("WO-20261217-0001");
        assertThat(continuedBody.get("status")).isEqualTo("in_progress");
        assertThat(continuedBody.get("updated_at")).isEqualTo("2026-12-17T01:02:00Z");
        Map<String, Object> cycleBody = map(continuedBody.get("repair_cycle"));
        assertThat(cycleBody.keySet()).containsExactlyInAnyOrder(
                "id", "work_order_id", "cycle_no", "started_at", "ended_at",
                "pause_seconds", "is_rework", "created_at", "repair_record");
        assertThat(((Number) cycleBody.get("cycle_no")).intValue()).isEqualTo(1);
        assertThat(cycleBody.get("started_at")).isEqualTo("2026-12-17T01:02:00Z");
        assertThat(cycleBody.get("ended_at")).isNull();
        assertThat(((Number) cycleBody.get("pause_seconds")).longValue()).isZero();
        assertThat(cycleBody.get("is_rework")).isEqualTo(false);
        assertThat(cycleBody.get("created_at")).isEqualTo("2026-12-17T01:02:00Z");
        assertThat(cycleBody.get("repair_record")).isNull();

        WorkOrderActionState state = workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow();
        assertThat(state.status()).isEqualTo("in_progress");
        assertThat(state.startRepairAt()).isEqualTo(continueAt);
        assertThat(state.pauseEndedAt()).isEqualTo(continueAt);
        assertThat(state.pausedFromStatus()).isEqualTo("accepted");
        assertThat(state.pauseReason()).isEqualTo("waiting_parts");
        assertThat(state.pauseNote()).isEqualTo("等滤芯");
        assertThat(state.pauseStartedAt()).isEqualTo(T0);
        assertThat(state.acceptedAt()).isEqualTo(T0);
        assertThat(state.updatedAt()).isEqualTo(continueAt);
        PauseRecord pauseRow = pausesFor(workOrderId).getFirst();
        assertThat(pauseRow.endedAt()).isEqualTo(continueAt);
        assertThat(pauseRow.durationSeconds()).isEqualTo(120L);
        assertThat(repairRepository.allCycles()).hasSize(1);
        assertThat(cyclesFor(workOrderId).getFirst().pauseSeconds()).isZero();
        assertThat(cyclesFor(workOrderId).getFirst().cycleNo()).isEqualTo(1);
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_A).orElseThrow().status())
                .isEqualTo("maintenance");
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_A).orElseThrow().updatedAt())
                .isEqualTo(continueAt);

        List<StatusHistoryEntry> history = historyFor(workOrderId);
        assertThat(history).hasSize(5);
        assertThat(history).containsExactly(
                new StatusHistoryEntry(workOrderId, null, "pending_dispatch", operatorId, T0, T0),
                new StatusHistoryEntry(workOrderId, "pending_dispatch", "assigned", supervisorId, T0, T0),
                new StatusHistoryEntry(workOrderId, "assigned", "accepted", technicianId, T0, T0),
                new StatusHistoryEntry(workOrderId, "accepted", "paused", technicianId, T0, continueAt),
                new StatusHistoryEntry(workOrderId, "paused", "in_progress", technicianId, continueAt, null));

        List<AuditEntry> resumedAudits = auditsWithAction("work_order.resumed");
        assertThat(resumedAudits).hasSize(1);
        AuditEntry resumedAudit = resumedAudits.getFirst();
        assertThat(resumedAudit.actorId()).isEqualTo(technicianId);
        assertThat(resumedAudit.actorRole()).isEqualTo("technician");
        assertThat(resumedAudit.objectType()).isEqualTo("work_order");
        assertThat(resumedAudit.objectId()).isEqualTo(workOrderId);
        assertThat(resumedAudit.before()).containsExactlyInAnyOrderEntriesOf(Map.of("status", "paused"));
        assertThat(resumedAudit.after().keySet()).containsExactlyInAnyOrder(
                "status", "pause_ended_at", "cycle_no", "pause_seconds", "start_repair_at");
        assertThat(resumedAudit.after())
                .containsEntry("status", "in_progress")
                .containsEntry("pause_ended_at", continueAt)
                .containsEntry("cycle_no", 1)
                .containsEntry("pause_seconds", 0L)
                .containsEntry("start_repair_at", continueAt);
        assertThat(resumedAudit.traceId()).isEqualTo("trace-continue-0001");
        assertThat(resumedAudit.ip()).isNotBlank();
        assertThat(resumedAudit.createdAt()).isEqualTo(continueAt);

        IdempotencyRecord continueRecord = idempotencyStore.allRecords().stream()
                .filter(record -> record.endpoint().equals("POST /api/work-orders/{id}/continue-repair"))
                .findFirst().orElseThrow();
        assertThat(continueRecord.actorId()).isEqualTo(technicianId);
        assertThat(continueRecord.idempotencyKey()).isEqualTo("continue-key-0001");
        assertThat(continueRecord.responseStatus()).isEqualTo(200);
        assertThat(continueRecord.requestHash()).isEqualTo(
                HashService.requestHash("POST", continuePath, null, finalContinueBody));

        HttpResponse<String> replay = postJson(continuePath, "{\"expected_permit_version\" : 4}",
                technicianToken, "continue-key-0001", Map.of());
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(replay)).isEqualTo(continuedBody);
        assertThat(repairRepository.allCycles()).hasSize(1);
        assertThat(auditsWithAction("work_order.resumed")).hasSize(1);
        HttpResponse<String> floatReplay = postJson(continuePath,
                "{\"expected_permit_version\":4.0}", technicianToken, "continue-key-0001", Map.of());
        assertThat(floatReplay.statusCode()).isEqualTo(400);
        assertThat(json(floatReplay).get("code")).isEqualTo("VALIDATION_ERROR");
        assertThat(repairRepository.allCycles()).hasSize(1);
        assertThat(auditsWithAction("work_order.resumed")).hasSize(1);
        HttpResponse<String> conflict = postJson(continuePath, continueBody, technicianToken,
                "continue-key-0001", Map.of());
        assertThat(conflict.statusCode()).isEqualTo(409);
        assertThat(json(conflict).get("code")).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
        HttpResponse<String> invalidContinueUtf8 = postBytes(continuePath,
                jsonWithInvalidUtf8Byte("{\"expected_permit_version\":\"", "\"}"),
                technicianToken, "continue-key-0001", Map.of());
        assertThat(invalidContinueUtf8.statusCode()).isEqualTo(400);
        assertThat(json(invalidContinueUtf8).get("code")).isEqualTo("VALIDATION_ERROR");
        assertThat(repairRepository.allCycles()).hasSize(1);
        assertThat(auditsWithAction("work_order.resumed")).hasSize(1);

        HttpResponse<String> secondContinue = postJson(continuePath, finalContinueBody, technicianToken,
                "continue-key-0002", Map.of());
        assertThat(secondContinue.statusCode()).isEqualTo(409);
        assertThat(json(secondContinue).get("code")).isEqualTo("INVALID_TRANSITION");
        AuditEntry rejected = auditsWithAction("work_order.transition_rejected").getLast();
        assertThat(rejected.before()).containsEntry("status", "in_progress");
        assertThat(rejected.after())
                .containsEntry("attempted_action", "continue_repair")
                .containsEntry("expected_from", "paused")
                .containsEntry("to_status", null)
                .containsEntry("error_code", "INVALID_TRANSITION");

        long supervisorOrderId = prepareAcceptedOrder(EQUIPMENT_C, "overheat", "主管恢复", false, true, 0);
        assertThat(postJson("/api/work-orders/" + supervisorOrderId + "/pause",
                "{\"reason\":\"waiting_parts\"}", technicianToken,
                "continue-sup-pause-0001", Map.of()).statusCode()).isEqualTo(200);
        inventoryRepository.insertStockMovement(partId, supervisorOrderId, null, "issue",
                new BigDecimal("1.00"), storekeeperId, null, continueAt);
        HttpResponse<String> supervisorContinue = postJson(
                "/api/work-orders/" + supervisorOrderId + "/continue-repair", startBody(1),
                supervisorToken, "continue-supervisor-0001", Map.of());
        assertThat(supervisorContinue.statusCode()).isEqualTo(200);
        assertThat(json(supervisorContinue).get("status")).isEqualTo("in_progress");
        AuditEntry supervisorAudit = auditsWithAction("work_order.resumed").getLast();
        assertThat(supervisorAudit.actorId()).isEqualTo(supervisorId);
        assertThat(supervisorAudit.actorRole()).isEqualTo("supervisor");
        assertThat(supervisorAudit.objectId()).isEqualTo(supervisorOrderId);
    }

    @Test
    void inProgressPauseAndContinueAccumulatesPauseSecondsOnSameCycleWithEquipmentTransitions()
            throws Exception {
        long workOrderId = prepareAcceptedOrder(EQUIPMENT_A, "overheat", "维修中暂停", false, true, 0);
        catalogRepository.addActiveDowntime(EQUIPMENT_A,
                new ActiveDowntimeRecord(1L, T0, "排气温度高", "active"));
        catalogRepository.linkActiveDowntimeWorkOrder(EQUIPMENT_A, workOrderId);
        long partId = inventoryRepository.addSparePart("SP-OIL-001", "润滑油", "桶",
                new BigDecimal("0.00"), new BigDecimal("1.00"), "CNY", new BigDecimal("30.00"), T0, T0);

        HttpResponse<String> started = postJson("/api/work-orders/" + workOrderId + "/start",
                startBody(2), technicianToken, "inprog-start-0001", Map.of());
        assertThat(started.statusCode()).isEqualTo(200);
        long cycleId = ((Number) map(json(started).get("repair_cycle")).get("id")).longValue();
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_A).orElseThrow().status())
                .isEqualTo("maintenance");

        Instant firstPauseAt = T0.plusSeconds(300);
        clock.setInstant(firstPauseAt);
        permitRepository.insertPermit(workOrderId, 3, "full", "HOLD", firstPauseAt, supervisorId, firstPauseAt);
        HttpResponse<String> firstPause = postJson("/api/work-orders/" + workOrderId + "/pause",
                "{\"reason\":\"waiting_parts\",\"note\":\"等零件\"}", technicianToken,
                "inprog-pause-0001", Map.of("X-Trace-Id", "trace-inprog-pause-0001"));
        assertThat(firstPause.statusCode()).isEqualTo(200);
        assertThat(json(firstPause).get("status")).isEqualTo("paused");
        WorkOrderActionState pausedState = workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow();
        assertThat(pausedState.status()).isEqualTo("paused");
        assertThat(pausedState.pausedFromStatus()).isEqualTo("in_progress");
        assertThat(pausedState.pauseReason()).isEqualTo("waiting_parts");
        assertThat(pausedState.pauseNote()).isEqualTo("等零件");
        assertThat(pausedState.pauseStartedAt()).isEqualTo(firstPauseAt);
        assertThat(pausedState.pauseEndedAt()).isNull();
        assertThat(pausedState.startRepairAt()).isEqualTo(T0);
        assertThat(pausedState.updatedAt()).isEqualTo(firstPauseAt);
        assertThat(cyclesFor(workOrderId)).hasSize(1);
        assertThat(cyclesFor(workOrderId).getFirst().pauseSeconds()).isZero();
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_A).orElseThrow().status())
                .isEqualTo("down");
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_A).orElseThrow().updatedAt())
                .isEqualTo(firstPauseAt);
        PauseRecord firstPauseRow = pausesFor(workOrderId).getFirst();
        assertThat(firstPauseRow.pausedFromStatus()).isEqualTo("in_progress");
        assertThat(firstPauseRow.reason()).isEqualTo("waiting_parts");
        assertThat(firstPauseRow.note()).isEqualTo("等零件");
        assertThat(firstPauseRow.startedAt()).isEqualTo(firstPauseAt);
        assertThat(firstPauseRow.endedAt()).isNull();
        AuditEntry firstPauseAudit = auditsWithAction("work_order.paused").getFirst();
        assertThat(firstPauseAudit.before()).containsExactlyInAnyOrderEntriesOf(Map.of("status", "in_progress"));
        assertThat(firstPauseAudit.after())
                .containsEntry("paused_from_status", "in_progress")
                .containsEntry("pause_note", "等零件");
        assertThat(firstPauseAudit.traceId()).isEqualTo("trace-inprog-pause-0001");

        Instant firstContinueAt = T0.plusSeconds(480);
        clock.setInstant(firstContinueAt);
        inventoryRepository.insertStockMovement(partId, workOrderId, null, "issue",
                new BigDecimal("1.00"), storekeeperId, null, firstContinueAt);
        HttpResponse<String> wrongPermit = postJson(
                "/api/work-orders/" + workOrderId + "/continue-repair", startBody(3),
                technicianToken, "inprog-continue-hold-0001", Map.of());
        assertThat(wrongPermit.statusCode()).isEqualTo(409);
        assertThat(json(wrongPermit).get("code")).isEqualTo("SAFETY_PERMIT_NOT_RELEASED");
        assertThat(workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow().status())
                .isEqualTo("paused");
        assertThat(pausesFor(workOrderId).getFirst().endedAt()).isNull();

        permitRepository.insertPermit(workOrderId, 4, "full", "RELEASE", firstContinueAt, supervisorId,
                firstContinueAt);
        HttpResponse<String> firstContinue = postJson(
                "/api/work-orders/" + workOrderId + "/continue-repair", startBody(4),
                technicianToken, "inprog-continue-0001", Map.of("X-Trace-Id", "trace-inprog-continue-0001"));
        assertThat(firstContinue.statusCode()).isEqualTo(200);
        Map<String, Object> firstContinueBody = json(firstContinue);
        assertThat(firstContinueBody.get("status")).isEqualTo("in_progress");
        assertThat(firstContinueBody.get("updated_at")).isEqualTo("2026-12-17T01:08:00Z");
        Map<String, Object> cycleBody = map(firstContinueBody.get("repair_cycle"));
        assertThat(((Number) cycleBody.get("id")).longValue()).isEqualTo(cycleId);
        assertThat(((Number) cycleBody.get("cycle_no")).intValue()).isEqualTo(1);
        assertThat(cycleBody.get("started_at")).isEqualTo("2026-12-17T01:00:00Z");
        assertThat(cycleBody.get("ended_at")).isNull();
        assertThat(((Number) cycleBody.get("pause_seconds")).longValue()).isEqualTo(180L);
        assertThat(cycleBody.get("is_rework")).isEqualTo(false);
        assertThat(cycleBody.get("created_at")).isEqualTo("2026-12-17T01:00:00Z");
        assertThat(cyclesFor(workOrderId)).hasSize(1);
        PauseRecord closedFirstPause = pausesFor(workOrderId).getFirst();
        assertThat(closedFirstPause.endedAt()).isEqualTo(firstContinueAt);
        assertThat(closedFirstPause.durationSeconds()).isEqualTo(180L);
        WorkOrderActionState resumedState = workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow();
        assertThat(resumedState.status()).isEqualTo("in_progress");
        assertThat(resumedState.startRepairAt()).isEqualTo(firstContinueAt);
        assertThat(resumedState.pauseEndedAt()).isEqualTo(firstContinueAt);
        assertThat(resumedState.pausedFromStatus()).isEqualTo("in_progress");
        assertThat(resumedState.pauseReason()).isEqualTo("waiting_parts");
        assertThat(resumedState.pauseNote()).isEqualTo("等零件");
        assertThat(resumedState.pauseStartedAt()).isEqualTo(firstPauseAt);
        assertThat(resumedState.updatedAt()).isEqualTo(firstContinueAt);
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_A).orElseThrow().status())
                .isEqualTo("maintenance");
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_A).orElseThrow().updatedAt())
                .isEqualTo(firstContinueAt);
        assertThat(auditsWithAction("work_order.resumed")).hasSize(1);
        AuditEntry firstResumeAudit = auditsWithAction("work_order.resumed").getFirst();
        assertThat(firstResumeAudit.before()).containsExactlyInAnyOrderEntriesOf(Map.of("status", "paused"));
        assertThat(firstResumeAudit.after().keySet()).containsExactlyInAnyOrder(
                "status", "pause_ended_at", "cycle_no", "pause_seconds", "start_repair_at");
        assertThat(firstResumeAudit.after())
                .containsEntry("status", "in_progress")
                .containsEntry("pause_ended_at", firstContinueAt)
                .containsEntry("cycle_no", 1)
                .containsEntry("pause_seconds", 180L)
                .containsEntry("start_repair_at", firstContinueAt);
        assertThat(firstResumeAudit.traceId()).isEqualTo("trace-inprog-continue-0001");
        List<StatusHistoryEntry> historyAfterFirst = historyFor(workOrderId);
        assertThat(historyAfterFirst).hasSize(6);
        assertThat(historyAfterFirst.stream().map(StatusHistoryEntry::toStatus).toList())
                .containsExactly("pending_dispatch", "assigned", "accepted", "in_progress", "paused", "in_progress");
        assertThat(historyAfterFirst.get(3).leftAt()).isEqualTo(firstPauseAt);
        assertThat(historyAfterFirst.get(4).leftAt()).isEqualTo(firstContinueAt);
        assertThat(historyAfterFirst.get(5)).isEqualTo(new StatusHistoryEntry(
                workOrderId, "paused", "in_progress", technicianId, firstContinueAt, null));

        Instant secondPauseAt = T0.plusSeconds(600);
        clock.setInstant(secondPauseAt);
        HttpResponse<String> secondPause = postJson("/api/work-orders/" + workOrderId + "/pause",
                "{\"reason\":\"waiting_parts\",\"note\":\"第二次等件\"}", technicianToken,
                "inprog-pause-0002", Map.of());
        assertThat(secondPause.statusCode()).isEqualTo(200);
        assertThat(pausesFor(workOrderId)).hasSize(2);
        PauseRecord secondOpenPause = pausesFor(workOrderId).get(1);
        assertThat(secondOpenPause.pausedFromStatus()).isEqualTo("in_progress");
        assertThat(secondOpenPause.note()).isEqualTo("第二次等件");
        assertThat(secondOpenPause.startedAt()).isEqualTo(secondPauseAt);
        assertThat(secondOpenPause.endedAt()).isNull();
        WorkOrderActionState secondPausedState = workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow();
        assertThat(secondPausedState.pauseStartedAt()).isEqualTo(secondPauseAt);
        assertThat(secondPausedState.pauseNote()).isEqualTo("第二次等件");
        assertThat(secondPausedState.startRepairAt()).isEqualTo(firstContinueAt);
        assertThat(secondPausedState.pausedFromStatus()).isEqualTo("in_progress");
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_A).orElseThrow().status()).isEqualTo("down");

        Instant secondContinueAt = T0.plusSeconds(660);
        clock.setInstant(secondContinueAt);
        inventoryRepository.insertStockMovement(partId, workOrderId, null, "issue",
                new BigDecimal("1.00"), storekeeperId, null, secondContinueAt);
        HttpResponse<String> secondContinue = postJson(
                "/api/work-orders/" + workOrderId + "/continue-repair", startBody(4),
                technicianToken, "inprog-continue-0002", Map.of());
        assertThat(secondContinue.statusCode()).isEqualTo(200);
        Map<String, Object> secondContinueBody = json(secondContinue);
        Map<String, Object> secondCycleBody = map(secondContinueBody.get("repair_cycle"));
        assertThat(((Number) secondCycleBody.get("id")).longValue()).isEqualTo(cycleId);
        assertThat(((Number) secondCycleBody.get("cycle_no")).intValue()).isEqualTo(1);
        assertThat(((Number) secondCycleBody.get("pause_seconds")).longValue()).isEqualTo(240L);
        assertThat(cyclesFor(workOrderId)).hasSize(1);
        assertThat(cyclesFor(workOrderId).getFirst().cycleNo()).isEqualTo(1);
        assertThat(cyclesFor(workOrderId).getFirst().pauseSeconds()).isEqualTo(240L);
        PauseRecord closedSecondPause = pausesFor(workOrderId).get(1);
        assertThat(closedSecondPause.endedAt()).isEqualTo(secondContinueAt);
        assertThat(closedSecondPause.durationSeconds()).isEqualTo(60L);
        assertThat(pausesFor(workOrderId).get(0).durationSeconds()).isEqualTo(180L);
        WorkOrderActionState secondResumedState = workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow();
        assertThat(secondResumedState.status()).isEqualTo("in_progress");
        assertThat(secondResumedState.startRepairAt()).isEqualTo(secondContinueAt);
        assertThat(secondResumedState.pauseEndedAt()).isEqualTo(secondContinueAt);
        assertThat(secondResumedState.pauseStartedAt()).isEqualTo(secondPauseAt);
        assertThat(secondResumedState.pauseNote()).isEqualTo("第二次等件");
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_A).orElseThrow().status())
                .isEqualTo("maintenance");
        AuditEntry secondResumeAudit = auditsWithAction("work_order.resumed").getLast();
        assertThat(secondResumeAudit.after())
                .containsEntry("cycle_no", 1)
                .containsEntry("pause_seconds", 240L)
                .containsEntry("pause_ended_at", secondContinueAt)
                .containsEntry("start_repair_at", secondContinueAt);
        assertThat(historyFor(workOrderId)).hasSize(8);
        assertThat(repairRepository.allCycles()).hasSize(1);
    }

    @Test
    void e2e02PauseReplenishReserveIssueContinuePath() throws Exception {
        long workOrderId = createManualOrder(EQUIPMENT_C, "noise", "已接单缺备件", true);
        catalogRepository.addActiveDowntime(EQUIPMENT_C,
                new ActiveDowntimeRecord(1L, T0, "异常噪声", "active"));
        catalogRepository.linkActiveDowntimeWorkOrder(EQUIPMENT_C, workOrderId);
        long partId = inventoryRepository.addSparePart("SP-FILTER-001", "空气滤芯", "个",
                new BigDecimal("0.00"), new BigDecimal("2.00"), "CNY", new BigDecimal("15.00"), T0, T0);
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_C).orElseThrow().status()).isEqualTo("down");

        assertThat(postJson("/api/work-orders/" + workOrderId + "/dispatch",
                "{\"technician_id\":" + technicianId + "}", supervisorToken,
                "e2e-dispatch-0001", Map.of()).statusCode()).isEqualTo(200);
        assertThat(postJson("/api/work-orders/" + workOrderId + "/accept", null, technicianToken,
                "e2e-accept-0001", Map.of()).statusCode()).isEqualTo(200);
        assertThat(postJson("/api/work-orders/" + workOrderId + "/safety-confirmations",
                cConfirmBody(0, true, "已挂牌"), technicianToken,
                "e2e-confirm-0001", Map.of()).statusCode()).isEqualTo(200);

        HttpResponse<String> insufficient = postJson("/api/work-orders/" + workOrderId + "/reservations",
                reserveBody(partId, "1.00"), technicianToken, "e2e-reserve-0001", Map.of());
        assertThat(insufficient.statusCode()).isEqualTo(409);
        assertThat(json(insufficient).get("code")).isEqualTo("INSUFFICIENT_STOCK");
        assertThat(inventoryRepository.allReservations()).isEmpty();

        HttpResponse<String> paused = postJson("/api/work-orders/" + workOrderId + "/pause",
                "{\"reason\":\"waiting_parts\",\"note\":\"缺滤芯\"}", technicianToken,
                "e2e-pause-0001", Map.of());
        assertThat(paused.statusCode()).isEqualTo(200);
        assertThat(workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow().status())
                .isEqualTo("paused");
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_C).orElseThrow().status())
                .isEqualTo("down");
        assertThat(catalogRepository.findActiveDowntime(EQUIPMENT_C)).isPresent();
        assertThat(downtimeRepository.downtimes()).hasSize(1);
        assertThat(downtimeRepository.downtimes().getFirst().status()).isEqualTo("active");

        Instant replenishAt = T0.plusSeconds(600);
        clock.setInstant(replenishAt);
        HttpResponse<String> received = postJson("/api/spare-parts/" + partId + "/receive",
                "{\"quantity\":\"2.00\",\"note\":\"补货\"}", storekeeperToken,
                "e2e-receive-0001", Map.of());
        assertThat(received.statusCode()).isEqualTo(200);
        assertThat(workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow().status())
                .isEqualTo("paused");
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_C).orElseThrow().status())
                .isEqualTo("down");

        HttpResponse<String> reserved = postJson("/api/work-orders/" + workOrderId + "/reservations",
                reserveBody(partId, "1.00"), technicianToken, "e2e-reserve-0002", Map.of());
        assertThat(reserved.statusCode()).isEqualTo(201);
        long reservationId = ((Number) json(reserved).get("id")).longValue();
        assertThat(workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow().status())
                .isEqualTo("paused");
        assertThat(inventoryRepository.findSparePartById(partId).orElseThrow().reservedQuantity())
                .isEqualByComparingTo("1.00");

        HttpResponse<String> issued = postJson("/api/reservations/" + reservationId + "/issue",
                "{\"quantity\":\"1.00\"}", storekeeperToken, "e2e-issue-0001", Map.of());
        assertThat(issued.statusCode()).isEqualTo(200);
        assertThat(workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow().status())
                .isEqualTo("paused");

        Instant continueAt = T0.plusSeconds(720);
        clock.setInstant(continueAt);
        HttpResponse<String> continued = postJson("/api/work-orders/" + workOrderId + "/continue-repair",
                "{\"expected_permit_version\":1}", technicianToken, "e2e-continue-0001",
                Map.of("X-Trace-Id", "trace-e2e-continue-0001"));
        assertThat(continued.statusCode()).isEqualTo(200);
        Map<String, Object> continuedBody = json(continued);
        assertThat(continuedBody.get("status")).isEqualTo("in_progress");
        Map<String, Object> cycleBody = map(continuedBody.get("repair_cycle"));
        assertThat(((Number) cycleBody.get("cycle_no")).intValue()).isEqualTo(1);
        assertThat(cycleBody.get("started_at")).isEqualTo("2026-12-17T01:12:00Z");
        assertThat(cycleBody.get("ended_at")).isNull();
        assertThat(((Number) cycleBody.get("pause_seconds")).longValue()).isZero();
        assertThat(cycleBody.get("is_rework")).isEqualTo(false);
        assertThat(cycleBody.get("repair_record")).isNull();
        WorkOrderActionState state = workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow();
        assertThat(state.status()).isEqualTo("in_progress");
        assertThat(state.startRepairAt()).isEqualTo(continueAt);
        assertThat(state.pauseStartedAt()).isEqualTo(T0);
        assertThat(state.pauseEndedAt()).isEqualTo(continueAt);
        assertThat(state.pausedFromStatus()).isEqualTo("accepted");
        assertThat(state.pauseReason()).isEqualTo("waiting_parts");
        assertThat(state.pauseNote()).isEqualTo("缺滤芯");
        PauseRecord pauseRow = pausesFor(workOrderId).getFirst();
        assertThat(pauseRow.endedAt()).isEqualTo(continueAt);
        assertThat(pauseRow.durationSeconds()).isEqualTo(720L);
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_C).orElseThrow().status())
                .isEqualTo("maintenance");
        assertThat(catalogRepository.findActiveDowntime(EQUIPMENT_C)).isPresent();
        assertThat(downtimeRepository.downtimes()).hasSize(1);
        assertThat(downtimeRepository.downtimes().getFirst().status()).isEqualTo("active");

        SparePartRecord part = inventoryRepository.findSparePartById(partId).orElseThrow();
        assertThat(part.onHandQuantity()).isEqualByComparingTo("1.00");
        assertThat(part.reservedQuantity()).isEqualByComparingTo("0.00");
        assertThat(part.availableQuantity()).isEqualByComparingTo("1.00");
        assertThat(part.issuedQuantity()).isEqualByComparingTo("1.00");
        assertThat(part.returnedQuantity()).isEqualByComparingTo("0.00");
        ReservationRecord reservation = inventoryRepository.findReservationById(reservationId).orElseThrow();
        assertThat(reservation.status()).isEqualTo("issued");
        assertThat(reservation.issuedQuantity()).isEqualByComparingTo("1.00");
        assertThat(reservation.releasedQuantity()).isEqualByComparingTo("0.00");
        assertThat(reservation.returnedQuantity()).isEqualByComparingTo("0.00");
        List<StockMovementRecord> movements = inventoryRepository.allMovements();
        assertThat(movements).extracting(StockMovementRecord::type).containsExactly("receive", "issue");
        assertThat(movements.get(1).workOrderId()).isEqualTo(workOrderId);
        assertThat(auditsWithAction("work_order.created")).hasSize(1);
        assertThat(auditsWithAction("work_order.paused")).hasSize(1);
        assertThat(auditsWithAction("work_order.resumed")).hasSize(1);
        assertThat(auditsWithAction("spare_part.received")).isNotEmpty();
        assertThat(auditsWithAction("spare_part.reserved")).hasSize(1);
        assertThat(auditsWithAction("spare_part.issued")).hasSize(1);
        assertThat(historyFor(workOrderId).stream().map(StatusHistoryEntry::toStatus).toList())
                .containsExactly("pending_dispatch", "assigned", "accepted", "paused", "in_progress");

        clock.setInstant(T0.plusSeconds(840));
        assertThat(putJson("/api/work-orders/" + workOrderId + "/repair-record",
                repairRecordBody("滤芯堵塞", "更换空气滤芯", "运行正常", "1.00"),
                technicianToken, "e2e02-record-0001", Map.of()).statusCode()).isEqualTo(200);
        HttpResponse<String> submitted = postJson("/api/work-orders/" + workOrderId
                + "/submit-acceptance", null, technicianToken, "e2e02-submit-0001", Map.of());
        assertThat(submitted.statusCode()).isEqualTo(200);
        assertThat(json(submitted).get("status")).isEqualTo("pending_acceptance");
        assertThat(workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow().status())
                .isEqualTo("pending_acceptance");
        assertThat(repairRepository.findLatestCycle(workOrderId).orElseThrow().endedAt())
                .isEqualTo(T0.plusSeconds(840));

        Instant passAt = T0.plusSeconds(900);
        clock.setInstant(passAt);
        HttpResponse<String> passed = postJson("/api/work-orders/" + workOrderId + "/acceptance",
                "{\"result\":\"passed\",\"comment\":\"验收通过\"}", operatorToken,
                "e2e02-accept-0001", Map.of());
        assertThat(passed.statusCode()).isEqualTo(200);
        assertThat(json(passed).get("status")).isEqualTo("pending_close");
        assertThat(downtimeRepository.downtimes()).hasSize(1);
        assertThat(downtimeRepository.downtimes().getFirst().status()).isEqualTo("ended");
        assertThat(downtimeRepository.downtimes().getFirst().endedAt()).isEqualTo(passAt);
        assertThat(catalogRepository.findActiveDowntime(EQUIPMENT_C)).isEmpty();
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_C).orElseThrow().status())
                .isEqualTo("running");

        Instant closeAt = T0.plusSeconds(960);
        clock.setInstant(closeAt);
        HttpResponse<String> closed = postJson("/api/work-orders/" + workOrderId + "/close", null,
                supervisorToken, "e2e02-close-0001", Map.of());
        assertThat(closed.statusCode()).isEqualTo(200);
        assertThat(json(closed).get("status")).isEqualTo("completed");
        assertThat(json(closed).get("closed_at")).isEqualTo("2026-12-17T01:16:00Z");
        var finalState =
                workOrderRepository.findLifecycleForUpdate(workOrderId).orElseThrow();
        assertThat(finalState.status()).isEqualTo("completed");
        assertThat(finalState.closedAt()).isEqualTo(closeAt);
        assertThat(finalState.closedBy()).isEqualTo(supervisorId);
        assertThat(historyFor(workOrderId).stream().map(StatusHistoryEntry::toStatus).toList())
                .containsExactly("pending_dispatch", "assigned", "accepted", "paused",
                        "in_progress", "pending_acceptance", "pending_close", "completed");

        SparePartRecord finalPart = inventoryRepository.findSparePartById(partId).orElseThrow();
        assertThat(finalPart.onHandQuantity()).isEqualByComparingTo("1.00");
        assertThat(finalPart.reservedQuantity()).isEqualByComparingTo("0.00");
        assertThat(finalPart.availableQuantity()).isEqualByComparingTo("1.00");
        assertThat(finalPart.issuedQuantity()).isEqualByComparingTo("1.00");
        assertThat(finalPart.returnedQuantity()).isEqualByComparingTo("0.00");
        ReservationRecord finalReservation =
                inventoryRepository.findReservationById(reservationId).orElseThrow();
        assertThat(finalReservation.status()).isEqualTo("issued");
        assertThat(finalReservation.issuedQuantity()).isEqualByComparingTo("1.00");
        assertThat(finalReservation.releasedQuantity()).isEqualByComparingTo("0.00");
        assertThat(finalReservation.returnedQuantity()).isEqualByComparingTo("0.00");
        assertThat(inventoryRepository.allMovements()).extracting(StockMovementRecord::type)
                .containsExactly("receive", "issue");
        assertThat(auditsWithAction("work_order.submitted_for_acceptance")).hasSize(1);
        assertThat(auditsWithAction("work_order.acceptance_passed")).hasSize(1);
        assertThat(auditsWithAction("work_order.closed")).hasSize(1);
    }

    @Test
    void e2e05LotoBlockedHoldBlocksStartUntilReleasedPermit() throws Exception {
        long workOrderId = prepareAcceptedOrder(EQUIPMENT_A, "overheat", "LOTO 阻断", false, false, 0);
        String confirmPath = "/api/work-orders/" + workOrderId + "/safety-confirmations";
        String reviewPath = "/api/work-orders/" + workOrderId + "/safety-permits/review";
        String startPath = "/api/work-orders/" + workOrderId + "/start";

        HttpResponse<String> hold = postJson(confirmPath, fullConfirmBody(0, fullFailedChecks("loto")),
                technicianToken, "e2e05-confirm-0001", Map.of());
        assertThat(hold.statusCode()).isEqualTo(200);
        Map<String, Object> version1 = map(json(hold).get("permit"));
        assertThat(((Number) version1.get("version")).intValue()).isEqualTo(1);
        assertThat(version1.get("result")).isEqualTo("HOLD");

        HttpResponse<String> blocked = postJson(startPath, startBody(1), technicianToken,
                "e2e05-start-blocked-0001", Map.of());
        assertThat(blocked.statusCode()).isEqualTo(409);
        assertThat(json(blocked).get("code")).isEqualTo("SAFETY_PERMIT_NOT_RELEASED");
        assertThat(workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow().status())
                .isEqualTo("accepted");
        assertThat(cyclesFor(workOrderId)).isEmpty();
        assertThat(historyFor(workOrderId)).hasSize(3);
        List<AuditEntry> blockedAudits = startRejectedAuditsFor(workOrderId);
        assertThat(blockedAudits).hasSize(1);
        assertStartRejected(blockedAudits.getFirst(), workOrderId, "accepted",
                "SAFETY_PERMIT_NOT_RELEASED", 1, 1, "HOLD");

        HttpResponse<String> reconfirmed = postJson(confirmPath,
                fullConfirmBody(1, fullSatisfiedChecks()), technicianToken,
                "e2e05-confirm-0002", Map.of());
        assertThat(reconfirmed.statusCode()).isEqualTo(200);
        Map<String, Object> version2 = map(json(reconfirmed).get("permit"));
        assertThat(((Number) version2.get("version")).intValue()).isEqualTo(2);
        assertThat(version2.get("result")).isEqualTo("APPROVAL_REQUIRED");
        assertThat(permitCheck(version2, "loto").get("status")).isEqualTo("satisfied");

        HttpResponse<String> approved = postJson(reviewPath,
                reviewBody(2, List.of(
                        decision("shutdown_window", "approve", null),
                        decision("emergency_work_escalation", "approve", null))),
                supervisorToken, "e2e05-review-0001", Map.of());
        assertThat(approved.statusCode()).isEqualTo(200);
        Map<String, Object> version3 = map(json(approved).get("permit"));
        assertThat(((Number) version3.get("version")).intValue()).isEqualTo(3);
        assertThat(version3.get("result")).isEqualTo("RELEASE");

        HttpResponse<String> started = postJson(startPath, startBody(3), technicianToken,
                "e2e05-start-0001", Map.of());
        assertThat(started.statusCode()).isEqualTo(200);
        assertThat(json(started).get("status")).isEqualTo("in_progress");
        assertThat(cyclesFor(workOrderId)).hasSize(1);
        assertThat(cyclesFor(workOrderId).getFirst().cycleNo()).isEqualTo(1);
        assertThat(auditsWithAction("work_order.started")).hasSize(1);
        assertThat(permitRepository.findAllPermits(workOrderId)).hasSize(3);
        assertThat(historyFor(workOrderId).stream().map(StatusHistoryEntry::toStatus).toList())
                .containsExactly("pending_dispatch", "assigned", "accepted", "in_progress");
    }

    @Test
    void a01ApprovalRequiredAndRejectResetFlowAllowsStartOnlyAfterApproval() throws Exception {
        long approvedOrderId = prepareAcceptedOrder(EQUIPMENT_A, "overheat", "A-01 批准", false, false, 0);
        String approvedConfirm = "/api/work-orders/" + approvedOrderId + "/safety-confirmations";
        String approvedReview = "/api/work-orders/" + approvedOrderId + "/safety-permits/review";
        String approvedStart = "/api/work-orders/" + approvedOrderId + "/start";

        HttpResponse<String> required = postJson(approvedConfirm,
                fullConfirmBody(0, fullSatisfiedChecks()), technicianToken,
                "a01-approve-confirm-0001", Map.of());
        assertThat(required.statusCode()).isEqualTo(200);
        Map<String, Object> version1 = map(json(required).get("permit"));
        assertThat(((Number) version1.get("version")).intValue()).isEqualTo(1);
        assertThat(version1.get("result")).isEqualTo("APPROVAL_REQUIRED");
        assertThat(permitCheck(version1, "shutdown_window").get("status")).isEqualTo("pending");
        assertThat(permitCheck(version1, "emergency_work_escalation").get("status")).isEqualTo("pending");

        HttpResponse<String> release = postJson(approvedReview,
                reviewBody(1, List.of(
                        decision("shutdown_window", "approve", null),
                        decision("emergency_work_escalation", "approve", null))),
                supervisorToken, "a01-approve-review-0001", Map.of());
        assertThat(release.statusCode()).isEqualTo(200);
        Map<String, Object> version2 = map(json(release).get("permit"));
        assertThat(((Number) version2.get("version")).intValue()).isEqualTo(2);
        assertThat(version2.get("result")).isEqualTo("RELEASE");

        HttpResponse<String> started = postJson(approvedStart, startBody(2), technicianToken,
                "a01-approve-start-0001", Map.of());
        assertThat(started.statusCode()).isEqualTo(200);
        assertThat(json(started).get("status")).isEqualTo("in_progress");
        assertThat(cyclesFor(approvedOrderId)).hasSize(1);

        long rejectedOrderId = prepareAcceptedOrder(EQUIPMENT_B, "noise", "A-01 拒绝", false, false, 0);
        String rejectedConfirm = "/api/work-orders/" + rejectedOrderId + "/safety-confirmations";
        String rejectedReview = "/api/work-orders/" + rejectedOrderId + "/safety-permits/review";
        String rejectedStart = "/api/work-orders/" + rejectedOrderId + "/start";

        HttpResponse<String> rejectedRequired = postJson(rejectedConfirm,
                fullConfirmBody(0, fullSatisfiedChecks()), technicianToken,
                "a01-reject-confirm-0001", Map.of());
        assertThat(rejectedRequired.statusCode()).isEqualTo(200);
        Map<String, Object> rejectedV1 = map(json(rejectedRequired).get("permit"));
        assertThat(rejectedV1.get("result")).isEqualTo("APPROVAL_REQUIRED");

        HttpResponse<String> rejectedReviewResponse = postJson(rejectedReview,
                reviewBody(1, List.of(
                        decision("shutdown_window", "reject", "缺少加班审批"),
                        decision("emergency_work_escalation", "approve", null))),
                supervisorToken, "a01-reject-review-0001", Map.of());
        assertThat(rejectedReviewResponse.statusCode()).isEqualTo(200);
        Map<String, Object> rejectedV2 = map(json(rejectedReviewResponse).get("permit"));
        assertThat(((Number) rejectedV2.get("version")).intValue()).isEqualTo(2);
        assertThat(rejectedV2.get("result")).isEqualTo("APPROVAL_REQUIRED");
        assertThat(permitCheck(rejectedV2, "shutdown_window").get("status")).isEqualTo("rejected");
        assertThat(permitCheck(rejectedV2, "shutdown_window").get("review_comment"))
                .isEqualTo("缺少加班审批");
        assertThat(permitCheck(rejectedV2, "emergency_work_escalation").get("status"))
                .isEqualTo("approved");

        HttpResponse<String> blocked = postJson(rejectedStart, startBody(2), technicianToken,
                "a01-reject-start-0001", Map.of());
        assertThat(blocked.statusCode()).isEqualTo(409);
        assertThat(json(blocked).get("code")).isEqualTo("SAFETY_PERMIT_NOT_RELEASED");
        assertThat(workOrderRepository.findByIdForUpdate(rejectedOrderId).orElseThrow().status())
                .isEqualTo("accepted");
        assertThat(cyclesFor(rejectedOrderId)).isEmpty();
        List<AuditEntry> blockedAudits = startRejectedAuditsFor(rejectedOrderId);
        assertThat(blockedAudits).hasSize(1);
        assertStartRejected(blockedAudits.getFirst(), rejectedOrderId, "accepted",
                "SAFETY_PERMIT_NOT_RELEASED", 2, 2, "APPROVAL_REQUIRED");

        HttpResponse<String> reset = postJson(rejectedConfirm,
                fullConfirmBody(2, fullSatisfiedChecks()), technicianToken,
                "a01-reject-confirm-0002", Map.of());
        assertThat(reset.statusCode()).isEqualTo(200);
        Map<String, Object> resetV3 = map(json(reset).get("permit"));
        assertThat(((Number) resetV3.get("version")).intValue()).isEqualTo(3);
        assertThat(resetV3.get("result")).isEqualTo("APPROVAL_REQUIRED");
        for (String code : List.of("shutdown_window", "emergency_work_escalation")) {
            Map<String, Object> approval = permitCheck(resetV3, code);
            assertThat(approval.get("status")).isEqualTo("pending");
            assertThat(approval.get("reviewed_by")).isNull();
            assertThat(approval.get("reviewed_at")).isNull();
            assertThat(approval.get("review_comment")).isNull();
        }

        HttpResponse<String> reapproved = postJson(rejectedReview,
                reviewBody(3, List.of(
                        decision("shutdown_window", "approve", null),
                        decision("emergency_work_escalation", "approve", null))),
                supervisorToken, "a01-reject-review-0002", Map.of());
        assertThat(reapproved.statusCode()).isEqualTo(200);
        Map<String, Object> reapprovedV4 = map(json(reapproved).get("permit"));
        assertThat(((Number) reapprovedV4.get("version")).intValue()).isEqualTo(4);
        assertThat(reapprovedV4.get("result")).isEqualTo("RELEASE");

        HttpResponse<String> startedAfterReapproval = postJson(rejectedStart, startBody(4),
                technicianToken, "a01-reject-start-0002", Map.of());
        assertThat(startedAfterReapproval.statusCode()).isEqualTo(200);
        assertThat(json(startedAfterReapproval).get("status")).isEqualTo("in_progress");
        assertThat(cyclesFor(rejectedOrderId)).hasSize(1);
        assertThat(permitRepository.findAllPermits(rejectedOrderId)).hasSize(4);
    }

    private String reserveBody(long partId, String quantity) {
        return "{\"part_id\":" + partId + ",\"quantity\":\"" + quantity + "\"}";
    }

    @Test
    void pauseIssueBaselineUsesMovementIdAcrossSameMillisecondAndSecondPauseGetsNewBaseline()
            throws Exception {
        long workOrderId = prepareAcceptedOrder(EQUIPMENT_A, "overheat", "同毫秒暂停基线",
                false, true, 0);
        long partId = inventoryRepository.addSparePart("SP-PAUSE-001", "暂停测试件", "个",
                new BigDecimal("0.00"), new BigDecimal("0.00"), "CNY", new BigDecimal("1.00"), T0, T0);
        String pauseBody = "{\"reason\":\"waiting_parts\",\"note\":\"等件\"}";

        HttpResponse<String> firstPause = postJson("/api/work-orders/" + workOrderId + "/pause",
                pauseBody, technicianToken, "same-ms-pause-0001", Map.of());
        assertThat(firstPause.statusCode()).isEqualTo(200);
        PauseRecord firstPauseRow = pausesFor(workOrderId).getFirst();
        assertThat(firstPauseRow.startedAt()).isEqualTo(T0);
        assertThat(firstPauseRow.issueBaselineMovementId()).isZero();

        long firstIssueId = inventoryRepository.insertStockMovement(partId, workOrderId, null, "issue",
                new BigDecimal("1.00"), storekeeperId, null, T0);
        HttpResponse<String> firstContinue = postJson(
                "/api/work-orders/" + workOrderId + "/continue-repair", startBody(2),
                technicianToken, "same-ms-continue-0001", Map.of());
        assertThat(firstContinue.statusCode()).isEqualTo(200);
        PauseRecord firstClosed = pausesFor(workOrderId).getFirst();
        assertThat(firstClosed.endedAt()).isEqualTo(T0);
        assertThat(firstClosed.durationSeconds()).isZero();

        HttpResponse<String> secondPause = postJson("/api/work-orders/" + workOrderId + "/pause",
                pauseBody, technicianToken, "same-ms-pause-0002", Map.of());
        assertThat(secondPause.statusCode()).isEqualTo(200);
        PauseRecord secondPauseRow = pausesFor(workOrderId).get(1);
        assertThat(secondPauseRow.startedAt()).isEqualTo(T0);
        assertThat(secondPauseRow.issueBaselineMovementId()).isEqualTo(firstIssueId);

        HttpResponse<String> blockedContinue = postJson(
                "/api/work-orders/" + workOrderId + "/continue-repair", startBody(2),
                technicianToken, "same-ms-continue-0002", Map.of());
        assertThat(blockedContinue.statusCode()).isEqualTo(409);
        assertThat(json(blockedContinue).get("code")).isEqualTo("CONTINUE_CONDITION_NOT_MET");
        assertThat(pausesFor(workOrderId).get(1).endedAt()).isNull();

        long secondIssueId = inventoryRepository.insertStockMovement(partId, workOrderId, null, "issue",
                new BigDecimal("1.00"), storekeeperId, null, T0);
        assertThat(secondIssueId).isGreaterThan(firstIssueId);
        HttpResponse<String> secondContinue = postJson(
                "/api/work-orders/" + workOrderId + "/continue-repair", startBody(2),
                technicianToken, "same-ms-continue-0003", Map.of());
        assertThat(secondContinue.statusCode()).isEqualTo(200);
        PauseRecord secondClosed = pausesFor(workOrderId).get(1);
        assertThat(secondClosed.endedAt()).isEqualTo(T0);
        assertThat(secondClosed.durationSeconds()).isZero();
        assertThat(cyclesFor(workOrderId)).hasSize(1);
    }

    @Test
    void pauseIssueBaselineRejectsIssueRecordedBeforePauseAtSameMillisecond() throws Exception {
        long workOrderId = prepareAcceptedOrder(EQUIPMENT_A, "overheat", "先发料后暂停",
                false, true, 0);
        long partId = inventoryRepository.addSparePart("SP-PAUSE-002", "暂停测试件2", "个",
                new BigDecimal("0.00"), new BigDecimal("0.00"), "CNY", new BigDecimal("1.00"), T0, T0);
        long prePauseIssueId = inventoryRepository.insertStockMovement(
                partId, workOrderId, null, "issue", new BigDecimal("1.00"),
                storekeeperId, null, T0);

        HttpResponse<String> pause = postJson("/api/work-orders/" + workOrderId + "/pause",
                "{\"reason\":\"waiting_parts\",\"note\":\"等件\"}", technicianToken,
                "pre-issue-pause-0001", Map.of());
        assertThat(pause.statusCode()).isEqualTo(200);
        assertThat(pausesFor(workOrderId).getFirst().issueBaselineMovementId())
                .isEqualTo(prePauseIssueId);

        HttpResponse<String> blocked = postJson(
                "/api/work-orders/" + workOrderId + "/continue-repair", startBody(2),
                technicianToken, "pre-issue-continue-0001", Map.of());
        assertThat(blocked.statusCode()).isEqualTo(409);
        assertThat(json(blocked).get("code")).isEqualTo("CONTINUE_CONDITION_NOT_MET");
        assertThat(pausesFor(workOrderId).getFirst().endedAt()).isNull();
        assertThat(cyclesFor(workOrderId)).isEmpty();

        long postPauseIssueId = inventoryRepository.insertStockMovement(
                partId, workOrderId, null, "issue", new BigDecimal("1.00"),
                storekeeperId, null, T0);
        assertThat(postPauseIssueId).isGreaterThan(prePauseIssueId);
        HttpResponse<String> resumed = postJson(
                "/api/work-orders/" + workOrderId + "/continue-repair", startBody(2),
                technicianToken, "pre-issue-continue-0002", Map.of());
        assertThat(resumed.statusCode()).isEqualTo(200);
        assertThat(pausesFor(workOrderId).getFirst().endedAt()).isEqualTo(T0);
        assertThat(pausesFor(workOrderId).getFirst().durationSeconds()).isZero();
        assertThat(cyclesFor(workOrderId)).hasSize(1);
    }

    @Test
    void manualReportDowntimeAttachmentAndPauseSubmitRecalculateEquipmentStatusAndKeepRetired()
            throws Exception {
        long workOrderId = createManualOrder(EQUIPMENT_C, "overheat", "先行非停机工单", false);
        dispatchAndAccept(workOrderId);
        confirmAndRelease(workOrderId, true);
        HttpResponse<String> started = postJson("/api/work-orders/" + workOrderId + "/start",
                startBody(1), technicianToken, "maint-start-0001", Map.of());
        assertThat(started.statusCode()).isEqualTo(200);
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_C).orElseThrow().status())
                .isEqualTo("running");

        HttpResponse<String> merged = postJson("/api/work-orders",
                manualReportBody(EQUIPMENT_C, "overheat", "追加停机", true,
                        "2026-12-17T09:00:00+08:00"),
                operatorToken, "maint-merge-0001", Map.of());
        assertThat(merged.statusCode()).isEqualTo(200);
        assertThat(((Number) json(merged).get("work_order_id")).longValue()).isEqualTo(workOrderId);
        assertThat(json(merged).get("merged")).isEqualTo(true);
        assertThat(downtimeRepository.downtimes()).anyMatch(downtime ->
                downtime.equipmentId() == EQUIPMENT_C && "active".equals(downtime.status()));
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_C).orElseThrow().status())
                .isEqualTo("maintenance");

        HttpResponse<String> paused = postJson("/api/work-orders/" + workOrderId + "/pause",
                "{\"reason\":\"waiting_parts\",\"note\":\"等件\"}", technicianToken,
                "maint-pause-0001", Map.of());
        assertThat(paused.statusCode()).isEqualTo(200);
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_C).orElseThrow().status())
                .isEqualTo("down");

        long partId = inventoryRepository.addSparePart("SP-MAINT-001", "维修件", "个",
                new BigDecimal("0.00"), new BigDecimal("0.00"), "CNY", new BigDecimal("1.00"), T0, T0);
        inventoryRepository.insertStockMovement(partId, workOrderId, null, "issue",
                new BigDecimal("1.00"), storekeeperId, null, T0);
        HttpResponse<String> resumed = postJson(
                "/api/work-orders/" + workOrderId + "/continue-repair", startBody(1),
                technicianToken, "maint-continue-0001", Map.of());
        assertThat(resumed.statusCode()).isEqualTo(200);
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_C).orElseThrow().status())
                .isEqualTo("maintenance");

        assertThat(putJson("/api/work-orders/" + workOrderId + "/repair-record",
                repairRecordBody("原因", "措施", "结果", "1.00"), technicianToken,
                "maint-record-0001", Map.of()).statusCode()).isEqualTo(200);
        HttpResponse<String> submitted = postJson(
                "/api/work-orders/" + workOrderId + "/submit-acceptance", null, technicianToken,
                "maint-submit-0001", Map.of());
        assertThat(submitted.statusCode()).isEqualTo(200);
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_C).orElseThrow().status())
                .isEqualTo("down");

        catalogRepository.updateEquipmentStatus(EQUIPMENT_B, "retired", T0);
        HttpResponse<String> retiredReport = postJson("/api/work-orders",
                manualReportBody(EQUIPMENT_B, "noise", "退役设备停机", true,
                        "2026-12-17T09:00:00+08:00"),
                operatorToken, "maint-retired-0001", Map.of());
        assertThat(retiredReport.statusCode()).isEqualTo(201);
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_B).orElseThrow().status())
                .isEqualTo("retired");
    }

    @Test
    void simulatedAlarmDowntimeAttachAndAppendLinkRecalculateMaintenanceAndKeepRetired()
            throws Exception {
        long inProgressOrderId = 601L;
        workOrderRepository.seedExistingOrder(new WorkOrderRecord(
                inProgressOrderId, "WO-20261217-0601", EQUIPMENT_A, "air_compressor", "A",
                "manual_report", "overheat", null, "urgent", "in_progress",
                "种子进行中", "种子", false, operatorId, T0));
        workOrderRepository.seedActionState(
                inProgressOrderId, technicianId, supervisorId, T0, T0, T0);
        HttpResponse<String> newDowntimeAlarm = postJson(
                "/api/equipment/" + EQUIPMENT_A + "/simulated-alarms",
                simulatedAlarmBody("2026-12-17T09:00:00+08:00", "overheat", true),
                supervisorToken, "alarm-new-downtime-0001", Map.of());
        assertThat(newDowntimeAlarm.statusCode()).isEqualTo(201);
        assertThat(((Number) json(newDowntimeAlarm).get("work_order_id")).longValue())
                .isEqualTo(inProgressOrderId);
        assertThat(json(newDowntimeAlarm).get("merged")).isEqualTo(true);
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_A).orElseThrow().status())
                .isEqualTo("maintenance");

        HttpResponse<String> downtimeAlarm = postJson(
                "/api/equipment/" + EQUIPMENT_C + "/simulated-alarms",
                simulatedAlarmBody("2026-12-17T09:00:00+08:00", "overheat", true),
                supervisorToken, "alarm-append-0001", Map.of());
        assertThat(downtimeAlarm.statusCode()).isEqualTo(201);
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_C).orElseThrow().status())
                .isEqualTo("down");
        long downtimeId = downtimeRepository.downtimes().stream()
                .filter(downtime -> downtime.equipmentId() == EQUIPMENT_C
                        && "active".equals(downtime.status()))
                .findFirst().orElseThrow().id();

        long linkedInProgressOrderId = 602L;
        workOrderRepository.seedExistingOrder(new WorkOrderRecord(
                linkedInProgressOrderId, "WO-20261217-0602", EQUIPMENT_C, "air_compressor", "C",
                "manual_report", "noise", null, "medium", "in_progress",
                "种子未关联进行中", "种子", false, operatorId, T0));
        workOrderRepository.seedActionState(
                linkedInProgressOrderId, technicianId, supervisorId, T0, T0, T0);
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_C).orElseThrow().status())
                .isEqualTo("down");

        HttpResponse<String> appendAlarm = postJson(
                "/api/equipment/" + EQUIPMENT_C + "/simulated-alarms",
                simulatedAlarmBody("2026-12-17T09:00:00+08:00", "noise", false),
                supervisorToken, "alarm-append-0002", Map.of());
        assertThat(appendAlarm.statusCode()).isEqualTo(201);
        assertThat(((Number) json(appendAlarm).get("work_order_id")).longValue())
                .isEqualTo(linkedInProgressOrderId);
        assertThat(json(appendAlarm).get("merged")).isEqualTo(true);
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_C).orElseThrow().status())
                .isEqualTo("maintenance");
        assertThat(downtimeRepository.downtimes().stream()
                .filter(downtime -> "active".equals(downtime.status()))
                .map(DowntimeRecord::id)).contains(downtimeId);

        catalogRepository.updateEquipmentStatus(EQUIPMENT_B, "retired", T0);
        catalogRepository.addActiveDowntime(EQUIPMENT_B,
                new ActiveDowntimeRecord(99L, T0, "退役停机", "active"));
        long retiredOrderId = 603L;
        workOrderRepository.seedExistingOrder(new WorkOrderRecord(
                retiredOrderId, "WO-20261217-0603", EQUIPMENT_B, "air_compressor", "B",
                "manual_report", "noise", null, "medium", "accepted",
                "退役设备工单", "种子", false, operatorId, T0));
        workOrderRepository.seedActionState(
                retiredOrderId, technicianId, supervisorId, T0, T0, T0);
        workOrderRepository.insertInitialStatusHistory(retiredOrderId, "accepted", null, T0);
        catalogRepository.linkActiveDowntimeWorkOrder(EQUIPMENT_B, retiredOrderId);
        permitRepository.insertPermit(retiredOrderId, 1, "full", "RELEASE", T0, supervisorId, T0);
        HttpResponse<String> retiredStart = postJson(
                "/api/work-orders/" + retiredOrderId + "/start", startBody(1),
                technicianToken, "alarm-retired-start-0001", Map.of());
        assertThat(retiredStart.statusCode()).isEqualTo(200);
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_B).orElseThrow().status())
                .isEqualTo("retired");
    }

    @Test
    void unlinkedInProgressOrderStartAndPauseDoNotChangeEquipmentStatus() throws Exception {
        long unlinkedOrderId = 610L;
        workOrderRepository.seedExistingOrder(new WorkOrderRecord(
                unlinkedOrderId, "WO-20261217-0610", EQUIPMENT_B, "air_compressor", "B",
                "manual_report", "noise", null, "medium", "accepted",
                "未关联工单", "种子", false, operatorId, T0));
        workOrderRepository.seedActionState(
                unlinkedOrderId, technicianId, supervisorId, T0, T0, T0);
        workOrderRepository.insertInitialStatusHistory(unlinkedOrderId, "accepted", null, T0);
        permitRepository.insertPermit(unlinkedOrderId, 1, "full", "RELEASE", T0, supervisorId, T0);
        catalogRepository.updateEquipmentStatus(EQUIPMENT_B, "running", T0);
        catalogRepository.addActiveDowntime(EQUIPMENT_B,
                new ActiveDowntimeRecord(77L, T0, "其他工单停机", "active"));
        catalogRepository.linkActiveDowntimeWorkOrder(EQUIPMENT_B, 999L);

        HttpResponse<String> started = postJson("/api/work-orders/" + unlinkedOrderId + "/start",
                startBody(1), technicianToken, "unlinked-start-0001", Map.of());
        assertThat(started.statusCode()).isEqualTo(200);
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_B).orElseThrow().status())
                .isEqualTo("running");

        HttpResponse<String> paused = postJson("/api/work-orders/" + unlinkedOrderId + "/pause",
                "{\"reason\":\"waiting_parts\",\"note\":\"等件\"}", technicianToken,
                "unlinked-pause-0001", Map.of());
        assertThat(paused.statusCode()).isEqualTo(200);
        assertThat(workOrderRepository.findByIdForUpdate(unlinkedOrderId).orElseThrow().status())
                .isEqualTo("paused");
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_B).orElseThrow().status())
                .isEqualTo("running");
    }

    @Test
    void futureOccurredAtDowntimeClampsToOperationNowAndImmediateCloseHasNoNegativeIntervals()
            throws Exception {
        String futureOccurredAt = "2026-12-17T09:04:00+08:00";
        HttpResponse<String> created = postJson("/api/work-orders",
                manualReportBody(EQUIPMENT_C, "overheat", "未来事件人工报修", true, futureOccurredAt),
                operatorToken, "future-manual-0001", Map.of());
        assertThat(created.statusCode()).isEqualTo(201);
        long workOrderId = ((Number) json(created).get("work_order_id")).longValue();
        DowntimeRecord downtime = downtimeRepository.downtimes().getFirst();
        assertThat(downtime.startedAt()).isEqualTo(T0);

        dispatchAndAccept(workOrderId);
        confirmAndRelease(workOrderId, true);
        HttpResponse<String> paused = postJson("/api/work-orders/" + workOrderId + "/pause",
                "{\"reason\":\"waiting_parts\",\"note\":\"等件\"}", technicianToken,
                "future-manual-pause-0001", Map.of());
        assertThat(paused.statusCode()).isEqualTo(200);
        HttpResponse<String> cancelled = postJson("/api/work-orders/" + workOrderId + "/cancel",
                "{\"reason\":\"立即取消\"}", supervisorToken, "future-manual-cancel-0001", Map.of());
        assertThat(cancelled.statusCode()).isEqualTo(200);
        PauseRecord pauseRecord = pausesFor(workOrderId).getFirst();
        assertThat(pauseRecord.startedAt()).isEqualTo(T0);
        assertThat(pauseRecord.endedAt()).isEqualTo(T0);
        assertThat(pauseRecord.durationSeconds()).isZero();
        DowntimeRecord endedDowntime = downtimeRepository.downtimes().stream()
                .filter(item -> item.id() == downtime.id())
                .findFirst().orElseThrow();
        assertThat(endedDowntime.status()).isEqualTo("ended");
        assertThat(endedDowntime.startedAt()).isEqualTo(T0);
        assertThat(endedDowntime.endedAt()).isEqualTo(T0);
        assertThat(endedDowntime.endedAt()).isAfterOrEqualTo(endedDowntime.startedAt());

        HttpResponse<String> alarm = postJson(
                "/api/equipment/" + EQUIPMENT_C + "/simulated-alarms",
                simulatedAlarmBody(futureOccurredAt, "noise", true),
                supervisorToken, "future-alarm-0001", Map.of());
        assertThat(alarm.statusCode()).isEqualTo(201);
        long alarmOrderId = ((Number) json(alarm).get("work_order_id")).longValue();
        DowntimeRecord alarmDowntime = downtimeRepository.downtimes().stream()
                .filter(item -> item.equipmentId() == EQUIPMENT_C && "active".equals(item.status()))
                .findFirst().orElseThrow();
        assertThat(alarmDowntime.startedAt()).isEqualTo(T0);

        dispatchAndAccept(alarmOrderId);
        confirmAndRelease(alarmOrderId, true);
        assertThat(postJson("/api/work-orders/" + alarmOrderId + "/start", startBody(1),
                technicianToken, "future-alarm-start-0001", Map.of()).statusCode()).isEqualTo(200);
        assertThat(putJson("/api/work-orders/" + alarmOrderId + "/repair-record",
                repairRecordBody("原因", "措施", "结果", "1.00"), technicianToken,
                "future-alarm-record-0001", Map.of()).statusCode()).isEqualTo(200);
        assertThat(postJson("/api/work-orders/" + alarmOrderId + "/submit-acceptance", null,
                technicianToken, "future-alarm-submit-0001", Map.of()).statusCode()).isEqualTo(200);
        HttpResponse<String> accepted = postJson(
                "/api/work-orders/" + alarmOrderId + "/acceptance",
                "{\"result\":\"passed\",\"comment\":\"立即验收\"}", operatorToken,
                "future-alarm-accept-0001", Map.of());
        assertThat(accepted.statusCode()).isEqualTo(200);
        DowntimeRecord endedAlarmDowntime = downtimeRepository.downtimes().stream()
                .filter(item -> item.id() == alarmDowntime.id())
                .findFirst().orElseThrow();
        assertThat(endedAlarmDowntime.status()).isEqualTo("ended");
        assertThat(endedAlarmDowntime.startedAt()).isEqualTo(T0);
        assertThat(endedAlarmDowntime.endedAt()).isEqualTo(T0);
        assertThat(endedAlarmDowntime.endedAt()).isAfterOrEqualTo(endedAlarmDowntime.startedAt());
        RepairCycleRecord cycle = cyclesFor(alarmOrderId).getFirst();
        assertThat(cycle.startedAt()).isEqualTo(T0);
        assertThat(cycle.endedAt()).isEqualTo(T0);
        assertThat(cycle.pauseSeconds()).isZero();
    }

    private String manualReportBody(long equipmentId, String faultTypeCode, String description,
                                    boolean isDowntime, String occurredAt) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("equipment_id", equipmentId);
        body.put("fault_type_code", faultTypeCode);
        body.put("description", description);
        body.put("is_downtime", isDowntime);
        if (occurredAt != null) {
            body.put("occurred_at", occurredAt);
        }
        return jsonMapper.writeValueAsString(body);
    }

    private String simulatedAlarmBody(String occurredAt, String faultTypeCode, boolean isDowntime) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("occurred_at", occurredAt);
        body.put("fault_type_code", faultTypeCode);
        body.put("raw_fault_text", faultTypeCode + "-告警文本");
        body.put("is_downtime", isDowntime);
        return jsonMapper.writeValueAsString(body);
    }

    private List<PauseRecord> pausesFor(long workOrderId) {
        return repairRepository.allPauses().stream()
                .filter(pause -> pause.workOrderId() == workOrderId)
                .toList();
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

    private List<Map<String, Object>> fullFailedChecks(String failedCode) {
        List<Map<String, Object>> checks = new ArrayList<>();
        for (String code : FULL_BLOCKING) {
            checks.add(check(code, !code.equals(failedCode), code + "-证据"));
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

    private HttpResponse<String> putBytes(String path, byte[] body, String bearerToken,
                                          String idempotencyKey, Map<String, String> headers) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofByteArray(body));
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
    private List<Map<String, Object>> maps(Object value) {
        return (List<Map<String, Object>>) value;
    }

    private Map<String, Object> permitCheck(Map<String, Object> permit, String code) {
        return maps(permit.get("checks")).stream()
                .filter(item -> code.equals(item.get("check_code")))
                .findFirst()
                .orElseThrow();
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
