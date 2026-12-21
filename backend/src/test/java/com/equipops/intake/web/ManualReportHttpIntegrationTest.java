package com.equipops.intake.web;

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
import com.equipops.intake.IntakeRepository.SourceEventRecord;
import com.equipops.shared.audit.AuditEntry;
import com.equipops.shared.canonical.HashService;
import com.equipops.shared.idempotency.IdempotencyRecord;
import com.equipops.shared.security.JwtTokenService;
import com.equipops.shared.security.Role;
import com.equipops.shared.web.TraceIdFilter;
import com.equipops.testsupport.InMemoryCatalogRepository;
import com.equipops.testsupport.InMemoryDowntimeRepository;
import com.equipops.testsupport.InMemoryIdempotencyStore;
import com.equipops.testsupport.InMemoryIntakeRepository;
import com.equipops.testsupport.InMemoryUserRepository;
import com.equipops.testsupport.InMemoryWorkOrderRepository;
import com.equipops.testsupport.MutableClock;
import com.equipops.testsupport.OpenApiSchemaValidator;
import com.equipops.testsupport.RecordingAuditRecorder;
import com.equipops.testsupport.TestTransactionRunner;
import com.equipops.workorder.WorkOrderRepository.WorkOrderRecord;

import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                        + "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration,"
                        + "com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration",
                "JWT_SECRET=test-intake-jwt-secret-at-least-32-bytes-long"
        })
@Import(ManualReportHttpIntegrationTest.TestConfig.class)
class ManualReportHttpIntegrationTest {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");
    private static final long EQUIPMENT_CP01_001 = 100L;
    private static final long EQUIPMENT_CP01_002 = 200L;
    private static final long EQUIPMENT_CP02_001 = 300L;
    private static final long EQUIPMENT_CP01_003 = 400L;

    @LocalServerPort
    private int port;

    private final HttpClient httpClient = HttpClient.newHttpClient();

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
    private long supervisorId;
    private long storekeeperId;
    private String operatorToken;
    private String technicianToken;
    private String supervisorToken;
    private String storekeeperToken;

    @BeforeEach
    void resetData() {
        clock.setInstant(T0);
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
        supervisorId = userRepository.addUser(
                "supervisor1", "演示维修主管", "DemoPass123", Role.SUPERVISOR, null, true);
        storekeeperId = userRepository.addUser(
                "storekeeper1", "演示备件员", "DemoPass123", Role.STOREKEEPER, null, true);
        operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        storekeeperToken = token(storekeeperId, "storekeeper1", Role.STOREKEEPER, null);

        catalogRepository.addEquipment(equipment(EQUIPMENT_CP01_001, "CP-01-001", "1号空压机", "workshop_1", "A"));
        catalogRepository.addEquipment(equipment(EQUIPMENT_CP01_002, "CP-01-002", "2号空压机", "workshop_1", "C"));
        catalogRepository.addEquipment(equipment(EQUIPMENT_CP02_001, "CP-02-001", "1号空压机", "workshop_2", "B"));
        catalogRepository.addEquipment(equipment(EQUIPMENT_CP01_003, "CP-01-003", "3号空压机", "workshop_1", "B"));

        catalogRepository.addFaultType(new FaultTypeDetailRecord(
                "overheat", "排气温度高", "urgent", "air_compressor",
                List.of("E057", "高温", "排气温度高")), true);
        catalogRepository.addFaultType(new FaultTypeDetailRecord(
                "low_pressure", "排气压力低", "high", "air_compressor",
                List.of("E021", "低压", "排气压力低")), true);
        catalogRepository.addFaultType(new FaultTypeDetailRecord(
                "oil_leak", "润滑油泄漏", "high", "air_compressor",
                List.of("E045", "漏油", "渗油")), true);
        catalogRepository.addFaultType(new FaultTypeDetailRecord(
                "noise", "异常噪声", "medium", "air_compressor",
                List.of("E034", "异响", "噪声")), true);
        catalogRepository.addFaultType(new FaultTypeDetailRecord(
                "vibration", "振动异常", "medium", "air_compressor",
                List.of("E058", "振动大", "振动异常")), true);
        catalogRepository.addFaultType(new FaultTypeDetailRecord(
                "other", "其他", "medium", "air_compressor",
                List.of("其他", "未知")), true);
        catalogRepository.addFaultType(new FaultTypeDetailRecord(
                "inactive_type", "未启用", "low", "air_compressor", List.of()), false);
    }

    @Test
    void createNewManualReportPersistsEventWorkOrderOrderNoDowntimeHistoryAndAudit() throws Exception {
        String body = reportBody(EQUIPMENT_CP01_001, "overheat", "空压机排气温度高",
                true, "2026-12-17T09:00:00+08:00", null, null);

        HttpResponse<String> response = postManual(
                "create-key-0001", body, operatorToken, Map.of("X-Trace-Id", "trace-intake-0001"));

        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(response.headers().firstValue("Idempotent-Replay")).isEmpty();
        Map<String, Object> responseBody = json(response);
        assertThat(responseBody.keySet()).containsExactlyInAnyOrder(
                "work_order_id", "order_no", "status", "source_event_id",
                "merged", "duplicate", "dedup_review_status", "dedup_review_reason");
        long workOrderId = ((Number) responseBody.get("work_order_id")).longValue();
        String sourceEventId = (String) responseBody.get("source_event_id");
        assertThat(responseBody.get("order_no")).isEqualTo("WO-20261217-0001");
        assertThat(responseBody.get("status")).isEqualTo("pending_dispatch");
        assertThat(responseBody.get("merged")).isEqualTo(false);
        assertThat(responseBody.get("duplicate")).isEqualTo(false);
        assertThat(responseBody.get("dedup_review_status")).isEqualTo("none");
        assertThat(responseBody.get("dedup_review_reason")).isNull();
        assertThat(java.util.UUID.fromString(sourceEventId).toString()).isEqualTo(sourceEventId);

        List<WorkOrderRecord> orders = workOrderRepository.allOrders();
        assertThat(orders).hasSize(1);
        WorkOrderRecord order = orders.getFirst();
        assertThat(order.id()).isEqualTo(workOrderId);
        assertThat(order.orderNo()).isEqualTo("WO-20261217-0001");
        assertThat(order.equipmentId()).isEqualTo(EQUIPMENT_CP01_001);
        assertThat(order.equipmentType()).isEqualTo("air_compressor");
        assertThat(order.slaClass()).isEqualTo("A");
        assertThat(order.sourceType()).isEqualTo("manual_report");
        assertThat(order.faultTypeCode()).isEqualTo("overheat");
        assertThat(order.priority()).isEqualTo("urgent");
        assertThat(order.status()).isEqualTo("pending_dispatch");
        assertThat(order.title()).isEqualTo("CP-01-001 排气温度高");
        assertThat(order.description()).isEqualTo("空压机排气温度高");
        assertThat(order.isDowntime()).isTrue();
        assertThat(order.reporterId()).isEqualTo(operatorId);
        assertThat(order.createdAt()).isEqualTo(T0);
        assertThat(workOrderRepository.sequenceFor("20261217")).isEqualTo(1);
        assertThat(workOrderRepository.statusHistory()).containsExactly(
                new InMemoryWorkOrderRepository.StatusHistoryEntry(
                        workOrderId, "pending_dispatch", operatorId, T0));

        assertThat(intakeRepository.equipmentEvents()).hasSize(1);
        InMemoryIntakeRepository.StoredEquipmentEvent storedEvent = intakeRepository.equipmentEvents().getFirst();
        var event = storedEvent.event();
        assertThat(event.equipmentId()).isEqualTo(EQUIPMENT_CP01_001);
        assertThat(event.sourceType()).isEqualTo("manual_report");
        assertThat(event.sourceEventId()).isEqualTo(sourceEventId);
        assertThat(event.eventType()).isEqualTo("report");
        assertThat(event.occurredAt()).isEqualTo(T0);
        assertThat(event.receivedAt()).isEqualTo(T0);
        assertThat(event.createdAt()).isEqualTo(T0);
        Map<String, Object> expectedPayload = new LinkedHashMap<>();
        expectedPayload.put("equipment_id", EQUIPMENT_CP01_001);
        expectedPayload.put("fault_type_code", "overheat");
        expectedPayload.put("description", "空压机排气温度高");
        expectedPayload.put("is_downtime", true);
        expectedPayload.put("reporter_id", operatorId);
        String expectedPayloadJson = jsonMapper.writeValueAsString(expectedPayload);
        String expectedPayloadHash = HashService.payloadHash(expectedPayloadJson);
        assertThat(event.payloadHash()).isEqualTo(expectedPayloadHash);
        @SuppressWarnings("unchecked")
        Map<String, Object> storedPayload = jsonMapper.readValue(event.payloadJson(), Map.class);
        assertThat(storedPayload.keySet()).containsExactlyInAnyOrder(
                "equipment_id", "fault_type_code", "description", "is_downtime", "reporter_id");
        assertThat(((Number) storedPayload.get("equipment_id")).longValue()).isEqualTo(EQUIPMENT_CP01_001);
        assertThat(storedPayload.get("fault_type_code")).isEqualTo("overheat");
        assertThat(storedPayload.get("description")).isEqualTo("空压机排气温度高");
        assertThat(storedPayload.get("is_downtime")).isEqualTo(true);
        assertThat(((Number) storedPayload.get("reporter_id")).longValue()).isEqualTo(operatorId);

        assertThat(intakeRepository.sourceEvents()).hasSize(1);
        SourceEventRecord sourceEvent = intakeRepository.sourceEvents().getFirst();
        assertThat(sourceEvent.workOrderId()).isEqualTo(workOrderId);
        assertThat(sourceEvent.equipmentEventId()).isEqualTo(storedEvent.id());
        assertThat(sourceEvent.sourceType()).isEqualTo("manual_report");
        assertThat(sourceEvent.sourceEventId()).isEqualTo(sourceEventId);
        assertThat(sourceEvent.eventType()).isEqualTo("report");
        assertThat(sourceEvent.eventTime()).isEqualTo(T0);
        assertThat(sourceEvent.payloadHash()).isEqualTo(expectedPayloadHash);
        assertThat(sourceEvent.dedupReviewStatus()).isEqualTo("none");
        assertThat(sourceEvent.dedupReviewReason()).isNull();

        assertThat(downtimeRepository.downtimes()).hasSize(1);
        var downtime = downtimeRepository.downtimes().getFirst();
        assertThat(downtime.equipmentId()).isEqualTo(EQUIPMENT_CP01_001);
        assertThat(downtime.startedAt()).isEqualTo(T0);
        assertThat(downtime.reason()).isEqualTo("排气温度高");
        assertThat(downtime.source()).isEqualTo("manual_report");
        assertThat(downtime.status()).isEqualTo("active");
        assertThat(downtimeRepository.links()).containsExactly(
                new InMemoryDowntimeRepository.LinkRecord(downtime.id(), workOrderId, "primary", T0));
        EquipmentRecord equipment = catalogRepository.findEquipmentById(EQUIPMENT_CP01_001).orElseThrow();
        assertThat(equipment.status()).isEqualTo("down");
        assertThat(equipment.updatedAt()).isEqualTo(T0);

        assertThat(auditRecorder.entries()).hasSize(1);
        AuditEntry audit = auditRecorder.entries().getFirst();
        assertThat(audit.actorId()).isEqualTo(operatorId);
        assertThat(audit.actorRole()).isEqualTo("operator");
        assertThat(audit.action()).isEqualTo("work_order.created");
        assertThat(audit.objectType()).isEqualTo("work_order");
        assertThat(audit.objectId()).isEqualTo(workOrderId);
        assertThat(audit.before()).isNull();
        assertThat(audit.traceId()).isEqualTo("trace-intake-0001");
        assertThat(audit.ip()).isNotBlank();
        assertThat(audit.createdAt()).isEqualTo(T0);
        assertThat(audit.after().keySet()).containsExactlyInAnyOrder(
                "order_no", "status", "equipment_id", "fault_type_code", "source_type",
                "reporter_id", "priority", "is_downtime", "downtime_id", "downtime_role");
        assertThat(audit.after())
                .containsEntry("order_no", "WO-20261217-0001")
                .containsEntry("status", "pending_dispatch")
                .containsEntry("equipment_id", EQUIPMENT_CP01_001)
                .containsEntry("fault_type_code", "overheat")
                .containsEntry("source_type", "manual_report")
                .containsEntry("reporter_id", operatorId)
                .containsEntry("priority", "urgent")
                .containsEntry("is_downtime", true)
                .containsEntry("downtime_id", downtime.id())
                .containsEntry("downtime_role", "primary");

        List<IdempotencyRecord> records = idempotencyStore.allRecords();
        assertThat(records).hasSize(1);
        IdempotencyRecord record = records.getFirst();
        assertThat(record.state()).isEqualTo("completed");
        assertThat(record.endpoint()).isEqualTo("POST /api/work-orders");
        assertThat(record.idempotencyKey()).isEqualTo("create-key-0001");
        assertThat(record.responseStatus()).isEqualTo(201);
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
        assertThat(created.statusCode()).isEqualTo(201);
        Map<String, Object> createdBody = json(created);
        long workOrderId = ((Number) createdBody.get("work_order_id")).longValue();

        HttpResponse<String> withinWindow = postManual("merge-key-0002",
                reportBody(EQUIPMENT_CP01_001, "overheat", "仍高温",
                        true, "2026-12-17T09:02:00+08:00", null, null),
                operatorToken, Map.of());
        assertThat(withinWindow.statusCode()).isEqualTo(200);
        Map<String, Object> withinBody = json(withinWindow);
        assertThat(((Number) withinBody.get("work_order_id")).longValue()).isEqualTo(workOrderId);
        assertThat(withinBody.get("order_no")).isEqualTo("WO-20261217-0001");
        assertThat(withinBody.get("status")).isEqualTo("pending_dispatch");
        assertThat(withinBody.get("merged")).isEqualTo(true);
        assertThat(withinBody.get("duplicate")).isEqualTo(false);
        assertThat(withinBody.get("dedup_review_status")).isEqualTo("none");
        assertThat(withinBody.get("dedup_review_reason")).isNull();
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
        assertThat(earlier.statusCode()).isEqualTo(200);
        Map<String, Object> earlierBody = json(earlier);
        assertThat(((Number) earlierBody.get("work_order_id")).longValue()).isEqualTo(workOrderId);
        assertThat(earlierBody.get("merged")).isEqualTo(true);
        assertThat(earlierBody.get("dedup_review_status")).isEqualTo("pending");
        assertThat(earlierBody.get("dedup_review_reason")).isEqualTo("over_300s");
        assertThat(downtimeRepository.downtimes().getFirst().startedAt())
                .isEqualTo(Instant.parse("2026-12-17T00:59:59Z"));

        HttpResponse<String> conflict = postManual("merge-key-0004",
                reportBody(EQUIPMENT_CP01_001, "overheat", "设备有高温，同时发现漏油",
                        false, "2026-12-17T09:00:00+08:00", null, null),
                operatorToken, Map.of());
        assertThat(conflict.statusCode()).isEqualTo(200);
        Map<String, Object> conflictBody = json(conflict);
        assertThat(((Number) conflictBody.get("work_order_id")).longValue()).isEqualTo(workOrderId);
        assertThat(conflictBody.get("merged")).isEqualTo(true);
        assertThat(conflictBody.get("dedup_review_status")).isEqualTo("pending");
        assertThat(conflictBody.get("dedup_review_reason")).isEqualTo("content_conflict");

        assertThat(intakeRepository.sourceEvents()).hasSize(4);
        assertThat(intakeRepository.sourceEvents()).allSatisfy(source ->
                assertThat(source.workOrderId()).isEqualTo(workOrderId));
        assertThat(auditRecorder.entries()).hasSize(4);
        assertThat(auditRecorder.entries().stream().map(AuditEntry::action).toList())
                .containsExactly("work_order.created", "work_order.merged",
                        "work_order.merged", "work_order.merged");
        AuditEntry over300Audit = auditRecorder.entries().get(2);
        assertThat(over300Audit.before()).containsEntry("work_order_id", workOrderId)
                .containsEntry("status", "pending_dispatch");
        assertThat(over300Audit.after())
                .containsEntry("order_no", "WO-20261217-0001")
                .containsEntry("source_type", "manual_report")
                .containsEntry("dedup_review_status", "pending")
                .containsEntry("dedup_review_reason", "over_300s");
        assertThat(over300Audit.objectId()).isEqualTo(workOrderId);
        assertThat(over300Audit.actorId()).isEqualTo(operatorId);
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
        assertThat(workOrderRepository.allOrders()).isEmpty();
        assertThat(intakeRepository.equipmentEvents()).isEmpty();
        assertThat(intakeRepository.sourceEvents()).isEmpty();
        assertThat(downtimeRepository.downtimes()).isEmpty();
        assertThat(downtimeRepository.links()).isEmpty();
        assertThat(auditRecorder.entries()).isEmpty();
        assertThat(workOrderRepository.statusHistory()).isEmpty();
        assertThat(workOrderRepository.sequenceFor("20261217")).isZero();
        assertThat(idempotencyStore.allRecords()).isEmpty();
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_CP01_001).orElseThrow().status())
                .isEqualTo("running");

        HttpResponse<String> earliestAllowed = postManual("window-key-0003",
                reportBody(EQUIPMENT_CP01_001, "overheat", "恰好最早", true,
                        "2026-12-16T01:00:00Z", null, null),
                operatorToken, Map.of());
        assertThat(earliestAllowed.statusCode()).isEqualTo(201);
        assertThat(intakeRepository.equipmentEvents().getFirst().event().occurredAt())
                .isEqualTo(Instant.parse("2026-12-16T01:00:00Z"));
        assertThat(downtimeRepository.downtimes().getFirst().startedAt())
                .isEqualTo(Instant.parse("2026-12-16T01:00:00Z"));

        HttpResponse<String> latestAllowed = postManual("window-key-0004",
                reportBody(EQUIPMENT_CP01_002, "noise", "恰好最晚", true,
                        "2026-12-17T01:05:00Z", null, null),
                operatorToken, Map.of());
        assertThat(latestAllowed.statusCode()).isEqualTo(201);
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
        assertThat(offset.statusCode()).isEqualTo(201);
        Map<String, Object> offsetBody = json(offset);
        long offsetWorkOrderId = ((Number) offsetBody.get("work_order_id")).longValue();
        assertThat(intakeRepository.sourceEvents()).anySatisfy(source -> {
            if (source.workOrderId() == offsetWorkOrderId) {
                assertThat(source.eventTime()).isEqualTo(T0);
            }
        });

        HttpResponse<String> defaultNow = postManual("window-key-0006",
                reportBody(EQUIPMENT_CP01_002, "low_pressure", "缺省时间",
                        false, null, null, null),
                technicianToken, Map.of());
        assertThat(defaultNow.statusCode()).isEqualTo(201);
        Map<String, Object> defaultBody = json(defaultNow);
        assertThat(defaultBody.get("merged")).isEqualTo(false);
        assertThat(intakeRepository.equipmentEvents())
                .extracting(event -> event.event().occurredAt())
                .contains(T0);
    }

    @Test
    void rolesScopeValidationAndIdempotencyBehavior() throws Exception {
        String validBody = reportBody(EQUIPMENT_CP01_001, "overheat", "设备高温", false, null, null, null);

        HttpResponse<String> unauthorized = postManual("auth-key-0001", validBody, null, Map.of());
        assertThat(unauthorized.statusCode()).isEqualTo(401);
        assertThat(json(unauthorized).get("code")).isEqualTo("AUTH_INVALID_CREDENTIALS");

        HttpResponse<String> forbidden = postManual("role-key-0001", validBody, storekeeperToken, Map.of());
        assertThat(forbidden.statusCode()).isEqualTo(403);
        assertThat(json(forbidden).get("code")).isEqualTo("FORBIDDEN");

        HttpResponse<String> outOfScope = postManual("scope-key-0001",
                reportBody(EQUIPMENT_CP02_001, "overheat", "跨车间", false, null, null, null),
                operatorToken, Map.of());
        assertThat(outOfScope.statusCode()).isEqualTo(404);
        assertThat(json(outOfScope).get("code")).isEqualTo("NOT_FOUND");

        HttpResponse<String> missingEquipment = postManual("scope-key-0002",
                reportBody(99999L, "overheat", "不存在设备", false, null, null, null),
                technicianToken, Map.of());
        assertThat(missingEquipment.statusCode()).isEqualTo(404);
        assertThat(json(missingEquipment).get("code")).isEqualTo("NOT_FOUND");

        HttpResponse<String> unknownFault = postManual("valid-key-0001",
                reportBody(EQUIPMENT_CP01_001, "not_exists", "未知类型", false, null, null, null),
                operatorToken, Map.of());
        assertThat(unknownFault.statusCode()).isEqualTo(400);
        assertThat(json(unknownFault).get("code")).isEqualTo("FAULT_TYPE_UNKNOWN");

        HttpResponse<String> inactiveFault = postManual("valid-key-0002",
                reportBody(EQUIPMENT_CP01_001, "inactive_type", "未启用类型", false, null, null, null),
                operatorToken, Map.of());
        assertThat(inactiveFault.statusCode()).isEqualTo(400);
        assertThat(json(inactiveFault).get("code")).isEqualTo("FAULT_TYPE_UNKNOWN");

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
        assertThat(missingKey.statusCode()).isEqualTo(400);
        assertThat(json(missingKey).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        HttpResponse<String> invalidKey = postManual("short", validBody, operatorToken, Map.of());
        assertThat(invalidKey.statusCode()).isEqualTo(400);
        assertThat(json(invalidKey).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");

        assertThat(workOrderRepository.allOrders()).isEmpty();
        assertThat(intakeRepository.equipmentEvents()).isEmpty();
        assertThat(intakeRepository.sourceEvents()).isEmpty();
        assertThat(downtimeRepository.downtimes()).isEmpty();
        assertThat(auditRecorder.entries()).isEmpty();
        assertThat(idempotencyStore.allRecords()).isEmpty();
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_CP01_001).orElseThrow().status())
                .isEqualTo("running");

        HttpResponse<String> created = postManual("idem-key-0001", validBody, operatorToken, Map.of());
        assertThat(created.statusCode()).isEqualTo(201);
        String reordered = "{\"is_downtime\":false,\"fault_type_code\":\"overheat\","
                + "\"description\":\"设备高温\",\"equipment_id\":100}";
        HttpResponse<String> replay = postManual("idem-key-0001", reordered, operatorToken, Map.of());
        assertThat(replay.statusCode()).isEqualTo(201);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(replay)).isEqualTo(json(created));
        assertThat(workOrderRepository.allOrders()).hasSize(1);
        assertThat(intakeRepository.equipmentEvents()).hasSize(1);
        assertThat(intakeRepository.sourceEvents()).hasSize(1);
        assertThat(auditRecorder.entries()).hasSize(1);
        assertThat(workOrderRepository.sequenceFor("20261217")).isEqualTo(1);

        HttpResponse<String> conflict = postManual("idem-key-0001",
                reportBody(EQUIPMENT_CP01_001, "overheat", "不同内容", false, null, null, null),
                operatorToken, Map.of());
        assertThat(conflict.statusCode()).isEqualTo(409);
        assertThat(json(conflict).get("code")).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
        assertThat(workOrderRepository.allOrders()).hasSize(1);

        HttpResponse<String> invalidUtf8Replay = postBytes(
                jsonWithInvalidUtf8Byte("{\"equipment_id\":100,\"fault_type_code\":\"overheat\","
                        + "\"description\":\"", "\"}"),
                operatorToken, "idem-key-0001", Map.of());
        assertThat(invalidUtf8Replay.statusCode()).isEqualTo(400);
        assertThat(json(invalidUtf8Replay).get("code")).isEqualTo("VALIDATION_ERROR");
        HttpResponse<String> typeErrorReplay = postManual("idem-key-0001",
                "{\"equipment_id\":{},\"fault_type_code\":\"overheat\",\"description\":\"x\"}",
                operatorToken, Map.of());
        assertThat(typeErrorReplay.statusCode()).isEqualTo(400);
        assertThat(json(typeErrorReplay).get("code")).isEqualTo("VALIDATION_ERROR");
        HttpResponse<String> coercionReplay = postManual("idem-key-0001",
                "{\"equipment_id\":\"100\",\"fault_type_code\":\"overheat\",\"description\":\"x\"}",
                operatorToken, Map.of());
        assertThat(coercionReplay.statusCode()).isEqualTo(400);
        assertThat(json(coercionReplay).get("code")).isEqualTo("VALIDATION_ERROR");
        HttpResponse<String> duplicateKeyReplay = postManual("idem-key-0001",
                "{\"equipment_id\":100,\"equipment_id\":100,\"fault_type_code\":\"overheat\","
                        + "\"description\":\"x\"}",
                operatorToken, Map.of());
        assertThat(duplicateKeyReplay.statusCode()).isEqualTo(400);
        assertThat(json(duplicateKeyReplay).get("code")).isEqualTo("VALIDATION_ERROR");
        HttpResponse<String> unknownFieldReplay = postManual("idem-key-0001",
                "{\"equipment_id\":100,\"fault_type_code\":\"overheat\",\"description\":\"x\",\"extra\":1}",
                operatorToken, Map.of());
        assertThat(unknownFieldReplay.statusCode()).isEqualTo(400);
        assertThat(json(unknownFieldReplay).get("code")).isEqualTo("VALIDATION_ERROR");
        assertThat(workOrderRepository.allOrders()).hasSize(1);
        assertThat(intakeRepository.equipmentEvents()).hasSize(1);
        assertThat(intakeRepository.sourceEvents()).hasSize(1);
        assertThat(auditRecorder.entries()).hasSize(1);

        HttpResponse<String> failed = postManual("retry-key-0001",
                reportBody(EQUIPMENT_CP01_001, "overheat", "x", false,
                        "2026-12-16T00:00:00Z", null, null),
                operatorToken, Map.of());
        assertThat(failed.statusCode()).isEqualTo(400);
        assertThat(json(failed).get("code")).isEqualTo("EVENT_TIME_OUT_OF_RANGE");
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> record.idempotencyKey().equals("retry-key-0001"));
        HttpResponse<String> retried = postManual("retry-key-0001",
                reportBody(EQUIPMENT_CP01_002, "noise", "修复后重试", false, null, null, null),
                operatorToken, Map.of());
        assertThat(retried.statusCode()).isEqualTo(201);

        HttpResponse<String> overrideDefaults = postManual("override-key-0001",
                reportBody(EQUIPMENT_CP02_001, "overheat", "维修工跨车间报修", false,
                        null, "low", "自定义标题"),
                technicianToken, Map.of());
        assertThat(overrideDefaults.statusCode()).isEqualTo(201);
        Map<String, Object> overrideBody = json(overrideDefaults);
        long overrideOrderId = ((Number) overrideBody.get("work_order_id")).longValue();
        WorkOrderRecord overrideOrder = workOrderRepository.findById(overrideOrderId).orElseThrow();
        assertThat(overrideOrder.title()).isEqualTo("自定义标题");
        assertThat(overrideOrder.priority()).isEqualTo("low");
        assertThat(overrideOrder.isDowntime()).isFalse();
        assertThat(overrideOrder.reporterId()).isEqualTo(technicianId);
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_CP02_001).orElseThrow().status())
                .isEqualTo("running");
        assertThat(downtimeRepository.downtimes())
                .noneMatch(downtime -> downtime.equipmentId() == EQUIPMENT_CP02_001);

        HttpResponse<String> supervisorReport = postManual("supervisor-key-0001",
                reportBody(EQUIPMENT_CP02_001, "noise", "主管代报修", true, null, null, null),
                supervisorToken, Map.of());
        assertThat(supervisorReport.statusCode()).isEqualTo(201);
        Map<String, Object> supervisorBody = json(supervisorReport);
        long supervisorOrderId = ((Number) supervisorBody.get("work_order_id")).longValue();
        WorkOrderRecord supervisorOrder = workOrderRepository.findById(supervisorOrderId).orElseThrow();
        assertThat(supervisorOrder.reporterId()).isEqualTo(supervisorId);
    }

    @Test
    void mediaTypeNegotiationRejectsBeforeClaimAndIdempotency() throws Exception {
        String validBody = reportBody(EQUIPMENT_CP01_001, "overheat", "媒体类型测试", false, null, null, null);

        HttpResponse<String> notAcceptable = sendRaw("POST", "/api/work-orders", validBody,
                "application/json", "application/xml", "media-key-0001", operatorToken);
        assertThat(notAcceptable.statusCode()).isEqualTo(406);
        assertErrorEnvelope(notAcceptable, "NOT_ACCEPTABLE");
        assertThat(idempotencyStore.allRecords()).isEmpty();
        assertThat(workOrderRepository.allOrders()).isEmpty();
        assertThat(auditRecorder.entries()).isEmpty();

        HttpResponse<String> invalidJsonWithXmlAccept = sendRaw("POST", "/api/work-orders", "{",
                "application/json", "application/xml", "media-key-0001", operatorToken);
        assertThat(invalidJsonWithXmlAccept.statusCode()).isEqualTo(406);
        assertErrorEnvelope(invalidJsonWithXmlAccept, "NOT_ACCEPTABLE");
        assertThat(idempotencyStore.allRecords()).isEmpty();

        HttpResponse<String> retried = sendRaw("POST", "/api/work-orders", validBody,
                "application/json", "application/json", "media-key-0001", operatorToken);
        assertThat(retried.statusCode()).isEqualTo(201);
        assertThat(retried.headers().firstValue("Idempotent-Replay")).isEmpty();
        long workOrderId = ((Number) json(retried).get("work_order_id")).longValue();
        assertThat(idempotencyStore.allRecords()).hasSize(1);

        String secondBody = reportBody(EQUIPMENT_CP01_002, "noise", "媒体类型第三次", false, null, null, null);
        HttpResponse<String> unsupported = sendRaw("POST", "/api/work-orders", secondBody,
                "application/xml", "application/json", "media-key-0002", operatorToken);
        assertThat(unsupported.statusCode()).isEqualTo(415);
        assertErrorEnvelope(unsupported, "UNSUPPORTED_MEDIA_TYPE");
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> record.idempotencyKey().equals("media-key-0002"));
        HttpResponse<String> retryAfter415 = sendRaw("POST", "/api/work-orders", secondBody,
                "application/json", "application/json", "media-key-0002", operatorToken);
        assertThat(retryAfter415.statusCode()).isEqualTo(201);
        assertThat(retryAfter415.headers().firstValue("Idempotent-Replay")).isEmpty();

        HttpResponse<String> dispatchUnsupported = sendRaw("POST",
                "/api/work-orders/" + workOrderId + "/dispatch",
                "{\"technician_id\":" + technicianId + "}",
                "application/xml", "application/json", "media-dispatch-0001", supervisorToken);
        assertThat(dispatchUnsupported.statusCode()).isEqualTo(415);
        assertErrorEnvelope(dispatchUnsupported, "UNSUPPORTED_MEDIA_TYPE");
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> record.idempotencyKey().equals("media-dispatch-0001"));
        assertThat(workOrderRepository.findById(workOrderId).orElseThrow().status())
                .isEqualTo("pending_dispatch");
        HttpResponse<String> dispatchRetry = sendRaw("POST",
                "/api/work-orders/" + workOrderId + "/dispatch",
                "{\"technician_id\":" + technicianId + "}",
                "application/json", "application/json", "media-dispatch-0001", supervisorToken);
        assertThat(dispatchRetry.statusCode()).isEqualTo(200);
        assertThat(dispatchRetry.headers().firstValue("Idempotent-Replay")).isEmpty();
        assertThat(workOrderRepository.findById(workOrderId).orElseThrow().status())
                .isEqualTo("assigned");

        HttpResponse<String> readNotAcceptable = sendRaw("GET", "/api/equipment", null,
                null, "application/xml", null, operatorToken);
        assertThat(readNotAcceptable.statusCode()).isEqualTo(406);
        assertErrorEnvelope(readNotAcceptable, "NOT_ACCEPTABLE");
        HttpResponse<String> readAccepted = sendRaw("GET", "/api/equipment", null,
                null, "application/json", null, operatorToken);
        assertThat(readAccepted.statusCode()).isEqualTo(200);

        HttpResponse<String> methodNotAllowed = sendRaw("DELETE", "/api/work-orders", null,
                null, "application/json", null, operatorToken);
        assertThat(methodNotAllowed.statusCode()).isEqualTo(405);
        assertErrorEnvelope(methodNotAllowed, "METHOD_NOT_ALLOWED");

        HttpResponse<String> unauthenticatedNotAcceptable = sendRaw("POST", "/api/work-orders", validBody,
                "application/json", "application/xml", "media-unauth-0001", null);
        assertThat(unauthenticatedNotAcceptable.statusCode()).isEqualTo(401);
        assertErrorEnvelope(unauthenticatedNotAcceptable, "AUTH_INVALID_CREDENTIALS");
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
        assertThat(duplicateHeaders.statusCode()).isEqualTo(201);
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
        assertThat(exactQZero.statusCode()).isEqualTo(406);
        assertErrorEnvelope(exactQZero, "NOT_ACCEPTABLE");
        assertThat(workOrderRepository.allOrders()).hasSize(ordersBefore);
        assertThat(intakeRepository.equipmentEvents()).hasSize(eventsBefore);
        assertThat(intakeRepository.sourceEvents()).hasSize(sourceEventsBefore);
        assertThat(auditRecorder.entries()).hasSize(auditsBefore);
        assertThat(idempotencyStore.claimCalls()).isEqualTo(claimsBefore);
        assertThat(idempotencyStore.allRecords()).noneMatch(record ->
                record.idempotencyKey().equals("media-q0-key-0001"));
        HttpResponse<String> retryAfterQZero = postWithAcceptHeaders(
                "/api/work-orders", qBody, operatorToken, "media-q0-key-0001",
                List.of("application/json"));
        assertThat(retryAfterQZero.statusCode()).isEqualTo(201);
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
        assertThat(invalidSecondHeader.statusCode()).isEqualTo(406);
        assertErrorEnvelope(invalidSecondHeader, "NOT_ACCEPTABLE");
        assertThat(workOrderRepository.allOrders()).hasSize(ordersBefore);
        assertThat(intakeRepository.equipmentEvents()).hasSize(eventsBefore);
        assertThat(intakeRepository.sourceEvents()).hasSize(sourceEventsBefore);
        assertThat(auditRecorder.entries()).hasSize(auditsBefore);
        assertThat(idempotencyStore.claimCalls()).isEqualTo(claimsBefore);
        assertThat(idempotencyStore.allRecords()).noneMatch(record ->
                record.idempotencyKey().equals("media-bad-key-0002"));
        HttpResponse<String> retryAfterInvalid = postWithAcceptHeaders(
                "/api/work-orders", invalidSecondBody, operatorToken, "media-bad-key-0002",
                List.of("application/json"));
        assertThat(retryAfterInvalid.statusCode()).isEqualTo(201);
        assertThat(retryAfterInvalid.headers().firstValue("Idempotent-Replay")).isEmpty();

        String qZeroBody = reportBody(EQUIPMENT_CP01_003, "other", "重复头精确q=0加通配符",
                false, null, null, null);
        HttpResponse<String> qZeroDuplicate = postWithAcceptHeaders(
                "/api/work-orders", qZeroBody, operatorToken, "media-q0-dup-key-0003",
                List.of("application/json;q=0", "*/*;q=1"));
        assertThat(qZeroDuplicate.statusCode()).isEqualTo(406);
        assertErrorEnvelope(qZeroDuplicate, "NOT_ACCEPTABLE");
        assertThat(idempotencyStore.allRecords()).noneMatch(record ->
                record.idempotencyKey().equals("media-q0-dup-key-0003"));
        HttpResponse<String> qZeroDuplicateRetry = postWithAcceptHeaders(
                "/api/work-orders", qZeroBody, operatorToken, "media-q0-dup-key-0003",
                List.of("application/json;q=0.5", "*/*;q=0.1"));
        assertThat(qZeroDuplicateRetry.statusCode()).isEqualTo(201);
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
            assertThat(response.statusCode()).as(acceptCase.name()).isEqualTo(406);
            assertErrorEnvelope(response, "NOT_ACCEPTABLE");
            assertThat(workOrderRepository.allOrders()).isEmpty();
            assertThat(intakeRepository.equipmentEvents()).isEmpty();
            assertThat(intakeRepository.sourceEvents()).isEmpty();
            assertThat(auditRecorder.entries()).hasSize(auditsBefore);
            assertThat(idempotencyStore.claimCalls()).as(acceptCase.name()).isEqualTo(claimsBefore);
            assertThat(idempotencyStore.allRecords()).noneMatch(record ->
                    record.idempotencyKey().equals(key));
        }
        HttpResponse<String> retried = postWithAcceptHeaders(
                "/api/work-orders", validBody, operatorToken, "accept-strict-key-1",
                List.of("application/json"));
        assertThat(retried.statusCode()).isEqualTo(201);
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
            assertThat(response.statusCode()).as(acceptCase.name()).isEqualTo(406);
            assertErrorEnvelope(response, "NOT_ACCEPTABLE");
            assertThat(workOrderRepository.allOrders()).isEmpty();
            assertThat(intakeRepository.equipmentEvents()).isEmpty();
            assertThat(intakeRepository.sourceEvents()).isEmpty();
            assertThat(downtimeRepository.downtimes()).isEmpty();
            assertThat(auditRecorder.entries()).hasSize(auditsBefore);
            assertThat(idempotencyStore.claimCalls()).as(acceptCase.name()).isEqualTo(claimsBefore);
            assertThat(idempotencyStore.allRecords()).noneMatch(record ->
                    record.idempotencyKey().equals(key));
        }
        HttpResponse<String> retried = postWithAcceptHeaders(
                "/api/work-orders", validBody, operatorToken, "accept-raw-key-1",
                List.of("application/json"));
        assertThat(retried.statusCode()).isEqualTo(201);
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
        assertThat(afterCompleted.statusCode()).isEqualTo(201);
        long newAfterCompletedId =
                ((Number) json(afterCompleted).get("work_order_id")).longValue();
        assertThat(newAfterCompletedId).isNotEqualTo(501L);
        assertThat(workOrderRepository.findById(newAfterCompletedId).orElseThrow().status())
                .isEqualTo("pending_dispatch");

        HttpResponse<String> afterCancelled = postManual("c08-key-0001",
                reportBody(EQUIPMENT_CP01_002, "noise", "取消后再次报修", false, null, null, null),
                operatorToken, Map.of());
        assertThat(afterCancelled.statusCode()).isEqualTo(201);
        long newAfterCancelledId =
                ((Number) json(afterCancelled).get("work_order_id")).longValue();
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
        assertThat(first.statusCode()).isEqualTo(201);
        assertThat(json(first).get("order_no")).isEqualTo("WO-20261218-0001");
        assertThat(workOrderRepository.sequenceFor("20261218")).isEqualTo(1);
        assertThat(workOrderRepository.sequenceFor("20261217")).isZero();

        HttpResponse<String> second = postManual("date-key-0002",
                reportBody(EQUIPMENT_CP01_002, "noise", "跨日第二条", false, null, null, null),
                freshOperatorToken, Map.of());
        assertThat(second.statusCode()).isEqualTo(201);
        assertThat(json(second).get("order_no")).isEqualTo("WO-20261218-0002");
        assertThat(intakeRepository.equipmentEvents()).allSatisfy(event ->
                assertThat(event.event().occurredAt()).isEqualTo(Instant.parse("2026-12-17T16:30:00Z")));
    }

    private void assertOutOfRange(HttpResponse<String> response) {
        assertThat(response.statusCode()).isEqualTo(400);
        Map<String, Object> body = json(response);
        assertThat(body.get("code")).isEqualTo("EVENT_TIME_OUT_OF_RANGE");
        assertTraceEnvelope(response, body);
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

    private EquipmentRecord equipment(long id, String assetCode, String name, String workshop, String criticality) {
        return new EquipmentRecord(
                id, assetCode, name, "air_compressor", workshop, "动力站房", criticality,
                "running", LocalDate.of(2024, 1, 15), T0, T0);
    }

    private String token(long userId, String username, Role role, String workshop) {
        return jwtTokenService.issue(userId, username, role.code(), workshop).value();
    }

    private HttpResponse<String> postManual(String idempotencyKey, String body, String bearerToken,
                                            Map<String, String> headers) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + "/api/work-orders"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (idempotencyKey != null) {
            builder.header("Idempotency-Key", idempotencyKey);
        }
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        headers.forEach(builder::header);
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postWithAcceptHeaders(String path, String body, String bearerToken,
                                                       String idempotencyKey, List<String> accepts)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        builder.header("Idempotency-Key", idempotencyKey);
        builder.header("Authorization", "Bearer " + bearerToken);
        for (String accept : accepts) {
            builder.header("Accept", accept);
        }
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> sendRaw(String method, String path, String body,
                                         String contentType, String accept,
                                         String idempotencyKey, String bearerToken) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
        if (contentType != null) {
            builder.header("Content-Type", contentType);
        }
        if (accept != null) {
            builder.header("Accept", accept);
        }
        if (idempotencyKey != null) {
            builder.header("Idempotency-Key", idempotencyKey);
        }
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        builder.method(method, body == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body));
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

    private HttpResponse<String> postBytes(byte[] body, String bearerToken,
                                          String idempotencyKey, Map<String, String> headers) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + "/api/work-orders"))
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

    @SuppressWarnings("unchecked")
    private Map<String, Object> json(HttpResponse<String> response) {
        return jsonMapper.readValue(response.body(), Map.class);
    }

    private void assertTraceEnvelope(HttpResponse<String> response, Map<String, Object> body) {
        String traceId = response.headers().firstValue(TraceIdFilter.TRACE_ID_HEADER).orElseThrow();
        assertThat(traceId).matches("[A-Za-z0-9_-]{8,64}");
        assertThat(body.get("trace_id")).isEqualTo(traceId);
        assertThat(body.get("details")).isInstanceOf(Map.class);
        assertThat((String) body.get("message")).isNotBlank();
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
