package com.equipops.intake.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.Timestamp;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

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
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import com.equipops.bootstrap.DatabaseSeeder;
import com.equipops.shared.canonical.HashService;
import com.equipops.shared.security.JwtTokenService;
import com.equipops.shared.security.Role;
import com.equipops.testsupport.MutableClock;

import tools.jackson.databind.json.JsonMapper;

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
@Import(ManualReportMySqlIntegrationTest.TestClockConfig.class)
class ManualReportMySqlIntegrationTest {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");
    private static final String PASSWORD = "DemoPass123";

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

    @LocalServerPort
    private int port;

    private final HttpClient httpClient = HttpClient.newHttpClient();

    @Autowired
    private MutableClock clock;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private JwtTokenService jwtTokenService;

    @Autowired
    private JsonMapper jsonMapper;

    private long openingAuditId;

    @BeforeEach
    void resetDatabaseAndClock() throws Exception {
        clock.setInstant(T0);
        cleanupBusinessRows();
        DatabaseSeeder.seed(dataSource, PASSWORD);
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

        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(response.headers().firstValue("Idempotent-Replay")).isEmpty();
        Map<String, Object> responseBody = json(response);
        assertThat(responseBody.keySet()).containsExactlyInAnyOrder(
                "work_order_id", "order_no", "status", "source_event_id",
                "merged", "duplicate", "dedup_review_status", "dedup_review_reason");
        long workOrderId = ((Number) responseBody.get("work_order_id")).longValue();
        String sourceEventId = (String) responseBody.get("source_event_id");
        assertThat(UUID.fromString(sourceEventId).toString()).isEqualTo(sourceEventId);
        assertThat(responseBody.get("order_no")).isEqualTo("WO-20261217-0001");
        assertThat(responseBody.get("status")).isEqualTo("pending_dispatch");
        assertThat(responseBody.get("merged")).isEqualTo(false);
        assertThat(responseBody.get("duplicate")).isEqualTo(false);
        assertThat(responseBody.get("dedup_review_status")).isEqualTo("none");
        assertThat(responseBody.get("dedup_review_reason")).isNull();

        Map<String, Object> workOrder = jdbcTemplate.queryForMap(
                "select * from work_order where id = ?", workOrderId);
        assertThat(workOrder.get("order_no")).isEqualTo("WO-20261217-0001");
        assertThat(((Number) workOrder.get("equipment_id")).longValue()).isEqualTo(equipmentId);
        assertThat(workOrder.get("equipment_type")).isEqualTo("air_compressor");
        assertThat(workOrder.get("sla_class")).isEqualTo("A");
        assertThat(workOrder.get("source_type")).isEqualTo("manual_report");
        assertThat(workOrder.get("source_fault_code")).isNull();
        assertThat(workOrder.get("fault_type_code")).isEqualTo("overheat");
        assertThat(workOrder.get("priority")).isEqualTo("urgent");
        assertThat(workOrder.get("status")).isEqualTo("pending_dispatch");
        assertThat(workOrder.get("title")).isEqualTo("CP-01-001 排气温度高");
        assertThat(workOrder.get("description")).isEqualTo("空压机排气温度高");
        assertThat(flag(workOrder.get("is_downtime"))).isTrue();
        assertThat(((Number) workOrder.get("reporter_id")).longValue()).isEqualTo(operatorId);
        assertThat(workOrder.get("assigned_to")).isNull();
        assertThat(workOrder.get("accepted_at")).isNull();
        assertThat(workOrder.get("due_response_at")).isNull();
        assertThat(workOrder.get("due_resolve_at")).isNull();
        assertThat(workOrder.get("response_sla_result")).isEqualTo("pending");
        assertThat(workOrder.get("resolve_sla_result")).isEqualTo("pending");
        assertThat(workOrder.get("dedup_key")).isEqualTo(equipmentId + ":overheat");
        assertThat(workOrder.get("active_dedup_key")).isEqualTo(equipmentId + ":overheat");
        assertThat(timestamp(workOrder.get("created_at"))).isEqualTo(T0);
        assertThat(timestamp(workOrder.get("updated_at"))).isEqualTo(T0);

        Map<String, Object> event = jdbcTemplate.queryForMap(
                "select * from equipment_event where source_type = 'manual_report' and source_event_id = ?",
                sourceEventId);
        long equipmentEventId = ((Number) event.get("id")).longValue();
        assertThat(((Number) event.get("equipment_id")).longValue()).isEqualTo(equipmentId);
        assertThat(event.get("source_type")).isEqualTo("manual_report");
        assertThat(event.get("event_type")).isEqualTo("report");
        assertThat(timestamp(event.get("occurred_at"))).isEqualTo(T0);
        assertThat(timestamp(event.get("received_at"))).isEqualTo(T0);
        assertThat(timestamp(event.get("created_at"))).isEqualTo(T0);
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
        assertThat(((Number) storedPayload.get("equipment_id")).longValue()).isEqualTo(equipmentId);
        assertThat(storedPayload.get("fault_type_code")).isEqualTo("overheat");
        assertThat(storedPayload.get("description")).isEqualTo("空压机排气温度高");
        assertThat(storedPayload.get("is_downtime")).isEqualTo(true);
        assertThat(((Number) storedPayload.get("reporter_id")).longValue()).isEqualTo(operatorId);

        Map<String, Object> sourceEvent = jdbcTemplate.queryForMap(
                "select * from work_order_source_event where source_type = 'manual_report' and source_event_id = ?",
                sourceEventId);
        assertThat(((Number) sourceEvent.get("work_order_id")).longValue()).isEqualTo(workOrderId);
        assertThat(((Number) sourceEvent.get("equipment_event_id")).longValue()).isEqualTo(equipmentEventId);
        assertThat(sourceEvent.get("source_type")).isEqualTo("manual_report");
        assertThat(sourceEvent.get("event_type")).isEqualTo("report");
        assertThat(timestamp(sourceEvent.get("event_time"))).isEqualTo(T0);
        assertThat(sourceEvent.get("payload_hash")).isEqualTo(expectedPayloadHash);
        assertThat(sourceEvent.get("dedup_review_status")).isEqualTo("none");
        assertThat(sourceEvent.get("dedup_review_reason")).isNull();
        assertThat(timestamp(sourceEvent.get("created_at"))).isEqualTo(T0);

        List<Map<String, Object>> histories = jdbcTemplate.queryForList(
                "select * from work_order_status_history where work_order_id = ?", workOrderId);
        assertThat(histories).hasSize(1);
        Map<String, Object> history = histories.getFirst();
        assertThat(history.get("from_status")).isNull();
        assertThat(history.get("to_status")).isEqualTo("pending_dispatch");
        assertThat(((Number) history.get("operator_id")).longValue()).isEqualTo(operatorId);
        assertThat(timestamp(history.get("entered_at"))).isEqualTo(T0);
        assertThat(history.get("left_at")).isNull();

        List<Map<String, Object>> downtimes = jdbcTemplate.queryForList(
                "select * from downtime where equipment_id = ? and status = 'active'", equipmentId);
        assertThat(downtimes).hasSize(1);
        Map<String, Object> downtime = downtimes.getFirst();
        long downtimeId = ((Number) downtime.get("id")).longValue();
        assertThat(timestamp(downtime.get("started_at"))).isEqualTo(T0);
        assertThat(downtime.get("reason")).isEqualTo("排气温度高");
        assertThat(downtime.get("source")).isEqualTo("manual_report");
        assertThat(downtime.get("status")).isEqualTo("active");
        Map<String, Object> downtimeLink = jdbcTemplate.queryForMap(
                "select * from downtime_work_order where downtime_id = ? and work_order_id = ?",
                downtimeId, workOrderId);
        assertThat(downtimeLink.get("relation_type")).isEqualTo("primary");
        assertThat(jdbcTemplate.queryForObject("select status from equipment where id = ?", String.class, equipmentId))
                .isEqualTo("down");

        Map<String, Object> audit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'work_order.created' and object_id = ?", workOrderId);
        assertThat(((Number) audit.get("actor_id")).longValue()).isEqualTo(operatorId);
        assertThat(audit.get("actor_role")).isEqualTo("operator");
        assertThat(audit.get("object_type")).isEqualTo("work_order");
        assertThat(audit.get("trace_id")).isEqualTo("trace-mysql-0001");
        assertThat((String) audit.get("ip")).isNotBlank();
        assertThat(timestamp(audit.get("created_at"))).isEqualTo(T0);
        assertThat(jdbcTemplate.queryForObject(
                "select `before` from audit_log where action = 'work_order.created' and object_id = ?",
                String.class, workOrderId)).isNull();
        Map<String, Object> auditAfter = parseJson(audit.get("after"));
        assertThat(auditAfter.keySet()).containsExactlyInAnyOrder(
                "order_no", "status", "equipment_id", "fault_type_code", "source_type",
                "reporter_id", "priority", "is_downtime", "downtime_id", "downtime_role");
        assertThat(auditAfter.get("order_no")).isEqualTo("WO-20261217-0001");
        assertThat(auditAfter.get("status")).isEqualTo("pending_dispatch");
        assertThat(((Number) auditAfter.get("equipment_id")).longValue()).isEqualTo(equipmentId);
        assertThat(auditAfter.get("fault_type_code")).isEqualTo("overheat");
        assertThat(auditAfter.get("source_type")).isEqualTo("manual_report");
        assertThat(((Number) auditAfter.get("reporter_id")).longValue()).isEqualTo(operatorId);
        assertThat(auditAfter.get("priority")).isEqualTo("urgent");
        assertThat(auditAfter.get("is_downtime")).isEqualTo(true);
        assertThat(((Number) auditAfter.get("downtime_id")).longValue()).isEqualTo(downtimeId);
        assertThat(auditAfter.get("downtime_role")).isEqualTo("primary");

        Map<String, Object> sequence = jdbcTemplate.queryForMap(
                "select * from work_order_no_seq where biz_date = '20261217'");
        assertThat(((Number) sequence.get("last_seq")).intValue()).isEqualTo(1);

        Map<String, Object> idempotency = jdbcTemplate.queryForMap(
                "select * from idempotency_record where actor_id = ? and endpoint = 'POST /api/work-orders' "
                        + "and idempotency_key = 'mysql-create-0001'", operatorId);
        assertThat(idempotency.get("state")).isEqualTo("completed");
        // Independently computed fixed expectation (seeded CP-01-001 id is deterministic; reference hash outside HashService).
        assertThat(idempotency.get("request_hash"))
                .isEqualTo("6f095c4de22945cf76f9afb68a74afb8827800f7af0bf4ea56f9673f36aff5c2");
        assertThat(((Number) idempotency.get("response_status")).intValue()).isEqualTo(201);
        assertThat(jsonText(idempotency.get("response_body"))).contains("WO-20261217-0001");
        assertThat(timestamp(idempotency.get("completed_at"))).isEqualTo(T0);
        assertThat(timestamp(idempotency.get("expires_at"))).isEqualTo(T0.plusSeconds(86400));
        assertThat((String) idempotency.get("owner_token")).matches("[A-Za-z0-9_-]{22}");

        String reorderedBody = "{\"occurred_at\":\"2026-12-17T09:00:00+08:00\",\"is_downtime\":true,"
                + "\"description\":\"空压机排气温度高\",\"fault_type_code\":\"overheat\","
                + "\"equipment_id\":" + equipmentId + "}";
        HttpResponse<String> replay = postManual("mysql-create-0001", reorderedBody, token, Map.of());
        assertThat(replay.statusCode()).isEqualTo(201);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(replay)).isEqualTo(responseBody);
        assertThat(count("work_order")).isEqualTo(1);
        assertThat(count("equipment_event")).isEqualTo(1);
        assertThat(count("work_order_source_event")).isEqualTo(1);
        assertThat(count("work_order_status_history")).isEqualTo(1);
        assertThat(count("downtime")).isEqualTo(1);
        assertThat(count("downtime_work_order")).isEqualTo(1);
        assertThat(countWhere("audit_log", "id <> " + openingAuditId)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "select last_seq from work_order_no_seq where biz_date = '20261217'", Integer.class)).isEqualTo(1);

        HttpResponse<String> conflict = postManual("mysql-create-0001",
                reportBody(equipmentId, "overheat", "不同内容", true, "2026-12-17T09:00:00+08:00", null, null),
                token, Map.of());
        assertThat(conflict.statusCode()).isEqualTo(409);
        assertThat(json(conflict).get("code")).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
        assertThat(count("work_order")).isEqualTo(1);
        assertThat(count("equipment_event")).isEqualTo(1);

        HttpResponse<String> missingKey = postManual(null, body, token, Map.of());
        assertThat(missingKey.statusCode()).isEqualTo(400);
        assertThat(json(missingKey).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        assertThat(count("work_order")).isEqualTo(1);
        assertThat(count("idempotency_record")).isEqualTo(1);
    }

    @Test
    void mergeRulesDedupReasonsAndDowntimeLinksPersistInMysql() throws Exception {
        long operatorId = userId("operator1");
        long equipmentId = equipmentId("CP-01-001");
        String token = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");

        HttpResponse<String> created = postManual("mysql-merge-0001",
                reportBody(equipmentId, "overheat", "初始高温", true, null, null, null), token, Map.of());
        assertThat(created.statusCode()).isEqualTo(201);
        Map<String, Object> createdBody = json(created);
        long workOrderId = ((Number) createdBody.get("work_order_id")).longValue();

        HttpResponse<String> withinWindow = postManual("mysql-merge-0002",
                reportBody(equipmentId, "overheat", "仍高温", true,
                        "2026-12-17T09:02:00+08:00", null, null),
                token, Map.of());
        assertThat(withinWindow.statusCode()).isEqualTo(200);
        Map<String, Object> withinBody = json(withinWindow);
        assertThat(((Number) withinBody.get("work_order_id")).longValue()).isEqualTo(workOrderId);
        assertThat(withinBody.get("order_no")).isEqualTo("WO-20261217-0001");
        assertThat(withinBody.get("merged")).isEqualTo(true);
        assertThat(withinBody.get("duplicate")).isEqualTo(false);
        assertThat(withinBody.get("dedup_review_status")).isEqualTo("none");
        assertThat(withinBody.get("dedup_review_reason")).isNull();
        assertThat(withinBody.get("source_event_id")).isNotEqualTo(createdBody.get("source_event_id"));

        HttpResponse<String> over300 = postManual("mysql-merge-0003",
                reportBody(equipmentId, "overheat", "早于建单时间", false,
                        "2026-12-17T08:59:59+08:00", null, null),
                token, Map.of());
        assertThat(over300.statusCode()).isEqualTo(200);
        Map<String, Object> over300Body = json(over300);
        assertThat(((Number) over300Body.get("work_order_id")).longValue()).isEqualTo(workOrderId);
        assertThat(over300Body.get("dedup_review_status")).isEqualTo("pending");
        assertThat(over300Body.get("dedup_review_reason")).isEqualTo("over_300s");

        HttpResponse<String> contentConflict = postManual("mysql-merge-0004",
                reportBody(equipmentId, "overheat", "设备高温，同时发现漏油", false,
                        "2026-12-17T09:00:00+08:00", null, null),
                token, Map.of());
        assertThat(contentConflict.statusCode()).isEqualTo(200);
        Map<String, Object> conflictBody = json(contentConflict);
        assertThat(((Number) conflictBody.get("work_order_id")).longValue()).isEqualTo(workOrderId);
        assertThat(conflictBody.get("dedup_review_status")).isEqualTo("pending");
        assertThat(conflictBody.get("dedup_review_reason")).isEqualTo("content_conflict");

        assertThat(count("work_order")).isEqualTo(1);
        assertThat(count("equipment_event")).isEqualTo(4);
        assertThat(count("work_order_source_event")).isEqualTo(4);
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from work_order_source_event where work_order_id = ?", Integer.class, workOrderId))
                .isEqualTo(4);
        assertThat(count("downtime")).isEqualTo(1);
        assertThat(count("downtime_work_order")).isEqualTo(1);
        Instant backdated = jdbcTemplate.queryForObject(
                "select started_at from downtime where equipment_id = ? and status = 'active'",
                (resultSet, rowNumber) -> toInstant(resultSet.getObject(1, LocalDateTime.class)),
                equipmentId);
        assertThat(backdated).isEqualTo(Instant.parse("2026-12-17T00:59:59Z"));
        assertThat(jdbcTemplate.queryForObject(
                "select last_seq from work_order_no_seq where biz_date = '20261217'", Integer.class)).isEqualTo(1);

        List<Map<String, Object>> audits = jdbcTemplate.queryForList(
                "select * from audit_log where id <> ? order by id", openingAuditId);
        assertThat(audits).hasSize(4);
        assertThat(audits.stream().map(row -> row.get("action")).toList())
                .containsExactly("work_order.created", "work_order.merged",
                        "work_order.merged", "work_order.merged");
        Map<String, Object> over300AuditAfter = parseJson(audits.get(2).get("after"));
        assertThat(over300AuditAfter.get("dedup_review_status")).isEqualTo("pending");
        assertThat(over300AuditAfter.get("dedup_review_reason")).isEqualTo("over_300s");
        Map<String, Object> over300AuditBefore = parseJson(audits.get(2).get("before"));
        assertThat(((Number) over300AuditBefore.get("work_order_id")).longValue()).isEqualTo(workOrderId);
        assertThat(over300AuditBefore.get("status")).isEqualTo("pending_dispatch");
        Map<String, Object> conflictAuditAfter = parseJson(audits.get(3).get("after"));
        assertThat(conflictAuditAfter.get("dedup_review_reason")).isEqualTo("content_conflict");

        HttpResponse<String> secondFault = postManual("mysql-merge-0005",
                reportBody(equipmentId, "noise", "同时异响", false, null, null, null), token, Map.of());
        assertThat(secondFault.statusCode()).isEqualTo(201);
        Map<String, Object> secondBody = json(secondFault);
        long secondWorkOrderId = ((Number) secondBody.get("work_order_id")).longValue();
        assertThat(secondWorkOrderId).isNotEqualTo(workOrderId);
        assertThat(secondBody.get("order_no")).isEqualTo("WO-20261217-0002");
        assertThat(count("work_order")).isEqualTo(2);
        assertThat(count("downtime")).isEqualTo(1);
        List<Map<String, Object>> links = jdbcTemplate.queryForList(
                "select work_order_id, relation_type from downtime_work_order order by id");
        assertThat(links).hasSize(2);
        assertThat(links).anySatisfy(link -> {
            assertThat(((Number) link.get("work_order_id")).longValue()).isEqualTo(workOrderId);
            assertThat(link.get("relation_type")).isEqualTo("primary");
        });
        assertThat(links).anySatisfy(link -> {
            assertThat(((Number) link.get("work_order_id")).longValue()).isEqualTo(secondWorkOrderId);
            assertThat(link.get("relation_type")).isEqualTo("linked");
        });
        assertThat(jdbcTemplate.queryForObject("select status from equipment where id = ?", String.class, equipmentId))
                .isEqualTo("down");

        Map<String, Object> secondCreatedAfter = parseJson(jdbcTemplate.queryForMap(
                "select `after` from audit_log where action = 'work_order.created' and object_id = ?",
                secondWorkOrderId).get("after"));
        assertThat(secondCreatedAfter.get("downtime_role")).isEqualTo("linked");
        assertThat(secondCreatedAfter.get("is_downtime")).isEqualTo(false);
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
        assertThat(tooEarly.statusCode()).isEqualTo(400);
        assertThat(json(tooEarly).get("code")).isEqualTo("EVENT_TIME_OUT_OF_RANGE");
        HttpResponse<String> tooLate = postManual("mysql-invalid-0002",
                reportBody(equipment1, "overheat", "过晚", true, "2026-12-17T01:05:01Z", null, null),
                operatorToken, Map.of());
        assertThat(tooLate.statusCode()).isEqualTo(400);
        assertThat(json(tooLate).get("code")).isEqualTo("EVENT_TIME_OUT_OF_RANGE");

        HttpResponse<String> unknownFault = postManual("mysql-invalid-0003",
                reportBody(equipment1, "not_exists", "未知类型", false, null, null, null),
                operatorToken, Map.of());
        assertThat(unknownFault.statusCode()).isEqualTo(400);
        assertThat(json(unknownFault).get("code")).isEqualTo("FAULT_TYPE_UNKNOWN");

        HttpResponse<String> missingFault = postManual("mysql-invalid-0004",
                "{\"equipment_id\":" + equipment1 + ",\"description\":\"缺少类型\"}",
                operatorToken, Map.of());
        assertThat(missingFault.statusCode()).isEqualTo(400);
        assertThat(json(missingFault).get("code")).isEqualTo("VALIDATION_ERROR");

        HttpResponse<String> offsetMissing = postManual("mysql-invalid-0005",
                reportBody(equipment1, "overheat", "无偏移", false, "2026-12-17T09:00:00", null, null),
                operatorToken, Map.of());
        assertThat(offsetMissing.statusCode()).isEqualTo(400);
        assertThat(json(offsetMissing).get("code")).isEqualTo("VALIDATION_ERROR");

        HttpResponse<String> outOfScope = postManual("mysql-invalid-0006",
                reportBody(otherWorkshopEquipment, "overheat", "跨车间", false, null, null, null),
                operatorToken, Map.of());
        assertThat(outOfScope.statusCode()).isEqualTo(404);
        assertThat(json(outOfScope).get("code")).isEqualTo("NOT_FOUND");

        HttpResponse<String> forbidden = postManual("mysql-invalid-0007",
                reportBody(equipment1, "overheat", "备件员", false, null, null, null),
                storekeeperToken, Map.of());
        assertThat(forbidden.statusCode()).isEqualTo(403);
        assertThat(json(forbidden).get("code")).isEqualTo("FORBIDDEN");

        HttpResponse<String> missingKey = postManual(null,
                reportBody(equipment1, "overheat", "无幂等键", false, null, null, null),
                operatorToken, Map.of());
        assertThat(missingKey.statusCode()).isEqualTo(400);
        assertThat(json(missingKey).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");

        assertThat(count("work_order")).isZero();
        assertThat(count("equipment_event")).isZero();
        assertThat(count("work_order_source_event")).isZero();
        assertThat(count("work_order_status_history")).isZero();
        assertThat(count("downtime")).isZero();
        assertThat(count("downtime_work_order")).isZero();
        assertThat(countWhere("audit_log", "id <> " + openingAuditId)).isZero();
        assertThat(count("work_order_no_seq")).isZero();
        assertThat(count("idempotency_record")).isZero();
        assertThat(jdbcTemplate.queryForObject("select status from equipment where id = ?", String.class, equipment1))
                .isEqualTo("running");

        HttpResponse<String> earliestAllowed = postManual("mysql-window-0001",
                reportBody(equipment1, "overheat", "恰好最早", true, "2026-12-16T01:00:00Z", null, null),
                operatorToken, Map.of());
        assertThat(earliestAllowed.statusCode()).isEqualTo(201);
        assertThat(toInstant(jdbcTemplate.queryForObject(
                "select occurred_at from equipment_event where source_event_id = ?",
                LocalDateTime.class,
                json(earliestAllowed).get("source_event_id"))))
                .isEqualTo(Instant.parse("2026-12-16T01:00:00Z"));
        assertThat(toInstant(jdbcTemplate.queryForObject(
                "select started_at from downtime where equipment_id = ? and status = 'active'",
                LocalDateTime.class,
                equipment1)))
                .isEqualTo(Instant.parse("2026-12-16T01:00:00Z"));

        HttpResponse<String> retryFailed = postManual("mysql-window-0002",
                reportBody(equipment2, "noise", "超窗失败", false, "2026-12-16T00:59:59Z", null, null),
                operatorToken, Map.of());
        assertThat(retryFailed.statusCode()).isEqualTo(400);
        assertThat(json(retryFailed).get("code")).isEqualTo("EVENT_TIME_OUT_OF_RANGE");
        assertThat(count("idempotency_record")).isEqualTo(1);
        HttpResponse<String> latestAllowed = postManual("mysql-window-0002",
                reportBody(equipment2, "noise", "恰好最晚", true, "2026-12-17T01:05:00Z", null, null),
                operatorToken, Map.of());
        assertThat(latestAllowed.statusCode()).isEqualTo(201);
        assertThat(count("idempotency_record")).isEqualTo(2);
        assertThat(toInstant(jdbcTemplate.queryForObject(
                "select occurred_at from equipment_event where source_event_id = ?",
                LocalDateTime.class,
                json(latestAllowed).get("source_event_id"))))
                .isEqualTo(Instant.parse("2026-12-17T01:05:00Z"));
        assertThat(toInstant(jdbcTemplate.queryForObject(
                "select started_at from downtime where equipment_id = ? and status = 'active'",
                LocalDateTime.class,
                equipment2)))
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
        ExecutorService pool = Executors.newFixedThreadPool(concurrency);
        CountDownLatch ready = new CountDownLatch(concurrency);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<HttpResponse<String>>> futures = new ArrayList<>();
            for (int i = 0; i < concurrency; i++) {
                String key = "mysql-concurrent-" + String.format("%02d", i);
                Callable<HttpResponse<String>> task = () -> {
                    ready.countDown();
                    start.await(5, TimeUnit.SECONDS);
                    return postManual(key,
                            reportBody(equipmentId, "overheat", "并发报修", true, null, null, null),
                            token, Map.of());
                };
                futures.add(pool.submit(task));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<HttpResponse<String>> responses = new ArrayList<>();
            for (Future<HttpResponse<String>> future : futures) {
                responses.add(future.get(30, TimeUnit.SECONDS));
            }

            long createdCount = responses.stream().filter(response -> response.statusCode() == 201).count();
            long mergedCount = responses.stream().filter(response -> response.statusCode() == 200).count();
            assertThat(createdCount).isEqualTo(1);
            assertThat(mergedCount).isEqualTo(concurrency - 1);
            List<Long> workOrderIds = new ArrayList<>();
            for (HttpResponse<String> response : responses) {
                Map<String, Object> body = json(response);
                assertThat(body.get("order_no")).isEqualTo("WO-20261217-0001");
                workOrderIds.add(((Number) body.get("work_order_id")).longValue());
            }
            assertThat(workOrderIds).allMatch(id -> id.equals(workOrderIds.getFirst()));

            assertThat(count("work_order")).isEqualTo(1);
            assertThat(count("equipment_event")).isEqualTo(concurrency);
            assertThat(count("work_order_source_event")).isEqualTo(concurrency);
            assertThat(count("work_order_status_history")).isEqualTo(1);
            assertThat(count("downtime")).isEqualTo(1);
            assertThat(count("downtime_work_order")).isEqualTo(1);
            assertThat(jdbcTemplate.queryForObject(
                    "select relation_type from downtime_work_order", String.class)).isEqualTo("primary");
            assertThat(jdbcTemplate.queryForObject(
                    "select count(*) from audit_log where action = 'work_order.created'", Integer.class)).isEqualTo(1);
            assertThat(jdbcTemplate.queryForObject(
                    "select count(*) from audit_log where action = 'work_order.merged'", Integer.class))
                    .isEqualTo(concurrency - 1);
            assertThat(jdbcTemplate.queryForObject(
                    "select last_seq from work_order_no_seq where biz_date = '20261217'", Integer.class)).isEqualTo(1);
            assertThat(jdbcTemplate.queryForObject(
                    "select count(*) from idempotency_record where state = 'completed'", Integer.class))
                    .isEqualTo(concurrency);
            assertThat(jdbcTemplate.queryForObject("select status from equipment where id = ?",
                    String.class, equipmentId)).isEqualTo("down");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentDifferentFaultsShareOneActiveDowntimeWithEarliestStartInMysql() throws Exception {
        long operatorId = userId("operator1");
        long equipmentId = equipmentId("CP-01-001");
        String token = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Callable<HttpResponse<String>> overheatTask = () -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return postManual("mysql-fault-0001",
                        reportBody(equipmentId, "overheat", "高温", true,
                                "2026-12-17T08:59:00+08:00", null, null),
                        token, Map.of());
            };
            Callable<HttpResponse<String>> noiseTask = () -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return postManual("mysql-fault-0002",
                        reportBody(equipmentId, "noise", "异响", true,
                                "2026-12-17T08:58:00+08:00", null, null),
                        token, Map.of());
            };
            Future<HttpResponse<String>> overheatFuture = pool.submit(overheatTask);
            Future<HttpResponse<String>> noiseFuture = pool.submit(noiseTask);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            HttpResponse<String> overheat = overheatFuture.get(30, TimeUnit.SECONDS);
            HttpResponse<String> noise = noiseFuture.get(30, TimeUnit.SECONDS);
            assertThat(overheat.statusCode()).isEqualTo(201);
            assertThat(noise.statusCode()).isEqualTo(201);
            assertThat(json(overheat).get("order_no")).isNotEqualTo(json(noise).get("order_no"));

            assertThat(count("work_order")).isEqualTo(2);
            assertThat(count("downtime")).isEqualTo(1);
            Map<String, Object> downtime = jdbcTemplate.queryForMap(
                    "select * from downtime where equipment_id = ? and status = 'active'", equipmentId);
            assertThat(timestamp(downtime.get("started_at"))).isEqualTo(Instant.parse("2026-12-17T00:58:00Z"));
            long downtimeId = ((Number) downtime.get("id")).longValue();
            List<String> relations = jdbcTemplate.queryForList(
                    "select relation_type from downtime_work_order where downtime_id = ? order by id",
                    String.class, downtimeId);
            assertThat(relations).containsExactlyInAnyOrder("primary", "linked");
            assertThat(jdbcTemplate.queryForObject("select status from equipment where id = ?",
                    String.class, equipmentId)).isEqualTo("down");
            List<Map<String, Object>> createdAudits = jdbcTemplate.queryForList(
                    "select `after` from audit_log where action = 'work_order.created' order by id");
            assertThat(createdAudits).hasSize(2);
            List<Object> downtimeRoles = new ArrayList<>();
            for (Map<String, Object> row : createdAudits) {
                Map<String, Object> after = parseJson(row.get("after"));
                assertThat(((Number) after.get("downtime_id")).longValue()).isEqualTo(downtimeId);
                downtimeRoles.add(after.get("downtime_role"));
            }
            assertThat(downtimeRoles).containsExactlyInAnyOrder("primary", "linked");
        } finally {
            pool.shutdownNow();
        }
    }

    private void cleanupBusinessRows() {
        jdbcTemplate.update("delete from stock_movement");
        jdbcTemplate.update("delete from spare_part_reservation");
        jdbcTemplate.update("update spare_part set on_hand_quantity = 0, reserved_quantity = 0, "
                + "issued_quantity = 0, returned_quantity = 0");
        jdbcTemplate.update("delete from work_order_source_event");
        jdbcTemplate.update("delete from work_order_status_history");
        jdbcTemplate.update("delete from downtime_work_order");
        jdbcTemplate.update("delete from downtime");
        jdbcTemplate.update("delete from equipment_event");
        jdbcTemplate.update("delete from work_order");
        jdbcTemplate.update("delete from work_order_no_seq");
        jdbcTemplate.update("delete from audit_log");
        jdbcTemplate.update("delete from idempotency_record");
        jdbcTemplate.update("update equipment set status = 'running'");
    }

    private long userId(String username) {
        Long id = jdbcTemplate.queryForObject("select id from `user` where username = ?", Long.class, username);
        return id == null ? 0L : id;
    }

    private long equipmentId(String assetCode) {
        Long id = jdbcTemplate.queryForObject(
                "select id from equipment where asset_code = ?", Long.class, assetCode);
        return id == null ? 0L : id;
    }

    private String token(long userId, String username, Role role, String workshop) {
        return jwtTokenService.issue(userId, username, role.code(), workshop).value();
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

    @SuppressWarnings("unchecked")
    private Map<String, Object> json(HttpResponse<String> response) {
        return jsonMapper.readValue(response.body(), Map.class);
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseJson(Object raw) {
        String text = jsonText(raw);
        return jsonMapper.readValue(text, Map.class);
    }

    private static String jsonText(Object raw) {
        if (raw instanceof byte[] bytes) {
            return new String(bytes, StandardCharsets.UTF_8);
        }
        return String.valueOf(raw);
    }

    private static Instant timestamp(Object value) {
        if (value instanceof LocalDateTime localDateTime) {
            return localDateTime.toInstant(ZoneOffset.UTC);
        }
        if (value instanceof Timestamp timestamp) {
            return timestamp.toLocalDateTime().toInstant(ZoneOffset.UTC);
        }
        if (value instanceof OffsetDateTime offsetDateTime) {
            return offsetDateTime.toInstant();
        }
        throw new IllegalArgumentException("Unsupported timestamp value: " + value);
    }

    private static Instant toInstant(LocalDateTime value) {
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
    }

    private static boolean flag(Object value) {
        if (value instanceof Boolean bool) {
            return bool;
        }
        if (value instanceof Number number) {
            return number.intValue() != 0;
        }
        return Boolean.parseBoolean(String.valueOf(value));
    }

    private int count(String table) {
        Integer value = jdbcTemplate.queryForObject("select count(*) from " + table, Integer.class);
        return value == null ? 0 : value;
    }

    private int countWhere(String table, String condition) {
        Integer value = jdbcTemplate.queryForObject(
                "select count(*) from " + table + " where " + condition, Integer.class);
        return value == null ? 0 : value;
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
