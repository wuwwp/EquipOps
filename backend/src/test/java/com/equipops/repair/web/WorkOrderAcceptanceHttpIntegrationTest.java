package com.equipops.repair.web;

import static com.equipops.testsupport.TestValues.jsonWithInvalidUtf8Byte;
import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntFunction;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.equipops.catalog.CatalogRepository.ActiveDowntimeRecord;
import com.equipops.downtime.DowntimeRepository;
import com.equipops.downtime.DowntimeRepository.DowntimeRecord;
import com.equipops.inventory.InventoryRepository.ReservationRecord;
import com.equipops.inventory.InventoryRepository.SparePartRecord;
import com.equipops.inventory.InventoryRepository.StockMovementRecord;
import com.equipops.permit.PermitRepository.PermitCheckRecord;
import com.equipops.permit.PermitRepository.PermitRecord;
import com.equipops.repair.RepairRepository.AcceptanceRecordRecord;
import com.equipops.repair.RepairRepository.RepairCycleRecord;
import com.equipops.shared.audit.AuditEntry;
import com.equipops.shared.canonical.HashService;
import com.equipops.shared.idempotency.IdempotencyRecord;
import com.equipops.shared.security.Role;
import com.equipops.testsupport.InMemoryHttpTestSupport;
import com.equipops.testsupport.InMemoryWorkOrderRepository.StatusHistoryEntry;
import com.equipops.testsupport.OpenApiSchemaValidator;
import com.equipops.testsupport.TransactionalHttpTestConfig;
import com.equipops.workorder.WorkOrderRepository.WorkOrderLifecycleState;
import com.equipops.workorder.WorkOrderRepository.WorkOrderRecord;
import com.equipops.testsupport.JsonAssertions;
import com.equipops.testsupport.DomainAssertions;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                        + "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration,"
                        + "com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration",
                "JWT_SECRET=test-acceptance-jwt-secret-at-least-32-bytes-long"
        })
@Import(TransactionalHttpTestConfig.class)
class WorkOrderAcceptanceHttpIntegrationTest extends InMemoryHttpTestSupport {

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
    private static final List<String> INVALID_NON_EMPTY_BODIES = List.of(
            "{", "{\"a\":1,\"a\":2}", "{\"foo\":\"bar\"}", "   ");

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
    void setUpFixtures() {
        operatorId = addUser("operator1", "演示操作工", Role.OPERATOR, "workshop_1");
        operator2Id = addUser("operator2", "二车间操作工", Role.OPERATOR, "workshop_2");
        technicianId = addUser("technician1", "演示维修工", Role.TECHNICIAN, "workshop_1");
        otherTechnicianId = addUser("technician2", "另一维修工", Role.TECHNICIAN, "workshop_1");
        supervisorId = addUser("supervisor1", "演示维修主管", Role.SUPERVISOR, null);
        storekeeperId = addUser("storekeeper1", "演示备件员", Role.STOREKEEPER, null);
        operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        operator2Token = token(operator2Id, "operator2", Role.OPERATOR, "workshop_2");
        technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        otherTechnicianToken = token(otherTechnicianId, "technician2", Role.TECHNICIAN, "workshop_1");
        supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        storekeeperToken = token(storekeeperId, "storekeeper1", Role.STOREKEEPER, null);

        catalogRepository.addEquipment(equipment(EQUIPMENT_A, "CP-01-001", "1号空压机", "workshop_1", "A"));
        catalogRepository.addEquipment(equipment(EQUIPMENT_C, "CP-01-002", "2号空压机", "workshop_1", "C"));
        catalogRepository.addEquipment(equipment(EQUIPMENT_B, "CP-01-003", "3号空压机", "workshop_1", "B"));
        catalogRepository.addEquipment(equipment(EQUIPMENT_W2, "CP-02-001", "二车间空压机", "workshop_2", "A"));
        catalogRepository.addFaultType(
                faultType("overheat", "排气温度高", "urgent", "E057", "高温", "排气温度高"), true);
        catalogRepository.addFaultType(
                faultType("noise", "异常噪声", "medium", "E034", "异响", "噪声"), true);
        catalogRepository.addFaultType(
                faultType("vibration", "振动异常", "medium", "E058", "振动大", "振动异常"), true);
    }

    @Test
    void e2e01SubmitAcceptancePassCloseHappyPath() throws Exception {
        long partId = inventoryRepository.addSparePart("SP-OIL-001", "空压机油", "桶",
                new BigDecimal("3.00"), new BigDecimal("2.00"), "CNY", new BigDecimal("320.00"), T0, T0);
        inventoryRepository.insertStockMovement(partId, null, null, "receive",
                new BigDecimal("3.00"), storekeeperId, "期初库存", T0);
        long workOrderId = createManualOrder(EQUIPMENT_A, "overheat", "设备高温", true, operatorToken);
        syncActiveDowntimeToCatalog(EQUIPMENT_A, workOrderId);
        assertThat(downtimeRepository.downtimes().getFirst().status()).isEqualTo("active");
        String orderNo = workOrderRepository.findById(workOrderId).orElseThrow().orderNo();

        dispatchAndAccept(workOrderId);
        confirmAndRelease(workOrderId, false);
        HttpResponse<String> started = postJson("/api/work-orders/" + workOrderId + "/start",
                "{\"expected_permit_version\":2}", technicianToken, nextKey("e2e-start"), Map.of());
        assertThat(started.statusCode()).isEqualTo(200);
        long cycleId = longValue(map(json(started).get("repair_cycle")), "id");

        HttpResponse<String> reserved = postJson("/api/work-orders/" + workOrderId + "/reservations",
                reserveBody(partId, "1.00"), technicianToken, nextKey("e2e-reserve"), Map.of());
        assertThat(reserved.statusCode()).isEqualTo(201);
        long reservationId = longValue(json(reserved), "id");
        assertThat(postJson("/api/reservations/" + reservationId + "/issue", "{\"quantity\":\"1.00\"}",
                storekeeperToken, nextKey("e2e-issue"), Map.of()).statusCode()).isEqualTo(200);
        assertThat(putJson("/api/work-orders/" + workOrderId + "/repair-record",
                repairRecordBody("轴承磨损", "更换轴承", "试运行正常", "1.50"),
                technicianToken, nextKey("e2e-record"), Map.of()).statusCode()).isEqualTo(200);

        Instant submitAt = T1;
        clock.setInstant(submitAt);
        String submitPath = "/api/work-orders/" + workOrderId + "/submit-acceptance";
        assertThat(postJson(submitPath, null, null, "e2e-submit-unauth", Map.of()).statusCode()).isEqualTo(401);
        for (String forbiddenToken : List.of(operatorToken, supervisorToken, storekeeperToken)) {
            assertError(postJson(submitPath, null, forbiddenToken, "e2e-submit-forbid", Map.of()),
                    403, "FORBIDDEN");
        }
        assertThat(postJson(submitPath, null, otherTechnicianToken, "e2e-submit-other", Map.of())
                .statusCode()).isEqualTo(404);
        assertThat(postJson("/api/work-orders/99999/submit-acceptance", null,
                technicianToken, "e2e-submit-missing", Map.of()).statusCode()).isEqualTo(404);
        assertThat(postJson("/api/work-orders/0/submit-acceptance", null,
                technicianToken, "e2e-submit-zero", Map.of()).statusCode()).isEqualTo(400);
        assertError(postJson(submitPath, null, technicianToken, null, Map.of()),
                400, "IDEMPOTENCY_KEY_REQUIRED");
        assertError(postBytes(submitPath, jsonWithInvalidUtf8Byte("{\"x\":\"", "\"}"),
                technicianToken, "e2e-submit-utf8", Map.of()), 400, "VALIDATION_ERROR");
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
        assertKeys(submitBody, "work_order_id", "order_no", "status", "updated_at", "repair_cycle");
        JsonAssertions.assertFields(submitBody, "work_order_id", workOrderId, "order_no", orderNo,
                "status", "pending_acceptance", "updated_at", "2026-12-17T01:05:00Z");
        Map<String, Object> submittedCycle = map(submitBody.get("repair_cycle"));
        JsonAssertions.assertFields(submittedCycle, "id", cycleId, "cycle_no", 1, "started_at", "2026-12-17T01:00:00Z",
                "ended_at", "2026-12-17T01:05:00Z", "pause_seconds", 0L, "is_rework", false,
                "created_at", "2026-12-17T01:00:00Z");
        JsonAssertions.assertFields(map(submittedCycle.get("repair_record")), "cause", "轴承磨损", "labor_hours", "1.50");

        RepairCycleRecord endedCycle = repairRepository.findLatestCycle(workOrderId).orElseThrow();
        assertThat(endedCycle.endedAt()).isEqualTo(submitAt);
        WorkOrderLifecycleState submittedState =
                workOrderRepository.findLifecycleForUpdate(workOrderId).orElseThrow();
        DomainAssertions.assertValues(submittedState.status(), "pending_acceptance",
                submittedState.submitAcceptanceAt(), submitAt, submittedState.firstSubmittedAt(), submitAt);
        assertThat(submittedState.acceptedAcceptanceAt()).isNull();
        assertEquipmentState(EQUIPMENT_A, "down", submitAt);
        List<StatusHistoryEntry> historyAfterSubmit = historyFor(workOrderId);
        assertThat(historyAfterSubmit).hasSize(5);
        assertHistoryStatuses(workOrderId, "pending_dispatch", "assigned", "accepted", "in_progress",
                "pending_acceptance");
        assertThat(historyAfterSubmit.get(3).leftAt()).isEqualTo(submitAt);
        assertThat(historyAfterSubmit.get(4)).isEqualTo(new StatusHistoryEntry(
                workOrderId, "in_progress", "pending_acceptance", technicianId, submitAt, null));

        AuditEntry submitAudit = auditsWithAction("work_order.submitted_for_acceptance").getFirst();
        assertAuditActor(submitAudit, technicianId, "technician", workOrderId);
        assertThat(submitAudit.before()).containsExactlyInAnyOrderEntriesOf(
                Map.of("status", "in_progress"));
        assertKeys(submitAudit.after(), "status", "repair_cycle_id",
                "submit_acceptance_at", "first_submitted_at");
        DomainAssertions.assertFields(submitAudit.after(), "status", "pending_acceptance", "repair_cycle_id", cycleId,
                "submit_acceptance_at", submitAt, "first_submitted_at", submitAt);
        assertThat(submitAudit.traceId()).isEqualTo("trace-e2e-submit-0001");
        assertThat(submitAudit.ip()).isNotBlank();
        assertThat(submitAudit.createdAt()).isEqualTo(submitAt);

        IdempotencyRecord submitRecord = idempotencyRecord(
                "POST /api/work-orders/{id}/submit-acceptance", "e2e-submit-0001");
        assertThat(submitRecord.actorId()).isEqualTo(technicianId);
        assertThat(submitRecord.responseStatus()).isEqualTo(200);
        assertThat(submitRecord.requestHash()).isEqualTo(
                HashService.requestHash("POST", submitPath, null, null));
        HttpResponse<String> submitReplay = postJson(submitPath, null, technicianToken,
                "e2e-submit-0001", Map.of());
        assertThat(submitReplay.statusCode()).isEqualTo(200);
        assertThat(submitReplay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(submitReplay)).isEqualTo(submitBody);
        assertError(postBytes(submitPath, jsonWithInvalidUtf8Byte("{\"x\":\"", "\"}"),
                technicianToken, "e2e-submit-0001", Map.of()), 400, "VALIDATION_ERROR");
        assertThat(auditsWithAction("work_order.submitted_for_acceptance")).hasSize(1);
        assertThat(repairRepository.findLatestCycle(workOrderId).orElseThrow().endedAt())
                .isEqualTo(submitAt);
        assertThat(auditsWithAction("work_order.submitted_for_acceptance")).hasSize(1);
        assertError(postJson(submitPath, null, technicianToken, "e2e-submit-0002", Map.of()),
                409, "INVALID_TRANSITION");
        AuditEntry submitRejectedAudit = auditsWithAction("work_order.transition_rejected").getLast();
        assertThat(submitRejectedAudit.before()).containsEntry("status", "pending_acceptance");
        DomainAssertions.assertFields(submitRejectedAudit.after(), "attempted_action", "submit_acceptance",
                "expected_from", "in_progress", "to_status", null, "error_code", "INVALID_TRANSITION");

        Instant acceptAt = T2;
        clock.setInstant(acceptAt);
        String acceptancePath = "/api/work-orders/" + workOrderId + "/acceptance";
        String acceptBody = acceptanceBody("passed", "验收通过", null);
        assertError(postJson(acceptancePath, acceptBody, operatorToken, null, Map.of()),
                400, "IDEMPOTENCY_KEY_REQUIRED");
        assertThat(postJson(acceptancePath, acceptBody, operator2Token, "e2e-accept-scope", Map.of())
                .statusCode()).isEqualTo(404);
        assertThat(repairRepository.allAcceptanceRecords()).isEmpty();

        HttpResponse<String> accepted = postJson(acceptancePath, acceptBody, operatorToken,
                "e2e-pass-0001", Map.of("X-Trace-Id", "trace-e2e-pass-0001"));
        assertThat(accepted.statusCode()).isEqualTo(200);
        assertThat(accepted.headers().firstValue("Idempotent-Replay")).isEmpty();
        OpenApiSchemaValidator.validate("WorkOrderActionResult", accepted.body());
        Map<String, Object> acceptResponseBody = json(accepted);
        assertKeys(acceptResponseBody, "work_order_id", "order_no", "status", "updated_at",
                "acceptance_record_id");
        JsonAssertions.assertFields(acceptResponseBody, "status", "pending_close",
                "updated_at", "2026-12-17T01:10:00Z");
        long acceptanceRecordId = longValue(acceptResponseBody, "acceptance_record_id");
        AcceptanceRecordRecord acceptanceRecord =
                repairRepository.findAcceptanceRecordByCycle(cycleId).orElseThrow();
        DomainAssertions.assertValues(acceptanceRecord.id(), acceptanceRecordId, acceptanceRecord.workOrderId(), workOrderId,
                acceptanceRecord.result(), "passed", acceptanceRecord.comment(), "验收通过",
                acceptanceRecord.acceptedBy(), operatorId, acceptanceRecord.acceptedAt(), acceptAt);
        assertThat(acceptanceRecord.reworkReason()).isNull();
        assertThat(acceptanceRecord.createdAt()).isEqualTo(acceptAt);

        WorkOrderLifecycleState passedState =
                workOrderRepository.findLifecycleForUpdate(workOrderId).orElseThrow();
        DomainAssertions.assertValues(passedState.status(), "pending_close", passedState.acceptedAcceptanceAt(), acceptAt,
                passedState.submitAcceptanceAt(), submitAt, passedState.firstSubmittedAt(), submitAt);
        assertThat(passedState.closedAt()).isNull();
        DowntimeRecord endedDowntime = downtimeRepository.downtimes().getFirst();
        DomainAssertions.assertValues(endedDowntime.status(), "ended", endedDowntime.endedAt(), acceptAt);
        assertThat(catalogRepository.findActiveDowntime(EQUIPMENT_A)).isEmpty();
        assertEquipmentState(EQUIPMENT_A, "running", acceptAt);
        List<StatusHistoryEntry> historyAfterPass = historyFor(workOrderId);
        assertThat(historyAfterPass).hasSize(6);
        assertThat(historyAfterPass.get(4).leftAt()).isEqualTo(acceptAt);
        assertThat(historyAfterPass.get(5)).isEqualTo(new StatusHistoryEntry(
                workOrderId, "pending_acceptance", "pending_close", operatorId, acceptAt, null));

        AuditEntry passAudit = auditsWithAction("work_order.acceptance_passed").getFirst();
        assertAuditActor(passAudit, operatorId, "operator", workOrderId);
        assertThat(passAudit.before()).containsExactlyInAnyOrderEntriesOf(
                Map.of("status", "pending_acceptance"));
        assertKeys(passAudit.after(), "status", "acceptance_record_id", "result", "comment",
                "accepted_acceptance_at", "downtime_ended", "equipment_status");
        DomainAssertions.assertFields(passAudit.after(), "status", "pending_close", "acceptance_record_id", acceptanceRecordId,
                "result", "passed", "comment", "验收通过", "accepted_acceptance_at", acceptAt,
                "downtime_ended", true, "equipment_status", "running");
        assertThat(passAudit.traceId()).isEqualTo("trace-e2e-pass-0001");
        assertThat(passAudit.createdAt()).isEqualTo(acceptAt);

        IdempotencyRecord passRecord = idempotencyRecord("POST /api/work-orders/{id}/acceptance",
                "e2e-pass-0001");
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
        assertError(postJson(acceptancePath, "{\"result\":\"passed\",\"comment\":3.0}",
                operatorToken, "e2e-pass-0001", Map.of()), 400, "VALIDATION_ERROR");
        assertThat(repairRepository.allAcceptanceRecords()).hasSize(1);
        assertThat(auditsWithAction("work_order.acceptance_passed")).hasSize(1);
        assertError(postJson(acceptancePath, acceptanceBody("passed", "其他意见", null),
                operatorToken, "e2e-pass-0001", Map.of()), 409, "IDEMPOTENCY_KEY_CONFLICT");

        // pending_close releases active_dedup_key immediately (before close).
        long newOrderId = createManualOrder(EQUIPMENT_A, "overheat", "同故障新报修", false, operatorToken);
        assertThat(newOrderId).isNotEqualTo(workOrderId);
        assertWorkOrderStatus(newOrderId, "pending_dispatch");
        assertError(postJson("/api/work-orders/" + newOrderId + "/submit-acceptance", null,
                technicianToken, "e2e-submit-0001", Map.of()), 409, "IDEMPOTENCY_KEY_CONFLICT");
        assertWorkOrderStatus(newOrderId, "pending_dispatch");

        Instant closeAt = T3;
        clock.setInstant(closeAt);
        String closePath = "/api/work-orders/" + workOrderId + "/close";
        assertError(postJson(closePath, null, supervisorToken, null, Map.of()),
                400, "IDEMPOTENCY_KEY_REQUIRED");
        assertError(postBytes(closePath, jsonWithInvalidUtf8Byte("{\"x\":\"", "\"}"),
                supervisorToken, "e2e-close-utf8-0001", Map.of()), 400, "VALIDATION_ERROR");
        assertThat(idempotencyStore.allRecords().stream()
                .noneMatch(record -> "e2e-close-utf8-0001".equals(record.idempotencyKey()))).isTrue();
        assertWorkOrderStatus(workOrderId, "pending_close");
        for (String forbiddenToken : List.of(operatorToken, technicianToken, storekeeperToken)) {
            assertError(postJson(closePath, null, forbiddenToken, "e2e-close-forbid", Map.of()),
                    403, "FORBIDDEN");
        }
        HttpResponse<String> closed = postJson(closePath, null, supervisorToken,
                "e2e-close-0001", Map.of("X-Trace-Id", "trace-e2e-close-0001"));
        assertThat(closed.statusCode()).isEqualTo(200);
        assertThat(closed.headers().firstValue("Idempotent-Replay")).isEmpty();
        OpenApiSchemaValidator.validate("WorkOrderActionResult", closed.body());
        Map<String, Object> closedBody = json(closed);
        assertKeys(closedBody, "work_order_id", "order_no", "status", "updated_at",
                "closed_at", "closed_by");
        JsonAssertions.assertFields(closedBody, "work_order_id", workOrderId, "order_no", orderNo,
                "status", "completed", "updated_at", "2026-12-17T01:15:00Z",
                "closed_at", "2026-12-17T01:15:00Z", "closed_by", supervisorId);

        WorkOrderLifecycleState completedState =
                workOrderRepository.findLifecycleForUpdate(workOrderId).orElseThrow();
        DomainAssertions.assertValues(completedState.status(), "completed", completedState.closedAt(), closeAt,
                completedState.closedBy(), supervisorId);
        List<StatusHistoryEntry> historyAfterClose = historyFor(workOrderId);
        assertThat(historyAfterClose).hasSize(7);
        assertThat(historyAfterClose.get(5).leftAt()).isEqualTo(closeAt);
        assertThat(historyAfterClose.get(6)).isEqualTo(new StatusHistoryEntry(
                workOrderId, "pending_close", "completed", supervisorId, closeAt, null));

        AuditEntry closeAudit = auditsWithAction("work_order.closed").getFirst();
        assertAuditActor(closeAudit, supervisorId, "supervisor", workOrderId);
        assertThat(closeAudit.before()).containsExactlyInAnyOrderEntriesOf(
                Map.of("status", "pending_close"));
        assertThat(closeAudit.after()).containsExactlyInAnyOrderEntriesOf(Map.of(
                "status", "completed", "closed_at", closeAt, "closed_by", supervisorId));
        assertThat(closeAudit.traceId()).isEqualTo("trace-e2e-close-0001");
        assertThat(closeAudit.createdAt()).isEqualTo(closeAt);
        IdempotencyRecord closeRecord = idempotencyRecord(
                "POST /api/work-orders/{id}/close", "e2e-close-0001");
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
        assertError(postJson("/api/work-orders/" + newOrderId + "/close", null,
                supervisorToken, "e2e-close-0001", Map.of()), 409, "IDEMPOTENCY_KEY_CONFLICT");
        assertWorkOrderStatus(newOrderId, "pending_dispatch");
        assertError(postJson(closePath, null, supervisorToken, "e2e-close-0002", Map.of()),
                409, "INVALID_TRANSITION");
        AuditEntry closeRejectedAudit = auditsWithAction("work_order.transition_rejected").getLast();
        assertThat(closeRejectedAudit.before()).containsEntry("status", "completed");
        assertThat(closeRejectedAudit.after())
                .containsEntry("attempted_action", "close")
                .containsEntry("expected_from", "pending_close");

        assertReservation(inventoryRepository.findReservationById(reservationId).orElseThrow(),
                "issued", "1.00", "1.00", "0.00", "0.00");
        assertPart(inventoryRepository.findSparePartById(partId).orElseThrow(),
                "2.00", "0.00", "2.00", "1.00", "0.00");
        List<StockMovementRecord> movements = inventoryRepository.allMovements();
        assertThat(movements).extracting(StockMovementRecord::type).containsExactly("receive", "issue");
        DomainAssertions.assertValues(movements.getFirst().workOrderId(), null, movements.get(1).workOrderId(), workOrderId,
                movements.get(1).reservationId(), reservationId);
        assertThat(auditsWithAction("work_order.acceptance_passed")).hasSize(1);
        assertThat(auditsWithAction("work_order.acceptance_rejected")).isEmpty();
        assertThat(auditsWithAction("spare_part.returned")).isEmpty();
    }

    @Test
    void reporterTechnicianCannotSubmitAcceptanceWhenOrderAssignedToAnotherTechnician() throws Exception {
        long workOrderId = seedPendingAcceptanceOrder(
                9911L, "WO-20261217-9911", EQUIPMENT_A, "overheat", "A",
                technicianId, otherTechnicianId, 91L);

        assertThat(get("/api/work-orders/" + workOrderId, technicianToken).statusCode()).isEqualTo(200);
        assertError(postJson("/api/work-orders/" + workOrderId + "/submit-acceptance", null,
                technicianToken, "reporter-submit-0001", Map.of()), 404, "NOT_FOUND");

        assertWorkOrderStatus(workOrderId, "pending_acceptance");
        assertThat(repairRepository.allCycles()).isEmpty();
        assertThat(auditsWithAction("work_order.submitted_for_acceptance")).isEmpty();
        assertThat(auditsWithAction("work_order.transition_rejected")).isEmpty();
        assertThat(idempotencyStore.allRecords()).noneMatch(record ->
                record.idempotencyKey().equals("reporter-submit-0001"));
    }

    @Test
    void acceptanceRejectedCreatesReturnedPermitHoldAndReworkCycle() throws Exception {
        long workOrderId = preparePendingAcceptanceOrder(EQUIPMENT_A, "overheat", true);
        long firstCycleId = repairRepository.findLatestCycle(workOrderId).orElseThrow().id();
        Instant firstSubmitAt = T1;
        WorkOrderLifecycleState initialState =
                workOrderRepository.findLifecycleForUpdate(workOrderId).orElseThrow();
        DomainAssertions.assertValues(initialState.submitAcceptanceAt(), firstSubmitAt, initialState.firstSubmittedAt(), firstSubmitAt);

        Instant rejectAt = T2;
        clock.setInstant(rejectAt);
        String acceptancePath = "/api/work-orders/" + workOrderId + "/acceptance";
        HttpResponse<String> rejected = postJson(acceptancePath,
                acceptanceBody("rejected", "测试不达标", "压力回升过快"), operatorToken,
                "e2e-reject-0001", Map.of("X-Trace-Id", "trace-reject-0001"));
        assertThat(rejected.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("WorkOrderActionResult", rejected.body());
        Map<String, Object> rejectedBody = json(rejected);
        assertKeys(rejectedBody, "work_order_id", "order_no", "status", "updated_at",
                "acceptance_record_id");
        JsonAssertions.assertFields(rejectedBody, "status", "returned", "updated_at", "2026-12-17T01:10:00Z");
        long acceptanceRecordId = longValue(rejectedBody, "acceptance_record_id");

        AcceptanceRecordRecord record =
                repairRepository.findAcceptanceRecordByCycle(firstCycleId).orElseThrow();
        DomainAssertions.assertValues(record.id(), acceptanceRecordId, record.workOrderId(), workOrderId,
                record.repairCycleId(), firstCycleId, record.result(), "rejected",
                record.comment(), "测试不达标", record.reworkReason(), "压力回升过快",
                record.acceptedBy(), operatorId, record.acceptedAt(), rejectAt, record.createdAt(), rejectAt);

        WorkOrderLifecycleState rejectedState =
                workOrderRepository.findLifecycleForUpdate(workOrderId).orElseThrow();
        DomainAssertions.assertValues(rejectedState.status(), "returned", rejectedState.submitAcceptanceAt(), firstSubmitAt,
                rejectedState.firstSubmittedAt(), firstSubmitAt, rejectedState.acceptedAcceptanceAt(), rejectAt);
        assertEquipmentState(EQUIPMENT_A, "down", null);
        PermitRecord resetPermit = permitRepository.findLatestPermit(workOrderId).orElseThrow();
        DomainAssertions.assertValues(resetPermit.version(), 3, resetPermit.result(), "HOLD", resetPermit.riskLevel(), "full",
                resetPermit.createdBy(), operatorId, resetPermit.evaluatedAt(), rejectAt);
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
                .containsExactlyInAnyOrderElementsOf(List.of(
                        "loto", "energy_isolation", "technician_qualified",
                        "work_instruction_approved", "key_equipment_permit",
                        "shutdown_window", "emergency_work_escalation"));

        AuditEntry rejectAudit = auditsWithAction("work_order.acceptance_rejected").getFirst();
        assertAuditActor(rejectAudit, operatorId, "operator", workOrderId);
        assertThat(rejectAudit.before()).containsExactlyInAnyOrderEntriesOf(
                Map.of("status", "pending_acceptance"));
        assertKeys(rejectAudit.after(), "status", "acceptance_record_id", "result", "comment",
                "rework_reason", "new_permit_version", "accepted_acceptance_at", "equipment_status");
        DomainAssertions.assertFields(rejectAudit.after(), "status", "returned", "acceptance_record_id", acceptanceRecordId,
                "result", "rejected", "comment", "测试不达标", "rework_reason", "压力回升过快",
                "new_permit_version", 3, "accepted_acceptance_at", rejectAt, "equipment_status", "down");
        assertThat(rejectAudit.traceId()).isEqualTo("trace-reject-0001");
        assertThat(rejectAudit.createdAt()).isEqualTo(rejectAt);

        List<StatusHistoryEntry> historyAfterReject = historyFor(workOrderId);
        assertThat(historyAfterReject.getLast()).isEqualTo(new StatusHistoryEntry(
                workOrderId, "pending_acceptance", "returned", operatorId, rejectAt, null));
        assertThat(historyAfterReject.get(historyAfterReject.size() - 2).leftAt()).isEqualTo(rejectAt);

        // E2E-03 rework: re-confirm -> re-review -> start new cycle -> record -> submit -> pass -> close
        clock.setInstant(T0.plus(Duration.ofMinutes(12)));
        assertThat(postJson("/api/work-orders/" + workOrderId + "/safety-confirmations",
                fullConfirmBody(3, fullSatisfiedChecks()), technicianToken,
                "e2e-rework-confirm-0001", Map.of()).statusCode()).isEqualTo(200);
        assertThat(postJson("/api/work-orders/" + workOrderId + "/safety-permits/review",
                reviewBody(4, fullApprovalDecisions()), supervisorToken,
                "e2e-rework-review-0001", Map.of()).statusCode()).isEqualTo(200);

        Instant reworkStartAt = T3;
        clock.setInstant(reworkStartAt);
        HttpResponse<String> reworkStarted = postJson(
                "/api/work-orders/" + workOrderId + "/start", "{\"expected_permit_version\":5}",
                technicianToken, "e2e-rework-start-0001", Map.of());
        assertThat(reworkStarted.statusCode()).isEqualTo(200);
        Map<String, Object> reworkCycle = map(json(reworkStarted).get("repair_cycle"));
        JsonAssertions.assertFields(reworkCycle, "cycle_no", 2, "is_rework", true, "started_at", "2026-12-17T01:15:00Z");
        long secondCycleId = longValue(reworkCycle, "id");
        assertEquipmentStatus(EQUIPMENT_A, "maintenance");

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
        DomainAssertions.assertValues(afterSecondSubmit.status(), "pending_acceptance",
                afterSecondSubmit.submitAcceptanceAt(), secondSubmitAt,
                afterSecondSubmit.firstSubmittedAt(), firstSubmitAt,
                afterSecondSubmit.acceptedAcceptanceAt(), rejectAt);
        RepairCycleRecord cycle2 = repairRepository.findLatestCycle(workOrderId).orElseThrow();
        DomainAssertions.assertValues(cycle2.id(), secondCycleId, cycle2.cycleNo(), 2, cycle2.isRework(), true,
                cycle2.endedAt(), secondSubmitAt);
        assertThat(repairRepository.findLatestCycle(workOrderId).orElseThrow().id())
                .isNotEqualTo(firstCycleId);

        Instant passAt = T5;
        clock.setInstant(passAt);
        HttpResponse<String> passed = postJson("/api/work-orders/" + workOrderId + "/acceptance",
                acceptanceBody("passed", "返工验收通过", null), operatorToken,
                "e2e-rework-pass-0001", Map.of());
        assertThat(passed.statusCode()).isEqualTo(200);
        Map<String, Object> passedBody = json(passed);
        assertThat(passedBody.get("status")).isEqualTo("pending_close");
        long secondAcceptanceRecordId = longValue(passedBody, "acceptance_record_id");
        assertThat(repairRepository.findAcceptanceRecordByCycle(secondCycleId).orElseThrow().id())
                .isEqualTo(secondAcceptanceRecordId);
        DowntimeRecord endedReworkDowntime = downtimeRepository.downtimes().getFirst();
        DomainAssertions.assertValues(endedReworkDowntime.status(), "ended", endedReworkDowntime.endedAt(), passAt);
        assertEquipmentStatus(EQUIPMENT_A, "running");
        AuditEntry passAudit = auditsWithAction("work_order.acceptance_passed").getFirst();
        DomainAssertions.assertFields(passAudit.after(), "status", "pending_close", "result", "passed",
                "comment", "返工验收通过", "downtime_ended", true, "equipment_status", "running",
                "accepted_acceptance_at", passAt);

        Instant closeAt = T6;
        clock.setInstant(closeAt);
        HttpResponse<String> closed = postJson("/api/work-orders/" + workOrderId + "/close", null,
                supervisorToken, "e2e-close-0001", Map.of("X-Trace-Id", "trace-close-0001"));
        assertThat(closed.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("WorkOrderActionResult", closed.body());
        Map<String, Object> closedBody = json(closed);
        assertKeys(closedBody, "work_order_id", "order_no", "status", "updated_at", "closed_at", "closed_by");
        JsonAssertions.assertFields(closedBody, "status", "completed", "closed_at", "2026-12-17T01:28:00Z",
                "closed_by", supervisorId);
        WorkOrderLifecycleState completedState =
                workOrderRepository.findLifecycleForUpdate(workOrderId).orElseThrow();
        DomainAssertions.assertValues(completedState.status(), "completed", completedState.closedAt(), closeAt,
                completedState.closedBy(), supervisorId);
        AuditEntry closeAudit = auditsWithAction("work_order.closed").getFirst();
        assertAuditActor(closeAudit, supervisorId, "supervisor", workOrderId);
        assertThat(closeAudit.before()).containsExactlyInAnyOrderEntriesOf(
                Map.of("status", "pending_close"));
        assertThat(closeAudit.after()).containsExactlyInAnyOrderEntriesOf(Map.of(
                "status", "completed", "closed_at", closeAt, "closed_by", supervisorId));
        assertThat(closeAudit.traceId()).isEqualTo("trace-close-0001");
        assertHistoryStatusesContainsSubsequence(workOrderId, "returned", "in_progress",
                "pending_acceptance", "pending_close", "completed");
    }

    @Test
    void acceptanceValidationScopeAttachmentsAndIdempotencyPrecedence() throws Exception {
        long workOrderId = preparePendingAcceptanceOrder(EQUIPMENT_A, "overheat", false);
        long cycleId = repairRepository.findLatestCycle(workOrderId).orElseThrow().id();
        String acceptancePath = "/api/work-orders/" + workOrderId + "/acceptance";
        String validBody = acceptanceBody("passed", "验收通过", null);

        assertThat(postJson(acceptancePath, validBody, null, "acc-unauth-0001", Map.of()).statusCode())
                .isEqualTo(401);
        for (String forbiddenToken : List.of(technicianToken, supervisorToken, storekeeperToken)) {
            assertError(postJson(acceptancePath, validBody, forbiddenToken, "acc-forbid-0001", Map.of()),
                    403, "FORBIDDEN");
        }
        assertThat(postJson("/api/work-orders/99999/acceptance", validBody,
                operatorToken, "acc-missing-0001", Map.of()).statusCode()).isEqualTo(404);
        assertThat(postJson("/api/work-orders/0/acceptance", validBody,
                operatorToken, "acc-zero-0001", Map.of()).statusCode()).isEqualTo(400);

        List<String> invalidBodies = List.of(
                "{}", "{\"result\":\"other\"}", "{\"result\":123}", "{\"result\":null}",
                "{\"result\":\"passed\",\"comment\":123}", "{\"result\":\"passed\",\"comment\":true}",
                "{\"result\":\"passed\",\"comment\":[]}",
                "{\"result\":\"passed\",\"rework_reason\":123}",
                "{\"result\":\"rejected\"}", "{\"result\":\"rejected\",\"rework_reason\":null}",
                "{\"result\":\"rejected\",\"rework_reason\":\"\"}",
                "{\"result\":\"rejected\",\"rework_reason\":\"   \"}",
                "{\"result\":\"rejected\",\"rework_reason\":123}",
                "{\"result\":\"passed\",\"attachments\":[]}",
                "{\"result\":\"passed\",\"file\":\"x.jpg\"}",
                "{\"result\":\"passed\",\"extra\":true}", "[", "null");
        assertValidationRejected(acceptancePath, operatorToken, index -> "acc-valid-0001", invalidBodies);
        assertError(postJson(acceptancePath, null, operatorToken, "acc-valid-0002", Map.of()),
                400, "VALIDATION_ERROR");
        assertError(postJson(acceptancePath, validBody, operatorToken, null, Map.of()),
                400, "IDEMPOTENCY_KEY_REQUIRED");
        byte[] invalidUtf8Comment = jsonWithInvalidUtf8Byte(
                "{\"result\":\"passed\",\"comment\":\"验收", "\"}");
        assertError(postBytes(acceptancePath, invalidUtf8Comment, operatorToken, null, Map.of()),
                400, "IDEMPOTENCY_KEY_REQUIRED");
        assertError(postBytes(acceptancePath, invalidUtf8Comment, operatorToken,
                "acc-utf8-0001", Map.of()), 400, "VALIDATION_ERROR");
        assertError(postBytes(acceptancePath, jsonWithInvalidUtf8Byte(
                "{\"result\":\"rejected\",\"rework_reason\":\"返工", "\"}"),
                operatorToken, "acc-utf8-0002", Map.of()), 400, "VALIDATION_ERROR");
        assertError(postMultipart(acceptancePath, operatorToken, "acc-multi-0001"),
                415, "UNSUPPORTED_MEDIA_TYPE");

        assertThat(repairRepository.allAcceptanceRecords()).isEmpty();
        assertWorkOrderStatus(workOrderId, "pending_acceptance");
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
        assertError(postJson("/api/work-orders/" + foreignOrderId + "/acceptance",
                acceptanceBody("passed", null, null), operatorToken, "acc-scope-0001", Map.of()),
                404, "NOT_FOUND");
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
        assertThat(postJson("/api/work-orders/" + workshop2OrderId + "/acceptance",
                acceptanceBody("passed", null, null), operator2Token, "acc-scope-0003", Map.of())
                .statusCode()).isEqualTo(200);

        // Idempotency on the first pending_acceptance order.
        String key = "acc-idem-0001";
        HttpResponse<String> first = postJson(acceptancePath, validBody, operatorToken, key,
                Map.of("X-Trace-Id", "trace-acc-0001"));
        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(first.headers().firstValue("Idempotent-Replay")).isEmpty();
        Map<String, Object> firstBody = json(first);
        long acceptanceRecordId = longValue(firstBody, "acceptance_record_id");
        assertThat(firstBody.get("status")).isEqualTo("pending_close");
        AcceptanceRecordRecord saved = repairRepository.findAcceptanceRecordByCycle(cycleId).orElseThrow();
        DomainAssertions.assertValues(saved.id(), acceptanceRecordId, saved.result(), "passed", saved.comment(), "验收通过");
        assertThat(saved.reworkReason()).isNull();
        assertThat(repairRepository.allAcceptanceRecords()).hasSize(3);
        IdempotencyRecord savedIdempotency = idempotencyRecord(
                "POST /api/work-orders/{id}/acceptance", key);
        assertThat(savedIdempotency.actorId()).isEqualTo(operatorId);
        assertThat(savedIdempotency.responseStatus()).isEqualTo(200);
        assertThat(savedIdempotency.requestHash()).isEqualTo(
                HashService.requestHash("POST", acceptancePath, null, validBody));

        HttpResponse<String> replay = postJson(acceptancePath,
                "{\"comment\":\"验收通过\",\"result\":\"passed\"}", operatorToken, key, Map.of());
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(replay)).isEqualTo(firstBody);
        assertThat(repairRepository.allAcceptanceRecords()).hasSize(3);
        assertThat(auditsWithAction("work_order.acceptance_passed")).hasSize(3);
        assertError(postJson(acceptancePath, "{\"result\":\"passed\",\"comment\":3.0}",
                operatorToken, key, Map.of()), 400, "VALIDATION_ERROR");
        assertError(postJson(acceptancePath,
                "{\"result\":\"passed\",\"comment\":\"验收通过\",\"extra\":3.0}",
                operatorToken, key, Map.of()), 400, "VALIDATION_ERROR");
        assertThat(repairRepository.allAcceptanceRecords()).hasSize(3);
        assertThat(auditsWithAction("work_order.acceptance_passed")).hasSize(3);
        assertError(postJson(acceptancePath, acceptanceBody("passed", "不同意见", null),
                operatorToken, key, Map.of()), 409, "IDEMPOTENCY_KEY_CONFLICT");
        assertError(postJson(acceptancePath, validBody, operatorToken, "acc-idem-0002", Map.of()),
                409, "INVALID_TRANSITION");
        AuditEntry rejectedTransition = auditsWithAction("work_order.transition_rejected").getLast();
        assertThat(rejectedTransition.before()).containsEntry("status", "pending_close");
        DomainAssertions.assertFields(rejectedTransition.after(), "attempted_action", "acceptance",
                "expected_from", "pending_acceptance", "to_status", null,
                "error_code", "INVALID_TRANSITION");
        assertThat(repairRepository.allAcceptanceRecords()).hasSize(3);
    }

    @Test
    void submitAcceptanceRequiresCompleteRecordAndOwnership() throws Exception {
        long workOrderId = createManualOrder(EQUIPMENT_C, "overheat", "提交验收", false, operatorToken);
        dispatchAndAccept(workOrderId);
        String submitPath = "/api/work-orders/" + workOrderId + "/submit-acceptance";
        assertError(postJson(submitPath, null, technicianToken, "submit-state-0001", Map.of()),
                409, "INVALID_TRANSITION");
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
        long cycleId = longValue(map(json(started).get("repair_cycle")), "id");
        assertThat(historyFor(workOrderId)).hasSize(4);

        clock.setInstant(T1);
        for (String forbiddenToken : List.of(operatorToken, supervisorToken, storekeeperToken)) {
            assertError(postJson(submitPath, null, forbiddenToken, "submit-forbid-0001", Map.of()),
                    403, "FORBIDDEN");
        }
        assertError(postJson(submitPath, null, otherTechnicianToken, "submit-other-0001", Map.of()),
                404, "NOT_FOUND");
        assertThat(postJson("/api/work-orders/99999/submit-acceptance", null,
                technicianToken, "submit-missing-0001", Map.of()).statusCode()).isEqualTo(404);
        assertThat(postJson("/api/work-orders/0/submit-acceptance", null,
                technicianToken, "submit-zero-0001", Map.of()).statusCode()).isEqualTo(400);
        assertError(postJson(submitPath, null, technicianToken, null, Map.of()),
                400, "IDEMPOTENCY_KEY_REQUIRED");
        assertError(postBytes(submitPath, jsonWithInvalidUtf8Byte("{\"a\":\"", "\"}"),
                technicianToken, "submit-utf8-0001", Map.of()), 400, "VALIDATION_ERROR");

        assertError(postJson(submitPath, null, technicianToken, "submit-norecord-0001", Map.of()),
                409, "INVALID_TRANSITION");
        assertWorkOrderStatus(workOrderId, "in_progress");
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
        JsonAssertions.assertFields(submittedBody, "status", "pending_acceptance", "updated_at", "2026-12-17T01:05:00Z");
        WorkOrderLifecycleState state =
                workOrderRepository.findLifecycleForUpdate(workOrderId).orElseThrow();
        DomainAssertions.assertValues(state.status(), "pending_acceptance", state.submitAcceptanceAt(), T1,
                state.firstSubmittedAt(), T1);
        assertThat(repairRepository.findLatestCycle(workOrderId).orElseThrow().endedAt()).isEqualTo(T1);
        AuditEntry audit = auditsWithAction("work_order.submitted_for_acceptance").getFirst();
        assertThat(audit.actorId()).isEqualTo(technicianId);
        assertThat(audit.before()).containsExactlyInAnyOrderEntriesOf(Map.of("status", "in_progress"));
        assertThat(audit.after()).containsEntry("repair_cycle_id", cycleId)
                .containsEntry("submit_acceptance_at", T1).containsEntry("first_submitted_at", T1);
        assertThat(audit.traceId()).isEqualTo("trace-submit-0001");

        HttpResponse<String> replay = postJson(submitPath, null, technicianToken,
                "submit-key-0001", Map.of());
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(replay)).isEqualTo(submittedBody);
        assertThat(auditsWithAction("work_order.submitted_for_acceptance")).hasSize(1);
        assertError(postJson(submitPath, null, technicianToken, "submit-key-0002", Map.of()),
                409, "INVALID_TRANSITION");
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
        assertError(activeClose, 409, "ACTIVE_RESERVATION_ON_CLOSE");
        assertWorkOrderStatus(activeOrderId, "pending_close");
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
                new BigDecimal("9.00"), new BigDecimal("1.00"), new BigDecimal("1.00"), BigDecimal.ZERO, T0);
        assertError(postJson("/api/work-orders/" + partialOrderId + "/close", null,
                supervisorToken, "close-partial-0001", Map.of()), 409, "ACTIVE_RESERVATION_ON_CLOSE");
        inventoryRepository.setReservationProgress(partialReservationId,
                new BigDecimal("1.00"), new BigDecimal("1.00"), BigDecimal.ZERO, "released", T0);
        inventoryRepository.setSparePartQuantities(partId,
                new BigDecimal("9.00"), BigDecimal.ZERO, new BigDecimal("1.00"), BigDecimal.ZERO, T0);
        assertThat(postJson("/api/work-orders/" + partialOrderId + "/close", null,
                supervisorToken, "close-partial-0002", Map.of()).statusCode()).isEqualTo(200);
        ReservationRecord releasedReservation =
                inventoryRepository.findReservationById(partialReservationId).orElseThrow();
        DomainAssertions.assertValues(releasedReservation.status(), "released", releasedReservation.issuedQuantity(), "1.00",
                releasedReservation.returnedQuantity(), "0.00");
        SparePartRecord partAfterPartial = inventoryRepository.findSparePartById(partId).orElseThrow();
        DomainAssertions.assertValues(partAfterPartial.onHandQuantity(), "9.00", partAfterPartial.issuedQuantity(), "1.00",
                partAfterPartial.returnedQuantity(), "0.00");
        assertThat(inventoryRepository.allMovements()).isEmpty();

        // issued reservation does not block close and is not returned automatically.
        long issuedOrderId = seedPendingCloseOrder(903L, "WO-20261217-0903", EQUIPMENT_A, "vibration");
        long issuedReservationId = inventoryRepository.insertReservation(
                issuedOrderId, partId, new BigDecimal("1.00"), technicianId, T0, T0);
        inventoryRepository.setReservationProgress(issuedReservationId,
                new BigDecimal("1.00"), BigDecimal.ZERO, BigDecimal.ZERO, "issued", T0);
        inventoryRepository.setSparePartQuantities(partId,
                new BigDecimal("8.00"), BigDecimal.ZERO, new BigDecimal("2.00"), BigDecimal.ZERO, T0);
        assertThat(postJson("/api/work-orders/" + issuedOrderId + "/close", null,
                supervisorToken, "close-issued-0001", Map.of()).statusCode()).isEqualTo(200);
        ReservationRecord issuedReservation =
                inventoryRepository.findReservationById(issuedReservationId).orElseThrow();
        DomainAssertions.assertValues(issuedReservation.status(), "issued", issuedReservation.issuedQuantity(), "1.00",
                issuedReservation.returnedQuantity(), "0.00");
        SparePartRecord partAfterIssued = inventoryRepository.findSparePartById(partId).orElseThrow();
        DomainAssertions.assertValues(partAfterIssued.onHandQuantity(), "8.00", partAfterIssued.issuedQuantity(), "2.00",
                partAfterIssued.returnedQuantity(), "0.00");
        assertThat(inventoryRepository.allMovements()).isEmpty();

        // role checks on close
        for (String forbiddenToken : List.of(operatorToken, technicianToken, storekeeperToken)) {
            assertThat(postJson("/api/work-orders/" + issuedOrderId + "/close", null,
                    forbiddenToken, "close-forbid-0001", Map.of()).statusCode()).isEqualTo(403);
        }
        assertThat(postJson("/api/work-orders/99999/close", null,
                supervisorToken, "close-missing-0001", Map.of()).statusCode()).isEqualTo(404);
        assertError(postJson("/api/work-orders/" + issuedOrderId + "/close", null,
                supervisorToken, null, Map.of()), 400, "IDEMPOTENCY_KEY_REQUIRED");
    }

    @Test
    void concurrentCloseOnlyOneSucceedsC12() throws Exception {
        long workOrderId = seedPendingCloseOrder(910L, "WO-20261217-0910", EQUIPMENT_A, "overheat");
        String closePath = "/api/work-orders/" + workOrderId + "/close";
        int concurrency = 10;
        List<HttpResponse<String>> responses = runConcurrently(concurrency, index -> () -> postJson(
                closePath, null, supervisorToken, "c12-close-" + String.format("%04d", index), Map.of()));
        long successes = responses.stream().filter(r -> r.statusCode() == 200).count();
        long conflicts = responses.stream()
                .filter(r -> r.statusCode() == 409
                        && "INVALID_TRANSITION".equals(json(r).get("code")))
                .count();
        assertThat(successes).isEqualTo(1);
        assertThat(conflicts).isEqualTo(concurrency - 1);
        assertWorkOrderStatus(workOrderId, "completed");
        assertThat(auditsWithAction("work_order.closed")).hasSize(1);
        long completedHistory = historyFor(workOrderId).stream()
                .filter(entry -> "completed".equals(entry.toStatus()))
                .count();
        assertThat(completedHistory).isEqualTo(1);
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
        assertThat(audit.after().get("truncated_fields")).isEqualTo(List.of("comment", "rework_reason"));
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

        int claimsBefore = idempotencyStore.claimCalls();
        assertValidationRejected(path, technicianToken, index -> "submit-body-new-" + (index + 1),
                INVALID_NON_EMPTY_BODIES);
        assertThat(idempotencyStore.claimCalls()).isEqualTo(claimsBefore);
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> record.idempotencyKey().startsWith("submit-body-new-"));
        assertWorkOrderStatus(workOrderId, "in_progress");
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
        assertValidationRejected(path, technicianToken, index -> "submit-body-success",
                INVALID_NON_EMPTY_BODIES);
        assertThat(idempotencyStore.claimCalls()).isEqualTo(claimsAfterSuccess);
        assertThat(idempotencyStore.allRecords().stream()
                .filter(record -> "submit-body-success".equals(record.idempotencyKey()))
                .findFirst().orElseThrow()).isEqualTo(completed);
        assertWorkOrderStatus(workOrderId, "pending_acceptance");
        assertThat(repairRepository.findLatestCycle(workOrderId).orElseThrow().endedAt())
                .isEqualTo(T0);
        assertThat(auditsWithAction("work_order.submitted_for_acceptance"))
                .hasSize(auditsAfterSuccess);
    }

    @Test
    void closeRejectsNonEmptyBodiesForNewAndCompletedKeysBeforeClaim() throws Exception {
        long workOrderId = seedPendingCloseOrder(810L, "WO-20261217-0810", EQUIPMENT_A, "overheat");
        String path = "/api/work-orders/" + workOrderId + "/close";

        int claimsBefore = idempotencyStore.claimCalls();
        assertValidationRejected(path, supervisorToken, index -> "close-body-new-" + (index + 1),
                INVALID_NON_EMPTY_BODIES);
        assertThat(idempotencyStore.claimCalls()).isEqualTo(claimsBefore);
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> record.idempotencyKey().startsWith("close-body-new-"));
        assertWorkOrderStatus(workOrderId, "pending_close");
        assertThat(auditsWithAction("work_order.closed")).isEmpty();

        HttpResponse<String> closed = postJson(path, null, supervisorToken,
                "close-body-success", Map.of());
        assertThat(closed.statusCode()).isEqualTo(200);
        IdempotencyRecord completed = idempotencyStore.allRecords().stream()
                .filter(record -> "close-body-success".equals(record.idempotencyKey()))
                .findFirst().orElseThrow();
        int claimsAfterSuccess = idempotencyStore.claimCalls();
        int auditsAfterSuccess = auditsWithAction("work_order.closed").size();
        assertValidationRejected(path, supervisorToken, index -> "close-body-success",
                INVALID_NON_EMPTY_BODIES);
        assertThat(idempotencyStore.claimCalls()).isEqualTo(claimsAfterSuccess);
        assertThat(idempotencyStore.allRecords().stream()
                .filter(record -> "close-body-success".equals(record.idempotencyKey()))
                .findFirst().orElseThrow()).isEqualTo(completed);
        assertWorkOrderStatus(workOrderId, "completed");
        assertThat(auditsWithAction("work_order.closed")).hasSize(auditsAfterSuccess);
    }

    private record EquipmentAcceptanceCase(long equipmentId, String status,
                                           boolean withUnlinkedDowntime, String operatorToken,
                                           String faultTypeCode) {
    }

    private void assertReservation(ReservationRecord reservation, String status, String quantity,
                                   String issued, String released, String returned) {
        DomainAssertions.assertValues(reservation.status(), status, reservation.quantity(), quantity,
                reservation.issuedQuantity(), issued, reservation.releasedQuantity(), released,
                reservation.returnedQuantity(), returned);
    }

    private void assertPart(SparePartRecord part, String onHand, String reserved, String available,
                            String issued, String returned) {
        DomainAssertions.assertValues(part.onHandQuantity(), onHand, part.reservedQuantity(), reserved,
                part.availableQuantity(), available, part.issuedQuantity(), issued,
                part.returnedQuantity(), returned);
    }

    private static void assertKeys(Map<String, Object> map, String... keys) {
        assertThat(map.keySet()).containsExactlyInAnyOrder(keys);
    }

    private void assertAuditActor(AuditEntry audit, long actorId, String actorRole, long workOrderId) {
        assertThat(audit.actorId()).isEqualTo(actorId);
        assertThat(audit.actorRole()).isEqualTo(actorRole);
        assertThat(audit.objectType()).isEqualTo("work_order");
        assertThat(audit.objectId()).isEqualTo(workOrderId);
    }

    private void assertEquipmentStatus(long equipmentId, String status) {
        assertThat(catalogRepository.findEquipmentById(equipmentId).orElseThrow().status())
                .isEqualTo(status);
    }

    private void assertEquipmentState(long equipmentId, String status, Instant updatedAt) {
        var equipment = catalogRepository.findEquipmentById(equipmentId).orElseThrow();
        assertThat(equipment.status()).isEqualTo(status);
        if (updatedAt != null) {
            assertThat(equipment.updatedAt()).isEqualTo(updatedAt);
        }
    }

    private void assertWorkOrderStatus(long workOrderId, String status) {
        assertThat(workOrderRepository.findLifecycleForUpdate(workOrderId).orElseThrow().status())
                .isEqualTo(status);
    }

    private List<StatusHistoryEntry> historyFor(long workOrderId) {
        return workOrderRepository.statusHistory().stream()
                .filter(entry -> entry.workOrderId() == workOrderId)
                .toList();
    }

    private void assertHistoryStatuses(long workOrderId, String... statuses) {
        assertThat(historyFor(workOrderId).stream().map(StatusHistoryEntry::toStatus).toList())
                .containsExactly(statuses);
    }

    private void assertHistoryStatusesContainsSubsequence(long workOrderId, String... statuses) {
        assertThat(historyFor(workOrderId).stream().map(StatusHistoryEntry::toStatus).toList())
                .containsSubsequence(statuses);
    }

    private IdempotencyRecord idempotencyRecord(String endpoint, String key) {
        return idempotencyStore.allRecords().stream()
                .filter(record -> record.endpoint().equals(endpoint))
                .filter(record -> record.idempotencyKey().equals(key))
                .findFirst().orElseThrow();
    }

    private void assertValidationRejected(String path, String bearerToken, IntFunction<String> keyFor,
                                          List<String> invalidBodies) throws Exception {
        int index = 0;
        for (String invalidBody : invalidBodies) {
            HttpResponse<String> invalid = postJson(path, invalidBody, bearerToken,
                    keyFor.apply(index++), Map.of());
            assertThat(invalid.statusCode()).as(invalidBody).isEqualTo(400);
            assertThat(json(invalid).get("code")).as(invalidBody).isEqualTo("VALIDATION_ERROR");
        }
    }

    private void dispatchAndAccept(long workOrderId) throws Exception {
        assertThat(postJson("/api/work-orders/" + workOrderId + "/dispatch",
                "{\"technician_id\":" + technicianId + "}", supervisorToken,
                nextKey("setup-dispatch"), Map.of()).statusCode()).isEqualTo(200);
        assertThat(postJson("/api/work-orders/" + workOrderId + "/accept",
                null, technicianToken, nextKey("setup-accept"), Map.of()).statusCode()).isEqualTo(200);
    }

    private void confirmAndRelease(long workOrderId, boolean simplified) throws Exception {
        assertThat(postJson("/api/work-orders/" + workOrderId + "/safety-confirmations",
                simplified ? cConfirmBody(0, true, "已挂牌") : fullConfirmBody(0, fullSatisfiedChecks()),
                technicianToken, nextKey("setup-confirm"), Map.of()).statusCode()).isEqualTo(200);
        if (!simplified) {
            assertThat(postJson("/api/work-orders/" + workOrderId + "/safety-permits/review",
                    reviewBody(1, fullApprovalDecisions()), supervisorToken,
                    nextKey("setup-review"), Map.of()).statusCode()).isEqualTo(200);
        }
    }

    private List<Map<String, Object>> fullApprovalDecisions() {
        return List.of(
                decision("shutdown_window", "approve", null),
                decision("emergency_work_escalation", "approve", null));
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
        return longValue(json(response), "work_order_id");
    }

    private long preparePendingAcceptanceOrder(long equipmentId, String faultTypeCode,
                                               boolean downtime) throws Exception {
        long workOrderId = createManualOrder(equipmentId, faultTypeCode, "验收场景", downtime, operatorToken);
        if (downtime) {
            syncActiveDowntimeToCatalog(equipmentId, workOrderId);
        }
        dispatchAndAccept(workOrderId);
        boolean isC = equipmentId == EQUIPMENT_C;
        confirmAndRelease(workOrderId, isC);
        HttpResponse<String> started = postJson("/api/work-orders/" + workOrderId + "/start",
                startBody(isC ? 1 : 2), technicianToken, nextKey("prep-start"), Map.of());
        assertThat(started.statusCode()).isEqualTo(200);
        assertThat(putJson("/api/work-orders/" + workOrderId + "/repair-record",
                repairRecordBody("原因", "措施", "结果", "1.00"), technicianToken,
                nextKey("prep-record"), Map.of()).statusCode()).isEqualTo(200);
        clock.setInstant(T1);
        assertThat(postJson("/api/work-orders/" + workOrderId + "/submit-acceptance", null,
                technicianToken, nextKey("prep-submit"), Map.of()).statusCode()).isEqualTo(200);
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
        workOrderRepository.seedActionState(id, technicianId, supervisorId, T0, T0, T0, T0);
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
}
