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
import com.equipops.downtime.DowntimeRepository.DowntimeRecord;
import com.equipops.downtime.DowntimeRepository.NewDowntime;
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
import com.equipops.testsupport.OpenApiSchemaValidator;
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
                "JWT_SECRET=test-cancel-jwt-secret-at-least-32-bytes-long"
        })
@Import(WorkOrderCancelHttpIntegrationTest.TestConfig.class)
class WorkOrderCancelHttpIntegrationTest {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");
    private static final Instant T1 = T0.plusSeconds(300);
    private static final Instant T2 = T0.plusSeconds(600);
    private static final Instant T3 = T0.plusSeconds(900);
    private static final Instant T5 = T0.plusSeconds(1500);
    private static final Instant T6 = T0.plusSeconds(1800);
    private static final long EQUIPMENT_A = 100L;
    private static final long EQUIPMENT_C = 200L;
    private static final long EQUIPMENT_B = 300L;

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
    private long supervisorId;
    private long storekeeperId;
    private String operatorToken;
    private String technicianToken;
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
        supervisorId = userRepository.addUser(
                "supervisor1", "演示维修主管", "DemoPass123", Role.SUPERVISOR, null, true);
        storekeeperId = userRepository.addUser(
                "storekeeper1", "演示备件员", "DemoPass123", Role.STOREKEEPER, null, true);
        operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        storekeeperToken = token(storekeeperId, "storekeeper1", Role.STOREKEEPER, null);

        catalogRepository.addEquipment(equipment(EQUIPMENT_A, "CP-01-001", "1号空压机", "A", "workshop_1"));
        catalogRepository.addEquipment(equipment(EQUIPMENT_C, "CP-01-002", "2号空压机", "C", "workshop_1"));
        catalogRepository.addEquipment(equipment(EQUIPMENT_B, "CP-01-003", "3号空压机", "B", "workshop_1"));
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
    void cancelRoleValidationIdempotencyAndNoSideEffects() throws Exception {
        long workOrderId = createManualOrder(EQUIPMENT_C, "overheat", "取消校验", false, operatorToken);
        String path = "/api/work-orders/" + workOrderId + "/cancel";
        String validBody = "{\"reason\":\"重复报修，取消\"}";

        HttpResponse<String> unauthorized = postJson(path, validBody, null, "cancel-unauth-0001", Map.of());
        assertThat(unauthorized.statusCode()).isEqualTo(401);

        for (String forbiddenToken : List.of(operatorToken, technicianToken, storekeeperToken)) {
            HttpResponse<String> forbidden = postJson(path, validBody, forbiddenToken,
                    "cancel-forbid-0001", Map.of());
            assertThat(forbidden.statusCode()).isEqualTo(403);
            assertThat(json(forbidden).get("code")).isEqualTo("FORBIDDEN");
        }
        assertThat(idempotencyStore.allRecords()).noneMatch(
                record -> record.endpoint().equals("POST /api/work-orders/{id}/cancel"));

        HttpResponse<String> missingKey = postJson(path, validBody, supervisorToken, null, Map.of());
        assertThat(missingKey.statusCode()).isEqualTo(400);
        assertThat(json(missingKey).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        HttpResponse<String> missingKeyInvalidUtf8 = postBytes(path,
                jsonWithInvalidUtf8Byte("{\"reason\":\"取消", "\"}"), supervisorToken, null, Map.of());
        assertThat(missingKeyInvalidUtf8.statusCode()).isEqualTo(400);
        assertThat(json(missingKeyInvalidUtf8).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");

        List<String> invalidBodies = List.of(
                "{}",
                "{\"reason\":\"\"}",
                "{\"reason\":\"   \"}",
                "{\"reason\":123}",
                "{\"reason\":{\"a\":1}}",
                "{\"reason\":true}",
                "{\"reason\":null}",
                "{\"reason\":[\"x\"]}",
                "{\"reason\":\"x\",\"extra\":1}",
                "{\"reason\":\"" + "x".repeat(501) + "\"}",
                "{\"reason\":\"" + "😀".repeat(501) + "\"}",
                "[]",
                "null",
                "[");
        for (String invalidBody : invalidBodies) {
            HttpResponse<String> invalid = postJson(path, invalidBody, supervisorToken,
                    "cancel-invalid-0001", Map.of());
            assertThat(invalid.statusCode()).as(invalidBody).isEqualTo(400);
            assertThat(json(invalid).get("code")).as(invalidBody).isEqualTo("VALIDATION_ERROR");
        }
        HttpResponse<String> missingBody = postJson(path, null, supervisorToken,
                "cancel-invalid-0001", Map.of());
        assertThat(missingBody.statusCode()).isEqualTo(400);
        assertThat(json(missingBody).get("code")).isEqualTo("VALIDATION_ERROR");

        HttpResponse<String> invalidUtf8 = postBytes(path,
                jsonWithInvalidUtf8Byte("{\"reason\":\"重复报修", "\"}"), supervisorToken,
                "cancel-utf8-0001", Map.of());
        assertThat(invalidUtf8.statusCode()).isEqualTo(400);
        assertThat(json(invalidUtf8).get("code")).isEqualTo("VALIDATION_ERROR");
        assertThat(idempotencyStore.allRecords().stream()
                .noneMatch(record -> "cancel-invalid-0001".equals(record.idempotencyKey())
                        || "cancel-utf8-0001".equals(record.idempotencyKey()))).isTrue();
        assertThat(auditsWithAction("work_order.cancelled")).isEmpty();
        assertThat(auditsWithAction("work_order.transition_rejected")).isEmpty();
        assertThat(workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow().status())
                .isEqualTo("pending_dispatch");

        HttpResponse<String> zeroId = postJson("/api/work-orders/0/cancel", validBody,
                supervisorToken, "cancel-zero-0001", Map.of());
        assertThat(zeroId.statusCode()).isEqualTo(400);
        assertThat(json(zeroId).get("code")).isEqualTo("VALIDATION_ERROR");
        HttpResponse<String> missingOrder = postJson("/api/work-orders/99999/cancel", validBody,
                supervisorToken, "cancel-missing-0001", Map.of());
        assertThat(missingOrder.statusCode()).isEqualTo(404);
        assertThat(json(missingOrder).get("code")).isEqualTo("NOT_FOUND");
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
        assertThat(firstBody.keySet()).containsExactlyInAnyOrder(
                "work_order_id", "order_no", "status", "updated_at", "cancel_reason");
        assertThat(((Number) firstBody.get("work_order_id")).longValue()).isEqualTo(workOrderId);
        String orderNo = workOrderRepository.findById(workOrderId).orElseThrow().orderNo();
        assertThat(firstBody.get("order_no")).isEqualTo(orderNo);
        assertThat(firstBody.get("status")).isEqualTo("cancelled");
        assertThat(firstBody.get("updated_at")).isEqualTo("2026-12-17T01:00:00Z");
        assertThat(firstBody.get("cancel_reason")).isEqualTo("重复报修，取消");
        assertThat(workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow().status())
                .isEqualTo("cancelled");
        assertThat(workOrderRepository.cancelReason(workOrderId)).isEqualTo("重复报修，取消");
        List<StatusHistoryEntry> history = historyFor(workOrderId);
        assertThat(history.stream().map(StatusHistoryEntry::toStatus).toList())
                .containsExactly("pending_dispatch", "cancelled");
        assertThat(history.get(0).leftAt()).isEqualTo(T0);
        assertThat(history.get(1)).isEqualTo(new StatusHistoryEntry(
                workOrderId, "pending_dispatch", "cancelled", supervisorId, T0, null));
        AuditEntry cancelAudit = auditsWithAction("work_order.cancelled").getFirst();
        assertThat(cancelAudit.actorId()).isEqualTo(supervisorId);
        assertThat(cancelAudit.actorRole()).isEqualTo("supervisor");
        assertThat(cancelAudit.objectType()).isEqualTo("work_order");
        assertThat(cancelAudit.objectId()).isEqualTo(workOrderId);
        assertThat(cancelAudit.traceId()).isEqualTo("trace-cancel-0001");
        assertThat(cancelAudit.ip()).isNotBlank();
        assertThat(cancelAudit.createdAt()).isEqualTo(T0);
        assertThat(cancelAudit.before()).containsExactlyInAnyOrderEntriesOf(Map.of("status", "pending_dispatch"));
        assertThat(cancelAudit.after().keySet()).containsExactlyInAnyOrder(
                "status", "cancel_reason", "pause_closed", "released_reservation_ids",
                "auto_returned", "downtime_result", "equipment_status");
        assertThat(cancelAudit.after())
                .containsEntry("status", "cancelled")
                .containsEntry("cancel_reason", "重复报修，取消")
                .containsEntry("pause_closed", false)
                .containsEntry("released_reservation_ids", List.of())
                .containsEntry("auto_returned", List.of())
                .containsEntry("downtime_result", "none")
                .containsEntry("equipment_status", "running");

        IdempotencyRecord record = idempotencyStore.allRecords().stream()
                .filter(item -> item.endpoint().equals("POST /api/work-orders/{id}/cancel"))
                .filter(item -> item.idempotencyKey().equals(key))
                .findFirst().orElseThrow();
        assertThat(record.actorId()).isEqualTo(supervisorId);
        assertThat(record.state()).isEqualTo("completed");
        assertThat(record.responseStatus()).isEqualTo(200);
        assertThat(record.requestHash()).isEqualTo(
                HashService.requestHash("POST", path, null, validBody));

        HttpResponse<String> replay = postJson(path, "{ \"reason\" : \"重复报修，取消\" }",
                supervisorToken, key, Map.of());
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(replay)).isEqualTo(firstBody);
        assertThat(auditsWithAction("work_order.cancelled")).hasSize(1);
        assertThat(historyFor(workOrderId)).hasSize(2);

        HttpResponse<String> numberReplay = postJson(path, "{\"reason\":123}",
                supervisorToken, key, Map.of());
        assertThat(numberReplay.statusCode()).isEqualTo(400);
        assertThat(json(numberReplay).get("code")).isEqualTo("VALIDATION_ERROR");
        HttpResponse<String> objectReplay = postJson(path, "{\"reason\":{\"text\":\"x\"}}",
                supervisorToken, key, Map.of());
        assertThat(objectReplay.statusCode()).isEqualTo(400);
        assertThat(json(objectReplay).get("code")).isEqualTo("VALIDATION_ERROR");
        HttpResponse<String> utf8Replay = postBytes(path,
                jsonWithInvalidUtf8Byte("{\"reason\":\"取消", "\"}"), supervisorToken, key, Map.of());
        assertThat(utf8Replay.statusCode()).isEqualTo(400);
        assertThat(json(utf8Replay).get("code")).isEqualTo("VALIDATION_ERROR");
        assertThat(auditsWithAction("work_order.cancelled")).hasSize(1);

        HttpResponse<String> conflict = postJson(path, "{\"reason\":\"另一个原因\"}",
                supervisorToken, key, Map.of());
        assertThat(conflict.statusCode()).isEqualTo(409);
        assertThat(json(conflict).get("code")).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
        assertThat(auditsWithAction("work_order.cancelled")).hasSize(1);

        HttpResponse<String> secondCancel = postJson(path, "{\"reason\":\"再次取消\"}",
                supervisorToken, "cancel-idem-0002", Map.of());
        assertThat(secondCancel.statusCode()).isEqualTo(409);
        assertThat(json(secondCancel).get("code")).isEqualTo("INVALID_TRANSITION");
        assertThat(auditsWithAction("work_order.transition_rejected")).hasSize(1);
        assertThat(auditsWithAction("work_order.transition_rejected").getFirst().after())
                .containsEntry("attempted_action", "cancel")
                .containsEntry("error_code", "INVALID_TRANSITION");
        assertThat(idempotencyStore.allRecords().stream()
                .noneMatch(item -> "cancel-idem-0002".equals(item.idempotencyKey()))).isTrue();

        long boundaryId = createManualOrder(EQUIPMENT_C, "noise", "边界长度", false, operatorToken);
        String maxReason = "😀".repeat(500);
        HttpResponse<String> boundary = postJson("/api/work-orders/" + boundaryId + "/cancel",
                "{\"reason\":\"" + maxReason + "\"}", supervisorToken,
                "cancel-boundary-0001", Map.of());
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
        assertThat(historyFor(acceptedId).stream().map(StatusHistoryEntry::toStatus).toList())
                .containsExactly("pending_dispatch", "assigned", "accepted", "cancelled");

        List<String> rejectedStatuses = List.of(
                "in_progress", "pending_acceptance", "returned", "pending_close", "completed", "cancelled");
        long nextOrderId = 900L;
        for (String status : rejectedStatuses) {
            long seededId = seedOrder(nextOrderId, "WO-20261217-0" + nextOrderId, EQUIPMENT_C,
                    "overheat", status, operatorId);
            nextOrderId++;
            HttpResponse<String> response = postJson(
                    "/api/work-orders/" + seededId + "/cancel",
                    "{\"reason\":\"非法状态\"}", supervisorToken,
                    nextKey("cancel-reject"), Map.of());
            assertThat(response.statusCode()).as(status).isEqualTo(409);
            assertThat(json(response).get("code")).as(status).isEqualTo("INVALID_TRANSITION");
            assertThat(workOrderRepository.findByIdForUpdate(seededId).orElseThrow().status())
                    .isEqualTo(status);
        }
        long acceptedWithCycleId = seedOrder(950L, "WO-20261217-0950", EQUIPMENT_C,
                "overheat", "accepted", operatorId);
        repairRepository.seedCycle(9001L, acceptedWithCycleId, 1, T0, null, 0L, false, T0);
        long pausedWithCycleId = seedOrder(951L, "WO-20261217-0951", EQUIPMENT_C,
                "noise", "paused", operatorId);
        repairRepository.seedCycle(9002L, pausedWithCycleId, 1, T0, null, 0L, false, T0);
        for (long seededId : List.of(acceptedWithCycleId, pausedWithCycleId)) {
            HttpResponse<String> response = postJson(
                    "/api/work-orders/" + seededId + "/cancel",
                    "{\"reason\":\"已有维修周期\"}", supervisorToken,
                    nextKey("cancel-cycle"), Map.of());
            assertThat(response.statusCode()).isEqualTo(409);
            assertThat(json(response).get("code")).isEqualTo("INVALID_TRANSITION");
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
        HttpResponse<String> confirm = postJson(
                "/api/work-orders/" + workOrderId + "/safety-confirmations",
                cConfirmBody(0, true, "已挂牌"), technicianToken, nextKey("pause-confirm"), Map.of());
        assertThat(confirm.statusCode()).isEqualTo(200);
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
        assertThat(body.get("status")).isEqualTo("cancelled");
        assertThat(body.get("updated_at")).isEqualTo("2026-12-17T01:25:00Z");
        assertThat(body.get("cancel_reason")).isEqualTo("工单撤销");

        PauseRecord closedPause = repairRepository.allPauses().getFirst();
        assertThat(closedPause.endedAt()).isEqualTo(T5);
        assertThat(closedPause.durationSeconds()).isEqualTo(900L);
        assertThat(closedPause.startedAt()).isEqualTo(T2);
        assertThat(closedPause.pausedFromStatus()).isEqualTo("accepted");
        assertThat(closedPause.reason()).isEqualTo("waiting_parts");
        assertThat(closedPause.note()).isEqualTo("等空气滤芯");
        assertThat(repairRepository.allPauses()).allMatch(pause -> pause.endedAt() != null);
        assertThat(repairRepository.findOpenPauseForUpdate(workOrderId)).isEmpty();
        assertThat(repairRepository.allCycles()).isEmpty();

        WorkOrderActionState state = workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow();
        assertThat(state.status()).isEqualTo("cancelled");
        assertThat(state.pausedFromStatus()).isEqualTo("accepted");
        assertThat(state.pauseReason()).isEqualTo("waiting_parts");
        assertThat(state.pauseNote()).isEqualTo("等空气滤芯");
        assertThat(state.pauseStartedAt()).isEqualTo(T2);
        assertThat(state.pauseEndedAt()).isEqualTo(T5);
        assertThat(workOrderRepository.cancelReason(workOrderId)).isEqualTo("工单撤销");

        List<StatusHistoryEntry> history = historyFor(workOrderId);
        assertThat(history.stream().map(StatusHistoryEntry::toStatus).toList())
                .containsExactly("pending_dispatch", "assigned", "accepted", "paused", "cancelled");
        assertThat(history.get(3).leftAt()).isEqualTo(T5);
        assertThat(history.get(4)).isEqualTo(new StatusHistoryEntry(
                workOrderId, "paused", "cancelled", supervisorId, T5, null));

        DowntimeRecord downtime = downtimeRepository.downtimes().getFirst();
        assertThat(downtime.status()).isEqualTo("ended");
        assertThat(downtime.startedAt()).isEqualTo(T0);
        assertThat(downtime.endedAt()).isEqualTo(T5);
        assertThat(downtimeRepository.links().getFirst().relationType()).isEqualTo("primary");
        EquipmentRecord equipment = catalogRepository.findEquipmentById(EQUIPMENT_C).orElseThrow();
        assertThat(equipment.status()).isEqualTo("running");
        assertThat(equipment.updatedAt()).isEqualTo(T5);

        AuditEntry cancelAudit = auditsWithAction("work_order.cancelled").getFirst();
        assertThat(cancelAudit.before()).containsEntry("status", "paused");
        assertThat(cancelAudit.after().keySet()).containsExactlyInAnyOrder(
                "status", "cancel_reason", "pause_closed", "released_reservation_ids",
                "auto_returned", "downtime_result", "equipment_status");
        assertThat(cancelAudit.after())
                .containsEntry("status", "cancelled")
                .containsEntry("cancel_reason", "工单撤销")
                .containsEntry("pause_closed", true)
                .containsEntry("released_reservation_ids", List.of())
                .containsEntry("auto_returned", List.of())
                .containsEntry("downtime_result", "ended")
                .containsEntry("equipment_status", "running");

        clock.setInstant(T6);
        long newOrderId = createManualOrder(EQUIPMENT_C, "noise", "取消后重新报修", false, operatorToken);
        assertThat(newOrderId).isNotEqualTo(workOrderId);
        assertThat(workOrderRepository.findByIdForUpdate(newOrderId).orElseThrow().status())
                .isEqualTo("pending_dispatch");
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
        assertThat(((Number) json(merged).get("work_order_id")).longValue()).isEqualTo(newOrderId);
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
        assertThat(postJson("/api/reservations/" + reservationId + "/issue",
                "{\"quantity\":\"1.00\"}", storekeeperToken, nextKey("caseA-issue"), Map.of())
                .statusCode()).isEqualTo(200);
        ReservationRecord beforeCancel = inventoryRepository.findReservationById(reservationId).orElseThrow();
        assertThat(beforeCancel.status()).isEqualTo("partially_issued");
        assertThat(beforeCancel.issuedQuantity()).isEqualByComparingTo("1.00");
        assertThat(beforeCancel.releasedQuantity()).isEqualByComparingTo("0.00");
        assertThat(beforeCancel.returnedQuantity()).isEqualByComparingTo("0.00");

        clock.setInstant(T5);
        HttpResponse<String> cancelled = postJson(
                "/api/work-orders/" + workOrderId + "/cancel",
                "{\"reason\":\"重复报修，取消\"}", supervisorToken,
                "caseA-cancel-0001", Map.of("X-Trace-Id", "trace-caseA-cancel"));
        assertThat(cancelled.statusCode()).isEqualTo(200);
        Map<String, Object> cancelBody = json(cancelled);
        assertThat(cancelBody.get("status")).isEqualTo("cancelled");
        assertThat(cancelBody.get("cancel_reason")).isEqualTo("重复报修，取消");

        SparePartRecord part = inventoryRepository.findSparePartById(partId).orElseThrow();
        assertThat(part.onHandQuantity()).isEqualByComparingTo("3.00");
        assertThat(part.reservedQuantity()).isEqualByComparingTo("0.00");
        assertThat(part.availableQuantity()).isEqualByComparingTo("3.00");
        assertThat(part.issuedQuantity()).isEqualByComparingTo("1.00");
        assertThat(part.returnedQuantity()).isEqualByComparingTo("1.00");

        ReservationRecord reservation = inventoryRepository.findReservationById(reservationId).orElseThrow();
        assertThat(reservation.status()).isEqualTo("returned");
        assertThat(reservation.quantity()).isEqualByComparingTo("2.00");
        assertThat(reservation.issuedQuantity()).isEqualByComparingTo("1.00");
        assertThat(reservation.releasedQuantity()).isEqualByComparingTo("1.00");
        assertThat(reservation.returnedQuantity()).isEqualByComparingTo("1.00");
        assertThat(inventoryRepository.hasActiveReservationForWorkOrder(workOrderId)).isFalse();

        List<StockMovementRecord> movements = inventoryRepository.findAllMovementsByPartId(partId);
        assertThat(movements).extracting(StockMovementRecord::type)
                .containsExactly("receive", "issue", "return");
        StockMovementRecord returnMovement = movements.get(2);
        assertThat(returnMovement.partId()).isEqualTo(partId);
        assertThat(returnMovement.workOrderId()).isEqualTo(workOrderId);
        assertThat(returnMovement.reservationId()).isEqualTo(reservationId);
        assertThat(returnMovement.quantity()).isEqualByComparingTo("1.00");
        assertThat(returnMovement.operatorId()).isEqualTo(supervisorId);
        assertThat(returnMovement.note()).isNull();
        assertThat(returnMovement.createdAt()).isEqualTo(T5);

        List<AuditEntry> releasedAudits = auditsWithAction("spare_part.released");
        assertThat(releasedAudits).hasSize(1);
        AuditEntry releasedAudit = releasedAudits.getFirst();
        assertThat(releasedAudit.actorId()).isEqualTo(supervisorId);
        assertThat(releasedAudit.actorRole()).isEqualTo("supervisor");
        assertThat(releasedAudit.objectType()).isEqualTo("work_order");
        assertThat(releasedAudit.objectId()).isEqualTo(workOrderId);
        assertThat(releasedAudit.createdAt()).isEqualTo(T5);
        assertThat(releasedAudit.after())
                .containsEntry("part_id", partId)
                .containsEntry("reservation_id", reservationId)
                .containsEntry("quantity", new BigDecimal("1.00"))
                .containsEntry("reservation_released_quantity", new BigDecimal("1.00"))
                .containsEntry("reservation_issued_quantity", new BigDecimal("1.00"))
                .containsEntry("reservation_returned_quantity", new BigDecimal("0.00"))
                .containsEntry("reservation_status", "released");

        List<AuditEntry> returnedAudits = auditsWithAction("spare_part.returned");
        assertThat(returnedAudits).hasSize(1);
        AuditEntry returnedAudit = returnedAudits.getFirst();
        assertThat(returnedAudit.actorId()).isEqualTo(supervisorId);
        assertThat(returnedAudit.actorRole()).isEqualTo("supervisor");
        assertThat(returnedAudit.objectType()).isEqualTo("work_order");
        assertThat(returnedAudit.objectId()).isEqualTo(workOrderId);
        assertThat(returnedAudit.createdAt()).isEqualTo(T5);
        assertThat(returnedAudit.after())
                .containsEntry("part_id", partId)
                .containsEntry("reservation_id", reservationId)
                .containsEntry("quantity", new BigDecimal("1.00"))
                .containsEntry("reservation_status", "returned")
                .containsEntry("reservation_issued_quantity", new BigDecimal("1.00"))
                .containsEntry("reservation_returned_quantity", new BigDecimal("1.00"))
                .containsEntry("reservation_released_quantity", new BigDecimal("1.00"))
                .containsEntry("returned_quantity", new BigDecimal("1.00"))
                .containsEntry("on_hand_quantity", new BigDecimal("3.00"))
                .containsEntry("reserved_quantity", new BigDecimal("0.00"));

        AuditEntry cancelAudit = auditsWithAction("work_order.cancelled").getFirst();
        assertThat(cancelAudit.after())
                .containsEntry("status", "cancelled")
                .containsEntry("cancel_reason", "重复报修，取消")
                .containsEntry("pause_closed", false)
                .containsEntry("released_reservation_ids", List.of(reservationId))
                .containsEntry("downtime_result", "ended")
                .containsEntry("equipment_status", "running");
        List<Map<String, Object>> autoReturned = autoReturned(cancelAudit);
        assertThat(autoReturned).hasSize(1);
        assertThat(autoReturned.getFirst())
                .containsEntry("reservation_id", reservationId)
                .containsEntry("quantity", new BigDecimal("1.00"));

        List<StatusHistoryEntry> history = historyFor(workOrderId);
        assertThat(history.stream().map(StatusHistoryEntry::toStatus).toList())
                .containsExactly("pending_dispatch", "assigned", "accepted", "cancelled");
        DowntimeRecord downtime = downtimeRepository.downtimes().getFirst();
        assertThat(downtime.status()).isEqualTo("ended");
        assertThat(downtime.endedAt()).isEqualTo(T5);
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_C).orElseThrow().status())
                .isEqualTo("running");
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
        assertThat(postJson("/api/reservations/" + rPartial + "/issue",
                "{\"quantity\":\"1.00\"}", storekeeperToken, nextKey("combo-issue"), Map.of())
                .statusCode()).isEqualTo(200);
        long rIssued = reserve(workOrderId, filterId, "1.00");
        assertThat(postJson("/api/reservations/" + rIssued + "/issue",
                "{\"quantity\":\"1.00\"}", storekeeperToken, nextKey("combo-issue"), Map.of())
                .statusCode()).isEqualTo(200);
        long rReleased = reserve(workOrderId, filterId, "2.00");
        assertThat(postJson("/api/reservations/" + rReleased + "/issue",
                "{\"quantity\":\"1.00\"}", storekeeperToken, nextKey("combo-issue"), Map.of())
                .statusCode()).isEqualTo(200);
        assertThat(postJson("/api/reservations/" + rReleased + "/release",
                null, supervisorToken, nextKey("combo-release"), Map.of()).statusCode()).isEqualTo(200);
        long rReleasedNoIssue = reserve(workOrderId, filterId, "1.00");
        assertThat(postJson("/api/reservations/" + rReleasedNoIssue + "/release",
                null, supervisorToken, nextKey("combo-release"), Map.of()).statusCode()).isEqualTo(200);

        clock.setInstant(T5);
        HttpResponse<String> cancelled = postJson(
                "/api/work-orders/" + workOrderId + "/cancel",
                "{\"reason\":\"组合取消\"}", supervisorToken, nextKey("combo-cancel"), Map.of());
        assertThat(cancelled.statusCode()).isEqualTo(200);
        assertThat(json(cancelled).get("status")).isEqualTo("cancelled");

        ReservationRecord activeAfter = inventoryRepository.findReservationById(rActive).orElseThrow();
        assertThat(activeAfter.status()).isEqualTo("released");
        assertThat(activeAfter.issuedQuantity()).isEqualByComparingTo("0.00");
        assertThat(activeAfter.releasedQuantity()).isEqualByComparingTo("1.00");
        assertThat(activeAfter.returnedQuantity()).isEqualByComparingTo("0.00");
        ReservationRecord partialAfter = inventoryRepository.findReservationById(rPartial).orElseThrow();
        assertThat(partialAfter.status()).isEqualTo("returned");
        assertThat(partialAfter.quantity()).isEqualByComparingTo("2.00");
        assertThat(partialAfter.issuedQuantity()).isEqualByComparingTo("1.00");
        assertThat(partialAfter.releasedQuantity()).isEqualByComparingTo("1.00");
        assertThat(partialAfter.returnedQuantity()).isEqualByComparingTo("1.00");
        ReservationRecord issuedAfter = inventoryRepository.findReservationById(rIssued).orElseThrow();
        assertThat(issuedAfter.status()).isEqualTo("returned");
        assertThat(issuedAfter.issuedQuantity()).isEqualByComparingTo("1.00");
        assertThat(issuedAfter.releasedQuantity()).isEqualByComparingTo("0.00");
        assertThat(issuedAfter.returnedQuantity()).isEqualByComparingTo("1.00");
        ReservationRecord releasedAfter = inventoryRepository.findReservationById(rReleased).orElseThrow();
        assertThat(releasedAfter.status()).isEqualTo("returned");
        assertThat(releasedAfter.issuedQuantity()).isEqualByComparingTo("1.00");
        assertThat(releasedAfter.releasedQuantity()).isEqualByComparingTo("1.00");
        assertThat(releasedAfter.returnedQuantity()).isEqualByComparingTo("1.00");
        ReservationRecord releasedNoIssueAfter =
                inventoryRepository.findReservationById(rReleasedNoIssue).orElseThrow();
        assertThat(releasedNoIssueAfter.status()).isEqualTo("released");
        assertThat(releasedNoIssueAfter.issuedQuantity()).isEqualByComparingTo("0.00");
        assertThat(releasedNoIssueAfter.releasedQuantity()).isEqualByComparingTo("1.00");
        assertThat(releasedNoIssueAfter.returnedQuantity()).isEqualByComparingTo("0.00");
        assertThat(inventoryRepository.hasActiveReservationForWorkOrder(workOrderId)).isFalse();
        assertThat(inventoryRepository.findReservationsByWorkOrderId(workOrderId))
                .allMatch(item -> !"active".equals(item.status())
                        && !"partially_issued".equals(item.status()));

        SparePartRecord oil = inventoryRepository.findSparePartById(oilId).orElseThrow();
        assertThat(oil.onHandQuantity()).isEqualByComparingTo("5.00");
        assertThat(oil.reservedQuantity()).isEqualByComparingTo("0.00");
        assertThat(oil.issuedQuantity()).isEqualByComparingTo("1.00");
        assertThat(oil.returnedQuantity()).isEqualByComparingTo("1.00");
        SparePartRecord filter = inventoryRepository.findSparePartById(filterId).orElseThrow();
        assertThat(filter.onHandQuantity()).isEqualByComparingTo("5.00");
        assertThat(filter.reservedQuantity()).isEqualByComparingTo("0.00");
        assertThat(filter.issuedQuantity()).isEqualByComparingTo("2.00");
        assertThat(filter.returnedQuantity()).isEqualByComparingTo("2.00");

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
        assertThat(cancelAudit.after())
                .containsEntry("released_reservation_ids", List.of(rActive, rPartial))
                .containsEntry("downtime_result", "none")
                .containsEntry("equipment_status", "running");
        List<Map<String, Object>> autoReturned = autoReturned(cancelAudit);
        assertThat(autoReturned).hasSize(3);
        assertThat(autoReturned.get(0))
                .containsEntry("reservation_id", rPartial)
                .containsEntry("quantity", new BigDecimal("1.00"));
        assertThat(autoReturned.get(1))
                .containsEntry("reservation_id", rIssued)
                .containsEntry("quantity", new BigDecimal("1.00"));
        assertThat(autoReturned.get(2))
                .containsEntry("reservation_id", rReleased)
                .containsEntry("quantity", new BigDecimal("1.00"));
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
        HttpResponse<String> confirm = postJson(
                "/api/work-orders/" + earliestLinkedId + "/safety-confirmations",
                cConfirmBody(0, true, "已挂牌"), technicianToken, nextKey("promote-confirm"), Map.of());
        assertThat(confirm.statusCode()).isEqualTo(200);
        HttpResponse<String> started = postJson(
                "/api/work-orders/" + earliestLinkedId + "/start",
                "{\"expected_permit_version\":1}", technicianToken, nextKey("promote-start"), Map.of());
        assertThat(started.statusCode()).isEqualTo(200);
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_C).orElseThrow().status())
                .isEqualTo("maintenance");
        DowntimeRecord downtime = downtimeRepository.downtimes().getFirst();
        assertThat(downtime.status()).isEqualTo("active");

        clock.setInstant(T5);
        HttpResponse<String> cancelPrimary = postJson(
                "/api/work-orders/" + primaryId + "/cancel",
                "{\"reason\":\"取消主工单\"}", supervisorToken, nextKey("promote-cancel"), Map.of());
        assertThat(cancelPrimary.statusCode()).isEqualTo(200);
        Map<Long, String> relations = downtimeRelations(downtime.id());
        assertThat(relations).containsEntry(primaryId, "linked")
                .containsEntry(earliestLinkedId, "primary")
                .containsEntry(laterLinkedId, "linked");
        assertThat(relations.values().stream().filter("primary"::equals).count()).isEqualTo(1);
        assertThat(downtimeRepository.downtimes().getFirst().status()).isEqualTo("active");
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_C).orElseThrow().status())
                .isEqualTo("maintenance");
        AuditEntry primaryCancelAudit = auditsWithAction("work_order.cancelled").get(0);
        assertThat(primaryCancelAudit.before()).containsEntry("status", "pending_dispatch");
        assertThat(primaryCancelAudit.after())
                .containsEntry("downtime_result", "primary_reassigned")
                .containsEntry("equipment_status", "maintenance")
                .containsEntry("pause_closed", false);

        HttpResponse<String> cancelLinked = postJson(
                "/api/work-orders/" + laterLinkedId + "/cancel",
                "{\"reason\":\"取消关联工单\"}", supervisorToken, nextKey("promote-cancel"), Map.of());
        assertThat(cancelLinked.statusCode()).isEqualTo(200);
        Map<Long, String> relationsAfterLinkedCancel = downtimeRelations(downtime.id());
        assertThat(relationsAfterLinkedCancel)
                .containsEntry(primaryId, "linked")
                .containsEntry(earliestLinkedId, "primary")
                .containsEntry(laterLinkedId, "linked");
        assertThat(relationsAfterLinkedCancel.values().stream().filter("primary"::equals).count())
                .isEqualTo(1);
        assertThat(downtimeRepository.downtimes().getFirst().status()).isEqualTo("active");
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_C).orElseThrow().status())
                .isEqualTo("maintenance");
        AuditEntry linkedCancelAudit = auditsWithAction("work_order.cancelled").get(1);
        assertThat(linkedCancelAudit.after())
                .containsEntry("downtime_result", "active")
                .containsEntry("equipment_status", "maintenance");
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
        HttpResponse<String> cancelled = postJson(
                "/api/work-orders/" + primaryId + "/cancel",
                "{\"reason\":\"无活跃工单\"}", supervisorToken, nextKey("end-cancel"), Map.of());
        assertThat(cancelled.statusCode()).isEqualTo(200);
        DowntimeRecord ended = downtimeRepository.downtimes().getFirst();
        assertThat(ended.status()).isEqualTo("ended");
        assertThat(ended.endedAt()).isEqualTo(T5);
        Map<Long, String> relations = downtimeRelations(downtime.id());
        assertThat(relations).containsEntry(primaryId, "primary")
                .containsEntry(pendingCloseLinkedId, "linked")
                .containsEntry(cancelledLinkedId, "linked");
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_C).orElseThrow().status())
                .isEqualTo("running");
        AuditEntry audit = auditsWithAction("work_order.cancelled").getFirst();
        assertThat(audit.after())
                .containsEntry("downtime_result", "ended")
                .containsEntry("equipment_status", "running");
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
        HttpResponse<String> cancelled = postJson(
                "/api/work-orders/" + workOrderId + "/cancel",
                "{\"reason\":\"不影响已结束停机\"}", supervisorToken, nextKey("ended-cancel"), Map.of());
        assertThat(cancelled.statusCode()).isEqualTo(200);
        DowntimeRecord endedAfter = downtimeRepository.downtimes().getFirst();
        assertThat(endedAfter).isEqualTo(endedBefore);
        assertThat(endedAfter.status()).isEqualTo("ended");
        assertThat(endedAfter.endedAt()).isEqualTo(T1);
        assertThat(downtimeRelations(downtimeId)).containsExactlyInAnyOrderEntriesOf(
                Map.of(workOrderId, "primary"));
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_B).orElseThrow().status())
                .isEqualTo("running");
        AuditEntry audit = auditsWithAction("work_order.cancelled").getFirst();
        assertThat(audit.after())
                .containsEntry("downtime_result", "none")
                .containsEntry("equipment_status", "running");
    }

    @Test
    void concurrentCancelPrimaryAndCreateLinkedOrderC18() throws Exception {
        long primaryId = createManualOrder(EQUIPMENT_C, "overheat", "并发主工单", true, operatorToken);
        long downtimeId = downtimeRepository.downtimes().getFirst().id();
        clock.setInstant(T1);
        int concurrency = 2;
        ExecutorService pool = Executors.newFixedThreadPool(concurrency);
        CountDownLatch ready = new CountDownLatch(concurrency);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Map<String, Object> createBody = new LinkedHashMap<>();
            createBody.put("equipment_id", EQUIPMENT_C);
            createBody.put("fault_type_code", "noise");
            createBody.put("description", "并发新建关联工单");
            createBody.put("is_downtime", false);
            String createJson = jsonMapper.writeValueAsString(createBody);
            Callable<HttpResponse<String>> cancelTask = () -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return postJson("/api/work-orders/" + primaryId + "/cancel",
                        "{\"reason\":\"并发取消主工单\"}", supervisorToken, "c18-cancel-0001", Map.of());
            };
            Callable<HttpResponse<String>> createTask = () -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return postJson("/api/work-orders", createJson, operatorToken, "c18-create-0001", Map.of());
            };
            Future<HttpResponse<String>> cancelFuture = pool.submit(cancelTask);
            Future<HttpResponse<String>> createFuture = pool.submit(createTask);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            HttpResponse<String> cancelResponse = cancelFuture.get(30, TimeUnit.SECONDS);
            HttpResponse<String> createResponse = createFuture.get(30, TimeUnit.SECONDS);
            assertThat(cancelResponse.statusCode()).isEqualTo(200);
            assertThat(createResponse.statusCode()).isEqualTo(201);
            long newOrderId = ((Number) json(createResponse).get("work_order_id")).longValue();

            assertThat(workOrderRepository.findByIdForUpdate(primaryId).orElseThrow().status())
                    .isEqualTo("cancelled");
            assertThat(workOrderRepository.findByIdForUpdate(newOrderId).orElseThrow().status())
                    .isEqualTo("pending_dispatch");
            DowntimeRecord downtime = downtimeRepository.downtimes().getFirst();
            Map<Long, String> relations = downtimeRelations(downtimeId);
            if ("active".equals(downtime.status())) {
                assertThat(relations).containsEntry(primaryId, "linked")
                        .containsEntry(newOrderId, "primary");
                assertThat(relations.values().stream().filter("primary"::equals).count()).isEqualTo(1);
                assertThat(catalogRepository.findEquipmentById(EQUIPMENT_C).orElseThrow().status())
                        .isEqualTo("down");
                assertThat(auditsWithAction("work_order.cancelled").getFirst().after())
                        .containsEntry("downtime_result", "primary_reassigned");
            } else {
                assertThat(downtime.status()).isEqualTo("ended");
                assertThat(downtime.endedAt()).isEqualTo(T1);
                assertThat(relations).containsEntry(primaryId, "primary");
                assertThat(relations).doesNotContainKey(newOrderId);
                assertThat(relations.values().stream().filter("primary"::equals).count()).isEqualTo(1);
                assertThat(catalogRepository.findEquipmentById(EQUIPMENT_C).orElseThrow().status())
                        .isEqualTo("running");
                assertThat(auditsWithAction("work_order.cancelled").getFirst().after())
                        .containsEntry("downtime_result", "ended");
            }
        } finally {
            pool.shutdownNow();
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
        assertThat(postJson("/api/reservations/" + reservationId + "/issue",
                "{\"quantity\":\"1.00\"}", storekeeperToken, nextKey("c19-issue-setup"), Map.of())
                .statusCode()).isEqualTo(200);

        clock.setInstant(T1);
        int concurrency = 2;
        ExecutorService pool = Executors.newFixedThreadPool(concurrency);
        CountDownLatch ready = new CountDownLatch(concurrency);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Callable<HttpResponse<String>> cancelTask = () -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return postJson("/api/work-orders/" + workOrderId + "/cancel",
                        "{\"reason\":\"并发取消\"}", supervisorToken, "c19-cancel-0001", Map.of());
            };
            Callable<HttpResponse<String>> issueTask = () -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return postJson("/api/reservations/" + reservationId + "/issue",
                        "{\"quantity\":\"1.00\"}", storekeeperToken, "c19-issue-0001", Map.of());
            };
            Future<HttpResponse<String>> cancelFuture = pool.submit(cancelTask);
            Future<HttpResponse<String>> issueFuture = pool.submit(issueTask);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            HttpResponse<String> cancelResponse = cancelFuture.get(30, TimeUnit.SECONDS);
            HttpResponse<String> issueResponse = issueFuture.get(30, TimeUnit.SECONDS);
            assertThat(cancelResponse.statusCode()).isEqualTo(200);
            boolean issueSucceeded = issueResponse.statusCode() == 200;
            if (!issueSucceeded) {
                assertThat(issueResponse.statusCode()).isEqualTo(409);
                assertThat(json(issueResponse).get("code")).isEqualTo("RESERVATION_EXCEEDED");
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
            assertThat(catalogRepository.findEquipmentById(EQUIPMENT_C).orElseThrow().status())
                    .isEqualTo("running");
            assertInventoryInvariants(partId);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentCancelAndSimulatedAlarmOnSameEquipmentKeepConsistentEquipmentAndDowntimeState()
            throws Exception {
        long workOrderId = createManualOrder(EQUIPMENT_C, "overheat", "并发取消与告警",
                true, operatorToken);
        clock.setInstant(T1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Callable<HttpResponse<String>> cancelTask = () -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return postJson("/api/work-orders/" + workOrderId + "/cancel",
                        "{\"reason\":\"并发取消\"}", supervisorToken, nextKey("f10-cancel"), Map.of());
            };
            Callable<HttpResponse<String>> alarmTask = () -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return postJson("/api/equipment/" + EQUIPMENT_C + "/simulated-alarms",
                        "{\"occurred_at\":\"2026-12-17T09:00:00+08:00\","
                                + "\"fault_type_code\":\"noise\","
                                + "\"raw_fault_text\":\"并发噪声\",\"is_downtime\":true}",
                        supervisorToken, nextKey("f10-alarm"), Map.of());
            };
            Future<HttpResponse<String>> cancelFuture = pool.submit(cancelTask);
            Future<HttpResponse<String>> alarmFuture = pool.submit(alarmTask);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            HttpResponse<String> cancelResponse = cancelFuture.get(30, TimeUnit.SECONDS);
            HttpResponse<String> alarmResponse = alarmFuture.get(30, TimeUnit.SECONDS);
            assertThat(cancelResponse.statusCode()).isEqualTo(200);
            assertThat(alarmResponse.statusCode()).isEqualTo(201);
            long newOrderId = ((Number) json(alarmResponse).get("work_order_id")).longValue();

            assertThat(workOrderRepository.findByIdForUpdate(workOrderId).orElseThrow().status())
                    .isEqualTo("cancelled");
            assertThat(workOrderRepository.findByIdForUpdate(newOrderId).orElseThrow().status())
                    .isEqualTo("pending_dispatch");
            List<DowntimeRecord> activeDowntimes = downtimeRepository.downtimes().stream()
                    .filter(downtime -> "active".equals(downtime.status()))
                    .toList();
            assertThat(activeDowntimes).hasSize(1);
            long activeDowntimeId = activeDowntimes.getFirst().id();
            Map<Long, String> relations = downtimeRelations(activeDowntimeId);
            assertThat(relations).containsEntry(newOrderId, "primary");
            assertThat(relations.values().stream().filter("primary"::equals).count()).isEqualTo(1);
            assertThat(relations.getOrDefault(workOrderId, "linked")).isNotEqualTo("primary");
            assertThat(catalogRepository.findEquipmentById(EQUIPMENT_C).orElseThrow().status())
                    .isEqualTo("down");
            assertThat(auditsWithAction("work_order.cancelled")).hasSize(1);
            assertThat(intakeRepository.sourceEvents()).hasSize(2);
        } finally {
            pool.shutdownNow();
        }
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
        assertThat(postJson("/api/reservations/" + aPartOne + "/issue",
                "{\"quantity\":\"1.00\"}", storekeeperToken, nextKey("cross-a1-issue"), Map.of())
                .statusCode()).isEqualTo(200);
        assertThat(postJson("/api/reservations/" + aPartOne + "/return",
                "{\"quantity\":\"1.00\"}", storekeeperToken, nextKey("cross-a1-return"), Map.of())
                .statusCode()).isEqualTo(200);
        long aPartTwo = reserve(orderA, partTwo, "1.00");

        long bPartOne = reserve(orderB, partOne, "1.00");
        long bPartTwo = reserve(orderB, partTwo, "1.00");
        assertThat(postJson("/api/reservations/" + bPartTwo + "/issue",
                "{\"quantity\":\"1.00\"}", storekeeperToken, nextKey("cross-b2-issue"), Map.of())
                .statusCode()).isEqualTo(200);
        assertThat(postJson("/api/reservations/" + bPartTwo + "/return",
                "{\"quantity\":\"1.00\"}", storekeeperToken, nextKey("cross-b2-return"), Map.of())
                .statusCode()).isEqualTo(200);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Callable<HttpResponse<String>> cancelA = () -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return postJson("/api/work-orders/" + orderA + "/cancel",
                        "{\"reason\":\"并发取消A\"}", supervisorToken,
                        nextKey("cross-cancel-a"), Map.of());
            };
            Callable<HttpResponse<String>> cancelB = () -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return postJson("/api/work-orders/" + orderB + "/cancel",
                        "{\"reason\":\"并发取消B\"}", supervisorToken,
                        nextKey("cross-cancel-b"), Map.of());
            };
            Future<HttpResponse<String>> futureA = pool.submit(cancelA);
            Future<HttpResponse<String>> futureB = pool.submit(cancelB);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            assertThat(futureA.get(30, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
            assertThat(futureB.get(30, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
        } finally {
            pool.shutdownNow();
        }

        assertThat(inventoryRepository.findReservationById(aPartOne).orElseThrow().status())
                .isEqualTo("returned");
        assertThat(inventoryRepository.findReservationById(aPartTwo).orElseThrow().status())
                .isEqualTo("released");
        assertThat(inventoryRepository.findReservationById(bPartOne).orElseThrow().status())
                .isEqualTo("released");
        assertThat(inventoryRepository.findReservationById(bPartTwo).orElseThrow().status())
                .isEqualTo("returned");
        for (long partId : List.of(partOne, partTwo)) {
            SparePartRecord part = inventoryRepository.findSparePartById(partId).orElseThrow();
            assertThat(part.onHandQuantity()).isEqualByComparingTo("5.00");
            assertThat(part.reservedQuantity()).isEqualByComparingTo("0.00");
            assertThat(part.availableQuantity()).isEqualByComparingTo("5.00");
            assertThat(part.issuedQuantity()).isEqualByComparingTo("1.00");
            assertThat(part.returnedQuantity()).isEqualByComparingTo("1.00");
            assertInventoryInvariants(partId);
        }
        assertThat(auditsWithAction("spare_part.released")).hasSize(2);
        assertThat(auditsWithAction("spare_part.returned")).hasSize(2);
        assertThat(auditsWithAction("work_order.cancelled")).hasSize(2);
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
        HttpResponse<String> dispatch = postJson("/api/work-orders/" + workOrderId + "/dispatch",
                "{\"technician_id\":" + technicianId + "}", supervisorToken,
                nextKey("setup-dispatch"), Map.of());
        assertThat(dispatch.statusCode()).isEqualTo(200);
    }

    private void acceptOrder(long workOrderId) throws Exception {
        HttpResponse<String> accept = postJson("/api/work-orders/" + workOrderId + "/accept",
                null, technicianToken, nextKey("setup-accept"), Map.of());
        assertThat(accept.statusCode()).isEqualTo(200);
    }

    private long reserve(long workOrderId, long partId, String quantity) throws Exception {
        HttpResponse<String> reserved = postJson("/api/work-orders/" + workOrderId + "/reservations",
                "{\"part_id\":" + partId + ",\"quantity\":\"" + quantity + "\"}",
                technicianToken, nextKey("setup-reserve"), Map.of());
        assertThat(reserved.statusCode()).isEqualTo(201);
        return ((Number) json(reserved).get("id")).longValue();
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

    private EquipmentRecord equipment(long id, String assetCode, String name, String criticality,
                                      String workshop) {
        return new EquipmentRecord(
                id, assetCode, name, "air_compressor", workshop, "动力站房", criticality,
                "running", LocalDate.of(2024, 1, 15), T0, T0);
    }

    private String token(long userId, String username, Role role, String workshop) {
        return jwtTokenService.issue(userId, username, role.code(), workshop).value();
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

    @SuppressWarnings("unchecked")
    private Map<String, Object> json(HttpResponse<String> response) {
        return jsonMapper.readValue(response.body(), Map.class);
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
