package com.equipops.telemetry.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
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
import com.equipops.telemetry.TelemetryIngestOutcome;
import com.equipops.telemetry.TelemetryIngestionService;
import com.equipops.telemetry.TelemetryValidationException;
import com.equipops.testsupport.JsonAssertions;
import com.equipops.testsupport.MySqlTestSupport;
import com.equipops.testsupport.MutableClock;

/**
 * Real MySQL 8.4 verification of telemetry persistence, duplicate/conflict
 * handling, latest/history queries, V9 index, threshold alarm linkage and
 * recovery. Skipped when Docker is not available.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "JWT_SECRET=mysql-telemetry-jwt-secret-at-least-32-bytes-long"
        })
@Import(TelemetryMySqlIntegrationTest.TestClockConfig.class)
class TelemetryMySqlIntegrationTest extends MySqlTestSupport {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");
    private static final String OCCURRED_AT = "2026-12-17T09:00:00+08:00";

    @TestConfiguration(proxyBeanMethods = false)
    static class TestClockConfig {
        @Bean
        @Primary
        MutableClock mutableClock() {
            return new MutableClock(T0, ZoneOffset.UTC);
        }
    }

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
    private TelemetryIngestionService telemetryIngestionService;

    @Autowired
    private AlarmRateLimiter alarmRateLimiter;

    private long cp01001Id;
    private String operatorToken;

    @BeforeEach
    void resetDatabaseAndClock() throws Exception {
        clock.setInstant(T0);
        alarmRateLimiter.clear();
        cleanupBusinessRows();
        seedDatabase();
        cp01001Id = equipmentId("CP-01-001");
        operatorToken = token(userId("operator1"), "operator1", Role.OPERATOR, "workshop_1");
    }

    private static String telemetryJson(String sourceEventId, String temperature, String pressure,
                                        String vibration, String current, String runStatus) {
        return """
                {
                  "source_event_id": "%s",
                  "device_code": "CP-01-001",
                  "occurred_at": "%s",
                  "temperature_c": %s,
                  "discharge_pressure_mpa": %s,
                  "vibration_mm_s": %s,
                  "current_a": %s,
                  "run_status": "%s"
                }
                """.formatted(sourceEventId, OCCURRED_AT, temperature, pressure, vibration, current, runStatus);
    }

    @Test
    void telemetryPersistsToMysqlWithDedupConflictAndQueryApis() throws Exception {
        String sourceId = UUID.randomUUID().toString();
        String raw = telemetryJson(sourceId, "85.5", "0.78", "3.2", "30.1", "running");

        TelemetryIngestOutcome first = telemetryIngestionService.ingest(raw, "mqtt:mysql-test");
        assertThat(first.stored()).isTrue();
        assertThat(first.alarms()).isEmpty();

        Map<String, Object> event = jdbcTemplate.queryForMap(
                "select * from equipment_event where source_type = 'telemetry' and source_event_id = ?",
                sourceId);
        JsonAssertions.assertFields(event,
                "equipment_id", cp01001Id,
                "source_type", "telemetry",
                "event_type", "telemetry",
                "alarm_episode_id", null,
                "result_work_order_id", null,
                "aggregated", false);
        assertThat(toInstant(event.get("occurred_at"))).isEqualTo(T0);
        assertThat(toInstant(event.get("received_at"))).isEqualTo(T0);
        Map<String, Object> payload = parseJson(event.get("payload"));
        assertThat(payload.keySet()).containsExactlyInAnyOrder(
                "equipment_code", "occurred_at", "temperature_c", "discharge_pressure_mpa",
                "vibration_mm_s", "current_a", "run_status");
        JsonAssertions.assertFields(payload,
                "equipment_code", "CP-01-001", "run_status", "running");
        assertThat(event.get("payload_hash")).isEqualTo(HashService.payloadHash((String) event.get("payload")));
        assertThat(count("equipment_event")).isEqualTo(1);
        assertThat(count("work_order")).isZero();
        assertThat(count("alarm_episode")).isZero();

        TelemetryIngestOutcome duplicate = telemetryIngestionService.ingest(raw, "mqtt:mysql-test");
        assertThat(duplicate.stored()).isFalse();
        assertThat(duplicate.duplicate()).isTrue();
        assertThat(count("equipment_event")).isEqualTo(1);

        String conflict = telemetryJson(sourceId, "91.5", "0.78", "3.2", "30.1", "running");
        assertThatThrownBy(() -> telemetryIngestionService.ingest(conflict, "mqtt:mysql-test"))
                .isInstanceOf(TelemetryValidationException.class)
                .hasMessageContaining("SOURCE_EVENT_CONFLICT");
        assertThat(count("equipment_event")).isEqualTo(1);

        assertThat(jdbcTemplate.queryForObject(
                "select count(distinct column_name) from information_schema.statistics "
                        + "where table_schema = database() and table_name = 'equipment_event' "
                        + "and index_name = 'idx_equipment_event_telemetry_latest'",
                Integer.class)).isEqualTo(5);

        HttpResponse<String> latest = get("/api/telemetry/latest", operatorToken);
        assertThat(latest.statusCode()).isEqualTo(200);
        Map<String, Object> latestBody = json(latest);
        List<Map<String, Object>> items = mapList(latestBody.get("items"));
        Map<String, Object> cp01 = items.stream()
                .filter(item -> "CP-01-001".equals(item.get("asset_code")))
                .findFirst().orElseThrow();
        assertThat(cp01).containsEntry("equipment_id", (int) cp01001Id)
                .containsEntry("online", true)
                .containsEntry("run_status", "running")
                .containsEntry("simulated", true)
                .containsEntry("active_alarm_count", 0);

        HttpResponse<String> history = get("/api/equipment/" + cp01001Id + "/telemetry?limit=60", operatorToken);
        assertThat(history.statusCode()).isEqualTo(200);
        Map<String, Object> historyBody = json(history);
        List<Map<String, Object>> historyItems = mapList(historyBody.get("items"));
        assertThat(historyItems).hasSize(1);
        assertThat(historyItems.getFirst()).containsEntry("source_event_id", sourceId)
                .containsEntry("occurred_at", "2026-12-17T01:00:00Z")
                .containsEntry("received_at", "2026-12-17T01:00:00Z")
                .containsEntry("run_status", "running");

        assertError(get("/api/equipment/" + cp01001Id + "/telemetry?limit=201", operatorToken),
                400, "VALIDATION_ERROR");
        assertError(get("/api/equipment/999999/telemetry", operatorToken), 404, "NOT_FOUND");
    }

    @Test
    void thresholdAlarmEpisodeAggregationAndRecoveryPersistInMysql() throws Exception {
        TelemetryIngestOutcome triggered = telemetryIngestionService.ingest(
                telemetryJson(UUID.randomUUID().toString(), "105.5", "0.78", "3.2", "38.1", "fault"),
                "mqtt:mysql-test");
        assertThat(triggered.alarms()).hasSize(1);
        var alarm = triggered.alarms().getFirst();
        assertThat(alarm.action()).isEqualTo("triggered");
        long episodeId = alarm.episode_id();
        long workOrderId = alarm.work_order_id();
        assertThat(alarm.order_no()).isEqualTo("WO-20261217-0001");
        assertThat(workOrderId).isGreaterThan(0);

        Map<String, Object> workOrder = jdbcTemplate.queryForMap(
                "select * from work_order where id = ?", workOrderId);
        JsonAssertions.assertFields(workOrder,
                "equipment_id", cp01001Id, "source_type", "alarm", "fault_type_code", "overheat",
                "priority", "urgent", "status", "pending_dispatch", "is_downtime", true,
                "active_dedup_key", cp01001Id + ":overheat");
        Map<String, Object> episode = jdbcTemplate.queryForMap(
                "select * from alarm_episode where id = ?", episodeId);
        JsonAssertions.assertFields(episode,
                "equipment_id", cp01001Id, "fault_type_code", "overheat",
                "work_order_id", workOrderId, "status", "active",
                "occurrence_count", 1, "window_count", 1, "recovered_at", null);
        assertThat(jdbcTemplate.queryForObject(
                "select status from equipment where id = ?", String.class, cp01001Id)).isEqualTo("down");
        assertThat(countWhere("equipment_event", "source_type = 'telemetry'")).isEqualTo(1);
        assertThat(countWhere("equipment_event", "source_type = 'alarm' and event_type = 'alarm'")).isEqualTo(1);
        Map<String, Object> alarmEvent = jdbcTemplate.queryForMap(
                "select * from equipment_event where source_type = 'alarm' and event_type = 'alarm'");
        assertThat(alarmEvent.get("alarm_episode_id")).isEqualTo(episodeId);
        assertThat(alarmEvent.get("result_work_order_id")).isEqualTo(workOrderId);

        clock.setInstant(T0.plusSeconds(10));
        TelemetryIngestOutcome aggregated = telemetryIngestionService.ingest(
                telemetryJson(UUID.randomUUID().toString(), "103.0", "0.78", "3.2", "37.0", "fault"),
                "mqtt:mysql-test");
        assertThat(aggregated.alarms()).hasSize(1);
        assertThat(aggregated.alarms().getFirst().action()).isEqualTo("aggregated");
        assertThat(aggregated.alarms().getFirst().episode_id()).isEqualTo(episodeId);
        assertThat(aggregated.alarms().getFirst().occurrence_count()).isEqualTo(2);
        assertThat(count("work_order")).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "select occurrence_count from alarm_episode where id = ?", Integer.class, episodeId))
                .isEqualTo(2);

        clock.setInstant(T0.plusSeconds(20));
        TelemetryIngestOutcome recovered = telemetryIngestionService.ingest(
                telemetryJson(UUID.randomUUID().toString(), "94.0", "0.78", "3.2", "31.0", "running"),
                "mqtt:mysql-test");
        assertThat(recovered.alarms()).hasSize(1);
        var recovery = recovered.alarms().getFirst();
        assertThat(recovery.action()).isEqualTo("recovered");
        assertThat(recovery.episode_id()).isEqualTo(episodeId);
        assertThat(recovery.recovered_at()).isEqualTo(T0.plusSeconds(20));

        Map<String, Object> recoveredEpisode = jdbcTemplate.queryForMap(
                "select * from alarm_episode where id = ?", episodeId);
        JsonAssertions.assertFields(recoveredEpisode, "status", "recovered");
        assertThat(toInstant(recoveredEpisode.get("recovered_at")))
                .isEqualTo(T0.plusSeconds(20));
        assertThat(jdbcTemplate.queryForObject(
                "select status from work_order where id = ?", String.class, workOrderId))
                .isEqualTo("pending_dispatch");
        assertThat(jdbcTemplate.queryForObject(
                "select status from equipment where id = ?", String.class, cp01001Id))
                .isEqualTo("down");
        assertThat(countWhere("equipment_event", "source_type = 'telemetry'")).isEqualTo(3);
        assertThat(countWhere("equipment_event", "source_type = 'alarm' and event_type = 'recovery'"))
                .isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from audit_log where action = 'alarm.recovered' and object_id = ?",
                Integer.class, episodeId)).isEqualTo(1);

        // 无活跃周期后的正常遥测不再写 orphan recovery
        int eventsBeforeNormal = count("equipment_event");
        clock.setInstant(T0.plusSeconds(30));
        TelemetryIngestOutcome normal = telemetryIngestionService.ingest(
                telemetryJson(UUID.randomUUID().toString(), "90.0", "0.80", "3.1", "30.0", "running"),
                "mqtt:mysql-test");
        assertThat(normal.alarms()).isEmpty();
        assertThat(count("equipment_event")).isEqualTo(eventsBeforeNormal + 1);
        assertThat(countWhere("equipment_event", "source_type = 'alarm' and event_type = 'recovery'"))
                .isEqualTo(1);
    }

    /** MySQL Connector/J may return LocalDateTime or Timestamp for DATETIME columns. */
    private static Instant toInstant(Object value) {
        if (value instanceof Timestamp timestamp) {
            return timestamp.toInstant();
        }
        if (value instanceof LocalDateTime dateTime) {
            return dateTime.toInstant(ZoneOffset.UTC);
        }
        throw new AssertionError("unexpected datetime value: " + value);
    }
}