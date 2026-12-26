package com.equipops.intake.web;

import static com.equipops.testsupport.TestValues.*;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.equipops.intake.IntakeRepository.SourceEventRecord;
import com.equipops.shared.audit.AuditEntry;
import com.equipops.shared.canonical.HashService;
import com.equipops.shared.idempotency.IdempotencyRecord;
import com.equipops.shared.security.Role;
import com.equipops.shared.web.TraceIdFilter;
import com.equipops.testsupport.InMemoryDowntimeRepository;
import com.equipops.testsupport.InMemoryHttpTestSupport;
import com.equipops.testsupport.InMemoryWorkOrderRepository;
import com.equipops.testsupport.OpenApiSchemaValidator;
import com.equipops.testsupport.QueryIntegrationTestConfig;
import com.equipops.workorder.WorkOrderRepository.WorkOrderRecord;
import com.equipops.testsupport.JsonAssertions;
import com.equipops.testsupport.DomainAssertions;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                        + "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration,"
                        + "com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration",
                "JWT_SECRET=test-intake-jwt-secret-at-least-32-bytes-long"
        })
@Import(QueryIntegrationTestConfig.class)
class ManualReportHttpIntegrationTest extends InMemoryHttpTestSupport {

    private static final long EQUIPMENT_CP01_001 = 100L;
    private static final long EQUIPMENT_CP01_002 = 200L;
    private static final long EQUIPMENT_CP02_001 = 300L;
    private static final long EQUIPMENT_CP01_003 = 400L;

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
    void seedFixtures() {
        operatorId = addUser("operator1", "演示操作工", Role.OPERATOR, "workshop_1");
        technicianId = addUser("technician1", "演示维修工", Role.TECHNICIAN, "workshop_1");
        supervisorId = addUser("supervisor1", "演示维修主管", Role.SUPERVISOR, null);
        storekeeperId = addUser("storekeeper1", "演示备件员", Role.STOREKEEPER, null);
        operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        storekeeperToken = token(storekeeperId, "storekeeper1", Role.STOREKEEPER, null);

        catalogRepository.addEquipment(equipment(EQUIPMENT_CP01_001, "CP-01-001", "1号空压机", "workshop_1", "A"));
        catalogRepository.addEquipment(equipment(EQUIPMENT_CP01_002, "CP-01-002", "2号空压机", "workshop_1", "C"));
        catalogRepository.addEquipment(equipment(EQUIPMENT_CP02_001, "CP-02-001", "1号空压机", "workshop_2", "B"));
        catalogRepository.addEquipment(equipment(EQUIPMENT_CP01_003, "CP-01-003", "3号空压机", "workshop_1", "B"));

        seedFaultType("overheat", "排气温度高", "urgent", "E057", "高温", "排气温度高");
        seedFaultType("low_pressure", "排气压力低", "high", "E021", "低压", "排气压力低");
        seedFaultType("oil_leak", "润滑油泄漏", "high", "E045", "漏油", "渗油");
        seedFaultType("noise", "异常噪声", "medium", "E034", "异响", "噪声");
        seedFaultType("vibration", "振动异常", "medium", "E058", "振动大", "振动异常");
        seedFaultType("other", "其他", "medium", "其他", "未知");
        catalogRepository.addFaultType(faultType("inactive_type", "未启用", "low"), false);
    }

    private void seedFaultType(String code, String name, String priority, String... keywords) {
        catalogRepository.addFaultType(faultType(code, name, priority, keywords), true);
    }

    @Test
    void createNewManualReportPersistsEventWorkOrderOrderNoDowntimeHistoryAndAudit() throws Exception {
        String body = reportBody(EQUIPMENT_CP01_001, "overheat", "空压机排气温度高",
                true, "2026-12-17T09:00:00+08:00", null, null);

        HttpResponse<String> response = postManual(
                "create-key-0001", body, operatorToken, Map.of("X-Trace-Id", "trace-intake-0001"));

        assertThat(response.headers().firstValue("Idempotent-Replay")).isEmpty();
        Map<String, Object> responseBody = assertJsonStatus(response, 201);
        assertThat(responseBody.keySet()).containsExactlyInAnyOrder(
                "work_order_id", "order_no", "status", "source_event_id",
                "merged", "duplicate", "dedup_review_status", "dedup_review_reason",
                "alarm_episode_id", "aggregated");
        long workOrderId = longValue(responseBody, "work_order_id");
        String sourceEventId = stringValue(responseBody, "source_event_id");
        assertThat(UUID.fromString(sourceEventId).toString()).isEqualTo(sourceEventId);
        JsonAssertions.assertFields(responseBody,
                "order_no", "WO-20261217-0001", "status", "pending_dispatch",
                "merged", false, "duplicate", false,
                "dedup_review_status", "none", "dedup_review_reason", null);

        List<WorkOrderRecord> orders = workOrderRepository.allOrders();
        assertThat(orders).hasSize(1);
        WorkOrderRecord order = orders.getFirst();
        DomainAssertions.assertValues(order.id(), workOrderId, order.orderNo(), "WO-20261217-0001",
                order.equipmentId(), EQUIPMENT_CP01_001, order.equipmentType(), "air_compressor",
                order.slaClass(), "A", order.sourceType(), "manual_report",
                order.faultTypeCode(), "overheat", order.priority(), "urgent",
                order.status(), "pending_dispatch", order.title(), "CP-01-001 排气温度高",
                order.description(), "空压机排气温度高", order.isDowntime(), true,
                order.reporterId(), operatorId, order.createdAt(), T0);
        assertThat(workOrderRepository.sequenceFor("20261217")).isEqualTo(1);
        assertThat(workOrderRepository.statusHistory()).containsExactly(
                new InMemoryWorkOrderRepository.StatusHistoryEntry(
                        workOrderId, "pending_dispatch", operatorId, T0));

        assertThat(intakeRepository.equipmentEvents()).hasSize(1);
        var storedEvent = intakeRepository.equipmentEvents().getFirst();
        var event = storedEvent.event();
        DomainAssertions.assertValues(event.equipmentId(), EQUIPMENT_CP01_001, event.sourceType(), "manual_report",
                event.sourceEventId(), sourceEventId, event.eventType(), "report",
                event.occurredAt(), T0, event.receivedAt(), T0, event.createdAt(), T0);
        Map<String, Object> expectedPayload = new LinkedHashMap<>();
        expectedPayload.put("equipment_id", EQUIPMENT_CP01_001);
        expectedPayload.put("fault_type_code", "overheat");
        expectedPayload.put("description", "空压机排气温度高");
        expectedPayload.put("is_downtime", true);
        expectedPayload.put("reporter_id", operatorId);
        String expectedPayloadJson = jsonMapper.writeValueAsString(expectedPayload);
        String expectedPayloadHash = HashService.payloadHash(expectedPayloadJson);
        assertThat(event.payloadHash()).isEqualTo(expectedPayloadHash);
        Map<String, Object> storedPayload = parseMap(event.payloadJson());
        assertThat(storedPayload.keySet()).containsExactlyInAnyOrder(
                "equipment_id", "fault_type_code", "description", "is_downtime", "reporter_id");
        JsonAssertions.assertFields(storedPayload,
                "equipment_id", EQUIPMENT_CP01_001, "fault_type_code", "overheat",
                "description", "空压机排气温度高", "is_downtime", true,
                "reporter_id", operatorId);

        assertThat(intakeRepository.sourceEvents()).hasSize(1);
        SourceEventRecord sourceEvent = intakeRepository.sourceEvents().getFirst();
        DomainAssertions.assertValues(sourceEvent.workOrderId(), workOrderId, sourceEvent.equipmentEventId(), storedEvent.id(),
                sourceEvent.sourceType(), "manual_report", sourceEvent.sourceEventId(), sourceEventId,
                sourceEvent.eventType(), "report", sourceEvent.eventTime(), T0,
                sourceEvent.payloadHash(), expectedPayloadHash, sourceEvent.dedupReviewStatus(), "none",
                sourceEvent.dedupReviewReason(), null);

        assertThat(downtimeRepository.downtimes()).hasSize(1);
        var downtime = downtimeRepository.downtimes().getFirst();
        DomainAssertions.assertValues(downtime.equipmentId(), EQUIPMENT_CP01_001, downtime.startedAt(), T0,
                downtime.reason(), "排气温度高", downtime.source(), "manual_report",
                downtime.status(), "active");
        assertThat(downtimeRepository.links()).containsExactly(
                new InMemoryDowntimeRepository.LinkRecord(downtime.id(), workOrderId, "primary", T0));
        var equipment = catalogRepository.findEquipmentById(EQUIPMENT_CP01_001).orElseThrow();
        DomainAssertions.assertValues(equipment.status(), "down", equipment.updatedAt(), T0);

        assertThat(auditRecorder.entries()).hasSize(1);
        AuditEntry audit = auditRecorder.entries().getFirst();
        DomainAssertions.assertValues(audit.actorId(), operatorId, audit.actorRole(), "operator",
                audit.action(), "work_order.created", audit.objectType(), "work_order",
                audit.objectId(), workOrderId, audit.before(), null,
                audit.traceId(), "trace-intake-0001", audit.createdAt(), T0);
        assertThat(audit.ip()).isNotBlank();
        assertThat(audit.after().keySet()).containsExactlyInAnyOrder(
                "order_no", "status", "equipment_id", "fault_type_code", "source_type",
                "reporter_id", "priority", "is_downtime", "downtime_id", "downtime_role");
        DomainAssertions.assertFields(audit.after(),
                "order_no", "WO-20261217-0001", "status", "pending_dispatch",
                "equipment_id", EQUIPMENT_CP01_001, "fault_type_code", "overheat",
                "source_type", "manual_report", "reporter_id", operatorId,
                "priority", "urgent", "is_downtime", true,
                "downtime_id", downtime.id(), "downtime_role", "primary");

        List<IdempotencyRecord> records = idempotencyStore.allRecords();
        assertThat(records).hasSize(1);
        IdempotencyRecord record = records.getFirst();
        DomainAssertions.assertValues(record.state(), "completed", record.endpoint(), "POST /api/work-orders",
                record.idempotencyKey(), "create-key-0001", record.responseStatus(), 201);
        // Independently computed fixed expectation (reference implementation outside production HashService).
        assertThat(record.requestHash())
                .isEqualTo("c90ad7047fb19958c9b2a5bbf30c4278b8cdc9024117789c6a08835cac620433");
        assertThat(record.responseBody()).contains("WO-20261217-0001");
    }

    @Test
    void mergedReportWithinWindowContentConflictAndOver300sAreMarkedCorrectly() throws Exception {
        HttpResponse<String> created = postManual("merge-key-0001",
                reportBody(EQUIPMENT_CP01_001, "overheat", "初始高温", true, null, null, null),
                operatorToken, Map.of());
        Map<String, Object> createdBody = assertJsonStatus(created, 201);
        long workOrderId = longValue(createdBody, "work_order_id");

        HttpResponse<String> withinWindow = postManual("merge-key-0002",
                reportBody(EQUIPMENT_CP01_001, "overheat", "仍高温",
                        true, "2026-12-17T09:02:00+08:00", null, null),
                operatorToken, Map.of());
        Map<String, Object> withinBody = assertJsonStatus(withinWindow, 200);
        JsonAssertions.assertFields(withinBody,
                "work_order_id", workOrderId, "order_no", "WO-20261217-0001",
                "status", "pending_dispatch", "merged", true, "duplicate", false,
                "dedup_review_status", "none", "dedup_review_reason", null);
        assertThat(withinBody.get("source_event_id")).isNotEqualTo(createdBody.get("source_event_id"));
        assertThat(workOrderRepository.allOrders()).hasSize(1);
        assertThat(intakeRepository.sourceEvents()).hasSize(2);
        assertThat(downtimeRepository.links()).hasSize(1);
        assertThat(downtimeRepository.downtimes()).hasSize(1);
        assertThat(workOrderRepository.sequenceFor("20261217")).isEqualTo(1);

        HttpResponse<String> earlier = postManual("merge-key-0003",
                reportBody(EQUIPMENT_CP01_001, "overheat", "早于建单时间",
                        false, "2026-12-17T08:59:59+08:00", null, null),
                operatorToken, Map.of());
        Map<String, Object> earlierBody = assertJsonStatus(earlier, 200);
        JsonAssertions.assertFields(earlierBody,
                "work_order_id", workOrderId, "merged", true,
                "dedup_review_status", "pending", "dedup_review_reason", "over_300s");
        assertThat(downtimeRepository.downtimes().getFirst().startedAt())
                .isEqualTo(Instant.parse("2026-12-17T00:59:59Z"));

        HttpResponse<String> conflict = postManual("merge-key-0004",
                reportBody(EQUIPMENT_CP01_001, "overheat", "设备有高温，同时发现漏油",
                        false, "2026-12-17T09:00:00+08:00", null, null),
                operatorToken, Map.of());
        Map<String, Object> conflictBody = assertJsonStatus(conflict, 200);
        JsonAssertions.assertFields(conflictBody,
                "work_order_id", workOrderId, "merged", true,
                "dedup_review_status", "pending", "dedup_review_reason", "content_conflict");

        assertThat(intakeRepository.sourceEvents()).hasSize(4);
        assertThat(intakeRepository.sourceEvents()).allSatisfy(source ->
                assertThat(source.workOrderId()).isEqualTo(workOrderId));
        assertThat(auditRecorder.entries()).hasSize(4);
        assertThat(auditRecorder.entries().stream().map(AuditEntry::action).toList())
                .containsExactly("work_order.created", "work_order.merged",
                        "work_order.merged", "work_order.merged");
        AuditEntry over300Audit = auditRecorder.entries().get(2);
        DomainAssertions.assertFields(over300Audit.before(), "work_order_id", workOrderId, "status", "pending_dispatch");
        DomainAssertions.assertFields(over300Audit.after(),
                "order_no", "WO-20261217-0001", "source_type", "manual_report",
                "dedup_review_status", "pending", "dedup_review_reason", "over_300s");
        DomainAssertions.assertValues(over300Audit.objectId(), workOrderId, over300Audit.actorId(), operatorId);
    }

    @Test
    void technicianMergingIntoInvisibleOpenOrderKeepsTenFieldContractAndDoesNotExpandAccess() throws Exception {
        HttpResponse<String> created = postManual("hidden-merge-key-0001",
                reportBody(EQUIPMENT_CP01_001, "overheat", "操作工初始高温", false, null, null, null),
                operatorToken, Map.of());
        Map<String, Object> createdBody = assertJsonStatus(created, 201);
        long targetOrderId = longValue(createdBody, "work_order_id");
        String firstSourceEventId = stringValue(createdBody, "source_event_id");

        HttpResponse<String> merged = postManual("hidden-merge-key-0002",
                reportBody(EQUIPMENT_CP01_001, "overheat", "维修工发现同一高温", true, null, null, null),
                technicianToken, Map.of());

        assertThat(merged.statusCode()).as(merged.body()).isEqualTo(200);
        Map<String, Object> mergedBody = json(merged);
        assertThat(mergedBody.keySet()).containsExactlyInAnyOrder(
                "work_order_id", "order_no", "status", "source_event_id",
                "merged", "duplicate", "dedup_review_status", "dedup_review_reason",
                "alarm_episode_id", "aggregated");
        String mergedSourceEventId = stringValue(mergedBody, "source_event_id");
        assertThat(UUID.fromString(mergedSourceEventId).toString()).isEqualTo(mergedSourceEventId);
        assertThat(mergedSourceEventId).isNotEqualTo(firstSourceEventId);
        JsonAssertions.assertFields(mergedBody,
                "work_order_id", targetOrderId, "order_no", "WO-20261217-0001",
                "status", "pending_dispatch", "merged", true, "duplicate", false,
                "dedup_review_status", "none", "dedup_review_reason", null,
                "alarm_episode_id", null, "aggregated", false);

        WorkOrderRecord target = workOrderRepository.allOrders().stream()
                .filter(order -> order.id() == targetOrderId)
                .findFirst()
                .orElseThrow();
        assertThat(target.reporterId()).isEqualTo(operatorId);
        assertThat(workOrderRepository.findByIdForUpdate(targetOrderId).orElseThrow().assignedTo()).isNull();
        assertThat(workOrderRepository.allOrders()).hasSize(1);

        assertThat(intakeRepository.equipmentEvents()).hasSize(2);
        assertThat(intakeRepository.sourceEvents()).hasSize(2);
        SourceEventRecord appended = intakeRepository.sourceEvents().get(1);
        DomainAssertions.assertValues(appended.workOrderId(), targetOrderId,
                appended.sourceEventId(), mergedSourceEventId,
                appended.sourceType(), "manual_report", appended.dedupReviewStatus(), "none");
        assertThat(appended.equipmentEventId())
                .isEqualTo(intakeRepository.equipmentEvents().get(1).id());

        assertThat(downtimeRepository.downtimes()).hasSize(1);
        var downtime = downtimeRepository.downtimes().getFirst();
        DomainAssertions.assertValues(downtime.equipmentId(), EQUIPMENT_CP01_001,
                downtime.startedAt(), T0, downtime.source(), "manual_report",
                downtime.status(), "active");
        assertThat(downtimeRepository.links()).containsExactly(
                new InMemoryDowntimeRepository.LinkRecord(downtime.id(), targetOrderId, "primary", T0));
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_CP01_001).orElseThrow().status())
                .isEqualTo("down");
        assertThat(auditRecorder.entries()).extracting(AuditEntry::action)
                .containsExactly("work_order.created", "work_order.merged");
        assertThat(auditRecorder.entries().get(1).actorId()).isEqualTo(technicianId);

        assertError(get("/api/work-orders/" + targetOrderId, technicianToken), 404, "NOT_FOUND");
        assertError(get("/api/work-orders/" + targetOrderId + "/safety-permits", technicianToken),
                404, "NOT_FOUND");
        assertError(get("/api/work-orders/" + targetOrderId + "/reservations", technicianToken),
                404, "NOT_FOUND");
    }

    @Test
    void timeWindowBoundariesOutOfRangeAndOffsetConversion() throws Exception {
        HttpResponse<String> tooEarly = postManual("window-key-0001",
                reportBody(EQUIPMENT_CP01_001, "overheat", "过早", true,
                        "2026-12-16T00:59:59Z", null, null),
                operatorToken, Map.of());
        assertOutOfRange(tooEarly);
        HttpResponse<String> tooLate = postManual("window-key-0002",
                reportBody(EQUIPMENT_CP01_001, "overheat", "过晚", true,
                        "2026-12-17T01:05:01Z", null, null),
                operatorToken, Map.of());
        assertOutOfRange(tooLate);
        assertNoIntakeSideEffects(EQUIPMENT_CP01_001);
        assertThat(downtimeRepository.links()).isEmpty();
        assertThat(workOrderRepository.statusHistory()).isEmpty();
        assertThat(workOrderRepository.sequenceFor("20261217")).isZero();

        HttpResponse<String> earliestAllowed = postManual("window-key-0003",
                reportBody(EQUIPMENT_CP01_001, "overheat", "恰好最早", true,
                        "2026-12-16T01:00:00Z", null, null),
                operatorToken, Map.of());
        assertStatus(earliestAllowed, 201);
        assertThat(intakeRepository.equipmentEvents().getFirst().event().occurredAt())
                .isEqualTo(Instant.parse("2026-12-16T01:00:00Z"));
        assertThat(downtimeRepository.downtimes().getFirst().startedAt())
                .isEqualTo(Instant.parse("2026-12-16T01:00:00Z"));

        HttpResponse<String> latestAllowed = postManual("window-key-0004",
                reportBody(EQUIPMENT_CP01_002, "noise", "恰好最晚", true,
                        "2026-12-17T01:05:00Z", null, null),
                operatorToken, Map.of());
        assertStatus(latestAllowed, 201);
        assertThat(downtimeRepository.downtimes())
                .anySatisfy(downtime -> {
                    if (downtime.equipmentId() == EQUIPMENT_CP01_002) {
                        assertThat(downtime.startedAt()).isEqualTo(Instant.parse("2026-12-17T01:05:00Z"));
                    }
                });

        HttpResponse<String> offset = postManual("window-key-0005",
                reportBody(EQUIPMENT_CP01_003, "vibration", "偏移时间",
                        false, "2026-12-17T09:00:00+08:00", null, null),
                supervisorToken, Map.of());
        Map<String, Object> offsetBody = assertJsonStatus(offset, 201);
        long offsetWorkOrderId = longValue(offsetBody, "work_order_id");
        assertThat(intakeRepository.sourceEvents()).anySatisfy(source -> {
            if (source.workOrderId() == offsetWorkOrderId) {
                assertThat(source.eventTime()).isEqualTo(T0);
            }
        });

        HttpResponse<String> defaultNow = postManual("window-key-0006",
                reportBody(EQUIPMENT_CP01_002, "low_pressure", "缺省时间",
                        false, null, null, null),
                technicianToken, Map.of());
        Map<String, Object> defaultBody = assertJsonStatus(defaultNow, 201);
        assertThat(defaultBody.get("merged")).isEqualTo(false);
        assertThat(intakeRepository.equipmentEvents())
                .extracting(event -> event.event().occurredAt())
                .contains(T0);
    }

    @Test
    void rolesScopeValidationAndIdempotencyBehavior() throws Exception {
        String validBody = reportBody(EQUIPMENT_CP01_001, "overheat", "设备高温", false, null, null, null);

        HttpResponse<String> unauthorized = postManual("auth-key-0001", validBody, null, Map.of());
        assertError(unauthorized, 401, "AUTH_INVALID_CREDENTIALS");

        HttpResponse<String> forbidden = postManual("role-key-0001", validBody, storekeeperToken, Map.of());
        assertError(forbidden, 403, "FORBIDDEN");

        HttpResponse<String> outOfScope = postManual("scope-key-0001",
                reportBody(EQUIPMENT_CP02_001, "overheat", "跨车间", false, null, null, null),
                operatorToken, Map.of());
        assertError(outOfScope, 404, "NOT_FOUND");

        HttpResponse<String> missingEquipment = postManual("scope-key-0002",
                reportBody(99999L, "overheat", "不存在设备", false, null, null, null),
                technicianToken, Map.of());
        assertError(missingEquipment, 404, "NOT_FOUND");

        HttpResponse<String> unknownFault = postManual("valid-key-0001",
                reportBody(EQUIPMENT_CP01_001, "not_exists", "未知类型", false, null, null, null),
                operatorToken, Map.of());
        assertError(unknownFault, 400, "FAULT_TYPE_UNKNOWN");

        HttpResponse<String> inactiveFault = postManual("valid-key-0002",
                reportBody(EQUIPMENT_CP01_001, "inactive_type", "未启用类型", false, null, null, null),
                operatorToken, Map.of());
        assertError(inactiveFault, 400, "FAULT_TYPE_UNKNOWN");

        List<String> invalidBodies = List.of(
                "{\"equipment_id\":100,\"description\":\"x\"}",
                "{\"equipment_id\":100,\"fault_type_code\":\"overheat\"}",
                reportBody(EQUIPMENT_CP01_001, "overheat", "x".repeat(501), false, null, null, null),
                reportBody(EQUIPMENT_CP01_001, "overheat", "x", false, null, "critical", null),
                reportBody(EQUIPMENT_CP01_001, "overheat", "x", false, null, null, "t".repeat(256)),
                reportBody(EQUIPMENT_CP01_001, "overheat", "x", false, "2026-12-17T09:00:00", null, null),
                reportBody(EQUIPMENT_CP01_001, "overheat", "x", false, null, null, null)
                        .replaceFirst("}$", ",\"extra\":true}"),
                "{\"equipment_id\":100,\"equipment_id\":101,\"fault_type_code\":\"overheat\","
                        + "\"description\":\"重复键\"}",
                "{\"equipment_id\":100.75,\"fault_type_code\":\"overheat\",\"description\":\"x\"}",
                "{\"equipment_id\":\"100\",\"fault_type_code\":\"overheat\",\"description\":\"x\"}",
                "{\"equipment_id\":100,\"fault_type_code\":\"overheat\",\"description\":123}",
                "{\"equipment_id\":100,\"fault_type_code\":\"overheat\",\"description\":\"x\","
                        + "\"is_downtime\":\"false\"}",
                "{\"equipment_id\":100,\"fault_type_code\":\"overheat\",\"description\":\"x\","
                        + "\"occurred_at\":null}",
                "{");
        for (String invalidBody : invalidBodies) {
            HttpResponse<String> invalid = postManual("valid-key-0003", invalidBody, operatorToken, Map.of());
            assertThat(invalid.statusCode()).as(invalidBody).isEqualTo(400);
            assertThat(json(invalid).get("code")).isEqualTo("VALIDATION_ERROR");
        }

        HttpResponse<String> missingKey = postManual(null, validBody, operatorToken, Map.of());
        assertError(missingKey, 400, "IDEMPOTENCY_KEY_REQUIRED");
        HttpResponse<String> invalidKey = postManual("short", validBody, operatorToken, Map.of());
        assertError(invalidKey, 400, "IDEMPOTENCY_KEY_REQUIRED");

        assertNoIntakeSideEffects(EQUIPMENT_CP01_001);

        HttpResponse<String> created = postManual("idem-key-0001", validBody, operatorToken, Map.of());
        assertStatus(created, 201);
        Map<String, Object> createdBody = json(created);
        String reordered = "{\"is_downtime\":false,\"fault_type_code\":\"overheat\","
                + "\"description\":\"设备高温\",\"equipment_id\":100}";
        HttpResponse<String> replay = postManual("idem-key-0001", reordered, operatorToken, Map.of());
        Map<String, Object> replayBody = assertJsonStatus(replay, 201);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(replayBody).isEqualTo(createdBody);
        assertThat(workOrderRepository.allOrders()).hasSize(1);
        assertThat(intakeRepository.equipmentEvents()).hasSize(1);
        assertThat(intakeRepository.sourceEvents()).hasSize(1);
        assertThat(auditRecorder.entries()).hasSize(1);
        assertThat(workOrderRepository.sequenceFor("20261217")).isEqualTo(1);

        HttpResponse<String> conflict = postManual("idem-key-0001",
                reportBody(EQUIPMENT_CP01_001, "overheat", "不同内容", false, null, null, null),
                operatorToken, Map.of());
        assertError(conflict, 409, "IDEMPOTENCY_KEY_CONFLICT");
        assertThat(workOrderRepository.allOrders()).hasSize(1);

        HttpResponse<String> invalidUtf8Replay = postBytes("/api/work-orders",
                jsonWithInvalidUtf8Byte("{\"equipment_id\":100,\"fault_type_code\":\"overheat\","
                        + "\"description\":\"", "\"}"),
                operatorToken, "idem-key-0001", Map.of());
        assertError(invalidUtf8Replay, 400, "VALIDATION_ERROR");
        HttpResponse<String> typeErrorReplay = postManual("idem-key-0001",
                "{\"equipment_id\":{},\"fault_type_code\":\"overheat\",\"description\":\"x\"}",
                operatorToken, Map.of());
        assertError(typeErrorReplay, 400, "VALIDATION_ERROR");
        HttpResponse<String> coercionReplay = postManual("idem-key-0001",
                "{\"equipment_id\":\"100\",\"fault_type_code\":\"overheat\",\"description\":\"x\"}",
                operatorToken, Map.of());
        assertError(coercionReplay, 400, "VALIDATION_ERROR");
        HttpResponse<String> duplicateKeyReplay = postManual("idem-key-0001",
                "{\"equipment_id\":100,\"equipment_id\":100,\"fault_type_code\":\"overheat\","
                        + "\"description\":\"x\"}",
                operatorToken, Map.of());
        assertError(duplicateKeyReplay, 400, "VALIDATION_ERROR");
        HttpResponse<String> unknownFieldReplay = postManual("idem-key-0001",
                "{\"equipment_id\":100,\"fault_type_code\":\"overheat\",\"description\":\"x\",\"extra\":1}",
                operatorToken, Map.of());
        assertError(unknownFieldReplay, 400, "VALIDATION_ERROR");
        assertThat(workOrderRepository.allOrders()).hasSize(1);
        assertThat(intakeRepository.equipmentEvents()).hasSize(1);
        assertThat(intakeRepository.sourceEvents()).hasSize(1);
        assertThat(auditRecorder.entries()).hasSize(1);

        HttpResponse<String> failed = postManual("retry-key-0001",
                reportBody(EQUIPMENT_CP01_001, "overheat", "x", false,
                        "2026-12-16T00:00:00Z", null, null),
                operatorToken, Map.of());
        assertError(failed, 400, "EVENT_TIME_OUT_OF_RANGE");
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> record.idempotencyKey().equals("retry-key-0001"));
        HttpResponse<String> retried = postManual("retry-key-0001",
                reportBody(EQUIPMENT_CP01_002, "noise", "修复后重试", false, null, null, null),
                operatorToken, Map.of());
        assertStatus(retried, 201);

        HttpResponse<String> overrideDefaults = postManual("override-key-0001",
                reportBody(EQUIPMENT_CP02_001, "overheat", "维修工跨车间报修", false,
                        null, "low", "自定义标题"),
                technicianToken, Map.of());
        Map<String, Object> overrideBody = assertJsonStatus(overrideDefaults, 201);
        long overrideOrderId = longValue(overrideBody, "work_order_id");
        WorkOrderRecord overrideOrder = workOrderRepository.findById(overrideOrderId).orElseThrow();
        DomainAssertions.assertValues(overrideOrder.title(), "自定义标题", overrideOrder.priority(), "low",
                overrideOrder.isDowntime(), false, overrideOrder.reporterId(), technicianId);
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_CP02_001).orElseThrow().status())
                .isEqualTo("running");
        assertThat(downtimeRepository.downtimes())
                .noneMatch(downtime -> downtime.equipmentId() == EQUIPMENT_CP02_001);

        HttpResponse<String> supervisorReport = postManual("supervisor-key-0001",
                reportBody(EQUIPMENT_CP02_001, "noise", "主管代报修", true, null, null, null),
                supervisorToken, Map.of());
        Map<String, Object> supervisorBody = assertJsonStatus(supervisorReport, 201);
        long supervisorOrderId = longValue(supervisorBody, "work_order_id");
        WorkOrderRecord supervisorOrder = workOrderRepository.findById(supervisorOrderId).orElseThrow();
        assertThat(supervisorOrder.reporterId()).isEqualTo(supervisorId);
    }

    @Test
    void mediaTypeNegotiationRejectsBeforeClaimAndIdempotency() throws Exception {
        String validBody = reportBody(EQUIPMENT_CP01_001, "overheat", "媒体类型测试", false, null, null, null);

        HttpResponse<String> notAcceptable = sendRaw("POST", "/api/work-orders", validBody,
                "application/json", "application/xml", "media-key-0001", operatorToken);
        assertErrorEnvelope(notAcceptable, 406, "NOT_ACCEPTABLE");
        assertThat(idempotencyStore.allRecords()).isEmpty();
        assertThat(workOrderRepository.allOrders()).isEmpty();
        assertThat(auditRecorder.entries()).isEmpty();

        HttpResponse<String> invalidJsonWithXmlAccept = sendRaw("POST", "/api/work-orders", "{",
                "application/json", "application/xml", "media-key-0001", operatorToken);
        assertErrorEnvelope(invalidJsonWithXmlAccept, 406, "NOT_ACCEPTABLE");
        assertThat(idempotencyStore.allRecords()).isEmpty();

        HttpResponse<String> retried = sendRaw("POST", "/api/work-orders", validBody,
                "application/json", "application/json", "media-key-0001", operatorToken);
        assertStatus(retried, 201);
        assertThat(retried.headers().firstValue("Idempotent-Replay")).isEmpty();
        long workOrderId = longValue(json(retried), "work_order_id");
        assertThat(idempotencyStore.allRecords()).hasSize(1);

        String secondBody = reportBody(EQUIPMENT_CP01_002, "noise", "媒体类型第三次", false, null, null, null);
        HttpResponse<String> unsupported = sendRaw("POST", "/api/work-orders", secondBody,
                "application/xml", "application/json", "media-key-0002", operatorToken);
        assertErrorEnvelope(unsupported, 415, "UNSUPPORTED_MEDIA_TYPE");
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> record.idempotencyKey().equals("media-key-0002"));
        HttpResponse<String> retryAfter415 = sendRaw("POST", "/api/work-orders", secondBody,
                "application/json", "application/json", "media-key-0002", operatorToken);
        assertStatus(retryAfter415, 201);
        assertThat(retryAfter415.headers().firstValue("Idempotent-Replay")).isEmpty();

        HttpResponse<String> dispatchUnsupported = sendRaw("POST",
                "/api/work-orders/" + workOrderId + "/dispatch",
                "{\"technician_id\":" + technicianId + "}",
                "application/xml", "application/json", "media-dispatch-0001", supervisorToken);
        assertErrorEnvelope(dispatchUnsupported, 415, "UNSUPPORTED_MEDIA_TYPE");
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> record.idempotencyKey().equals("media-dispatch-0001"));
        assertThat(workOrderRepository.findById(workOrderId).orElseThrow().status())
                .isEqualTo("pending_dispatch");
        HttpResponse<String> dispatchRetry = sendRaw("POST",
                "/api/work-orders/" + workOrderId + "/dispatch",
                "{\"technician_id\":" + technicianId + "}",
                "application/json", "application/json", "media-dispatch-0001", supervisorToken);
        assertStatus(dispatchRetry, 200);
        assertThat(dispatchRetry.headers().firstValue("Idempotent-Replay")).isEmpty();
        assertThat(workOrderRepository.findById(workOrderId).orElseThrow().status())
                .isEqualTo("assigned");

        HttpResponse<String> readNotAcceptable = sendRaw("GET", "/api/equipment", null,
                null, "application/xml", null, operatorToken);
        assertErrorEnvelope(readNotAcceptable, 406, "NOT_ACCEPTABLE");
        HttpResponse<String> readAccepted = sendRaw("GET", "/api/equipment", null,
                null, "application/json", null, operatorToken);
        assertStatus(readAccepted, 200);

        HttpResponse<String> methodNotAllowed = sendRaw("DELETE", "/api/work-orders", null,
                null, "application/json", null, operatorToken);
        assertErrorEnvelope(methodNotAllowed, 405, "METHOD_NOT_ALLOWED");

        HttpResponse<String> unauthenticatedNotAcceptable = sendRaw("POST", "/api/work-orders", validBody,
                "application/json", "application/xml", "media-unauth-0001", null);
        assertErrorEnvelope(unauthenticatedNotAcceptable, 401, "AUTH_INVALID_CREDENTIALS");
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> record.idempotencyKey().equals("media-unauth-0001"));
    }

    @Test
    void mediaNegotiationMergesAllAcceptHeadersHandlesInvalidAndQualityPrecedenceBeforeClaim()
            throws Exception {
        String validBody = reportBody(EQUIPMENT_CP01_001, "overheat", "重复Accept头", false, null, null, null);
        HttpResponse<String> duplicateHeaders = postWithAcceptHeaders(
                "/api/work-orders", validBody, operatorToken, "media-dup-key-0001",
                List.of("application/xml", "application/json"));
        assertStatus(duplicateHeaders, 201);
        assertThat(duplicateHeaders.headers().firstValue("Content-Type"))
                .hasValueSatisfying(value -> assertThat(value).startsWith("application/json"));
        assertThat(duplicateHeaders.headers().firstValue("Idempotent-Replay")).isEmpty();
        assertThat(idempotencyStore.allRecords()).anyMatch(record ->
                record.idempotencyKey().equals("media-dup-key-0001"));

        String qBody = reportBody(EQUIPMENT_CP01_002, "noise", "q=0精确匹配压过通配符",
                false, null, null, null);
        int ordersBefore = workOrderRepository.allOrders().size();
        int eventsBefore = intakeRepository.equipmentEvents().size();
        int sourceEventsBefore = intakeRepository.sourceEvents().size();
        int auditsBefore = auditRecorder.entries().size();
        int claimsBefore = idempotencyStore.claimCalls();
        HttpResponse<String> exactQZero = postWithAcceptHeaders(
                "/api/work-orders", qBody, operatorToken, "media-q0-key-0001",
                List.of("application/json;q=0, */*;q=1"));
        assertErrorEnvelope(exactQZero, 406, "NOT_ACCEPTABLE");
        assertRejectedBeforeClaim("media-q0-key-0001", ordersBefore, eventsBefore,
                sourceEventsBefore, auditsBefore, claimsBefore);
        HttpResponse<String> retryAfterQZero = postWithAcceptHeaders(
                "/api/work-orders", qBody, operatorToken, "media-q0-key-0001",
                List.of("application/json"));
        assertStatus(retryAfterQZero, 201);
        assertThat(retryAfterQZero.headers().firstValue("Idempotent-Replay")).isEmpty();
        assertThat(retryAfterQZero.headers().firstValue("Content-Type"))
                .hasValueSatisfying(value -> assertThat(value).startsWith("application/json"));

        String invalidSecondBody = reportBody(EQUIPMENT_CP01_003, "vibration",
                "第二个Accept头非法", false, null, null, null);
        ordersBefore = workOrderRepository.allOrders().size();
        eventsBefore = intakeRepository.equipmentEvents().size();
        sourceEventsBefore = intakeRepository.sourceEvents().size();
        auditsBefore = auditRecorder.entries().size();
        claimsBefore = idempotencyStore.claimCalls();
        HttpResponse<String> invalidSecondHeader = postWithAcceptHeaders(
                "/api/work-orders", invalidSecondBody, operatorToken, "media-bad-key-0002",
                List.of("application/json", "not-a-media-type"));
        assertErrorEnvelope(invalidSecondHeader, 406, "NOT_ACCEPTABLE");
        assertRejectedBeforeClaim("media-bad-key-0002", ordersBefore, eventsBefore,
                sourceEventsBefore, auditsBefore, claimsBefore);
        HttpResponse<String> retryAfterInvalid = postWithAcceptHeaders(
                "/api/work-orders", invalidSecondBody, operatorToken, "media-bad-key-0002",
                List.of("application/json"));
        assertStatus(retryAfterInvalid, 201);
        assertThat(retryAfterInvalid.headers().firstValue("Idempotent-Replay")).isEmpty();

        String qZeroBody = reportBody(EQUIPMENT_CP01_003, "other", "重复头精确q=0加通配符",
                false, null, null, null);
        HttpResponse<String> qZeroDuplicate = postWithAcceptHeaders(
                "/api/work-orders", qZeroBody, operatorToken, "media-q0-dup-key-0003",
                List.of("application/json;q=0", "*/*;q=1"));
        assertErrorEnvelope(qZeroDuplicate, 406, "NOT_ACCEPTABLE");
        assertThat(idempotencyStore.allRecords()).noneMatch(record ->
                record.idempotencyKey().equals("media-q0-dup-key-0003"));
        HttpResponse<String> qZeroDuplicateRetry = postWithAcceptHeaders(
                "/api/work-orders", qZeroBody, operatorToken, "media-q0-dup-key-0003",
                List.of("application/json;q=0.5", "*/*;q=0.1"));
        assertStatus(qZeroDuplicateRetry, 201);
        assertThat(qZeroDuplicateRetry.headers().firstValue("Idempotent-Replay")).isEmpty();
        assertThat(qZeroDuplicateRetry.headers().firstValue("Content-Type"))
                .hasValueSatisfying(value -> assertThat(value).startsWith("application/json"));
    }

    @Test
    void acceptHeaderStrictPerHeaderParsingParametersAndRangeLimitRejectBeforeClaim() throws Exception {
        String validBody = reportBody(EQUIPMENT_CP01_001, "overheat", "Accept 严格解析",
                false, null, null, null);
        int claimsBefore = idempotencyStore.claimCalls();
        int auditsBefore = auditRecorder.entries().size();
        List<AcceptHeaderCase> cases = List.of(
                new AcceptHeaderCase("cross-header-unclosed-quote",
                        List.of("application/json;foo=\"x", "y\"")),
                new AcceptHeaderCase("duplicate-q",
                        List.of("application/json;q=0.5;q=1")),
                new AcceptHeaderCase("invalid-q-precision",
                        List.of("application/json;q=0.1234")),
                new AcceptHeaderCase("invalid-q-value",
                        List.of("application/json;q=banana")),
                new AcceptHeaderCase("parameterized-json-over-plain-q0",
                        List.of("application/json;profile=exp;q=1, application/json;q=0")),
                new AcceptHeaderCase("parameterized-json-only",
                        List.of("application/json;profile=exp;q=1")),
                new AcceptHeaderCase("too-many-media-ranges",
                        List.of(overLimitAccept())));
        int sequence = 0;
        for (AcceptHeaderCase acceptCase : cases) {
            String key = "accept-strict-key-" + (++sequence);
            HttpResponse<String> response = postWithAcceptHeaders(
                    "/api/work-orders", validBody, operatorToken, key, acceptCase.headers());
            assertAcceptRejected(acceptCase.name(), key, response, auditsBefore, claimsBefore);
        }
        HttpResponse<String> retried = postWithAcceptHeaders(
                "/api/work-orders", validBody, operatorToken, "accept-strict-key-1",
                List.of("application/json"));
        assertStatus(retried, 201);
        assertThat(retried.headers().firstValue("Idempotent-Replay")).isEmpty();
        assertThat(retried.headers().firstValue("Content-Type"))
                .hasValueSatisfying(value -> assertThat(value).startsWith("application/json"));
        assertThat(idempotencyStore.allRecords()).anyMatch(record ->
                record.idempotencyKey().equals("accept-strict-key-1"));
        assertThat(workOrderRepository.allOrders()).hasSize(1);
    }

    @Test
    void acceptHeaderRawSyntaxRejectsQuotedOrEscapedQWildcardAndMixedRangesBeforeClaim() throws Exception {
        String validBody = reportBody(EQUIPMENT_CP01_001, "overheat", "Accept 原始语法",
                false, null, null, null);
        int claimsBefore = idempotencyStore.claimCalls();
        int auditsBefore = auditRecorder.entries().size();
        List<AcceptHeaderCase> cases = List.of(
                new AcceptHeaderCase("quoted-q-whitespace",
                        List.of("application/json;q=\" 1 \"")),
                new AcceptHeaderCase("quoted-q-one",
                        List.of("application/json;q=\"1\"")),
                new AcceptHeaderCase("quoted-q-half",
                        List.of("application/json;q=\"0.5\"")),
                new AcceptHeaderCase("backslash-escaped-q-quoted",
                        List.of("application/json;q=\"0\\.5\"")),
                new AcceptHeaderCase("backslash-escaped-q-token",
                        List.of("application/json;q=0\\.5")),
                new AcceptHeaderCase("bare-wildcard",
                        List.of("*")),
                new AcceptHeaderCase("quoted-q-mixed-with-legal-wildcard",
                        List.of("application/json;q=\" 1 \", */*;q=0.5")),
                new AcceptHeaderCase("quoted-q-header-mixed-with-legal-header",
                        List.of("application/json;q=\"1\"", "*/*;q=0.5")));
        int sequence = 0;
        for (AcceptHeaderCase acceptCase : cases) {
            String key = "accept-raw-key-" + (++sequence);
            HttpResponse<String> response = postWithAcceptHeaders(
                    "/api/work-orders", validBody, operatorToken, key, acceptCase.headers());
            assertAcceptRejected(acceptCase.name(), key, response, auditsBefore, claimsBefore);
            assertThat(downtimeRepository.downtimes()).isEmpty();
        }
        HttpResponse<String> retried = postWithAcceptHeaders(
                "/api/work-orders", validBody, operatorToken, "accept-raw-key-1",
                List.of("application/json"));
        assertStatus(retried, 201);
        assertThat(retried.headers().firstValue("Idempotent-Replay")).isEmpty();
        assertThat(idempotencyStore.allRecords()).anyMatch(record ->
                record.idempotencyKey().equals("accept-raw-key-1"));
        assertThat(workOrderRepository.allOrders()).hasSize(1);
    }

    private static String overLimitAccept() {
        StringBuilder header = new StringBuilder();
        for (int index = 0; index < 50; index++) {
            header.append("text/plain;q=0.1, ");
        }
        header.append("application/json;q=1");
        return header.toString();
    }

    private record AcceptHeaderCase(String name, List<String> headers) {
    }

    @Test
    void completedAndCancelledOrdersDoNotBlockNewReportCreationC07C08() throws Exception {
        workOrderRepository.seedExistingOrder(new WorkOrderRecord(
                501L, "WO-20261216-0501", EQUIPMENT_CP01_001, "air_compressor", "A",
                "manual_report", "overheat", null, "urgent", "completed",
                "已完成旧工单", "旧故障", false, operatorId, T0.minusSeconds(86400)));
        workOrderRepository.seedExistingOrder(new WorkOrderRecord(
                502L, "WO-20261216-0502", EQUIPMENT_CP01_002, "air_compressor", "C",
                "manual_report", "noise", null, "medium", "cancelled",
                "已取消旧工单", "旧故障", false, operatorId, T0.minusSeconds(86400)));

        HttpResponse<String> afterCompleted = postManual("c07-key-0001",
                reportBody(EQUIPMENT_CP01_001, "overheat", "完成后再次报修", false, null, null, null),
                operatorToken, Map.of());
        Map<String, Object> completedBody = assertJsonStatus(afterCompleted, 201);
        long newAfterCompletedId = longValue(completedBody, "work_order_id");
        assertThat(newAfterCompletedId).isNotEqualTo(501L);
        assertThat(workOrderRepository.findById(newAfterCompletedId).orElseThrow().status())
                .isEqualTo("pending_dispatch");

        HttpResponse<String> afterCancelled = postManual("c08-key-0001",
                reportBody(EQUIPMENT_CP01_002, "noise", "取消后再次报修", false, null, null, null),
                operatorToken, Map.of());
        Map<String, Object> cancelledBody = assertJsonStatus(afterCancelled, 201);
        long newAfterCancelledId = longValue(cancelledBody, "work_order_id");
        assertThat(newAfterCancelledId).isNotEqualTo(502L);
        assertThat(workOrderRepository.allOrders()).hasSize(4);
    }

    @Test
    void orderNumberUsesShanghaiBusinessDateAndZeroPads() throws Exception {
        clock.setInstant(Instant.parse("2026-12-17T16:30:00Z"));
        String freshOperatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");

        HttpResponse<String> first = postManual("date-key-0001",
                reportBody(EQUIPMENT_CP01_001, "noise", "跨日第一条", false, null, null, null),
                freshOperatorToken, Map.of());
        Map<String, Object> firstBody = assertJsonStatus(first, 201);
        assertThat(firstBody.get("order_no")).isEqualTo("WO-20261218-0001");
        assertThat(workOrderRepository.sequenceFor("20261218")).isEqualTo(1);
        assertThat(workOrderRepository.sequenceFor("20261217")).isZero();

        HttpResponse<String> second = postManual("date-key-0002",
                reportBody(EQUIPMENT_CP01_002, "noise", "跨日第二条", false, null, null, null),
                freshOperatorToken, Map.of());
        Map<String, Object> secondBody = assertJsonStatus(second, 201);
        assertThat(secondBody.get("order_no")).isEqualTo("WO-20261218-0002");
        assertThat(intakeRepository.equipmentEvents()).allSatisfy(event ->
                assertThat(event.event().occurredAt()).isEqualTo(Instant.parse("2026-12-17T16:30:00Z")));
    }

    private void assertOutOfRange(HttpResponse<String> response) {
        assertThat(response.statusCode()).isEqualTo(400);
        Map<String, Object> body = json(response);
        assertThat(body.get("code")).isEqualTo("EVENT_TIME_OUT_OF_RANGE");
        assertTraceEnvelope(response, body);
    }

    private void assertNoIntakeSideEffects(long equipmentId) {
        assertThat(workOrderRepository.allOrders()).isEmpty();
        assertThat(intakeRepository.equipmentEvents()).isEmpty();
        assertThat(intakeRepository.sourceEvents()).isEmpty();
        assertThat(downtimeRepository.downtimes()).isEmpty();
        assertThat(auditRecorder.entries()).isEmpty();
        assertThat(idempotencyStore.allRecords()).isEmpty();
        assertThat(catalogRepository.findEquipmentById(equipmentId).orElseThrow().status())
                .isEqualTo("running");
    }

    private void assertRejectedBeforeClaim(String key, int ordersBefore, int eventsBefore,
                                           int sourceEventsBefore, int auditsBefore, int claimsBefore) {
        assertThat(workOrderRepository.allOrders()).hasSize(ordersBefore);
        assertThat(intakeRepository.equipmentEvents()).hasSize(eventsBefore);
        assertThat(intakeRepository.sourceEvents()).hasSize(sourceEventsBefore);
        assertThat(auditRecorder.entries()).hasSize(auditsBefore);
        assertThat(idempotencyStore.claimCalls()).isEqualTo(claimsBefore);
        assertThat(idempotencyStore.allRecords()).noneMatch(record ->
                record.idempotencyKey().equals(key));
    }

    private void assertAcceptRejected(String label, String key, HttpResponse<String> response,
                                      int auditsBefore, int claimsBefore) {
        assertThat(response.statusCode()).as(label).isEqualTo(406);
        assertErrorEnvelope(response, "NOT_ACCEPTABLE");
        assertThat(workOrderRepository.allOrders()).isEmpty();
        assertThat(intakeRepository.equipmentEvents()).isEmpty();
        assertThat(intakeRepository.sourceEvents()).isEmpty();
        assertThat(auditRecorder.entries()).hasSize(auditsBefore);
        assertThat(idempotencyStore.claimCalls()).as(label).isEqualTo(claimsBefore);
        assertThat(idempotencyStore.allRecords()).noneMatch(record ->
                record.idempotencyKey().equals(key));
    }

    private Map<String, Object> assertJsonStatus(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).isEqualTo(status);
        return json(response);
    }

    private static void assertStatus(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).isEqualTo(status);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseMap(String json) {
        return jsonMapper.readValue(json, Map.class);
    }

    private String reportBody(long equipmentId, String faultTypeCode, String description,
                              Boolean isDowntime, String occurredAt, String priority, String title) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("equipment_id", equipmentId);
        body.put("fault_type_code", faultTypeCode);
        body.put("description", description);
        if (isDowntime != null) {
            body.put("is_downtime", isDowntime);
        }
        if (occurredAt != null) {
            body.put("occurred_at", occurredAt);
        }
        if (priority != null) {
            body.put("priority", priority);
        }
        if (title != null) {
            body.put("title", title);
        }
        return jsonMapper.writeValueAsString(body);
    }

    private HttpResponse<String> postManual(String idempotencyKey, String body, String bearerToken,
                                            Map<String, String> headers) throws Exception {
        return postJson("/api/work-orders", body, bearerToken, idempotencyKey, headers);
    }

    private HttpResponse<String> postWithAcceptHeaders(String path, String body, String bearerToken,
                                                       String idempotencyKey, List<String> accepts)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(
                URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json");
        builder.method("POST", HttpRequest.BodyPublishers.ofString(body));
        applyHeaders(builder, "POST", path, bearerToken, idempotencyKey, Map.of());
        for (String accept : accepts) {
            builder.header("Accept", accept);
        }
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> sendRaw(String method, String path, String body,
                                         String contentType, String accept,
                                         String idempotencyKey, String bearerToken) throws Exception {
        Map<String, String> headers = new LinkedHashMap<>();
        return sendWithSessionHeaders(method, path, body, contentType, accept,
                headers, idempotencyKey, bearerToken);
    }

    private HttpResponse<String> sendWithSessionHeaders(String method, String path, String body,
                                                        String contentType, String accept,
                                                        Map<String, String> headers,
                                                        String idempotencyKey, String bearerToken)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(
                URI.create("http://localhost:" + port + path));
        if (contentType != null) {
            builder.header("Content-Type", contentType);
        }
        if (accept != null) {
            builder.header("Accept", accept);
        }
        builder.method(method, body == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body));
        applyHeaders(builder, method, path, bearerToken, idempotencyKey, headers);
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private void assertErrorEnvelope(HttpResponse<String> response, String expectedCode) {
        assertThat(response.headers().firstValue("Content-Type"))
                .hasValueSatisfying(value -> assertThat(value).startsWith("application/json"));
        Map<String, Object> body = json(response);
        assertThat(body.get("code")).isEqualTo(expectedCode);
        assertTraceEnvelope(response, body);
        OpenApiSchemaValidator.validate("ErrorResponse", response.body());
    }

    private void assertErrorEnvelope(HttpResponse<String> response, int expectedStatus, String expectedCode) {
        assertThat(response.statusCode()).isEqualTo(expectedStatus);
        assertErrorEnvelope(response, expectedCode);
    }

    private void assertTraceEnvelope(HttpResponse<String> response, Map<String, Object> body) {
        String traceId = response.headers().firstValue(TraceIdFilter.TRACE_ID_HEADER).orElseThrow();
        assertThat(traceId).matches("[A-Za-z0-9_-]{8,64}");
        assertThat(body.get("trace_id")).isEqualTo(traceId);
        assertThat(body.get("details")).isInstanceOf(Map.class);
        assertThat((String) body.get("message")).isNotBlank();
    }
}
