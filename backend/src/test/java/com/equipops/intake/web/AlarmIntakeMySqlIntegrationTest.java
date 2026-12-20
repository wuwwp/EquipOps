package com.equipops.intake.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Timestamp;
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
import com.equipops.intake.AlarmRateLimiter;
import com.equipops.shared.canonical.HashService;
import com.equipops.shared.security.JwtTokenService;
import com.equipops.shared.security.Role;
import com.equipops.testsupport.MutableClock;

import tools.jackson.databind.json.JsonMapper;

/**
 * Real MySQL 8.4 verification of alarm reception, X-Alarm-Key rotation/audit,
 * natural source-event idempotency, dedup review queue/review persistence and
 * concurrent alarm intake. Skipped when Docker is not available.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "JWT_SECRET=mysql-alarm-jwt-secret-at-least-32-bytes-long",
                "ALARM_API_KEY=mysql-current-alarm-key",
                "ALARM_API_KEY_PREVIOUS=mysql-previous-alarm-key"
        })
@Import(AlarmIntakeMySqlIntegrationTest.TestClockConfig.class)
class AlarmIntakeMySqlIntegrationTest {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");
    private static final String PASSWORD = "DemoPass123";
    private static final String CURRENT_KEY = "mysql-current-alarm-key";
    private static final String PREVIOUS_KEY = "mysql-previous-alarm-key";
    private static final String V07_PAYLOAD_HASH =
            "86bc1391b5b55b507616a9d527e8ccb2958a64c1d0531fa01e568c0d88baa655";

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

    @Autowired
    private AlarmRateLimiter alarmRateLimiter;

    private long openingAuditId;

    @BeforeEach
    void resetDatabaseAndClock() throws Exception {
        clock.setInstant(T0);
        alarmRateLimiter.clear();
        cleanupBusinessRows();
        DatabaseSeeder.seed(dataSource, PASSWORD);
        assertThat(count("audit_log")).isEqualTo(1);
        assertThat(countWhere("audit_log", "action = 'spare_part.received'")).isEqualTo(1);
        openingAuditId = jdbcTemplate.queryForObject(
                "select id from audit_log where action = 'spare_part.received'", Long.class);
    }

    @Test
    void alarmIntegrationPersistsAllRowsAndNaturalIdempotencyInMysql() throws Exception {
        long equipmentId = equipmentId("CP-01-001");
        String body = v07AlarmBody("00000000-0000-4000-8000-000000000101");

        HttpResponse<String> response = postAlarm(CURRENT_KEY, body,
                Map.of("X-Trace-Id", "trace-mysql-alarm-0001"));
        assertThat(response.statusCode()).isEqualTo(201);
        Map<String, Object> responseBody = json(response);
        long workOrderId = ((Number) responseBody.get("work_order_id")).longValue();
        assertThat(responseBody.get("order_no")).isEqualTo("WO-20261217-0001");
        assertThat(responseBody.get("status")).isEqualTo("pending_dispatch");
        assertThat(responseBody.get("source_event_id")).isEqualTo("00000000-0000-4000-8000-000000000101");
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
        assertThat(workOrder.get("source_type")).isEqualTo("alarm");
        assertThat(workOrder.get("source_fault_code")).isEqualTo("E057");
        assertThat(workOrder.get("fault_type_code")).isEqualTo("overheat");
        assertThat(workOrder.get("priority")).isEqualTo("urgent");
        assertThat(workOrder.get("status")).isEqualTo("pending_dispatch");
        assertThat(workOrder.get("title")).isEqualTo("CP-01-001 排气温度高告警");
        assertThat(workOrder.get("description")).isNull();
        assertThat(flag(workOrder.get("is_downtime"))).isTrue();
        assertThat(workOrder.get("reporter_id")).isNull();
        assertThat(workOrder.get("dedup_key")).isEqualTo(equipmentId + ":overheat");
        assertThat(workOrder.get("active_dedup_key")).isEqualTo(equipmentId + ":overheat");
        assertThat(timestamp(workOrder.get("created_at"))).isEqualTo(T0);
        assertThat(timestamp(workOrder.get("updated_at"))).isEqualTo(T0);

        Map<String, Object> event = jdbcTemplate.queryForMap(
                "select * from equipment_event where source_type = 'alarm' and source_event_id = ?",
                "00000000-0000-4000-8000-000000000101");
        assertThat(event.get("event_type")).isEqualTo("alarm");
        assertThat(timestamp(event.get("occurred_at"))).isEqualTo(T0);
        assertThat(timestamp(event.get("received_at"))).isEqualTo(T0);
        assertThat(event.get("payload_hash")).isEqualTo(V07_PAYLOAD_HASH);
        assertThat(HashService.payloadHash(jsonText(event.get("payload")))).isEqualTo(V07_PAYLOAD_HASH);
        Map<String, Object> payload = parseJson(event.get("payload"));
        assertThat(payload.keySet()).containsExactlyInAnyOrder(
                "equipment_code", "occurred_at", "alarm_code", "fault_type_code",
                "raw_fault_text", "temperature_c", "vibration_mm_s", "current_a", "is_downtime");
        assertThat(payload.get("equipment_code")).isEqualTo("CP-01-001");
        assertThat(payload.get("occurred_at")).isEqualTo("2026-12-17T09:00:00+08:00");
        assertThat(payload.get("alarm_code")).isEqualTo("E057");
        assertThat(payload.get("raw_fault_text")).isEqualTo("排气温度高");
        assertThat(payload.get("is_downtime")).isEqualTo(true);

        Map<String, Object> sourceEvent = jdbcTemplate.queryForMap(
                "select * from work_order_source_event where source_type = 'alarm' and source_event_id = ?",
                "00000000-0000-4000-8000-000000000101");
        assertThat(((Number) sourceEvent.get("work_order_id")).longValue()).isEqualTo(workOrderId);
        assertThat(sourceEvent.get("event_type")).isEqualTo("alarm");
        assertThat(timestamp(sourceEvent.get("event_time"))).isEqualTo(T0);
        assertThat(sourceEvent.get("payload_hash")).isEqualTo(V07_PAYLOAD_HASH);
        assertThat(sourceEvent.get("dedup_review_status")).isEqualTo("none");
        assertThat(sourceEvent.get("dedup_review_reason")).isNull();

        Map<String, Object> history = jdbcTemplate.queryForMap(
                "select * from work_order_status_history where work_order_id = ?", workOrderId);
        assertThat(history.get("from_status")).isNull();
        assertThat(history.get("to_status")).isEqualTo("pending_dispatch");
        assertThat(history.get("operator_id")).isNull();
        assertThat(timestamp(history.get("entered_at"))).isEqualTo(T0);
        assertThat(history.get("left_at")).isNull();

        Map<String, Object> downtime = jdbcTemplate.queryForMap(
                "select * from downtime where equipment_id = ? and status = 'active'", equipmentId);
        long downtimeId = ((Number) downtime.get("id")).longValue();
        assertThat(timestamp(downtime.get("started_at"))).isEqualTo(T0);
        assertThat(downtime.get("reason")).isEqualTo("排气温度高");
        assertThat(downtime.get("source")).isEqualTo("alarm");
        Map<String, Object> link = jdbcTemplate.queryForMap(
                "select * from downtime_work_order where downtime_id = ? and work_order_id = ?",
                downtimeId, workOrderId);
        assertThat(link.get("relation_type")).isEqualTo("primary");
        assertThat(jdbcTemplate.queryForObject("select status from equipment where id = ?",
                String.class, equipmentId)).isEqualTo("down");

        Map<String, Object> audit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'work_order.created' and object_id = ?", workOrderId);
        assertThat(audit.get("actor_id")).isNull();
        assertThat(audit.get("actor_role")).isNull();
        assertThat(audit.get("object_type")).isEqualTo("work_order");
        assertThat(audit.get("trace_id")).isEqualTo("trace-mysql-alarm-0001");
        assertThat(jdbcTemplate.queryForObject(
                "select `before` from audit_log where action = 'work_order.created' and object_id = ?",
                String.class, workOrderId)).isNull();
        Map<String, Object> auditAfter = parseJson(audit.get("after"));
        assertThat(auditAfter.get("order_no")).isEqualTo("WO-20261217-0001");
        assertThat(auditAfter.get("status")).isEqualTo("pending_dispatch");
        assertThat(((Number) auditAfter.get("equipment_id")).longValue()).isEqualTo(equipmentId);
        assertThat(auditAfter.get("fault_type_code")).isEqualTo("overheat");
        assertThat(auditAfter.get("source_type")).isEqualTo("alarm");
        assertThat(auditAfter.get("reporter_id")).isNull();
        assertThat(auditAfter.get("priority")).isEqualTo("urgent");
        assertThat(auditAfter.get("is_downtime")).isEqualTo(true);
        assertThat(((Number) auditAfter.get("downtime_id")).longValue()).isEqualTo(downtimeId);
        assertThat(auditAfter.get("downtime_role")).isEqualTo("primary");
        assertThat(jdbcTemplate.queryForObject(
                "select last_seq from work_order_no_seq where biz_date = '20261217'", Integer.class)).isEqualTo(1);
        assertThat(count("idempotency_record")).isZero();

        HttpResponse<String> duplicate = postAlarm(PREVIOUS_KEY, body, Map.of());
        assertThat(duplicate.statusCode()).isEqualTo(200);
        Map<String, Object> duplicateBody = json(duplicate);
        assertThat(((Number) duplicateBody.get("work_order_id")).longValue()).isEqualTo(workOrderId);
        assertThat(duplicateBody.get("duplicate")).isEqualTo(true);
        assertThat(duplicateBody.get("merged")).isEqualTo(false);
        assertThat(count("work_order")).isEqualTo(1);
        assertThat(count("equipment_event")).isEqualTo(1);
        assertThat(count("work_order_source_event")).isEqualTo(1);
        assertThat(count("downtime")).isEqualTo(1);
        assertThat(count("downtime_work_order")).isEqualTo(1);
        assertThat(countWhere("audit_log", "id <> " + openingAuditId)).isEqualTo(1);

        HttpResponse<String> conflict = postAlarm(CURRENT_KEY,
                body.replace("\"temperature_c\":\"105.5\"", "\"temperature_c\":\"106.0\""), Map.of());
        assertThat(conflict.statusCode()).isEqualTo(409);
        assertThat(json(conflict).get("code")).isEqualTo("SOURCE_EVENT_CONFLICT");
        assertThat(count("work_order")).isEqualTo(1);
        assertThat(count("equipment_event")).isEqualTo(1);
        assertThat(count("work_order_source_event")).isEqualTo(1);
        assertThat(countWhere("audit_log", "id <> " + openingAuditId)).isEqualTo(1);
    }

    @Test
    void alarmAuthFailuresRateLimitAndAuditMaskSecretsInMysql() throws Exception {
        String body = v07AlarmBody("00000000-0000-4000-8000-000000000111");

        HttpResponse<String> missing = postAlarm(null, body, Map.of());
        assertThat(missing.statusCode()).isEqualTo(401);
        assertThat(json(missing).get("code")).isEqualTo("AUTH_INVALID_CREDENTIALS");
        HttpResponse<String> wrong = postAlarm("wrong-mysql-alarm-key", body, Map.of());
        assertThat(wrong.statusCode()).isEqualTo(401);
        assertThat(json(wrong).get("code")).isEqualTo("AUTH_INVALID_CREDENTIALS");

        for (int attempt = 3; attempt <= AlarmRateLimiter.MAX_FAILURES; attempt++) {
            assertThat(postAlarm("wrong-mysql-alarm-key", body, Map.of()).statusCode()).isEqualTo(401);
        }
        HttpResponse<String> rateLimited = postAlarm("wrong-mysql-alarm-key", body, Map.of());
        assertThat(rateLimited.statusCode()).isEqualTo(429);
        assertThat(rateLimited.headers().firstValue("Retry-After")).contains("60");
        assertThat(json(rateLimited).get("code")).isEqualTo("AUTH_RATE_LIMITED");

        List<Map<String, Object>> audits = jdbcTemplate.queryForList(
                "select * from audit_log where action = 'alarm.auth_failed' order by id");
        assertThat(audits).hasSize(11);
        assertThat(audits.get(0).get("actor_id")).isNull();
        assertThat(audits.get(0).get("object_type")).isEqualTo("integration");
        assertThat(parseJson(audits.get(0).get("after")).get("reason")).isEqualTo("missing_key");
        assertThat(parseJson(audits.get(1).get("after")).get("reason")).isEqualTo("invalid_key");
        assertThat(parseJson(audits.get(10).get("after")).get("reason")).isEqualTo("rate_limited");
        for (Map<String, Object> audit : audits) {
            String afterText = jsonText(audit.get("after"));
            assertThat(afterText)
                    .doesNotContain(CURRENT_KEY)
                    .doesNotContain(PREVIOUS_KEY)
                    .doesNotContain("wrong-mysql-alarm-key")
                    .doesNotContain("mysql-alarm-jwt-secret");
        }
        assertThat(count("work_order")).isZero();
        assertThat(count("equipment_event")).isZero();

        clock.advance(java.time.Duration.ofSeconds(60));
        HttpResponse<String> afterWindow = postAlarm("wrong-mysql-alarm-key", body, Map.of());
        assertThat(afterWindow.statusCode()).isEqualTo(401);
        assertThat(countWhere("audit_log", "id <> " + openingAuditId)).isEqualTo(12);
    }

    @Test
    void aliasResolutionMergeRulesQueueAndDedupReviewPersistInMysql() throws Exception {
        long supervisorId = userId("supervisor1");
        long operatorId = userId("operator1");
        String supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        String operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");

        HttpResponse<String> aliasMapped = postAlarm(CURRENT_KEY,
                alarmBody("CP-01-002", "00000000-0000-4000-8000-000000000201",
                        "2026-12-17T09:00:00+08:00", null, "E021", null,
                        null, null, null, false, null, null),
                Map.of());
        assertThat(aliasMapped.statusCode()).isEqualTo(201);
        long aliasOrderId = ((Number) json(aliasMapped).get("work_order_id")).longValue();
        Map<String, Object> aliasOrder = jdbcTemplate.queryForMap(
                "select * from work_order where id = ?", aliasOrderId);
        assertThat(aliasOrder.get("fault_type_code")).isEqualTo("low_pressure");
        assertThat(aliasOrder.get("source_fault_code")).isEqualTo("E021");
        assertThat(aliasOrder.get("priority")).isEqualTo("high");
        assertThat(aliasOrder.get("title")).isEqualTo("CP-01-002 排气压力低告警");

        HttpResponse<String> created = postAlarm(CURRENT_KEY,
                alarmBody("CP-01-001", "00000000-0000-4000-8000-000000000101",
                        "2026-12-17T09:00:00+08:00", null, "E057", "正常高温",
                        "105.5", null, null, true, null, null),
                Map.of());
        assertThat(created.statusCode()).isEqualTo(201);
        long workOrderId = ((Number) json(created).get("work_order_id")).longValue();

        HttpResponse<String> over300 = postAlarm(CURRENT_KEY,
                alarmBody("CP-01-001", "00000000-0000-4000-8000-000000000102",
                        "2026-12-17T08:59:59+08:00", null, "E057", "早于建单",
                        "105.5", null, null, false, null, null),
                Map.of());
        assertThat(over300.statusCode()).isEqualTo(200);
        assertThat(json(over300).get("dedup_review_status")).isEqualTo("pending");
        assertThat(json(over300).get("dedup_review_reason")).isEqualTo("over_300s");

        HttpResponse<String> conflict = postAlarm(CURRENT_KEY,
                alarmBody("CP-01-001", "00000000-0000-4000-8000-000000000103",
                        "2026-12-17T09:00:00+08:00", "overheat", "E057", "同时发现漏油",
                        "105.5", null, null, false, null, null),
                Map.of());
        assertThat(conflict.statusCode()).isEqualTo(200);
        assertThat(json(conflict).get("dedup_review_status")).isEqualTo("pending");
        assertThat(json(conflict).get("dedup_review_reason")).isEqualTo("content_conflict");

        HttpResponse<String> ambiguous = postAlarm(CURRENT_KEY,
                alarmBody("CP-02-001", "00000000-0000-4000-8000-000000000291",
                        "2026-12-17T09:00:00+08:00", null, "E999", "设备高温并漏油",
                        null, null, null, false, null, null),
                Map.of());
        assertThat(ambiguous.statusCode()).isEqualTo(400);
        assertThat(json(ambiguous).get("code")).isEqualTo("FAULT_TYPE_AMBIGUOUS");
        HttpResponse<String> unknown = postAlarm(CURRENT_KEY,
                alarmBody("CP-02-001", "00000000-0000-4000-8000-000000000292",
                        "2026-12-17T09:00:00+08:00", null, "E999", "完全无法判断的故障描述",
                        null, null, null, false, null, null),
                Map.of());
        assertThat(unknown.statusCode()).isEqualTo(400);
        assertThat(json(unknown).get("code")).isEqualTo("FAULT_TYPE_UNKNOWN");
        HttpResponse<String> outOfRange = postAlarm(CURRENT_KEY,
                alarmBody("CP-02-001", "00000000-0000-4000-8000-000000000293",
                        "2026-12-17T01:05:01Z", "overheat", "E057", "过晚",
                        null, null, null, false, null, null),
                Map.of());
        assertThat(outOfRange.statusCode()).isEqualTo(400);
        assertThat(json(outOfRange).get("code")).isEqualTo("EVENT_TIME_OUT_OF_RANGE");
        assertThat(count("work_order")).isEqualTo(2);
        assertThat(count("equipment_event")).isEqualTo(4);
        assertThat(count("work_order_source_event")).isEqualTo(4);

        long rowOver300 = sourceEventRowId("00000000-0000-4000-8000-000000000102");
        long rowConflict = sourceEventRowId("00000000-0000-4000-8000-000000000103");
        HttpResponse<String> listPending = get("/api/source-events", supervisorToken);
        assertThat(listPending.statusCode()).isEqualTo(200);
        Map<String, Object> listBody = json(listPending);
        assertThat(((Number) listBody.get("total")).intValue()).isEqualTo(2);
        assertThat(((Number) listBody.get("page")).intValue()).isEqualTo(1);
        assertThat(((Number) listBody.get("size")).intValue()).isEqualTo(20);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) listBody.get("items");
        assertThat(items).hasSize(2);
        Map<String, Object> conflictItem = items.stream()
                .filter(item -> ((Number) item.get("event_row_id")).longValue() == rowConflict)
                .findFirst().orElseThrow();
        assertThat(((Number) conflictItem.get("work_order_id")).longValue()).isEqualTo(workOrderId);
        assertThat(conflictItem.get("source_type")).isEqualTo("alarm");
        assertThat(conflictItem.get("event_type")).isEqualTo("alarm");
        assertThat(conflictItem.get("event_time")).isEqualTo("2026-12-17T01:00:00Z");
        assertThat(conflictItem.get("source_fault_code")).isEqualTo("E057");
        assertThat(conflictItem.get("raw_fault_text")).isEqualTo("同时发现漏油");
        assertThat(conflictItem.get("dedup_review_reason")).isEqualTo("content_conflict");
        assertThat(conflictItem.get("reviewed_by")).isNull();

        HttpResponse<String> pageOne = get(
                "/api/source-events?dedup_review_status=pending&page=1&size=1", supervisorToken);
        assertThat(pageOne.statusCode()).isEqualTo(200);
        assertThat((List<?>) json(pageOne).get("items")).hasSize(1);
        assertThat(((Number) json(pageOne).get("total")).intValue()).isEqualTo(2);
        HttpResponse<String> invalidList = get("/api/source-events?dedup_review_status=bad",
                supervisorToken);
        assertThat(invalidList.statusCode()).isEqualTo(400);
        assertThat(json(invalidList).get("code")).isEqualTo("VALIDATION_ERROR");
        assertThat(get("/api/source-events", operatorToken).statusCode()).isEqualTo(403);

        String over300ReviewBody = "{\"decision\":\"resolved_merged\",\"comment\":\"确认并入\"}";
        HttpResponse<String> reviewed = postJson(
                "/api/source-events/" + rowOver300 + "/dedup-review",
                over300ReviewBody, Map.of("Idempotency-Key", "mysql-review-0001"), supervisorToken);
        assertThat(reviewed.statusCode()).isEqualTo(200);
        Map<String, Object> reviewedBody = json(reviewed);
        assertThat(((Number) reviewedBody.get("event_row_id")).longValue()).isEqualTo(rowOver300);
        assertThat(((Number) reviewedBody.get("work_order_id")).longValue()).isEqualTo(workOrderId);
        assertThat(reviewedBody.get("dedup_review_status")).isEqualTo("resolved_merged");
        assertThat(((Number) reviewedBody.get("reviewed_by")).longValue()).isEqualTo(supervisorId);
        assertThat(reviewedBody.get("reviewed_at")).isEqualTo("2026-12-17T01:00:00Z");
        assertThat(reviewedBody.get("review_comment")).isEqualTo("确认并入");

        Map<String, Object> reviewedRow = jdbcTemplate.queryForMap(
                "select * from work_order_source_event where id = ?", rowOver300);
        assertThat(reviewedRow.get("dedup_review_status")).isEqualTo("resolved_merged");
        assertThat(((Number) reviewedRow.get("reviewed_by")).longValue()).isEqualTo(supervisorId);
        assertThat(timestamp(reviewedRow.get("reviewed_at"))).isEqualTo(T0);
        assertThat(reviewedRow.get("review_comment")).isEqualTo("确认并入");
        Map<String, Object> reviewAudit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'work_order.dedup_reviewed' order by id limit 1");
        assertThat(reviewAudit.get("object_type")).isEqualTo("work_order");
        assertThat(((Number) reviewAudit.get("object_id")).longValue()).isEqualTo(workOrderId);
        assertThat(((Number) reviewAudit.get("actor_id")).longValue()).isEqualTo(supervisorId);
        assertThat(reviewAudit.get("actor_role")).isEqualTo("supervisor");
        assertThat(parseJson(reviewAudit.get("before")).get("dedup_review_status"))
                .isEqualTo("pending");
        Map<String, Object> reviewAuditAfter = parseJson(reviewAudit.get("after"));
        assertThat(reviewAuditAfter.get("dedup_review_status")).isEqualTo("resolved_merged");
        assertThat(reviewAuditAfter.get("review_comment")).isEqualTo("确认并入");
        Map<String, Object> idem = jdbcTemplate.queryForMap(
                "select * from idempotency_record where endpoint = 'POST /api/source-events/{event_row_id}/dedup-review' "
                        + "and idempotency_key = 'mysql-review-0001'");
        assertThat(idem.get("state")).isEqualTo("completed");
        assertThat(((Number) idem.get("response_status")).intValue()).isEqualTo(200);
        Map<String, Object> cachedResponse = parseJson(idem.get("response_body"));
        assertThat(((Number) cachedResponse.get("reviewed_by")).longValue()).isEqualTo(supervisorId);
        assertThat(cachedResponse.get("dedup_review_status")).isEqualTo("resolved_merged");

        HttpResponse<String> replay = postJson(
                "/api/source-events/" + rowOver300 + "/dedup-review",
                "{\"comment\":\"确认并入\",\"decision\":\"resolved_merged\"}",
                Map.of("Idempotency-Key", "mysql-review-0001"), supervisorToken);
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(replay)).isEqualTo(reviewedBody);
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from audit_log where action = 'work_order.dedup_reviewed'",
                Integer.class)).isEqualTo(1);

        HttpResponse<String> separate = postJson(
                "/api/source-events/" + rowConflict + "/dedup-review",
                "{\"decision\":\"resolved_separate\",\"comment\":\"不是重复故障\"}",
                Map.of("Idempotency-Key", "mysql-review-0002"), supervisorToken);
        assertThat(separate.statusCode()).isEqualTo(200);
        assertThat(json(separate).get("dedup_review_status")).isEqualTo("resolved_separate");
        Map<String, Object> separateRow = jdbcTemplate.queryForMap(
                "select * from work_order_source_event where id = ?", rowConflict);
        assertThat(((Number) separateRow.get("work_order_id")).longValue()).isEqualTo(workOrderId);
        assertThat(separateRow.get("dedup_review_status")).isEqualTo("resolved_separate");
        assertThat(separateRow.get("review_comment")).isEqualTo("不是重复故障");
        assertThat(count("work_order")).isEqualTo(2);
        assertThat(count("work_order_source_event")).isEqualTo(4);
        assertThat(jdbcTemplate.queryForObject(
                "select status from work_order where id = ?", String.class, workOrderId))
                .isEqualTo("pending_dispatch");
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from audit_log where action = 'work_order.dedup_reviewed'",
                Integer.class)).isEqualTo(2);

        HttpResponse<String> secondReview = postJson(
                "/api/source-events/" + rowConflict + "/dedup-review",
                "{\"decision\":\"resolved_merged\",\"comment\":\"再次裁决\"}",
                Map.of("Idempotency-Key", "mysql-review-0003"), supervisorToken);
        assertThat(secondReview.statusCode()).isEqualTo(409);
        assertThat(json(secondReview).get("code")).isEqualTo("INVALID_TRANSITION");
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from idempotency_record where idempotency_key = 'mysql-review-0003'",
                Integer.class)).isZero();
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from audit_log where action = 'work_order.dedup_reviewed'",
                Integer.class)).isEqualTo(2);

        assertThat(((Number) json(get("/api/source-events?dedup_review_status=pending", supervisorToken))
                .get("total")).intValue()).isZero();
        assertThat(((Number) json(get("/api/source-events?dedup_review_status=resolved_merged", supervisorToken))
                .get("total")).intValue()).isEqualTo(1);
        assertThat(((Number) json(get("/api/source-events?dedup_review_status=resolved_separate", supervisorToken))
                .get("total")).intValue()).isEqualTo(1);
    }

    @Test
    void simulatedAlarmRequiresSupervisorAndUsesIdempotencyInMysql() throws Exception {
        long supervisorId = userId("supervisor1");
        long operatorId = userId("operator1");
        long equipmentId = equipmentId("CP-01-001");
        String supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        String operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        String body = simulatedBody("2026-12-17T09:00:00+08:00", "E057", "105.5");

        assertThat(postJson("/api/equipment/" + equipmentId + "/simulated-alarms", body,
                Map.of("Idempotency-Key", "mysql-sim-0001"), null).statusCode()).isEqualTo(401);
        assertThat(postJson("/api/equipment/" + equipmentId + "/simulated-alarms", body,
                Map.of("Idempotency-Key", "mysql-sim-0001"), operatorToken).statusCode()).isEqualTo(403);
        assertThat(postJson("/api/equipment/" + equipmentId + "/simulated-alarms", body,
                Map.of(), supervisorToken).statusCode()).isEqualTo(400);
        assertThat(count("work_order")).isZero();
        assertThat(count("equipment_event")).isZero();

        HttpResponse<String> created = postJson("/api/equipment/" + equipmentId + "/simulated-alarms", body,
                Map.of("Idempotency-Key", "mysql-sim-0001"), supervisorToken);
        assertThat(created.statusCode()).isEqualTo(201);
        Map<String, Object> createdBody = json(created);
        long workOrderId = ((Number) createdBody.get("work_order_id")).longValue();
        String sourceEventId = (String) createdBody.get("source_event_id");
        assertThat(UUID.fromString(sourceEventId).toString()).isEqualTo(sourceEventId);
        assertThat(createdBody.get("order_no")).isEqualTo("WO-20261217-0001");
        assertThat(createdBody.get("merged")).isEqualTo(false);

        Map<String, Object> order = jdbcTemplate.queryForMap(
                "select * from work_order where id = ?", workOrderId);
        assertThat(order.get("source_type")).isEqualTo("alarm");
        assertThat(order.get("source_fault_code")).isEqualTo("E057");
        assertThat(order.get("fault_type_code")).isEqualTo("overheat");
        assertThat(order.get("reporter_id")).isNull();
        assertThat(order.get("title")).isEqualTo("CP-01-001 排气温度高告警");
        assertThat(order.get("description")).isNull();
        Map<String, Object> event = jdbcTemplate.queryForMap(
                "select * from equipment_event where source_event_id = ?", sourceEventId);
        assertThat(event.get("source_type")).isEqualTo("alarm");
        assertThat(event.get("event_type")).isEqualTo("alarm");
        assertThat(parseJson(event.get("payload")).get("equipment_code")).isEqualTo("CP-01-001");
        Map<String, Object> createdAudit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'work_order.created' and object_id = ?", workOrderId);
        assertThat(((Number) createdAudit.get("actor_id")).longValue()).isEqualTo(supervisorId);
        assertThat(createdAudit.get("actor_role")).isEqualTo("supervisor");
        assertThat(parseJson(createdAudit.get("after")).get("reporter_id")).isNull();
        Map<String, Object> idem = jdbcTemplate.queryForMap(
                "select * from idempotency_record where idempotency_key = 'mysql-sim-0001'");
        assertThat(idem.get("endpoint")).isEqualTo("POST /api/equipment/{id}/simulated-alarms");
        assertThat(idem.get("state")).isEqualTo("completed");
        assertThat(((Number) idem.get("response_status")).intValue()).isEqualTo(201);
        // Independently computed fixed expectation (seeded CP-01-001 id is deterministic; reference hash outside HashService).
        assertThat(idem.get("request_hash"))
                .isEqualTo("305c42085e48df2b7403e76b1a9d84aef546d69bbdc07affdb088ef2ed685430");

        HttpResponse<String> replay = postJson("/api/equipment/" + equipmentId + "/simulated-alarms",
                "{\"temperature_c\":\"105.5\",\"alarm_code\":\"E057\","
                        + "\"occurred_at\":\"2026-12-17T09:00:00+08:00\"}",
                Map.of("Idempotency-Key", "mysql-sim-0001"), supervisorToken);
        assertThat(replay.statusCode()).isEqualTo(201);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(replay)).isEqualTo(createdBody);
        assertThat(count("work_order")).isEqualTo(1);
        assertThat(count("equipment_event")).isEqualTo(1);
        assertThat(count("work_order_source_event")).isEqualTo(1);
        assertThat(countWhere("audit_log", "id <> " + openingAuditId)).isEqualTo(1);

        HttpResponse<String> conflict = postJson("/api/equipment/" + equipmentId + "/simulated-alarms",
                simulatedBody("2026-12-17T09:00:00+08:00", "E057", "106.0"),
                Map.of("Idempotency-Key", "mysql-sim-0001"), supervisorToken);
        assertThat(conflict.statusCode()).isEqualTo(409);
        assertThat(json(conflict).get("code")).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");

        HttpResponse<String> merged = postJson("/api/equipment/" + equipmentId + "/simulated-alarms", body,
                Map.of("Idempotency-Key", "mysql-sim-0002"), supervisorToken);
        assertThat(merged.statusCode()).isEqualTo(201);
        Map<String, Object> mergedBody = json(merged);
        assertThat(((Number) mergedBody.get("work_order_id")).longValue()).isEqualTo(workOrderId);
        assertThat(mergedBody.get("merged")).isEqualTo(true);
        assertThat(count("work_order")).isEqualTo(1);
        assertThat(count("equipment_event")).isEqualTo(2);
        assertThat(count("work_order_source_event")).isEqualTo(2);
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from audit_log where action = 'work_order.created'", Integer.class)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from audit_log where action = 'work_order.merged'", Integer.class)).isEqualTo(1);

        HttpResponse<String> unknownEquipment = postJson("/api/equipment/999999/simulated-alarms", body,
                Map.of("Idempotency-Key", "mysql-sim-0003"), supervisorToken);
        assertThat(unknownEquipment.statusCode()).isEqualTo(404);
        assertThat(json(unknownEquipment).get("code")).isEqualTo("NOT_FOUND");
        HttpResponse<String> missingOccurredAt = postJson(
                "/api/equipment/" + equipmentId + "/simulated-alarms",
                "{\"alarm_code\":\"E057\"}",
                Map.of("Idempotency-Key", "mysql-sim-0004"), supervisorToken);
        assertThat(missingOccurredAt.statusCode()).isEqualTo(400);
        assertThat(json(missingOccurredAt).get("code")).isEqualTo("VALIDATION_ERROR");
    }

    @Test
    void concurrentDifferentAlarmEventsCreateSingleOpenWorkOrderInMysql() throws Exception {
        long equipmentId = equipmentId("CP-01-001");
        int concurrency = 10;
        ExecutorService pool = Executors.newFixedThreadPool(concurrency);
        CountDownLatch ready = new CountDownLatch(concurrency);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<HttpResponse<String>>> futures = new ArrayList<>();
            for (int i = 0; i < concurrency; i++) {
                String sourceEventId = "00000000-0000-4000-8000-0000000004" + String.format("%02d", i);
                String body = alarmBody("CP-01-001", sourceEventId,
                        "2026-12-17T09:00:00+08:00", null, "E057", "并发告警",
                        "105.5", null, null, true, null, null);
                Callable<HttpResponse<String>> task = () -> {
                    ready.countDown();
                    start.await(5, TimeUnit.SECONDS);
                    return postAlarm(CURRENT_KEY, body, Map.of());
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
                    "select count(*) from audit_log where action = 'work_order.created'", Integer.class)).isEqualTo(1);
            assertThat(jdbcTemplate.queryForObject(
                    "select count(*) from audit_log where action = 'work_order.merged'", Integer.class))
                    .isEqualTo(concurrency - 1);
            assertThat(jdbcTemplate.queryForObject(
                    "select last_seq from work_order_no_seq where biz_date = '20261217'", Integer.class)).isEqualTo(1);
            assertThat(jdbcTemplate.queryForObject("select status from equipment where id = ?",
                    String.class, equipmentId)).isEqualTo("down");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentDuplicateSourceEventIsNaturalIdempotentInMysql() throws Exception {
        int concurrency = 10;
        String body = v07AlarmBody("00000000-0000-4000-8000-000000000501");
        ExecutorService pool = Executors.newFixedThreadPool(concurrency);
        CountDownLatch ready = new CountDownLatch(concurrency);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<HttpResponse<String>>> futures = new ArrayList<>();
            for (int i = 0; i < concurrency; i++) {
                Callable<HttpResponse<String>> task = () -> {
                    ready.countDown();
                    start.await(5, TimeUnit.SECONDS);
                    return postAlarm(CURRENT_KEY, body, Map.of());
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
            long duplicateCount = responses.stream().filter(response -> response.statusCode() == 200).count();
            assertThat(createdCount).isEqualTo(1);
            assertThat(duplicateCount).isEqualTo(concurrency - 1);
            List<Long> workOrderIds = new ArrayList<>();
            long duplicatesFlagged = 0;
            for (HttpResponse<String> response : responses) {
                Map<String, Object> responseBody = json(response);
                workOrderIds.add(((Number) responseBody.get("work_order_id")).longValue());
                if (Boolean.TRUE.equals(responseBody.get("duplicate"))) {
                    duplicatesFlagged++;
                }
            }
            assertThat(workOrderIds).allMatch(id -> id.equals(workOrderIds.getFirst()));
            assertThat(duplicatesFlagged).isEqualTo(concurrency - 1);

            assertThat(count("work_order")).isEqualTo(1);
            assertThat(count("equipment_event")).isEqualTo(1);
            assertThat(count("work_order_source_event")).isEqualTo(1);
            assertThat(count("downtime")).isEqualTo(1);
            assertThat(count("downtime_work_order")).isEqualTo(1);
            assertThat(countWhere("audit_log", "id <> " + openingAuditId)).isEqualTo(1);
            assertThat(jdbcTemplate.queryForObject(
                    "select last_seq from work_order_no_seq where biz_date = '20261217'", Integer.class)).isEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void concurrentSameSourceEventDifferentPayloadHashConflictsInMysql() throws Exception {
        int concurrency = 2;
        String sourceEventId = "00000000-0000-4000-8000-000000000601";
        String firstBody = alarmBody("CP-01-001", sourceEventId,
                "2026-12-17T09:00:00+08:00", null, "E057", "并发冲突甲",
                "105.5", null, null, true, null, null);
        String secondBody = alarmBody("CP-01-001", sourceEventId,
                "2026-12-17T09:00:00+08:00", null, "E057", "并发冲突乙",
                "106.0", null, null, true, null, null);
        ExecutorService pool = Executors.newFixedThreadPool(concurrency);
        CountDownLatch ready = new CountDownLatch(concurrency);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<HttpResponse<String>>> futures = new ArrayList<>();
            for (String body : List.of(firstBody, secondBody)) {
                Callable<HttpResponse<String>> task = () -> {
                    ready.countDown();
                    start.await(5, TimeUnit.SECONDS);
                    return postAlarm(CURRENT_KEY, body, Map.of());
                };
                futures.add(pool.submit(task));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<HttpResponse<String>> responses = new ArrayList<>();
            for (Future<HttpResponse<String>> future : futures) {
                responses.add(future.get(30, TimeUnit.SECONDS));
            }
            assertThat(responses.stream().filter(response -> response.statusCode() == 201).count())
                    .isEqualTo(1);
            List<HttpResponse<String>> conflicts = responses.stream()
                    .filter(response -> response.statusCode() == 409).toList();
            assertThat(conflicts).hasSize(1);
            assertThat(json(conflicts.getFirst()).get("code")).isEqualTo("SOURCE_EVENT_CONFLICT");

            assertThat(count("work_order")).isEqualTo(1);
            assertThat(count("equipment_event")).isEqualTo(1);
            assertThat(count("work_order_source_event")).isEqualTo(1);
            assertThat(count("downtime")).isEqualTo(1);
            assertThat(count("downtime_work_order")).isEqualTo(1);
            assertThat(countWhere("audit_log", "id <> " + openingAuditId)).isEqualTo(1);
            assertThat(jdbcTemplate.queryForObject(
                    "select last_seq from work_order_no_seq where biz_date = '20261217'", Integer.class))
                    .isEqualTo(1);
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

    private long sourceEventRowId(String sourceEventId) {
        Long id = jdbcTemplate.queryForObject(
                "select id from work_order_source_event where source_type = 'alarm' and source_event_id = ?",
                Long.class, sourceEventId);
        return id == null ? 0L : id;
    }

    private String token(long userId, String username, Role role, String workshop) {
        return jwtTokenService.issue(userId, username, role.code(), workshop).value();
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

    private HttpResponse<String> postAlarm(String alarmKey, String body, Map<String, String> headers)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + "/api/integrations/alarms"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (alarmKey != null) {
            builder.header("X-Alarm-Key", alarmKey);
        }
        headers.forEach(builder::header);
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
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

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseJson(Object raw) {
        if (raw == null) {
            return Map.of();
        }
        return jsonMapper.readValue(jsonText(raw), Map.class);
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
