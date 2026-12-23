package com.equipops.intake.web;

import static com.equipops.testsupport.TestValues.*;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import com.equipops.intake.AlarmRateLimiter;
import com.equipops.shared.canonical.HashService;
import com.equipops.shared.security.Role;
import com.equipops.testsupport.AlarmRequestBodies;
import com.equipops.testsupport.MySqlTestSupport;
import com.equipops.testsupport.MutableClock;
import com.equipops.testsupport.JsonAssertions;
import com.equipops.testsupport.JdbcRowAssertions;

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
class AlarmIntakeMySqlIntegrationTest extends MySqlTestSupport {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");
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

    @Autowired
    private MutableClock clock;

    @Autowired
    private AlarmRateLimiter alarmRateLimiter;

    private long openingAuditId;

    @BeforeEach
    void resetDatabaseAndClock() throws Exception {
        clock.setInstant(T0);
        alarmRateLimiter.clear();
        cleanupBusinessRows();
        seedDatabase();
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
        Map<String, Object> responseBody = assertJsonStatus(response, 201);
        long workOrderId = longValue(responseBody, "work_order_id");
        long episodeId = longValue(responseBody, "alarm_episode_id");
        JsonAssertions.assertFields(responseBody,
                "order_no", "WO-20261217-0001", "status", "pending_dispatch",
                "source_event_id", "00000000-0000-4000-8000-000000000101",
                "merged", false, "duplicate", false,
                "dedup_review_status", "none", "dedup_review_reason", null,
                "aggregated", false);

        Map<String, Object> workOrder = jdbcTemplate.queryForMap(
                "select * from work_order where id = ?", workOrderId);
        JdbcRowAssertions.assertFields(workOrder,
                "order_no", "WO-20261217-0001", "equipment_id", equipmentId,
                "equipment_type", "air_compressor", "sla_class", "A",
                "source_type", "alarm", "source_fault_code", "E057",
                "fault_type_code", "overheat", "priority", "urgent",
                "status", "pending_dispatch", "title", "CP-01-001 排气温度高告警",
                "description", null, "is_downtime", true, "reporter_id", null,
                "dedup_key", equipmentId + ":overheat",
                "active_dedup_key", equipmentId + ":overheat",
                "created_at", T0, "updated_at", T0);

        Map<String, Object> event = jdbcTemplate.queryForMap(
                "select * from equipment_event where source_type = 'alarm' and source_event_id = ?",
                "00000000-0000-4000-8000-000000000101");
        JdbcRowAssertions.assertFields(event,
                "event_type", "alarm", "occurred_at", T0,
                "received_at", T0, "payload_hash", V07_PAYLOAD_HASH,
                "alarm_episode_id", episodeId, "result_work_order_id", workOrderId,
                "aggregated", false);
        Map<String, Object> episode = jdbcTemplate.queryForMap(
                "select * from alarm_episode where id = ?", episodeId);
        JdbcRowAssertions.assertFields(episode,
                "equipment_id", equipmentId, "fault_type_code", "overheat",
                "work_order_id", workOrderId, "status", "active",
                "started_at", T0, "last_seen_at", T0,
                "occurrence_count", 1, "window_count", 1, "recovered_at", null);
        assertThat(jdbcTemplate.queryForObject(
                "select action from audit_log where action = 'alarm.episode_started' and object_id = ?",
                String.class, episodeId)).isEqualTo("alarm.episode_started");
        assertThat(HashService.payloadHash(jsonText(event.get("payload")))).isEqualTo(V07_PAYLOAD_HASH);
        Map<String, Object> payload = parseJson(event.get("payload"));
        assertThat(payload.keySet()).containsExactlyInAnyOrder(
                "equipment_code", "occurred_at", "alarm_code", "fault_type_code",
                "raw_fault_text", "temperature_c", "vibration_mm_s", "current_a", "is_downtime");
        JsonAssertions.assertFields(payload,
                "equipment_code", "CP-01-001", "occurred_at", "2026-12-17T09:00:00+08:00",
                "alarm_code", "E057", "raw_fault_text", "排气温度高", "is_downtime", true);

        Map<String, Object> sourceEvent = jdbcTemplate.queryForMap(
                "select * from work_order_source_event where source_type = 'alarm' and source_event_id = ?",
                "00000000-0000-4000-8000-000000000101");
        JdbcRowAssertions.assertFields(sourceEvent,
                "work_order_id", workOrderId, "event_type", "alarm",
                "event_time", T0, "payload_hash", V07_PAYLOAD_HASH,
                "dedup_review_status", "none", "dedup_review_reason", null);

        Map<String, Object> history = jdbcTemplate.queryForMap(
                "select * from work_order_status_history where work_order_id = ?", workOrderId);
        JdbcRowAssertions.assertFields(history,
                "from_status", null, "to_status", "pending_dispatch",
                "operator_id", null, "entered_at", T0, "left_at", null);

        Map<String, Object> downtime = jdbcTemplate.queryForMap(
                "select * from downtime where equipment_id = ? and status = 'active'", equipmentId);
        long downtimeId = longValue(downtime, "id");
        JdbcRowAssertions.assertFields(downtime, "started_at", T0, "reason", "排气温度高", "source", "alarm");
        Map<String, Object> link = jdbcTemplate.queryForMap(
                "select * from downtime_work_order where downtime_id = ? and work_order_id = ?",
                downtimeId, workOrderId);
        JdbcRowAssertions.assertFields(link, "relation_type", "primary");
        assertThat(equipmentStatus(equipmentId)).isEqualTo("down");

        Map<String, Object> audit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'work_order.created' and object_id = ?", workOrderId);
        JdbcRowAssertions.assertFields(audit,
                "actor_id", null, "actor_role", null,
                "object_type", "work_order", "trace_id", "trace-mysql-alarm-0001");
        assertThat(jdbcTemplate.queryForObject(
                "select `before` from audit_log where action = 'work_order.created' and object_id = ?",
                String.class, workOrderId)).isNull();
        Map<String, Object> auditAfter = parseJson(audit.get("after"));
        JsonAssertions.assertFields(auditAfter,
                "order_no", "WO-20261217-0001", "status", "pending_dispatch",
                "equipment_id", equipmentId, "fault_type_code", "overheat",
                "source_type", "alarm", "reporter_id", null,
                "priority", "urgent", "is_downtime", true,
                "downtime_id", downtimeId, "downtime_role", "primary");
        assertThat(lastSeq()).isEqualTo(1);
        assertTableCounts("idempotency_record", 0);

        HttpResponse<String> duplicate = postAlarm(PREVIOUS_KEY, body, Map.of());
        Map<String, Object> duplicateBody = assertJsonStatus(duplicate, 200);
        JsonAssertions.assertFields(duplicateBody,
                "work_order_id", workOrderId, "duplicate", true, "merged", false);
        assertTableCounts(
                "work_order", 1, "equipment_event", 1, "work_order_source_event", 1,
                "downtime", 1, "downtime_work_order", 1, "alarm_episode", 1);
        assertThat(newAuditCount()).isEqualTo(2);
        assertThat(auditCount("alarm.episode_started")).isEqualTo(1);

        HttpResponse<String> conflict = postAlarm(CURRENT_KEY,
                body.replace("\"temperature_c\":\"105.5\"", "\"temperature_c\":\"106.0\""), Map.of());
        assertError(conflict, 409, "SOURCE_EVENT_CONFLICT");
        assertTableCounts(
                "work_order", 1,
                "equipment_event", 1,
                "work_order_source_event", 1);
        assertThat(newAuditCount()).isEqualTo(2);
    }

    @Test
    void alarmEpisodeAggregationWindowSummaryRecoveryAndListPersistInMysql() throws Exception {
        long equipmentId = equipmentId("CP-01-001");
        HttpResponse<String> first = postAlarm(CURRENT_KEY,
                alarmBody("CP-01-001", "00000000-0000-4000-8000-000000000411",
                        "2026-12-17T09:00:00+08:00", null, "E057", "排气温度高",
                        "105.5", null, null, true, null, null),
                Map.of());
        Map<String, Object> firstBody = assertJsonStatus(first, 201);
        long workOrderId = longValue(firstBody, "work_order_id");
        long episodeId = longValue(firstBody, "alarm_episode_id");

        HttpResponse<String> repeat = postAlarm(CURRENT_KEY,
                alarmBody("CP-01-001", "00000000-0000-4000-8000-000000000412",
                        "2026-12-17T09:01:00+08:00", null, "E057", "排气温度高",
                        "105.7", null, null, true, null, null),
                Map.of());
        Map<String, Object> repeatBody = assertJsonStatus(repeat, 200);
        JsonAssertions.assertFields(repeatBody,
                "work_order_id", workOrderId, "merged", true, "aggregated", true,
                "alarm_episode_id", episodeId, "dedup_review_status", "none");
        assertTableCounts("work_order", 1, "equipment_event", 2,
                "work_order_source_event", 1, "alarm_episode", 1);
        assertThat(countWhere("equipment_event",
                "source_event_id = '00000000-0000-4000-8000-000000000412' and aggregated = 1 "
                        + "and alarm_episode_id = " + episodeId
                        + " and result_work_order_id = " + workOrderId)).isEqualTo(1);
        assertThat(countWhere("work_order_source_event",
                "source_event_id = '00000000-0000-4000-8000-000000000412'")).isZero();
        assertThat(jdbcTemplate.queryForObject(
                "select occurrence_count from alarm_episode where id = ?", Integer.class, episodeId))
                .isEqualTo(2);

        clock.advance(Duration.ofMinutes(5));
        HttpResponse<String> rollover = postAlarm(CURRENT_KEY,
                alarmBody("CP-01-001", "00000000-0000-4000-8000-000000000413",
                        "2026-12-17T09:05:00+08:00", null, "E057", "排气温度高",
                        "106.0", null, null, true, null, null),
                Map.of());
        assertJsonStatus(rollover, 200);
        assertTableCounts("work_order", 1, "equipment_event", 3,
                "work_order_source_event", 2, "alarm_episode", 1);
        Map<String, Object> windowSource = jdbcTemplate.queryForMap(
                "select * from work_order_source_event where source_event_id = ?",
                "00000000-0000-4000-8000-000000000413");
        JdbcRowAssertions.assertFields(windowSource,
                "work_order_id", workOrderId, "event_type", "alarm",
                "dedup_review_status", "none", "dedup_review_reason", null);
        Map<String, Object> episode = jdbcTemplate.queryForMap(
                "select * from alarm_episode where id = ?", episodeId);
        JdbcRowAssertions.assertFields(episode,
                "work_order_id", workOrderId, "status", "active",
                "occurrence_count", 3, "window_count", 1,
                "window_started_at", T0.plus(Duration.ofMinutes(5)),
                "recovered_at", null);
        Map<String, Object> windowAudit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'alarm.window_aggregated' and object_id = ?",
                episodeId);
        JdbcRowAssertions.assertFields(windowAudit, "object_type", "alarm_episode");
        JsonAssertions.assertFields(parseJson(windowAudit.get("after")),
                "episode_id", episodeId, "equipment_id", equipmentId,
                "fault_type_code", "overheat", "work_order_id", workOrderId,
                "occurrence_count", 3, "source_event_id", "00000000-0000-4000-8000-000000000413",
                "new_window_count", 1);
        assertThat(auditCount("alarm.episode_started")).isEqualTo(1);
        assertThat(auditCount("alarm.window_aggregated")).isEqualTo(1);

        String recoveryBody = "{\"equipment_code\":\"CP-01-001\",\"fault_type_code\":\"overheat\","
                + "\"source_event_id\":\"00000000-0000-4000-8000-000000000414\","
                + "\"occurred_at\":\"2026-12-17T09:05:00+08:00\"}";
        HttpResponse<String> recovered = postJson("/api/integrations/alarms/recovery",
                recoveryBody, Map.of("X-Alarm-Key", CURRENT_KEY), null);
        assertThat(recovered.statusCode()).isEqualTo(200);
        Map<String, Object> recoveredBody = json(recovered);
        JsonAssertions.assertFields(recoveredBody,
                "equipment_code", "CP-01-001", "fault_type_code", "overheat",
                "episode_id", episodeId, "status", "recovered",
                "recovered_at", "2026-12-17T01:05:00Z", "recovered", true, "duplicate", false);
        Map<String, Object> recoveredEpisode = jdbcTemplate.queryForMap(
                "select * from alarm_episode where id = ?", episodeId);
        JdbcRowAssertions.assertFields(recoveredEpisode,
                "status", "recovered", "recovered_at", T0.plus(Duration.ofMinutes(5)),
                "occurrence_count", 3, "window_count", 1,
                "recovery_event_id", "00000000-0000-4000-8000-000000000414");
        Map<String, Object> recoveryEvent = jdbcTemplate.queryForMap(
                "select * from equipment_event where source_event_id = ?",
                "00000000-0000-4000-8000-000000000414");
        JdbcRowAssertions.assertFields(recoveryEvent,
                "source_type", "alarm", "event_type", "recovery",
                "alarm_episode_id", episodeId, "result_work_order_id", workOrderId,
                "aggregated", false, "occurred_at", T0.plus(Duration.ofMinutes(5)));
        Map<String, Object> recoveryAudit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'alarm.recovered' and object_id = ?",
                episodeId);
        JdbcRowAssertions.assertFields(recoveryAudit, "object_type", "alarm_episode");
        JsonAssertions.assertFields(parseJson(recoveryAudit.get("after")),
                "episode_id", episodeId, "work_order_id", workOrderId,
                "recovered_at", "2026-12-17T01:05:00Z",
                "recovery_event_id", "00000000-0000-4000-8000-000000000414");
        assertThat(jdbcTemplate.queryForObject(
                "select status from work_order where id = ?", String.class, workOrderId))
                .isEqualTo("pending_dispatch");
        assertThat(equipmentStatus(equipmentId)).isEqualTo("down");

        HttpResponse<String> replay = postJson("/api/integrations/alarms/recovery",
                recoveryBody, Map.of("X-Alarm-Key", CURRENT_KEY), null);
        assertThat(replay.statusCode()).isEqualTo(200);
        JsonAssertions.assertFields(json(replay),
                "episode_id", episodeId, "recovered", true, "duplicate", true);
        assertTableCounts("equipment_event", 4, "alarm_episode", 1);
        assertThat(auditCount("alarm.recovered")).isEqualTo(1);

        long supervisorId = userId("supervisor1");
        String supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        HttpResponse<String> list = get("/api/alarm-episodes?status=recovered&equipment_id="
                + equipmentId, supervisorToken);
        assertThat(list.statusCode()).isEqualTo(200);
        Map<String, Object> listBody = json(list);
        JsonAssertions.assertFields(listBody, "page", 1, "size", 20, "total", 1);
        assertThat((List<?>) listBody.get("items")).hasSize(1);
        JsonAssertions.assertFields(map(((List<?>) listBody.get("items")).getFirst()),
                "id", episodeId, "equipment_id", equipmentId, "asset_code", "CP-01-001",
                "fault_type_code", "overheat", "fault_type_name", "排气温度高",
                "work_order_id", workOrderId, "order_no", "WO-20261217-0001",
                "status", "recovered", "occurrence_count", 3, "window_count", 1);
        assertThat(get("/api/alarm-episodes", token(userId("operator1"), "operator1",
                Role.OPERATOR, "workshop_1")).statusCode()).isEqualTo(403);
    }

    @Test
    void alarmAuthFailuresRateLimitAndAuditMaskSecretsInMysql() throws Exception {
        String body = v07AlarmBody("00000000-0000-4000-8000-000000000111");

        HttpResponse<String> missing = postAlarm(null, body, Map.of());
        assertError(missing, 401, "AUTH_INVALID_CREDENTIALS");
        HttpResponse<String> wrong = postAlarm("wrong-mysql-alarm-key", body, Map.of());
        assertError(wrong, 401, "AUTH_INVALID_CREDENTIALS");

        for (int attempt = 3; attempt <= AlarmRateLimiter.MAX_FAILURES; attempt++) {
            assertThat(postAlarm("wrong-mysql-alarm-key", body, Map.of()).statusCode()).isEqualTo(401);
        }
        HttpResponse<String> rateLimited = postAlarm("wrong-mysql-alarm-key", body, Map.of());
        assertThat(rateLimited.headers().firstValue("Retry-After")).contains("60");
        assertError(rateLimited, 429, "AUTH_RATE_LIMITED");

        List<Map<String, Object>> audits = jdbcTemplate.queryForList(
                "select * from audit_log where action = 'alarm.auth_failed' order by id");
        assertThat(audits).hasSize(11);
        JdbcRowAssertions.assertFields(audits.get(0), "actor_id", null, "object_type", "integration");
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
        assertTableCounts("work_order", 0, "equipment_event", 0);

        clock.advance(Duration.ofSeconds(60));
        HttpResponse<String> afterWindow = postAlarm("wrong-mysql-alarm-key", body, Map.of());
        assertThat(afterWindow.statusCode()).isEqualTo(401);
        assertThat(newAuditCount()).isEqualTo(12);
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
        Map<String, Object> aliasBody = assertJsonStatus(aliasMapped, 201);
        long aliasOrderId = longValue(aliasBody, "work_order_id");
        Map<String, Object> aliasOrder = jdbcTemplate.queryForMap(
                "select * from work_order where id = ?", aliasOrderId);
        JdbcRowAssertions.assertFields(aliasOrder,
                "fault_type_code", "low_pressure", "source_fault_code", "E021",
                "priority", "high", "title", "CP-01-002 排气压力低告警");

        HttpResponse<String> created = postAlarm(CURRENT_KEY,
                alarmBody("CP-01-001", "00000000-0000-4000-8000-000000000101",
                        "2026-12-17T09:00:00+08:00", null, "E057", "正常高温",
                        "105.5", null, null, true, null, null),
                Map.of());
        Map<String, Object> createdBody = assertJsonStatus(created, 201);
        long workOrderId = longValue(createdBody, "work_order_id");

        HttpResponse<String> repeatWithinWindow = postAlarm(CURRENT_KEY,
                alarmBody("CP-01-001", "00000000-0000-4000-8000-000000000102",
                        "2026-12-17T08:59:59+08:00", null, "E057", "早于建单",
                        "105.5", null, null, false, null, null),
                Map.of());
        Map<String, Object> repeatBody = assertJsonStatus(repeatWithinWindow, 200);
        JsonAssertions.assertFields(repeatBody,
                "dedup_review_status", "none", "dedup_review_reason", null,
                "merged", true, "aggregated", true);
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from work_order_source_event where source_event_id = ?",
                Integer.class, "00000000-0000-4000-8000-000000000102")).isZero();
        assertThat(jdbcTemplate.queryForObject(
                "select json_extract(payload, '$.alarm_code') from equipment_event "
                        + "where source_event_id = ?", String.class,
                "00000000-0000-4000-8000-000000000102")).isEqualTo("\"E057\"");

        HttpResponse<String> conflict = postAlarm(CURRENT_KEY,
                alarmBody("CP-01-001", "00000000-0000-4000-8000-000000000103",
                        "2026-12-17T09:00:00+08:00", "overheat", "E057", "同时发现漏油",
                        "105.5", null, null, false, null, null),
                Map.of());
        Map<String, Object> conflictBody = assertJsonStatus(conflict, 200);
        JsonAssertions.assertFields(conflictBody,
                "dedup_review_status", "pending", "dedup_review_reason", "content_conflict");
        HttpResponse<String> conflictSecond = postAlarm(CURRENT_KEY,
                alarmBody("CP-01-001", "00000000-0000-4000-8000-000000000104",
                        "2026-12-17T09:00:00+08:00", "overheat", "E057", "同时发现异响",
                        "105.5", null, null, false, null, null),
                Map.of());
        Map<String, Object> conflictSecondBody = assertJsonStatus(conflictSecond, 200);
        JsonAssertions.assertFields(conflictSecondBody,
                "dedup_review_status", "pending", "dedup_review_reason", "content_conflict");

        HttpResponse<String> ambiguous = postAlarm(CURRENT_KEY,
                alarmBody("CP-02-001", "00000000-0000-4000-8000-000000000291",
                        "2026-12-17T09:00:00+08:00", null, "E999", "设备高温并漏油",
                        null, null, null, false, null, null),
                Map.of());
        assertError(ambiguous, 400, "FAULT_TYPE_AMBIGUOUS");
        HttpResponse<String> unknown = postAlarm(CURRENT_KEY,
                alarmBody("CP-02-001", "00000000-0000-4000-8000-000000000292",
                        "2026-12-17T09:00:00+08:00", null, "E999", "完全无法判断的故障描述",
                        null, null, null, false, null, null),
                Map.of());
        assertError(unknown, 400, "FAULT_TYPE_UNKNOWN");
        HttpResponse<String> outOfRange = postAlarm(CURRENT_KEY,
                alarmBody("CP-02-001", "00000000-0000-4000-8000-000000000293",
                        "2026-12-17T01:05:01Z", "overheat", "E057", "过晚",
                        null, null, null, false, null, null),
                Map.of());
        assertError(outOfRange, 400, "EVENT_TIME_OUT_OF_RANGE");
        assertTableCounts(
                "work_order", 2, "equipment_event", 5, "work_order_source_event", 4);

        long rowOver300 = sourceEventRowId("00000000-0000-4000-8000-000000000103");
        long rowConflict = sourceEventRowId("00000000-0000-4000-8000-000000000104");
        HttpResponse<String> listPending = get("/api/source-events", supervisorToken);
        Map<String, Object> listBody = assertJsonStatus(listPending, 200);
        assertThat(intValue(listBody, "total")).isEqualTo(2);
        assertThat(intValue(listBody, "page")).isEqualTo(1);
        assertThat(intValue(listBody, "size")).isEqualTo(20);
        List<Map<String, Object>> items = mapList(listBody.get("items"));
        assertThat(items).hasSize(2);
        Map<String, Object> conflictItem = items.stream()
                .filter(item -> longValue(item, "event_row_id") == rowConflict)
                .findFirst().orElseThrow();
        JsonAssertions.assertFields(conflictItem,
                "work_order_id", workOrderId, "source_type", "alarm",
                "event_type", "alarm", "event_time", "2026-12-17T01:00:00Z",
                "source_fault_code", "E057", "raw_fault_text", "同时发现异响",
                "dedup_review_reason", "content_conflict", "reviewed_by", null);

        HttpResponse<String> pageOne = get(
                "/api/source-events?dedup_review_status=pending&page=1&size=1", supervisorToken);
        Map<String, Object> pageOneBody = assertJsonStatus(pageOne, 200);
        assertThat((List<?>) pageOneBody.get("items")).hasSize(1);
        assertThat(intValue(pageOneBody, "total")).isEqualTo(2);
        HttpResponse<String> invalidList = get("/api/source-events?dedup_review_status=bad",
                supervisorToken);
        assertError(invalidList, 400, "VALIDATION_ERROR");
        assertThat(get("/api/source-events", operatorToken).statusCode()).isEqualTo(403);

        String over300ReviewBody = "{\"decision\":\"resolved_merged\",\"comment\":\"确认并入\"}";
        HttpResponse<String> reviewed = postJson(
                "/api/source-events/" + rowOver300 + "/dedup-review",
                over300ReviewBody, Map.of("Idempotency-Key", "mysql-review-0001"), supervisorToken);
        Map<String, Object> reviewedBody = assertJsonStatus(reviewed, 200);
        JsonAssertions.assertFields(reviewedBody,
                "event_row_id", rowOver300, "work_order_id", workOrderId,
                "dedup_review_status", "resolved_merged", "reviewed_by", supervisorId,
                "reviewed_at", "2026-12-17T01:00:00Z", "review_comment", "确认并入");

        Map<String, Object> reviewedRow = jdbcTemplate.queryForMap(
                "select * from work_order_source_event where id = ?", rowOver300);
        JdbcRowAssertions.assertFields(reviewedRow,
                "dedup_review_status", "resolved_merged", "reviewed_by", supervisorId,
                "reviewed_at", T0, "review_comment", "确认并入");
        Map<String, Object> reviewAudit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'work_order.dedup_reviewed' order by id limit 1");
        JdbcRowAssertions.assertFields(reviewAudit,
                "object_type", "work_order", "object_id", workOrderId,
                "actor_id", supervisorId, "actor_role", "supervisor");
        assertThat(parseJson(reviewAudit.get("before")).get("dedup_review_status"))
                .isEqualTo("pending");
        Map<String, Object> reviewAuditAfter = parseJson(reviewAudit.get("after"));
        JsonAssertions.assertFields(reviewAuditAfter,
                "dedup_review_status", "resolved_merged", "review_comment", "确认并入");
        Map<String, Object> idem = jdbcTemplate.queryForMap(
                "select * from idempotency_record where endpoint = 'POST /api/source-events/{event_row_id}/dedup-review' "
                        + "and idempotency_key = 'mysql-review-0001'");
        JdbcRowAssertions.assertFields(idem, "state", "completed", "response_status", 200);
        Map<String, Object> cachedResponse = parseJson(idem.get("response_body"));
        JsonAssertions.assertFields(cachedResponse,
                "reviewed_by", supervisorId, "dedup_review_status", "resolved_merged");

        HttpResponse<String> replay = postJson(
                "/api/source-events/" + rowOver300 + "/dedup-review",
                "{\"comment\":\"确认并入\",\"decision\":\"resolved_merged\"}",
                Map.of("Idempotency-Key", "mysql-review-0001"), supervisorToken);
        Map<String, Object> replayBody = assertJsonStatus(replay, 200);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(replayBody).isEqualTo(reviewedBody);
        assertThat(auditCount("work_order.dedup_reviewed")).isEqualTo(1);

        HttpResponse<String> separate = postJson(
                "/api/source-events/" + rowConflict + "/dedup-review",
                "{\"decision\":\"resolved_separate\",\"comment\":\"不是重复故障\"}",
                Map.of("Idempotency-Key", "mysql-review-0002"), supervisorToken);
        Map<String, Object> separateBody = assertJsonStatus(separate, 200);
        assertThat(separateBody.get("dedup_review_status")).isEqualTo("resolved_separate");
        Map<String, Object> separateRow = jdbcTemplate.queryForMap(
                "select * from work_order_source_event where id = ?", rowConflict);
        JdbcRowAssertions.assertFields(separateRow,
                "work_order_id", workOrderId, "dedup_review_status", "resolved_separate",
                "review_comment", "不是重复故障");
        assertTableCounts("work_order", 2, "work_order_source_event", 4);
        assertThat(jdbcTemplate.queryForObject(
                "select status from work_order where id = ?", String.class, workOrderId))
                .isEqualTo("pending_dispatch");
        assertThat(auditCount("work_order.dedup_reviewed")).isEqualTo(2);

        HttpResponse<String> secondReview = postJson(
                "/api/source-events/" + rowConflict + "/dedup-review",
                "{\"decision\":\"resolved_merged\",\"comment\":\"再次裁决\"}",
                Map.of("Idempotency-Key", "mysql-review-0003"), supervisorToken);
        assertError(secondReview, 409, "INVALID_TRANSITION");
        assertThat(countWhere("idempotency_record",
                "idempotency_key = 'mysql-review-0003'")).isZero();
        assertThat(auditCount("work_order.dedup_reviewed")).isEqualTo(2);

        assertThat(intValue(json(get("/api/source-events?dedup_review_status=pending",
                supervisorToken)), "total")).isZero();
        assertThat(intValue(json(get("/api/source-events?dedup_review_status=resolved_merged",
                supervisorToken)), "total")).isEqualTo(1);
        assertThat(intValue(json(get("/api/source-events?dedup_review_status=resolved_separate",
                supervisorToken)), "total")).isEqualTo(1);
    }

    @Test
    void simulatedAlarmRequiresSupervisorAndUsesIdempotencyInMysql() throws Exception {
        long supervisorId = userId("supervisor1");
        long operatorId = userId("operator1");
        long equipmentId = equipmentId("CP-01-001");
        String supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        String operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        String body = simulatedBody("2026-12-17T09:00:00+08:00", "E057", "105.5");
        String path = "/api/equipment/" + equipmentId + "/simulated-alarms";

        assertThat(postJson(path, body,
                Map.of("Idempotency-Key", "mysql-sim-0001"), null).statusCode()).isEqualTo(401);
        assertThat(postJson(path, body,
                Map.of("Idempotency-Key", "mysql-sim-0001"), operatorToken).statusCode()).isEqualTo(403);
        assertThat(postJson(path, body, Map.of(), supervisorToken).statusCode()).isEqualTo(400);
        assertTableCounts("work_order", 0, "equipment_event", 0);

        HttpResponse<String> created = postJson(path, body,
                Map.of("Idempotency-Key", "mysql-sim-0001"), supervisorToken);
        Map<String, Object> createdBody = assertJsonStatus(created, 201);
        long workOrderId = longValue(createdBody, "work_order_id");
        String sourceEventId = stringValue(createdBody, "source_event_id");
        assertThat(UUID.fromString(sourceEventId).toString()).isEqualTo(sourceEventId);
        JsonAssertions.assertFields(createdBody,
                "order_no", "WO-20261217-0001", "merged", false, "aggregated", false);
        long episodeId = longValue(createdBody, "alarm_episode_id");

        Map<String, Object> order = jdbcTemplate.queryForMap(
                "select * from work_order where id = ?", workOrderId);
        JdbcRowAssertions.assertFields(order,
                "source_type", "alarm", "source_fault_code", "E057",
                "fault_type_code", "overheat", "reporter_id", null,
                "title", "CP-01-001 排气温度高告警", "description", null);
        Map<String, Object> event = jdbcTemplate.queryForMap(
                "select * from equipment_event where source_event_id = ?", sourceEventId);
        JdbcRowAssertions.assertFields(event, "source_type", "alarm", "event_type", "alarm");
        assertThat(parseJson(event.get("payload")).get("equipment_code")).isEqualTo("CP-01-001");
        Map<String, Object> createdAudit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'work_order.created' and object_id = ?", workOrderId);
        JdbcRowAssertions.assertFields(createdAudit, "actor_id", supervisorId, "actor_role", "supervisor");
        assertThat(parseJson(createdAudit.get("after"))).containsEntry("reporter_id", null);
        Map<String, Object> idem = jdbcTemplate.queryForMap(
                "select * from idempotency_record where idempotency_key = 'mysql-sim-0001'");
        JdbcRowAssertions.assertFields(idem,
                "endpoint", "POST /api/equipment/{id}/simulated-alarms",
                "state", "completed", "response_status", 201);
        // Independently computed fixed expectation (seeded CP-01-001 id is deterministic; reference hash outside HashService).
        assertThat(idem.get("request_hash"))
                .isEqualTo("305c42085e48df2b7403e76b1a9d84aef546d69bbdc07affdb088ef2ed685430");

        HttpResponse<String> replay = postJson(path,
                "{\"temperature_c\":\"105.5\",\"alarm_code\":\"E057\","
                        + "\"occurred_at\":\"2026-12-17T09:00:00+08:00\"}",
                Map.of("Idempotency-Key", "mysql-sim-0001"), supervisorToken);
        Map<String, Object> replayBody = assertJsonStatus(replay, 201);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(replayBody).isEqualTo(createdBody);
        assertTableCounts(
                "work_order", 1, "equipment_event", 1, "work_order_source_event", 1);
        assertThat(newAuditCount()).isEqualTo(2);

        HttpResponse<String> conflict = postJson(path,
                simulatedBody("2026-12-17T09:00:00+08:00", "E057", "106.0"),
                Map.of("Idempotency-Key", "mysql-sim-0001"), supervisorToken);
        assertError(conflict, 409, "IDEMPOTENCY_KEY_CONFLICT");

        HttpResponse<String> merged = postJson(path, body,
                Map.of("Idempotency-Key", "mysql-sim-0002"), supervisorToken);
        Map<String, Object> mergedBody = assertJsonStatus(merged, 201);
        JsonAssertions.assertFields(mergedBody, "work_order_id", workOrderId, "merged", true,
                "aggregated", true, "alarm_episode_id", episodeId);
        assertTableCounts(
                "work_order", 1, "equipment_event", 2, "work_order_source_event", 1);
        assertThat(auditCount("work_order.created")).isEqualTo(1);
        assertThat(auditCount("work_order.merged")).isZero();
        assertThat(auditCount("alarm.episode_started")).isEqualTo(1);
        assertThat(newAuditCount()).isEqualTo(2);
        assertThat(jdbcTemplate.queryForObject(
                "select occurrence_count from alarm_episode where id = ?", Integer.class, episodeId))
                .isEqualTo(2);

        HttpResponse<String> unknownEquipment = postJson("/api/equipment/999999/simulated-alarms", body,
                Map.of("Idempotency-Key", "mysql-sim-0003"), supervisorToken);
        assertError(unknownEquipment, 404, "NOT_FOUND");
        HttpResponse<String> missingOccurredAt = postJson(path,
                "{\"alarm_code\":\"E057\"}",
                Map.of("Idempotency-Key", "mysql-sim-0004"), supervisorToken);
        assertError(missingOccurredAt, 400, "VALIDATION_ERROR");
    }

    @Test
    void concurrentDifferentAlarmEventsCreateSingleOpenWorkOrderInMysql() throws Exception {
        long equipmentId = equipmentId("CP-01-001");
        int concurrency = 10;
        List<HttpResponse<String>> responses = runConcurrently(concurrency, index -> {
            String sourceEventId = "00000000-0000-4000-8000-0000000004" + String.format("%02d", index);
            String body = alarmBody("CP-01-001", sourceEventId,
                    "2026-12-17T09:00:00+08:00", null, "E057", "并发告警",
                    "105.5", null, null, true, null, null);
            return () -> postAlarm(CURRENT_KEY, body, Map.of());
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
                "work_order_source_event", 1, "work_order_status_history", 1,
                "downtime", 1, "downtime_work_order", 1, "alarm_episode", 1);
        assertThat(auditCount("work_order.created")).isEqualTo(1);
        assertThat(auditCount("work_order.merged")).isZero();
        assertThat(auditCount("alarm.episode_started")).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "select occurrence_count from alarm_episode where equipment_id = ?", Integer.class, equipmentId))
                .isEqualTo(concurrency);
        assertThat(lastSeq()).isEqualTo(1);
        assertThat(equipmentStatus(equipmentId)).isEqualTo("down");
    }

    @Test
    void concurrentDuplicateSourceEventIsNaturalIdempotentInMysql() throws Exception {
        int concurrency = 10;
        String body = v07AlarmBody("00000000-0000-4000-8000-000000000501");
        List<HttpResponse<String>> responses = runConcurrently(concurrency,
                index -> () -> postAlarm(CURRENT_KEY, body, Map.of()));
        long createdCount = responses.stream().filter(response -> response.statusCode() == 201).count();
        long duplicateCount = responses.stream().filter(response -> response.statusCode() == 200).count();
        assertThat(createdCount).isEqualTo(1);
        assertThat(duplicateCount).isEqualTo(concurrency - 1);
        List<Long> workOrderIds = new ArrayList<>();
        long duplicatesFlagged = 0;
        for (HttpResponse<String> response : responses) {
            Map<String, Object> responseBody = json(response);
            workOrderIds.add(longValue(responseBody, "work_order_id"));
            if (Boolean.TRUE.equals(responseBody.get("duplicate"))) {
                duplicatesFlagged++;
            }
        }
        assertThat(workOrderIds).allMatch(id -> id.equals(workOrderIds.getFirst()));
        assertThat(duplicatesFlagged).isEqualTo(concurrency - 1);

        assertTableCounts(
                "work_order", 1, "equipment_event", 1,
                "work_order_source_event", 1, "downtime", 1, "downtime_work_order", 1);
        assertThat(newAuditCount()).isEqualTo(2);
        assertThat(lastSeq()).isEqualTo(1);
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
        List<HttpResponse<String>> responses = runConcurrently(concurrency, index -> {
            String body = index == 0 ? firstBody : secondBody;
            return () -> postAlarm(CURRENT_KEY, body, Map.of());
        });
        assertThat(responses.stream().filter(response -> response.statusCode() == 201).count())
                .isEqualTo(1);
        List<HttpResponse<String>> conflicts = responses.stream()
                .filter(response -> response.statusCode() == 409).toList();
        assertThat(conflicts).hasSize(1);
        assertThat(json(conflicts.getFirst()).get("code")).isEqualTo("SOURCE_EVENT_CONFLICT");

        assertTableCounts(
                "work_order", 1, "equipment_event", 1,
                "work_order_source_event", 1, "downtime", 1, "downtime_work_order", 1);
        assertThat(newAuditCount()).isEqualTo(2);
        assertThat(lastSeq()).isEqualTo(1);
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

    private long sourceEventRowId(String sourceEventId) {
        Long id = jdbcTemplate.queryForObject(
                "select id from work_order_source_event where source_type = 'alarm' and source_event_id = ?",
                Long.class, sourceEventId);
        return id == null ? 0L : id;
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

    @TestConfiguration(proxyBeanMethods = false)
    static class TestClockConfig {

        @Bean
        @Primary
        MutableClock mutableClock() {
            return new MutableClock(T0, ZoneOffset.UTC);
        }
    }
}
