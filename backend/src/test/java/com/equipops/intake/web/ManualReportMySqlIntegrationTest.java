package com.equipops.intake.web;

import static com.equipops.testsupport.TestValues.*;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import com.equipops.shared.canonical.HashService;
import com.equipops.shared.security.Role;
import com.equipops.testsupport.MySqlTestSupport;
import com.equipops.testsupport.MutableClock;
import com.equipops.testsupport.JsonAssertions;
import com.equipops.testsupport.JdbcRowAssertions;
import org.springframework.beans.factory.ObjectProvider;
import com.equipops.workorder.MyBatisWorkOrderRepository;
import com.equipops.workorder.mapper.WorkOrderMapper;
import com.equipops.workorder.WorkOrderRepository.NewWorkOrder;
import com.equipops.workorder.WorkOrderRepository.WorkOrderRecord;

/**
 * Real MySQL 8.4 verification of manual report intake: transaction atomicity,
 * order number row locking, event payload hashes, merge/dedup review rules,
 * downtime links and concurrent C-06/C-17 creation. Skipped when Docker is
 * not available.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "JWT_SECRET=mysql-intake-jwt-secret-at-least-32-bytes-long"
        })
@Import({ManualReportMySqlIntegrationTest.TestClockConfig.class,
        ManualReportMySqlIntegrationTest.RacingRepositoryConfig.class})
class ManualReportMySqlIntegrationTest extends MySqlTestSupport {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("equipops")
            .withUsername("equipops")
            .withPassword("equipops_test");

    @DynamicPropertySource
    static void mysqlProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
    }

    @Autowired
    private MutableClock clock;

    @Autowired
    private RacingWorkOrderRepository racingWorkOrderRepository;

    private long openingAuditId;

    @BeforeEach
    void resetDatabaseAndClock() throws Exception {
        clock.setInstant(T0);
        cleanupBusinessRows();
        seedDatabase();
        assertThat(count("audit_log")).isEqualTo(1);
        assertThat(countWhere("audit_log", "action = 'spare_part.received'")).isEqualTo(1);
        openingAuditId = jdbcTemplate.queryForObject(
                "select id from audit_log where action = 'spare_part.received'", Long.class);
    }

    @Test
    void createManualReportPersistsAllRowsAndSupportsIdempotentReplayAndConflict() throws Exception {
        long operatorId = userId("operator1");
        long equipmentId = equipmentId("CP-01-001");
        String token = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        String body = reportBody(equipmentId, "overheat", "空压机排气温度高",
                true, "2026-12-17T09:00:00+08:00", null, null);

        HttpResponse<String> response = postManual(
                "mysql-create-0001", body, token, Map.of("X-Trace-Id", "trace-mysql-0001"));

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
                "dedup_review_status", "none", "dedup_review_reason", null,
                "alarm_episode_id", null, "aggregated", false);

        Map<String, Object> workOrder = jdbcTemplate.queryForMap(
                "select * from work_order where id = ?", workOrderId);
        JdbcRowAssertions.assertFields(workOrder,
                "order_no", "WO-20261217-0001", "equipment_id", equipmentId,
                "equipment_type", "air_compressor", "sla_class", "A",
                "source_type", "manual_report", "source_fault_code", null,
                "fault_type_code", "overheat", "priority", "urgent",
                "status", "pending_dispatch", "title", "CP-01-001 排气温度高",
                "description", "空压机排气温度高", "is_downtime", true,
                "reporter_id", operatorId, "assigned_to", null,
                "accepted_at", null,
                "due_response_at", T0.plusSeconds(30 * 60), "due_resolve_at", T0.plusSeconds(240 * 60),
                "response_sla_result", "pending", "resolve_sla_result", "pending",
                "dedup_key", equipmentId + ":overheat",
                "active_dedup_key", equipmentId + ":overheat",
                "created_at", T0, "updated_at", T0);

        Map<String, Object> event = jdbcTemplate.queryForMap(
                "select * from equipment_event where source_type = 'manual_report' and source_event_id = ?",
                sourceEventId);
        long equipmentEventId = longValue(event, "id");
        JdbcRowAssertions.assertFields(event,
                "equipment_id", equipmentId, "source_type", "manual_report",
                "event_type", "report", "occurred_at", T0,
                "received_at", T0, "created_at", T0);
        Map<String, Object> expectedPayload = new LinkedHashMap<>();
        expectedPayload.put("equipment_id", equipmentId);
        expectedPayload.put("fault_type_code", "overheat");
        expectedPayload.put("description", "空压机排气温度高");
        expectedPayload.put("is_downtime", true);
        expectedPayload.put("reporter_id", operatorId);
        String expectedPayloadJson = jsonMapper.writeValueAsString(expectedPayload);
        String expectedPayloadHash = HashService.payloadHash(expectedPayloadJson);
        assertThat(event.get("payload_hash")).isEqualTo(expectedPayloadHash);
        String storedPayloadText = jsonText(event.get("payload"));
        assertThat(HashService.payloadHash(storedPayloadText)).isEqualTo(expectedPayloadHash);
        Map<String, Object> storedPayload = parseJson(event.get("payload"));
        assertThat(storedPayload.keySet()).containsExactlyInAnyOrder(
                "equipment_id", "fault_type_code", "description", "is_downtime", "reporter_id");
        JsonAssertions.assertFields(storedPayload,
                "equipment_id", equipmentId, "fault_type_code", "overheat",
                "description", "空压机排气温度高", "is_downtime", true,
                "reporter_id", operatorId);

        Map<String, Object> sourceEvent = jdbcTemplate.queryForMap(
                "select * from work_order_source_event where source_type = 'manual_report' and source_event_id = ?",
                sourceEventId);
        JdbcRowAssertions.assertFields(sourceEvent,
                "work_order_id", workOrderId, "equipment_event_id", equipmentEventId,
                "source_type", "manual_report", "event_type", "report",
                "event_time", T0, "payload_hash", expectedPayloadHash,
                "dedup_review_status", "none", "dedup_review_reason", null,
                "created_at", T0);

        List<Map<String, Object>> histories = jdbcTemplate.queryForList(
                "select * from work_order_status_history where work_order_id = ?", workOrderId);
        assertThat(histories).hasSize(1);
        Map<String, Object> history = histories.getFirst();
        JdbcRowAssertions.assertFields(history,
                "from_status", null, "to_status", "pending_dispatch",
                "operator_id", operatorId, "entered_at", T0, "left_at", null);

        List<Map<String, Object>> downtimes = jdbcTemplate.queryForList(
                "select * from downtime where equipment_id = ? and status = 'active'", equipmentId);
        assertThat(downtimes).hasSize(1);
        Map<String, Object> downtime = downtimes.getFirst();
        long downtimeId = longValue(downtime, "id");
        JdbcRowAssertions.assertFields(downtime,
                "started_at", T0, "reason", "排气温度高",
                "source", "manual_report", "status", "active");
        Map<String, Object> downtimeLink = jdbcTemplate.queryForMap(
                "select * from downtime_work_order where downtime_id = ? and work_order_id = ?",
                downtimeId, workOrderId);
        assertThat(downtimeLink.get("relation_type")).isEqualTo("primary");
        assertThat(equipmentStatus(equipmentId)).isEqualTo("down");

        Map<String, Object> audit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'work_order.created' and object_id = ?", workOrderId);
        JdbcRowAssertions.assertFields(audit,
                "actor_id", operatorId, "actor_role", "operator",
                "object_type", "work_order", "trace_id", "trace-mysql-0001",
                "created_at", T0);
        assertThat((String) audit.get("ip")).isNotBlank();
        assertThat(jdbcTemplate.queryForObject(
                "select `before` from audit_log where action = 'work_order.created' and object_id = ?",
                String.class, workOrderId)).isNull();
        Map<String, Object> auditAfter = parseJson(audit.get("after"));
        assertThat(auditAfter.keySet()).containsExactlyInAnyOrder(
                "order_no", "status", "equipment_id", "fault_type_code", "source_type",
                "reporter_id", "priority", "is_downtime", "downtime_id", "downtime_role");
        JsonAssertions.assertFields(auditAfter,
                "order_no", "WO-20261217-0001", "status", "pending_dispatch",
                "equipment_id", equipmentId, "fault_type_code", "overheat",
                "source_type", "manual_report", "reporter_id", operatorId,
                "priority", "urgent", "is_downtime", true,
                "downtime_id", downtimeId, "downtime_role", "primary");

        Map<String, Object> sequence = jdbcTemplate.queryForMap(
                "select * from work_order_no_seq where biz_date = '20261217'");
        assertThat(intValue(sequence, "last_seq")).isEqualTo(1);

        Map<String, Object> idempotency = jdbcTemplate.queryForMap(
                "select * from idempotency_record where actor_id = ? and endpoint = 'POST /api/work-orders' "
                        + "and idempotency_key = 'mysql-create-0001'", operatorId);
        assertThat(idempotency.get("state")).isEqualTo("completed");
        // Independently computed fixed expectation (seeded CP-01-001 id is deterministic; reference hash outside HashService).
        assertThat(idempotency.get("request_hash"))
                .isEqualTo("6f095c4de22945cf76f9afb68a74afb8827800f7af0bf4ea56f9673f36aff5c2");
        assertThat(intValue(idempotency, "response_status")).isEqualTo(201);
        assertThat(jsonText(idempotency.get("response_body"))).contains("WO-20261217-0001");
        JdbcRowAssertions.assertFields(idempotency, "completed_at", T0, "expires_at", T0.plusSeconds(86400));
        assertThat((String) idempotency.get("owner_token")).matches("[A-Za-z0-9_-]{22}");

        String reorderedBody = "{\"occurred_at\":\"2026-12-17T09:00:00+08:00\",\"is_downtime\":true,"
                + "\"description\":\"空压机排气温度高\",\"fault_type_code\":\"overheat\","
                + "\"equipment_id\":" + equipmentId + "}";
        HttpResponse<String> replay = postManual("mysql-create-0001", reorderedBody, token, Map.of());
        Map<String, Object> replayBody = assertJsonStatus(replay, 201);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(replayBody).isEqualTo(responseBody);
        assertTableCounts(
                "work_order", 1, "equipment_event", 1,
                "work_order_source_event", 1, "work_order_status_history", 1,
                "downtime", 1, "downtime_work_order", 1);
        assertThat(newAuditCount()).isEqualTo(1);
        assertThat(lastSeq()).isEqualTo(1);

        HttpResponse<String> conflict = postManual("mysql-create-0001",
                reportBody(equipmentId, "overheat", "不同内容", true, "2026-12-17T09:00:00+08:00", null, null),
                token, Map.of());
        assertError(conflict, 409, "IDEMPOTENCY_KEY_CONFLICT");
        assertTableCounts("work_order", 1, "equipment_event", 1);

        HttpResponse<String> missingKey = postManual(null, body, token, Map.of());
        assertError(missingKey, 400, "IDEMPOTENCY_KEY_REQUIRED");
        assertTableCounts("work_order", 1, "idempotency_record", 1);
    }

    @Test
    void mergeRulesDedupReasonsAndDowntimeLinksPersistInMysql() throws Exception {
        long operatorId = userId("operator1");
        long equipmentId = equipmentId("CP-01-001");
        String token = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");

        HttpResponse<String> created = postManual("mysql-merge-0001",
                reportBody(equipmentId, "overheat", "初始高温", true, null, null, null), token, Map.of());
        Map<String, Object> createdBody = assertJsonStatus(created, 201);
        long workOrderId = longValue(createdBody, "work_order_id");

        HttpResponse<String> withinWindow = postManual("mysql-merge-0002",
                reportBody(equipmentId, "overheat", "仍高温", true,
                        "2026-12-17T09:02:00+08:00", null, null),
                token, Map.of());
        Map<String, Object> withinBody = assertJsonStatus(withinWindow, 200);
        JsonAssertions.assertFields(withinBody,
                "work_order_id", workOrderId, "order_no", "WO-20261217-0001",
                "merged", true, "duplicate", false,
                "dedup_review_status", "none", "dedup_review_reason", null);
        assertThat(withinBody.get("source_event_id")).isNotEqualTo(createdBody.get("source_event_id"));

        HttpResponse<String> over300 = postManual("mysql-merge-0003",
                reportBody(equipmentId, "overheat", "早于建单时间", false,
                        "2026-12-17T08:59:59+08:00", null, null),
                token, Map.of());
        Map<String, Object> over300Body = assertJsonStatus(over300, 200);
        JsonAssertions.assertFields(over300Body,
                "work_order_id", workOrderId, "dedup_review_status", "pending",
                "dedup_review_reason", "over_300s");

        HttpResponse<String> contentConflict = postManual("mysql-merge-0004",
                reportBody(equipmentId, "overheat", "设备高温，同时发现漏油", false,
                        "2026-12-17T09:00:00+08:00", null, null),
                token, Map.of());
        Map<String, Object> conflictBody = assertJsonStatus(contentConflict, 200);
        JsonAssertions.assertFields(conflictBody,
                "work_order_id", workOrderId, "dedup_review_status", "pending",
                "dedup_review_reason", "content_conflict");

        assertTableCounts(
                "work_order", 1, "equipment_event", 4,
                "work_order_source_event", 4, "downtime", 1, "downtime_work_order", 1);
        assertThat(countWhere("work_order_source_event", "work_order_id = " + workOrderId))
                .isEqualTo(4);
        Instant backdated = jdbcTemplate.queryForObject(
                "select started_at from downtime where equipment_id = ? and status = 'active'",
                (resultSet, rowNumber) -> timestamp(resultSet.getObject(1, LocalDateTime.class)),
                equipmentId);
        assertThat(backdated).isEqualTo(Instant.parse("2026-12-17T00:59:59Z"));
        assertThat(lastSeq()).isEqualTo(1);

        List<Map<String, Object>> audits = jdbcTemplate.queryForList(
                "select * from audit_log where id <> ? order by id", openingAuditId);
        assertThat(audits).hasSize(4);
        assertThat(audits.stream().map(row -> row.get("action")).toList())
                .containsExactly("work_order.created", "work_order.merged",
                        "work_order.merged", "work_order.merged");
        Map<String, Object> over300AuditAfter = parseJson(audits.get(2).get("after"));
        JsonAssertions.assertFields(over300AuditAfter,
                "dedup_review_status", "pending", "dedup_review_reason", "over_300s");
        Map<String, Object> over300AuditBefore = parseJson(audits.get(2).get("before"));
        JsonAssertions.assertFields(over300AuditBefore, "work_order_id", workOrderId, "status", "pending_dispatch");
        Map<String, Object> conflictAuditAfter = parseJson(audits.get(3).get("after"));
        assertThat(conflictAuditAfter.get("dedup_review_reason")).isEqualTo("content_conflict");

        HttpResponse<String> secondFault = postManual("mysql-merge-0005",
                reportBody(equipmentId, "noise", "同时异响", false, null, null, null), token, Map.of());
        Map<String, Object> secondBody = assertJsonStatus(secondFault, 201);
        long secondWorkOrderId = longValue(secondBody, "work_order_id");
        assertThat(secondWorkOrderId).isNotEqualTo(workOrderId);
        assertThat(secondBody.get("order_no")).isEqualTo("WO-20261217-0002");
        assertTableCounts("work_order", 2, "downtime", 1);
        List<Map<String, Object>> links = jdbcTemplate.queryForList(
                "select work_order_id, relation_type from downtime_work_order order by id");
        assertThat(links).hasSize(2);
        assertThat(links).anySatisfy(link -> {
            assertThat(longValue(link, "work_order_id")).isEqualTo(workOrderId);
            assertThat(link.get("relation_type")).isEqualTo("primary");
        });
        assertThat(links).anySatisfy(link -> {
            assertThat(longValue(link, "work_order_id")).isEqualTo(secondWorkOrderId);
            assertThat(link.get("relation_type")).isEqualTo("linked");
        });
        assertThat(equipmentStatus(equipmentId)).isEqualTo("down");

        Map<String, Object> secondCreatedAfter = parseJson(jdbcTemplate.queryForMap(
                "select `after` from audit_log where action = 'work_order.created' and object_id = ?",
                secondWorkOrderId).get("after"));
        JsonAssertions.assertFields(secondCreatedAfter, "downtime_role", "linked", "is_downtime", false);
    }

    @Test
    void timeWindowRolesScopeFaultTypeValidationAndRetryCleanupInMysql() throws Exception {
        long operatorId = userId("operator1");
        long technicianId = userId("technician1");
        long storekeeperId = userId("storekeeper1");
        long equipment1 = equipmentId("CP-01-001");
        long equipment2 = equipmentId("CP-01-002");
        long otherWorkshopEquipment = equipmentId("CP-02-001");
        String operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        String technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        String storekeeperToken = token(storekeeperId, "storekeeper1", Role.STOREKEEPER, null);

        HttpResponse<String> tooEarly = postManual("mysql-invalid-0001",
                reportBody(equipment1, "overheat", "过早", true, "2026-12-16T00:59:59Z", null, null),
                operatorToken, Map.of());
        assertError(tooEarly, 400, "EVENT_TIME_OUT_OF_RANGE");
        HttpResponse<String> tooLate = postManual("mysql-invalid-0002",
                reportBody(equipment1, "overheat", "过晚", true, "2026-12-17T01:05:01Z", null, null),
                operatorToken, Map.of());
        assertError(tooLate, 400, "EVENT_TIME_OUT_OF_RANGE");

        HttpResponse<String> unknownFault = postManual("mysql-invalid-0003",
                reportBody(equipment1, "not_exists", "未知类型", false, null, null, null),
                operatorToken, Map.of());
        assertError(unknownFault, 400, "FAULT_TYPE_UNKNOWN");

        HttpResponse<String> missingFault = postManual("mysql-invalid-0004",
                "{\"equipment_id\":" + equipment1 + ",\"description\":\"缺少类型\"}",
                operatorToken, Map.of());
        assertError(missingFault, 400, "VALIDATION_ERROR");

        HttpResponse<String> offsetMissing = postManual("mysql-invalid-0005",
                reportBody(equipment1, "overheat", "无偏移", false, "2026-12-17T09:00:00", null, null),
                operatorToken, Map.of());
        assertError(offsetMissing, 400, "VALIDATION_ERROR");

        HttpResponse<String> outOfScope = postManual("mysql-invalid-0006",
                reportBody(otherWorkshopEquipment, "overheat", "跨车间", false, null, null, null),
                operatorToken, Map.of());
        assertError(outOfScope, 404, "NOT_FOUND");

        HttpResponse<String> forbidden = postManual("mysql-invalid-0007",
                reportBody(equipment1, "overheat", "备件员", false, null, null, null),
                storekeeperToken, Map.of());
        assertError(forbidden, 403, "FORBIDDEN");

        HttpResponse<String> missingKey = postManual(null,
                reportBody(equipment1, "overheat", "无幂等键", false, null, null, null),
                operatorToken, Map.of());
        assertError(missingKey, 400, "IDEMPOTENCY_KEY_REQUIRED");

        assertTableCounts(
                "work_order", 0, "equipment_event", 0, "work_order_source_event", 0,
                "work_order_status_history", 0, "downtime", 0, "downtime_work_order", 0,
                "work_order_no_seq", 0, "idempotency_record", 0);
        assertThat(newAuditCount()).isZero();
        assertThat(equipmentStatus(equipment1)).isEqualTo("running");

        HttpResponse<String> earliestAllowed = postManual("mysql-window-0001",
                reportBody(equipment1, "overheat", "恰好最早", true, "2026-12-16T01:00:00Z", null, null),
                operatorToken, Map.of());
        Map<String, Object> earliestBody = assertJsonStatus(earliestAllowed, 201);
        assertThat(occurredAt(stringValue(earliestBody, "source_event_id")))
                .isEqualTo(Instant.parse("2026-12-16T01:00:00Z"));
        assertThat(activeDowntimeStartedAt(equipment1))
                .isEqualTo(Instant.parse("2026-12-16T01:00:00Z"));

        HttpResponse<String> retryFailed = postManual("mysql-window-0002",
                reportBody(equipment2, "noise", "超窗失败", false, "2026-12-16T00:59:59Z", null, null),
                operatorToken, Map.of());
        assertError(retryFailed, 400, "EVENT_TIME_OUT_OF_RANGE");
        assertThat(count("idempotency_record")).isEqualTo(1);
        HttpResponse<String> latestAllowed = postManual("mysql-window-0002",
                reportBody(equipment2, "noise", "恰好最晚", true, "2026-12-17T01:05:00Z", null, null),
                operatorToken, Map.of());
        Map<String, Object> latestBody = assertJsonStatus(latestAllowed, 201);
        assertThat(count("idempotency_record")).isEqualTo(2);
        assertThat(occurredAt(stringValue(latestBody, "source_event_id")))
                .isEqualTo(Instant.parse("2026-12-17T01:05:00Z"));
        assertThat(activeDowntimeStartedAt(equipment2))
                .isEqualTo(Instant.parse("2026-12-17T01:00:00Z"));

        HttpResponse<String> technicianOtherWorkshop = postManual("mysql-window-0003",
                reportBody(otherWorkshopEquipment, "overheat", "维修工跨车间", false, null, null, null),
                technicianToken, Map.of());
        assertThat(technicianOtherWorkshop.statusCode()).isEqualTo(201);
    }

    @Test
    void concurrentIntakeCreatesSingleOpenWorkOrderAndSingleDowntimeInMysql() throws Exception {
        long operatorId = userId("operator1");
        long equipmentId = equipmentId("CP-01-001");
        String token = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        int concurrency = 10;
        List<HttpResponse<String>> responses = runConcurrently(concurrency, index -> {
            String key = "mysql-concurrent-" + String.format("%02d", index);
            return () -> postManual(key,
                    reportBody(equipmentId, "overheat", "并发报修", true, null, null, null),
                    token, Map.of());
        });

        long createdCount = responses.stream().filter(response -> response.statusCode() == 201).count();
        long mergedCount = responses.stream().filter(response -> response.statusCode() == 200).count();
        assertThat(createdCount).isEqualTo(1);
        assertThat(mergedCount).isEqualTo(concurrency - 1);
        List<Long> workOrderIds = new ArrayList<>();
        for (HttpResponse<String> response : responses) {
            Map<String, Object> body = json(response);
            assertThat(body.get("order_no")).isEqualTo("WO-20261217-0001");
            workOrderIds.add(longValue(body, "work_order_id"));
        }
        assertThat(workOrderIds).allMatch(id -> id.equals(workOrderIds.getFirst()));

        assertTableCounts(
                "work_order", 1, "equipment_event", concurrency,
                "work_order_source_event", concurrency, "work_order_status_history", 1,
                "downtime", 1, "downtime_work_order", 1);
        assertThat(jdbcTemplate.queryForObject(
                "select relation_type from downtime_work_order", String.class)).isEqualTo("primary");
        assertThat(auditCount("work_order.created")).isEqualTo(1);
        assertThat(auditCount("work_order.merged")).isEqualTo(concurrency - 1);
        assertThat(lastSeq()).isEqualTo(1);
        assertThat(countWhere("idempotency_record", "state = 'completed'")).isEqualTo(concurrency);
        assertThat(equipmentStatus(equipmentId)).isEqualTo("down");
    }

    @Test
    void concurrentDifferentFaultsShareOneActiveDowntimeWithEarliestStartInMysql() throws Exception {
        long operatorId = userId("operator1");
        long equipmentId = equipmentId("CP-01-001");
        String token = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        List<HttpResponse<String>> responses = runConcurrently(2, index -> {
            if (index == 0) {
                return () -> postManual("mysql-fault-0001",
                        reportBody(equipmentId, "overheat", "高温", true,
                                "2026-12-17T08:59:00+08:00", null, null),
                        token, Map.of());
            }
            return () -> postManual("mysql-fault-0002",
                    reportBody(equipmentId, "noise", "异响", true,
                            "2026-12-17T08:58:00+08:00", null, null),
                    token, Map.of());
        });
        HttpResponse<String> overheat = responses.get(0);
        HttpResponse<String> noise = responses.get(1);
        assertThat(overheat.statusCode()).isEqualTo(201);
        assertThat(noise.statusCode()).isEqualTo(201);
        assertThat(json(overheat).get("order_no")).isNotEqualTo(json(noise).get("order_no"));

        assertTableCounts("work_order", 2, "downtime", 1);
        Map<String, Object> downtime = jdbcTemplate.queryForMap(
                "select * from downtime where equipment_id = ? and status = 'active'", equipmentId);
        JdbcRowAssertions.assertFields(downtime, "started_at", Instant.parse("2026-12-17T00:58:00Z"));
        long downtimeId = longValue(downtime, "id");
        List<String> relations = jdbcTemplate.queryForList(
                "select relation_type from downtime_work_order where downtime_id = ? order by id",
                String.class, downtimeId);
        assertThat(relations).containsExactlyInAnyOrder("primary", "linked");
        assertThat(equipmentStatus(equipmentId)).isEqualTo("down");
        List<Map<String, Object>> createdAudits = jdbcTemplate.queryForList(
                "select `after` from audit_log where action = 'work_order.created' order by id");
        assertThat(createdAudits).hasSize(2);
        List<Object> downtimeRoles = new ArrayList<>();
        for (Map<String, Object> row : createdAudits) {
            Map<String, Object> after = parseJson(row.get("after"));
            assertThat(longValue(after, "downtime_id")).isEqualTo(downtimeId);
            downtimeRoles.add(after.get("downtime_role"));
        }
        assertThat(downtimeRoles).containsExactlyInAnyOrder("primary", "linked");
    }

    private Map<String, Object> assertJsonStatus(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).isEqualTo(status);
        return json(response);
    }

    private void assertTableCounts(Object... tableCountPairs) {
        for (int index = 0; index < tableCountPairs.length; index += 2) {
            String table = (String) tableCountPairs[index];
            int expected = (Integer) tableCountPairs[index + 1];
            assertThat(count(table)).as(table).isEqualTo(expected);
        }
    }

    private int auditCount(String action) {
        return countWhere("audit_log", "action = '" + action + "'");
    }

    private int newAuditCount() {
        return countWhere("audit_log", "id <> " + openingAuditId);
    }

    private Integer lastSeq() {
        return jdbcTemplate.queryForObject(
                "select last_seq from work_order_no_seq where biz_date = '20261217'", Integer.class);
    }

    private String equipmentStatus(long equipmentId) {
        return jdbcTemplate.queryForObject(
                "select status from equipment where id = ?", String.class, equipmentId);
    }

    private Instant occurredAt(String sourceEventId) {
        return timestamp(jdbcTemplate.queryForObject(
                "select occurred_at from equipment_event where source_event_id = ?",
                LocalDateTime.class, sourceEventId));
    }

    private Instant activeDowntimeStartedAt(long equipmentId) {
        return timestamp(jdbcTemplate.queryForObject(
                "select started_at from downtime where equipment_id = ? and status = 'active'",
                LocalDateTime.class, equipmentId));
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

    @Test
    void duplicateActiveDedupKeyRaceUpdatesEquipmentEventTimesInMysql() throws Exception {
        long operatorId = userId("operator1");
        long equipmentId = equipmentId("CP-01-001");
        String token = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        String existingOrderNo = "WO-20261217-9001";
        jdbcTemplate.update("insert into work_order "
                        + "(order_no, equipment_id, equipment_type, sla_class, source_type, fault_type_code, "
                        + "priority, status, title, dedup_key, created_at, updated_at) "
                        + "values (?, ?, 'air_compressor', 'A', 'manual_report', 'overheat', "
                        + "'urgent', 'pending_dispatch', '并发前已开放工单', ?, ?, ?)",
                existingOrderNo, equipmentId, equipmentId + ":overheat",
                LocalDateTime.ofInstant(T0, ZoneOffset.UTC), LocalDateTime.ofInstant(T0, ZoneOffset.UTC));
        long existingOrderId = jdbcTemplate.queryForObject(
                "select id from work_order where order_no = ?", Long.class, existingOrderNo);
        Instant finalTime = T0.plusSeconds(45);

        racingWorkOrderRepository.armHiddenOpenLookup(finalTime);
        HttpResponse<String> response;
        try {
            response = postManual("mysql-dedup-race-0001",
                    reportBody(equipmentId, "overheat", "并发重复报修", false, null, null, null),
                    token, Map.of());
        } finally {
            racingWorkOrderRepository.disarm();
        }

        Map<String, Object> body = assertJsonStatus(response, 200);
        JsonAssertions.assertFields(body, "work_order_id", existingOrderId,
                "order_no", existingOrderNo, "status", "pending_dispatch",
                "merged", true, "duplicate", false,
                "dedup_review_status", "none", "dedup_review_reason", null);
        assertThat(racingWorkOrderRepository.hiddenLookups()).isEqualTo(1);

        assertTableCounts("work_order", 1, "equipment_event", 1,
                "work_order_source_event", 1, "downtime", 0, "downtime_work_order", 0);
        Map<String, Object> eventRow = jdbcTemplate.queryForMap(
                "select occurred_at, received_at, created_at from equipment_event");
        assertThat(timestamp(eventRow.get("occurred_at"))).isEqualTo(finalTime);
        assertThat(timestamp(eventRow.get("received_at"))).isEqualTo(finalTime);
        assertThat(timestamp(eventRow.get("created_at"))).isEqualTo(finalTime);
        Map<String, Object> sourceEventRow = jdbcTemplate.queryForMap(
                "select work_order_id, event_time from work_order_source_event");
        JdbcRowAssertions.assertFields(sourceEventRow, "work_order_id", existingOrderId);
        assertThat(timestamp(sourceEventRow.get("event_time"))).isEqualTo(finalTime);
        Map<String, Object> mergeAudit = jdbcTemplate.queryForMap(
                "select created_at from audit_log where action = 'work_order.merged' and object_id = ?",
                existingOrderId);
        assertThat(timestamp(mergeAudit.get("created_at"))).isEqualTo(finalTime);
        assertThat(lastSeq()).isEqualTo(1);
    }

    private HttpResponse<String> postManual(String idempotencyKey, String body, String bearerToken,
                                            Map<String, String> headers) throws Exception {
        return postJson("/api/work-orders", body, bearerToken, idempotencyKey, headers);
    }

    static class RacingWorkOrderRepository extends MyBatisWorkOrderRepository {

        private final AtomicInteger hiddenLookups = new AtomicInteger();
        private final AtomicInteger hiddenLookupsApplied = new AtomicInteger();
        private volatile Instant raceInstant;

        private final MutableClock racingClock;

        RacingWorkOrderRepository(ObjectProvider<WorkOrderMapper> mapperProvider, MutableClock racingClock) {
            super(mapperProvider);
            this.racingClock = racingClock;
        }

        void armHiddenOpenLookup(Instant instant) {
            raceInstant = instant;
            hiddenLookups.set(1);
            hiddenLookupsApplied.set(0);
        }

        void disarm() {
            raceInstant = null;
            hiddenLookups.set(0);
        }

        int hiddenLookups() {
            return hiddenLookupsApplied.get();
        }

        @Override
        public Optional<WorkOrderRecord> findOpenByDedupKeyForUpdate(long equipmentId, String faultTypeCode) {
            if (hiddenLookups.getAndUpdate(value -> value > 0 ? value - 1 : 0) > 0) {
                hiddenLookupsApplied.incrementAndGet();
                return Optional.empty();
            }
            return super.findOpenByDedupKeyForUpdate(equipmentId, faultTypeCode);
        }

        @Override
        public long insert(NewWorkOrder workOrder) {
            Instant race = raceInstant;
            if (race != null) {
                racingClock.setInstant(race);
            }
            return super.insert(workOrder);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class RacingRepositoryConfig {

        @Bean
        @Primary
        RacingWorkOrderRepository racingWorkOrderRepository(ObjectProvider<WorkOrderMapper> mapperProvider,
                                                             MutableClock clock) {
            return new RacingWorkOrderRepository(mapperProvider, clock);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TestClockConfig {

        @Bean
        @Primary
        MutableClock mutableClock() {
            return new MutableClock(T0, ZoneOffset.UTC);
        }
    }
}
