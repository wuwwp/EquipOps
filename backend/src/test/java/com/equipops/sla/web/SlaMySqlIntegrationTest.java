package com.equipops.sla.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.net.URLEncoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;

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

import com.equipops.sla.SlaProperties;
import com.equipops.sla.SlaService;
import com.equipops.shared.security.Role;
import com.equipops.testsupport.JsonAssertions;
import com.equipops.testsupport.MutableClock;
import com.equipops.testsupport.MySqlTestSupport;

/**
 * Real MySQL coverage for simplified SLA deadlines, acceptance/first-submission
 * judging, pause-aware scanning, old-row skipping, report aggregation and
 * report permissions/validation.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "JWT_SECRET=mysql-sla-jwt-secret-at-least-32-bytes-long"
        })
@Import(SlaMySqlIntegrationTest.TestClockConfig.class)
class SlaMySqlIntegrationTest extends MySqlTestSupport {

    private static final Instant T0 = Instant.parse("2026-12-17T00:00:00Z"); // 08:00 +08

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
    private SlaService slaService;

    @Autowired
    private SlaProperties slaProperties;

    @BeforeEach
    void resetDatabaseAndClock() throws Exception {
        clock.setInstant(T0);
        keySequence.set(0);
        cleanupBusinessRows();
        seedDatabase();
    }

    @Test
    void manualReportWritesDueFieldsFromConfigAndLaterChangesOnlyAffectNewOrders() throws Exception {
        long operatorId = userId("operator1");
        String operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        long equipmentId = equipmentId("CP-01-001");

        long firstOrderId = createManualOrder(operatorToken, equipmentId, "overheat", "A 类时限");
        Map<String, Object> firstDurations = jdbcTemplate.queryForMap(
                "select timestampdiff(second, created_at, due_response_at) as response_seconds, "
                        + "timestampdiff(second, created_at, due_resolve_at) as resolve_seconds "
                        + "from work_order where id = ?",
                firstOrderId);
        assertThat(((Number) firstDurations.get("response_seconds")).longValue()).isEqualTo(30 * 60);
        assertThat(((Number) firstDurations.get("resolve_seconds")).longValue()).isEqualTo(240 * 60);
        assertThat(jdbcTemplate.queryForObject(
                "select due_response_at = date_add(created_at, interval 30 minute) "
                        + "and due_resolve_at = date_add(created_at, interval 240 minute) "
                        + "from work_order where id = ?",
                Boolean.class, firstOrderId)).isTrue();

        Duration originalResponseA = slaProperties.getResponseA();
        Duration originalResolveA = slaProperties.getResolveA();
        try {
            slaProperties.setResponseA(Duration.ofMinutes(10));
            slaProperties.setResolveA(Duration.ofMinutes(20));
            clock.setInstant(T0.plusSeconds(60));
            long secondOrderId = createManualOrder(operatorToken, equipmentId, "noise", "配置变更后的新单");
            Map<String, Object> secondDurations = jdbcTemplate.queryForMap(
                    "select timestampdiff(second, created_at, due_response_at) as response_seconds, "
                            + "timestampdiff(second, created_at, due_resolve_at) as resolve_seconds "
                            + "from work_order where id = ?",
                    secondOrderId);
            assertThat(((Number) secondDurations.get("response_seconds")).longValue()).isEqualTo(10 * 60);
            assertThat(((Number) secondDurations.get("resolve_seconds")).longValue()).isEqualTo(20 * 60);

            Map<String, Object> firstAgain = jdbcTemplate.queryForMap(
                    "select timestampdiff(second, created_at, due_response_at) as response_seconds "
                            + "from work_order where id = ?",
                    firstOrderId);
            assertThat(((Number) firstAgain.get("response_seconds")).longValue()).isEqualTo(30 * 60);
        } finally {
            slaProperties.setResponseA(originalResponseA);
            slaProperties.setResolveA(originalResolveA);
        }
    }

    @Test
    void acceptanceJudgesResponseAtExactBoundaryAndAfterAndStaysTerminal() throws Exception {
        long operatorId = userId("operator1");
        long technicianId = userId("technician1");
        long supervisorId = userId("supervisor1");
        String operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        String technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        String supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);

        long equipmentId = equipmentId("CP-01-001");
        long atBoundaryOrder = createManualOrder(operatorToken, equipmentId, "overheat", "正好 30 分钟");
        long afterBoundaryOrder = createManualOrder(operatorToken, equipmentId, "noise", "超过 30 分钟");
        dispatch(supervisorToken, atBoundaryOrder, technicianId);
        dispatch(supervisorToken, afterBoundaryOrder, technicianId);

        clock.setInstant(T0.plusSeconds(30 * 60));
        HttpResponse<String> acceptedAtBoundary = postJson(
                "/api/work-orders/" + atBoundaryOrder + "/accept", null, technicianToken,
                nextKey("sla-accept-boundary"), Map.of());
        assertThat(acceptedAtBoundary.statusCode()).isEqualTo(200);
        assertThat(responseResult(atBoundaryOrder)).isEqualTo("met");
        assertThat(updatedAt(atBoundaryOrder)).isEqualTo(T0.plusSeconds(30 * 60));

        clock.setInstant(T0.plusSeconds(30 * 60 + 1));
        HttpResponse<String> acceptedAfter = postJson(
                "/api/work-orders/" + afterBoundaryOrder + "/accept", null, technicianToken,
                nextKey("sla-accept-after"), Map.of());
        assertThat(acceptedAfter.statusCode()).isEqualTo(200);
        assertThat(responseResult(afterBoundaryOrder)).isEqualTo("breached");

        // 终值不再被后续求值改写。
        jdbcTemplate.update("update work_order set accepted_at = ? where id = ?",
                Timestamp.from(T0.plusSeconds(60)), atBoundaryOrder);
        slaService.recordResponseAtAcceptance(atBoundaryOrder);
        jdbcTemplate.update("update work_order set accepted_at = ? where id = ?",
                Timestamp.from(T0.plusSeconds(60)), afterBoundaryOrder);
        slaService.recordResponseAtAcceptance(afterBoundaryOrder);
        assertThat(responseResult(atBoundaryOrder)).isEqualTo("met");
        assertThat(responseResult(afterBoundaryOrder)).isEqualTo("breached");
        assertThat(resolveResult(atBoundaryOrder)).isEqualTo("pending");
        assertThat(resolveResult(afterBoundaryOrder)).isEqualTo("pending");
    }

    @Test
    void scanIsStrictAtDeadlineForResponseAndSkipsLegacyNullDueRows() {
        long equipmentId = equipmentId("CP-01-001");
        long reporterId = userId("operator1");
        long boundaryOrder = seedOrder("SCAN-RESP", equipmentId, reporterId, "A", "assigned",
                T0, T0.plusSeconds(30 * 60), T0.plusSeconds(240 * 60), null, null, "pending", "pending");
        long legacyOrder = seedOrder("SCAN-LEGACY", equipmentId, reporterId, "A", "pending_dispatch",
                T0, null, null, null, null, "pending", "pending");

        assertThat(slaService.scanOnce(T0.plusSeconds(30 * 60))).isZero();
        assertThat(responseResult(boundaryOrder)).isEqualTo("pending");

        assertThat(slaService.scanOnce(T0.plusSeconds(30 * 60).plusMillis(1))).isEqualTo(1);
        assertThat(responseResult(boundaryOrder)).isEqualTo("breached");
        assertThat(updatedAt(boundaryOrder)).isEqualTo(T0);
        assertThat(slaService.scanOnce(T0.plusSeconds(35 * 60))).isZero();
        assertThat(responseResult(boundaryOrder)).isEqualTo("breached");

        assertThat(responseResult(legacyOrder)).isEqualTo("pending");
        assertThat(resolveResult(legacyOrder)).isEqualTo("pending");
    }

    @Test
    void firstSubmissionSubtractsAllPausesBeforeSubmissionOnly() {
        long equipmentId = equipmentId("CP-01-001");
        long reporterId = userId("operator1");
        Instant dueResolve = T0.plusSeconds(240 * 60);

        long metOrder = seedOrder("RESOLVE-MET", equipmentId, reporterId, "A", "pending_acceptance",
                T0, T0.plusSeconds(30 * 60), dueResolve, T0.plusSeconds(10 * 60), T0.plusSeconds(270 * 60),
                "met", "pending");
        insertPause(metOrder, T0.plusSeconds(60 * 60), T0.plusSeconds(80 * 60));
        insertPause(metOrder, T0.plusSeconds(120 * 60), T0.plusSeconds(130 * 60));
        slaService.recordResolveAtFirstSubmission(metOrder);
        assertThat(resolveResult(metOrder)).isEqualTo("met");

        long breachedOrder = seedOrder("RESOLVE-BREACH", equipmentId, reporterId, "A", "pending_acceptance",
                T0, T0.plusSeconds(30 * 60), dueResolve, T0.plusSeconds(10 * 60), T0.plusSeconds(271 * 60),
                "met", "pending");
        insertPause(breachedOrder, T0.plusSeconds(60 * 60), T0.plusSeconds(80 * 60));
        insertPause(breachedOrder, T0.plusSeconds(120 * 60), T0.plusSeconds(130 * 60));
        slaService.recordResolveAtFirstSubmission(breachedOrder);
        assertThat(resolveResult(breachedOrder)).isEqualTo("breached");

        long postSubmissionPauseOrder = seedOrder("RESOLVE-AFTER-PAUSE", equipmentId, reporterId, "A",
                "pending_acceptance", T0, T0.plusSeconds(30 * 60), dueResolve,
                T0.plusSeconds(10 * 60), T0.plusSeconds(241 * 60), "met", "pending");
        insertPause(postSubmissionPauseOrder, T0.plusSeconds(242 * 60), T0.plusSeconds(260 * 60));
        slaService.recordResolveAtFirstSubmission(postSubmissionPauseOrder);
        assertThat(resolveResult(postSubmissionPauseOrder)).isEqualTo("breached");

        // 终值已确定后不会被重复调用改写。
        slaService.recordResolveAtFirstSubmission(metOrder);
        slaService.recordResolveAtFirstSubmission(breachedOrder);
        assertThat(resolveResult(metOrder)).isEqualTo("met");
        assertThat(resolveResult(breachedOrder)).isEqualTo("breached");
    }

    @Test
    void scanResolveCountsOpenPauseOnlyUpToScanTimeAndBreachesStrictlyAfterNetDue() {
        long equipmentId = equipmentId("CP-01-001");
        long reporterId = userId("operator1");
        Instant dueResolve = T0.plusSeconds(240 * 60);

        long openJustBeforeDue = seedOrder("SCAN-PAUSE-OPEN", equipmentId, reporterId, "A", "paused",
                T0, T0.plusSeconds(30 * 60), dueResolve, T0.plusSeconds(10 * 60), null,
                "met", "pending");
        insertPause(openJustBeforeDue, dueResolve.minusSeconds(60), dueResolve.plusSeconds(60));

        // 12:01 扫描：241 分钟 - 已暂停 2 分钟 = 239，仍待定。
        assertThat(slaService.scanOnce(dueResolve.plusSeconds(60))).isZero();
        assertThat(resolveResult(openJustBeforeDue)).isEqualTo("pending");
        // 12:02：242 - 2 = 240，恰好等于时限仍待定。
        assertThat(slaService.scanOnce(dueResolve.plusSeconds(120))).isZero();
        assertThat(resolveResult(openJustBeforeDue)).isEqualTo("pending");
        // 12:03：243 - 2 = 241，严格超时。
        assertThat(slaService.scanOnce(dueResolve.plusSeconds(180))).isEqualTo(1);
        assertThat(resolveResult(openJustBeforeDue)).isEqualTo("breached");
    }

    @Test
    void scanResolveWithPauseStartedAfterDueAt1205UsesElapsedPauseMinutes() {
        long equipmentId = equipmentId("CP-01-001");
        long reporterId = userId("operator1");
        Instant dueResolve = T0.plusSeconds(240 * 60);
        long orderId = seedOrder("SCAN-PAUSE-LATE", equipmentId, reporterId, "A", "paused",
                T0, T0.plusSeconds(30 * 60), dueResolve, T0.plusSeconds(10 * 60), null,
                "met", "pending");
        insertPause(orderId, dueResolve.plusSeconds(60), null);

        // 12:05：245 - 4 = 241，超时。
        assertThat(slaService.scanOnce(dueResolve.plusSeconds(5 * 60))).isEqualTo(1);
        assertThat(resolveResult(orderId)).isEqualTo("breached");
        // 后续扫描不再改终值。
        assertThat(slaService.scanOnce(dueResolve.plusSeconds(60 * 60))).isZero();
        assertThat(resolveResult(orderId)).isEqualTo("breached");
    }

    @Test
    void reportAggregatesRangesBoundariesCancelledAndLegacyRowsAndEnforcesPermissions() throws Exception {
        long equipmentId = equipmentId("CP-01-001");
        long reporterId = userId("operator1");
        Instant dueResponse = T0.plusSeconds(30 * 60);
        Instant dueResolve = T0.plusSeconds(240 * 60);

        seedOrder("REP-AT-FROM", equipmentId, reporterId, "A", "completed", T0,
                dueResponse, dueResolve, T0, T0, "met", "met");
        seedOrder("REP-1", equipmentId, reporterId, "A", "completed", T0.plusSeconds(3600),
                dueResponse.plusSeconds(3600), dueResolve.plusSeconds(3600), T0.plusSeconds(3600),
                T0.plusSeconds(3600), "met", "breached");
        seedOrder("REP-2", equipmentId, reporterId, "A", "in_progress", T0.plusSeconds(2 * 3600),
                dueResponse.plusSeconds(2 * 3600), dueResolve.plusSeconds(2 * 3600), T0.plusSeconds(2 * 3600),
                null, "met", "pending");
        seedOrder("REP-3", equipmentId, reporterId, "A", "accepted", T0.plusSeconds(3 * 3600),
                dueResponse.plusSeconds(3 * 3600), dueResolve.plusSeconds(3 * 3600), T0.plusSeconds(3 * 3600),
                null, "breached", "pending");
        seedOrder("REP-4", equipmentId, reporterId, "A", "pending_dispatch", T0.plusSeconds(4 * 3600),
                dueResponse.plusSeconds(4 * 3600), dueResolve.plusSeconds(4 * 3600), null,
                null, "pending", "pending");
        seedOrder("REP-CANCELLED", equipmentId, reporterId, "A", "cancelled", T0.plusSeconds(270 * 60),
                dueResponse.plusSeconds(270 * 60), dueResolve.plusSeconds(270 * 60), null,
                null, "met", "met");
        seedOrder("REP-LEGACY", equipmentId, reporterId, "A", "pending_dispatch", T0.plusSeconds(5 * 3600),
                null, null, null, null, "pending", "pending");
        seedOrder("REP-AT-TO", equipmentId, reporterId, "A", "completed", T0.plusSeconds(6 * 3600),
                dueResponse.plusSeconds(6 * 3600), dueResolve.plusSeconds(6 * 3600), T0.plusSeconds(6 * 3600),
                T0.plusSeconds(6 * 3600), "met", "met");

        long supervisorId = userId("supervisor1");
        long operatorId = userId("operator1");
        long technicianId = userId("technician1");
        long storekeeperId = userId("storekeeper1");
        String supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        String operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        String technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        String storekeeperToken = token(storekeeperId, "storekeeper1", Role.STOREKEEPER, null);

        String fullPath = reportPath("2026-12-17T08:00:00+08:00", "2026-12-17T14:00:00+08:00");
        assertThat(get(fullPath, (String) null).statusCode()).isEqualTo(401);
        assertError(get(fullPath, operatorToken), 403, "FORBIDDEN");
        assertError(get(fullPath, technicianToken), 403, "FORBIDDEN");
        assertError(get(fullPath, storekeeperToken), 403, "FORBIDDEN");

        HttpResponse<String> full = get(fullPath, supervisorToken);
        assertThat(full.statusCode()).isEqualTo(200);
        Map<String, Object> fullBody = json(full);
        assertThat(fullBody.get("from")).isEqualTo("2026-12-17T08:00:00+08:00");
        assertThat(fullBody.get("to")).isEqualTo("2026-12-17T14:00:00+08:00");
        assertThat(fullBody.get("timezone")).isEqualTo("Asia/Shanghai");
        assertThat(fullBody.get("definition")).asString()
                .contains("首次提交验收").contains("扣除全部暂停时长").contains("pending");
        assertCounts(map(fullBody.get("response")), 1, 4, "0.25");
        assertCounts(map(fullBody.get("resolve")), 1, 2, "0.5");

        HttpResponse<String> secondRange = get(
                reportPath("2026-12-17T10:00:00+08:00", "2026-12-17T14:00:00+08:00"),
                supervisorToken);
        assertThat(secondRange.statusCode()).isEqualTo(200);
        assertCounts(map(json(secondRange).get("response")), 1, 2, "0.5");
        assertCounts(map(json(secondRange).get("resolve")), 0, 0, null);

        HttpResponse<String> onlyMet = get(
                reportPath("2026-12-17T10:00:00+08:00", "2026-12-17T11:00:00+08:00"),
                supervisorToken);
        assertThat(onlyMet.statusCode()).isEqualTo(200);
        assertCounts(map(json(onlyMet).get("response")), 0, 1, "0");
        assertCounts(map(json(onlyMet).get("resolve")), 0, 0, null);

        assertError(get("/api/reports/sla?to=2026-12-17T14:00:00%2B08:00", supervisorToken),
                400, "VALIDATION_ERROR");
        assertError(get(fullPath + "&extra=1", supervisorToken), 400, "VALIDATION_ERROR");
        assertError(get(reportPath("not-a-time", "2026-12-17T14:00:00+08:00"), supervisorToken),
                400, "VALIDATION_ERROR");
        assertError(get(reportPath("2026-12-17T14:00:00+08:00", "2026-12-17T14:00:00+08:00"),
                supervisorToken), 400, "VALIDATION_ERROR");
        assertError(get(reportPath("2026-12-17T15:00:00+08:00", "2026-12-17T14:00:00+08:00"),
                supervisorToken), 400, "VALIDATION_ERROR");
        assertError(get(reportPath("2025-01-01T00:00:00+08:00", "2026-12-17T14:00:00+08:00"),
                supervisorToken), 400, "VALIDATION_ERROR");
    }

    private void assertCounts(Map<String, Object> counts, long breached, long valid, String expectedRate) {
        assertThat(JsonAssertions.longValue(counts, "breachedCount")).isEqualTo(breached);
        assertThat(JsonAssertions.longValue(counts, "validCount")).isEqualTo(valid);
        Object rate = counts.get("overdueRate");
        if (expectedRate == null) {
            assertThat(rate).isNull();
        } else {
            assertThat(rate).isNotNull();
            assertThat(new BigDecimal(String.valueOf(rate))).isEqualByComparingTo(expectedRate);
        }
    }

    private long createManualOrder(String reporterToken, long equipmentId, String faultTypeCode,
                                   String description) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("equipment_id", equipmentId);
        body.put("fault_type_code", faultTypeCode);
        body.put("description", description);
        body.put("is_downtime", false);
        HttpResponse<String> response = postJson("/api/work-orders",
                jsonMapper.writeValueAsString(body), reporterToken, nextKey("sla-create"), Map.of());
        assertThat(response.statusCode()).isEqualTo(201);
        return JsonAssertions.longValue(json(response), "work_order_id");
    }

    private void dispatch(String supervisorToken, long workOrderId, long technicianId) throws Exception {
        HttpResponse<String> dispatch = postJson("/api/work-orders/" + workOrderId + "/dispatch",
                "{\"technician_id\":" + technicianId + "}", supervisorToken,
                nextKey("sla-dispatch"), Map.of());
        assertThat(dispatch.statusCode()).isEqualTo(200);
    }

    private long seedOrder(String suffix, long equipmentId, long reporterId, String slaClass,
                           String status, Instant createdAt, Instant dueResponse, Instant dueResolve,
                           Instant acceptedAt, Instant firstSubmittedAt,
                           String responseResult, String resolveResult) {
        String orderNo = "WO-" + suffix;
        jdbcTemplate.update("insert into work_order "
                        + "(order_no, equipment_id, equipment_type, sla_class, source_type, fault_type_code, "
                        + "priority, status, title, description, is_downtime, reporter_id, accepted_at, "
                        + "first_submitted_at, due_response_at, due_resolve_at, response_sla_result, "
                        + "resolve_sla_result, dedup_key, created_at, updated_at) "
                        + "values (?, ?, 'air_compressor', ?, 'manual_report', 'overheat', 'urgent', ?, ?, ?, "
                        + "0, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                orderNo, equipmentId, slaClass, status, "SLA 测试 " + suffix, suffix, reporterId,
                timestamp(acceptedAt), timestamp(firstSubmittedAt), timestamp(dueResponse),
                timestamp(dueResolve), responseResult, resolveResult, orderNo,
                timestamp(createdAt), timestamp(createdAt));
        return orderId(orderNo);
    }

    private void insertPause(long workOrderId, Instant startedAt, Instant endedAt) {
        jdbcTemplate.update("insert into work_order_pause "
                        + "(work_order_id, paused_from_status, reason, note, started_at, ended_at, created_at) "
                        + "values (?, 'in_progress', 'waiting_parts', 'SLA 暂停测试', ?, ?, ?)",
                workOrderId, timestamp(startedAt), timestamp(endedAt), timestamp(startedAt));
    }

    private static Timestamp timestamp(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }

    private String responseResult(long workOrderId) {
        return jdbcTemplate.queryForObject(
                "select response_sla_result from work_order where id = ?", String.class, workOrderId);
    }

    private String resolveResult(long workOrderId) {
        return jdbcTemplate.queryForObject(
                "select resolve_sla_result from work_order where id = ?", String.class, workOrderId);
    }

    private Instant updatedAt(long workOrderId) {
        return jdbcTemplate.queryForObject(
                "select updated_at from work_order where id = ?", LocalDateTime.class, workOrderId)
                .toInstant(ZoneOffset.UTC);
    }

    private static String reportPath(String from, String to) {
        return "/api/reports/sla?from=" + encode(from) + "&to=" + encode(to);
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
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

