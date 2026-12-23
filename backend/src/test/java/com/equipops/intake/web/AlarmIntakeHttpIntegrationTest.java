package com.equipops.intake.web;

import static com.equipops.testsupport.TestValues.*;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.equipops.intake.AlarmRateLimiter;
import com.equipops.intake.IntakeRepository.SourceEventView;
import com.equipops.shared.audit.AuditEntry;
import com.equipops.shared.security.Role;
import com.equipops.shared.web.TraceIdFilter;
import com.equipops.testsupport.AlarmRequestBodies;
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
                "JWT_SECRET=test-alarm-jwt-secret-at-least-32-bytes-long",
                "ALARM_API_KEY=test-current-alarm-key",
                "ALARM_API_KEY_PREVIOUS=test-previous-alarm-key"
        })
@Import(QueryIntegrationTestConfig.class)
class AlarmIntakeHttpIntegrationTest extends InMemoryHttpTestSupport {

    private static final String CURRENT_KEY = "test-current-alarm-key";
    private static final String PREVIOUS_KEY = "test-previous-alarm-key";
    private static final String V07_PAYLOAD_HASH =
            "86bc1391b5b55b507616a9d527e8ccb2958a64c1d0531fa01e568c0d88baa655";
    private static final long EQUIPMENT_CP01_001 = 100L;
    private static final long EQUIPMENT_CP01_002 = 200L;
    private static final long EQUIPMENT_CP02_001 = 300L;
    private static final long EQUIPMENT_CP01_003 = 400L;

    @Autowired
    private AlarmRateLimiter alarmRateLimiter;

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
        alarmRateLimiter.clear();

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
    }

    private void seedFaultType(String code, String name, String priority, String... keywords) {
        catalogRepository.addFaultType(faultType(code, name, priority, keywords), true);
    }

    @Test
    void alarmKeyRotationAuditRateLimitAndNaturalSourceEventIdempotency() throws Exception {
        String v07Body = v07AlarmBody("00000000-0000-4000-8000-000000000101");

        HttpResponse<String> missing = postAlarm(null, v07Body, Map.of());
        assertTraceError(missing, 401, "AUTH_INVALID_CREDENTIALS");
        assertThat(auditRecorder.entries()).hasSize(1);
        AuditEntry missingAudit = auditRecorder.entries().getFirst();
        assertThat(missingAudit.action()).isEqualTo("alarm.auth_failed");
        assertThat(missingAudit.objectType()).isEqualTo("integration");
        assertThat(missingAudit.objectId()).isNull();
        assertThat(missingAudit.actorId()).isNull();
        assertThat(missingAudit.actorRole()).isNull();
        assertThat(missingAudit.after()).containsEntry("reason", "missing_key");

        HttpResponse<String> wrong = postAlarm("wrong-alarm-key", v07Body, Map.of());
        assertError(wrong, 401, "AUTH_INVALID_CREDENTIALS");
        assertThat(auditRecorder.entries()).hasSize(2);
        assertThat(auditRecorder.entries().get(1).after()).containsEntry("reason", "invalid_key");
        assertNoSecretsInAudits();

        HttpResponse<String> created = postAlarm(CURRENT_KEY, v07Body,
                Map.of("X-Trace-Id", "trace-alarm-0001"));
        Map<String, Object> createdBody = assertJsonStatus(created, 201);
        assertThat(createdBody.keySet()).containsExactlyInAnyOrder(
                "work_order_id", "order_no", "status", "source_event_id",
                "merged", "duplicate", "dedup_review_status", "dedup_review_reason",
                "alarm_episode_id", "aggregated");
        long workOrderId = longValue(createdBody, "work_order_id");
        long episodeId = longValue(createdBody, "alarm_episode_id");
        JsonAssertions.assertFields(createdBody,
                "order_no", "WO-20261217-0001", "status", "pending_dispatch",
                "source_event_id", "00000000-0000-4000-8000-000000000101",
                "merged", false, "duplicate", false,
                "dedup_review_status", "none", "dedup_review_reason", null,
                "aggregated", false);

        WorkOrderRecord workOrder = workOrderRepository.findById(workOrderId).orElseThrow();
        DomainAssertions.assertValues(workOrder.sourceType(), "alarm", workOrder.faultTypeCode(), "overheat",
                workOrder.sourceFaultCode(), "E057", workOrder.priority(), "urgent",
                workOrder.title(), "CP-01-001 排气温度高告警", workOrder.description(), null,
                workOrder.isDowntime(), true, workOrder.reporterId(), null, workOrder.createdAt(), T0);
        assertThat(workOrderRepository.statusHistory()).containsExactly(
                new InMemoryWorkOrderRepository.StatusHistoryEntry(
                        workOrderId, "pending_dispatch", null, T0));

        var event = intakeRepository.equipmentEvents().getFirst();
        DomainAssertions.assertValues(event.event().sourceType(), "alarm", event.event().eventType(), "alarm",
                event.event().sourceEventId(), "00000000-0000-4000-8000-000000000101",
                event.event().occurredAt(), T0, event.event().payloadHash(), V07_PAYLOAD_HASH);
        Map<String, Object> payload = parseMap(event.event().payloadJson());
        assertThat(payload.keySet()).containsExactlyInAnyOrder(
                "equipment_code", "occurred_at", "alarm_code", "fault_type_code",
                "raw_fault_text", "temperature_c", "vibration_mm_s", "current_a", "is_downtime");
        JsonAssertions.assertFields(payload,
                "equipment_code", "CP-01-001", "occurred_at", "2026-12-17T09:00:00+08:00",
                "alarm_code", "E057", "fault_type_code", "overheat",
                "raw_fault_text", "排气温度高", "temperature_c", 105.5,
                "vibration_mm_s", 3.25, "current_a", 18.0, "is_downtime", true);

        var sourceEvent = intakeRepository
                .findSourceEvent("alarm", "00000000-0000-4000-8000-000000000101").orElseThrow();
        DomainAssertions.assertValues(sourceEvent.workOrderId(), workOrderId, sourceEvent.eventType(), "alarm",
                sourceEvent.eventTime(), T0, sourceEvent.payloadHash(), V07_PAYLOAD_HASH,
                sourceEvent.dedupReviewStatus(), "none", sourceEvent.dedupReviewReason(), null);
        assertThat(downtimeRepository.downtimes()).hasSize(1);
        assertThat(downtimeRepository.links()).hasSize(1);
        assertThat(downtimeRepository.links().getFirst().relationType()).isEqualTo("primary");
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_CP01_001).orElseThrow().status())
                .isEqualTo("down");

        assertThat(auditRecorder.entries()).hasSize(4);
        AuditEntry createdAudit = auditRecorder.entries().get(2);
        DomainAssertions.assertValues(createdAudit.action(), "work_order.created", createdAudit.actorId(), null,
                createdAudit.actorRole(), null, createdAudit.traceId(), "trace-alarm-0001");
        DomainAssertions.assertFields(createdAudit.after(),
                "order_no", "WO-20261217-0001", "source_type", "alarm",
                "reporter_id", null, "fault_type_code", "overheat",
                "priority", "urgent", "is_downtime", true, "downtime_role", "primary");
        AuditEntry episodeAudit = auditRecorder.entries().get(3);
        DomainAssertions.assertValues(episodeAudit.action(), "alarm.episode_started",
                episodeAudit.objectType(), "alarm_episode", episodeAudit.objectId(), episodeId,
                episodeAudit.actorId(), null, episodeAudit.actorRole(), null);
        DomainAssertions.assertFields(episodeAudit.after(),
                "episode_id", episodeId, "equipment_id", EQUIPMENT_CP01_001,
                "fault_type_code", "overheat", "work_order_id", workOrderId,
                "order_no", "WO-20261217-0001", "source_event_id",
                "00000000-0000-4000-8000-000000000101");

        HttpResponse<String> invalidUtf8Alarm = postAlarmBytes(CURRENT_KEY,
                jsonWithInvalidUtf8Byte("{\"equipment_code\":\"CP-01-001\","
                        + "\"source_event_id\":\"00000000-0000-4000-8000-000000000199\","
                        + "\"occurred_at\":\"2026-12-17T09:00:00+08:00\","
                        + "\"alarm_code\":\"E057\",\"raw_fault_text\":\"", "\"}"),
                Map.of());
        assertError(invalidUtf8Alarm, 400, "VALIDATION_ERROR");
        assertThat(workOrderRepository.allOrders()).hasSize(1);
        assertThat(intakeRepository.sourceEvents()).hasSize(1);
        assertThat(auditRecorder.entries()).hasSize(4);

        HttpResponse<String> duplicate = postAlarm(PREVIOUS_KEY, v07Body, Map.of());
        Map<String, Object> duplicateBody = assertJsonStatus(duplicate, 200);
        JsonAssertions.assertFields(duplicateBody,
                "work_order_id", workOrderId, "order_no", "WO-20261217-0001",
                "source_event_id", "00000000-0000-4000-8000-000000000101",
                "duplicate", true, "merged", false);
        assertThat(workOrderRepository.allOrders()).hasSize(1);
        assertThat(intakeRepository.equipmentEvents()).hasSize(1);
        assertThat(intakeRepository.sourceEvents()).hasSize(1);
        assertThat(auditRecorder.entries()).hasSize(4);

        String conflictingBody = v07Body.replace("\"temperature_c\":\"105.5\"",
                "\"temperature_c\":\"106.0\"");
        HttpResponse<String> conflict = postAlarm(CURRENT_KEY, conflictingBody, Map.of());
        assertError(conflict, 409, "SOURCE_EVENT_CONFLICT");
        assertThat(workOrderRepository.allOrders()).hasSize(1);
        assertThat(intakeRepository.equipmentEvents()).hasSize(1);
        assertThat(intakeRepository.sourceEvents()).hasSize(1);
        assertThat(auditRecorder.entries()).hasSize(4);

        int auditsBeforeRateLimit = auditRecorder.entries().size();
        for (int attempt = 1; attempt <= AlarmRateLimiter.MAX_FAILURES; attempt++) {
            HttpResponse<String> rejected = postAlarm("wrong-alarm-key", v07Body, Map.of());
            assertError(rejected, 401, "AUTH_INVALID_CREDENTIALS");
        }
        HttpResponse<String> rateLimited = postAlarm("wrong-alarm-key", v07Body, Map.of());
        assertThat(rateLimited.headers().firstValue("Retry-After")).contains("60");
        assertTraceError(rateLimited, 429, "AUTH_RATE_LIMITED");
        assertThat(auditRecorder.entries()).hasSize(auditsBeforeRateLimit + 11);
        assertThat(auditRecorder.entries().getLast().after()).containsEntry("reason", "rate_limited");
        assertNoSecretsInAudits();

        clock.advance(Duration.ofSeconds(60));
        HttpResponse<String> afterWindow = postAlarm("wrong-alarm-key", v07Body, Map.of());
        assertError(afterWindow, 401, "AUTH_INVALID_CREDENTIALS");
    }

    @Test
    void alarmFaultTypeResolutionValidationAndWindowHaveNoSideEffects() throws Exception {
        Map<String, String> validHeaders = Map.of("X-Alarm-Key", CURRENT_KEY);

        HttpResponse<String> aliasByCode = postAlarm(CURRENT_KEY,
                alarmBody("CP-01-002", "00000000-0000-4000-8000-000000000201",
                        "2026-12-17T09:00:00+08:00", null, "E021", null,
                        null, null, null, false, null, null),
                validHeaders);
        Map<String, Object> aliasCodeBody = assertJsonStatus(aliasByCode, 201);
        long firstOrderId = longValue(aliasCodeBody, "work_order_id");
        WorkOrderRecord firstOrder = workOrderRepository.findById(firstOrderId).orElseThrow();
        DomainAssertions.assertValues(firstOrder.faultTypeCode(), "low_pressure", firstOrder.sourceFaultCode(), "E021",
                firstOrder.priority(), "high", firstOrder.title(), "CP-01-002 排气压力低告警",
                firstOrder.description(), null, firstOrder.isDowntime(), false);
        assertThat(downtimeRepository.downtimes()).isEmpty();
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_CP01_002).orElseThrow().status())
                .isEqualTo("running");

        HttpResponse<String> aliasByText = postAlarm(CURRENT_KEY,
                alarmBody("CP-01-002", "00000000-0000-4000-8000-000000000202",
                        "2026-12-17T09:00:00+08:00", null, "ZZZ999", "设备出现异响",
                        null, null, null, false, null, null),
                validHeaders);
        Map<String, Object> aliasTextBody = assertJsonStatus(aliasByText, 201);
        long secondOrderId = longValue(aliasTextBody, "work_order_id");
        WorkOrderRecord secondOrder = workOrderRepository.findById(secondOrderId).orElseThrow();
        DomainAssertions.assertValues(secondOrder.faultTypeCode(), "noise", secondOrder.sourceFaultCode(), "ZZZ999",
                secondOrder.priority(), "medium", secondOrder.title(), "CP-01-002 异常噪声告警");

        HttpResponse<String> overridden = postAlarm(CURRENT_KEY,
                alarmBody("CP-01-003", "00000000-0000-4000-8000-000000000203",
                        "2026-12-17T09:00:00+08:00", "overheat", "E057", "排气温度高",
                        "105.50", null, null, true, "low", "自定义告警标题"),
                validHeaders);
        Map<String, Object> overriddenBody = assertJsonStatus(overridden, 201);
        long thirdOrderId = longValue(overriddenBody, "work_order_id");
        WorkOrderRecord thirdOrder = workOrderRepository.findById(thirdOrderId).orElseThrow();
        DomainAssertions.assertValues(thirdOrder.faultTypeCode(), "overheat", thirdOrder.sourceFaultCode(), "E057",
                thirdOrder.priority(), "low", thirdOrder.title(), "自定义告警标题",
                thirdOrder.isDowntime(), true);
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
        Map<String, Object> ambiguousBody = assertTraceError(ambiguous, 400, "FAULT_TYPE_AMBIGUOUS");
        Map<String, Object> ambiguousDetails = map(ambiguousBody.get("details"));
        assertThat(ambiguousDetails).containsKey("candidates");
        assertThat(((List<?>) ambiguousDetails.get("candidates")).stream()
                .map(String::valueOf).toList())
                .containsExactlyInAnyOrder("overheat", "oil_leak");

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
            Map<String, Object> body = json(response);
            assertThat(response.statusCode()).as(invalid.code()).isEqualTo(invalid.expectedStatus());
            assertThat(body.get("code")).as(invalid.code()).isEqualTo(invalid.code());
            assertTraceEnvelope(response, body);
        }

        HttpResponse<String> numericDecimal = postAlarm(CURRENT_KEY,
                "{\"equipment_code\":\"CP-02-001\",\"source_event_id\":\"00000000-0000-4000-8000-00000000029e\","
                        + "\"occurred_at\":\"2026-12-17T09:00:00+08:00\",\"fault_type_code\":\"overheat\","
                        + "\"temperature_c\":105.5}", validHeaders);
        assertError(numericDecimal, 400, "VALIDATION_ERROR");

        HttpResponse<String> unknownField = postAlarm(CURRENT_KEY,
                alarmBody("CP-02-001", "00000000-0000-4000-8000-00000000029f",
                        "2026-12-17T09:00:00+08:00", "overheat", "E057", "未知字段",
                        null, null, null, false, null, null).replaceFirst("}$", ",\"extra\":true}"),
                validHeaders);
        assertError(unknownField, 400, "VALIDATION_ERROR");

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
        String path = "/api/equipment/100/simulated-alarms";

        assertStatus(postJson(path, body,
                Map.of("Idempotency-Key", "sim-auth-key-0001"), null), 401);
        for (String forbiddenToken : List.of(operatorToken, technicianToken, storekeeperToken)) {
            HttpResponse<String> forbidden = postJson(path, body,
                    Map.of("Idempotency-Key", "sim-role-key-0001"), forbiddenToken);
            assertError(forbidden, 403, "FORBIDDEN");
        }
        assertThat(workOrderRepository.allOrders()).isEmpty();
        assertThat(intakeRepository.equipmentEvents()).isEmpty();
        assertThat(auditRecorder.entries()).isEmpty();

        HttpResponse<String> missingKey = postJson(path, body, Map.of(), supervisorToken);
        assertError(missingKey, 400, "IDEMPOTENCY_KEY_REQUIRED");

        HttpResponse<String> created = postJson(path, body,
                Map.of("Idempotency-Key", "sim-key-0001"), supervisorToken);
        assertThat(created.headers().firstValue("Idempotent-Replay")).isEmpty();
        Map<String, Object> createdBody = assertJsonStatus(created, 201);
        long workOrderId = longValue(createdBody, "work_order_id");
        String sourceEventId = stringValue(createdBody, "source_event_id");
        assertThat(UUID.fromString(sourceEventId).toString()).isEqualTo(sourceEventId);
        JsonAssertions.assertFields(createdBody,
                "order_no", "WO-20261217-0001", "status", "pending_dispatch",
                "merged", false, "duplicate", false, "dedup_review_status", "none",
                "aggregated", false);
        long episodeId = longValue(createdBody, "alarm_episode_id");

        WorkOrderRecord order = workOrderRepository.findById(workOrderId).orElseThrow();
        DomainAssertions.assertValues(order.sourceType(), "alarm", order.faultTypeCode(), "overheat",
                order.sourceFaultCode(), "E057", order.reporterId(), null,
                order.priority(), "urgent", order.title(), "CP-01-001 排气温度高告警",
                order.description(), null, order.isDowntime(), false);
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_CP01_001).orElseThrow().status())
                .isEqualTo("running");
        assertThat(downtimeRepository.downtimes()).isEmpty();

        var event = intakeRepository.equipmentEvents().getFirst().event();
        DomainAssertions.assertValues(event.sourceType(), "alarm", event.eventType(), "alarm",
                event.sourceEventId(), sourceEventId);
        Map<String, Object> payload = parseMap(event.payloadJson());
        assertThat(payload.keySet()).containsExactlyInAnyOrder(
                "equipment_code", "occurred_at", "alarm_code", "temperature_c", "is_downtime");
        JsonAssertions.assertFields(payload,
                "equipment_code", "CP-01-001", "occurred_at", "2026-12-17T09:00:00+08:00",
                "alarm_code", "E057", "temperature_c", 105.5, "is_downtime", false);
        assertThat(intakeRepository.sourceEvents().getFirst().sourceType()).isEqualTo("alarm");
        assertThat(intakeRepository.sourceEvents().getFirst().eventType()).isEqualTo("alarm");
        assertThat(auditRecorder.entries()).hasSize(2);
        AuditEntry createdAudit = auditRecorder.entries().getFirst();
        DomainAssertions.assertValues(createdAudit.action(), "work_order.created", createdAudit.actorId(), supervisorId,
                createdAudit.actorRole(), "supervisor");
        DomainAssertions.assertFields(createdAudit.after(), "reporter_id", null, "source_type", "alarm");
        AuditEntry episodeAudit = auditRecorder.entries().get(1);
        DomainAssertions.assertValues(episodeAudit.action(), "alarm.episode_started",
                episodeAudit.objectType(), "alarm_episode", episodeAudit.objectId(), episodeId,
                episodeAudit.actorId(), supervisorId, episodeAudit.actorRole(), "supervisor");


        String reordered = "{\"temperature_c\":\"105.5\",\"alarm_code\":\"E057\","
                + "\"occurred_at\":\"2026-12-17T09:00:00+08:00\"}";
        HttpResponse<String> replay = postJson(path, reordered,
                Map.of("Idempotency-Key", "sim-key-0001"), supervisorToken);
        Map<String, Object> replayBody = assertJsonStatus(replay, 201);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(replayBody).isEqualTo(createdBody);
        assertThat(workOrderRepository.allOrders()).hasSize(1);
        assertThat(intakeRepository.equipmentEvents()).hasSize(1);
        assertThat(intakeRepository.sourceEvents()).hasSize(1);
        assertThat(auditRecorder.entries()).hasSize(2);

        HttpResponse<String> conflict = postJson(path,
                simulatedBody("2026-12-17T09:00:00+08:00", "E057", "106.0"),
                Map.of("Idempotency-Key", "sim-key-0001"), supervisorToken);
        assertError(conflict, 409, "IDEMPOTENCY_KEY_CONFLICT");
        HttpResponse<String> invalidUtf8Simulated = postBytes(path,
                jsonWithInvalidUtf8Byte("{\"occurred_at\":\"2026-12-17T09:00:00+08:00\","
                        + "\"alarm_code\":\"E057\",\"title\":\"", "\"}"),
                supervisorToken, "sim-key-0001", Map.of());
        assertError(invalidUtf8Simulated, 400, "VALIDATION_ERROR");
        HttpResponse<String> typeErrorSimulated = postJson(path,
                "{\"occurred_at\":123,\"alarm_code\":\"E057\"}",
                Map.of("Idempotency-Key", "sim-key-0001"), supervisorToken);
        assertError(typeErrorSimulated, 400, "VALIDATION_ERROR");
        assertThat(workOrderRepository.allOrders()).hasSize(1);
        assertThat(intakeRepository.equipmentEvents()).hasSize(1);
        assertThat(auditRecorder.entries()).hasSize(2);

        HttpResponse<String> merged = postJson(path, body,
                Map.of("Idempotency-Key", "sim-key-0002"), supervisorToken);
        Map<String, Object> mergedBody = assertJsonStatus(merged, 201);
        JsonAssertions.assertFields(mergedBody,
                "work_order_id", workOrderId, "order_no", "WO-20261217-0001",
                "merged", true, "dedup_review_status", "none",
                "alarm_episode_id", episodeId, "aggregated", true);
        assertThat(mergedBody.get("source_event_id")).isNotEqualTo(sourceEventId);
        assertThat(workOrderRepository.allOrders()).hasSize(1);
        assertThat(intakeRepository.equipmentEvents()).hasSize(2);
        assertThat(intakeRepository.sourceEvents()).hasSize(1);
        assertThat(auditRecorder.entries()).hasSize(2);
        assertThat(auditRecorder.entries().get(1).action()).isEqualTo("alarm.episode_started");
        assertThat(intakeRepository.equipmentEvents().get(1).event().aggregated()).isTrue();
        assertThat(intakeRepository.equipmentEvents().get(1).event().alarmEpisodeId()).isEqualTo(episodeId);
        assertThat(intakeRepository.findAlarmEpisodeById(episodeId).orElseThrow())
                .satisfies(episode -> {
                    assertThat(episode.occurrenceCount()).isEqualTo(2);
                    assertThat(episode.windowCount()).isEqualTo(2);
                });
        assertThat(workOrderRepository.sequenceFor("20261217")).isEqualTo(1);

        String outOfRange = simulatedBody("2026-12-16T00:00:00Z", "E057", "105.5");
        HttpResponse<String> failed = postJson("/api/equipment/200/simulated-alarms", outOfRange,
                Map.of("Idempotency-Key", "sim-retry-0001"), supervisorToken);
        assertError(failed, 400, "EVENT_TIME_OUT_OF_RANGE");
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> record.idempotencyKey().equals("sim-retry-0001"));
        HttpResponse<String> retried = postJson("/api/equipment/200/simulated-alarms",
                simulatedBody("2026-12-17T09:00:00+08:00", "E034", null),
                Map.of("Idempotency-Key", "sim-retry-0001"), supervisorToken);
        Map<String, Object> retriedBody = assertJsonStatus(retried, 201);
        assertThat(retriedBody.get("merged")).isEqualTo(false);
        assertThat(retriedBody.get("order_no")).isEqualTo("WO-20261217-0002");
        WorkOrderRecord secondOrder = workOrderRepository.findById(
                longValue(retriedBody, "work_order_id")).orElseThrow();
        assertThat(secondOrder.faultTypeCode()).isEqualTo("noise");
        assertThat(secondOrder.sourceFaultCode()).isEqualTo("E034");

        HttpResponse<String> unknownEquipment = postJson("/api/equipment/999/simulated-alarms", body,
                Map.of("Idempotency-Key", "sim-missing-0001"), supervisorToken);
        assertError(unknownEquipment, 404, "NOT_FOUND");
        assertStatus(postJson("/api/equipment/0/simulated-alarms", body,
                Map.of("Idempotency-Key", "sim-zero-0001"), supervisorToken), 400);
        assertStatus(postJson("/api/equipment/not-a-number/simulated-alarms", body,
                Map.of("Idempotency-Key", "sim-bad-path-0001"), supervisorToken), 400);
        HttpResponse<String> withSourceId = postJson(path,
                body.replaceFirst("}$", ",\"source_event_id\":\"00000000-0000-4000-8000-000000000999\"}"),
                Map.of("Idempotency-Key", "sim-extra-0001"), supervisorToken);
        assertError(withSourceId, 400, "VALIDATION_ERROR");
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
        assertError(duplicateAlarmCode, 400, "VALIDATION_ERROR");

        HttpResponse<String> duplicateSourceEventIdInvalidThenValid = postAlarm(CURRENT_KEY,
                "{\"equipment_code\":\"CP-01-001\","
                        + "\"source_event_id\":\"not-a-uuid\","
                        + "\"source_event_id\":\"00000000-0000-4000-8000-000000000703\","
                        + "\"occurred_at\":\"2026-12-17T09:00:00+08:00\","
                        + "\"fault_type_code\":\"overheat\",\"alarm_code\":\"E057\"}",
                Map.of());
        assertError(duplicateSourceEventIdInvalidThenValid, 400, "VALIDATION_ERROR");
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
        assertErrorEnvelope(notAcceptable, 406, "NOT_ACCEPTABLE");
        HttpResponse<String> unsupported = sendRaw("POST", "/api/integrations/alarms", body,
                "application/xml", "application/json", Map.of("X-Alarm-Key", CURRENT_KEY));
        assertErrorEnvelope(unsupported, 415, "UNSUPPORTED_MEDIA_TYPE");

        HttpResponse<String> missingEquipment = postAlarm(CURRENT_KEY,
                alarmBody("NO-SUCH-EQUIPMENT", "00000000-0000-4000-8000-000000000707",
                        "2026-12-17T09:00:00+08:00", "overheat", "E057", "正常高温",
                        "105.5", null, null, false, null, null),
                Map.of());
        assertErrorEnvelope(missingEquipment, 404, "NOT_FOUND");

        assertThat(workOrderRepository.allOrders()).hasSize(ordersBefore);
        assertThat(intakeRepository.equipmentEvents()).hasSize(eventsBefore);
        assertThat(intakeRepository.sourceEvents()).hasSize(sourceEventsBefore);
        assertThat(auditRecorder.entries()).hasSize(auditsBefore);
    }

    @Test
    void simulatedAlarmMediaTypesAndPreClaimStaticValidationWithReusedKey() throws Exception {
        String body = simulatedBody("2026-12-17T09:00:00+08:00", "E057", "105.5");
        String path = "/api/equipment/100/simulated-alarms";

        HttpResponse<String> notAcceptable = sendRaw("POST", path, body,
                "application/json", "application/xml",
                Map.of("Idempotency-Key", "sim-media-0001", "Authorization", "Bearer " + supervisorToken));
        assertErrorEnvelope(notAcceptable, 406, "NOT_ACCEPTABLE");
        assertThat(idempotencyStore.allRecords()).isEmpty();
        assertThat(workOrderRepository.allOrders()).isEmpty();
        assertThat(intakeRepository.equipmentEvents()).isEmpty();

        HttpResponse<String> retried = sendRaw("POST", path, body,
                "application/json", "application/json",
                Map.of("Idempotency-Key", "sim-media-0001", "Authorization", "Bearer " + supervisorToken));
        assertStatus(retried, 201);
        assertThat(retried.headers().firstValue("Idempotent-Replay")).isEmpty();
        long workOrderId = longValue(json(retried), "work_order_id");

        HttpResponse<String> unsupported = sendRaw("POST", path, body,
                "application/xml", "application/json",
                Map.of("Idempotency-Key", "sim-media-0002", "Authorization", "Bearer " + supervisorToken));
        assertErrorEnvelope(unsupported, 415, "UNSUPPORTED_MEDIA_TYPE");
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> record.idempotencyKey().equals("sim-media-0002"));
        HttpResponse<String> retryAfter415 = sendRaw("POST", path, body,
                "application/json", "application/json",
                Map.of("Idempotency-Key", "sim-media-0002", "Authorization", "Bearer " + supervisorToken));
        assertStatus(retryAfter415, 201);
        assertThat(retryAfter415.headers().firstValue("Idempotent-Replay")).isEmpty();

        int eventsAfterSuccess = intakeRepository.equipmentEvents().size();
        int sourceEventsAfterSuccess = intakeRepository.sourceEvents().size();

        for (String invalidPath : List.of("/api/equipment/0/simulated-alarms",
                "/api/equipment/-1/simulated-alarms")) {
            HttpResponse<String> invalidPathResponse = sendRaw("POST", invalidPath, body,
                    "application/json", "application/json",
                    Map.of("Idempotency-Key", "sim-media-0001",
                            "Authorization", "Bearer " + supervisorToken));
            assertThat(invalidPathResponse.statusCode()).as(invalidPath).isEqualTo(400);
            assertThat(json(invalidPathResponse).get("code")).isEqualTo("VALIDATION_ERROR");
        }
        HttpResponse<String> invalidTemperature = sendRaw("POST", path,
                "{\"occurred_at\":\"2026-12-17T09:00:00+08:00\",\"alarm_code\":\"E057\","
                        + "\"temperature_c\":\"1.234\"}",
                "application/json", "application/json",
                Map.of("Idempotency-Key", "sim-media-0001", "Authorization", "Bearer " + supervisorToken));
        assertError(invalidTemperature, 400, "VALIDATION_ERROR");
        HttpResponse<String> duplicateKey = sendRaw("POST", path,
                "{\"occurred_at\":\"2026-12-17T09:00:00+08:00\","
                        + "\"occurred_at\":\"2026-12-17T09:00:00+08:00\",\"alarm_code\":\"E057\"}",
                "application/json", "application/json",
                Map.of("Idempotency-Key", "sim-media-0001", "Authorization", "Bearer " + supervisorToken));
        assertError(duplicateKey, 400, "VALIDATION_ERROR");
        HttpResponse<String> newKeyInvalidTemperature = sendRaw("POST", path,
                "{\"occurred_at\":\"2026-12-17T09:00:00+08:00\",\"alarm_code\":\"E057\","
                        + "\"temperature_c\":\"1.234\"}",
                "application/json", "application/json",
                Map.of("Idempotency-Key", "sim-preclaim-temp",
                        "Authorization", "Bearer " + supervisorToken));
        assertError(newKeyInvalidTemperature, 400, "VALIDATION_ERROR");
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
        assertStatus(postAlarm(CURRENT_KEY,
                alarmBody("CP-01-001", "00000000-0000-4000-8000-000000000101",
                        "2026-12-17T09:00:00+08:00", null, "E057", "正常高温",
                        "105.5", null, null, true, null, null),
                Map.of("X-Alarm-Key", CURRENT_KEY)), 201);
        WorkOrderRecord workOrder = workOrderRepository.allOrders().getFirst();
        long workOrderId = workOrder.id();

        // 2) earlier event within active episode -> aggregated, no source_event row
        HttpResponse<String> repeat = postAlarm(CURRENT_KEY,
                alarmBody("CP-01-001", "00000000-0000-4000-8000-000000000102",
                        "2026-12-17T08:59:59+08:00", null, "E057", "早于建单",
                        "105.5", null, null, false, null, null),
                Map.of("X-Alarm-Key", CURRENT_KEY));
        assertThat(json(repeat).get("aggregated")).isEqualTo(true);
        assertThat(intakeRepository.findSourceEvent("alarm", "00000000-0000-4000-8000-000000000102"))
                .isEmpty();
        // 3) explicit overheat + leaking text -> content_conflict pending
        assertStatus(postAlarm(CURRENT_KEY,
                alarmBody("CP-01-001", "00000000-0000-4000-8000-000000000103",
                        "2026-12-17T09:00:00+08:00", "overheat", "E057", "同时发现漏油",
                        "105.5", null, null, false, null, null),
                Map.of("X-Alarm-Key", CURRENT_KEY)), 200);
        // 4) normal alarm repeat -> aggregated, none
        HttpResponse<String> normalRepeat = postAlarm(CURRENT_KEY,
                alarmBody("CP-01-001", "00000000-0000-4000-8000-000000000104",
                        "2026-12-17T09:00:00+08:00", null, "E057", "正常高温",
                        "105.5", null, null, false, null, null),
                Map.of("X-Alarm-Key", CURRENT_KEY));
        assertThat(json(normalRepeat).get("aggregated")).isEqualTo(true);
        assertThat(json(normalRepeat).get("dedup_review_status")).isEqualTo("none");
        // 4b) another conflict alarm -> pending with content_conflict
        assertStatus(postAlarm(CURRENT_KEY,
                alarmBody("CP-01-001", "00000000-0000-4000-8000-000000000105",
                        "2026-12-17T09:00:00+08:00", "overheat", "E057", "同时发现漏油",
                        "105.5", null, null, false, null, null),
                Map.of("X-Alarm-Key", CURRENT_KEY)), 200);
        // 5) manual report content conflict -> pending with manual_report source type
        HttpResponse<String> manual = postJson(orderUrl,
                "{\"equipment_id\":100,\"fault_type_code\":\"overheat\",\"description\":\"漏油现象\"}",
                Map.of("Idempotency-Key", "manual-review-0001"), operatorToken);
        Map<String, Object> manualBody = assertJsonStatus(manual, 200);
        assertThat(manualBody.get("dedup_review_reason")).isEqualTo("content_conflict");

        assertThat(workOrderRepository.allOrders()).hasSize(1);
        assertThat(intakeRepository.sourceEvents()).hasSize(4);
        long rowSeparate = sourceEventId("alarm", "00000000-0000-4000-8000-000000000105");
        long rowConflict = sourceEventId("alarm", "00000000-0000-4000-8000-000000000103");
        long rowManual = sourceEventId("manual_report", UUID.fromString(
                manualBody.get("source_event_id").toString()).toString());
        long rowNormal = sourceEventId("alarm", "00000000-0000-4000-8000-000000000101");

        HttpResponse<String> pending = get("/api/source-events", supervisorToken);
        Map<String, Object> pendingBody = assertJsonStatus(pending, 200);
        assertThat(pendingBody.keySet()).containsExactlyInAnyOrder("items", "page", "size", "total");
        assertThat(intValue(pendingBody, "page")).isEqualTo(1);
        assertThat(intValue(pendingBody, "size")).isEqualTo(20);
        assertThat(intValue(pendingBody, "total")).isEqualTo(3);
        List<Map<String, Object>> pendingItems = mapList(pendingBody.get("items"));
        assertThat(pendingItems).hasSize(3);
        assertThat(pendingItems).allSatisfy(item -> assertThat(item.keySet()).containsExactlyInAnyOrder(
                "event_row_id", "work_order_id", "source_type", "source_event_id", "event_type",
                "event_time", "source_fault_code", "raw_fault_text", "dedup_review_status",
                "dedup_review_reason", "reviewed_by", "reviewed_at", "review_comment"));
        Map<String, Object> conflictItem = pendingItems.stream()
                .filter(item -> longValue(item, "event_row_id") == rowConflict)
                .findFirst().orElseThrow();
        JsonAssertions.assertFields(conflictItem,
                "work_order_id", workOrderId, "source_type", "alarm",
                "source_event_id", "00000000-0000-4000-8000-000000000103",
                "event_type", "alarm", "event_time", "2026-12-17T01:00:00Z",
                "source_fault_code", "E057", "raw_fault_text", "同时发现漏油",
                "dedup_review_status", "pending", "dedup_review_reason", "content_conflict",
                "reviewed_by", null, "reviewed_at", null, "review_comment", null);
        Map<String, Object> manualItem = pendingItems.stream()
                .filter(item -> longValue(item, "event_row_id") == rowManual)
                .findFirst().orElseThrow();
        JsonAssertions.assertFields(manualItem,
                "source_type", "manual_report", "event_type", "report",
                "source_fault_code", null, "raw_fault_text", "漏油现象",
                "dedup_review_reason", "content_conflict");

        HttpResponse<String> noneList = get("/api/source-events?dedup_review_status=none",
                supervisorToken);
        assertThat(intValue(assertJsonStatus(noneList, 200), "total")).isEqualTo(1);
        HttpResponse<String> mergedList = get("/api/source-events?dedup_review_status=resolved_merged",
                supervisorToken);
        assertThat(intValue(assertJsonStatus(mergedList, 200), "total")).isZero();
        HttpResponse<String> pageTwo = get("/api/source-events?dedup_review_status=pending&page=2&size=1",
                supervisorToken);
        Map<String, Object> pageTwoBody = assertJsonStatus(pageTwo, 200);
        assertThat(intValue(pageTwoBody, "page")).isEqualTo(2);
        assertThat(intValue(pageTwoBody, "size")).isEqualTo(1);
        assertThat(intValue(pageTwoBody, "total")).isEqualTo(3);
        assertThat((List<?>) pageTwoBody.get("items")).hasSize(1);

        for (String invalidQuery : List.of(
                "dedup_review_status=bogus", "dedup_review_status=", "page=0&dedup_review_status=pending",
                "size=0&dedup_review_status=pending", "size=101&dedup_review_status=pending",
                "page=abc&dedup_review_status=pending")) {
            HttpResponse<String> invalid = get("/api/source-events?" + invalidQuery, supervisorToken);
            assertThat(invalid.statusCode()).as(invalidQuery).isEqualTo(400);
            assertThat(json(invalid).get("code")).isEqualTo("VALIDATION_ERROR");
        }
        for (String forbiddenToken : List.of(operatorToken, technicianToken, storekeeperToken)) {
            assertStatus(get("/api/source-events", forbiddenToken), 403);
        }
        assertStatus(get("/api/source-events", null), 401);

        String validReviewBody = "{\"decision\":\"resolved_merged\",\"comment\":\"确认并入\"}";
        String reviewPath = "/api/source-events/" + rowConflict + "/dedup-review";
        for (String forbiddenToken : List.of(operatorToken, technicianToken, storekeeperToken)) {
            assertStatus(postJson(reviewPath, validReviewBody,
                    Map.of("Idempotency-Key", "review-role-0001"), forbiddenToken), 403);
        }
        assertStatus(postJson(reviewPath, validReviewBody,
                Map.of("Idempotency-Key", "review-unauth-0001"), null), 401);
        HttpResponse<String> reviewMissingKey = postJson(reviewPath, validReviewBody,
                Map.of(), supervisorToken);
        assertError(reviewMissingKey, 400, "IDEMPOTENCY_KEY_REQUIRED");

        HttpResponse<String> missingRow = postJson("/api/source-events/9999/dedup-review",
                validReviewBody, Map.of("Idempotency-Key", "review-missing-0001"), supervisorToken);
        assertError(missingRow, 404, "NOT_FOUND");
        HttpResponse<String> zeroRow = postJson("/api/source-events/0/dedup-review",
                validReviewBody, Map.of("Idempotency-Key", "review-zero-0001"), supervisorToken);
        assertError(zeroRow, 400, "VALIDATION_ERROR");
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> record.idempotencyKey().equals("review-zero-0001"));
        HttpResponse<String> badPath = postJson("/api/source-events/abc/dedup-review",
                validReviewBody, Map.of("Idempotency-Key", "review-path-0001"), supervisorToken);
        assertError(badPath, 400, "VALIDATION_ERROR");

        HttpResponse<String> nonPending = postJson("/api/source-events/" + rowNormal + "/dedup-review",
                validReviewBody, Map.of("Idempotency-Key", "review-normal-0001"), supervisorToken);
        assertError(nonPending, 409, "INVALID_TRANSITION");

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
        for (String invalidBody : invalidReviewBodies) {
            HttpResponse<String> invalid = postJson(reviewPath, invalidBody,
                    Map.of("Idempotency-Key", "review-invalid-0001"), supervisorToken);
            assertThat(invalid.statusCode()).as(invalidBody).isEqualTo(400);
            assertThat(json(invalid).get("code")).isEqualTo("VALIDATION_ERROR");
        }
        assertThat(intakeRepository.findSourceEvent("alarm", "00000000-0000-4000-8000-000000000103")
                .orElseThrow().dedupReviewStatus()).isEqualTo("pending");
        assertThat(auditsWithAction("work_order.dedup_reviewed")).isEmpty();

        HttpResponse<String> reviewed = postJson(reviewPath, validReviewBody,
                Map.of("Idempotency-Key", "review-key-0001"), supervisorToken);
        Map<String, Object> reviewedBody = assertJsonStatus(reviewed, 200);
        assertThat(reviewedBody.keySet()).containsExactlyInAnyOrder(
                "event_row_id", "work_order_id", "dedup_review_status",
                "reviewed_by", "reviewed_at", "review_comment");
        JsonAssertions.assertFields(reviewedBody,
                "event_row_id", rowConflict, "work_order_id", workOrderId,
                "dedup_review_status", "resolved_merged", "reviewed_by", supervisorId,
                "reviewed_at", "2026-12-17T01:00:00Z", "review_comment", "确认并入");

        SourceEventView reviewedView = intakeRepository.findSourceEvents("resolved_merged", 1, 20)
                .items().getFirst();
        DomainAssertions.assertValues(reviewedView.eventRowId(), rowConflict, reviewedView.reviewedBy(), supervisorId,
                reviewedView.reviewedAt(), T0, reviewedView.reviewComment(), "确认并入");
        assertThat(workOrderRepository.allOrders()).hasSize(1);
        assertThat(intakeRepository.sourceEvents()).hasSize(4);
        List<AuditEntry> reviewAudits = auditsWithAction("work_order.dedup_reviewed");
        assertThat(reviewAudits).hasSize(1);
        AuditEntry reviewAudit = reviewAudits.getFirst();
        DomainAssertions.assertValues(reviewAudit.objectType(), "work_order", reviewAudit.objectId(), workOrderId,
                reviewAudit.actorId(), supervisorId, reviewAudit.actorRole(), "supervisor");
        DomainAssertions.assertFields(reviewAudit.before(), "dedup_review_status", "pending");
        DomainAssertions.assertFields(reviewAudit.after(),
                "dedup_review_status", "resolved_merged", "review_comment", "确认并入");

        HttpResponse<String> replay = postJson(reviewPath,
                "{\"comment\":\"确认并入\",\"decision\":\"resolved_merged\"}",
                Map.of("Idempotency-Key", "review-key-0001"), supervisorToken);
        Map<String, Object> replayBody = assertJsonStatus(replay, 200);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(replayBody).isEqualTo(reviewedBody);
        assertThat(auditsWithAction("work_order.dedup_reviewed")).hasSize(1);

        HttpResponse<String> sameKeyDifferent = postJson(reviewPath,
                "{\"decision\":\"resolved_separate\",\"comment\":\"不同意见\"}",
                Map.of("Idempotency-Key", "review-key-0001"), supervisorToken);
        assertError(sameKeyDifferent, 409, "IDEMPOTENCY_KEY_CONFLICT");
        HttpResponse<String> invalidUtf8Review = postBytes(reviewPath,
                jsonWithInvalidUtf8Byte("{\"decision\":\"resolved_merged\",\"comment\":\"", "\"}"),
                supervisorToken, "review-key-0001", Map.of());
        assertError(invalidUtf8Review, 400, "VALIDATION_ERROR");
        HttpResponse<String> typeErrorReview = postJson(reviewPath,
                "{\"decision\":123,\"comment\":\"确认并入\"}",
                Map.of("Idempotency-Key", "review-key-0001"), supervisorToken);
        assertError(typeErrorReview, 400, "VALIDATION_ERROR");
        assertThat(intakeRepository.findSourceEvent("alarm", "00000000-0000-4000-8000-000000000103")
                .orElseThrow().dedupReviewStatus()).isEqualTo("resolved_merged");
        assertThat(auditsWithAction("work_order.dedup_reviewed")).hasSize(1);

        HttpResponse<String> zeroRowReusedKey = postJson("/api/source-events/0/dedup-review",
                validReviewBody, Map.of("Idempotency-Key", "review-key-0001"), supervisorToken);
        assertError(zeroRowReusedKey, 400, "VALIDATION_ERROR");

        HttpResponse<String> secondReview = postJson(reviewPath,
                "{\"decision\":\"resolved_merged\",\"comment\":\"再次裁决\"}",
                Map.of("Idempotency-Key", "review-key-0002"), supervisorToken);
        assertError(secondReview, 409, "INVALID_TRANSITION");

        HttpResponse<String> separate = postJson("/api/source-events/" + rowSeparate + "/dedup-review",
                "{\"decision\":\"resolved_separate\",\"comment\":\"不是重复故障\"}",
                Map.of("Idempotency-Key", "review-key-0003"), supervisorToken);
        Map<String, Object> separateBody = assertJsonStatus(separate, 200);
        JsonAssertions.assertFields(separateBody,
                "dedup_review_status", "resolved_separate", "review_comment", "不是重复故障");
        assertThat(intakeRepository.findEquipmentEvent("alarm", "00000000-0000-4000-8000-000000000102"))
                .isPresent();
        assertThat(intakeRepository.findSourceEvent("alarm", "00000000-0000-4000-8000-000000000102"))
                .isEmpty();
        assertThat(intakeRepository.findAlarmEpisodeById(
                intakeRepository.findEquipmentEvent("alarm", "00000000-0000-4000-8000-000000000102")
                        .orElseThrow().alarmEpisodeId()).orElseThrow().workOrderId())
                .isEqualTo(workOrderId);
        assertThat(workOrderRepository.allOrders()).hasSize(1);
        assertThat(workOrderRepository.findById(workOrderId).orElseThrow().status())
                .isEqualTo("pending_dispatch");
        assertThat(intakeRepository.sourceEvents()).hasSize(4);
        assertThat(auditsWithAction("work_order.dedup_reviewed")).hasSize(2);

        HttpResponse<String> remainingPending = get("/api/source-events", supervisorToken);
        assertThat(intValue(json(remainingPending), "total")).isEqualTo(1);
        HttpResponse<String> resolvedMerged = get(
                "/api/source-events?dedup_review_status=resolved_merged", supervisorToken);
        assertThat(intValue(json(resolvedMerged), "total")).isEqualTo(1);
        HttpResponse<String> resolvedSeparate = get(
                "/api/source-events?dedup_review_status=resolved_separate", supervisorToken);
        assertThat(intValue(json(resolvedSeparate), "total")).isEqualTo(1);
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
        Map<String, Object> firstResult = assertJsonStatus(first, 201);
        long workOrderId = longValue(firstResult, "work_order_id");
        long episodeId = longValue(firstResult, "alarm_episode_id");
        JsonAssertions.assertFields(firstResult,
                "order_no", "WO-20261217-0001", "status", "pending_dispatch",
                "merged", false, "duplicate", false, "dedup_review_status", "none",
                "aggregated", false);

        HttpResponse<String> second = postAlarm(CURRENT_KEY, secondBody, Map.of());
        Map<String, Object> secondResult = assertJsonStatus(second, 200);
        JsonAssertions.assertFields(secondResult,
                "work_order_id", workOrderId, "order_no", "WO-20261217-0001",
                "merged", true, "duplicate", false,
                "dedup_review_status", "none", "dedup_review_reason", null,
                "alarm_episode_id", episodeId, "aggregated", true);

        assertThat(workOrderRepository.allOrders()).hasSize(1);
        assertThat(intakeRepository.equipmentEvents()).hasSize(2);
        assertThat(intakeRepository.equipmentEvents().get(1).event().aggregated()).isTrue();
        assertThat(intakeRepository.equipmentEvents().get(1).event().alarmEpisodeId()).isEqualTo(episodeId);
        assertThat(intakeRepository.equipmentEvents().get(1).event().resultWorkOrderId()).isEqualTo(workOrderId);
        assertThat(intakeRepository.sourceEvents()).hasSize(1);
        assertThat(intakeRepository.sourceEvents()).allSatisfy(event -> {
            assertThat(event.workOrderId()).isEqualTo(workOrderId);
            assertThat(event.dedupReviewStatus()).isEqualTo("none");
            assertThat(event.dedupReviewReason()).isNull();
        });
        assertThat(intakeRepository.findAlarmEpisodeById(episodeId).orElseThrow())
                .satisfies(episode -> {
                    assertThat(episode.occurrenceCount()).isEqualTo(2);
                    assertThat(episode.windowCount()).isEqualTo(2);
                    assertThat(episode.workOrderId()).isEqualTo(workOrderId);
                });
        assertThat(downtimeRepository.downtimes()).hasSize(1);
        assertThat(downtimeRepository.links()).hasSize(1);
        assertThat(downtimeRepository.links().getFirst().relationType()).isEqualTo("primary");
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_CP01_001).orElseThrow().status())
                .isEqualTo("down");
        assertThat(workOrderRepository.statusHistory()).hasSize(1);
        assertThat(workOrderRepository.sequenceFor("20261217")).isEqualTo(1);
        assertThat(auditRecorder.entries()).extracting(AuditEntry::action)
                .containsExactly("work_order.created", "alarm.episode_started");
    }

    @Test
    void alarmEpisodeAggregationWindowSummaryConflictAndNewOrderAfterCancel() throws Exception {
        long workOrderId;
        long episodeId;
        HttpResponse<String> first = postAlarm(CURRENT_KEY,
                alarmBody("CP-01-001", "00000000-0000-4000-8000-000000000401",
                        "2026-12-17T09:00:00+08:00", null, "E057", "排气温度高",
                        "105.5", null, null, true, null, null),
                Map.of("X-Trace-Id", "trace-episode-0001"));
        Map<String, Object> firstBody = assertJsonStatus(first, 201);
        workOrderId = longValue(firstBody, "work_order_id");
        episodeId = longValue(firstBody, "alarm_episode_id");

        HttpResponse<String> second = postAlarm(CURRENT_KEY,
                alarmBody("CP-01-001", "00000000-0000-4000-8000-000000000402",
                        "2026-12-17T09:01:00+08:00", null, "E057", "排气温度高",
                        "105.7", null, null, true, null, null),
                Map.of());
        Map<String, Object> secondBody = assertJsonStatus(second, 200);
        JsonAssertions.assertFields(secondBody,
                "work_order_id", workOrderId, "merged", true, "duplicate", false,
                "dedup_review_status", "none", "dedup_review_reason", null,
                "alarm_episode_id", episodeId, "aggregated", true);
        assertThat(intakeRepository.sourceEvents()).hasSize(1);
        assertThat(intakeRepository.findEquipmentEvent("alarm",
                "00000000-0000-4000-8000-000000000402").orElseThrow().aggregated()).isTrue();
        assertThat(intakeRepository.findAlarmEpisodeById(episodeId).orElseThrow())
                .satisfies(episode -> {
                    assertThat(episode.occurrenceCount()).isEqualTo(2);
                    assertThat(episode.windowCount()).isEqualTo(2);
                    assertThat(episode.windowStartedAt()).isEqualTo(T0);
                });

        clock.setInstant(T0.plusSeconds(300));
        HttpResponse<String> rollover = postAlarm(CURRENT_KEY,
                alarmBody("CP-01-001", "00000000-0000-4000-8000-000000000403",
                        "2026-12-17T09:05:00+08:00", null, "E057", "排气温度高",
                        "106.0", null, null, true, null, null),
                Map.of());
        Map<String, Object> rolloverBody = assertJsonStatus(rollover, 200);
        JsonAssertions.assertFields(rolloverBody,
                "work_order_id", workOrderId, "merged", true, "aggregated", true,
                "alarm_episode_id", episodeId);
        assertThat(intakeRepository.sourceEvents()).hasSize(2);
        com.equipops.intake.IntakeRepository.SourceEventRecord summaryRow = intakeRepository.findSourceEvent(
                "alarm", "00000000-0000-4000-8000-000000000403").orElseThrow();
        DomainAssertions.assertValues(summaryRow.workOrderId(), workOrderId,
                summaryRow.dedupReviewStatus(), "none", summaryRow.dedupReviewReason(), null);
        List<AuditEntry> windowAudits = auditsWithAction("alarm.window_aggregated");
        assertThat(windowAudits).hasSize(1);
        AuditEntry windowAudit = windowAudits.getFirst();
        DomainAssertions.assertValues(windowAudit.objectType(), "alarm_episode",
                windowAudit.objectId(), episodeId);
        DomainAssertions.assertFields(windowAudit.before(),
                "episode_id", episodeId, "window_started_at", T0, "window_count", 2,
                "occurrence_count", 2);
        DomainAssertions.assertFields(windowAudit.after(),
                "episode_id", episodeId, "equipment_id", EQUIPMENT_CP01_001,
                "fault_type_code", "overheat", "work_order_id", workOrderId,
                "window_started_at", T0, "window_count", 2, "occurrence_count", 3,
                "source_event_id", "00000000-0000-4000-8000-000000000403",
                "new_window_started_at", T0.plusSeconds(300), "new_window_count", 1);
        assertThat(intakeRepository.findAlarmEpisodeById(episodeId).orElseThrow())
                .satisfies(episode -> {
                    assertThat(episode.occurrenceCount()).isEqualTo(3);
                    assertThat(episode.windowCount()).isEqualTo(1);
                    assertThat(episode.windowStartedAt()).isEqualTo(T0.plusSeconds(300));
                });

        HttpResponse<String> sameWindow = postAlarm(CURRENT_KEY,
                alarmBody("CP-01-001", "00000000-0000-4000-8000-000000000404",
                        "2026-12-17T09:05:05+08:00", null, "E057", "排气温度高",
                        "106.1", null, null, true, null, null),
                Map.of());
        assertThat(json(sameWindow).get("aggregated")).isEqualTo(true);
        assertThat(intakeRepository.sourceEvents()).hasSize(2);
        assertThat(intakeRepository.findAlarmEpisodeById(episodeId).orElseThrow())
                .satisfies(episode -> {
                    assertThat(episode.occurrenceCount()).isEqualTo(4);
                    assertThat(episode.windowCount()).isEqualTo(2);
                });
        assertThat(auditsWithAction("alarm.window_aggregated")).hasSize(1);

        HttpResponse<String> conflict = postAlarm(CURRENT_KEY,
                alarmBody("CP-01-001", "00000000-0000-4000-8000-000000000405",
                        "2026-12-17T09:05:05+08:00", "overheat", "E057", "同时发现漏油",
                        "106.1", null, null, true, null, null),
                Map.of());
        Map<String, Object> conflictBody = assertJsonStatus(conflict, 200);
        JsonAssertions.assertFields(conflictBody,
                "merged", true, "dedup_review_status", "pending",
                "dedup_review_reason", "content_conflict", "aggregated", false,
                "alarm_episode_id", episodeId);
        assertThat(intakeRepository.sourceEvents()).hasSize(3);
        assertThat(auditsWithAction("work_order.merged")).hasSize(1);
        assertThat(intakeRepository.findAlarmEpisodeById(episodeId).orElseThrow().occurrenceCount())
                .isEqualTo(5);

        HttpResponse<String> cancelled = postJson("/api/work-orders/" + workOrderId + "/cancel",
                "{\"reason\":\"重报取消\"}", supervisorToken, "episode-cancel-0001", Map.of());
        assertThat(cancelled.statusCode()).isEqualTo(200);
        assertThat(workOrderRepository.findById(workOrderId).orElseThrow().status())
                .isEqualTo("cancelled");

        HttpResponse<String> reopened = postAlarm(CURRENT_KEY,
                alarmBody("CP-01-001", "00000000-0000-4000-8000-000000000406",
                        "2026-12-17T09:06:00+08:00", null, "E057", "排气温度高",
                        "106.2", null, null, true, null, null),
                Map.of());
        Map<String, Object> reopenedBody = assertJsonStatus(reopened, 201);
        long reopenedOrderId = longValue(reopenedBody, "work_order_id");
        assertThat(reopenedOrderId).isNotEqualTo(workOrderId);
        JsonAssertions.assertFields(reopenedBody,
                "order_no", "WO-20261217-0002", "status", "pending_dispatch",
                "merged", false, "duplicate", false, "dedup_review_status", "none",
                "dedup_review_reason", null, "alarm_episode_id", episodeId,
                "aggregated", false);
        assertThat(workOrderRepository.allOrders()).hasSize(2);
        assertThat(intakeRepository.sourceEvents()).hasSize(4);
        assertThat(auditsWithAction("alarm.episode_started")).hasSize(1);
        assertThat(auditsWithAction("work_order.created")).hasSize(2);
        assertThat(intakeRepository.findAlarmEpisodeById(episodeId).orElseThrow())
                .satisfies(episode -> {
                    assertThat(episode.workOrderId()).isEqualTo(reopenedOrderId);
                    assertThat(episode.occurrenceCount()).isEqualTo(6);
                    assertThat(episode.windowCount()).isEqualTo(1);
                    assertThat(episode.status()).isEqualTo("active");
                });
    }

    @Test
    void alarmRecoveryCompletesEpisodeIdempotentlyAndEpisodeListFiltersByRoleAndStatus() throws Exception {
        HttpResponse<String> created = postAlarm(CURRENT_KEY,
                alarmBody("CP-01-001", "00000000-0000-4000-8000-000000000701",
                        "2026-12-17T09:00:00+08:00", null, "E057", "排气温度高",
                        "105.5", null, null, true, null, null),
                Map.of());
        Map<String, Object> createdBody = assertJsonStatus(created, 201);
        long workOrderId = longValue(createdBody, "work_order_id");
        long episodeId = longValue(createdBody, "alarm_episode_id");
        String recoveryPath = "/api/integrations/alarms/recovery";
        String recoveryBody = "{\"equipment_code\":\"CP-01-001\",\"fault_type_code\":\"overheat\","
                + "\"source_event_id\":\"00000000-0000-4000-8000-000000000702\","
                + "\"occurred_at\":\"2026-12-17T09:00:00+08:00\"}";

        assertError(postRecovery(null, recoveryBody, Map.of()),
                401, "AUTH_INVALID_CREDENTIALS");
        assertError(postRecovery("wrong-alarm-key", recoveryBody, Map.of()),
                401, "AUTH_INVALID_CREDENTIALS");
        assertThat(auditRecorder.entries()).extracting(AuditEntry::action)
                .contains("alarm.auth_failed");
        assertThat(auditsWithAction("alarm.auth_failed")).hasSize(2);

        for (String invalid : List.of(
                "{}",
                "{\"fault_type_code\":\"overheat\",\"source_event_id\":"
                        + "\"00000000-0000-4000-8000-000000000799\",\"occurred_at\":\"2026-12-17T09:00:00+08:00\"}",
                "{\"equipment_code\":\"CP-01-001\",\"fault_type_code\":\"overheat\","
                        + "\"source_event_id\":\"not-a-uuid\",\"occurred_at\":\"2026-12-17T09:00:00+08:00\"}",
                "{\"equipment_code\":\"CP-01-001\",\"fault_type_code\":\"overheat\","
                        + "\"source_event_id\":\"00000000-0000-4000-8000-000000000799\",\"occurred_at\":\"bad\"}",
                "{\"equipment_code\":\"CP-01-001\",\"fault_type_code\":\"overheat\","
                        + "\"source_event_id\":\"00000000-0000-4000-8000-000000000799\","
                        + "\"occurred_at\":\"2026-12-17T09:06:00+08:00\"}",
                recoveryBody + ",\"extra\":1")) {
            Map<String, Object> body = assertError(postRecovery(CURRENT_KEY, invalid, Map.of()),
                    400, invalid.contains("09:06:00") ? "EVENT_TIME_OUT_OF_RANGE" : "VALIDATION_ERROR");
            assertThat(body.get("code")).isNotNull();
        }
        assertError(postRecovery(CURRENT_KEY,
                recoveryBody.replace("CP-01-001", "CP-99-999"), Map.of()), 404, "NOT_FOUND");
        assertError(postRecovery(CURRENT_KEY,
                recoveryBody.replace("overheat", "unknown_fault"), Map.of()),
                400, "FAULT_TYPE_UNKNOWN");
        assertThat(intakeRepository.equipmentEvents()).hasSize(1);
        assertThat(auditsWithAction("alarm.recovered")).isEmpty();

        HttpResponse<String> recovered = postRecovery(CURRENT_KEY, recoveryBody,
                Map.of("X-Trace-Id", "trace-recovery-0001"));
        assertThat(recovered.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("AlarmRecoveryResponse", recovered.body());
        Map<String, Object> recoveredBody = json(recovered);
        assertThat(recoveredBody.keySet()).containsExactlyInAnyOrder(
                "equipment_code", "fault_type_code", "episode_id", "status",
                "recovered_at", "recovered", "duplicate");
        JsonAssertions.assertFields(recoveredBody,
                "equipment_code", "CP-01-001", "fault_type_code", "overheat",
                "episode_id", episodeId, "status", "recovered",
                "recovered_at", "2026-12-17T01:00:00Z",
                "recovered", true, "duplicate", false);
        assertThat(intakeRepository.equipmentEvents()).hasSize(2);
        var recoveryEvent = intakeRepository.equipmentEvents().stream()
                .map(item -> item.event())
                .filter(event -> "00000000-0000-4000-8000-000000000702".equals(event.sourceEventId()))
                .findFirst().orElseThrow();
        assertThat(recoveryEvent.eventType()).isEqualTo("recovery");
        assertThat(recoveryEvent.alarmEpisodeId()).isEqualTo(episodeId);
        assertThat(recoveryEvent.resultWorkOrderId()).isEqualTo(workOrderId);
        assertThat(recoveryEvent.aggregated()).isFalse();
        assertThat(intakeRepository.findAlarmEpisodeById(episodeId).orElseThrow())
                .satisfies(episode -> {
                    assertThat(episode.status()).isEqualTo("recovered");
                    assertThat(episode.recoveredAt()).isEqualTo(T0);
                    assertThat(episode.recoveryEventId()).isEqualTo("00000000-0000-4000-8000-000000000702");
                });
        List<AuditEntry> recoveryAudits = auditsWithAction("alarm.recovered");
        assertThat(recoveryAudits).hasSize(1);
        AuditEntry recoveryAudit = recoveryAudits.getFirst();
        DomainAssertions.assertValues(recoveryAudit.actorId(), null, recoveryAudit.actorRole(), null,
                recoveryAudit.objectType(), "alarm_episode", recoveryAudit.objectId(), episodeId,
                recoveryAudit.traceId(), "trace-recovery-0001");
        DomainAssertions.assertFields(recoveryAudit.before(),
                "status", "active", "work_order_id", workOrderId, "occurrence_count", 1);
        DomainAssertions.assertFields(recoveryAudit.after(),
                "episode_id", episodeId, "equipment_id", EQUIPMENT_CP01_001,
                "fault_type_code", "overheat", "work_order_id", workOrderId,
                "occurrence_count", 1, "duration_seconds", 0L,
                "started_at", T0, "recovered_at", T0,
                "recovery_event_id", "00000000-0000-4000-8000-000000000702",
                "source_event_id", "00000000-0000-4000-8000-000000000702");
        assertThat(workOrderRepository.findById(workOrderId).orElseThrow().status())
                .isEqualTo("pending_dispatch");
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_CP01_001).orElseThrow().status())
                .isEqualTo("down");
        assertThat(downtimeRepository.downtimes()).hasSize(1);

        HttpResponse<String> replay = postRecovery(CURRENT_KEY, recoveryBody, Map.of());
        Map<String, Object> replayBody = assertJsonStatus(replay, 200);
        JsonAssertions.assertFields(replayBody,
                "episode_id", episodeId, "status", "recovered",
                "recovered_at", "2026-12-17T01:00:00Z",
                "recovered", true, "duplicate", true);
        assertThat(intakeRepository.equipmentEvents()).hasSize(2);
        assertThat(auditsWithAction("alarm.recovered")).hasSize(1);

        assertError(postRecovery(CURRENT_KEY,
                recoveryBody.replace("09:00:00", "09:00:01"), Map.of()),
                409, "SOURCE_EVENT_CONFLICT");
        assertThat(intakeRepository.equipmentEvents()).hasSize(2);

        String noActiveBody = "{\"equipment_code\":\"CP-01-002\",\"fault_type_code\":\"low_pressure\","
                + "\"source_event_id\":\"00000000-0000-4000-8000-000000000703\","
                + "\"occurred_at\":\"2026-12-17T09:00:00+08:00\"}";
        HttpResponse<String> noActive = postRecovery(CURRENT_KEY, noActiveBody, Map.of());
        assertThat(noActive.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("AlarmRecoveryResponse", noActive.body());
        Map<String, Object> noActiveResponse = json(noActive);
        JsonAssertions.assertFields(noActiveResponse,
                "equipment_code", "CP-01-002", "fault_type_code", "low_pressure",
                "episode_id", null, "status", null, "recovered_at", null,
                "recovered", false, "duplicate", false);
        var orphanRecovery = intakeRepository.equipmentEvents().stream()
                .map(item -> item.event())
                .filter(event -> "00000000-0000-4000-8000-000000000703".equals(event.sourceEventId()))
                .findFirst().orElseThrow();
        assertThat(orphanRecovery.eventType()).isEqualTo("recovery");
        assertThat(orphanRecovery.alarmEpisodeId()).isNull();
        assertThat(orphanRecovery.resultWorkOrderId()).isNull();
        HttpResponse<String> noActiveReplay = postRecovery(CURRENT_KEY, noActiveBody, Map.of());
        JsonAssertions.assertFields(json(noActiveReplay),
                "recovered", false, "duplicate", true, "episode_id", null);
        assertThat(auditsWithAction("alarm.recovered")).hasSize(1);

        HttpResponse<String> secondAlarm = postAlarm(CURRENT_KEY,
                alarmBody("CP-02-001", "00000000-0000-4000-8000-000000000801",
                        "2026-12-17T09:00:00+08:00", null, "E058", "振动异常",
                        null, "8.1", null, false, null, null),
                Map.of());
        Map<String, Object> secondAlarmBody = assertJsonStatus(secondAlarm, 201);
        long secondEpisodeId = longValue(secondAlarmBody, "alarm_episode_id");
        long secondOrderId = longValue(secondAlarmBody, "work_order_id");

        String listPath = "/api/alarm-episodes";
        assertThat(get(listPath, null).statusCode()).isEqualTo(401);
        for (String forbidden : List.of(operatorToken, technicianToken, storekeeperToken)) {
            assertError(get(listPath, forbidden), 403, "FORBIDDEN");
        }
        for (String invalidQuery : List.of("?status=bad", "?equipment_id=0", "?page=0", "?size=101")) {
            assertError(get(listPath + invalidQuery, supervisorToken), 400, "VALIDATION_ERROR");
        }
        HttpResponse<String> all = get(listPath, supervisorToken);
        assertThat(all.statusCode()).isEqualTo(200);
        OpenApiSchemaValidator.validate("AlarmEpisodeListResponse", all.body());
        Map<String, Object> allBody = json(all);
        assertThat(allBody.keySet()).containsExactlyInAnyOrder("items", "page", "size", "total");
        JsonAssertions.assertFields(allBody, "page", 1, "size", 20, "total", 2);
        List<?> allItems = (List<?>) allBody.get("items");
        assertThat(allItems).hasSize(2);
        Map<String, Object> recoveredItem = allItems.stream().map(this::map)
                .filter(item -> longValue(item, "id") == episodeId).findFirst().orElseThrow();
        JsonAssertions.assertFields(recoveredItem,
                "id", episodeId, "equipment_id", EQUIPMENT_CP01_001,
                "asset_code", "CP-01-001", "fault_type_code", "overheat",
                "fault_type_name", "排气温度高", "work_order_id", workOrderId,
                "order_no", "WO-20261217-0001", "status", "recovered",
                "started_at", "2026-12-17T01:00:00Z", "last_seen_at", "2026-12-17T01:00:00Z",
                "recovered_at", "2026-12-17T01:00:00Z", "occurrence_count", 1,
                "window_started_at", "2026-12-17T01:00:00Z", "window_count", 1);
        Map<String, Object> activeItem = allItems.stream().map(this::map)
                .filter(item -> longValue(item, "id") == secondEpisodeId).findFirst().orElseThrow();
        JsonAssertions.assertFields(activeItem,
                "equipment_id", EQUIPMENT_CP02_001, "asset_code", "CP-02-001",
                "fault_type_code", "vibration", "fault_type_name", "振动异常",
                "work_order_id", secondOrderId, "status", "active",
                "recovered_at", null);
        HttpResponse<String> recoveredOnly = get(listPath + "?status=recovered", supervisorToken);
        Map<String, Object> recoveredOnlyBody = json(recoveredOnly);
        JsonAssertions.assertFields(recoveredOnlyBody, "total", 1);
        assertThat(longValue(map(((List<?>) recoveredOnlyBody.get("items")).getFirst()), "id"))
                .isEqualTo(episodeId);
        HttpResponse<String> activeOnly = get(listPath + "?status=active", supervisorToken);
        Map<String, Object> activeOnlyBody = json(activeOnly);
        JsonAssertions.assertFields(activeOnlyBody, "total", 1);
        assertThat(longValue(map(((List<?>) activeOnlyBody.get("items")).getFirst()), "id"))
                .isEqualTo(secondEpisodeId);
        HttpResponse<String> filterByEquipment = get(
                listPath + "?equipment_id=" + EQUIPMENT_CP01_001 + "&status=recovered",
                supervisorToken);
        JsonAssertions.assertFields(json(filterByEquipment), "total", 1);
        HttpResponse<String> otherEquipment = get(
                listPath + "?equipment_id=" + EQUIPMENT_CP01_002 + "&status=recovered",
                supervisorToken);
        JsonAssertions.assertFields(json(otherEquipment), "total", 0);
        HttpResponse<String> pageTwo = get(listPath + "?page=2&size=1", supervisorToken);
        Map<String, Object> pageTwoBody = json(pageTwo);
        JsonAssertions.assertFields(pageTwoBody, "page", 2, "size", 1, "total", 2);
        assertThat((List<?>) pageTwoBody.get("items")).hasSize(1);
        Map<String, Object> emptyPage = json(get(listPath + "?page=3&size=1", supervisorToken));
        assertThat((List<?>) emptyPage.get("items")).isEmpty();
    }

    private HttpResponse<String> postRecovery(String key, String body, Map<String, String> headers)
            throws Exception {
        Map<String, String> merged = new java.util.LinkedHashMap<>(headers);
        if (key != null) {
            merged.put("X-Alarm-Key", key);
        }
        return postJson("/api/integrations/alarms/recovery", body, merged, null);
    }

    private long sourceEventId(String sourceType, String sourceEventId) {
        return intakeRepository.findSourceEvent(sourceType, sourceEventId).orElseThrow().id();
    }

    private String v07AlarmBody(String sourceEventId) {
        return AlarmRequestBodies.v07AlarmBody(jsonMapper, sourceEventId);
    }

    private String alarmBody(String equipmentCode, String sourceEventId, String occurredAt,
                             String faultTypeCode, String alarmCode, String rawFaultText,
                             String temperatureC, String vibrationMmS, String currentA,
                             boolean isDowntime, String priority, String title) {
        return AlarmRequestBodies.alarmBody(jsonMapper, equipmentCode, sourceEventId, occurredAt,
                faultTypeCode, alarmCode, rawFaultText, temperatureC, vibrationMmS, currentA,
                isDowntime, priority, title);
    }

    private String simulatedBody(String occurredAt, String alarmCode, String temperatureC) {
        return AlarmRequestBodies.simulatedBody(jsonMapper, occurredAt, alarmCode, temperatureC);
    }

    private Map<String, Object> assertJsonStatus(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).isEqualTo(status);
        return json(response);
    }

    private static void assertStatus(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).isEqualTo(status);
    }

    private Map<String, Object> assertTraceError(HttpResponse<String> response, int status, String code) {
        Map<String, Object> body = assertError(response, status, code);
        assertTraceEnvelope(response, body);
        return body;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseMap(String json) {
        return jsonMapper.readValue(json, Map.class);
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
}
