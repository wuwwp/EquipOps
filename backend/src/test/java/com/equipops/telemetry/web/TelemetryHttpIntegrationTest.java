package com.equipops.telemetry.web;

import static com.equipops.testsupport.TestValues.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.fail;

import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.equipops.intake.AlarmRateLimiter;
import com.equipops.intake.IntakeRepository.AlarmEpisodeRecord;
import com.equipops.shared.security.Role;
import com.equipops.telemetry.TelemetryIngestOutcome;
import com.equipops.telemetry.TelemetryIngestionService;
import com.equipops.telemetry.TelemetryValidationException;
import com.equipops.testsupport.InMemoryHttpTestSupport;
import com.equipops.testsupport.InMemoryWorkOrderRepository;
import com.equipops.testsupport.QueryIntegrationTestConfig;

import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                        + "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration,"
                        + "com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration",
                "JWT_SECRET=test-telemetry-jwt-secret-at-least-32-bytes-long"
        })
@Import(QueryIntegrationTestConfig.class)
class TelemetryHttpIntegrationTest extends InMemoryHttpTestSupport {

    private static final long EQUIPMENT_CP01_001 = 100L;
    private static final long EQUIPMENT_CP01_002 = 200L;
    private static final String OCCURRED_AT = "2026-12-17T09:00:00+08:00";

    @Autowired
    private TelemetryIngestionService telemetryIngestionService;

    @Autowired
    private AlarmRateLimiter alarmRateLimiter;

    @MockitoBean
    private JdbcTemplate jdbcTemplate;

    private long operatorId;
    private String operatorToken;
    private String supervisorToken;

    @BeforeEach
    void seedFixtures() {
        alarmRateLimiter.clear();
        operatorId = addUser("operator1", "演示操作工", Role.OPERATOR, "workshop_1");
        long supervisorId = addUser("supervisor1", "演示维修主管", Role.SUPERVISOR, null);
        operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);

        catalogRepository.addEquipment(equipment(EQUIPMENT_CP01_001, "CP-01-001", "1号空压机", "workshop_1", "A"));
        catalogRepository.addEquipment(equipment(EQUIPMENT_CP01_002, "CP-01-002", "2号空压机", "workshop_1", "C"));
        seedFaultType("overheat", "排气温度高", "urgent", "E057", "高温", "排气温度高");
        seedFaultType("low_pressure", "排气压力低", "high", "E021", "低压", "排气压力低");
        seedFaultType("vibration", "振动异常", "medium", "E058", "振动大", "振动异常");
    }

    private void seedFaultType(String code, String name, String priority, String... keywords) {
        catalogRepository.addFaultType(faultType(code, name, priority, keywords), true);
    }

    private static String telemetryJson(String sourceEventId, String deviceCode, String occurredAt,
                                        String temperature, String pressure, String vibration,
                                        String current, String runStatus) {
        return """
                {
                  "source_event_id": "%s",
                  "device_code": "%s",
                  "occurred_at": "%s",
                  "temperature_c": %s,
                  "discharge_pressure_mpa": %s,
                  "vibration_mm_s": %s,
                  "current_a": %s,
                  "run_status": "%s"
                }
                """.formatted(sourceEventId, deviceCode, occurredAt, temperature, pressure, vibration,
                current, runStatus);
    }

    private static String normalJson(String sourceEventId) {
        return telemetryJson(sourceEventId, "CP-01-001", OCCURRED_AT, "85.5", "0.78", "3.2", "30.1", "running");
    }

    @Test
    void normalTelemetryIsPersistedAndExposedThroughLatestAndHistoryApis() throws Exception {
        String sourceId = UUID.randomUUID().toString();
        TelemetryIngestOutcome outcome = telemetryIngestionService.ingest(normalJson(sourceId), "mqtt:test");

        assertThat(outcome.stored()).isTrue();
        assertThat(outcome.duplicate()).isFalse();
        assertThat(outcome.alarms()).isEmpty();
        assertThat(outcome.telemetry().online()).isTrue();
        assertThat(outcome.telemetry().simulated()).isTrue();
        assertThat(outcome.telemetry().active_alarm_count()).isZero();
        assertThat(intakeRepository.equipmentEvents()).hasSize(1);
        var event = intakeRepository.equipmentEvents().getFirst().event();
        assertThat(event.sourceType()).isEqualTo("telemetry");
        assertThat(event.eventType()).isEqualTo("telemetry");
        assertThat(event.sourceEventId()).isEqualTo(sourceId);
        Map<String, Object> payload = jsonMapper.readValue(event.payloadJson(), Map.class);
        assertThat(payload.keySet()).containsExactlyInAnyOrder(
                "equipment_code", "occurred_at", "temperature_c", "discharge_pressure_mpa",
                "vibration_mm_s", "current_a", "run_status");
        assertThat(payload).containsEntry("equipment_code", "CP-01-001");
        assertThat(payload).containsEntry("run_status", "running");

        HttpResponse<String> latest = get("/api/telemetry/latest", operatorToken);
        assertThat(latest.statusCode()).isEqualTo(200);
        Map<String, Object> latestBody = json(latest);
        assertThat(latestBody).containsKeys("server_time", "stale_after_seconds", "items");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = (List<Map<String, Object>>) latestBody.get("items");
        assertThat(items).hasSize(2);
        Map<String, Object> cp01 = items.stream()
                .filter(item -> "CP-01-001".equals(item.get("asset_code")))
                .findFirst().orElseThrow();
        assertThat(cp01).containsEntry("equipment_id", 100)
                .containsEntry("equipment_name", "1号空压机")
                .containsEntry("equipment_status", "running")
                .containsEntry("online", true)
                .containsEntry("run_status", "running")
                .containsEntry("active_alarm_count", 0)
                .containsEntry("simulated", true);
        assertThat(decimal(cp01.get("temperature_c"))).isEqualByComparingTo("85.5");
        assertThat(decimal(cp01.get("discharge_pressure_mpa"))).isEqualByComparingTo("0.78");
        assertThat(decimal(cp01.get("vibration_mm_s"))).isEqualByComparingTo("3.2");
        assertThat(decimal(cp01.get("current_a"))).isEqualByComparingTo("30.1");
        assertThat(cp01.get("occurred_at")).isEqualTo("2026-12-17T01:00:00Z");
        assertThat(cp01.get("last_seen_at")).isEqualTo("2026-12-17T01:00:00Z");

        Map<String, Object> cp02 = items.stream()
                .filter(item -> "CP-01-002".equals(item.get("asset_code")))
                .findFirst().orElseThrow();
        assertThat(cp02).containsEntry("online", false)
                .containsEntry("temperature_c", null)
                .containsEntry("last_seen_at", null)
                .containsEntry("active_alarm_count", 0)
                .containsEntry("simulated", true);

        HttpResponse<String> history = get("/api/equipment/100/telemetry?limit=10", operatorToken);
        assertThat(history.statusCode()).isEqualTo(200);
        Map<String, Object> historyBody = json(history);
        assertThat(historyBody).containsEntry("equipment_id", 100)
                .containsEntry("asset_code", "CP-01-001")
                .containsEntry("limit", 10);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> historyItems = (List<Map<String, Object>>) historyBody.get("items");
        assertThat(historyItems).hasSize(1);
        assertThat(historyItems.getFirst()).containsEntry("source_event_id", sourceId)
                .containsEntry("occurred_at", "2026-12-17T01:00:00Z")
                .containsEntry("received_at", "2026-12-17T01:00:00Z")
                .containsEntry("run_status", "running");

        // 离线判定基于服务端 received_at，而不是设备时钟：时钟推进 31s 后 online=false，但保留最近值
        clock.setInstant(T0.plusSeconds(31));
        HttpResponse<String> stale = get("/api/telemetry/latest", supervisorToken);
        assertThat(stale.statusCode()).isEqualTo(200);
        Map<String, Object> staleBody = json(stale);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> staleItems = (List<Map<String, Object>>) staleBody.get("items");
        Map<String, Object> staleCp01 = staleItems.stream()
                .filter(item -> "CP-01-001".equals(item.get("asset_code")))
                .findFirst().orElseThrow();
        assertThat(staleCp01).containsEntry("online", false);
        assertThat(decimal(staleCp01.get("temperature_c"))).isEqualByComparingTo("85.5");
    }

    @Test
    void telemetryQueryAuthAndValidationErrors() throws Exception {
        HttpResponse<String> anonymous = get("/api/telemetry/latest", null);
        assertError(anonymous, 401, "AUTH_INVALID_CREDENTIALS");

        assertError(get("/api/equipment/100/telemetry?limit=0", operatorToken), 400, "VALIDATION_ERROR");
        assertError(get("/api/equipment/100/telemetry?limit=201", operatorToken), 400, "VALIDATION_ERROR");
        assertError(get("/api/equipment/999/telemetry", operatorToken), 404, "NOT_FOUND");
    }

    @Test
    void duplicateAndConflictingTelemetryAreHandledWithoutPartialWrites() {
        String sourceId = UUID.randomUUID().toString();
        String raw = normalJson(sourceId);
        TelemetryIngestOutcome first = telemetryIngestionService.ingest(raw, "mqtt:test");
        assertThat(first.stored()).isTrue();

        TelemetryIngestOutcome duplicate = telemetryIngestionService.ingest(raw, "mqtt:test");
        assertThat(duplicate.stored()).isFalse();
        assertThat(duplicate.duplicate()).isTrue();
        assertThat(duplicate.alarms()).isEmpty();
        assertThat(intakeRepository.equipmentEvents()).hasSize(1);

        String conflicting = telemetryJson(sourceId, "CP-01-001", OCCURRED_AT, "91.5", "0.78", "3.2", "30.1", "running");
        assertThatThrownBy(() -> telemetryIngestionService.ingest(conflicting, "mqtt:test"))
                .isInstanceOf(TelemetryValidationException.class)
                .hasMessageContaining("SOURCE_EVENT_CONFLICT");
        assertThat(intakeRepository.equipmentEvents()).hasSize(1);

        String unknownDevice = telemetryJson(UUID.randomUUID().toString(), "CP-99-999", OCCURRED_AT,
                "85.5", "0.78", "3.2", "30.1", "running");
        assertThatThrownBy(() -> telemetryIngestionService.ingest(unknownDevice, "mqtt:test"))
                .isInstanceOf(TelemetryValidationException.class)
                .hasMessageContaining("设备不存在");

        String staleTime = telemetryJson(UUID.randomUUID().toString(), "CP-01-001",
                "2026-12-15T09:00:00+08:00", "85.5", "0.78", "3.2", "30.1", "running");
        assertThatThrownBy(() -> telemetryIngestionService.ingest(staleTime, "mqtt:test"))
                .isInstanceOf(TelemetryValidationException.class)
                .hasMessageContaining("EVENT_TIME_OUT_OF_RANGE");
        assertThat(intakeRepository.equipmentEvents()).hasSize(1);
    }

    @Test
    void thresholdTriggerAggregateHysteresisAndRecoveryReuseEpisodeAndNeverAutoCloseWorkOrder() {
        // 1. 首次超温：触发建单 + 停机
        TelemetryIngestOutcome triggered = telemetryIngestionService.ingest(
                telemetryJson(UUID.randomUUID().toString(), "CP-01-001", OCCURRED_AT,
                        "105.5", "0.78", "3.2", "38.1", "fault"), "mqtt:test");
        assertThat(triggered.alarms()).hasSize(1);
        var alarm = triggered.alarms().getFirst();
        assertThat(alarm.action()).isEqualTo("triggered");
        assertThat(alarm.fault_type_code()).isEqualTo("overheat");
        assertThat(alarm.fault_type_name()).isEqualTo("排气温度高");
        assertThat(alarm.episode_id()).isNotNull();
        assertThat(alarm.work_order_id()).isNotNull();
        assertThat(alarm.order_no()).isEqualTo("WO-20261217-0001");
        assertThat(alarm.occurrence_count()).isEqualTo(1);
        long episodeId = alarm.episode_id();
        long workOrderId = alarm.work_order_id();
        assertThat(workOrderRepository.allOrders()).hasSize(1);
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_CP01_001).orElseThrow().status())
                .isEqualTo("down");
        assertThat(triggered.telemetry().active_alarm_count()).isEqualTo(1);
        AlarmEpisodeRecord episode = intakeRepository.findAlarmEpisodeById(episodeId).orElseThrow();
        assertThat(episode.status()).isEqualTo("active");
        assertThat(episode.occurrenceCount()).isEqualTo(1);

        // 2. 滞回区间（95 < 温度 < 100）：不触发也不恢复
        int eventsBeforeHysteresis = intakeRepository.equipmentEvents().size();
        TelemetryIngestOutcome hysteresis = telemetryIngestionService.ingest(
                telemetryJson(UUID.randomUUID().toString(), "CP-01-001", OCCURRED_AT,
                        "97.5", "0.78", "3.2", "35.0", "fault"), "mqtt:test");
        assertThat(hysteresis.alarms()).isEmpty();
        assertThat(intakeRepository.equipmentEvents()).hasSize(eventsBeforeHysteresis + 1);
        assertThat(intakeRepository.findAlarmEpisodeById(episodeId).orElseThrow().occurrenceCount())
                .isEqualTo(1);

        // 3. 再次越线：同周期聚合，不新建工单
        clock.setInstant(T0.plusSeconds(10));
        TelemetryIngestOutcome aggregated = telemetryIngestionService.ingest(
                telemetryJson(UUID.randomUUID().toString(), "CP-01-001", OCCURRED_AT,
                        "103.0", "0.78", "3.2", "37.0", "fault"), "mqtt:test");
        assertThat(aggregated.alarms()).hasSize(1);
        var aggAlarm = aggregated.alarms().getFirst();
        assertThat(aggAlarm.action()).isEqualTo("aggregated");
        assertThat(aggAlarm.episode_id()).isEqualTo(episodeId);
        assertThat(aggAlarm.work_order_id()).isEqualTo(workOrderId);
        assertThat(aggAlarm.occurrence_count()).isEqualTo(2);
        assertThat(workOrderRepository.allOrders()).hasSize(1);

        // 4. 恢复阈值（<=95）：恢复活跃周期，不改工单/设备状态，不写其他故障的 orphan recovery
        clock.setInstant(T0.plusSeconds(20));
        int eventsBeforeRecovery = intakeRepository.equipmentEvents().size();
        TelemetryIngestOutcome recovered = telemetryIngestionService.ingest(
                telemetryJson(UUID.randomUUID().toString(), "CP-01-001", OCCURRED_AT,
                        "94.0", "0.78", "3.2", "31.0", "running"), "mqtt:test");
        assertThat(recovered.alarms()).hasSize(1);
        var recoveryAlarm = recovered.alarms().getFirst();
        assertThat(recoveryAlarm.action()).isEqualTo("recovered");
        assertThat(recoveryAlarm.episode_id()).isEqualTo(episodeId);
        assertThat(recoveryAlarm.work_order_id()).isEqualTo(workOrderId);
        assertThat(recoveryAlarm.recovered_at()).isEqualTo(T0.plusSeconds(20));
        assertThat(intakeRepository.findAlarmEpisodeById(episodeId).orElseThrow().status())
                .isEqualTo("recovered");
        assertThat(workOrderRepository.findById(workOrderId).orElseThrow().status())
                .isEqualTo("pending_dispatch");
        assertThat(catalogRepository.findEquipmentById(EQUIPMENT_CP01_001).orElseThrow().status())
                .isEqualTo("down");
        assertThat(recovered.telemetry().active_alarm_count()).isZero();
        assertThat(intakeRepository.equipmentEvents()).hasSize(eventsBeforeRecovery + 2)
                .as("仅新增 1 条遥测 + 1 条 overheat recovery，不产生 low_pressure/vibration orphan");

        // 5. 正常遥测：无活跃周期时不再写 recovery
        int eventsBeforeNormal = intakeRepository.equipmentEvents().size();
        clock.setInstant(T0.plusSeconds(30));
        TelemetryIngestOutcome normal = telemetryIngestionService.ingest(
                telemetryJson(UUID.randomUUID().toString(), "CP-01-001", OCCURRED_AT,
                        "90.0", "0.80", "3.1", "30.0", "running"), "mqtt:test");
        assertThat(normal.alarms()).isEmpty();
        assertThat(intakeRepository.equipmentEvents()).hasSize(eventsBeforeNormal + 1);

        assertThat(auditsWithAction("alarm.recovered")).hasSize(1);
    }

    @Test
    void oneSampleCrossingMultipleThresholdsCreatesOneEpisodePerRuleInFixedOrder() {
        TelemetryIngestOutcome outcome = telemetryIngestionService.ingest(
                telemetryJson(UUID.randomUUID().toString(), "CP-01-001", OCCURRED_AT,
                        "105.0", "0.40", "8.2", "42.0", "stopped"), "mqtt:test");

        assertThat(outcome.alarms()).extracting(a -> a.fault_type_code())
                .containsExactly("overheat", "low_pressure", "vibration");
        assertThat(outcome.alarms()).allMatch(a -> "triggered".equals(a.action()));
        assertThat(workOrderRepository.allOrders()).hasSize(3);
        assertThat(outcome.telemetry().active_alarm_count()).isEqualTo(3);
        assertThat(intakeRepository.equipmentEvents()).hasSize(4);
    }

    // ---------- WebSocket 握手鉴权与实时帧 ----------

    @Test
    void webSocketRejectsQueryTokenWith400AndMissingInvalidOrExpiredCookieWith401() {
        URI base = wsUri();
        assertHandshakeRejected(URI.create(base + "?token=legacy"),
                operatorToken, "http://localhost:5173", 400);
        assertHandshakeRejected(base, null, "http://localhost:5173", 401);
        assertHandshakeRejected(base, "not-a-valid-session-id", "http://localhost:5173", 401);
        String shortSession = tokenWithIdleTimeout(
                operatorId, "operator1", Role.OPERATOR, "workshop_1", Duration.ofSeconds(1800));
        clock.advance(Duration.ofSeconds(1861));
        assertHandshakeRejected(base, shortSession, "http://localhost:5173", 401);
    }

    @Test
    void webSocketRejectsMissingOrDisallowedOriginWith403() {
        assertHandshakeRejected(wsUri(), operatorToken, null, 403);
        assertHandshakeRejected(wsUri(), operatorToken, "http://evil.example", 403);
    }

    private static void assertHandshakeRejected(URI uri, String sessionId, String origin,
                                                int expectedStatus) {
        WebSocketClientProbe probe = new WebSocketClientProbe();
        try {
            probe.connect(uri, sessionId, origin).get(5, TimeUnit.SECONDS);
            fail("expected " + expectedStatus + " handshake rejection for " + uri);
        } catch (ExecutionException exception) {
            assertThat(exception.getCause()).isInstanceOf(WebSocketHandshakeException.class);
            WebSocketHandshakeException handshake = (WebSocketHandshakeException) exception.getCause();
            assertThat(handshake.getResponse().statusCode()).isEqualTo(expectedStatus);
        } catch (Exception exception) {
            throw new AssertionError("unexpected handshake failure", exception);
        } finally {
            probe.close();
        }
    }

    @Test
    void webSocketSendsSnapshotThenLiveTelemetryAndAlarmFrames() throws Exception {
        WebSocketClientProbe probe = new WebSocketClientProbe();
        WebSocket webSocket = probe.connect(wsUri(), operatorToken, "http://localhost:5173")
                .get(5, TimeUnit.SECONDS);
        try {
            Map<String, Object> snapshot = probe.nextFrame(5_000);
            assertThat(snapshot).containsEntry("type", "snapshot");
            assertThat(snapshot).containsKey("sent_at");
            @SuppressWarnings("unchecked")
            Map<String, Object> snapshotData = (Map<String, Object>) snapshot.get("data");
            assertThat(snapshotData).containsKeys("server_time", "stale_after_seconds", "items");

            // 正常遥测：仅 telemetry 帧
            TelemetryIngestOutcome normal = telemetryIngestionService.ingest(
                    normalJson(UUID.randomUUID().toString()), "mqtt:test");
            Map<String, Object> telemetryFrame = probe.nextFrame(5_000);
            assertThat(telemetryFrame).containsEntry("type", "telemetry");
            @SuppressWarnings("unchecked")
            Map<String, Object> telemetryData = (Map<String, Object>) telemetryFrame.get("data");
            assertThat(telemetryData).containsEntry("equipment_id", 100)
                    .containsEntry("asset_code", "CP-01-001")
                    .containsEntry("online", true)
                    .containsEntry("simulated", true)
                    .containsEntry("run_status", "running");
            assertThat(normal.alarms()).isEmpty();

            // 超温遥测：先 telemetry 帧，再 alarm 帧
            clock.setInstant(T0.plusSeconds(2));
            telemetryIngestionService.ingest(
                    telemetryJson(UUID.randomUUID().toString(), "CP-01-001", OCCURRED_AT,
                            "106.0", "0.78", "3.2", "38.0", "fault"), "mqtt:test");
            Map<String, Object> hotTelemetryFrame = probe.nextFrame(5_000);
            assertThat(hotTelemetryFrame).containsEntry("type", "telemetry");
            @SuppressWarnings("unchecked")
            Map<String, Object> hotTelemetryData = (Map<String, Object>) hotTelemetryFrame.get("data");
            assertThat(hotTelemetryData).containsEntry("equipment_status", "down")
                    .containsEntry("active_alarm_count", 1)
                    .containsEntry("run_status", "fault");
            Map<String, Object> alarmFrame = probe.nextFrame(5_000);
            assertThat(alarmFrame).containsEntry("type", "alarm");
            @SuppressWarnings("unchecked")
            Map<String, Object> alarmData = (Map<String, Object>) alarmFrame.get("data");
            assertThat(alarmData).containsEntry("action", "triggered")
                    .containsEntry("equipment_id", 100)
                    .containsEntry("asset_code", "CP-01-001")
                    .containsEntry("fault_type_code", "overheat")
                    .containsEntry("fault_type_name", "排气温度高")
                    .containsEntry("occurrence_count", 1);
            assertThat(alarmData.get("episode_id")).isNotNull();
            assertThat(alarmData.get("work_order_id")).isNotNull();
            assertThat(alarmData.get("order_no")).isEqualTo("WO-20261217-0001");

            // 恢复遥测：先 telemetry 帧，再 recovered alarm 帧
            clock.setInstant(T0.plusSeconds(4));
            telemetryIngestionService.ingest(
                    telemetryJson(UUID.randomUUID().toString(), "CP-01-001", OCCURRED_AT,
                            "93.0", "0.78", "3.2", "30.0", "running"), "mqtt:test");
            assertThat(probe.nextFrame(5_000)).containsEntry("type", "telemetry");
            Map<String, Object> recoveredFrame = probe.nextFrame(5_000);
            assertThat(recoveredFrame).containsEntry("type", "alarm");
            @SuppressWarnings("unchecked")
            Map<String, Object> recoveredData = (Map<String, Object>) recoveredFrame.get("data");
            assertThat(recoveredData).containsEntry("action", "recovered")
                    .containsEntry("fault_type_code", "overheat")
                    .containsEntry("occurrence_count", 1);
            assertThat(recoveredData.get("recovered_at")).isNotNull();
        } finally {
            webSocket.abort();
            probe.close();
        }
    }

    private URI wsUri() {
        return URI.create("ws://localhost:" + port + "/ws/telemetry");
    }

    private static final class WebSocketClientProbe implements WebSocket.Listener {
        private static final JsonMapper FRAME_MAPPER = JsonMapper.builder().build();
        private final HttpClient client = HttpClient.newHttpClient();
        private final BlockingQueue<String> messages = new LinkedBlockingQueue<>();
        private final StringBuilder buffer = new StringBuilder();

        java.util.concurrent.CompletableFuture<WebSocket> connect(URI uri, String sessionId, String origin) {
            WebSocket.Builder builder = client.newWebSocketBuilder();
            if (sessionId != null) {
                builder.header("Cookie", TEST_COOKIE_NAME + "=" + sessionId);
            }
            if (origin != null) {
                builder.header("Origin", origin);
            }
            return builder.buildAsync(uri, this);
        }

        @Override
        public void onOpen(WebSocket webSocket) {
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            buffer.append(data);
            if (last) {
                messages.offer(buffer.toString());
                buffer.setLength(0);
            }
            webSocket.request(1);
            return null;
        }

        Map<String, Object> nextFrame(long timeoutMillis) throws Exception {
            String raw = messages.poll(timeoutMillis, TimeUnit.MILLISECONDS);
            if (raw == null) {
                throw new AssertionError("timed out waiting for WebSocket frame");
            }
            return FRAME_MAPPER.readValue(raw, Map.class);
        }

        void close() {
            client.close();
        }
    }

    private static BigDecimal decimal(Object value) {
        return new BigDecimal(String.valueOf(value));
    }
}