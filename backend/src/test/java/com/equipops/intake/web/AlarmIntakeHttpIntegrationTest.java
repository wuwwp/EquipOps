package com.equipops.intake.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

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
import com.equipops.intake.AlarmRateLimiter;
import com.equipops.intake.IntakeRepository.SourceEventRecord;
import com.equipops.intake.IntakeRepository.SourceEventView;
import com.equipops.shared.audit.AuditEntry;
import com.equipops.shared.canonical.HashService;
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
                "JWT_SECRET=test-alarm-jwt-secret-at-least-32-bytes-long",
                "ALARM_API_KEY=test-current-alarm-key",
                "ALARM_API_KEY_PREVIOUS=test-previous-alarm-key"
        })
@Import(AlarmIntakeHttpIntegrationTest.TestConfig.class)
class AlarmIntakeHttpIntegrationTest {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");
    private static final String CURRENT_KEY = "test-current-alarm-key";
    private static final String PREVIOUS_KEY = "test-previous-alarm-key";
    private static final String V07_PAYLOAD_HASH =
            "86bc1391b5b55b507616a9d527e8ccb2958a64c1d0531fa01e568c0d88baa655";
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
    private AlarmRateLimiter alarmRateLimiter;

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
        alarmRateLimiter.clear();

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
    }

    @Test
    void alarmKeyRotationAuditRateLimitAndNaturalSourceEventIdempotency() throws Exception {
        String v07Body = v07AlarmBody("00000000-0000-4000-8000-000000000101");

        HttpResponse<String> missing = postAlarm(null, v07Body, Map.of());
        assertThat(missing.statusCode()).isEqualTo(401);
        assertThat(json(missing).get("code")).isEqualTo("AUTH_INVALID_CREDENTIALS");
        assertTraceEnvelope(missing, json(missing));
        assertThat(auditRecorder.entries()).hasSize(1);
        AuditEntry missingAudit = auditRecorder.entries().getFirst();
        assertThat(missingAudit.action()).isEqualTo("alarm.auth_failed");
        assertThat(missingAudit.objectType()).isEqualTo("integration");
        assertThat(missingAudit.objectId()).isNull();
        assertThat(missingAudit.actorId()).isNull();
        assertThat(missingAudit.actorRole()).isNull();
        assertThat(missingAudit.after()).containsEntry("reason", "missing_key");

        HttpResponse<String> wrong = postAlarm("wrong-alarm-key", v07Body, Map.of());
        assertThat(wrong.statusCode()).isEqualTo(401);
        assertThat(json(wrong).get("code")).isEqualTo("AUTH_INVALID_CREDENTIALS");
        assertThat(auditRecorder.entries()).hasSize(2);
        assertThat(auditRecorder.entries().get(1).after()).containsEntry("reason", "invalid_key");
        assertNoSecretsInAudits();

        HttpResponse<String> created = postAlarm(CURRENT_KEY, v07Body,
                Map.of("X-Trace-Id", "trace-alarm-0001"));
        assertThat(created.statusCode()).isEqualTo(201);
        Map<String, Object> createdBody = json(created);
        assertThat(createdBody.keySet()).containsExactlyInAnyOrder(
                "work_order_id", "order_no", "status", "source_event_id",
                "merged", "duplicate", "dedup_review_status", "dedup_review_reason");
        long workOrderId = ((Number) createdBody.get("work_order_id")).longValue();
        assertThat(createdBody.get("order_no")).isEqualTo("WO-20261217-0001");
        assertThat(createdBody.get("status")).isEqualTo("pending_dispatch");
        assertThat(createdBody.get("source_event_id")).isEqualTo("00000000-0000-4000-8000-000000000101");
        assertThat(createdBody.get("merged")).isEqualTo(false);
        assertThat(createdBody.get("duplicate")).isEqualTo(false);
        assertThat(createdBody.get("dedup_review_status")).isEqualTo("none");
        assertThat(createdBody.get("dedup_review_reason")).isNull();

        WorkOrderRecord workOrder = workOrderRepository.findById(workOrderId).orElseThrow();
        assertThat(workOrder.sourceType()).isEqualTo("alarm");
        assertThat(workOrder.faultTypeCode()).isEqualTo("overheat");
        assertThat(workOrder.sourceFaultCode()).isEqualTo("E057");
        assertThat(workOrder.priority()).isEqualTo("urgent");
        assertThat(workOrder.title()).isEqualTo("CP-01-001 排气温度高告警");
        assertThat(workOrder.description()).isNull();
        assertThat(workOrder.isDowntime()).isTrue();
        assertThat(workOrder.reporterId()).isNull();
        assertThat(workOrder.createdAt()).isEqualTo(T0);
        assertThat(workOrderRepository.statusHistory()).containsExactly(
                new InMemoryWorkOrderRepository.StatusHistoryEntry(
                        workOrderId, "pending_dispatch", null, T0));

        InMemoryIntakeRepository.StoredEquipmentEvent event = intakeRepository.equipmentEvents().getFirst();
        assertThat(event.event().sourceType()).isEqualTo("alarm");
        assertThat(event.event().eventType()).isEqualTo("alarm");
        assertThat(event.event().sourceEventId()).isEqualTo("00000000-0000-4000-8000-000000000101");
        assertThat(event.event().occurredAt()).isEqualTo(T0);
        assertThat(event.event().payloadHash()).isEqualTo(V07_PAYLOAD_HASH);
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = jsonMapper.readValue(event.event().payloadJson(), Map.class);
        assertThat(payload.keySet()).containsExactlyInAnyOrder(
                "equipment_code", "occurred_at", "alarm_code", "fault_type_code",
                "raw_fault_text", "temperature_c", "vibration_mm_s", "current_a", "is_downtime");
        assertThat(payload.get("equipment_code")).isEqualTo("CP-01-001");
        assertThat(payload.get("occurred_at")).isEqualTo("2026-12-17T09:00:00+08:00");
        assertThat(payload.get("alarm_code")).isEqualTo("E057");
        assertThat(payload.get("fault_type_code")).isEqualTo("overheat");
        assertThat(payload.get("raw_fault_text")).isEqualTo("排气温度高");
        assertThat(((Number) payload.get("temperature_c")).doubleValue()).isEqualTo(105.5);
        assertThat(((Number) payload.get("vibration_mm_s")).doubleValue()).isEqualTo(3.25);
        assertThat(((Number) payload.get("current_a")).doubleValue()).isEqualTo(18.0);
        assertThat(payload.get("is_downtime")).isEqualTo(true);

        SourceEventRecord sourceEvent = intakeRepository
                .findSourceEvent("alarm", "00000000-0000-4000-8000-000000000101").orElseThrow();
        assertThat(sourceEvent.workOrderId()).isEqualTo(workOrderId);
        assertThat(sourceEvent.eventType()).isEqualTo("alarm");
        assertThat(sourceEvent.eventTime()).isEqualTo(T0);
        assertThat(sourceEvent.payloadHash()).isEqualTo(V07_PAYLOAD_HASH);
        assertThat(sourceEvent.dedupReviewStatus()).isEqualTo("none");
        assertThat(sourceEvent.dedupReviewReason()).isNull();
        assertThat(downtimeRepository.downtimes()).hasSize(1);
        assertThat(downtimeRepository.links()).hasSize(1);
        assertThat(downtimeRepository.links().getFirst().relationType()).isEqualTo("primary");
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_CP01_001).orElseThrow().status())
                .isEqualTo("down");

        assertThat(auditRecorder.entries()).hasSize(3);
        AuditEntry createdAudit = auditRecorder.entries().get(2);
        assertThat(createdAudit.action()).isEqualTo("work_order.created");
        assertThat(createdAudit.actorId()).isNull();
        assertThat(createdAudit.actorRole()).isNull();
        assertThat(createdAudit.traceId()).isEqualTo("trace-alarm-0001");
        assertThat(createdAudit.after())
                .containsEntry("order_no", "WO-20261217-0001")
                .containsEntry("source_type", "alarm")
                .containsEntry("reporter_id", null)
                .containsEntry("fault_type_code", "overheat")
                .containsEntry("priority", "urgent")
                .containsEntry("is_downtime", true)
                .containsEntry("downtime_role", "primary");

        HttpResponse<String> invalidUtf8Alarm = postAlarmBytes(CURRENT_KEY,
                jsonWithInvalidUtf8Byte("{\"equipment_code\":\"CP-01-001\","
                        + "\"source_event_id\":\"00000000-0000-4000-8000-000000000199\","
                        + "\"occurred_at\":\"2026-12-17T09:00:00+08:00\","
                        + "\"alarm_code\":\"E057\",\"raw_fault_text\":\"", "\"}"),
                Map.of());
        assertThat(invalidUtf8Alarm.statusCode()).isEqualTo(400);
        assertThat(json(invalidUtf8Alarm).get("code")).isEqualTo("VALIDATION_ERROR");
        assertThat(workOrderRepository.allOrders()).hasSize(1);
        assertThat(intakeRepository.sourceEvents()).hasSize(1);
        assertThat(auditRecorder.entries()).hasSize(3);

        HttpResponse<String> duplicate = postAlarm(PREVIOUS_KEY, v07Body, Map.of());
        assertThat(duplicate.statusCode()).isEqualTo(200);
        Map<String, Object> duplicateBody = json(duplicate);
        assertThat(((Number) duplicateBody.get("work_order_id")).longValue()).isEqualTo(workOrderId);
        assertThat(duplicateBody.get("order_no")).isEqualTo("WO-20261217-0001");
        assertThat(duplicateBody.get("source_event_id")).isEqualTo("00000000-0000-4000-8000-000000000101");
        assertThat(duplicateBody.get("duplicate")).isEqualTo(true);
        assertThat(duplicateBody.get("merged")).isEqualTo(false);
        assertThat(workOrderRepository.allOrders()).hasSize(1);
        assertThat(intakeRepository.equipmentEvents()).hasSize(1);
        assertThat(intakeRepository.sourceEvents()).hasSize(1);
        assertThat(auditRecorder.entries()).hasSize(3);

        String conflictingBody = v07Body.replace("\"temperature_c\":\"105.5\"",
                "\"temperature_c\":\"106.0\"");
        HttpResponse<String> conflict = postAlarm(CURRENT_KEY, conflictingBody, Map.of());
        assertThat(conflict.statusCode()).isEqualTo(409);
        assertThat(json(conflict).get("code")).isEqualTo("SOURCE_EVENT_CONFLICT");
        assertThat(workOrderRepository.allOrders()).hasSize(1);
        assertThat(intakeRepository.equipmentEvents()).hasSize(1);
        assertThat(intakeRepository.sourceEvents()).hasSize(1);
        assertThat(auditRecorder.entries()).hasSize(3);

        int auditsBeforeRateLimit = auditRecorder.entries().size();
        for (int attempt = 1; attempt <= AlarmRateLimiter.MAX_FAILURES; attempt++) {
            HttpResponse<String> rejected = postAlarm("wrong-alarm-key", v07Body, Map.of());
            assertThat(rejected.statusCode()).isEqualTo(401);
            assertThat(json(rejected).get("code")).isEqualTo("AUTH_INVALID_CREDENTIALS");
        }
        HttpResponse<String> rateLimited = postAlarm("wrong-alarm-key", v07Body, Map.of());
        assertThat(rateLimited.statusCode()).isEqualTo(429);
        assertThat(rateLimited.headers().firstValue("Retry-After")).contains("60");
        Map<String, Object> rateLimitedBody = json(rateLimited);
        assertThat(rateLimitedBody.get("code")).isEqualTo("AUTH_RATE_LIMITED");
        assertTraceEnvelope(rateLimited, rateLimitedBody);
        assertThat(auditRecorder.entries()).hasSize(auditsBeforeRateLimit + 11);
        assertThat(auditRecorder.entries().getLast().after()).containsEntry("reason", "rate_limited");
        assertNoSecretsInAudits();

        clock.advance(Duration.ofSeconds(60));
        HttpResponse<String> afterWindow = postAlarm("wrong-alarm-key", v07Body, Map.of());
        assertThat(afterWindow.statusCode()).isEqualTo(401);
        assertThat(json(afterWindow).get("code")).isEqualTo("AUTH_INVALID_CREDENTIALS");
    }

    @Test
    void alarmFaultTypeResolutionValidationAndWindowHaveNoSideEffects() throws Exception {
        Map<String, String> validHeaders = Map.of("X-Alarm-Key", CURRENT_KEY);

        HttpResponse<String> aliasByCode = postAlarm(CURRENT_KEY,
                alarmBody("CP-01-002", "00000000-0000-4000-8000-000000000201",
                        "2026-12-17T09:00:00+08:00", null, "E021", null,
                        null, null, null, false, null, null),
                validHeaders);
        assertThat(aliasByCode.statusCode()).isEqualTo(201);
        Map<String, Object> aliasCodeBody = json(aliasByCode);
        long firstOrderId = ((Number) aliasCodeBody.get("work_order_id")).longValue();
        WorkOrderRecord firstOrder = workOrderRepository.findById(firstOrderId).orElseThrow();
        assertThat(firstOrder.faultTypeCode()).isEqualTo("low_pressure");
        assertThat(firstOrder.sourceFaultCode()).isEqualTo("E021");
        assertThat(firstOrder.priority()).isEqualTo("high");
        assertThat(firstOrder.title()).isEqualTo("CP-01-002 排气压力低告警");
        assertThat(firstOrder.description()).isNull();
        assertThat(firstOrder.isDowntime()).isFalse();
        assertThat(downtimeRepository.downtimes()).isEmpty();
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_CP01_002).orElseThrow().status())
                .isEqualTo("running");

        HttpResponse<String> aliasByText = postAlarm(CURRENT_KEY,
                alarmBody("CP-01-002", "00000000-0000-4000-8000-000000000202",
                        "2026-12-17T09:00:00+08:00", null, "ZZZ999", "设备出现异响",
                        null, null, null, false, null, null),
                validHeaders);
        assertThat(aliasByText.statusCode()).isEqualTo(201);
        long secondOrderId = ((Number) json(aliasByText).get("work_order_id")).longValue();
        WorkOrderRecord secondOrder = workOrderRepository.findById(secondOrderId).orElseThrow();
        assertThat(secondOrder.faultTypeCode()).isEqualTo("noise");
        assertThat(secondOrder.sourceFaultCode()).isEqualTo("ZZZ999");
        assertThat(secondOrder.priority()).isEqualTo("medium");
        assertThat(secondOrder.title()).isEqualTo("CP-01-002 异常噪声告警");

        HttpResponse<String> overridden = postAlarm(CURRENT_KEY,
                alarmBody("CP-01-003", "00000000-0000-4000-8000-000000000203",
                        "2026-12-17T09:00:00+08:00", "overheat", "E057", "排气温度高",
                        "105.50", null, null, true, "low", "自定义告警标题"),
                validHeaders);
        assertThat(overridden.statusCode()).isEqualTo(201);
        long thirdOrderId = ((Number) json(overridden).get("work_order_id")).longValue();
        WorkOrderRecord thirdOrder = workOrderRepository.findById(thirdOrderId).orElseThrow();
        assertThat(thirdOrder.faultTypeCode()).isEqualTo("overheat");
        assertThat(thirdOrder.sourceFaultCode()).isEqualTo("E057");
        assertThat(thirdOrder.priority()).isEqualTo("low");
        assertThat(thirdOrder.title()).isEqualTo("自定义告警标题");
        assertThat(thirdOrder.isDowntime()).isTrue();
        assertThat(downtimeRepository.downtimes()).hasSize(1);
        assertThat(downtimeRepository.links().getFirst().relationType()).isEqualTo("primary");
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_CP01_003).orElseThrow().status())
                .isEqualTo("down");

        int ordersBeforeInvalid = workOrderRepository.allOrders().size();
        int eventsBeforeInvalid = intakeRepository.equipmentEvents().size();
        int sourceEventsBeforeInvalid = intakeRepository.sourceEvents().size();
        int downtimesBeforeInvalid = downtimeRepository.downtimes().size();
        int linksBeforeInvalid = downtimeRepository.links().size();
        int auditsBeforeInvalid = auditRecorder.entries().size();

        HttpResponse<String> ambiguous = postAlarm(CURRENT_KEY,
                alarmBody("CP-02-001", "00000000-0000-4000-8000-000000000291",
                        "2026-12-17T09:00:00+08:00", null, "E999", "设备高温并漏油",
                        null, null, null, false, null, null),
                validHeaders);
        assertThat(ambiguous.statusCode()).isEqualTo(400);
        Map<String, Object> ambiguousBody = json(ambiguous);
        assertThat(ambiguousBody.get("code")).isEqualTo("FAULT_TYPE_AMBIGUOUS");
        @SuppressWarnings("unchecked")
        Map<String, Object> ambiguousDetails = (Map<String, Object>) ambiguousBody.get("details");
        assertThat(ambiguousDetails).containsKey("candidates");
        assertThat(((List<?>) ambiguousDetails.get("candidates")).stream()
                .map(String::valueOf).toList())
                .containsExactlyInAnyOrder("overheat", "oil_leak");
        assertTraceEnvelope(ambiguous, ambiguousBody);

        List<InvalidAlarmCase> invalidCases = List.of(
                new InvalidAlarmCase(alarmBody("CP-02-001", "00000000-0000-4000-8000-000000000292",
                        "2026-12-17T09:00:00+08:00", null, "E999", "完全无法判断的故障描述",
                        null, null, null, false, null, null), 400, "FAULT_TYPE_UNKNOWN"),
                new InvalidAlarmCase(alarmBody("CP-02-001", "00000000-0000-4000-8000-000000000293",
                        "2026-12-17T09:00:00+08:00", "not_exists", "E999", "未知显式类型",
                        null, null, null, false, null, null), 400, "FAULT_TYPE_UNKNOWN"),
                new InvalidAlarmCase(alarmBody("CP-02-001", "00000000-0000-4000-8000-000000000294",
                        "2026-12-16T00:59:59Z", "overheat", "E057", "过早",
                        null, null, null, false, null, null), 400, "EVENT_TIME_OUT_OF_RANGE"),
                new InvalidAlarmCase(alarmBody("CP-02-001", "00000000-0000-4000-8000-000000000295",
                        "2026-12-17T01:05:01Z", "overheat", "E057", "过晚",
                        null, null, null, false, null, null), 400, "EVENT_TIME_OUT_OF_RANGE"),
                new InvalidAlarmCase(alarmBody("CP-02-001", "00000000-0000-4000-8000-000000000296",
                        "2026-12-17T09:00:00", "overheat", "E057", "无偏移",
                        null, null, null, false, null, null), 400, "VALIDATION_ERROR"),
                new InvalidAlarmCase(alarmBody("CP-02-001", "00000000-0000-4000-8000-000000000297",
                        null, "overheat", "E057", "缺时间",
                        null, null, null, false, null, null), 400, "VALIDATION_ERROR"),
                new InvalidAlarmCase(alarmBody(null, "00000000-0000-4000-8000-000000000298",
                        "2026-12-17T09:00:00+08:00", "overheat", "E057", "缺设备",
                        null, null, null, false, null, null), 400, "VALIDATION_ERROR"),
                new InvalidAlarmCase(alarmBody("CP-02-001", null,
                        "2026-12-17T09:00:00+08:00", "overheat", "E057", "缺来源ID",
                        null, null, null, false, null, null), 400, "VALIDATION_ERROR"),
                new InvalidAlarmCase(alarmBody("CP-02-001", "not-a-uuid",
                        "2026-12-17T09:00:00+08:00", "overheat", "E057", "坏来源ID",
                        null, null, null, false, null, null), 400, "VALIDATION_ERROR"),
                new InvalidAlarmCase(alarmBody("CP-02-001", "00000000-0000-4000-8000-000000000299",
                        "2026-12-17T09:00:00+08:00", "overheat", "E057", "精度超限",
                        "1.234", null, null, false, null, null), 400, "VALIDATION_ERROR"),
                new InvalidAlarmCase(alarmBody("CP-02-001", "00000000-0000-4000-8000-00000000029a",
                        "2026-12-17T09:00:00+08:00", "overheat", "E057", "过度文本".repeat(126),
                        null, null, null, false, null, null), 400, "VALIDATION_ERROR"),
                new InvalidAlarmCase(alarmBody("CP-02-001", "00000000-0000-4000-8000-00000000029b",
                        "2026-12-17T09:00:00+08:00", "overheat", "E057", "标题过长",
                        null, null, null, false, null, "t".repeat(256)), 400, "VALIDATION_ERROR"),
                new InvalidAlarmCase(alarmBody("CP-02-001", "00000000-0000-4000-8000-00000000029c",
                        "2026-12-17T09:00:00+08:00", "overheat", "E057", "优先级非法",
                        null, null, null, false, "critical", null), 400, "VALIDATION_ERROR"),
                new InvalidAlarmCase(alarmBody("NO-SUCH-EQUIPMENT", "00000000-0000-4000-8000-00000000029d",
                        "2026-12-17T09:00:00+08:00", "overheat", "E057", "不存在设备",
                        null, null, null, false, null, null), 404, "NOT_FOUND"));
        for (InvalidAlarmCase invalid : invalidCases) {
            HttpResponse<String> response = postAlarm(CURRENT_KEY, invalid.body(), validHeaders);
            assertThat(response.statusCode()).as(invalid.code()).isEqualTo(invalid.expectedStatus());
            assertThat(json(response).get("code")).as(invalid.code()).isEqualTo(invalid.code());
            assertTraceEnvelope(response, json(response));
        }

        HttpResponse<String> numericDecimal = postAlarm(CURRENT_KEY,
                "{\"equipment_code\":\"CP-02-001\",\"source_event_id\":\"00000000-0000-4000-8000-00000000029e\","
                        + "\"occurred_at\":\"2026-12-17T09:00:00+08:00\",\"fault_type_code\":\"overheat\","
                        + "\"temperature_c\":105.5}", validHeaders);
        assertThat(numericDecimal.statusCode()).isEqualTo(400);
        assertThat(json(numericDecimal).get("code")).isEqualTo("VALIDATION_ERROR");

        HttpResponse<String> unknownField = postAlarm(CURRENT_KEY,
                alarmBody("CP-02-001", "00000000-0000-4000-8000-00000000029f",
                        "2026-12-17T09:00:00+08:00", "overheat", "E057", "未知字段",
                        null, null, null, false, null, null).replaceFirst("}$", ",\"extra\":true}"),
                validHeaders);
        assertThat(unknownField.statusCode()).isEqualTo(400);
        assertThat(json(unknownField).get("code")).isEqualTo("VALIDATION_ERROR");

        assertThat(workOrderRepository.allOrders()).hasSize(ordersBeforeInvalid);
        assertThat(intakeRepository.equipmentEvents()).hasSize(eventsBeforeInvalid);
        assertThat(intakeRepository.sourceEvents()).hasSize(sourceEventsBeforeInvalid);
        assertThat(downtimeRepository.downtimes()).hasSize(downtimesBeforeInvalid);
        assertThat(downtimeRepository.links()).hasSize(linksBeforeInvalid);
        assertThat(auditRecorder.entries()).hasSize(auditsBeforeInvalid);
    }

    @Test
    void simulatedAlarmRequiresSupervisorUsesIdempotencyAndMergesIntoOpenOrder() throws Exception {
        String body = simulatedBody("2026-12-17T09:00:00+08:00", "E057", "105.5");

        assertThat(postJson("/api/equipment/100/simulated-alarms", body,
                Map.of("Idempotency-Key", "sim-auth-key-0001"), null).statusCode()).isEqualTo(401);
        for (String forbiddenToken : List.of(operatorToken, technicianToken, storekeeperToken)) {
            HttpResponse<String> forbidden = postJson("/api/equipment/100/simulated-alarms", body,
                    Map.of("Idempotency-Key", "sim-role-key-0001"), forbiddenToken);
            assertThat(forbidden.statusCode()).isEqualTo(403);
            assertThat(json(forbidden).get("code")).isEqualTo("FORBIDDEN");
        }
        assertThat(workOrderRepository.allOrders()).isEmpty();
        assertThat(intakeRepository.equipmentEvents()).isEmpty();
        assertThat(auditRecorder.entries()).isEmpty();

        HttpResponse<String> missingKey = postJson("/api/equipment/100/simulated-alarms", body,
                Map.of(), supervisorToken);
        assertThat(missingKey.statusCode()).isEqualTo(400);
        assertThat(json(missingKey).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");

        HttpResponse<String> created = postJson("/api/equipment/100/simulated-alarms", body,
                Map.of("Idempotency-Key", "sim-key-0001"), supervisorToken);
        assertThat(created.statusCode()).isEqualTo(201);
        assertThat(created.headers().firstValue("Idempotent-Replay")).isEmpty();
        Map<String, Object> createdBody = json(created);
        long workOrderId = ((Number) createdBody.get("work_order_id")).longValue();
        String sourceEventId = (String) createdBody.get("source_event_id");
        assertThat(UUID.fromString(sourceEventId).toString()).isEqualTo(sourceEventId);
        assertThat(createdBody.get("order_no")).isEqualTo("WO-20261217-0001");
        assertThat(createdBody.get("status")).isEqualTo("pending_dispatch");
        assertThat(createdBody.get("merged")).isEqualTo(false);
        assertThat(createdBody.get("duplicate")).isEqualTo(false);
        assertThat(createdBody.get("dedup_review_status")).isEqualTo("none");

        WorkOrderRecord order = workOrderRepository.findById(workOrderId).orElseThrow();
        assertThat(order.sourceType()).isEqualTo("alarm");
        assertThat(order.faultTypeCode()).isEqualTo("overheat");
        assertThat(order.sourceFaultCode()).isEqualTo("E057");
        assertThat(order.reporterId()).isNull();
        assertThat(order.priority()).isEqualTo("urgent");
        assertThat(order.title()).isEqualTo("CP-01-001 排气温度高告警");
        assertThat(order.description()).isNull();
        assertThat(order.isDowntime()).isFalse();
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_CP01_001).orElseThrow().status())
                .isEqualTo("running");
        assertThat(downtimeRepository.downtimes()).isEmpty();

        var event = intakeRepository.equipmentEvents().getFirst().event();
        assertThat(event.sourceType()).isEqualTo("alarm");
        assertThat(event.eventType()).isEqualTo("alarm");
        assertThat(event.sourceEventId()).isEqualTo(sourceEventId);
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = jsonMapper.readValue(event.payloadJson(), Map.class);
        assertThat(payload.keySet()).containsExactlyInAnyOrder(
                "equipment_code", "occurred_at", "alarm_code", "temperature_c", "is_downtime");
        assertThat(payload.get("equipment_code")).isEqualTo("CP-01-001");
        assertThat(payload.get("occurred_at")).isEqualTo("2026-12-17T09:00:00+08:00");
        assertThat(payload.get("alarm_code")).isEqualTo("E057");
        assertThat(((Number) payload.get("temperature_c")).doubleValue()).isEqualTo(105.5);
        assertThat(payload.get("is_downtime")).isEqualTo(false);
        assertThat(intakeRepository.sourceEvents().getFirst().sourceType()).isEqualTo("alarm");
        assertThat(intakeRepository.sourceEvents().getFirst().eventType()).isEqualTo("alarm");
        assertThat(auditRecorder.entries()).hasSize(1);
        AuditEntry createdAudit = auditRecorder.entries().getFirst();
        assertThat(createdAudit.action()).isEqualTo("work_order.created");
        assertThat(createdAudit.actorId()).isEqualTo(supervisorId);
        assertThat(createdAudit.actorRole()).isEqualTo("supervisor");
        assertThat(createdAudit.after()).containsEntry("reporter_id", null)
                .containsEntry("source_type", "alarm");

        String reordered = "{\"temperature_c\":\"105.5\",\"alarm_code\":\"E057\","
                + "\"occurred_at\":\"2026-12-17T09:00:00+08:00\"}";
        HttpResponse<String> replay = postJson("/api/equipment/100/simulated-alarms", reordered,
                Map.of("Idempotency-Key", "sim-key-0001"), supervisorToken);
        assertThat(replay.statusCode()).isEqualTo(201);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(replay)).isEqualTo(createdBody);
        assertThat(workOrderRepository.allOrders()).hasSize(1);
        assertThat(intakeRepository.equipmentEvents()).hasSize(1);
        assertThat(intakeRepository.sourceEvents()).hasSize(1);
        assertThat(auditRecorder.entries()).hasSize(1);

        HttpResponse<String> conflict = postJson("/api/equipment/100/simulated-alarms",
                simulatedBody("2026-12-17T09:00:00+08:00", "E057", "106.0"),
                Map.of("Idempotency-Key", "sim-key-0001"), supervisorToken);
        assertThat(conflict.statusCode()).isEqualTo(409);
        assertThat(json(conflict).get("code")).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
        HttpResponse<String> invalidUtf8Simulated = postJsonBytes(
                "/api/equipment/100/simulated-alarms",
                jsonWithInvalidUtf8Byte("{\"occurred_at\":\"2026-12-17T09:00:00+08:00\","
                        + "\"alarm_code\":\"E057\",\"title\":\"", "\"}"),
                Map.of("Idempotency-Key", "sim-key-0001"), supervisorToken);
        assertThat(invalidUtf8Simulated.statusCode()).isEqualTo(400);
        assertThat(json(invalidUtf8Simulated).get("code")).isEqualTo("VALIDATION_ERROR");
        HttpResponse<String> typeErrorSimulated = postJson(
                "/api/equipment/100/simulated-alarms",
                "{\"occurred_at\":123,\"alarm_code\":\"E057\"}",
                Map.of("Idempotency-Key", "sim-key-0001"), supervisorToken);
        assertThat(typeErrorSimulated.statusCode()).isEqualTo(400);
        assertThat(json(typeErrorSimulated).get("code")).isEqualTo("VALIDATION_ERROR");
        assertThat(workOrderRepository.allOrders()).hasSize(1);
        assertThat(intakeRepository.equipmentEvents()).hasSize(1);
        assertThat(auditRecorder.entries()).hasSize(1);

        HttpResponse<String> merged = postJson("/api/equipment/100/simulated-alarms", body,
                Map.of("Idempotency-Key", "sim-key-0002"), supervisorToken);
        assertThat(merged.statusCode()).isEqualTo(201);
        Map<String, Object> mergedBody = json(merged);
        assertThat(((Number) mergedBody.get("work_order_id")).longValue()).isEqualTo(workOrderId);
        assertThat(mergedBody.get("order_no")).isEqualTo("WO-20261217-0001");
        assertThat(mergedBody.get("merged")).isEqualTo(true);
        assertThat(mergedBody.get("source_event_id")).isNotEqualTo(sourceEventId);
        assertThat(mergedBody.get("dedup_review_status")).isEqualTo("none");
        assertThat(workOrderRepository.allOrders()).hasSize(1);
        assertThat(intakeRepository.equipmentEvents()).hasSize(2);
        assertThat(intakeRepository.sourceEvents()).hasSize(2);
        assertThat(auditRecorder.entries()).hasSize(2);
        assertThat(auditRecorder.entries().get(1).action()).isEqualTo("work_order.merged");
        assertThat(workOrderRepository.sequenceFor("20261217")).isEqualTo(1);

        String outOfRange = simulatedBody("2026-12-16T00:00:00Z", "E057", "105.5");
        HttpResponse<String> failed = postJson("/api/equipment/200/simulated-alarms", outOfRange,
                Map.of("Idempotency-Key", "sim-retry-0001"), supervisorToken);
        assertThat(failed.statusCode()).isEqualTo(400);
        assertThat(json(failed).get("code")).isEqualTo("EVENT_TIME_OUT_OF_RANGE");
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> record.idempotencyKey().equals("sim-retry-0001"));
        HttpResponse<String> retried = postJson("/api/equipment/200/simulated-alarms",
                simulatedBody("2026-12-17T09:00:00+08:00", "E034", null),
                Map.of("Idempotency-Key", "sim-retry-0001"), supervisorToken);
        assertThat(retried.statusCode()).isEqualTo(201);
        assertThat(json(retried).get("merged")).isEqualTo(false);
        assertThat(json(retried).get("order_no")).isEqualTo("WO-20261217-0002");
        WorkOrderRecord secondOrder = workOrderRepository.findById(
                ((Number) json(retried).get("work_order_id")).longValue()).orElseThrow();
        assertThat(secondOrder.faultTypeCode()).isEqualTo("noise");
        assertThat(secondOrder.sourceFaultCode()).isEqualTo("E034");

        HttpResponse<String> unknownEquipment = postJson("/api/equipment/999/simulated-alarms", body,
                Map.of("Idempotency-Key", "sim-missing-0001"), supervisorToken);
        assertThat(unknownEquipment.statusCode()).isEqualTo(404);
        assertThat(json(unknownEquipment).get("code")).isEqualTo("NOT_FOUND");
        assertThat(postJson("/api/equipment/0/simulated-alarms", body,
                Map.of("Idempotency-Key", "sim-zero-0001"), supervisorToken).statusCode()).isEqualTo(400);
        assertThat(postJson("/api/equipment/not-a-number/simulated-alarms", body,
                Map.of("Idempotency-Key", "sim-bad-path-0001"), supervisorToken).statusCode()).isEqualTo(400);
        HttpResponse<String> withSourceId = postJson("/api/equipment/100/simulated-alarms",
                body.replaceFirst("}$", ",\"source_event_id\":\"00000000-0000-4000-8000-000000000999\"}"),
                Map.of("Idempotency-Key", "sim-extra-0001"), supervisorToken);
        assertThat(withSourceId.statusCode()).isEqualTo(400);
        assertThat(json(withSourceId).get("code")).isEqualTo("VALIDATION_ERROR");
    }

    @Test
    void alarmDuplicateKeysStrictTypesAndMediaTypesRejectedWithoutPersistence() throws Exception {
        int ordersBefore = workOrderRepository.allOrders().size();
        int eventsBefore = intakeRepository.equipmentEvents().size();
        int sourceEventsBefore = intakeRepository.sourceEvents().size();
        int auditsBefore = auditRecorder.entries().size();
        String body = alarmBody("CP-01-001", "00000000-0000-4000-8000-000000000701",
                "2026-12-17T09:00:00+08:00", "overheat", "E057", "正常高温",
                "105.5", null, null, false, null, null);

        HttpResponse<String> duplicateAlarmCode = postAlarm(CURRENT_KEY,
                "{\"equipment_code\":\"CP-01-001\","
                        + "\"source_event_id\":\"00000000-0000-4000-8000-000000000702\","
                        + "\"occurred_at\":\"2026-12-17T09:00:00+08:00\","
                        + "\"alarm_code\":\"E057\",\"alarm_code\":\"E057\"}",
                Map.of());
        assertThat(duplicateAlarmCode.statusCode()).isEqualTo(400);
        assertThat(json(duplicateAlarmCode).get("code")).isEqualTo("VALIDATION_ERROR");

        HttpResponse<String> duplicateSourceEventIdInvalidThenValid = postAlarm(CURRENT_KEY,
                "{\"equipment_code\":\"CP-01-001\","
                        + "\"source_event_id\":\"not-a-uuid\","
                        + "\"source_event_id\":\"00000000-0000-4000-8000-000000000703\","
                        + "\"occurred_at\":\"2026-12-17T09:00:00+08:00\","
                        + "\"fault_type_code\":\"overheat\",\"alarm_code\":\"E057\"}",
                Map.of());
        assertThat(duplicateSourceEventIdInvalidThenValid.statusCode()).isEqualTo(400);
        assertThat(json(duplicateSourceEventIdInvalidThenValid).get("code")).isEqualTo("VALIDATION_ERROR");
        assertThat(intakeRepository.findSourceEvent("alarm", "00000000-0000-4000-8000-000000000703"))
                .isEmpty();

        for (String coercion : List.of(
                "{\"equipment_code\":\"CP-01-001\","
                        + "\"source_event_id\":\"00000000-0000-4000-8000-000000000704\","
                        + "\"occurred_at\":\"2026-12-17T09:00:00+08:00\",\"alarm_code\":123}",
                "{\"equipment_code\":\"CP-01-001\","
                        + "\"source_event_id\":\"00000000-0000-4000-8000-000000000705\","
                        + "\"occurred_at\":\"2026-12-17T09:00:00+08:00\",\"is_downtime\":\"true\"}",
                "{\"equipment_code\":\"CP-01-001\","
                        + "\"source_event_id\":\"00000000-0000-4000-8000-000000000706\","
                        + "\"occurred_at\":\"2026-12-17T09:00:00+08:00\",\"temperature_c\":105.5}")) {
            HttpResponse<String> response = postAlarm(CURRENT_KEY, coercion, Map.of());
            assertThat(response.statusCode()).as(coercion).isEqualTo(400);
            assertThat(json(response).get("code")).isEqualTo("VALIDATION_ERROR");
        }

        HttpResponse<String> notAcceptable = sendRaw("POST", "/api/integrations/alarms", body,
                "application/json", "application/xml", Map.of("X-Alarm-Key", CURRENT_KEY));
        assertThat(notAcceptable.statusCode()).isEqualTo(406);
        assertErrorEnvelope(notAcceptable, "NOT_ACCEPTABLE");
        HttpResponse<String> unsupported = sendRaw("POST", "/api/integrations/alarms", body,
                "application/xml", "application/json", Map.of("X-Alarm-Key", CURRENT_KEY));
        assertThat(unsupported.statusCode()).isEqualTo(415);
        assertErrorEnvelope(unsupported, "UNSUPPORTED_MEDIA_TYPE");

        HttpResponse<String> missingEquipment = postAlarm(CURRENT_KEY,
                alarmBody("NO-SUCH-EQUIPMENT", "00000000-0000-4000-8000-000000000707",
                        "2026-12-17T09:00:00+08:00", "overheat", "E057", "正常高温",
                        "105.5", null, null, false, null, null),
                Map.of());
        assertThat(missingEquipment.statusCode()).isEqualTo(404);
        assertErrorEnvelope(missingEquipment, "NOT_FOUND");

        assertThat(workOrderRepository.allOrders()).hasSize(ordersBefore);
        assertThat(intakeRepository.equipmentEvents()).hasSize(eventsBefore);
        assertThat(intakeRepository.sourceEvents()).hasSize(sourceEventsBefore);
        assertThat(auditRecorder.entries()).hasSize(auditsBefore);
    }

    @Test
    void simulatedAlarmMediaTypesAndPreClaimStaticValidationWithReusedKey() throws Exception {
        String body = simulatedBody("2026-12-17T09:00:00+08:00", "E057", "105.5");

        HttpResponse<String> notAcceptable = sendRaw("POST", "/api/equipment/100/simulated-alarms",
                body, "application/json", "application/xml",
                Map.of("Idempotency-Key", "sim-media-0001", "Authorization", "Bearer " + supervisorToken));
        assertThat(notAcceptable.statusCode()).isEqualTo(406);
        assertErrorEnvelope(notAcceptable, "NOT_ACCEPTABLE");
        assertThat(idempotencyStore.allRecords()).isEmpty();
        assertThat(workOrderRepository.allOrders()).isEmpty();
        assertThat(intakeRepository.equipmentEvents()).isEmpty();

        HttpResponse<String> retried = sendRaw("POST", "/api/equipment/100/simulated-alarms",
                body, "application/json", "application/json",
                Map.of("Idempotency-Key", "sim-media-0001", "Authorization", "Bearer " + supervisorToken));
        assertThat(retried.statusCode()).isEqualTo(201);
        assertThat(retried.headers().firstValue("Idempotent-Replay")).isEmpty();
        long workOrderId = ((Number) json(retried).get("work_order_id")).longValue();

        HttpResponse<String> unsupported = sendRaw("POST", "/api/equipment/100/simulated-alarms",
                body, "application/xml", "application/json",
                Map.of("Idempotency-Key", "sim-media-0002", "Authorization", "Bearer " + supervisorToken));
        assertThat(unsupported.statusCode()).isEqualTo(415);
        assertErrorEnvelope(unsupported, "UNSUPPORTED_MEDIA_TYPE");
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> record.idempotencyKey().equals("sim-media-0002"));
        HttpResponse<String> retryAfter415 = sendRaw("POST", "/api/equipment/100/simulated-alarms",
                body, "application/json", "application/json",
                Map.of("Idempotency-Key", "sim-media-0002", "Authorization", "Bearer " + supervisorToken));
        assertThat(retryAfter415.statusCode()).isEqualTo(201);
        assertThat(retryAfter415.headers().firstValue("Idempotent-Replay")).isEmpty();

        int eventsAfterSuccess = intakeRepository.equipmentEvents().size();
        int sourceEventsAfterSuccess = intakeRepository.sourceEvents().size();

        for (String path : List.of("/api/equipment/0/simulated-alarms",
                "/api/equipment/-1/simulated-alarms")) {
            HttpResponse<String> invalidPath = sendRaw("POST", path, body,
                    "application/json", "application/json",
                    Map.of("Idempotency-Key", "sim-media-0001",
                            "Authorization", "Bearer " + supervisorToken));
            assertThat(invalidPath.statusCode()).as(path).isEqualTo(400);
            assertThat(json(invalidPath).get("code")).isEqualTo("VALIDATION_ERROR");
        }
        HttpResponse<String> invalidTemperature = sendRaw("POST", "/api/equipment/100/simulated-alarms",
                "{\"occurred_at\":\"2026-12-17T09:00:00+08:00\",\"alarm_code\":\"E057\","
                        + "\"temperature_c\":\"1.234\"}",
                "application/json", "application/json",
                Map.of("Idempotency-Key", "sim-media-0001", "Authorization", "Bearer " + supervisorToken));
        assertThat(invalidTemperature.statusCode()).isEqualTo(400);
        assertThat(json(invalidTemperature).get("code")).isEqualTo("VALIDATION_ERROR");
        HttpResponse<String> duplicateKey = sendRaw("POST", "/api/equipment/100/simulated-alarms",
                "{\"occurred_at\":\"2026-12-17T09:00:00+08:00\","
                        + "\"occurred_at\":\"2026-12-17T09:00:00+08:00\",\"alarm_code\":\"E057\"}",
                "application/json", "application/json",
                Map.of("Idempotency-Key", "sim-media-0001", "Authorization", "Bearer " + supervisorToken));
        assertThat(duplicateKey.statusCode()).isEqualTo(400);
        assertThat(json(duplicateKey).get("code")).isEqualTo("VALIDATION_ERROR");
        HttpResponse<String> newKeyInvalidTemperature = sendRaw("POST", "/api/equipment/100/simulated-alarms",
                "{\"occurred_at\":\"2026-12-17T09:00:00+08:00\",\"alarm_code\":\"E057\","
                        + "\"temperature_c\":\"1.234\"}",
                "application/json", "application/json",
                Map.of("Idempotency-Key", "sim-preclaim-temp",
                        "Authorization", "Bearer " + supervisorToken));
        assertThat(newKeyInvalidTemperature.statusCode()).isEqualTo(400);
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> record.idempotencyKey().equals("sim-preclaim-temp"));
        assertThat(intakeRepository.equipmentEvents()).hasSize(eventsAfterSuccess);
        assertThat(intakeRepository.sourceEvents()).hasSize(sourceEventsAfterSuccess);
        assertThat(workOrderRepository.findById(workOrderId).orElseThrow().status())
                .isEqualTo("pending_dispatch");
    }

    @Test
    void sourceEventQueueAndDedupReviewSemanticsIncludingResolvedSeparate() throws Exception {
        String orderUrl = "/api/work-orders";

        // 1) alarm creates the work order
        assertThat(postAlarm(CURRENT_KEY,
                alarmBody("CP-01-001", "00000000-0000-4000-8000-000000000101",
                        "2026-12-17T09:00:00+08:00", null, "E057", "正常高温",
                        "105.5", null, null, true, null, null),
                Map.of("X-Alarm-Key", CURRENT_KEY)).statusCode()).isEqualTo(201);
        WorkOrderRecord workOrder = workOrderRepository.allOrders().getFirst();
        long workOrderId = workOrder.id();

        // 2) earlier event -> over_300s pending
        assertThat(postAlarm(CURRENT_KEY,
                alarmBody("CP-01-001", "00000000-0000-4000-8000-000000000102",
                        "2026-12-17T08:59:59+08:00", null, "E057", "早于建单",
                        "105.5", null, null, false, null, null),
                Map.of("X-Alarm-Key", CURRENT_KEY)).statusCode()).isEqualTo(200);
        // 3) explicit overheat + leaking text -> content_conflict pending
        assertThat(postAlarm(CURRENT_KEY,
                alarmBody("CP-01-001", "00000000-0000-4000-8000-000000000103",
                        "2026-12-17T09:00:00+08:00", "overheat", "E057", "同时发现漏油",
                        "105.5", null, null, false, null, null),
                Map.of("X-Alarm-Key", CURRENT_KEY)).statusCode()).isEqualTo(200);
        // 4) normal alarm merge -> none
        assertThat(postAlarm(CURRENT_KEY,
                alarmBody("CP-01-001", "00000000-0000-4000-8000-000000000104",
                        "2026-12-17T09:00:00+08:00", null, "E057", "正常高温",
                        "105.5", null, null, false, null, null),
                Map.of("X-Alarm-Key", CURRENT_KEY)).statusCode()).isEqualTo(200);
        // 5) manual report content conflict -> pending with manual_report source type
        HttpResponse<String> manual = postJson(orderUrl,
                "{\"equipment_id\":100,\"fault_type_code\":\"overheat\",\"description\":\"漏油现象\"}",
                Map.of("Idempotency-Key", "manual-review-0001"), operatorToken);
        assertThat(manual.statusCode()).isEqualTo(200);
        assertThat(json(manual).get("dedup_review_reason")).isEqualTo("content_conflict");

        assertThat(workOrderRepository.allOrders()).hasSize(1);
        assertThat(intakeRepository.sourceEvents()).hasSize(5);
        long rowOver300 = sourceEventId("alarm", "00000000-0000-4000-8000-000000000102");
        long rowConflict = sourceEventId("alarm", "00000000-0000-4000-8000-000000000103");
        long rowManual = sourceEventId("manual_report", UUID.fromString(
                json(manual).get("source_event_id").toString()).toString());
        long rowNormal = sourceEventId("alarm", "00000000-0000-4000-8000-000000000101");

        HttpResponse<String> pending = get("/api/source-events", supervisorToken);
        assertThat(pending.statusCode()).isEqualTo(200);
        Map<String, Object> pendingBody = json(pending);
        assertThat(pendingBody.keySet()).containsExactlyInAnyOrder("items", "page", "size", "total");
        assertThat(((Number) pendingBody.get("page")).intValue()).isEqualTo(1);
        assertThat(((Number) pendingBody.get("size")).intValue()).isEqualTo(20);
        assertThat(((Number) pendingBody.get("total")).intValue()).isEqualTo(3);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> pendingItems = (List<Map<String, Object>>) pendingBody.get("items");
        assertThat(pendingItems).hasSize(3);
        assertThat(pendingItems).allSatisfy(item -> assertThat(item.keySet()).containsExactlyInAnyOrder(
                "event_row_id", "work_order_id", "source_type", "source_event_id", "event_type",
                "event_time", "source_fault_code", "raw_fault_text", "dedup_review_status",
                "dedup_review_reason", "reviewed_by", "reviewed_at", "review_comment"));
        Map<String, Object> conflictItem = pendingItems.stream()
                .filter(item -> ((Number) item.get("event_row_id")).longValue() == rowConflict)
                .findFirst().orElseThrow();
        assertThat(((Number) conflictItem.get("work_order_id")).longValue()).isEqualTo(workOrderId);
        assertThat(conflictItem.get("source_type")).isEqualTo("alarm");
        assertThat(conflictItem.get("source_event_id")).isEqualTo("00000000-0000-4000-8000-000000000103");
        assertThat(conflictItem.get("event_type")).isEqualTo("alarm");
        assertThat(conflictItem.get("event_time")).isEqualTo("2026-12-17T01:00:00Z");
        assertThat(conflictItem.get("source_fault_code")).isEqualTo("E057");
        assertThat(conflictItem.get("raw_fault_text")).isEqualTo("同时发现漏油");
        assertThat(conflictItem.get("dedup_review_status")).isEqualTo("pending");
        assertThat(conflictItem.get("dedup_review_reason")).isEqualTo("content_conflict");
        assertThat(conflictItem.get("reviewed_by")).isNull();
        assertThat(conflictItem.get("reviewed_at")).isNull();
        assertThat(conflictItem.get("review_comment")).isNull();
        Map<String, Object> manualItem = pendingItems.stream()
                .filter(item -> ((Number) item.get("event_row_id")).longValue() == rowManual)
                .findFirst().orElseThrow();
        assertThat(manualItem.get("source_type")).isEqualTo("manual_report");
        assertThat(manualItem.get("event_type")).isEqualTo("report");
        assertThat(manualItem.get("source_fault_code")).isNull();
        assertThat(manualItem.get("raw_fault_text")).isEqualTo("漏油现象");
        assertThat(manualItem.get("dedup_review_reason")).isEqualTo("content_conflict");

        HttpResponse<String> noneList = get("/api/source-events?dedup_review_status=none",
                supervisorToken);
        assertThat(noneList.statusCode()).isEqualTo(200);
        assertThat(((Number) json(noneList).get("total")).intValue()).isEqualTo(2);
        HttpResponse<String> mergedList = get("/api/source-events?dedup_review_status=resolved_merged",
                supervisorToken);
        assertThat(mergedList.statusCode()).isEqualTo(200);
        assertThat(((Number) json(mergedList).get("total")).intValue()).isZero();
        HttpResponse<String> pageTwo = get("/api/source-events?dedup_review_status=pending&page=2&size=1",
                supervisorToken);
        assertThat(pageTwo.statusCode()).isEqualTo(200);
        assertThat(((Number) json(pageTwo).get("page")).intValue()).isEqualTo(2);
        assertThat(((Number) json(pageTwo).get("size")).intValue()).isEqualTo(1);
        assertThat(((Number) json(pageTwo).get("total")).intValue()).isEqualTo(3);
        assertThat((List<?>) json(pageTwo).get("items")).hasSize(1);

        for (String invalidQuery : List.of(
                "dedup_review_status=bogus", "dedup_review_status=", "page=0&dedup_review_status=pending",
                "size=0&dedup_review_status=pending", "size=101&dedup_review_status=pending",
                "page=abc&dedup_review_status=pending")) {
            HttpResponse<String> invalid = get("/api/source-events?" + invalidQuery, supervisorToken);
            assertThat(invalid.statusCode()).as(invalidQuery).isEqualTo(400);
            assertThat(json(invalid).get("code")).isEqualTo("VALIDATION_ERROR");
        }
        for (String forbiddenToken : List.of(operatorToken, technicianToken, storekeeperToken)) {
            assertThat(get("/api/source-events", forbiddenToken).statusCode()).isEqualTo(403);
        }
        assertThat(get("/api/source-events", null).statusCode()).isEqualTo(401);

        String reviewPath = "/api/source-events/" + rowConflict + "/dedup-review";
        for (String forbiddenToken : List.of(operatorToken, technicianToken, storekeeperToken)) {
            assertThat(postJson(reviewPath,
                    "{\"decision\":\"resolved_merged\",\"comment\":\"确认并入\"}",
                    Map.of("Idempotency-Key", "review-role-0001"), forbiddenToken).statusCode())
                    .isEqualTo(403);
        }
        assertThat(postJson(reviewPath,
                "{\"decision\":\"resolved_merged\",\"comment\":\"确认并入\"}",
                Map.of("Idempotency-Key", "review-unauth-0001"), null).statusCode()).isEqualTo(401);
        HttpResponse<String> reviewMissingKey = postJson(reviewPath,
                "{\"decision\":\"resolved_merged\",\"comment\":\"确认并入\"}", Map.of(), supervisorToken);
        assertThat(reviewMissingKey.statusCode()).isEqualTo(400);
        assertThat(json(reviewMissingKey).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");

        HttpResponse<String> missingRow = postJson("/api/source-events/9999/dedup-review",
                "{\"decision\":\"resolved_merged\",\"comment\":\"确认并入\"}",
                Map.of("Idempotency-Key", "review-missing-0001"), supervisorToken);
        assertThat(missingRow.statusCode()).isEqualTo(404);
        assertThat(json(missingRow).get("code")).isEqualTo("NOT_FOUND");
        HttpResponse<String> zeroRow = postJson("/api/source-events/0/dedup-review",
                "{\"decision\":\"resolved_merged\",\"comment\":\"确认并入\"}",
                Map.of("Idempotency-Key", "review-zero-0001"), supervisorToken);
        assertThat(zeroRow.statusCode()).isEqualTo(400);
        assertThat(json(zeroRow).get("code")).isEqualTo("VALIDATION_ERROR");
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> record.idempotencyKey().equals("review-zero-0001"));
        HttpResponse<String> badPath = postJson("/api/source-events/abc/dedup-review",
                "{\"decision\":\"resolved_merged\",\"comment\":\"确认并入\"}",
                Map.of("Idempotency-Key", "review-path-0001"), supervisorToken);
        assertThat(badPath.statusCode()).isEqualTo(400);
        assertThat(json(badPath).get("code")).isEqualTo("VALIDATION_ERROR");

        HttpResponse<String> nonPending = postJson("/api/source-events/" + rowNormal + "/dedup-review",
                "{\"decision\":\"resolved_merged\",\"comment\":\"确认并入\"}",
                Map.of("Idempotency-Key", "review-normal-0001"), supervisorToken);
        assertThat(nonPending.statusCode()).isEqualTo(409);
        assertThat(json(nonPending).get("code")).isEqualTo("INVALID_TRANSITION");

        List<String> invalidReviewBodies = List.of(
                "{}",
                "{\"decision\":\"resolved_merged\"}",
                "{\"decision\":\"resolved_merged\",\"comment\":\"\"}",
                "{\"decision\":\"resolved_merged\",\"comment\":\"   \"}",
                "{\"decision\":\"resolved_merged\",\"comment\":\"" + "x".repeat(501) + "\"}",
                "{\"decision\":\"bogus\",\"comment\":\"确认并入\"}",
                "{\"decision\":\"resolved_merged\",\"comment\":\"确认并入\",\"extra\":true}",
                "{\"decision\":\"resolved_merged\",\"decision\":\"resolved_separate\",\"comment\":\"x\"}",
                "{");
        for (String body : invalidReviewBodies) {
            HttpResponse<String> invalid = postJson(reviewPath, body,
                    Map.of("Idempotency-Key", "review-invalid-0001"), supervisorToken);
            assertThat(invalid.statusCode()).as(body).isEqualTo(400);
            assertThat(json(invalid).get("code")).isEqualTo("VALIDATION_ERROR");
        }
        assertThat(intakeRepository.findSourceEvent("alarm", "00000000-0000-4000-8000-000000000103")
                .orElseThrow().dedupReviewStatus()).isEqualTo("pending");
        assertThat(auditRecorder.entries().stream()
                .filter(entry -> entry.action().equals("work_order.dedup_reviewed"))).isEmpty();

        HttpResponse<String> reviewed = postJson(reviewPath,
                "{\"decision\":\"resolved_merged\",\"comment\":\"确认并入\"}",
                Map.of("Idempotency-Key", "review-key-0001"), supervisorToken);
        assertThat(reviewed.statusCode()).isEqualTo(200);
        Map<String, Object> reviewedBody = json(reviewed);
        assertThat(reviewedBody.keySet()).containsExactlyInAnyOrder(
                "event_row_id", "work_order_id", "dedup_review_status",
                "reviewed_by", "reviewed_at", "review_comment");
        assertThat(((Number) reviewedBody.get("event_row_id")).longValue()).isEqualTo(rowConflict);
        assertThat(((Number) reviewedBody.get("work_order_id")).longValue()).isEqualTo(workOrderId);
        assertThat(reviewedBody.get("dedup_review_status")).isEqualTo("resolved_merged");
        assertThat(((Number) reviewedBody.get("reviewed_by")).longValue()).isEqualTo(supervisorId);
        assertThat(reviewedBody.get("reviewed_at")).isEqualTo("2026-12-17T01:00:00Z");
        assertThat(reviewedBody.get("review_comment")).isEqualTo("确认并入");

        SourceEventView reviewedView = intakeRepository.findSourceEvents("resolved_merged", 1, 20)
                .items().getFirst();
        assertThat(reviewedView.eventRowId()).isEqualTo(rowConflict);
        assertThat(reviewedView.reviewedBy()).isEqualTo(supervisorId);
        assertThat(reviewedView.reviewedAt()).isEqualTo(T0);
        assertThat(reviewedView.reviewComment()).isEqualTo("确认并入");
        assertThat(workOrderRepository.allOrders()).hasSize(1);
        assertThat(intakeRepository.sourceEvents()).hasSize(5);
        List<AuditEntry> reviewAudits = auditRecorder.entries().stream()
                .filter(entry -> entry.action().equals("work_order.dedup_reviewed")).toList();
        assertThat(reviewAudits).hasSize(1);
        AuditEntry reviewAudit = reviewAudits.getFirst();
        assertThat(reviewAudit.objectType()).isEqualTo("work_order");
        assertThat(reviewAudit.objectId()).isEqualTo(workOrderId);
        assertThat(reviewAudit.actorId()).isEqualTo(supervisorId);
        assertThat(reviewAudit.actorRole()).isEqualTo("supervisor");
        assertThat(reviewAudit.before()).containsEntry("dedup_review_status", "pending");
        assertThat(reviewAudit.after())
                .containsEntry("dedup_review_status", "resolved_merged")
                .containsEntry("review_comment", "确认并入");

        HttpResponse<String> replay = postJson(reviewPath,
                "{\"comment\":\"确认并入\",\"decision\":\"resolved_merged\"}",
                Map.of("Idempotency-Key", "review-key-0001"), supervisorToken);
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(replay)).isEqualTo(reviewedBody);
        assertThat(auditRecorder.entries().stream()
                .filter(entry -> entry.action().equals("work_order.dedup_reviewed"))).hasSize(1);

        HttpResponse<String> sameKeyDifferent = postJson(reviewPath,
                "{\"decision\":\"resolved_separate\",\"comment\":\"不同意见\"}",
                Map.of("Idempotency-Key", "review-key-0001"), supervisorToken);
        assertThat(sameKeyDifferent.statusCode()).isEqualTo(409);
        assertThat(json(sameKeyDifferent).get("code")).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
        HttpResponse<String> invalidUtf8Review = postJsonBytes(reviewPath,
                jsonWithInvalidUtf8Byte("{\"decision\":\"resolved_merged\",\"comment\":\"", "\"}"),
                Map.of("Idempotency-Key", "review-key-0001"), supervisorToken);
        assertThat(invalidUtf8Review.statusCode()).isEqualTo(400);
        assertThat(json(invalidUtf8Review).get("code")).isEqualTo("VALIDATION_ERROR");
        HttpResponse<String> typeErrorReview = postJson(reviewPath,
                "{\"decision\":123,\"comment\":\"确认并入\"}",
                Map.of("Idempotency-Key", "review-key-0001"), supervisorToken);
        assertThat(typeErrorReview.statusCode()).isEqualTo(400);
        assertThat(json(typeErrorReview).get("code")).isEqualTo("VALIDATION_ERROR");
        assertThat(intakeRepository.findSourceEvent("alarm", "00000000-0000-4000-8000-000000000103")
                .orElseThrow().dedupReviewStatus()).isEqualTo("resolved_merged");
        assertThat(auditRecorder.entries().stream()
                .filter(entry -> entry.action().equals("work_order.dedup_reviewed"))).hasSize(1);

        HttpResponse<String> zeroRowReusedKey = postJson("/api/source-events/0/dedup-review",
                "{\"decision\":\"resolved_merged\",\"comment\":\"确认并入\"}",
                Map.of("Idempotency-Key", "review-key-0001"), supervisorToken);
        assertThat(zeroRowReusedKey.statusCode()).isEqualTo(400);
        assertThat(json(zeroRowReusedKey).get("code")).isEqualTo("VALIDATION_ERROR");

        HttpResponse<String> secondReview = postJson(reviewPath,
                "{\"decision\":\"resolved_merged\",\"comment\":\"再次裁决\"}",
                Map.of("Idempotency-Key", "review-key-0002"), supervisorToken);
        assertThat(secondReview.statusCode()).isEqualTo(409);
        assertThat(json(secondReview).get("code")).isEqualTo("INVALID_TRANSITION");

        HttpResponse<String> separate = postJson("/api/source-events/" + rowOver300 + "/dedup-review",
                "{\"decision\":\"resolved_separate\",\"comment\":\"不是重复故障\"}",
                Map.of("Idempotency-Key", "review-key-0003"), supervisorToken);
        assertThat(separate.statusCode()).isEqualTo(200);
        Map<String, Object> separateBody = json(separate);
        assertThat(separateBody.get("dedup_review_status")).isEqualTo("resolved_separate");
        assertThat(separateBody.get("review_comment")).isEqualTo("不是重复故障");
        assertThat(intakeRepository.findSourceEvent("alarm", "00000000-0000-4000-8000-000000000102")
                .orElseThrow().workOrderId()).isEqualTo(workOrderId);
        assertThat(workOrderRepository.allOrders()).hasSize(1);
        assertThat(workOrderRepository.findById(workOrderId).orElseThrow().status())
                .isEqualTo("pending_dispatch");
        assertThat(intakeRepository.sourceEvents()).hasSize(5);
        assertThat(auditRecorder.entries().stream()
                .filter(entry -> entry.action().equals("work_order.dedup_reviewed"))).hasSize(2);

        HttpResponse<String> remainingPending = get("/api/source-events", supervisorToken);
        assertThat(((Number) json(remainingPending).get("total")).intValue()).isEqualTo(1);
        HttpResponse<String> resolvedMerged = get(
                "/api/source-events?dedup_review_status=resolved_merged", supervisorToken);
        assertThat(((Number) json(resolvedMerged).get("total")).intValue()).isEqualTo(1);
        HttpResponse<String> resolvedSeparate = get(
                "/api/source-events?dedup_review_status=resolved_separate", supervisorToken);
        assertThat(((Number) json(resolvedSeparate).get("total")).intValue()).isEqualTo(1);
    }

    @Test
    void e2e04TwoAlarmSourceEventsWithinWindowShareSingleOpenWorkOrder() throws Exception {
        String firstBody = alarmBody("CP-01-001", "00000000-0000-4000-8000-000000000301",
                "2026-12-17T09:00:00+08:00", null, "E057", "排气温度高",
                "105.5", null, null, true, null, null);
        String secondBody = alarmBody("CP-01-001", "00000000-0000-4000-8000-000000000302",
                "2026-12-17T09:02:00+08:00", null, "E057", "排气温度高",
                "106.0", null, null, true, null, null);

        HttpResponse<String> first = postAlarm(CURRENT_KEY, firstBody, Map.of());
        assertThat(first.statusCode()).isEqualTo(201);
        Map<String, Object> firstResult = json(first);
        long workOrderId = ((Number) firstResult.get("work_order_id")).longValue();
        assertThat(firstResult.get("order_no")).isEqualTo("WO-20261217-0001");
        assertThat(firstResult.get("status")).isEqualTo("pending_dispatch");
        assertThat(firstResult.get("merged")).isEqualTo(false);
        assertThat(firstResult.get("duplicate")).isEqualTo(false);
        assertThat(firstResult.get("dedup_review_status")).isEqualTo("none");

        HttpResponse<String> second = postAlarm(CURRENT_KEY, secondBody, Map.of());
        assertThat(second.statusCode()).isEqualTo(200);
        Map<String, Object> secondResult = json(second);
        assertThat(((Number) secondResult.get("work_order_id")).longValue()).isEqualTo(workOrderId);
        assertThat(secondResult.get("order_no")).isEqualTo("WO-20261217-0001");
        assertThat(secondResult.get("merged")).isEqualTo(true);
        assertThat(secondResult.get("duplicate")).isEqualTo(false);
        assertThat(secondResult.get("dedup_review_status")).isEqualTo("none");
        assertThat(secondResult.get("dedup_review_reason")).isNull();

        assertThat(workOrderRepository.allOrders()).hasSize(1);
        assertThat(intakeRepository.equipmentEvents()).hasSize(2);
        assertThat(intakeRepository.sourceEvents()).hasSize(2);
        assertThat(intakeRepository.sourceEvents()).allSatisfy(event -> {
            assertThat(event.workOrderId()).isEqualTo(workOrderId);
            assertThat(event.dedupReviewStatus()).isEqualTo("none");
            assertThat(event.dedupReviewReason()).isNull();
        });
        assertThat(downtimeRepository.downtimes()).hasSize(1);
        assertThat(downtimeRepository.links()).hasSize(1);
        assertThat(downtimeRepository.links().getFirst().relationType()).isEqualTo("primary");
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_CP01_001).orElseThrow().status())
                .isEqualTo("down");
        assertThat(workOrderRepository.statusHistory()).hasSize(1);
        assertThat(workOrderRepository.sequenceFor("20261217")).isEqualTo(1);
        assertThat(auditRecorder.entries()).extracting(AuditEntry::action)
                .containsExactly("work_order.created", "work_order.merged");
        assertThat(auditRecorder.entries().get(1).after())
                .containsEntry("order_no", "WO-20261217-0001")
                .containsEntry("source_event_id", "00000000-0000-4000-8000-000000000302")
                .containsEntry("dedup_review_status", "none");
    }

    private long sourceEventId(String sourceType, String sourceEventId) {
        return intakeRepository.findSourceEvent(sourceType, sourceEventId).orElseThrow().id();
    }

    private String v07AlarmBody(String sourceEventId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("equipment_code", "CP-01-001");
        body.put("source_event_id", sourceEventId);
        body.put("occurred_at", "2026-12-17T09:00:00+08:00");
        body.put("alarm_code", "E057");
        body.put("fault_type_code", "overheat");
        body.put("raw_fault_text", "排气温度高");
        body.put("temperature_c", "105.5");
        body.put("vibration_mm_s", "3.25");
        body.put("current_a", "18.0");
        body.put("is_downtime", true);
        return jsonMapper.writeValueAsString(body);
    }

    private String alarmBody(String equipmentCode, String sourceEventId, String occurredAt,
                             String faultTypeCode, String alarmCode, String rawFaultText,
                             String temperatureC, String vibrationMmS, String currentA,
                             boolean isDowntime, String priority, String title) {
        Map<String, Object> body = new LinkedHashMap<>();
        if (equipmentCode != null) {
            body.put("equipment_code", equipmentCode);
        }
        if (sourceEventId != null) {
            body.put("source_event_id", sourceEventId);
        }
        if (occurredAt != null) {
            body.put("occurred_at", occurredAt);
        }
        if (alarmCode != null) {
            body.put("alarm_code", alarmCode);
        }
        if (faultTypeCode != null) {
            body.put("fault_type_code", faultTypeCode);
        }
        if (rawFaultText != null) {
            body.put("raw_fault_text", rawFaultText);
        }
        if (temperatureC != null) {
            body.put("temperature_c", temperatureC);
        }
        if (vibrationMmS != null) {
            body.put("vibration_mm_s", vibrationMmS);
        }
        if (currentA != null) {
            body.put("current_a", currentA);
        }
        body.put("is_downtime", isDowntime);
        if (priority != null) {
            body.put("priority", priority);
        }
        if (title != null) {
            body.put("title", title);
        }
        return jsonMapper.writeValueAsString(body);
    }

    private String simulatedBody(String occurredAt, String alarmCode, String temperatureC) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("occurred_at", occurredAt);
        if (alarmCode != null) {
            body.put("alarm_code", alarmCode);
        }
        if (temperatureC != null) {
            body.put("temperature_c", temperatureC);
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

    private HttpResponse<String> postAlarm(String alarmKey, String body, Map<String, String> headers)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + "/api/integrations/alarms"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (alarmKey != null && !headers.containsKey("X-Alarm-Key")) {
            builder.header("X-Alarm-Key", alarmKey);
        }
        headers.forEach(builder::header);
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postAlarmBytes(String alarmKey, byte[] body, Map<String, String> headers)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + "/api/integrations/alarms"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        if (alarmKey != null && !headers.containsKey("X-Alarm-Key")) {
            builder.header("X-Alarm-Key", alarmKey);
        }
        headers.forEach(builder::header);
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postJsonBytes(String path, byte[] body, Map<String, String> headers,
                                               String bearerToken) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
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

    private HttpResponse<String> sendRaw(String method, String path, String body,
                                         String contentType, String accept,
                                         Map<String, String> headers) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
        if (contentType != null) {
            builder.header("Content-Type", contentType);
        }
        if (accept != null) {
            builder.header("Accept", accept);
        }
        headers.forEach(builder::header);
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

    private HttpResponse<String> postJson(String path, String body, Map<String, String> headers,
                                          String bearerToken) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        headers.forEach(builder::header);
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String path, String bearerToken) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET();
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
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

    private void assertNoSecretsInAudits() {
        for (AuditEntry entry : auditRecorder.entries()) {
            String text = String.valueOf(entry.after()) + String.valueOf(entry.before());
            assertThat(text)
                    .doesNotContain(CURRENT_KEY)
                    .doesNotContain(PREVIOUS_KEY)
                    .doesNotContain("wrong-alarm-key")
                    .doesNotContain("test-alarm-jwt-secret");
        }
    }

    private record InvalidAlarmCase(String body, int expectedStatus, String code) {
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
