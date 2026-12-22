package com.equipops.repair.web;

import static com.equipops.testsupport.TestValues.jsonWithInvalidUtf8Byte;
import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.net.http.HttpResponse;
import java.time.Instant;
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
import com.equipops.catalog.CatalogRepository.EquipmentRecord;
import com.equipops.downtime.DowntimeRepository.DowntimeRecord;
import com.equipops.downtime.DowntimeRepository.NewDowntime;
import com.equipops.inventory.InventoryRepository.ReservationRecord;
import com.equipops.inventory.InventoryRepository.SparePartRecord;
import com.equipops.inventory.InventoryRepository.StockMovementRecord;
import com.equipops.repair.RepairRepository.PauseRecord;
import com.equipops.shared.audit.AuditEntry;
import com.equipops.shared.canonical.HashService;
import com.equipops.shared.idempotency.IdempotencyRecord;
import com.equipops.shared.security.Role;
import com.equipops.testsupport.InMemoryDowntimeRepository;
import com.equipops.testsupport.InMemoryHttpTestSupport;
import com.equipops.testsupport.InMemoryWorkOrderRepository.StatusHistoryEntry;
import com.equipops.testsupport.OpenApiSchemaValidator;
import com.equipops.testsupport.TransactionalHttpTestConfig;
import com.equipops.workorder.WorkOrderRepository.WorkOrderActionState;
import com.equipops.workorder.WorkOrderRepository.WorkOrderRecord;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                        + "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration,"
                        + "com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration",
                "JWT_SECRET=test-cancel-jwt-secret-at-least-32-bytes-long"
        })
@Import(TransactionalHttpTestConfig.class)
class WorkOrderCancelHttpIntegrationTest extends InMemoryHttpTestSupport {

    private static final Instant T1 = T0.plusSeconds(300);
    private static final Instant T2 = T0.plusSeconds(600);
    private static final Instant T3 = T0.plusSeconds(900);
    private static final Instant T5 = T0.plusSeconds(1500);
    private static final Instant T6 = T0.plusSeconds(1800);
    private static final long EQUIPMENT_A = 100L;
    private static final long EQUIPMENT_C = 200L;
    private static final long EQUIPMENT_B = 300L;
    private static final String CANCEL_ENDPOINT = "POST /api/work-orders/{id}/cancel";

    @MockitoBean
    private JdbcTemplate jdbcTemplate;

    private long operatorId;
    private long technicianId;
    private long supervisorId;
    private long storekeeperId;
    private String operatorToken;
    private String technicianToken;
    private String supervisorToken;
    private String storekeeperToken;

    @BeforeEach
    void setUpFixtures() {
        operatorId = addUser("operator1", "演示操作工", Role.OPERATOR, "workshop_1");
        technicianId = addUser("technician1", "演示维修工", Role.TECHNICIAN, "workshop_1");
        supervisorId = addUser("supervisor1", "演示维修主管", Role.SUPERVISOR, null);
        storekeeperId = addUser("storekeeper1", "演示备件员", Role.STOREKEEPER, null);
        operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        storekeeperToken = token(storekeeperId, "storekeeper1", Role.STOREKEEPER, null);

        catalogRepository.addEquipment(equipment(EQUIPMENT_A, "CP-01-001", "1号空压机", "workshop_1", "A"));
        catalogRepository.addEquipment(equipment(EQUIPMENT_C, "CP-01-002", "2号空压机", "workshop_1", "C"));
        catalogRepository.addEquipment(equipment(EQUIPMENT_B, "CP-01-003", "3号空压机", "workshop_1", "B"));
        catalogRepository.addFaultType(
                faultType("overheat", "排气温度高", "urgent", "E057", "高温", "排气温度高"), true);
        catalogRepository.addFaultType(
                faultType("noise", "异常噪声", "medium", "E034", "异响", "噪声"), true);
        catalogRepository.addFaultType(
                faultType("vibration", "振动异常", "medium", "E058", "振动大", "振动异常"), true);
    }

    @Test
    void cancelRoleValidationIdempotencyAndNoSideEffects() throws Exception {
        long workOrderId = createManualOrder(EQUIPMENT_C, "overheat", "取消校验", false, operatorToken);
        String path = "/api/work-orders/" + workOrderId + "/cancel";
        String validBody = "{\"reason\":\"重复报修，取消\"}";

        assertThat(postJson(path, validBody, null, "cancel-unauth-0001", Map.of()).statusCode())
                .isEqualTo(401);
        for (String forbiddenToken : List.of(operatorToken, technicianToken, storekeeperToken)) {
            assertError(postJson(path, validBody, forbiddenToken, "cancel-forbid-0001", Map.of()),
                    403, "FORBIDDEN");
        }
        assertThat(idempotencyStore.allRecords()).noneMatch(
                record -> record.endpoint().equals(CANCEL_ENDPOINT));

        assertError(postJson(path, validBody, supervisorToken, null, Map.of()),
                400, "IDEMPOTENCY_KEY_REQUIRED");
        assertError(postBytes(path, jsonWithInvalidUtf8Byte("{\"reason\":\"取消", "\"}"),
                supervisorToken, null, Map.of()), 400, "IDEMPOTENCY_KEY_REQUIRED");

        List<String> invalidBodies = List.of(
                "{}", "{\"reason\":\"\"}", "{\"reason\":\"   \"}", "{\"reason\":123}",
                "{\"reason\":{\"a\":1}}", "{\"reason\":true}", "{\"reason\":null}",
                "{\"reason\":[\"x\"]}", "{\"reason\":\"x\",\"extra\":1}",
                "{\"reason\":\"" + "x".repeat(501) + "\"}",
                "{\"reason\":\"" + "😀".repeat(501) + "\"}",
                "[]", "null", "[");
        assertValidationRejected(path, supervisorToken, index -> "cancel-invalid-0001", invalidBodies);
        assertError(postJson(path, null, supervisorToken, "cancel-invalid-0001", Map.of()),
                400, "VALIDATION_ERROR");

        assertError(postBytes(path, jsonWithInvalidUtf8Byte("{\"reason\":\"重复报修", "\"}"),
                supervisorToken, "cancel-utf8-0001", Map.of()), 400, "VALIDATION_ERROR");
        assertThat(idempotencyStore.allRecords().stream()
                .noneMatch(record -> "cancel-invalid-0001".equals(record.idempotencyKey())
                        || "cancel-utf8-0001".equals(record.idempotencyKey()))).isTrue();
        assertThat(auditsWithAction("work_order.cancelled")).isEmpty();
        assertThat(auditsWithAction("work_order.transition_rejected")).isEmpty();
        assertWorkOrderStatus(workOrderId, "pending_dispatch");

        assertError(postJson("/api/work-orders/0/cancel", validBody, supervisorToken,
                "cancel-zero-0001", Map.of()), 400, "VALIDATION_ERROR");
        assertError(postJson("/api/work-orders/99999/cancel", validBody, supervisorToken,
                "cancel-missing-0001", Map.of()), 404, "NOT_FOUND");
        assertThat(idempotencyStore.allRecords().stream()
                .noneMatch(record -> "cancel-zero-0001".equals(record.idempotencyKey())
                        || "cancel-missing-0001".equals(record.idempotencyKey()))).isTrue();

        String key = "cancel-idem-0001";
        HttpResponse<String> first = postJson(path, validBody, supervisorToken, key,
                Map.of("X-Trace-Id", "trace-cancel-0001"));
        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(first.headers().firstValue("Idempotent-Replay")).isEmpty();
        OpenApiSchemaValidator.validate("WorkOrderActionResult", first.body());
        Map<String, Object> firstBody = json(first);
        assertKeys(firstBody, "work_order_id", "order_no", "status", "updated_at", "cancel_reason");
        String orderNo = workOrderRepository.findById(workOrderId).orElseThrow().orderNo();
        assertFields(firstBody, "work_order_id", workOrderId, "order_no", orderNo,
                "status", "cancelled", "updated_at", "2026-12-17T01:00:00Z",
                "cancel_reason", "重复报修，取消");
        assertWorkOrderStatus(workOrderId, "cancelled");
        assertThat(workOrderRepository.cancelReason(workOrderId)).isEqualTo("重复报修，取消");
        List<StatusHistoryEntry> history = historyFor(workOrderId);
        assertHistoryStatuses(workOrderId, "pending_dispatch", "cancelled");
        assertThat(history.get(0).leftAt()).isEqualTo(T0);
        assertThat(history.get(1)).isEqualTo(new StatusHistoryEntry(
                workOrderId, "pending_dispatch", "cancelled", supervisorId, T0, null));
        AuditEntry cancelAudit = auditsWithAction("work_order.cancelled").getFirst();
        assertAuditActor(cancelAudit, supervisorId, "supervisor", workOrderId);
        assertThat(cancelAudit.traceId()).isEqualTo("trace-cancel-0001");
        assertThat(cancelAudit.ip()).isNotBlank();
        assertThat(cancelAudit.createdAt()).isEqualTo(T0);
        assertThat(cancelAudit.before()).containsExactlyInAnyOrderEntriesOf(
                Map.of("status", "pending_dispatch"));
        assertKeys(cancelAudit.after(), "status", "cancel_reason", "pause_closed",
                "released_reservation_ids", "auto_returned", "downtime_result", "equipment_status");
        assertFields(cancelAudit.after(), "status", "cancelled", "cancel_reason", "重复报修，取消",
                "pause_closed", false, "released_reservation_ids", List.of(), "auto_returned", List.of(),
                "downtime_result", "none", "equipment_status", "running");

        IdempotencyRecord record = idempotencyRecord(CANCEL_ENDPOINT, key);
        assertThat(record.actorId()).isEqualTo(supervisorId);
        assertThat(record.state()).isEqualTo("completed");
        assertThat(record.responseStatus()).isEqualTo(200);
        assertThat(record.requestHash()).isEqualTo(HashService.requestHash("POST", path, null, validBody));

        HttpResponse<String> replay = postJson(path, "{ \"reason\" : \"重复报修，取消\" }",
                supervisorToken, key, Map.of());
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(replay)).isEqualTo(firstBody);
        assertThat(auditsWithAction("work_order.cancelled")).hasSize(1);
        assertThat(historyFor(workOrderId)).hasSize(2);

        assertError(postJson(path, "{\"reason\":123}", supervisorToken, key, Map.of()),
                400, "VALIDATION_ERROR");
        assertError(postJson(path, "{\"reason\":{\"text\":\"x\"}}", supervisorToken, key, Map.of()),
                400, "VALIDATION_ERROR");
        assertError(postBytes(path, jsonWithInvalidUtf8Byte("{\"reason\":\"取消", "\"}"),
                supervisorToken, key, Map.of()), 400, "VALIDATION_ERROR");
        assertThat(auditsWithAction("work_order.cancelled")).hasSize(1);

        assertError(postJson(path, "{\"reason\":\"另一个原因\"}", supervisorToken, key, Map.of()),
                409, "IDEMPOTENCY_KEY_CONFLICT");
        assertThat(auditsWithAction("work_order.cancelled")).hasSize(1);

        assertError(postJson(path, "{\"reason\":\"再次取消\"}", supervisorToken,
                "cancel-idem-0002", Map.of()), 409, "INVALID_TRANSITION");
        assertThat(auditsWithAction("work_order.transition_rejected")).hasSize(1);
        assertThat(auditsWithAction("work_order.transition_rejected").getFirst().after())
                .containsEntry("attempted_action", "cancel")
                .containsEntry("error_code", "INVALID_TRANSITION");
        assertThat(idempotencyStore.allRecords().stream()
                .noneMatch(item -> "cancel-idem-0002".equals(item.idempotencyKey()))).isTrue();

        long boundaryId = createManualOrder(EQUIPMENT_C, "noise", "边界长度", false, operatorToken);
        String maxReason = "😀".repeat(500);
        HttpResponse<String> boundary = postJson("/api/work-orders/" + boundaryId + "/cancel",
                "{\"reason\":\"" + maxReason + "\"}", supervisorToken, "cancel-boundary-0001", Map.of());
        assertThat(boundary.statusCode()).isEqualTo(200);
        assertThat(json(boundary).get("cancel_reason")).isEqualTo(maxReason);
        assertThat(workOrderRepository.cancelReason(boundaryId)).isEqualTo(maxReason);
    }

    @Test
    void cancelAllowedStatusesAndRejectsOthersIncludingOrdersWithCycles() throws Exception {
        long pendingId = createManualOrder(EQUIPMENT_C, "overheat", "待派单", false, operatorToken);
        assertThat(postJson("/api/work-orders/" + pendingId + "/cancel", "{\"reason\":\"待派单取消\"}",
                supervisorToken, nextKey("cancel-pending"), Map.of()).statusCode()).isEqualTo(200);

        long assignedId = createManualOrder(EQUIPMENT_C, "noise", "已派单", false, operatorToken);
        dispatchOrder(assignedId);
        assertThat(postJson("/api/work-orders/" + assignedId + "/cancel", "{\"reason\":\"已派单取消\"}",
                supervisorToken, nextKey("cancel-assigned"), Map.of()).statusCode()).isEqualTo(200);

        long acceptedId = createManualOrder(EQUIPMENT_C, "vibration", "已接单", false, operatorToken);
        dispatchOrder(acceptedId);
        acceptOrder(acceptedId);
        assertThat(postJson("/api/work-orders/" + acceptedId + "/cancel", "{\"reason\":\"已接单取消\"}",
                supervisorToken, nextKey("cancel-accepted"), Map.of()).statusCode()).isEqualTo(200);
        assertHistoryStatuses(acceptedId, "pending_dispatch", "assigned", "accepted", "cancelled");

        List<String> rejectedStatuses = List.of(
                "in_progress", "pending_acceptance", "returned", "pending_close", "completed", "cancelled");
        long nextOrderId = 900L;
        for (String status : rejectedStatuses) {
            long seededId = seedOrder(nextOrderId, "WO-20261217-0" + nextOrderId, EQUIPMENT_C,
                    "overheat", status, operatorId);
            nextOrderId++;
            HttpResponse<String> response = postJson("/api/work-orders/" + seededId + "/cancel",
                    "{\"reason\":\"非法状态\"}", supervisorToken, nextKey("cancel-reject"), Map.of());
            assertThat(response.statusCode()).as(status).isEqualTo(409);
            assertThat(json(response).get("code")).as(status).isEqualTo("INVALID_TRANSITION");
            assertThat(workOrderRepository.findByIdForUpdate(seededId).orElseThrow().status())
                    .as(status).isEqualTo(status);
        }
        long acceptedWithCycleId = seedOrder(950L, "WO-20261217-0950", EQUIPMENT_C,
                "overheat", "accepted", operatorId);
        repairRepository.seedCycle(9001L, acceptedWithCycleId, 1, T0, null, 0L, false, T0);
        long pausedWithCycleId = seedOrder(951L, "WO-20261217-0951", EQUIPMENT_C,
                "noise", "paused", operatorId);
        repairRepository.seedCycle(9002L, pausedWithCycleId, 1, T0, null, 0L, false, T0);
        for (long seededId : List.of(acceptedWithCycleId, pausedWithCycleId)) {
            HttpResponse<String> response = postJson("/api/work-orders/" + seededId + "/cancel",
                    "{\"reason\":\"已有维修周期\"}", supervisorToken, nextKey("cancel-cycle"), Map.of());
            assertError(response, 409, "INVALID_TRANSITION");
        }
        assertThat(auditsWithAction("work_order.transition_rejected")).hasSize(rejectedStatuses.size() + 2);
        assertThat(auditsWithAction("work_order.cancelled")).hasSize(3);
        assertThat(repairRepository.findLatestCycle(acceptedWithCycleId)).isPresent();
        assertThat(repairRepository.findLatestCycle(pausedWithCycleId)).isPresent();
    }

    @Test
    void cancelPausedClosesPauseIntervalPreservesSnapshotAndReleasesDedupKeyC08() throws Exception {
        long workOrderId = createManualOrder(EQUIPMENT_C, "noise", "暂停中取消", true, operatorToken);
        syncActiveDowntimeToCatalog(EQUIPMENT_C, workOrderId);
        dispatchOrder(workOrderId);
        acceptOrder(workOrderId);
        assertThat(postJson("/api/work-orders/" + workOrderId + "/safety-confirmations",
                cConfirmBody(0, true, "已挂牌"), technicianToken,
                nextKey("pause-confirm"), Map.of()).statusCode()).isEqualTo(200);
        assertThat(repairRepository.findLatestCycle(workOrderId)).isEmpty();

        clock.setInstant(T2);
        HttpResponse<String> pausedResponse = postJson(
                "/api/work-orders/" + workOrderId + "/pause",
                "{\"reason\":\"waiting_parts\",\"note\":\"等空气滤芯\"}",
                technicianToken, nextKey("pause-action"), Map.of());
        assertThat(pausedResponse.statusCode()).isEqualTo(200);
        PauseRecord openPause = repairRepository.findOpenPauseForUpdate(workOrderId).orElseThrow();
        assertThat(openPause.startedAt()).isEqualTo(T2);
        assertThat(openPause.endedAt()).isNull();
        assertThat(repairRepository.findLatestCycle(workOrderId)).isEmpty();

        clock.setInstant(T5);
        HttpResponse<String> cancelled = postJson(
                "/api/work-orders/" + workOrderId + "/cancel",
                "{\"reason\":\"工单撤销\"}", supervisorToken, nextKey("cancel-paused"), Map.of());
        assertThat(cancelled.statusCode()).isEqualTo(200);
        Map<String, Object> body = json(cancelled);
        assertFields(body, "status", "cancelled", "updated_at", "2026-12-17T01:25:00Z",
                "cancel_reason", "工单撤销");

        PauseRecord closedPause = repairRepository.allPauses().getFirst();
        assertValues(closedPause.endedAt(), T5, closedPause.durationSeconds(), 900L,
                closedPause.startedAt(), T2, closedPause.pausedFromStatus(), "accepted",
                closedPause.reason(), "waiting_parts", closedPause.note(), "等空气滤芯");
        assertThat(repairRepository.allPauses()).allMatch(pause -> pause.endedAt() != null);
        assertThat(repairRepository.findOpenPauseForUpdate(workOrderId)).isEmpty();
        assertThat(repairRepository.allCycles()).isEmpty();

        WorkOrderActionState state = workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow();
        assertValues(state.status(), "cancelled", state.pausedFromStatus(), "accepted",
                state.pauseReason(), "waiting_parts", state.pauseNote(), "等空气滤芯",
                state.pauseStartedAt(), T2, state.pauseEndedAt(), T5);
        assertThat(workOrderRepository.cancelReason(workOrderId)).isEqualTo("工单撤销");

        List<StatusHistoryEntry> history = historyFor(workOrderId);
        assertHistoryStatuses(workOrderId, "pending_dispatch", "assigned", "accepted", "paused", "cancelled");
        assertThat(history.get(3).leftAt()).isEqualTo(T5);
        assertThat(history.get(4)).isEqualTo(new StatusHistoryEntry(
                workOrderId, "paused", "cancelled", supervisorId, T5, null));

        DowntimeRecord downtime = downtimeRepository.downtimes().getFirst();
        assertValues(downtime.status(), "ended", downtime.startedAt(), T0, downtime.endedAt(), T5);
        assertThat(downtimeRepository.links().getFirst().relationType()).isEqualTo("primary");
        assertEquipmentState(EQUIPMENT_C, "running", T5);

        AuditEntry cancelAudit = auditsWithAction("work_order.cancelled").getFirst();
        assertThat(cancelAudit.before()).containsEntry("status", "paused");
        assertKeys(cancelAudit.after(), "status", "cancel_reason", "pause_closed",
                "released_reservation_ids", "auto_returned", "downtime_result", "equipment_status");
        assertFields(cancelAudit.after(), "status", "cancelled", "cancel_reason", "工单撤销",
                "pause_closed", true, "released_reservation_ids", List.of(), "auto_returned", List.of(),
                "downtime_result", "ended", "equipment_status", "running");

        clock.setInstant(T6);
        long newOrderId = createManualOrder(EQUIPMENT_C, "noise", "取消后重新报修", false, operatorToken);
        assertThat(newOrderId).isNotEqualTo(workOrderId);
        assertWorkOrderStatus(newOrderId, "pending_dispatch");
        Map<String, Object> duplicateBody = new LinkedHashMap<>();
        duplicateBody.put("equipment_id", EQUIPMENT_C);
        duplicateBody.put("fault_type_code", "noise");
        duplicateBody.put("description", "同故障再次报修");
        duplicateBody.put("is_downtime", false);
        HttpResponse<String> merged = postJson("/api/work-orders",
                jsonMapper.writeValueAsString(duplicateBody), operatorToken,
                nextKey("c08-merged"), Map.of());
        assertThat(merged.statusCode()).isEqualTo(200);
        assertThat(json(merged).get("merged")).isEqualTo(true);
        assertThat(longValue(json(merged), "work_order_id")).isEqualTo(newOrderId);
    }

    @Test
    void cancelClosureCaseAGoldenReleasesRemainingAndAutoReturns() throws Exception {
        long partId = seedPart("SP-OIL-001", "空压机油", "桶", "3.00", "3.00");
        long workOrderId = createManualOrder(EQUIPMENT_C, "noise", "已接单部分发料后取消",
                true, operatorToken);
        syncActiveDowntimeToCatalog(EQUIPMENT_C, workOrderId);
        clock.setInstant(T1);
        dispatchOrder(workOrderId);
        acceptOrder(workOrderId);

        clock.setInstant(T2);
        long reservationId = reserve(workOrderId, partId, "2.00");
        clock.setInstant(T3);
        assertThat(issueReservation(reservationId, "1.00", storekeeperToken, nextKey("caseA-issue"))
                .statusCode()).isEqualTo(200);
        ReservationRecord beforeCancel = inventoryRepository.findReservationById(reservationId).orElseThrow();
        assertValues(beforeCancel.status(), "partially_issued", beforeCancel.issuedQuantity(), "1.00",
                beforeCancel.releasedQuantity(), "0.00", beforeCancel.returnedQuantity(), "0.00");

        clock.setInstant(T5);
        HttpResponse<String> cancelled = postJson(
                "/api/work-orders/" + workOrderId + "/cancel",
                "{\"reason\":\"重复报修，取消\"}", supervisorToken,
                "caseA-cancel-0001", Map.of("X-Trace-Id", "trace-caseA-cancel"));
        assertThat(cancelled.statusCode()).isEqualTo(200);
        assertFields(json(cancelled), "status", "cancelled", "cancel_reason", "重复报修，取消");

        assertPartQuantities(partId, "3.00", "0.00", "1.00", "1.00");
        assertReservation(reservationId, "returned", "2.00", "1.00", "1.00", "1.00");
        assertThat(inventoryRepository.hasActiveReservationForWorkOrder(workOrderId)).isFalse();

        List<StockMovementRecord> movements = inventoryRepository.findAllMovementsByPartId(partId);
        assertThat(movements).extracting(StockMovementRecord::type).containsExactly("receive", "issue", "return");
        StockMovementRecord returnMovement = movements.get(2);
        assertValues(returnMovement.partId(), partId, returnMovement.workOrderId(), workOrderId,
                returnMovement.reservationId(), reservationId, returnMovement.quantity(), "1.00",
                returnMovement.operatorId(), supervisorId, returnMovement.note(), null,
                returnMovement.createdAt(), T5);

        List<AuditEntry> releasedAudits = auditsWithAction("spare_part.released");
        assertThat(releasedAudits).hasSize(1);
        AuditEntry releasedAudit = releasedAudits.getFirst();
        assertAuditActor(releasedAudit, supervisorId, "supervisor", workOrderId);
        assertThat(releasedAudit.createdAt()).isEqualTo(T5);
        assertFields(releasedAudit.after(), "part_id", partId, "reservation_id", reservationId,
                "quantity", new BigDecimal("1.00"), "reservation_released_quantity", new BigDecimal("1.00"),
                "reservation_issued_quantity", new BigDecimal("1.00"),
                "reservation_returned_quantity", new BigDecimal("0.00"),
                "reservation_status", "released");

        List<AuditEntry> returnedAudits = auditsWithAction("spare_part.returned");
        assertThat(returnedAudits).hasSize(1);
        AuditEntry returnedAudit = returnedAudits.getFirst();
        assertAuditActor(returnedAudit, supervisorId, "supervisor", workOrderId);
        assertThat(returnedAudit.createdAt()).isEqualTo(T5);
        assertFields(returnedAudit.after(), "part_id", partId, "reservation_id", reservationId,
                "quantity", new BigDecimal("1.00"), "reservation_status", "returned",
                "reservation_issued_quantity", new BigDecimal("1.00"),
                "reservation_returned_quantity", new BigDecimal("1.00"),
                "reservation_released_quantity", new BigDecimal("1.00"),
                "returned_quantity", new BigDecimal("1.00"),
                "on_hand_quantity", new BigDecimal("3.00"), "reserved_quantity", new BigDecimal("0.00"));

        AuditEntry cancelAudit = auditsWithAction("work_order.cancelled").getFirst();
        assertFields(cancelAudit.after(), "status", "cancelled", "cancel_reason", "重复报修，取消",
                "pause_closed", false, "released_reservation_ids", List.of(reservationId),
                "downtime_result", "ended", "equipment_status", "running");
        List<Map<String, Object>> autoReturned = autoReturned(cancelAudit);
        assertThat(autoReturned).hasSize(1);
        assertFields(autoReturned.getFirst(), "reservation_id", reservationId,
                "quantity", new BigDecimal("1.00"));

        assertHistoryStatuses(workOrderId, "pending_dispatch", "assigned", "accepted", "cancelled");
        DowntimeRecord downtime = downtimeRepository.downtimes().getFirst();
        assertThat(downtime.status()).isEqualTo("ended");
        assertThat(downtime.endedAt()).isEqualTo(T5);
        assertEquipmentStatus(EQUIPMENT_C, "running");
        assertInventoryInvariants(partId);
    }

    @Test
    void cancelClosureCombinationCoversAllReservationStates() throws Exception {
        long oilId = seedPart("SP-OIL-001", "空压机油", "桶", "5.00", "5.00");
        long filterId = seedPart("SP-FILTER-001", "空气滤芯", "个", "5.00", "5.00");
        long workOrderId = createManualOrder(EQUIPMENT_C, "overheat", "组合取消", false, operatorToken);
        dispatchOrder(workOrderId);
        acceptOrder(workOrderId);

        long rActive = reserve(workOrderId, oilId, "1.00");
        long rPartial = reserve(workOrderId, oilId, "2.00");
        assertThat(issueReservation(rPartial, "1.00", storekeeperToken, nextKey("combo-issue"))
                .statusCode()).isEqualTo(200);
        long rIssued = reserve(workOrderId, filterId, "1.00");
        assertThat(issueReservation(rIssued, "1.00", storekeeperToken, nextKey("combo-issue"))
                .statusCode()).isEqualTo(200);
        long rReleased = reserve(workOrderId, filterId, "2.00");
        assertThat(issueReservation(rReleased, "1.00", storekeeperToken, nextKey("combo-issue"))
                .statusCode()).isEqualTo(200);
        assertThat(releaseReservation(rReleased, supervisorToken, nextKey("combo-release"))
                .statusCode()).isEqualTo(200);
        long rReleasedNoIssue = reserve(workOrderId, filterId, "1.00");
        assertThat(releaseReservation(rReleasedNoIssue, supervisorToken, nextKey("combo-release"))
                .statusCode()).isEqualTo(200);

        clock.setInstant(T5);
        HttpResponse<String> cancelled = postJson(
                "/api/work-orders/" + workOrderId + "/cancel",
                "{\"reason\":\"组合取消\"}", supervisorToken, nextKey("combo-cancel"), Map.of());
        assertThat(cancelled.statusCode()).isEqualTo(200);
        assertThat(json(cancelled).get("status")).isEqualTo("cancelled");

        assertReservationState(rActive, "released", "0.00", "1.00", "0.00");
        assertReservationState(rPartial, "returned", "1.00", "1.00", "1.00");
        assertThat(inventoryRepository.findReservationById(rPartial).orElseThrow().quantity())
                .isEqualByComparingTo("2.00");
        assertReservationState(rIssued, "returned", "1.00", "0.00", "1.00");
        assertReservationState(rReleased, "returned", "1.00", "1.00", "1.00");
        assertReservationState(rReleasedNoIssue, "released", "0.00", "1.00", "0.00");
        assertThat(inventoryRepository.hasActiveReservationForWorkOrder(workOrderId)).isFalse();
        assertThat(inventoryRepository.findReservationsByWorkOrderId(workOrderId))
                .allMatch(item -> !"active".equals(item.status())
                        && !"partially_issued".equals(item.status()));

        assertPartQuantities(oilId, "5.00", "0.00", "1.00", "1.00");
        assertPartQuantities(filterId, "5.00", "0.00", "2.00", "2.00");

        List<StockMovementRecord> oilMovements = inventoryRepository.findAllMovementsByPartId(oilId);
        assertThat(oilMovements).extracting(StockMovementRecord::type)
                .containsExactly("receive", "issue", "return");
        List<StockMovementRecord> filterMovements = inventoryRepository.findAllMovementsByPartId(filterId);
        assertThat(filterMovements).extracting(StockMovementRecord::type)
                .containsExactly("receive", "issue", "issue", "return", "return");
        List<StockMovementRecord> autoReturns = filterMovements.stream()
                .filter(movement -> "return".equals(movement.type()))
                .toList();
        assertThat(autoReturns).allMatch(movement -> movement.operatorId() == supervisorId
                && Long.valueOf(workOrderId).equals(movement.workOrderId())
                && movement.createdAt().equals(T5));

        AuditEntry cancelAudit = auditsWithAction("work_order.cancelled").getFirst();
        assertFields(cancelAudit.after(), "released_reservation_ids", List.of(rActive, rPartial),
                "downtime_result", "none", "equipment_status", "running");
        List<Map<String, Object>> autoReturned = autoReturned(cancelAudit);
        assertThat(autoReturned).hasSize(3);
        assertFields(autoReturned.get(0), "reservation_id", rPartial, "quantity", new BigDecimal("1.00"));
        assertFields(autoReturned.get(1), "reservation_id", rIssued, "quantity", new BigDecimal("1.00"));
        assertFields(autoReturned.get(2), "reservation_id", rReleased, "quantity", new BigDecimal("1.00"));
        assertThat(auditsWithAction("spare_part.returned")).hasSize(3);
        assertThat(auditsWithAction("spare_part.released")).hasSize(4);
        assertInventoryInvariants(oilId);
        assertInventoryInvariants(filterId);
    }

    @Test
    void cancelPrimaryPromotesEarliestActiveLinkedAndLinkedCancelKeepsPrimary() throws Exception {
        long primaryId = createManualOrder(EQUIPMENT_C, "overheat", "主工单", true, operatorToken);
        clock.setInstant(T1);
        long earliestLinkedId = createManualOrder(EQUIPMENT_C, "noise", "最早关联", false, operatorToken);
        syncActiveDowntimeToCatalog(EQUIPMENT_C, earliestLinkedId);
        clock.setInstant(T2);
        long laterLinkedId = createManualOrder(EQUIPMENT_C, "vibration", "较晚关联", false, operatorToken);

        clock.setInstant(T3);
        dispatchOrder(earliestLinkedId);
        acceptOrder(earliestLinkedId);
        assertThat(postJson("/api/work-orders/" + earliestLinkedId + "/safety-confirmations",
                cConfirmBody(0, true, "已挂牌"), technicianToken,
                nextKey("promote-confirm"), Map.of()).statusCode()).isEqualTo(200);
        assertThat(postJson("/api/work-orders/" + earliestLinkedId + "/start",
                "{\"expected_permit_version\":1}", technicianToken,
                nextKey("promote-start"), Map.of()).statusCode()).isEqualTo(200);
        assertEquipmentStatus(EQUIPMENT_C, "maintenance");
        DowntimeRecord downtime = downtimeRepository.downtimes().getFirst();
        assertThat(downtime.status()).isEqualTo("active");

        clock.setInstant(T5);
        assertThat(postJson("/api/work-orders/" + primaryId + "/cancel",
                "{\"reason\":\"取消主工单\"}", supervisorToken,
                nextKey("promote-cancel"), Map.of()).statusCode()).isEqualTo(200);
        Map<Long, String> relations = downtimeRelations(downtime.id());
        assertThat(relations).containsEntry(primaryId, "linked")
                .containsEntry(earliestLinkedId, "primary")
                .containsEntry(laterLinkedId, "linked");
        assertThat(relations.values().stream().filter("primary"::equals).count()).isEqualTo(1);
        assertThat(downtimeRepository.downtimes().getFirst().status()).isEqualTo("active");
        assertEquipmentStatus(EQUIPMENT_C, "maintenance");
        AuditEntry primaryCancelAudit = auditsWithAction("work_order.cancelled").get(0);
        assertThat(primaryCancelAudit.before()).containsEntry("status", "pending_dispatch");
        assertFields(primaryCancelAudit.after(), "downtime_result", "primary_reassigned",
                "equipment_status", "maintenance", "pause_closed", false);

        assertThat(postJson("/api/work-orders/" + laterLinkedId + "/cancel",
                "{\"reason\":\"取消关联工单\"}", supervisorToken,
                nextKey("promote-cancel"), Map.of()).statusCode()).isEqualTo(200);
        Map<Long, String> relationsAfterLinkedCancel = downtimeRelations(downtime.id());
        assertThat(relationsAfterLinkedCancel)
                .containsEntry(primaryId, "linked")
                .containsEntry(earliestLinkedId, "primary")
                .containsEntry(laterLinkedId, "linked");
        assertThat(relationsAfterLinkedCancel.values().stream().filter("primary"::equals).count())
                .isEqualTo(1);
        assertThat(downtimeRepository.downtimes().getFirst().status()).isEqualTo("active");
        assertEquipmentStatus(EQUIPMENT_C, "maintenance");
        AuditEntry linkedCancelAudit = auditsWithAction("work_order.cancelled").get(1);
        assertFields(linkedCancelAudit.after(), "downtime_result", "active",
                "equipment_status", "maintenance");
    }

    @Test
    void cancelPrimaryWithoutOtherActiveEndsDowntimeAndKeepsPrimaryRow() throws Exception {
        long primaryId = createManualOrder(EQUIPMENT_C, "overheat", "唯一活跃主工单", true, operatorToken);
        DowntimeRecord downtime = downtimeRepository.downtimes().getFirst();
        long pendingCloseLinkedId = seedOrder(960L, "WO-20261217-0960", EQUIPMENT_C,
                "noise", "pending_close", operatorId);
        downtimeRepository.linkWorkOrder(downtime.id(), pendingCloseLinkedId, "linked", T1);
        long cancelledLinkedId = seedOrder(961L, "WO-20261217-0961", EQUIPMENT_C,
                "vibration", "cancelled", operatorId);
        downtimeRepository.linkWorkOrder(downtime.id(), cancelledLinkedId, "linked", T1);

        clock.setInstant(T5);
        assertThat(postJson("/api/work-orders/" + primaryId + "/cancel",
                "{\"reason\":\"无活跃工单\"}", supervisorToken,
                nextKey("end-cancel"), Map.of()).statusCode()).isEqualTo(200);
        DowntimeRecord ended = downtimeRepository.downtimes().getFirst();
        assertThat(ended.status()).isEqualTo("ended");
        assertThat(ended.endedAt()).isEqualTo(T5);
        Map<Long, String> relations = downtimeRelations(downtime.id());
        assertThat(relations).containsEntry(primaryId, "primary")
                .containsEntry(pendingCloseLinkedId, "linked")
                .containsEntry(cancelledLinkedId, "linked");
        assertEquipmentStatus(EQUIPMENT_C, "running");
        AuditEntry audit = auditsWithAction("work_order.cancelled").getFirst();
        assertFields(audit.after(), "downtime_result", "ended", "equipment_status", "running");
    }

    @Test
    void cancelDoesNotModifyEndedDowntime() throws Exception {
        long workOrderId = createManualOrder(EQUIPMENT_B, "overheat", "已结束停机关联", false, operatorToken);
        long downtimeId = downtimeRepository.create(new NewDowntime(
                EQUIPMENT_B, T0, "既有停机", "manual_report", "active", T0));
        downtimeRepository.linkWorkOrder(downtimeId, workOrderId, "primary", T0);
        assertThat(downtimeRepository.endActiveDowntime(downtimeId, T1)).isEqualTo(1);
        DowntimeRecord endedBefore = downtimeRepository.downtimes().getFirst();

        clock.setInstant(T5);
        assertThat(postJson("/api/work-orders/" + workOrderId + "/cancel",
                "{\"reason\":\"不影响已结束停机\"}", supervisorToken,
                nextKey("ended-cancel"), Map.of()).statusCode()).isEqualTo(200);
        DowntimeRecord endedAfter = downtimeRepository.downtimes().getFirst();
        assertThat(endedAfter).isEqualTo(endedBefore);
        assertThat(endedAfter.status()).isEqualTo("ended");
        assertThat(endedAfter.endedAt()).isEqualTo(T1);
        assertThat(downtimeRelations(downtimeId)).containsExactlyInAnyOrderEntriesOf(
                Map.of(workOrderId, "primary"));
        assertEquipmentStatus(EQUIPMENT_B, "running");
        AuditEntry audit = auditsWithAction("work_order.cancelled").getFirst();
        assertFields(audit.after(), "downtime_result", "none", "equipment_status", "running");
    }

    @Test
    void concurrentCancelPrimaryAndCreateLinkedOrderC18() throws Exception {
        long primaryId = createManualOrder(EQUIPMENT_C, "overheat", "并发主工单", true, operatorToken);
        long downtimeId = downtimeRepository.downtimes().getFirst().id();
        clock.setInstant(T1);
        Map<String, Object> createBody = new LinkedHashMap<>();
        createBody.put("equipment_id", EQUIPMENT_C);
        createBody.put("fault_type_code", "noise");
        createBody.put("description", "并发新建关联工单");
        createBody.put("is_downtime", false);
        String createJson = jsonMapper.writeValueAsString(createBody);
        List<HttpResponse<String>> responses = runConcurrently(2, index -> () -> index == 0
                ? postJson("/api/work-orders/" + primaryId + "/cancel",
                        "{\"reason\":\"并发取消主工单\"}", supervisorToken, "c18-cancel-0001", Map.of())
                : postJson("/api/work-orders", createJson, operatorToken, "c18-create-0001", Map.of()));
        HttpResponse<String> cancelResponse = responses.get(0);
        HttpResponse<String> createResponse = responses.get(1);
        assertThat(cancelResponse.statusCode()).isEqualTo(200);
        assertThat(createResponse.statusCode()).isEqualTo(201);
        long newOrderId = longValue(json(createResponse), "work_order_id");

        assertWorkOrderStatus(primaryId, "cancelled");
        assertWorkOrderStatus(newOrderId, "pending_dispatch");
        DowntimeRecord downtime = downtimeRepository.downtimes().getFirst();
        Map<Long, String> relations = downtimeRelations(downtimeId);
        if ("active".equals(downtime.status())) {
            assertThat(relations).containsEntry(primaryId, "linked")
                    .containsEntry(newOrderId, "primary");
            assertThat(relations.values().stream().filter("primary"::equals).count()).isEqualTo(1);
            assertEquipmentStatus(EQUIPMENT_C, "down");
            assertThat(auditsWithAction("work_order.cancelled").getFirst().after())
                    .containsEntry("downtime_result", "primary_reassigned");
        } else {
            assertThat(downtime.status()).isEqualTo("ended");
            assertThat(downtime.endedAt()).isEqualTo(T1);
            assertThat(relations).containsEntry(primaryId, "primary");
            assertThat(relations).doesNotContainKey(newOrderId);
            assertThat(relations.values().stream().filter("primary"::equals).count()).isEqualTo(1);
            assertEquipmentStatus(EQUIPMENT_C, "running");
            assertThat(auditsWithAction("work_order.cancelled").getFirst().after())
                    .containsEntry("downtime_result", "ended");
        }
    }

    @Test
    void concurrentCancelAndIssueOrdersSeriallyC19() throws Exception {
        long partId = seedPart("SP-OIL-001", "空压机油", "桶", "3.00", "3.00");
        long workOrderId = createManualOrder(EQUIPMENT_C, "noise", "并发取消与发料",
                true, operatorToken);
        syncActiveDowntimeToCatalog(EQUIPMENT_C, workOrderId);
        dispatchOrder(workOrderId);
        acceptOrder(workOrderId);
        long reservationId = reserve(workOrderId, partId, "2.00");
        assertThat(issueReservation(reservationId, "1.00", storekeeperToken,
                nextKey("c19-issue-setup")).statusCode()).isEqualTo(200);

        clock.setInstant(T1);
        List<HttpResponse<String>> responses = runConcurrently(2, index -> () -> index == 0
                ? postJson("/api/work-orders/" + workOrderId + "/cancel",
                        "{\"reason\":\"并发取消\"}", supervisorToken, "c19-cancel-0001", Map.of())
                : postJson("/api/reservations/" + reservationId + "/issue",
                        "{\"quantity\":\"1.00\"}", storekeeperToken, "c19-issue-0001", Map.of()));
        HttpResponse<String> cancelResponse = responses.get(0);
        HttpResponse<String> issueResponse = responses.get(1);
        assertThat(cancelResponse.statusCode()).isEqualTo(200);
        boolean issueSucceeded = issueResponse.statusCode() == 200;
        if (!issueSucceeded) {
            assertError(issueResponse, 409, "RESERVATION_EXCEEDED");
        }
        WorkOrderActionState state = workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow();
        assertThat(state.status()).isEqualTo("cancelled");
        assertThat(workOrderRepository.cancelReason(workOrderId)).isEqualTo("并发取消");
        ReservationRecord reservation = inventoryRepository.findReservationById(reservationId).orElseThrow();
        assertThat(reservation.status()).isEqualTo("returned");
        String expectedIssued = issueSucceeded ? "2.00" : "1.00";
        String expectedReleased = issueSucceeded ? "0.00" : "1.00";
        assertThat(reservation.issuedQuantity()).isEqualByComparingTo(expectedIssued);
        assertThat(reservation.returnedQuantity()).isEqualByComparingTo(expectedIssued);
        assertThat(reservation.releasedQuantity()).isEqualByComparingTo(expectedReleased);
        assertThat(inventoryRepository.hasActiveReservationForWorkOrder(workOrderId)).isFalse();
        assertThat(inventoryRepository.findReservationsByWorkOrderId(workOrderId))
                .allMatch(item -> "returned".equals(item.status()));

        SparePartRecord part = inventoryRepository.findSparePartById(partId).orElseThrow();
        assertThat(part.onHandQuantity()).isEqualByComparingTo("3.00");
        assertThat(part.reservedQuantity()).isEqualByComparingTo("0.00");
        assertThat(part.availableQuantity()).isEqualByComparingTo("3.00");
        assertThat(part.issuedQuantity()).isEqualByComparingTo(expectedIssued);
        assertThat(part.returnedQuantity()).isEqualByComparingTo(expectedIssued);
        List<StockMovementRecord> movements = inventoryRepository.findAllMovementsByPartId(partId);
        assertThat(movements.stream().filter(m -> "receive".equals(m.type())).count()).isEqualTo(1);
        assertThat(movements.stream().filter(m -> "issue".equals(m.type())).count())
                .isEqualTo(issueSucceeded ? 2 : 1);
        List<StockMovementRecord> returns = movements.stream()
                .filter(m -> "return".equals(m.type())).toList();
        assertThat(returns).hasSize(1);
        assertThat(returns.getFirst().quantity()).isEqualByComparingTo(expectedIssued);
        assertThat(returns.getFirst().operatorId()).isEqualTo(supervisorId);
        assertThat(returns.getFirst().createdAt()).isEqualTo(T1);
        assertThat(auditsWithAction("work_order.cancelled")).hasSize(1);
        assertThat(auditsWithAction("spare_part.returned")).hasSize(1);
        assertThat(auditsWithAction("spare_part.issued").size()).isEqualTo(issueSucceeded ? 2 : 1);
        if (!issueSucceeded) {
            assertThat(idempotencyStore.allRecords().stream()
                    .noneMatch(item -> "c19-issue-0001".equals(item.idempotencyKey()))).isTrue();
        }
        DowntimeRecord downtime = downtimeRepository.downtimes().getFirst();
        assertThat(downtime.status()).isEqualTo("ended");
        assertThat(downtime.endedAt()).isEqualTo(T1);
        assertEquipmentStatus(EQUIPMENT_C, "running");
        assertInventoryInvariants(partId);
    }

    @Test
    void concurrentCancelAndSimulatedAlarmOnSameEquipmentKeepConsistentEquipmentAndDowntimeState()
            throws Exception {
        long workOrderId = createManualOrder(EQUIPMENT_C, "overheat", "并发取消与告警",
                true, operatorToken);
        clock.setInstant(T1);
        List<HttpResponse<String>> responses = runConcurrently(2, index -> () -> index == 0
                ? postJson("/api/work-orders/" + workOrderId + "/cancel",
                        "{\"reason\":\"并发取消\"}", supervisorToken, nextKey("f10-cancel"), Map.of())
                : postJson("/api/equipment/" + EQUIPMENT_C + "/simulated-alarms",
                        "{\"occurred_at\":\"2026-12-17T09:00:00+08:00\","
                                + "\"fault_type_code\":\"noise\","
                                + "\"raw_fault_text\":\"并发噪声\",\"is_downtime\":true}",
                        supervisorToken, nextKey("f10-alarm"), Map.of()));
        HttpResponse<String> cancelResponse = responses.get(0);
        HttpResponse<String> alarmResponse = responses.get(1);
        assertThat(cancelResponse.statusCode()).isEqualTo(200);
        assertThat(alarmResponse.statusCode()).isEqualTo(201);
        long newOrderId = longValue(json(alarmResponse), "work_order_id");

        assertWorkOrderStatus(workOrderId, "cancelled");
        assertWorkOrderStatus(newOrderId, "pending_dispatch");
        List<DowntimeRecord> activeDowntimes = downtimeRepository.downtimes().stream()
                .filter(downtime -> "active".equals(downtime.status()))
                .toList();
        assertThat(activeDowntimes).hasSize(1);
        long activeDowntimeId = activeDowntimes.getFirst().id();
        Map<Long, String> relations = downtimeRelations(activeDowntimeId);
        assertThat(relations).containsEntry(newOrderId, "primary");
        assertThat(relations.values().stream().filter("primary"::equals).count()).isEqualTo(1);
        assertThat(relations.getOrDefault(workOrderId, "linked")).isNotEqualTo("primary");
        assertEquipmentStatus(EQUIPMENT_C, "down");
        assertThat(auditsWithAction("work_order.cancelled")).hasSize(1);
        assertThat(intakeRepository.sourceEvents()).hasSize(2);
    }

    @Test
    void concurrentCancelCrossReturnedActiveReservationsKeepsInvariantsAndReleasesOpenOnes()
            throws Exception {
        long partOne = seedPart("SP-CROSS-001", "交叉备件1", "个", "5.00", "5.00");
        long partTwo = seedPart("SP-CROSS-002", "交叉备件2", "个", "5.00", "5.00");
        long orderA = createManualOrder(EQUIPMENT_C, "overheat", "交叉工单A", false, operatorToken);
        long orderB = createManualOrder(EQUIPMENT_B, "noise", "交叉工单B", false, operatorToken);
        dispatchOrder(orderA);
        acceptOrder(orderA);
        dispatchOrder(orderB);
        acceptOrder(orderB);

        long aPartOne = reserve(orderA, partOne, "1.00");
        assertThat(issueReservation(aPartOne, "1.00", storekeeperToken, nextKey("cross-a1-issue"))
                .statusCode()).isEqualTo(200);
        assertThat(returnReservation(aPartOne, "1.00", storekeeperToken, nextKey("cross-a1-return"))
                .statusCode()).isEqualTo(200);
        long aPartTwo = reserve(orderA, partTwo, "1.00");

        long bPartOne = reserve(orderB, partOne, "1.00");
        long bPartTwo = reserve(orderB, partTwo, "1.00");
        assertThat(issueReservation(bPartTwo, "1.00", storekeeperToken, nextKey("cross-b2-issue"))
                .statusCode()).isEqualTo(200);
        assertThat(returnReservation(bPartTwo, "1.00", storekeeperToken, nextKey("cross-b2-return"))
                .statusCode()).isEqualTo(200);

        List<HttpResponse<String>> responses = runConcurrently(2, index -> () -> index == 0
                ? postJson("/api/work-orders/" + orderA + "/cancel", "{\"reason\":\"并发取消A\"}",
                        supervisorToken, nextKey("cross-cancel-a"), Map.of())
                : postJson("/api/work-orders/" + orderB + "/cancel", "{\"reason\":\"并发取消B\"}",
                        supervisorToken, nextKey("cross-cancel-b"), Map.of()));
        assertThat(responses.get(0).statusCode()).isEqualTo(200);
        assertThat(responses.get(1).statusCode()).isEqualTo(200);

        assertThat(inventoryRepository.findReservationById(aPartOne).orElseThrow().status())
                .isEqualTo("returned");
        assertThat(inventoryRepository.findReservationById(aPartTwo).orElseThrow().status())
                .isEqualTo("released");
        assertThat(inventoryRepository.findReservationById(bPartOne).orElseThrow().status())
                .isEqualTo("released");
        assertThat(inventoryRepository.findReservationById(bPartTwo).orElseThrow().status())
                .isEqualTo("returned");
        for (long partId : List.of(partOne, partTwo)) {
            assertPartQuantities(partId, "5.00", "0.00", "1.00", "1.00");
            assertInventoryInvariants(partId);
        }
        assertThat(auditsWithAction("spare_part.released")).hasSize(2);
        assertThat(auditsWithAction("spare_part.returned")).hasSize(2);
        assertThat(auditsWithAction("work_order.cancelled")).hasSize(2);
    }

    private void assertFields(Map<String, Object> map, Object... keyValues) {
        assertThat(keyValues.length % 2).as("key/value pairs").isZero();
        for (int i = 0; i < keyValues.length; i += 2) {
            String key = (String) keyValues[i];
            Object expected = keyValues[i + 1];
            Object actual = map.get(key);
            if (expected instanceof Number expectedNumber && actual instanceof Number actualNumber) {
                assertThat(new BigDecimal(actualNumber.toString())).as(key)
                        .isEqualByComparingTo(expectedNumber.toString());
            } else {
                assertThat(actual).as(key).isEqualTo(expected);
            }
        }
    }

    private void assertValues(Object... actualExpected) {
        assertThat(actualExpected.length % 2).as("actual/expected pairs").isZero();
        for (int i = 0; i < actualExpected.length; i += 2) {
            Object actual = actualExpected[i];
            Object expected = actualExpected[i + 1];
            if (actual instanceof BigDecimal decimal && expected instanceof String expectedText) {
                assertThat(decimal).as("value #" + (i / 2)).isEqualByComparingTo(expectedText);
            } else {
                assertThat(actual).as("value #" + (i / 2)).isEqualTo(expected);
            }
        }
    }

    private void assertReservation(long reservationId, String status, String quantity,
                                   String issued, String released, String returned) {
        ReservationRecord reservation = inventoryRepository.findReservationById(reservationId).orElseThrow();
        assertValues(reservation.status(), status, reservation.quantity(), quantity,
                reservation.issuedQuantity(), issued, reservation.releasedQuantity(), released,
                reservation.returnedQuantity(), returned);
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

    private void assertWorkOrderStatus(long workOrderId, String status) {
        assertThat(workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow().status())
                .isEqualTo(status);
    }

    private void assertEquipmentStatus(long equipmentId, String status) {
        assertThat(catalogRepository.findEquipmentById(equipmentId).orElseThrow().status())
                .isEqualTo(status);
    }

    private void assertEquipmentState(long equipmentId, String status, Instant updatedAt) {
        EquipmentRecord equipment = catalogRepository.findEquipmentById(equipmentId).orElseThrow();
        assertThat(equipment.status()).isEqualTo(status);
        assertThat(equipment.updatedAt()).isEqualTo(updatedAt);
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

    private IdempotencyRecord idempotencyRecord(String endpoint, String key) {
        return idempotencyStore.allRecords().stream()
                .filter(item -> item.endpoint().equals(endpoint))
                .filter(item -> item.idempotencyKey().equals(key))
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

    private void assertReservationState(long reservationId, String status, String issued,
                                        String released, String returned) {
        ReservationRecord reservation = inventoryRepository.findReservationById(reservationId).orElseThrow();
        assertThat(reservation.status()).isEqualTo(status);
        assertThat(reservation.issuedQuantity()).isEqualByComparingTo(issued);
        assertThat(reservation.releasedQuantity()).isEqualByComparingTo(released);
        assertThat(reservation.returnedQuantity()).isEqualByComparingTo(returned);
    }

    private void assertPartQuantities(long partId, String onHand, String reserved,
                                      String issued, String returned) {
        SparePartRecord part = inventoryRepository.findSparePartById(partId).orElseThrow();
        assertThat(part.onHandQuantity()).isEqualByComparingTo(onHand);
        assertThat(part.reservedQuantity()).isEqualByComparingTo(reserved);
        assertThat(part.availableQuantity()).isEqualByComparingTo(onHand);
        assertThat(part.issuedQuantity()).isEqualByComparingTo(issued);
        assertThat(part.returnedQuantity()).isEqualByComparingTo(returned);
    }

    private HttpResponse<String> issueReservation(long reservationId, String quantity,
                                                  String bearerToken, String key) throws Exception {
        return postJson("/api/reservations/" + reservationId + "/issue",
                "{\"quantity\":\"" + quantity + "\"}", bearerToken, key, Map.of());
    }

    private HttpResponse<String> returnReservation(long reservationId, String quantity,
                                                   String bearerToken, String key) throws Exception {
        return postJson("/api/reservations/" + reservationId + "/return",
                "{\"quantity\":\"" + quantity + "\"}", bearerToken, key, Map.of());
    }

    private HttpResponse<String> releaseReservation(long reservationId, String bearerToken,
                                                    String key) throws Exception {
        return postJson("/api/reservations/" + reservationId + "/release", null, bearerToken, key, Map.of());
    }

    private Map<Long, String> downtimeRelations(long downtimeId) {
        Map<Long, String> relations = new LinkedHashMap<>();
        for (InMemoryDowntimeRepository.LinkRecord link : downtimeRepository.links()) {
            if (link.downtimeId() == downtimeId) {
                relations.put(link.workOrderId(), link.relationType());
            }
        }
        return relations;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> autoReturned(AuditEntry audit) {
        return (List<Map<String, Object>>) audit.after().get("auto_returned");
    }

    private long seedPart(String partCode, String name, String unit, String onHand, String received) {
        long partId = inventoryRepository.addSparePart(partCode, name, unit,
                new BigDecimal(onHand), new BigDecimal("2.00"), "CNY", new BigDecimal("100.00"), T0, T0);
        inventoryRepository.insertStockMovement(partId, null, null, "receive",
                new BigDecimal(received), storekeeperId, "期初库存", T0);
        return partId;
    }

    private void assertInventoryInvariants(long partId) {
        SparePartRecord part = inventoryRepository.findSparePartById(partId).orElseThrow();
        List<StockMovementRecord> movements = inventoryRepository.findAllMovementsByPartId(partId);
        BigDecimal received = BigDecimal.ZERO;
        BigDecimal issued = BigDecimal.ZERO;
        BigDecimal returned = BigDecimal.ZERO;
        for (StockMovementRecord movement : movements) {
            switch (movement.type()) {
                case "receive" -> received = received.add(movement.quantity());
                case "issue" -> issued = issued.add(movement.quantity());
                case "return" -> returned = returned.add(movement.quantity());
                default -> throw new AssertionError("unknown movement type " + movement.type());
            }
        }
        BigDecimal reservedRemaining = BigDecimal.ZERO;
        for (ReservationRecord reservation : inventoryRepository.findReservationsByPartId(partId)) {
            assertThat(reservation.quantity()).isGreaterThan(BigDecimal.ZERO);
            assertThat(reservation.issuedQuantity()).isGreaterThanOrEqualTo(BigDecimal.ZERO);
            assertThat(reservation.releasedQuantity()).isGreaterThanOrEqualTo(BigDecimal.ZERO);
            assertThat(reservation.returnedQuantity()).isGreaterThanOrEqualTo(BigDecimal.ZERO);
            assertThat(reservation.returnedQuantity()).isLessThanOrEqualTo(reservation.issuedQuantity());
            assertThat(reservation.issuedQuantity().add(reservation.releasedQuantity()))
                    .isLessThanOrEqualTo(reservation.quantity());
            BigDecimal remaining = reservation.quantity()
                    .subtract(reservation.issuedQuantity())
                    .subtract(reservation.releasedQuantity());
            if ("issued".equals(reservation.status())
                    || "released".equals(reservation.status())
                    || "returned".equals(reservation.status())) {
                assertThat(remaining).isEqualByComparingTo("0.00");
            }
            if ("returned".equals(reservation.status())) {
                assertThat(reservation.returnedQuantity())
                        .isEqualByComparingTo(reservation.issuedQuantity());
            }
            if ("active".equals(reservation.status())
                    || "partially_issued".equals(reservation.status())) {
                reservedRemaining = reservedRemaining.add(remaining);
            }
        }
        assertThat(part.onHandQuantity()).isEqualByComparingTo(received.subtract(issued).add(returned));
        assertThat(part.reservedQuantity()).isEqualByComparingTo(reservedRemaining);
        assertThat(part.availableQuantity())
                .isEqualByComparingTo(part.onHandQuantity().subtract(part.reservedQuantity()));
        assertThat(part.issuedQuantity()).isEqualByComparingTo(issued);
        assertThat(part.returnedQuantity()).isEqualByComparingTo(returned);
        assertThat(part.onHandQuantity()).isGreaterThanOrEqualTo(BigDecimal.ZERO);
        assertThat(part.reservedQuantity()).isGreaterThanOrEqualTo(BigDecimal.ZERO);
        assertThat(part.availableQuantity()).isGreaterThanOrEqualTo(BigDecimal.ZERO);
        assertThat(part.returnedQuantity()).isLessThanOrEqualTo(part.issuedQuantity());
    }

    private void dispatchOrder(long workOrderId) throws Exception {
        assertThat(postJson("/api/work-orders/" + workOrderId + "/dispatch",
                "{\"technician_id\":" + technicianId + "}", supervisorToken,
                nextKey("setup-dispatch"), Map.of()).statusCode()).isEqualTo(200);
    }

    private void acceptOrder(long workOrderId) throws Exception {
        assertThat(postJson("/api/work-orders/" + workOrderId + "/accept",
                null, technicianToken, nextKey("setup-accept"), Map.of()).statusCode()).isEqualTo(200);
    }

    private long reserve(long workOrderId, long partId, String quantity) throws Exception {
        HttpResponse<String> reserved = postJson("/api/work-orders/" + workOrderId + "/reservations",
                "{\"part_id\":" + partId + ",\"quantity\":\"" + quantity + "\"}",
                technicianToken, nextKey("setup-reserve"), Map.of());
        assertThat(reserved.statusCode()).isEqualTo(201);
        return longValue(json(reserved), "id");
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

    private long seedOrder(long id, String orderNo, long equipmentId, String faultTypeCode,
                           String status, Long reporterId) {
        workOrderRepository.seedExistingOrder(new WorkOrderRecord(
                id, orderNo, equipmentId, "air_compressor", "C", "manual_report",
                faultTypeCode, null, "medium", status, "种子工单", "种子",
                false, reporterId, T0));
        return id;
    }

    private void syncActiveDowntimeToCatalog(long equipmentId, long workOrderId) {
        DowntimeRecord active = downtimeRepository.downtimes().stream()
                .filter(d -> d.equipmentId() == equipmentId && "active".equals(d.status()))
                .findFirst().orElseThrow();
        catalogRepository.addActiveDowntime(equipmentId,
                new ActiveDowntimeRecord(active.id(), active.startedAt(), active.reason(), "active"));
        catalogRepository.linkActiveDowntimeWorkOrder(equipmentId, workOrderId);
    }

    private String cConfirmBody(int expectedVersion, boolean satisfied, String evidence) {
        Map<String, Object> check = new LinkedHashMap<>();
        check.put("check_code", "loto");
        check.put("satisfied", satisfied);
        check.put("evidence", evidence);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("expected_version", expectedVersion);
        body.put("checks", List.of(check));
        return jsonMapper.writeValueAsString(body);
    }
}
