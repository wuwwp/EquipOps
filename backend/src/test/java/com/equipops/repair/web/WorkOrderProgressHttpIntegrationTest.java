package com.equipops.repair.web;

import static com.equipops.testsupport.TestValues.jsonWithInvalidUtf8Byte;
import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.equipops.catalog.CatalogRepository.ActiveDowntimeRecord;
import com.equipops.downtime.DowntimeRepository.DowntimeRecord;
import com.equipops.inventory.InventoryRepository.ReservationRecord;
import com.equipops.inventory.InventoryRepository.SparePartRecord;
import com.equipops.inventory.InventoryRepository.StockMovementRecord;
import com.equipops.permit.PermitRepository;
import com.equipops.repair.RepairRepository.PauseRecord;
import com.equipops.repair.RepairRepository.RepairCycleRecord;
import com.equipops.shared.audit.AuditEntry;
import com.equipops.shared.canonical.HashService;
import com.equipops.shared.idempotency.IdempotencyRecord;
import com.equipops.shared.security.Role;
import com.equipops.testsupport.InMemoryHttpTestSupport;
import com.equipops.testsupport.DomainAssertions;
import com.equipops.testsupport.JsonAssertions;
import com.equipops.testsupport.OpenApiSchemaValidator;
import com.equipops.testsupport.InMemoryWorkOrderRepository.StatusHistoryEntry;
import com.equipops.testsupport.TransactionalHttpTestConfig;
import com.equipops.workorder.WorkOrderRepository.WorkOrderActionState;
import com.equipops.workorder.WorkOrderRepository.WorkOrderRecord;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                        + "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration,"
                        + "com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration",
                "JWT_SECRET=test-repair-jwt-secret-at-least-32-bytes-long"
        })
@Import(TransactionalHttpTestConfig.class)
class WorkOrderProgressHttpIntegrationTest extends InMemoryHttpTestSupport {

    private static final Instant T0_PLUS_5M = InMemoryHttpTestSupport.T0.plus(Duration.ofMinutes(5));
    private static final long EQUIPMENT_A = 100L;
    private static final long EQUIPMENT_C = 200L;
    private static final long EQUIPMENT_B = 300L;
    private static final List<String> FULL_BLOCKING = List.of(
            "loto", "energy_isolation", "technician_qualified",
            "work_instruction_approved", "key_equipment_permit");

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
    private long pausePartId;

    @BeforeEach
    void setUpFixtures() {
        operatorId = addUser("operator1", "演示操作工", Role.OPERATOR, "workshop_1");
        technicianId = addUser("technician1", "演示维修工", Role.TECHNICIAN, "workshop_1");
        otherTechnicianId = addUser("technician2", "另一维修工", Role.TECHNICIAN, "workshop_1");
        supervisorId = addUser("supervisor1", "演示维修主管", Role.SUPERVISOR, null);
        storekeeperId = addUser("storekeeper1", "演示备件员", Role.STOREKEEPER, null);
        operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        otherTechnicianToken = token(otherTechnicianId, "technician2", Role.TECHNICIAN, "workshop_1");
        supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        storekeeperToken = token(storekeeperId, "storekeeper1", Role.STOREKEEPER, null);

        catalogRepository.addEquipment(equipment(EQUIPMENT_A, "CP-01-001", "1号空压机", "A"));
        catalogRepository.addEquipment(equipment(EQUIPMENT_C, "CP-01-002", "2号空压机", "C"));
        catalogRepository.addEquipment(equipment(EQUIPMENT_B, "CP-01-003", "3号空压机", "B"));
        catalogRepository.addFaultType(
                faultType("overheat", "排气温度高", "urgent", "E057", "高温", "排气温度高"), true);
        catalogRepository.addFaultType(
                faultType("noise", "异常噪声", "medium", "E034", "异响", "噪声"), true);
        catalogRepository.addFaultType(
                faultType("vibration", "振动异常", "medium", "E058", "振动大", "振动异常"), true);
        pausePartId = inventoryRepository.addSparePart("SP-PAUSE-FIX", "暂停缺料件", "个",
                new BigDecimal("0.00"), new BigDecimal("0.00"), "CNY", new BigDecimal("1.00"), T0, T0);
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

        assertOrderEndpointAccessRules(false, startPath, "start", startBody, "start",
                List.of(operatorToken, supervisorToken, storekeeperToken), true, true);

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
        assertValidationRejected(invalidBodies, false, startPath, technicianToken,
                "start-valid-0001", false);
        HttpResponse<String> missingBody = postJson(startPath, null, technicianToken,
                "start-valid-0002", Map.of());
        assertError(missingBody, 400, "VALIDATION_ERROR");
        HttpResponse<String> missingKey = postJson(startPath, startBody, technicianToken, null, Map.of());
        assertError(missingKey, 400, "IDEMPOTENCY_KEY_REQUIRED");
        assertWorkOrderStatus(workOrderId, "accepted");
        assertThat(repairRepository.allCycles()).isEmpty();
        assertThat(historyFor(workOrderId)).hasSize(3);
        assertThat(auditsWithAction("work_order.started")).isEmpty();
        assertThat(auditsWithAction("work_order.start_rejected")).isEmpty();
        assertThat(auditsWithAction("work_order.transition_rejected")).isEmpty();
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> record.endpoint().equals("POST /api/work-orders/{id}/start"));

        HttpResponse<String> staleVersion = postJson(startPath, startBody(1), technicianToken,
                "start-key-0002", Map.of());
        assertError(staleVersion, 409, "PERMIT_VERSION_CONFLICT");
        assertWorkOrderStatus(workOrderId, "accepted");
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
        assertWorkOrderEnvelope(startedBody, workOrderId, "in_progress",
                "2026-12-17T01:00:00Z", "repair_cycle");
        Map<String, Object> cycle = map(startedBody.get("repair_cycle"));
        long cycleId = longValue(cycle, "id");
        assertThat(cycle.keySet()).containsExactlyInAnyOrder(
                "id", "work_order_id", "cycle_no", "started_at", "ended_at",
                "pause_seconds", "is_rework", "created_at", "repair_record");
        assertThat(longValue(cycle, "work_order_id")).isEqualTo(workOrderId);
        assertThat(intValue(cycle, "cycle_no")).isEqualTo(1);
        assertThat(longValue(cycle, "pause_seconds")).isZero();
        assertThat(cycle)
                .containsEntry("started_at", "2026-12-17T01:00:00Z")
                .containsEntry("ended_at", null)
                .containsEntry("is_rework", false)
                .containsEntry("created_at", "2026-12-17T01:00:00Z")
                .containsEntry("repair_record", null);

        WorkOrderActionState state = workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow();
        assertThat(state.status()).isEqualTo("in_progress");
        assertThat(state.startRepairAt()).isEqualTo(T0);
        assertThat(state.acceptedAt()).isEqualTo(T0);
        assertThat(state.updatedAt()).isEqualTo(T0);
        assertEquipmentStatus(EQUIPMENT_A, "maintenance");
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
        assertAuditHeader(startAudit, technicianId, "technician", workOrderId, "trace-start-0001");
        assertThat(startAudit.after().keySet()).containsExactlyInAnyOrder(
                "status", "repair_cycle_id", "cycle_no", "is_rework",
                "permit_version", "start_repair_at");
        assertThat(startAudit.before()).containsEntry("status", "accepted");
        assertThat(startAudit.after())
                .containsEntry("status", "in_progress")
                .containsEntry("repair_cycle_id", cycleId)
                .containsEntry("cycle_no", 1)
                .containsEntry("is_rework", false)
                .containsEntry("permit_version", 2)
                .containsEntry("start_repair_at", T0);
        assertThat(startAudit.createdAt()).isEqualTo(T0);

        assertIdempotencyRecord("POST /api/work-orders/{id}/start", "start-key-0001",
                technicianId, "POST", startPath, startBody);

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
        assertError(floatReplay, 400, "VALIDATION_ERROR");
        assertThat(repairRepository.allCycles()).hasSize(1);
        assertThat(auditsWithAction("work_order.started")).hasSize(1);

        HttpResponse<String> conflict = postJson(startPath, startBody(1), technicianToken,
                "start-key-0001", Map.of());
        assertError(conflict, 409, "IDEMPOTENCY_KEY_CONFLICT");

        HttpResponse<String> invalidStartUtf8 = postBytes(startPath,
                jsonWithInvalidUtf8Byte("{\"expected_permit_version\":\"", "\"}"),
                technicianToken, "start-key-0001", Map.of());
        assertError(invalidStartUtf8, 400, "VALIDATION_ERROR");
        assertThat(repairRepository.allCycles()).hasSize(1);
        assertThat(startRejectedAuditsFor(workOrderId)).hasSize(1);

        HttpResponse<String> secondStart = postJson(startPath, startBody, technicianToken,
                "start-key-0003", Map.of());
        assertError(secondStart, 409, "INVALID_TRANSITION");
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
    void reporterTechnicianCannotExecuteAssignedWritesOnAnotherTechniciansOrder() throws Exception {
        long workOrderId = 9901L;
        workOrderRepository.seedExistingOrder(new WorkOrderRecord(
                workOrderId, "WO-20261217-9901", EQUIPMENT_A, "air_compressor", "A",
                "manual_report", "overheat", null, "urgent", "accepted",
                "报修人只读工单", "种子", false, technicianId, T0));
        workOrderRepository.seedActionState(
                workOrderId, otherTechnicianId, supervisorId, T0, T0, T0);
        workOrderRepository.insertInitialStatusHistory(workOrderId, "accepted", technicianId, T0);
        permitRepository.insertPermit(workOrderId, 1, "full", "RELEASE", T0, supervisorId, T0);

        assertThat(get("/api/work-orders/" + workOrderId, technicianToken).statusCode()).isEqualTo(200);
        String basePath = "/api/work-orders/" + workOrderId;
        assertError(postJson(basePath + "/start", startBody(1), technicianToken,
                "reporter-start-0001", Map.of()), 404, "NOT_FOUND");
        assertError(postJson(basePath + "/pause", pauseBody(pausePartId, "等待滤芯"), technicianToken,
                "reporter-pause-0001", Map.of()), 404, "NOT_FOUND");
        assertError(postJson(basePath + "/continue-repair", continueBody(1, 1), technicianToken,
                "reporter-continue-0001", Map.of()), 404, "NOT_FOUND");
        assertError(putJson(basePath + "/repair-record",
                repairRecordBody("原因", "措施", "结果", "1.00"), technicianToken,
                "reporter-record-0001", Map.of()), 404, "NOT_FOUND");

        WorkOrderActionState unchanged = workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow();
        assertThat(unchanged.status()).isEqualTo("accepted");
        assertThat(unchanged.assignedTo()).isEqualTo(otherTechnicianId);
        assertThat(cyclesFor(workOrderId)).isEmpty();
        assertThat(pausesFor(workOrderId)).isEmpty();
        assertThat(auditsWithAction("work_order.start_rejected")).isEmpty();
        assertThat(auditsWithAction("work_order.transition_rejected")).isEmpty();
        assertThat(auditsWithAction("work_order.started")).isEmpty();
        assertThat(auditsWithAction("work_order.paused")).isEmpty();
        assertThat(idempotencyStore.allRecords()).noneMatch(record ->
                record.idempotencyKey().startsWith("reporter-"));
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
        assertThat(intValue(cycle, "cycle_no")).isEqualTo(2);
        assertThat(longValue(cycle, "pause_seconds")).isZero();
        assertThat(cycle)
                .containsEntry("is_rework", true)
                .containsEntry("started_at", "2026-12-17T01:00:00Z")
                .containsEntry("ended_at", null);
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
        assertStartGateRejected(zeroVersionStart, noPermitOrderId, "SAFETY_PERMIT_NOT_RELEASED",
                0, 0, null, 1);

        HttpResponse<String> mismatchNoPermit = postJson(noPermitStart, startBody(1), technicianToken,
                "gate-mismatch-0001", Map.of());
        assertStartGateRejected(mismatchNoPermit, noPermitOrderId, "PERMIT_VERSION_CONFLICT",
                1, 0, null, 2);
        assertThat(repairRepository.allCycles()).hasSize(2);

        long cOrderId = prepareAcceptedOrder(EQUIPMENT_C, "overheat", "C 类", false, false, 0);
        String cConfirm = "/api/work-orders/" + cOrderId + "/safety-confirmations";
        String cStart = "/api/work-orders/" + cOrderId + "/start";
        assertThat(postJson(cConfirm, cConfirmBody(0, false, "未挂牌"), technicianToken,
                "gate-c-0001", Map.of()).statusCode()).isEqualTo(200);
        HttpResponse<String> holdStart = postJson(cStart, startBody(1), technicianToken,
                "gate-c-0002", Map.of());
        assertStartGateRejected(holdStart, cOrderId, "SAFETY_PERMIT_NOT_RELEASED",
                1, 1, "HOLD", 1);

        long cOrder2 = prepareAcceptedOrder(EQUIPMENT_C, "noise", "C 类放行", false, false, 0);
        String cConfirm2 = "/api/work-orders/" + cOrder2 + "/safety-confirmations";
        String cStart2 = "/api/work-orders/" + cOrder2 + "/start";
        assertThat(postJson(cConfirm2, cConfirmBody(0, true, "已挂牌"), technicianToken,
                "gate-c2-0001", Map.of()).statusCode()).isEqualTo(200);
        assertThat(postJson(cConfirm2, cConfirmBody(1, false, "重新未挂牌"), technicianToken,
                "gate-c2-0002", Map.of()).statusCode()).isEqualTo(200);
        HttpResponse<String> staleAfterPermitChange = postJson(cStart2, startBody(1), technicianToken,
                "gate-c2-0003", Map.of());
        assertStartGateRejected(staleAfterPermitChange, cOrder2, "PERMIT_VERSION_CONFLICT",
                1, 2, "HOLD", 1);
        HttpResponse<String> notReleasedCurrent = postJson(cStart2, startBody(2), technicianToken,
                "gate-c2-0004", Map.of());
        assertStartGateRejected(notReleasedCurrent, cOrder2, "SAFETY_PERMIT_NOT_RELEASED",
                2, 2, "HOLD", 2);
        assertThat(postJson(cConfirm2, cConfirmBody(2, true, "再次挂牌"), technicianToken,
                "gate-c2-0005", Map.of()).statusCode()).isEqualTo(200);
        HttpResponse<String> cStarted = postJson(cStart2, startBody(3), technicianToken,
                "gate-c2-0006", Map.of());
        assertThat(cStarted.statusCode()).isEqualTo(200);
        assertEquipmentStatus(EQUIPMENT_C, "running");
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
        assertStartGateRejected(approvalStartResponse, approvalOrderId, "SAFETY_PERMIT_NOT_RELEASED",
                2, 2, "APPROVAL_REQUIRED", 1);

        long assignedOrderId = 710L;
        workOrderRepository.seedExistingOrder(new WorkOrderRecord(
                assignedOrderId, "WO-20261217-0710", EQUIPMENT_B, "air_compressor", "B",
                "manual_report", "overheat", null, "high", "assigned",
                "CP-01-003 排气温度高", "已派单工单", false, operatorId, T0));
        workOrderRepository.seedActionState(
                assignedOrderId, technicianId, supervisorId, T0, null, T0);
        HttpResponse<String> assignedStart = postJson("/api/work-orders/" + assignedOrderId + "/start",
                startBody(0), technicianToken, "gate-assigned-0001", Map.of());
        assertError(assignedStart, 409, "INVALID_TRANSITION");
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

        assertOrderEndpointAccessRules(true, recordPath, "repair-record", firstBody, "record",
                List.of(operatorToken, supervisorToken, storekeeperToken), false, false);
        HttpResponse<String> missingKey = putJson(recordPath, firstBody, technicianToken, null, Map.of());
        assertError(missingKey, 400, "IDEMPOTENCY_KEY_REQUIRED");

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
        assertValidationRejected(invalidBodies, true, recordPath, technicianToken,
                "record-valid-0001", true);
        byte[] invalidRecordUtf8 = jsonWithInvalidUtf8Byte(
                "{\"cause\":\"电机", "\",\"measures\":\"更换轴承并润滑\","
                        + "\"test_result\":\"运行30分钟温度正常\",\"labor_hours\":\"1.50\"}");
        HttpResponse<String> invalidUtf8Record = putBytes(recordPath, invalidRecordUtf8,
                technicianToken, "record-utf8-0001", Map.of());
        assertError(invalidUtf8Record, 400, "VALIDATION_ERROR");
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
        assertWorkOrderStatus(workOrderId, "in_progress");
        assertThat(auditsWithAction("work_order.repair_record_saved")).isEmpty();
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> record.endpoint().equals("PUT /api/work-orders/{id}/repair-record"));

        long acceptedOrderId = prepareAcceptedOrder(EQUIPMENT_C, "overheat", "已接单未开工",
                false, false, 0);
        HttpResponse<String> wrongState = putJson(
                "/api/work-orders/" + acceptedOrderId + "/repair-record", firstBody,
                technicianToken, "record-state-0001", Map.of());
        assertError(wrongState, 409, "INVALID_TRANSITION");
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
        long recordId = longValue(createdRecord, "id");
        long cycleId = longValue(createdRecord, "repair_cycle_id");
        assertThat(createdRecord.keySet()).containsExactlyInAnyOrder(
                "id", "work_order_id", "repair_cycle_id", "cause", "measures",
                "test_result", "labor_hours", "submitted_by", "submitted_at",
                "created_at", "updated_at");
        assertThat(longValue(createdRecord, "work_order_id")).isEqualTo(workOrderId);
        assertThat(longValue(createdRecord, "submitted_by")).isEqualTo(technicianId);
        assertThat(createdRecord)
                .containsEntry("cause", "电机过热")
                .containsEntry("measures", "更换轴承并润滑")
                .containsEntry("test_result", "运行30分钟温度正常")
                .containsEntry("labor_hours", "1.50")
                .containsEntry("submitted_at", "2026-12-17T01:00:00Z")
                .containsEntry("created_at", "2026-12-17T01:00:00Z")
                .containsEntry("updated_at", "2026-12-17T01:00:00Z");

        List<AuditEntry> recordAudits = auditsWithAction("work_order.repair_record_saved");
        assertThat(recordAudits).hasSize(1);
        AuditEntry firstAudit = recordAudits.getFirst();
        assertAuditHeader(firstAudit, technicianId, "technician", workOrderId, "trace-record-0001");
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
        assertThat(firstAudit.createdAt()).isEqualTo(T0);

        assertIdempotencyRecord("PUT /api/work-orders/{id}/repair-record", "record-key-0001",
                technicianId, "PUT", recordPath, firstBody);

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
        assertError(conflict, 409, "IDEMPOTENCY_KEY_CONFLICT");

        clock.setInstant(T0_PLUS_5M);
        HttpResponse<String> updated = putJson(recordPath,
                repairRecordBody("电机过热", "更换轴承、润滑并复测", "运行1小时温度正常", "2.25"),
                technicianToken, "record-key-0002", Map.of("X-Trace-Id", "trace-record-0002"));
        assertThat(updated.statusCode()).isEqualTo(200);
        Map<String, Object> updatedRecord = map(json(updated).get("repair_record"));
        assertThat(longValue(updatedRecord, "id")).isEqualTo(recordId);
        assertThat(updatedRecord)
                .containsEntry("labor_hours", "2.25")
                .containsEntry("created_at", "2026-12-17T01:00:00Z")
                .containsEntry("submitted_at", "2026-12-17T01:05:00Z")
                .containsEntry("updated_at", "2026-12-17T01:05:00Z");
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
        assertThat(longRecord)
                .containsEntry("cause", longCause)
                .containsEntry("test_result", longTestResult);
        AuditEntry longAudit = auditsWithAction("work_order.repair_record_saved").getLast();
        String auditCause = (String) longAudit.after().get("cause");
        String auditTestResult = (String) longAudit.after().get("test_result");
        assertThat(auditCause.codePointCount(0, auditCause.length())).isEqualTo(500);
        assertThat(auditCause).isEqualTo("😀".repeat(500));
        assertThat(auditTestResult.codePointCount(0, auditTestResult.length())).isEqualTo(500);
        assertThat(auditTestResult).isEqualTo("测".repeat(500));
        assertThat(longAudit.after())
                .containsEntry("measures", "更换部件")
                .containsEntry("truncated_fields", List.of("cause", "test_result"));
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
        assertEquipmentStatus(EQUIPMENT_A, "down");
        catalogRepository.addActiveDowntime(EQUIPMENT_A,
                new ActiveDowntimeRecord(1L, T0, "排气温度高", "active"));
        catalogRepository.linkActiveDowntimeWorkOrder(EQUIPMENT_A, downtimeOrderId);

        dispatchAndAccept(nonDowntimeOrderId);
        confirmAndRelease(nonDowntimeOrderId, false);
        HttpResponse<String> nonDowntimeStart = postJson(
                "/api/work-orders/" + nonDowntimeOrderId + "/start", startBody(2),
                technicianToken, "linked-start-0001", Map.of());
        assertThat(nonDowntimeStart.statusCode()).isEqualTo(200);
        assertWorkOrderStatus(nonDowntimeOrderId, "in_progress");
        assertThat(cyclesFor(nonDowntimeOrderId)).hasSize(1);
        assertEquipmentStatus(EQUIPMENT_A, "down");

        dispatchAndAccept(downtimeOrderId);
        confirmAndRelease(downtimeOrderId, false);
        HttpResponse<String> downtimeStart = postJson(
                "/api/work-orders/" + downtimeOrderId + "/start", startBody(2),
                technicianToken, "linked-start-0002", Map.of());
        assertThat(downtimeStart.statusCode()).isEqualTo(200);
        assertWorkOrderStatus(downtimeOrderId, "in_progress");
        assertThat(cyclesFor(downtimeOrderId)).hasSize(1);
        assertEquipmentStatus(EQUIPMENT_A, "maintenance");
    }

    @Test
    void pauseValidatesRequestRolePermitAndWritesPauseRowSnapshotHistoryAudit() throws Exception {
        long workOrderId = prepareAcceptedOrder(EQUIPMENT_A, "overheat", "设备高温", false, true, 0);
        String pausePath = "/api/work-orders/" + workOrderId + "/pause";
        String pauseBody = pauseBody(pausePartId, "等待滤芯");
        String reorderedBody = reorderedPauseBody(pausePartId, "等待滤芯");

        assertOrderEndpointAccessRules(false, pausePath, "pause", pauseBody, "pause",
                List.of(operatorToken, storekeeperToken), true, true);

        String tooManyPartsBody = "{\"reason\":\"waiting_parts\",\"parts\":["
                + java.util.stream.IntStream.rangeClosed(1, 21)
                        .mapToObj(index -> "{\"part_id\":" + index + ",\"quantity\":\"1.00\"}")
                        .collect(java.util.stream.Collectors.joining(","))
                + "]}";
        List<String> invalidBodies = List.of(
                "{}",
                "{\"reason\":\"other\"}",
                "{\"reason\":123}",
                "{\"reason\":null}",
                "{\"note\":\"x\"}",
                "{\"reason\":\"waiting_parts\",\"note\":\"等待滤芯\"}",
                "{\"reason\":\"waiting_parts\",\"note\":123}",
                "{\"reason\":\"waiting_parts\",\"note\":true}",
                "{\"reason\":\"waiting_parts\",\"note\":\"" + "中".repeat(201) + "\"}",
                "{\"reason\":\"waiting_parts\",\"note\":\"" + "😀".repeat(201) + "\"}",
                "{\"reason\":\"waiting_parts\",\"note\":\"等待滤芯\",\"parts\":[]}",
                "{\"reason\":\"waiting_parts\",\"note\":\"等待滤芯\",\"parts\":null}",
                "{\"reason\":\"waiting_parts\",\"note\":\"等待滤芯\",\"parts\":[{\"part_id\":" + pausePartId + ",\"quantity\":\"1.00\"},"
                        + "{\"part_id\":" + pausePartId + ",\"quantity\":\"1.00\"}]}",
                "{\"reason\":\"waiting_parts\",\"note\":\"等待滤芯\",\"parts\":[{\"part_id\":" + pausePartId + ",\"quantity\":\"0\"}]}",
                "{\"reason\":\"waiting_parts\",\"note\":\"等待滤芯\",\"parts\":[{\"part_id\":" + pausePartId + ",\"quantity\":\"-1.00\"}]}",
                "{\"reason\":\"waiting_parts\",\"note\":\"等待滤芯\",\"parts\":[{\"part_id\":" + pausePartId + ",\"quantity\":\"10000000000.00\"}]}",
                "{\"reason\":\"waiting_parts\",\"note\":\"等待滤芯\",\"parts\":[{\"part_id\":" + pausePartId + ",\"quantity\":\"1.001\"}]}",
                "{\"reason\":\"waiting_parts\",\"note\":\"等待滤芯\",\"parts\":[{\"part_id\":" + pausePartId + ",\"quantity\":\"abc\"}]}",
                "{\"reason\":\"waiting_parts\",\"note\":\"等待滤芯\",\"parts\":[{\"part_id\":null,\"quantity\":\"1.00\"}]}",
                "{\"reason\":\"waiting_parts\",\"note\":\"等待滤芯\",\"parts\":[{\"part_id\":" + pausePartId + ",\"quantity\":\"1.00\",\"extra\":1}]}",
                "{\"reason\":\"waiting_parts\",\"note\":\"等待滤芯\",\"parts\":[{\"part_id\":999999,\"quantity\":\"1.00\"}]}",
                tooManyPartsBody,
                "{\"reason\":\"waiting_parts\",\"extra\":true}",
                "{\"reason\":\"waiting_parts\",\"note\":null,\"extra\":1}",
                "[",
                "null");
        assertValidationRejected(invalidBodies, false, pausePath, technicianToken,
                "pause-valid-0001", false);
        HttpResponse<String> missingBody = postJson(pausePath, null, technicianToken,
                "pause-valid-0002", Map.of());
        assertError(missingBody, 400, "VALIDATION_ERROR");
        HttpResponse<String> missingKey = postJson(pausePath, pauseBody, technicianToken, null, Map.of());
        assertError(missingKey, 400, "IDEMPOTENCY_KEY_REQUIRED");
        assertWorkOrderStatus(workOrderId, "accepted");
        assertThat(pausesFor(workOrderId)).isEmpty();
        assertThat(historyFor(workOrderId)).hasSize(3);
        assertThat(auditsWithAction("work_order.paused")).isEmpty();
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> record.endpoint().equals("POST /api/work-orders/{id}/pause"));
        byte[] invalidPauseUtf8 = jsonWithInvalidUtf8Byte(
                "{\"reason\":\"waiting_parts\",\"note\":\"", "\"}");
        HttpResponse<String> invalidUtf8NoKey = postBytes(pausePath, invalidPauseUtf8,
                technicianToken, null, Map.of());
        assertError(invalidUtf8NoKey, 400, "IDEMPOTENCY_KEY_REQUIRED");
        HttpResponse<String> invalidUtf8Pause = postBytes(pausePath, invalidPauseUtf8,
                technicianToken, "pause-utf8-0001", Map.of());
        assertError(invalidUtf8Pause, 400, "VALIDATION_ERROR");
        assertWorkOrderStatus(workOrderId, "accepted");
        assertThat(pausesFor(workOrderId)).isEmpty();
        assertThat(auditsWithAction("work_order.paused")).isEmpty();
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> record.endpoint().equals("POST /api/work-orders/{id}/pause"));

        long noPermitOrderId = prepareAcceptedOrder(EQUIPMENT_B, "noise", "无许可", false, false, 0);
        HttpResponse<String> noPermitPause = postJson("/api/work-orders/" + noPermitOrderId + "/pause",
                pauseBody, technicianToken, "pause-nopermit-0001", Map.of());
        assertError(noPermitPause, 409, "SAFETY_PERMIT_NOT_RELEASED");
        assertWorkOrderStatus(noPermitOrderId, "accepted");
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
        assertError(holdPause, 409, "SAFETY_PERMIT_NOT_RELEASED");
        assertWorkOrderStatus(holdOrderId, "accepted");
        assertThat(pausesFor(holdOrderId)).isEmpty();

        HttpResponse<String> paused = postJson(pausePath, pauseBody, technicianToken,
                "pause-key-0001", Map.of("X-Trace-Id", "trace-pause-0001"));
        assertThat(paused.statusCode()).isEqualTo(200);
        assertThat(paused.headers().firstValue("Idempotent-Replay")).isEmpty();
        Map<String, Object> pausedBody = json(paused);
        assertWorkOrderEnvelope(pausedBody, workOrderId, "paused",
                "2026-12-17T01:00:00Z", "pause_id", "parts");
        long pauseId = longValue(pausedBody, "pause_id");
        @SuppressWarnings("unchecked")
        Map<String, Object> pausedParts = (Map<String, Object>) ((List<?>) pausedBody.get("parts")).getFirst();
        JsonAssertions.assertFields(pausedParts,
                "part_id", pausePartId,
                "part_code", "SP-PAUSE-FIX",
                "part_name", "暂停缺料件",
                "unit", "个",
                "required_quantity", "1.00");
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
        assertAuditHeader(pauseAudit, technicianId, "technician", workOrderId, "trace-pause-0001");
        assertThat(pauseAudit.before()).containsExactlyInAnyOrderEntriesOf(Map.of("status", "accepted"));
        assertThat(pauseAudit.after().keySet()).containsExactlyInAnyOrder(
                "status", "paused_from_status", "pause_reason", "pause_note",
                "pause_started_at", "pause_id", "parts");
        assertThat(pauseAudit.after())
                .containsEntry("status", "paused")
                .containsEntry("paused_from_status", "accepted")
                .containsEntry("pause_reason", "waiting_parts")
                .containsEntry("pause_note", "等待滤芯")
                .containsEntry("pause_started_at", T0)
                .containsEntry("pause_id", pauseId);
        assertThat(pauseAudit.createdAt()).isEqualTo(T0);

        assertIdempotencyRecord("POST /api/work-orders/{id}/pause", "pause-key-0001",
                technicianId, "POST", pausePath, pauseBody);

        HttpResponse<String> replay = postJson(pausePath, reorderedBody, technicianToken,
                "pause-key-0001", Map.of());
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(replay)).isEqualTo(pausedBody);
        assertThat(pausesFor(workOrderId)).hasSize(1);
        assertThat(auditsWithAction("work_order.paused")).hasSize(1);

        HttpResponse<String> conflict = postJson(pausePath,
                pauseBody(pausePartId, "不同"), technicianToken,
                "pause-key-0001", Map.of());
        assertError(conflict, 409, "IDEMPOTENCY_KEY_CONFLICT");

        HttpResponse<String> secondPause = postJson(pausePath, pauseBody, technicianToken,
                "pause-key-0002", Map.of());
        assertError(secondPause, 409, "INVALID_TRANSITION");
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
                pauseBody(pausePartId, null), supervisorToken,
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
        assertWorkOrderStatus(supervisorOrderId, "paused");

        long longNoteOrderId = prepareAcceptedOrder(EQUIPMENT_C, "overheat", "长备注", false, true, 0);
        Map<String, Object> longNoteBody = new LinkedHashMap<>();
        longNoteBody.put("reason", "waiting_parts");
        longNoteBody.put("note", "😀".repeat(200));
        longNoteBody.put("parts", List.of(Map.of("part_id", pausePartId, "quantity", "1.00")));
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
                pauseBody(partId, "等滤芯"), technicianToken,
                "continue-setup-pause-0001", Map.of()).statusCode()).isEqualTo(200);
        String continuePath = "/api/work-orders/" + workOrderId + "/continue-repair";
        String continueBody = continueBodyFor(workOrderId, 2);

        assertOrderEndpointAccessRules(false, continuePath, "continue-repair", continueBody,
                "continue", List.of(operatorToken, storekeeperToken), true, true);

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
        assertValidationRejected(invalidBodies, false, continuePath, technicianToken,
                "continue-valid-0001", false);
        HttpResponse<String> missingBody = postJson(continuePath, null, technicianToken,
                "continue-valid-0002", Map.of());
        assertThat(missingBody.statusCode()).isEqualTo(400);
        HttpResponse<String> missingKey = postJson(continuePath, continueBody, technicianToken, null, Map.of());
        assertError(missingKey, 400, "IDEMPOTENCY_KEY_REQUIRED");
        assertWorkOrderStatus(workOrderId, "paused");
        assertThat(cyclesFor(workOrderId)).isEmpty();
        assertThat(auditsWithAction("work_order.resumed")).isEmpty();
        assertThat(idempotencyStore.allRecords()).noneMatch(
                record -> record.endpoint().equals("POST /api/work-orders/{id}/continue-repair"));

        HttpResponse<String> wrongVersion = postJson(continuePath, continueBodyFor(workOrderId, 1), technicianToken,
                "continue-version-0001", Map.of());
        assertError(wrongVersion, 409, "PERMIT_VERSION_CONFLICT");
        assertWorkOrderStatus(workOrderId, "paused");
        assertThat(cyclesFor(workOrderId)).isEmpty();

        permitRepository.insertPermit(workOrderId, 3, "full", "HOLD", T0, supervisorId, T0);
        HttpResponse<String> holdContinue = postJson(continuePath, continueBodyFor(workOrderId, 3), technicianToken,
                "continue-hold-0001", Map.of());
        assertError(holdContinue, 409, "SAFETY_PERMIT_NOT_RELEASED");
        assertWorkOrderStatus(workOrderId, "paused");
        assertThat(cyclesFor(workOrderId)).isEmpty();

        insertCompletePermit(workOrderId, 4, "RELEASE", T0, "full", technicianId);
        inventoryRepository.insertStockMovement(partId, null, null, "receive",
                new BigDecimal("2.00"), storekeeperId, "补货", T0);
        HttpResponse<String> noIssue = postJson(continuePath, continueBodyFor(workOrderId, 4), technicianToken,
                "continue-noissue-0001", Map.of());
        assertError(noIssue, 409, "CONTINUE_CONDITION_NOT_MET");
        assertWorkOrderStatus(workOrderId, "paused");
        assertThat(cyclesFor(workOrderId)).isEmpty();
        assertThat(auditsWithAction("work_order.resumed")).isEmpty();
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> record.idempotencyKey().equals("continue-noissue-0001"));

        inventoryRepository.insertStockMovement(partId, workOrderId, null, "issue",
                new BigDecimal("1.00"), storekeeperId, null, T0);
        Instant continueAt = T0.plusSeconds(120);
        clock.setInstant(continueAt);
        String finalContinueBody = continueBodyFor(workOrderId, 4);
        HttpResponse<String> continued = postJson(continuePath, finalContinueBody, technicianToken,
                "continue-key-0001", Map.of("X-Trace-Id", "trace-continue-0001"));
        assertThat(continued.statusCode()).isEqualTo(200);
        assertThat(continued.headers().firstValue("Idempotent-Replay")).isEmpty();
        Map<String, Object> continuedBody = json(continued);
        assertWorkOrderEnvelope(continuedBody, workOrderId, "in_progress",
                "2026-12-17T01:02:00Z", "repair_cycle");
        Map<String, Object> cycleBody = map(continuedBody.get("repair_cycle"));
        assertThat(cycleBody.keySet()).containsExactlyInAnyOrder(
                "id", "work_order_id", "cycle_no", "started_at", "ended_at",
                "pause_seconds", "is_rework", "created_at", "repair_record");
        assertThat(intValue(cycleBody, "cycle_no")).isEqualTo(1);
        assertThat(longValue(cycleBody, "pause_seconds")).isZero();
        assertThat(cycleBody)
                .containsEntry("started_at", "2026-12-17T01:02:00Z")
                .containsEntry("ended_at", null)
                .containsEntry("is_rework", false)
                .containsEntry("created_at", "2026-12-17T01:02:00Z")
                .containsEntry("repair_record", null);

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
        assertEquipmentStatus(EQUIPMENT_A, "maintenance");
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
        assertAuditHeader(resumedAudit, technicianId, "technician", workOrderId, "trace-continue-0001");
        assertThat(resumedAudit.before()).containsExactlyInAnyOrderEntriesOf(Map.of("status", "paused"));
        assertThat(resumedAudit.after().keySet()).containsExactlyInAnyOrder(
                "status", "pause_id", "confirmed_by", "conditions_unchanged", "permit_version",
                "pause_ended_at", "cycle_no", "pause_seconds", "start_repair_at",
                "parts_fulfilled");
        assertThat(resumedAudit.after())
                .containsEntry("status", "in_progress")
                .containsEntry("pause_id", pauseRow.id())
                .containsEntry("confirmed_by", technicianId)
                .containsEntry("conditions_unchanged", true)
                .containsEntry("permit_version", 4)
                .containsEntry("pause_ended_at", continueAt)
                .containsEntry("cycle_no", 1)
                .containsEntry("pause_seconds", 0L)
                .containsEntry("start_repair_at", continueAt);
        assertThat(resumedAudit.createdAt()).isEqualTo(continueAt);

        assertIdempotencyRecord("POST /api/work-orders/{id}/continue-repair", "continue-key-0001",
                technicianId, "POST", continuePath, finalContinueBody);

        HttpResponse<String> replay = postJson(continuePath, finalContinueBody,
                technicianToken, "continue-key-0001", Map.of());
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(replay)).isEqualTo(continuedBody);
        assertThat(repairRepository.allCycles()).hasSize(1);
        assertThat(auditsWithAction("work_order.resumed")).hasSize(1);
        HttpResponse<String> floatReplay = postJson(continuePath,
                "{\"expected_permit_version\":4.0}", technicianToken, "continue-key-0001", Map.of());
        assertError(floatReplay, 400, "VALIDATION_ERROR");
        assertThat(repairRepository.allCycles()).hasSize(1);
        assertThat(auditsWithAction("work_order.resumed")).hasSize(1);
        HttpResponse<String> conflict = postJson(continuePath, continueBody, technicianToken,
                "continue-key-0001", Map.of());
        assertError(conflict, 409, "IDEMPOTENCY_KEY_CONFLICT");
        HttpResponse<String> invalidContinueUtf8 = postBytes(continuePath,
                jsonWithInvalidUtf8Byte("{\"expected_permit_version\":\"", "\"}"),
                technicianToken, "continue-key-0001", Map.of());
        assertError(invalidContinueUtf8, 400, "VALIDATION_ERROR");
        assertThat(repairRepository.allCycles()).hasSize(1);
        assertThat(auditsWithAction("work_order.resumed")).hasSize(1);

        HttpResponse<String> secondContinue = postJson(continuePath, finalContinueBody, technicianToken,
                "continue-key-0002", Map.of());
        assertError(secondContinue, 409, "INVALID_TRANSITION");
        AuditEntry rejected = auditsWithAction("work_order.transition_rejected").getLast();
        assertThat(rejected.before()).containsEntry("status", "in_progress");
        assertThat(rejected.after())
                .containsEntry("attempted_action", "continue_repair")
                .containsEntry("expected_from", "paused")
                .containsEntry("to_status", null)
                .containsEntry("error_code", "INVALID_TRANSITION");

        long supervisorOrderId = prepareAcceptedOrder(EQUIPMENT_C, "overheat", "主管恢复", false, true, 0);
        assertThat(postJson("/api/work-orders/" + supervisorOrderId + "/pause",
                pauseBody(partId, null), technicianToken,
                "continue-sup-pause-0001", Map.of()).statusCode()).isEqualTo(200);
        inventoryRepository.insertStockMovement(partId, supervisorOrderId, null, "issue",
                new BigDecimal("1.00"), storekeeperId, null, continueAt);
        HttpResponse<String> supervisorContinue = postJson(
                "/api/work-orders/" + supervisorOrderId + "/continue-repair", continueBodyFor(supervisorOrderId, 1),
                supervisorToken, "continue-supervisor-0001", Map.of());
        assertThat(supervisorContinue.statusCode()).isEqualTo(200);
        assertThat(json(supervisorContinue).get("status")).isEqualTo("in_progress");
        AuditEntry supervisorAudit = auditsWithAction("work_order.resumed").getLast();
        assertThat(supervisorAudit.actorId()).isEqualTo(supervisorId);
        assertThat(supervisorAudit.actorRole()).isEqualTo("supervisor");
        assertThat(supervisorAudit.objectId()).isEqualTo(supervisorOrderId);
    }

    @Test
    void continuousPauseKeepsOpenSecondPauseAndContinueValidatesPauseIdWithReplay() throws Exception {
        long workOrderId = prepareAcceptedOrder(EQUIPMENT_C, "noise", "连续暂停与复工防重",
                false, true, 0);
        String pausePath = "/api/work-orders/" + workOrderId + "/pause";
        String continuePath = "/api/work-orders/" + workOrderId + "/continue-repair";

        HttpResponse<String> firstPause = postJson(pausePath,
                pauseBody(pausePartId, "第一次等件"), technicianToken,
                "two-pause-p0001", Map.of());
        assertThat(firstPause.statusCode()).isEqualTo(200);
        long firstPauseId = longValue(json(firstPause), "pause_id");

        // 暂停期间可重新确认并生成新版本，但不结束暂停、不清缺料、不建周期。
        HttpResponse<String> reconfirmed = postJson(
                "/api/work-orders/" + workOrderId + "/safety-confirmations",
                cConfirmBody(1, true, "已挂牌"), technicianToken,
                "two-pause-confirm-0001", Map.of());
        assertThat(reconfirmed.statusCode()).isEqualTo(200);
        Map<String, Object> reconfirmedBody = json(reconfirmed);
        assertThat(reconfirmedBody.get("status")).isEqualTo("paused");
        Map<String, Object> reconfirmedPermit = map(reconfirmedBody.get("permit"));
        assertThat(intValue(reconfirmedPermit, "version")).isEqualTo(2);
        assertThat(reconfirmedPermit.get("result")).isEqualTo("RELEASE");
        assertThat(reconfirmedPermit.get("valid_from")).isEqualTo(T0.toString());
        assertThat(reconfirmedPermit.get("valid_until"))
                .isEqualTo(Instant.parse("2026-12-17T08:00:00Z").toString());
        assertWorkOrderStatus(workOrderId, "paused");
        assertThat(pausesFor(workOrderId)).hasSize(1);
        assertThat(pausesFor(workOrderId).getFirst().endedAt()).isNull();
        assertThat(cyclesFor(workOrderId)).isEmpty();

        clock.setInstant(T0.plusSeconds(60));
        HttpResponse<String> missingIssue = postJson(continuePath, continueBodyFor(workOrderId, 2),
                technicianToken, "two-pause-noissue-0001", Map.of());
        assertError(missingIssue, 409, "CONTINUE_CONDITION_NOT_MET");
        assertWorkOrderStatus(workOrderId, "paused");
        assertThat(pausesFor(workOrderId).getFirst().endedAt()).isNull();
        assertThat(cyclesFor(workOrderId)).isEmpty();

        inventoryRepository.insertStockMovement(pausePartId, null, null, "receive",
                new BigDecimal("5.00"), storekeeperId, "补货", T0);
        Instant firstContinueAt = T0.plusSeconds(120);
        clock.setInstant(firstContinueAt);
        inventoryRepository.insertStockMovement(pausePartId, workOrderId, null, "issue",
                new BigDecimal("1.00"), storekeeperId, null, firstContinueAt);
        String firstContinueBody = continueBodyFor(workOrderId, 2);
        HttpResponse<String> firstContinue = postJson(continuePath, firstContinueBody,
                technicianToken, "two-pause-continue-0001", Map.of());
        assertThat(firstContinue.statusCode()).isEqualTo(200);
        Map<String, Object> firstContinueBodyJson = json(firstContinue);
        assertWorkOrderEnvelope(firstContinueBodyJson, workOrderId, "in_progress",
                firstContinueAt.toString(), "repair_cycle");
        assertThat(cyclesFor(workOrderId)).hasSize(1);
        assertThat(auditsWithAction("work_order.resumed")).hasSize(1);

        Instant secondPauseAt = T0.plusSeconds(300);
        clock.setInstant(secondPauseAt);
        HttpResponse<String> secondPause = postJson(pausePath,
                pauseBody(pausePartId, "第二次等件"), technicianToken,
                "two-pause-p0002", Map.of());
        assertThat(secondPause.statusCode()).isEqualTo(200);
        long secondPauseId = longValue(json(secondPause), "pause_id");
        assertThat(secondPauseId).isNotEqualTo(firstPauseId);
        assertThat(pausesFor(workOrderId)).hasSize(2);
        assertThat(pausesFor(workOrderId).get(1).endedAt()).isNull();

        List<String> invalidKeys = List.of(
                "two-pause-invalid-missing-pause",
                "two-pause-invalid-zero-pause",
                "two-pause-invalid-missing-confirm",
                "two-pause-invalid-false-confirm");
        List<String> invalidBodies = List.of(
                "{\"expected_permit_version\":2,\"conditions_unchanged\":true}",
                "{\"expected_permit_version\":2,\"expected_pause_id\":0,\"conditions_unchanged\":true}",
                "{\"expected_permit_version\":2,\"expected_pause_id\":" + secondPauseId + "}",
                "{\"expected_permit_version\":2,\"expected_pause_id\":" + secondPauseId
                        + ",\"conditions_unchanged\":false}");
        for (int i = 0; i < invalidBodies.size(); i++) {
            HttpResponse<String> invalid = postJson(continuePath, invalidBodies.get(i),
                    technicianToken, invalidKeys.get(i), Map.of());
            assertError(invalid, 400, "VALIDATION_ERROR");
        }
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> invalidKeys.contains(record.idempotencyKey()));
        assertWorkOrderStatus(workOrderId, "paused");
        assertThat(pausesFor(workOrderId).get(1).endedAt()).isNull();
        assertThat(cyclesFor(workOrderId)).hasSize(1);

        HttpResponse<String> stalePauseId = postJson(continuePath,
                continueBody(firstPauseId, 2), technicianToken,
                "two-pause-stale-0001", Map.of());
        assertError(stalePauseId, 409, "INVALID_TRANSITION");
        assertWorkOrderStatus(workOrderId, "paused");
        assertThat(pausesFor(workOrderId).get(1).endedAt()).isNull();
        assertThat(cyclesFor(workOrderId)).hasSize(1);
        assertThat(auditsWithAction("work_order.resumed")).hasSize(1);

        // 第一次暂停的旧请求同键同体重放：返回缓存，不闭合第二次暂停。
        HttpResponse<String> replay = postJson(continuePath, firstContinueBody,
                technicianToken, "two-pause-continue-0001", Map.of());
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(replay)).isEqualTo(firstContinueBodyJson);
        assertWorkOrderStatus(workOrderId, "paused");
        assertThat(pausesFor(workOrderId).get(1).endedAt()).isNull();
        assertThat(cyclesFor(workOrderId)).hasSize(1);
        assertThat(auditsWithAction("work_order.resumed")).hasSize(1);

        Instant secondContinueAt = T0.plusSeconds(600);
        clock.setInstant(secondContinueAt);
        inventoryRepository.insertStockMovement(pausePartId, workOrderId, null, "issue",
                new BigDecimal("1.00"), storekeeperId, null, secondContinueAt);
        HttpResponse<String> secondContinue = postJson(continuePath,
                continueBody(secondPauseId, 2), technicianToken,
                "two-pause-continue-0002", Map.of());
        assertThat(secondContinue.statusCode()).isEqualTo(200);
        assertThat(json(secondContinue).get("status")).isEqualTo("in_progress");
        assertThat(cyclesFor(workOrderId)).hasSize(1);
        assertThat(pausesFor(workOrderId).get(1).endedAt()).isEqualTo(secondContinueAt);
        assertThat(auditsWithAction("work_order.resumed")).hasSize(2);
    }

    @Test
    void pausePartsDetailAndInsufficientContinueExposeMissingPartsThenSatisfy() throws Exception {
        long workOrderId = prepareAcceptedOrder(EQUIPMENT_B, "noise", "缺料明细", false, true, 0);
        long partA = inventoryRepository.addSparePart("SP-PD-A", "缺料件A", "个",
                new BigDecimal("0.00"), new BigDecimal("0.00"), "CNY", new BigDecimal("1.00"), T0, T0);
        long partB = inventoryRepository.addSparePart("SP-PD-B", "缺料件B", "米",
                new BigDecimal("0.00"), new BigDecimal("0.00"), "CNY", new BigDecimal("2.00"), T0, T0);
        String pauseJson = "{\"reason\":\"waiting_parts\",\"note\":\"等两件\",\"parts\":["
                + "{\"part_id\":" + partA + ",\"quantity\":\"1.00\"},"
                + "{\"part_id\":" + partB + ",\"quantity\":\"2.00\"}]}";
        HttpResponse<String> paused = postJson("/api/work-orders/" + workOrderId + "/pause",
                pauseJson, technicianToken, "parts-detail-pause-0001", Map.of());
        assertThat(paused.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("PauseWorkOrderResponse", paused.body());
        Map<String, Object> pausedBody = json(paused);
        long pauseId = longValue(pausedBody, "pause_id");
        List<?> responseParts = (List<?>) pausedBody.get("parts");
        assertThat(responseParts).hasSize(2);
        JsonAssertions.assertFields(map(responseParts.get(0)),
                "part_id", partA, "part_code", "SP-PD-A", "part_name", "缺料件A",
                "unit", "个", "required_quantity", "1.00");
        JsonAssertions.assertFields(map(responseParts.get(1)),
                "part_id", partB, "part_code", "SP-PD-B", "part_name", "缺料件B",
                "unit", "米", "required_quantity", "2.00");

        Map<String, Object> technicianDetail = json(get("/api/work-orders/" + workOrderId, technicianToken));
        Map<String, Object> technicianPause = map(technicianDetail.get("pause"));
        JsonAssertions.assertFields(technicianPause,
                "pause_id", pauseId, "reason", "waiting_parts", "note", "等两件",
                "started_at", "2026-12-17T01:00:00Z");
        List<?> technicianParts = (List<?>) technicianPause.get("parts");
        assertThat(technicianParts).hasSize(2);
        JsonAssertions.assertFields(map(technicianParts.get(0)),
                "part_id", partA, "part_code", "SP-PD-A", "part_name", "缺料件A",
                "unit", "个", "required_quantity", "1.00", "issued_quantity", "0.00",
                "satisfied", false);
        JsonAssertions.assertFields(map(technicianParts.get(1)),
                "part_id", partB, "part_code", "SP-PD-B", "part_name", "缺料件B",
                "unit", "米", "required_quantity", "2.00", "issued_quantity", "0.00",
                "satisfied", false);
        Map<String, Object> supervisorPause = map(json(get("/api/work-orders/" + workOrderId,
                supervisorToken)).get("pause"));
        assertThat(longValue(supervisorPause, "pause_id")).isEqualTo(pauseId);

        inventoryRepository.insertStockMovement(partA, workOrderId, null, "issue",
                new BigDecimal("1.00"), storekeeperId, null, T0);
        String continuePath = "/api/work-orders/" + workOrderId + "/continue-repair";
        Map<String, Object> firstBlocked = assertError(postJson(continuePath, continueBodyFor(workOrderId, 2),
                technicianToken, "parts-detail-continue-0001", Map.of()),
                409, "CONTINUE_CONDITION_NOT_MET");
        Map<String, Object> firstDetails = map(firstBlocked.get("details"));
        assertThat(longValue(firstDetails, "pause_id")).isEqualTo(pauseId);
        List<?> firstMissing = (List<?>) firstDetails.get("missing_parts");
        assertThat(firstMissing).hasSize(1);
        JsonAssertions.assertFields(map(firstMissing.getFirst()),
                "part_id", partB, "part_code", "SP-PD-B", "required_quantity", "2.00",
                "issued_quantity", "0.00", "shortage", "2.00");
        assertWorkOrderStatus(workOrderId, "paused");
        assertThat(cyclesFor(workOrderId)).isEmpty();

        List<?> detailPartsAfterFirstIssue = (List<?>) map(json(get(
                "/api/work-orders/" + workOrderId, technicianToken)).get("pause")).get("parts");
        JsonAssertions.assertFields(map(detailPartsAfterFirstIssue.get(0)),
                "part_id", partA, "required_quantity", "1.00", "issued_quantity", "1.00",
                "satisfied", true);
        JsonAssertions.assertFields(map(detailPartsAfterFirstIssue.get(1)),
                "part_id", partB, "required_quantity", "2.00", "issued_quantity", "0.00",
                "satisfied", false);

        inventoryRepository.insertStockMovement(partB, workOrderId, null, "issue",
                new BigDecimal("1.00"), storekeeperId, null, T0);
        Map<String, Object> secondBlocked = assertError(postJson(continuePath, continueBodyFor(workOrderId, 2),
                technicianToken, "parts-detail-continue-0002", Map.of()),
                409, "CONTINUE_CONDITION_NOT_MET");
        Map<String, Object> secondDetails = map(secondBlocked.get("details"));
        JsonAssertions.assertFields(map(((List<?>) secondDetails.get("missing_parts")).getFirst()),
                "part_id", partB, "required_quantity", "2.00", "issued_quantity", "1.00",
                "shortage", "1.00");
        assertWorkOrderStatus(workOrderId, "paused");

        inventoryRepository.insertStockMovement(partB, workOrderId, null, "issue",
                new BigDecimal("1.00"), storekeeperId, null, T0);
        List<?> satisfiedParts = (List<?>) map(json(get(
                "/api/work-orders/" + workOrderId, technicianToken)).get("pause")).get("parts");
        assertThat(satisfiedParts).allSatisfy(item -> assertThat(map(item).get("satisfied")).isEqualTo(true));
        HttpResponse<String> resumed = postJson(continuePath, continueBodyFor(workOrderId, 2),
                technicianToken, "parts-detail-continue-0003", Map.of());
        assertThat(resumed.statusCode()).isEqualTo(200);
        assertWorkOrderStatus(workOrderId, "in_progress");
        AuditEntry resumeAudit = auditsWithAction("work_order.resumed").getFirst();
        List<?> fulfilled = (List<?>) resumeAudit.after().get("parts_fulfilled");
        assertThat(fulfilled).hasSize(2);
        DomainAssertions.assertFields(map(fulfilled.get(0)),
                "part_id", partA, "part_code", "SP-PD-A",
                "required_quantity", new BigDecimal("1.00"),
                "issued_quantity", new BigDecimal("1.00"));
        DomainAssertions.assertFields(map(fulfilled.get(1)),
                "part_id", partB, "part_code", "SP-PD-B",
                "required_quantity", new BigDecimal("2.00"),
                "issued_quantity", new BigDecimal("2.00"));
        assertThat(json(get("/api/work-orders/" + workOrderId, technicianToken)).get("pause")).isNull();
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
        long cycleId = longValue(map(json(started).get("repair_cycle")), "id");
        assertEquipmentStatus(EQUIPMENT_A, "maintenance");

        Instant firstPauseAt = T0.plusSeconds(300);
        clock.setInstant(firstPauseAt);
        permitRepository.insertPermit(workOrderId, 3, "full", "HOLD", firstPauseAt, supervisorId, firstPauseAt);
        HttpResponse<String> firstPause = postJson("/api/work-orders/" + workOrderId + "/pause",
                pauseBody(partId, "等零件"), technicianToken,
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
        assertEquipmentStatus(EQUIPMENT_A, "down");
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
                "/api/work-orders/" + workOrderId + "/continue-repair", continueBodyFor(workOrderId, 3),
                technicianToken, "inprog-continue-hold-0001", Map.of());
        assertError(wrongPermit, 409, "SAFETY_PERMIT_NOT_RELEASED");
        assertWorkOrderStatus(workOrderId, "paused");
        assertThat(pausesFor(workOrderId).getFirst().endedAt()).isNull();

        insertCompletePermit(workOrderId, 4, "RELEASE", firstContinueAt, "full", technicianId);
        HttpResponse<String> firstContinue = postJson(
                "/api/work-orders/" + workOrderId + "/continue-repair", continueBodyFor(workOrderId, 4),
                technicianToken, "inprog-continue-0001", Map.of("X-Trace-Id", "trace-inprog-continue-0001"));
        assertThat(firstContinue.statusCode()).isEqualTo(200);
        Map<String, Object> firstContinueBody = json(firstContinue);
        assertThat(firstContinueBody.get("status")).isEqualTo("in_progress");
        assertThat(firstContinueBody.get("updated_at")).isEqualTo("2026-12-17T01:08:00Z");
        Map<String, Object> cycleBody = map(firstContinueBody.get("repair_cycle"));
        assertThat(longValue(cycleBody, "id")).isEqualTo(cycleId);
        assertThat(intValue(cycleBody, "cycle_no")).isEqualTo(1);
        assertThat(longValue(cycleBody, "pause_seconds")).isEqualTo(180L);
        assertThat(cycleBody)
                .containsEntry("started_at", "2026-12-17T01:00:00Z")
                .containsEntry("ended_at", null)
                .containsEntry("is_rework", false)
                .containsEntry("created_at", "2026-12-17T01:00:00Z");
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
        assertEquipmentStatus(EQUIPMENT_A, "maintenance");
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_A).orElseThrow().updatedAt())
                .isEqualTo(firstContinueAt);
        assertThat(auditsWithAction("work_order.resumed")).hasSize(1);
        AuditEntry firstResumeAudit = auditsWithAction("work_order.resumed").getFirst();
        assertThat(firstResumeAudit.before()).containsExactlyInAnyOrderEntriesOf(Map.of("status", "paused"));
        assertThat(firstResumeAudit.after().keySet()).containsExactlyInAnyOrder(
                "status", "pause_id", "confirmed_by", "conditions_unchanged", "permit_version",
                "pause_ended_at", "cycle_no", "pause_seconds", "start_repair_at",
                "parts_fulfilled");
        assertThat(firstResumeAudit.after())
                .containsEntry("status", "in_progress")
                .containsEntry("pause_id", closedFirstPause.id())
                .containsEntry("confirmed_by", technicianId)
                .containsEntry("conditions_unchanged", true)
                .containsEntry("permit_version", 4)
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
                pauseBody(partId, "第二次等件"), technicianToken,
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
        assertEquipmentStatus(EQUIPMENT_A, "down");

        Instant secondContinueAt = T0.plusSeconds(660);
        clock.setInstant(secondContinueAt);
        inventoryRepository.insertStockMovement(partId, workOrderId, null, "issue",
                new BigDecimal("1.00"), storekeeperId, null, secondContinueAt);
        HttpResponse<String> secondContinue = postJson(
                "/api/work-orders/" + workOrderId + "/continue-repair", continueBodyFor(workOrderId, 4),
                technicianToken, "inprog-continue-0002", Map.of());
        assertThat(secondContinue.statusCode()).isEqualTo(200);
        Map<String, Object> secondContinueBody = json(secondContinue);
        Map<String, Object> secondCycleBody = map(secondContinueBody.get("repair_cycle"));
        assertThat(longValue(secondCycleBody, "id")).isEqualTo(cycleId);
        assertThat(intValue(secondCycleBody, "cycle_no")).isEqualTo(1);
        assertThat(longValue(secondCycleBody, "pause_seconds")).isEqualTo(240L);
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
        assertEquipmentStatus(EQUIPMENT_A, "maintenance");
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
        assertEquipmentStatus(EQUIPMENT_C, "down");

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
        assertError(insufficient, 409, "INSUFFICIENT_STOCK");
        assertThat(inventoryRepository.allReservations()).isEmpty();

        HttpResponse<String> paused = postJson("/api/work-orders/" + workOrderId + "/pause",
                pauseBody(partId, "缺滤芯"), technicianToken,
                "e2e-pause-0001", Map.of());
        assertThat(paused.statusCode()).isEqualTo(200);
        assertWorkOrderStatus(workOrderId, "paused");
        assertEquipmentStatus(EQUIPMENT_C, "down");
        assertThat(catalogRepository.findActiveDowntime(EQUIPMENT_C)).isPresent();
        assertThat(downtimeRepository.downtimes()).hasSize(1);
        assertThat(downtimeRepository.downtimes().getFirst().status()).isEqualTo("active");

        Instant replenishAt = T0.plusSeconds(600);
        clock.setInstant(replenishAt);
        HttpResponse<String> received = postJson("/api/spare-parts/" + partId + "/receive",
                "{\"quantity\":\"2.00\",\"note\":\"补货\"}", storekeeperToken,
                "e2e-receive-0001", Map.of());
        assertThat(received.statusCode()).isEqualTo(200);
        assertWorkOrderStatus(workOrderId, "paused");
        assertEquipmentStatus(EQUIPMENT_C, "down");

        HttpResponse<String> reserved = postJson("/api/work-orders/" + workOrderId + "/reservations",
                reserveBody(partId, "1.00"), technicianToken, "e2e-reserve-0002", Map.of());
        assertThat(reserved.statusCode()).isEqualTo(201);
        long reservationId = longValue(json(reserved), "id");
        assertWorkOrderStatus(workOrderId, "paused");
        assertThat(inventoryRepository.findSparePartById(partId).orElseThrow().reservedQuantity())
                .isEqualByComparingTo("1.00");

        HttpResponse<String> issued = postJson("/api/reservations/" + reservationId + "/issue",
                "{\"quantity\":\"1.00\"}", storekeeperToken, "e2e-issue-0001", Map.of());
        assertThat(issued.statusCode()).isEqualTo(200);
        assertWorkOrderStatus(workOrderId, "paused");

        Instant continueAt = T0.plusSeconds(720);
        clock.setInstant(continueAt);
        HttpResponse<String> continued = postJson("/api/work-orders/" + workOrderId + "/continue-repair",
                continueBodyFor(workOrderId, 1), technicianToken, "e2e-continue-0001",
                Map.of("X-Trace-Id", "trace-e2e-continue-0001"));
        assertThat(continued.statusCode()).isEqualTo(200);
        Map<String, Object> continuedBody = json(continued);
        assertThat(continuedBody.get("status")).isEqualTo("in_progress");
        Map<String, Object> cycleBody = map(continuedBody.get("repair_cycle"));
        assertThat(intValue(cycleBody, "cycle_no")).isEqualTo(1);
        assertThat(longValue(cycleBody, "pause_seconds")).isZero();
        assertThat(cycleBody)
                .containsEntry("started_at", "2026-12-17T01:12:00Z")
                .containsEntry("ended_at", null)
                .containsEntry("is_rework", false)
                .containsEntry("repair_record", null);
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
        assertEquipmentStatus(EQUIPMENT_C, "maintenance");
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
        assertHistoryStatuses(workOrderId,
                "pending_dispatch", "assigned", "accepted", "paused", "in_progress");

        clock.setInstant(T0.plusSeconds(840));
        assertThat(putJson("/api/work-orders/" + workOrderId + "/repair-record",
                repairRecordBody("滤芯堵塞", "更换空气滤芯", "运行正常", "1.00"),
                technicianToken, "e2e02-record-0001", Map.of()).statusCode()).isEqualTo(200);
        HttpResponse<String> submitted = postJson("/api/work-orders/" + workOrderId
                + "/submit-acceptance", null, technicianToken, "e2e02-submit-0001", Map.of());
        assertThat(submitted.statusCode()).isEqualTo(200);
        assertThat(json(submitted).get("status")).isEqualTo("pending_acceptance");
        assertWorkOrderStatus(workOrderId, "pending_acceptance");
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
        assertEquipmentStatus(EQUIPMENT_C, "running");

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
        assertHistoryStatuses(workOrderId, "pending_dispatch", "assigned", "accepted", "paused",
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
        assertPermitVersionAndResult(version1, 1, "HOLD");

        HttpResponse<String> blocked = postJson(startPath, startBody(1), technicianToken,
                "e2e05-start-blocked-0001", Map.of());
        assertStartGateRejected(blocked, workOrderId, "SAFETY_PERMIT_NOT_RELEASED",
                1, 1, "HOLD", 1);

        HttpResponse<String> reconfirmed = postJson(confirmPath,
                fullConfirmBody(1, fullSatisfiedChecks()), technicianToken,
                "e2e05-confirm-0002", Map.of());
        assertThat(reconfirmed.statusCode()).isEqualTo(200);
        Map<String, Object> version2 = map(json(reconfirmed).get("permit"));
        assertPermitVersionAndResult(version2, 2, "APPROVAL_REQUIRED");
        assertThat(permitCheck(version2, "loto").get("status")).isEqualTo("satisfied");

        HttpResponse<String> approved = postJson(reviewPath,
                reviewBody(2, List.of(
                        decision("shutdown_window", "approve", null),
                        decision("emergency_work_escalation", "approve", null))),
                supervisorToken, "e2e05-review-0001", Map.of());
        assertThat(approved.statusCode()).isEqualTo(200);
        Map<String, Object> version3 = map(json(approved).get("permit"));
        assertPermitVersionAndResult(version3, 3, "RELEASE");

        HttpResponse<String> started = postJson(startPath, startBody(3), technicianToken,
                "e2e05-start-0001", Map.of());
        assertThat(started.statusCode()).isEqualTo(200);
        assertThat(json(started).get("status")).isEqualTo("in_progress");
        assertThat(cyclesFor(workOrderId)).hasSize(1);
        assertThat(cyclesFor(workOrderId).getFirst().cycleNo()).isEqualTo(1);
        assertThat(auditsWithAction("work_order.started")).hasSize(1);
        assertThat(permitRepository.findAllPermits(workOrderId)).hasSize(3);
        assertHistoryStatuses(workOrderId, "pending_dispatch", "assigned", "accepted", "in_progress");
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
        assertPermitVersionAndResult(version1, 1, "APPROVAL_REQUIRED");
        assertThat(permitCheck(version1, "shutdown_window").get("status")).isEqualTo("pending");
        assertThat(permitCheck(version1, "emergency_work_escalation").get("status")).isEqualTo("pending");

        HttpResponse<String> release = postJson(approvedReview,
                reviewBody(1, List.of(
                        decision("shutdown_window", "approve", null),
                        decision("emergency_work_escalation", "approve", null))),
                supervisorToken, "a01-approve-review-0001", Map.of());
        assertThat(release.statusCode()).isEqualTo(200);
        Map<String, Object> version2 = map(json(release).get("permit"));
        assertPermitVersionAndResult(version2, 2, "RELEASE");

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
        assertPermitVersionAndResult(rejectedV2, 2, "APPROVAL_REQUIRED");
        assertThat(permitCheck(rejectedV2, "shutdown_window").get("status")).isEqualTo("rejected");
        assertThat(permitCheck(rejectedV2, "shutdown_window").get("review_comment"))
                .isEqualTo("缺少加班审批");
        assertThat(permitCheck(rejectedV2, "emergency_work_escalation").get("status"))
                .isEqualTo("approved");

        HttpResponse<String> blocked = postJson(rejectedStart, startBody(2), technicianToken,
                "a01-reject-start-0001", Map.of());
        assertStartGateRejected(blocked, rejectedOrderId, "SAFETY_PERMIT_NOT_RELEASED",
                2, 2, "APPROVAL_REQUIRED", 1);

        HttpResponse<String> reset = postJson(rejectedConfirm,
                fullConfirmBody(2, fullSatisfiedChecks()), technicianToken,
                "a01-reject-confirm-0002", Map.of());
        assertThat(reset.statusCode()).isEqualTo(200);
        Map<String, Object> resetV3 = map(json(reset).get("permit"));
        assertPermitVersionAndResult(resetV3, 3, "APPROVAL_REQUIRED");
        for (String code : List.of("shutdown_window", "emergency_work_escalation")) {
            Map<String, Object> approval = permitCheck(resetV3, code);
            assertThat(approval.get("status")).isEqualTo("pending");
            assertThat(approval).containsEntry("reviewed_by", null);
            assertThat(approval).containsEntry("reviewed_at", null);
            assertThat(approval).containsEntry("review_comment", null);
        }

        HttpResponse<String> reapproved = postJson(rejectedReview,
                reviewBody(3, List.of(
                        decision("shutdown_window", "approve", null),
                        decision("emergency_work_escalation", "approve", null))),
                supervisorToken, "a01-reject-review-0002", Map.of());
        assertThat(reapproved.statusCode()).isEqualTo(200);
        Map<String, Object> reapprovedV4 = map(json(reapproved).get("permit"));
        assertPermitVersionAndResult(reapprovedV4, 4, "RELEASE");

        HttpResponse<String> startedAfterReapproval = postJson(rejectedStart, startBody(4),
                technicianToken, "a01-reject-start-0002", Map.of());
        assertThat(startedAfterReapproval.statusCode()).isEqualTo(200);
        assertThat(json(startedAfterReapproval).get("status")).isEqualTo("in_progress");
        assertThat(cyclesFor(rejectedOrderId)).hasSize(1);
        assertThat(permitRepository.findAllPermits(rejectedOrderId)).hasSize(4);
    }

    private String pauseBody(long partId, String note) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("reason", "waiting_parts");
        body.put("note", note);
        body.put("parts", List.of(Map.of("part_id", partId, "quantity", "1.00")));
        try {
            return jsonMapper.writeValueAsString(body);
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    private String reorderedPauseBody(long partId, String note) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("parts", List.of(Map.of("quantity", "1.00", "part_id", partId)));
        body.put("note", note);
        body.put("reason", "waiting_parts");
        try {
            return jsonMapper.writeValueAsString(body);
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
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
        String pauseBody = pauseBody(partId, "等件");

        HttpResponse<String> firstPause = postJson("/api/work-orders/" + workOrderId + "/pause",
                pauseBody, technicianToken, "same-ms-pause-0001", Map.of());
        assertThat(firstPause.statusCode()).isEqualTo(200);
        PauseRecord firstPauseRow = pausesFor(workOrderId).getFirst();
        assertThat(firstPauseRow.startedAt()).isEqualTo(T0);
        assertThat(firstPauseRow.issueBaselineMovementId()).isZero();

        long firstIssueId = inventoryRepository.insertStockMovement(partId, workOrderId, null, "issue",
                new BigDecimal("1.00"), storekeeperId, null, T0);
        HttpResponse<String> firstContinue = postJson(
                "/api/work-orders/" + workOrderId + "/continue-repair", continueBodyFor(workOrderId, 2),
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
                "/api/work-orders/" + workOrderId + "/continue-repair", continueBodyFor(workOrderId, 2),
                technicianToken, "same-ms-continue-0002", Map.of());
        assertError(blockedContinue, 409, "CONTINUE_CONDITION_NOT_MET");
        assertThat(pausesFor(workOrderId).get(1).endedAt()).isNull();

        long secondIssueId = inventoryRepository.insertStockMovement(partId, workOrderId, null, "issue",
                new BigDecimal("1.00"), storekeeperId, null, T0);
        assertThat(secondIssueId).isGreaterThan(firstIssueId);
        HttpResponse<String> secondContinue = postJson(
                "/api/work-orders/" + workOrderId + "/continue-repair", continueBodyFor(workOrderId, 2),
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
                pauseBody(partId, "等件"), technicianToken,
                "pre-issue-pause-0001", Map.of());
        assertThat(pause.statusCode()).isEqualTo(200);
        assertThat(pausesFor(workOrderId).getFirst().issueBaselineMovementId())
                .isEqualTo(prePauseIssueId);

        HttpResponse<String> blocked = postJson(
                "/api/work-orders/" + workOrderId + "/continue-repair", continueBodyFor(workOrderId, 2),
                technicianToken, "pre-issue-continue-0001", Map.of());
        assertError(blocked, 409, "CONTINUE_CONDITION_NOT_MET");
        assertThat(pausesFor(workOrderId).getFirst().endedAt()).isNull();
        assertThat(cyclesFor(workOrderId)).isEmpty();

        long postPauseIssueId = inventoryRepository.insertStockMovement(
                partId, workOrderId, null, "issue", new BigDecimal("1.00"),
                storekeeperId, null, T0);
        assertThat(postPauseIssueId).isGreaterThan(prePauseIssueId);
        HttpResponse<String> resumed = postJson(
                "/api/work-orders/" + workOrderId + "/continue-repair", continueBodyFor(workOrderId, 2),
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
        assertEquipmentStatus(EQUIPMENT_C, "running");

        HttpResponse<String> merged = postJson("/api/work-orders",
                manualReportBody(EQUIPMENT_C, "overheat", "追加停机", true,
                        "2026-12-17T09:00:00+08:00"),
                operatorToken, "maint-merge-0001", Map.of());
        assertThat(merged.statusCode()).isEqualTo(200);
        assertThat(longValue(json(merged), "work_order_id")).isEqualTo(workOrderId);
        assertThat(json(merged).get("merged")).isEqualTo(true);
        assertThat(downtimeRepository.downtimes()).anyMatch(downtime ->
                downtime.equipmentId() == EQUIPMENT_C && "active".equals(downtime.status()));
        assertEquipmentStatus(EQUIPMENT_C, "maintenance");

        long partId = inventoryRepository.addSparePart("SP-MAINT-001", "维修件", "个",
                new BigDecimal("0.00"), new BigDecimal("0.00"), "CNY", new BigDecimal("1.00"), T0, T0);
        HttpResponse<String> paused = postJson("/api/work-orders/" + workOrderId + "/pause",
                pauseBody(partId, "等件"), technicianToken,
                "maint-pause-0001", Map.of());
        assertThat(paused.statusCode()).isEqualTo(200);
        assertEquipmentStatus(EQUIPMENT_C, "down");

        inventoryRepository.insertStockMovement(partId, workOrderId, null, "issue",
                new BigDecimal("1.00"), storekeeperId, null, T0);
        HttpResponse<String> resumed = postJson(
                "/api/work-orders/" + workOrderId + "/continue-repair", continueBodyFor(workOrderId, 1),
                technicianToken, "maint-continue-0001", Map.of());
        assertThat(resumed.statusCode()).isEqualTo(200);
        assertEquipmentStatus(EQUIPMENT_C, "maintenance");

        assertThat(putJson("/api/work-orders/" + workOrderId + "/repair-record",
                repairRecordBody("原因", "措施", "结果", "1.00"), technicianToken,
                "maint-record-0001", Map.of()).statusCode()).isEqualTo(200);
        HttpResponse<String> submitted = postJson(
                "/api/work-orders/" + workOrderId + "/submit-acceptance", null, technicianToken,
                "maint-submit-0001", Map.of());
        assertThat(submitted.statusCode()).isEqualTo(200);
        assertEquipmentStatus(EQUIPMENT_C, "down");

        catalogRepository.updateEquipmentStatus(EQUIPMENT_B, "retired", T0);
        HttpResponse<String> retiredReport = postJson("/api/work-orders",
                manualReportBody(EQUIPMENT_B, "noise", "退役设备停机", true,
                        "2026-12-17T09:00:00+08:00"),
                operatorToken, "maint-retired-0001", Map.of());
        assertThat(retiredReport.statusCode()).isEqualTo(201);
        assertEquipmentStatus(EQUIPMENT_B, "retired");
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
        assertThat(longValue(json(newDowntimeAlarm), "work_order_id")).isEqualTo(inProgressOrderId);
        assertThat(json(newDowntimeAlarm).get("merged")).isEqualTo(true);
        assertEquipmentStatus(EQUIPMENT_A, "maintenance");

        HttpResponse<String> downtimeAlarm = postJson(
                "/api/equipment/" + EQUIPMENT_C + "/simulated-alarms",
                simulatedAlarmBody("2026-12-17T09:00:00+08:00", "overheat", true),
                supervisorToken, "alarm-append-0001", Map.of());
        assertThat(downtimeAlarm.statusCode()).isEqualTo(201);
        assertEquipmentStatus(EQUIPMENT_C, "down");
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
        assertEquipmentStatus(EQUIPMENT_C, "down");

        HttpResponse<String> appendAlarm = postJson(
                "/api/equipment/" + EQUIPMENT_C + "/simulated-alarms",
                simulatedAlarmBody("2026-12-17T09:00:00+08:00", "noise", false),
                supervisorToken, "alarm-append-0002", Map.of());
        assertThat(appendAlarm.statusCode()).isEqualTo(201);
        assertThat(longValue(json(appendAlarm), "work_order_id")).isEqualTo(linkedInProgressOrderId);
        assertThat(json(appendAlarm).get("merged")).isEqualTo(true);
        assertEquipmentStatus(EQUIPMENT_C, "maintenance");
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
        insertCompletePermit(retiredOrderId, 1, "RELEASE", T0, "full", technicianId);
        HttpResponse<String> retiredStart = postJson(
                "/api/work-orders/" + retiredOrderId + "/start", startBody(1),
                technicianToken, "alarm-retired-start-0001", Map.of());
        assertThat(retiredStart.statusCode()).isEqualTo(200);
        assertEquipmentStatus(EQUIPMENT_B, "retired");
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
        insertCompletePermit(unlinkedOrderId, 1, "RELEASE", T0, "full", technicianId);
        catalogRepository.updateEquipmentStatus(EQUIPMENT_B, "running", T0);
        catalogRepository.addActiveDowntime(EQUIPMENT_B,
                new ActiveDowntimeRecord(77L, T0, "其他工单停机", "active"));
        catalogRepository.linkActiveDowntimeWorkOrder(EQUIPMENT_B, 999L);

        HttpResponse<String> started = postJson("/api/work-orders/" + unlinkedOrderId + "/start",
                startBody(1), technicianToken, "unlinked-start-0001", Map.of());
        assertThat(started.statusCode()).isEqualTo(200);
        assertEquipmentStatus(EQUIPMENT_B, "running");

        HttpResponse<String> paused = postJson("/api/work-orders/" + unlinkedOrderId + "/pause",
                pauseBody(pausePartId, "等件"), technicianToken,
                "unlinked-pause-0001", Map.of());
        assertThat(paused.statusCode()).isEqualTo(200);
        assertWorkOrderStatus(unlinkedOrderId, "paused");
        assertEquipmentStatus(EQUIPMENT_B, "running");
    }

    @Test
    void futureOccurredAtDowntimeClampsToOperationNowAndImmediateCloseHasNoNegativeIntervals()
            throws Exception {
        String futureOccurredAt = "2026-12-17T09:04:00+08:00";
        HttpResponse<String> created = postJson("/api/work-orders",
                manualReportBody(EQUIPMENT_C, "overheat", "未来事件人工报修", true, futureOccurredAt),
                operatorToken, "future-manual-0001", Map.of());
        assertThat(created.statusCode()).isEqualTo(201);
        long workOrderId = longValue(json(created), "work_order_id");
        DowntimeRecord downtime = downtimeRepository.downtimes().getFirst();
        assertThat(downtime.startedAt()).isEqualTo(T0);

        dispatchAndAccept(workOrderId);
        confirmAndRelease(workOrderId, true);
        HttpResponse<String> paused = postJson("/api/work-orders/" + workOrderId + "/pause",
                pauseBody(pausePartId, "等件"), technicianToken,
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
        assertDowntimeEndedAtNow(endedDowntime);

        HttpResponse<String> alarm = postJson(
                "/api/equipment/" + EQUIPMENT_C + "/simulated-alarms",
                simulatedAlarmBody(futureOccurredAt, "noise", true),
                supervisorToken, "future-alarm-0001", Map.of());
        assertThat(alarm.statusCode()).isEqualTo(201);
        long alarmOrderId = longValue(json(alarm), "work_order_id");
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
        assertDowntimeEndedAtNow(endedAlarmDowntime);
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
        assertAuditHeader(audit, technicianId, "technician", workOrderId, null);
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
        assertThat(audit.createdAt()).isEqualTo(T0);
    }

    private void assertStartGateRejected(HttpResponse<String> response, long workOrderId,
                                         String errorCode, int expectedPermitVersion,
                                         int latestPermitVersion, String permitResult,
                                         int expectedRejectedAudits) {
        assertError(response, 409, errorCode);
        assertWorkOrderStatus(workOrderId, "accepted");
        assertThat(cyclesFor(workOrderId)).isEmpty();
        assertThat(historyFor(workOrderId)).hasSize(3);
        List<AuditEntry> audits = startRejectedAuditsFor(workOrderId);
        assertThat(audits).hasSize(expectedRejectedAudits);
        assertStartRejected(audits.getLast(), workOrderId, "accepted", errorCode,
                expectedPermitVersion, latestPermitVersion, permitResult);
    }

    private void assertAuditHeader(AuditEntry audit, long actorId, String actorRole,
                                   long workOrderId, String traceId) {
        assertThat(audit.actorId()).isEqualTo(actorId);
        assertThat(audit.actorRole()).isEqualTo(actorRole);
        assertThat(audit.objectType()).isEqualTo("work_order");
        assertThat(audit.objectId()).isEqualTo(workOrderId);
        if (traceId != null) {
            assertThat(audit.traceId()).isEqualTo(traceId);
        }
        assertThat(audit.ip()).isNotBlank();
    }

    private void assertPermitVersionAndResult(Map<String, Object> permit, int version, String result) {
        assertThat(intValue(permit, "version")).isEqualTo(version);
        assertThat(permit.get("result")).isEqualTo(result);
    }

    private void assertWorkOrderEnvelope(Map<String, Object> body, long workOrderId,
                                         String status, String updatedAt, String... childKeys) {
        List<String> expectedKeys = new ArrayList<>(List.of(
                "work_order_id", "order_no", "status", "updated_at"));
        expectedKeys.addAll(List.of(childKeys));
        assertThat(body.keySet()).containsExactlyInAnyOrderElementsOf(expectedKeys);
        assertThat(longValue(body, "work_order_id")).isEqualTo(workOrderId);
        assertThat(body.get("order_no")).isEqualTo("WO-20261217-0001");
        assertThat(body.get("status")).isEqualTo(status);
        assertThat(body.get("updated_at")).isEqualTo(updatedAt);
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
        return longValue(json(response), "work_order_id");
    }

    private String startBody(int expectedPermitVersion) {
        return "{\"expected_permit_version\":" + expectedPermitVersion + "}";
    }

    private String continueBody(long pauseId, int expectedPermitVersion) {
        return "{\"expected_permit_version\":" + expectedPermitVersion
                + ",\"expected_pause_id\":" + pauseId + ",\"conditions_unchanged\":true}";
    }

    private String continueBodyFor(long workOrderId, int expectedPermitVersion) {
        return continueBody(openPauseId(workOrderId), expectedPermitVersion);
    }

    private long openPauseId(long workOrderId) {
        return pausesFor(workOrderId).stream()
                .filter(pause -> pause.endedAt() == null)
                .reduce((first, second) -> second)
                .orElseThrow()
                .id();
    }

    private void insertCompletePermit(long workOrderId, int version, String result, Instant at,
                                      String riskLevel, long assignedTo) {
        Instant validUntil = "RELEASE".equals(result) ? at.plus(Duration.ofHours(23)) : null;
        Instant validFrom = "RELEASE".equals(result) ? at : null;
        long permitId = permitRepository.insertPermit(
                workOrderId, version, riskLevel, result, at, supervisorId, at, validFrom, validUntil);
        List<String> blocking = "simplified".equals(riskLevel)
                ? List.of("loto") : FULL_BLOCKING;
        for (String code : blocking) {
            permitRepository.insertPermitCheck(permitId, new PermitRepository.NewPermitCheck(
                    code, "blocking", true, "satisfied", code + "-证据",
                    assignedTo, at, null, null, null, at, at));
        }
        if ("full".equals(riskLevel)) {
            for (String code : List.of("shutdown_window", "emergency_work_escalation")) {
                permitRepository.insertPermitCheck(permitId, new PermitRepository.NewPermitCheck(
                        code, "approval", true, "approved", null,
                        null, null, supervisorId, at, null, at, at));
            }
        }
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

    private HttpResponse<String> sendJson(boolean put, String path, String body, String bearerToken,
                                          String idempotencyKey) throws Exception {
        return put
                ? putJson(path, body, bearerToken, idempotencyKey, Map.of())
                : postJson(path, body, bearerToken, idempotencyKey, Map.of());
    }

    private void assertOrderEndpointAccessRules(boolean put, String path, String suffix, String body,
                                                String keyPrefix, List<String> forbiddenTokens,
                                                boolean assertErrorBody, boolean assertBadPath)
            throws Exception {
        assertThat(sendJson(put, path, body, null, keyPrefix + "-unauth-0001").statusCode())
                .isEqualTo(401);
        for (String forbiddenToken : forbiddenTokens) {
            HttpResponse<String> forbidden =
                    sendJson(put, path, body, forbiddenToken, keyPrefix + "-forbid-0001");
            if (assertErrorBody) {
                assertError(forbidden, 403, "FORBIDDEN");
            } else {
                assertThat(forbidden.statusCode()).isEqualTo(403);
            }
        }
        HttpResponse<String> otherTechnician =
                sendJson(put, path, body, otherTechnicianToken, keyPrefix + "-other-0001");
        if (assertErrorBody) {
            assertError(otherTechnician, 404, "NOT_FOUND");
        } else {
            assertThat(otherTechnician.statusCode()).isEqualTo(404);
        }
        assertThat(sendJson(put, "/api/work-orders/99999/" + suffix, body, technicianToken,
                keyPrefix + "-missing-0001").statusCode()).isEqualTo(404);
        assertThat(sendJson(put, "/api/work-orders/0/" + suffix, body, technicianToken,
                keyPrefix + "-zero-0001").statusCode()).isEqualTo(400);
        if (assertBadPath) {
            assertThat(sendJson(put, "/api/work-orders/abc/" + suffix, body, technicianToken,
                    keyPrefix + "-abc-0001").statusCode()).isEqualTo(400);
        }
    }

    private void assertValidationRejected(List<String> bodies, boolean put, String path,
                                          String bearerToken, String key, boolean describeByIndex)
            throws Exception {
        int index = 0;
        for (String body : bodies) {
            HttpResponse<String> invalid = sendJson(put, path, body, bearerToken, key);
            String description = describeByIndex ? "invalid body #" + index : body;
            assertThat(invalid.statusCode()).as(description).isEqualTo(400);
            assertThat(json(invalid).get("code")).as(description).isEqualTo("VALIDATION_ERROR");
            index++;
        }
    }

    private void assertIdempotencyRecord(String endpoint, String key, long actorId,
                                         String method, String path, String body) {
        IdempotencyRecord record = idempotencyStore.allRecords().stream()
                .filter(candidate -> candidate.endpoint().equals(endpoint))
                .findFirst().orElseThrow();
        assertThat(record.actorId()).isEqualTo(actorId);
        assertThat(record.idempotencyKey()).isEqualTo(key);
        assertThat(record.responseStatus()).isEqualTo(200);
        assertThat(record.requestHash()).isEqualTo(
                HashService.requestHash(method, path, null, body));
    }

    private List<StatusHistoryEntry> historyFor(long workOrderId) {
        return workOrderRepository.statusHistory().stream()
                .filter(entry -> entry.workOrderId() == workOrderId)
                .toList();
    }

    private void assertDowntimeEndedAtNow(DowntimeRecord downtime) {
        assertThat(downtime.status()).isEqualTo("ended");
        assertThat(downtime.startedAt()).isEqualTo(T0);
        assertThat(downtime.endedAt()).isEqualTo(T0);
        assertThat(downtime.endedAt()).isAfterOrEqualTo(downtime.startedAt());
    }

    private void assertHistoryStatuses(long workOrderId, String... statuses) {
        assertThat(historyFor(workOrderId).stream().map(StatusHistoryEntry::toStatus).toList())
                .containsExactly(statuses);
    }

    private void assertWorkOrderStatus(long workOrderId, String expectedStatus) {
        assertThat(workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow().status())
                .isEqualTo(expectedStatus);
    }

    private void assertEquipmentStatus(long equipmentId, String expectedStatus) {
        assertThat(catalogRepository.findEquipmentById(equipmentId).orElseThrow().status())
                .isEqualTo(expectedStatus);
    }

    private HttpResponse<String> putBytes(String path, byte[] body, String bearerToken,
                                          String idempotencyKey, Map<String, String> headers) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofByteArray(body));
        applyHeaders(builder, "PUT", path, bearerToken, idempotencyKey, headers);
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private Map<String, Object> permitCheck(Map<String, Object> permit, String code) {
        return mapList(permit.get("checks")).stream()
                .filter(item -> code.equals(item.get("check_code")))
                .findFirst()
                .orElseThrow();
    }
}
