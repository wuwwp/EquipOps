package com.equipops.repair.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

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
import org.springframework.transaction.PlatformTransactionManager;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import com.equipops.bootstrap.DatabaseSeeder;
import com.equipops.repair.WorkOrderProgressService;
import com.equipops.shared.canonical.HashService;
import com.equipops.shared.idempotency.CommandResult;
import com.equipops.shared.idempotency.IdempotencyRequest;
import com.equipops.shared.idempotency.IdempotentCommandExecutor;
import com.equipops.shared.idempotency.JdbcIdempotencyStore;
import com.equipops.shared.idempotency.SpringIdempotencyTransactionRunner;
import com.equipops.shared.security.JwtTokenService;
import com.equipops.shared.security.Role;
import com.equipops.shared.web.ApiException;
import com.equipops.testsupport.MutableClock;
import com.equipops.testsupport.OwnerExpiringIdempotencyStore;
import com.equipops.workorder.WorkOrderActor;

import tools.jackson.databind.json.JsonMapper;

/**
 * Real MySQL 8.4 verification of start/rework cycles, repair record upsert,
 * audit/history/equipment effects, permit gates and concurrent C-13 start vs
 * permit change. Skipped when Docker is not available.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "JWT_SECRET=mysql-repair-jwt-secret-at-least-32-bytes-long"
        })
@Import(WorkOrderProgressMySqlIntegrationTest.TestClockConfig.class)
class WorkOrderProgressMySqlIntegrationTest {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");
    private static final Instant T1 = T0.plus(Duration.ofMinutes(5));
    private static final Instant T2 = T0.plus(Duration.ofMinutes(10));
    private static final String PASSWORD = "DemoPass123";
    private static final List<String> FULL_BLOCKING = List.of(
            "loto", "energy_isolation", "technician_qualified",
            "work_instruction_approved", "key_equipment_permit");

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
    private final AtomicInteger keySequence = new AtomicInteger();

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
    private WorkOrderProgressService workOrderProgressService;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @BeforeEach
    void resetDatabaseAndClock() throws Exception {
        clock.setInstant(T0);
        keySequence.set(0);
        cleanupBusinessRows();
        DatabaseSeeder.seed(dataSource, PASSWORD);
        insertUser("technician2", "另一维修工", "technician", "workshop_1");
    }

    @Test
    void startAndRepairRecordPersistMysqlRowsAuditHistoryEquipmentAndIdempotency() throws Exception {
        long operatorId = userId("operator1");
        long technicianId = userId("technician1");
        long supervisorId = userId("supervisor1");
        String operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        String technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        String supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        long workOrderId = prepareAcceptedReleasedOrder(operatorToken, supervisorToken, technicianToken,
                technicianId, "CP-01-001", "overheat", "设备高温", true);
        String startPath = "/api/work-orders/" + workOrderId + "/start";
        String startBody = startBody(2);

        HttpResponse<String> missingStartKey = postJson(startPath, startBody, technicianToken, null, Map.of());
        assertThat(missingStartKey.statusCode()).isEqualTo(400);
        assertThat(json(missingStartKey).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");

        HttpResponse<String> started = postJson(startPath, startBody, technicianToken,
                "mysql-start-0001", Map.of("X-Trace-Id", "trace-mysql-start-0001"));
        assertThat(started.statusCode()).isEqualTo(200);
        assertThat(started.headers().firstValue("Idempotent-Replay")).isEmpty();
        Map<String, Object> startedBody = json(started);
        assertThat(startedBody.keySet()).containsExactlyInAnyOrder(
                "work_order_id", "order_no", "status", "updated_at", "repair_cycle");
        assertThat(((Number) startedBody.get("work_order_id")).longValue()).isEqualTo(workOrderId);
        assertThat(startedBody.get("order_no")).isEqualTo("WO-20261217-0001");
        assertThat(startedBody.get("status")).isEqualTo("in_progress");
        assertThat(startedBody.get("updated_at")).isEqualTo("2026-12-17T01:00:00Z");
        Map<String, Object> startedCycle = map(startedBody.get("repair_cycle"));
        long cycleId = ((Number) startedCycle.get("id")).longValue();
        assertThat(startedCycle.keySet()).containsExactlyInAnyOrder(
                "id", "work_order_id", "cycle_no", "started_at", "ended_at",
                "pause_seconds", "is_rework", "created_at", "repair_record");
        assertThat(((Number) startedCycle.get("cycle_no")).intValue()).isEqualTo(1);
        assertThat(startedCycle.get("started_at")).isEqualTo("2026-12-17T01:00:00Z");
        assertThat(startedCycle.get("ended_at")).isNull();
        assertThat(((Number) startedCycle.get("pause_seconds")).longValue()).isZero();
        assertThat(startedCycle.get("is_rework")).isEqualTo(false);
        assertThat(startedCycle.get("created_at")).isEqualTo("2026-12-17T01:00:00Z");
        assertThat(startedCycle.get("repair_record")).isNull();

        Map<String, Object> workOrderRow = jdbcTemplate.queryForMap(
                "select * from work_order where id = ?", workOrderId);
        assertThat(workOrderRow.get("status")).isEqualTo("in_progress");
        assertThat(timestamp(workOrderRow.get("start_repair_at"))).isEqualTo(T0);
        assertThat(timestamp(workOrderRow.get("updated_at"))).isEqualTo(T0);
        assertThat(timestamp(workOrderRow.get("accepted_at"))).isEqualTo(T0);
        assertThat(workOrderRow.get("pause_started_at")).isNull();
        assertThat(workOrderRow.get("submit_acceptance_at")).isNull();
        assertThat(workOrderRow.get("first_submitted_at")).isNull();

        List<Map<String, Object>> cycleRows = jdbcTemplate.queryForList(
                "select * from repair_cycle where work_order_id = ? order by cycle_no asc", workOrderId);
        assertThat(cycleRows).hasSize(1);
        Map<String, Object> cycleRow = cycleRows.getFirst();
        assertThat(((Number) cycleRow.get("id")).longValue()).isEqualTo(cycleId);
        assertThat(cycleRow.get("cycle_no")).isEqualTo(1);
        assertThat(timestamp(cycleRow.get("started_at"))).isEqualTo(T0);
        assertThat(cycleRow.get("ended_at")).isNull();
        assertThat(((Number) cycleRow.get("pause_seconds")).longValue()).isZero();
        assertThat(flag(cycleRow.get("is_rework"))).isFalse();
        assertThat(timestamp(cycleRow.get("created_at"))).isEqualTo(T0);

        Map<String, Object> equipmentRow = jdbcTemplate.queryForMap(
                "select status, updated_at from equipment where id = ?", equipmentId("CP-01-001"));
        assertThat(equipmentRow.get("status")).isEqualTo("maintenance");
        assertThat(timestamp(equipmentRow.get("updated_at"))).isEqualTo(T0);

        List<Map<String, Object>> historyRows = jdbcTemplate.queryForList(
                "select * from work_order_status_history where work_order_id = ? order by id asc",
                workOrderId);
        assertThat(historyRows).hasSize(4);
        assertThat(historyRows.stream().map(row -> row.get("to_status")).toList())
                .containsExactly("pending_dispatch", "assigned", "accepted", "in_progress");
        Map<String, Object> lastHistory = historyRows.get(3);
        assertThat(lastHistory.get("from_status")).isEqualTo("accepted");
        assertThat(((Number) lastHistory.get("operator_id")).longValue()).isEqualTo(technicianId);
        assertThat(timestamp(lastHistory.get("entered_at"))).isEqualTo(T0);
        assertThat(lastHistory.get("left_at")).isNull();
        assertThat(timestamp(historyRows.get(2).get("left_at"))).isEqualTo(T0);

        Map<String, Object> startAudit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'work_order.started' and object_id = ?",
                workOrderId);
        assertThat(((Number) startAudit.get("actor_id")).longValue()).isEqualTo(technicianId);
        assertThat(startAudit.get("actor_role")).isEqualTo("technician");
        assertThat(startAudit.get("object_type")).isEqualTo("work_order");
        assertThat(startAudit.get("trace_id")).isEqualTo("trace-mysql-start-0001");
        assertThat((String) startAudit.get("ip")).isNotBlank();
        assertThat(timestamp(startAudit.get("created_at"))).isEqualTo(T0);
        assertThat(parseJson(startAudit.get("before"))).containsEntry("status", "accepted");
        Map<String, Object> startAfter = parseJson(startAudit.get("after"));
        assertThat(startAfter.keySet()).containsExactlyInAnyOrder(
                "status", "repair_cycle_id", "cycle_no", "is_rework",
                "permit_version", "start_repair_at");
        assertThat(startAfter.get("status")).isEqualTo("in_progress");
        assertThat(((Number) startAfter.get("repair_cycle_id")).longValue()).isEqualTo(cycleId);
        assertThat(startAfter.get("cycle_no")).isEqualTo(1);
        assertThat(startAfter.get("is_rework")).isEqualTo(false);
        assertThat(startAfter.get("permit_version")).isEqualTo(2);
        assertThat(startAfter.get("start_repair_at")).isEqualTo("2026-12-17T01:00:00Z");

        Map<String, Object> startIdempotency = jdbcTemplate.queryForMap(
                "select * from idempotency_record where actor_id = ? "
                        + "and endpoint = 'POST /api/work-orders/{id}/start' "
                        + "and idempotency_key = 'mysql-start-0001'", technicianId);
        assertThat(startIdempotency.get("state")).isEqualTo("completed");
        assertThat(startIdempotency.get("request_hash")).isEqualTo(
                HashService.requestHash("POST", startPath, null, startBody));
        assertThat(((Number) startIdempotency.get("response_status")).intValue()).isEqualTo(200);
        assertThat(map(parseJson(startIdempotency.get("response_body")).get("repair_cycle")).get("cycle_no"))
                .isEqualTo(1);

        HttpResponse<String> startReplay = postJson(startPath, "{\"expected_permit_version\" : 2}",
                technicianToken, "mysql-start-0001", Map.of());
        assertThat(startReplay.statusCode()).isEqualTo(200);
        assertThat(startReplay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(startReplay)).isEqualTo(startedBody);
        assertThat(countWhere("repair_cycle", "work_order_id = " + workOrderId)).isEqualTo(1);
        assertThat(countWhere("work_order_status_history", "work_order_id = " + workOrderId)).isEqualTo(4);
        assertThat(countWhere("audit_log", "action = 'work_order.started' and object_id = " + workOrderId))
                .isEqualTo(1);

        HttpResponse<String> startConflict = postJson(startPath, startBody(1), technicianToken,
                "mysql-start-0001", Map.of());
        assertThat(startConflict.statusCode()).isEqualTo(409);
        assertThat(json(startConflict).get("code")).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");

        String recordPath = "/api/work-orders/" + workOrderId + "/repair-record";
        String firstBody = repairRecordBody("电机过热", "更换轴承并润滑", "运行30分钟温度正常", "1.50");
        HttpResponse<String> missingRecordKey = putJson(recordPath, firstBody, technicianToken, null, Map.of());
        assertThat(missingRecordKey.statusCode()).isEqualTo(400);
        assertThat(json(missingRecordKey).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");

        HttpResponse<String> saved = putJson(recordPath, firstBody, technicianToken,
                "mysql-record-0001", Map.of("X-Trace-Id", "trace-mysql-record-0001"));
        assertThat(saved.statusCode()).isEqualTo(200);
        Map<String, Object> savedBody = json(saved);
        assertThat(savedBody.keySet()).containsExactlyInAnyOrder(
                "work_order_id", "order_no", "status", "updated_at", "repair_record");
        assertThat(savedBody.get("status")).isEqualTo("in_progress");
        assertThat(savedBody.get("updated_at")).isEqualTo("2026-12-17T01:00:00Z");
        Map<String, Object> savedRecord = map(savedBody.get("repair_record"));
        long recordId = ((Number) savedRecord.get("id")).longValue();
        assertThat(savedRecord.get("labor_hours")).isEqualTo("1.50");
        assertThat(((Number) savedRecord.get("repair_cycle_id")).longValue()).isEqualTo(cycleId);
        assertThat(((Number) savedRecord.get("submitted_by")).longValue()).isEqualTo(technicianId);
        assertThat(savedRecord.get("submitted_at")).isEqualTo("2026-12-17T01:00:00Z");
        assertThat(savedRecord.get("created_at")).isEqualTo("2026-12-17T01:00:00Z");
        assertThat(savedRecord.get("updated_at")).isEqualTo("2026-12-17T01:00:00Z");

        Map<String, Object> recordRow = jdbcTemplate.queryForMap(
                "select * from repair_record where id = ?", recordId);
        assertThat(((Number) recordRow.get("work_order_id")).longValue()).isEqualTo(workOrderId);
        assertThat(((Number) recordRow.get("repair_cycle_id")).longValue()).isEqualTo(cycleId);
        assertThat(recordRow.get("cause")).isEqualTo("电机过热");
        assertThat(recordRow.get("measures")).isEqualTo("更换轴承并润滑");
        assertThat(recordRow.get("test_result")).isEqualTo("运行30分钟温度正常");
        assertThat(recordRow.get("labor_hours")).isEqualTo(new BigDecimal("1.50"));
        assertThat(((Number) recordRow.get("submitted_by")).longValue()).isEqualTo(technicianId);
        assertThat(timestamp(recordRow.get("submitted_at"))).isEqualTo(T0);
        assertThat(timestamp(recordRow.get("created_at"))).isEqualTo(T0);
        assertThat(timestamp(recordRow.get("updated_at"))).isEqualTo(T0);

        Map<String, Object> recordAudit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'work_order.repair_record_saved' "
                        + "and object_id = ? order by id asc limit 1", workOrderId);
        assertThat(((Number) recordAudit.get("actor_id")).longValue()).isEqualTo(technicianId);
        assertThat(recordAudit.get("actor_role")).isEqualTo("technician");
        assertThat(recordAudit.get("object_type")).isEqualTo("work_order");
        assertThat(recordAudit.get("trace_id")).isEqualTo("trace-mysql-record-0001");
        assertThat(timestamp(recordAudit.get("created_at"))).isEqualTo(T0);
        assertThat(recordAudit.get("before")).isNull();
        Map<String, Object> recordAfter = parseJson(recordAudit.get("after"));
        assertThat(recordAfter.keySet()).containsExactlyInAnyOrder(
                "repair_record_id", "repair_cycle_id", "cycle_no", "cause",
                "measures", "test_result", "labor_hours");
        assertThat(((Number) recordAfter.get("repair_record_id")).longValue()).isEqualTo(recordId);
        assertThat(((Number) recordAfter.get("repair_cycle_id")).longValue()).isEqualTo(cycleId);
        assertThat(recordAfter.get("cycle_no")).isEqualTo(1);
        assertThat(recordAfter.get("cause")).isEqualTo("电机过热");
        assertThat(recordAfter.get("measures")).isEqualTo("更换轴承并润滑");
        assertThat(recordAfter.get("test_result")).isEqualTo("运行30分钟温度正常");
        assertThat(recordAfter.get("labor_hours")).isEqualTo("1.50");

        Map<String, Object> recordIdempotency = jdbcTemplate.queryForMap(
                "select * from idempotency_record where actor_id = ? "
                        + "and endpoint = 'PUT /api/work-orders/{id}/repair-record' "
                        + "and idempotency_key = 'mysql-record-0001'", technicianId);
        assertThat(recordIdempotency.get("state")).isEqualTo("completed");
        assertThat(recordIdempotency.get("request_hash")).isEqualTo(
                HashService.requestHash("PUT", recordPath, null, firstBody));
        assertThat(((Number) recordIdempotency.get("response_status")).intValue()).isEqualTo(200);
        assertThat(((Number) map(parseJson(recordIdempotency.get("response_body"))
                .get("repair_record")).get("id")).longValue()).isEqualTo(recordId);

        String reorderedRecord = "{\"labor_hours\":\"1.50\",\"test_result\":\"运行30分钟温度正常\","
                + "\"measures\":\"更换轴承并润滑\",\"cause\":\"电机过热\"}";
        HttpResponse<String> recordReplay = putJson(recordPath, reorderedRecord, technicianToken,
                "mysql-record-0001", Map.of());
        assertThat(recordReplay.statusCode()).isEqualTo(200);
        assertThat(recordReplay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(recordReplay)).isEqualTo(savedBody);
        assertThat(countWhere("repair_record", "work_order_id = " + workOrderId)).isEqualTo(1);
        assertThat(countWhere("audit_log",
                "action = 'work_order.repair_record_saved' and object_id = " + workOrderId)).isEqualTo(1);

        HttpResponse<String> recordConflict = putJson(recordPath,
                repairRecordBody("不同原因", "更换轴承并润滑", "运行30分钟温度正常", "1.50"),
                technicianToken, "mysql-record-0001", Map.of());
        assertThat(recordConflict.statusCode()).isEqualTo(409);
        assertThat(json(recordConflict).get("code")).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");

        clock.setInstant(T1);
        HttpResponse<String> updated = putJson(recordPath,
                repairRecordBody("电机过热", "更换轴承、润滑并复测", "运行1小时温度正常", "2.25"),
                technicianToken, "mysql-record-0002", Map.of("X-Trace-Id", "trace-mysql-record-0002"));
        assertThat(updated.statusCode()).isEqualTo(200);
        Map<String, Object> updatedRecord = map(json(updated).get("repair_record"));
        assertThat(((Number) updatedRecord.get("id")).longValue()).isEqualTo(recordId);
        assertThat(updatedRecord.get("labor_hours")).isEqualTo("2.25");
        assertThat(updatedRecord.get("created_at")).isEqualTo("2026-12-17T01:00:00Z");
        assertThat(updatedRecord.get("submitted_at")).isEqualTo("2026-12-17T01:05:00Z");
        assertThat(updatedRecord.get("updated_at")).isEqualTo("2026-12-17T01:05:00Z");
        assertThat(countWhere("repair_record", "work_order_id = " + workOrderId)).isEqualTo(1);

        Map<String, Object> updatedRow = jdbcTemplate.queryForMap(
                "select * from repair_record where id = ?", recordId);
        assertThat(updatedRow.get("measures")).isEqualTo("更换轴承、润滑并复测");
        assertThat(updatedRow.get("labor_hours")).isEqualTo(new BigDecimal("2.25"));
        assertThat(timestamp(updatedRow.get("created_at"))).isEqualTo(T0);
        assertThat(timestamp(updatedRow.get("submitted_at"))).isEqualTo(T1);
        assertThat(timestamp(updatedRow.get("updated_at"))).isEqualTo(T1);

        List<Map<String, Object>> recordAudits = jdbcTemplate.queryForList(
                "select * from audit_log where action = 'work_order.repair_record_saved' "
                        + "and object_id = ? order by id asc", workOrderId);
        assertThat(recordAudits).hasSize(2);
        Map<String, Object> updateAudit = recordAudits.get(1);
        assertThat(timestamp(updateAudit.get("created_at"))).isEqualTo(T1);
        Map<String, Object> updateBefore = parseJson(updateAudit.get("before"));
        assertThat(updateBefore.keySet()).containsExactlyInAnyOrder(
                "repair_record_id", "repair_cycle_id", "cycle_no", "cause",
                "measures", "test_result", "labor_hours");
        assertThat(((Number) updateBefore.get("repair_record_id")).longValue()).isEqualTo(recordId);
        assertThat(updateBefore.get("cause")).isEqualTo("电机过热");
        assertThat(updateBefore.get("measures")).isEqualTo("更换轴承并润滑");
        assertThat(updateBefore.get("labor_hours")).isEqualTo("1.50");
        Map<String, Object> updateAfter = parseJson(updateAudit.get("after"));
        assertThat(updateAfter.get("measures")).isEqualTo("更换轴承、润滑并复测");
        assertThat(updateAfter.get("labor_hours")).isEqualTo("2.25");

        String longCause = "😀".repeat(600);
        String longTestResult = "测".repeat(600);
        HttpResponse<String> longText = putJson(recordPath,
                repairRecordBody(longCause, "更换部件", longTestResult, "0.50"),
                technicianToken, "mysql-record-0003", Map.of());
        assertThat(longText.statusCode()).isEqualTo(200);
        Map<String, Object> longRecord = map(json(longText).get("repair_record"));
        assertThat(longRecord.get("cause")).isEqualTo(longCause);
        assertThat(longRecord.get("test_result")).isEqualTo(longTestResult);
        Map<String, Object> longAudit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'work_order.repair_record_saved' "
                        + "and object_id = ? order by id desc limit 1", workOrderId);
        Map<String, Object> longAfter = parseJson(longAudit.get("after"));
        String auditCause = (String) longAfter.get("cause");
        String auditTestResult = (String) longAfter.get("test_result");
        assertThat(auditCause.codePointCount(0, auditCause.length())).isEqualTo(500);
        assertThat(auditCause).isEqualTo("😀".repeat(500));
        assertThat(auditTestResult.codePointCount(0, auditTestResult.length())).isEqualTo(500);
        assertThat(auditTestResult).isEqualTo("测".repeat(500));
        assertThat(longAfter.get("measures")).isEqualTo("更换部件");
        assertThat(longAfter.get("truncated_fields")).isEqualTo(List.of("cause", "test_result"));
        Map<String, Object> storedLongRow = jdbcTemplate.queryForMap(
                "select cause, test_result from repair_record where id = ?", recordId);
        assertThat(storedLongRow.get("cause")).isEqualTo(longCause);
        assertThat(storedLongRow.get("test_result")).isEqualTo(longTestResult);
    }

    @Test
    void reworkStartAndValidationPermitGatesInMysql() throws Exception {
        long operatorId = userId("operator1");
        long technicianId = userId("technician1");
        long otherTechnicianId = userId("technician2");
        long supervisorId = userId("supervisor1");
        long storekeeperId = userId("storekeeper1");
        String operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        String technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        String otherTechnicianToken = token(otherTechnicianId, "technician2", Role.TECHNICIAN, "workshop_1");
        String supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        String storekeeperToken = token(storekeeperId, "storekeeper1", Role.STOREKEEPER, null);

        long firstOrderId = prepareAcceptedReleasedOrder(operatorToken, supervisorToken, technicianToken,
                technicianId, "CP-01-001", "overheat", "首次维修", false);
        String firstStartPath = "/api/work-orders/" + firstOrderId + "/start";
        HttpResponse<String> firstStart = postJson(firstStartPath, startBody(2), technicianToken,
                "mysql-rework-setup-0001", Map.of());
        assertThat(firstStart.statusCode()).isEqualTo(200);
        long firstCycleId = ((Number) map(json(firstStart).get("repair_cycle")).get("id")).longValue();

        clock.setInstant(T1);
        Instant submitAt = T0.plus(Duration.ofMinutes(2));
        jdbcTemplate.update("update repair_cycle set ended_at = ? where id = ?",
                LocalDateTime.ofInstant(T1, ZoneOffset.UTC), firstCycleId);
        jdbcTemplate.update("update work_order set status = 'returned', submit_acceptance_at = ?, "
                        + "first_submitted_at = ?, accepted_acceptance_at = ? where id = ?",
                LocalDateTime.ofInstant(submitAt, ZoneOffset.UTC),
                LocalDateTime.ofInstant(submitAt, ZoneOffset.UTC),
                LocalDateTime.ofInstant(T1, ZoneOffset.UTC), firstOrderId);
        insertResetHoldPermit(firstOrderId, 3, T1, operatorId);

        List<Map<String, Object>> historyBeforeFailures = jdbcTemplate.queryForList(
                "select * from work_order_status_history where work_order_id = ? order by id asc",
                firstOrderId);
        assertThat(historyBeforeFailures).hasSize(4);
        assertThat(countWhere("repair_cycle", "work_order_id = " + firstOrderId)).isEqualTo(1);
        assertThat(countWhere("safety_permit", "work_order_id = " + firstOrderId)).isEqualTo(3);
        assertThat(countWhere("audit_log",
                "action = 'work_order.started' and object_id = " + firstOrderId)).isEqualTo(1);

        HttpResponse<String> oldVersionStart = postJson(firstStartPath, startBody(2), technicianToken,
                "mysql-rework-old-0001", Map.of());
        assertThat(oldVersionStart.statusCode()).isEqualTo(409);
        assertThat(json(oldVersionStart).get("code")).isEqualTo("PERMIT_VERSION_CONFLICT");
        assertReturnedOrderUnchanged(firstOrderId, historyBeforeFailures, submitAt, T1);
        assertStartRejectedAudit(latestStartRejectedAudit(firstOrderId),
                "returned", "PERMIT_VERSION_CONFLICT", 2, 3, "HOLD");

        HttpResponse<String> reworkHoldStart = postJson(firstStartPath, startBody(3), technicianToken,
                "mysql-rework-hold-0001", Map.of());
        assertThat(reworkHoldStart.statusCode()).isEqualTo(409);
        assertThat(json(reworkHoldStart).get("code")).isEqualTo("SAFETY_PERMIT_NOT_RELEASED");
        assertReturnedOrderUnchanged(firstOrderId, historyBeforeFailures, submitAt, T1);
        assertStartRejectedAudit(latestStartRejectedAudit(firstOrderId),
                "returned", "SAFETY_PERMIT_NOT_RELEASED", 3, 3, "HOLD");
        assertThat(countWhere("audit_log",
                "action = 'work_order.started' and object_id = " + firstOrderId)).isEqualTo(1);
        assertThat(countStartRejected(firstOrderId)).isEqualTo(2);

        clock.setInstant(T2);
        HttpResponse<String> resetConfirm = postJson(
                "/api/work-orders/" + firstOrderId + "/safety-confirmations",
                fullConfirmBody(3, fullSatisfiedChecks()), technicianToken,
                "mysql-rework-confirm-0001", Map.of());
        assertThat(resetConfirm.statusCode()).isEqualTo(200);
        Map<String, Object> resetPermit4 = map(json(resetConfirm).get("permit"));
        assertThat(resetPermit4.get("version")).isEqualTo(4);
        assertThat(resetPermit4.get("result")).isEqualTo("APPROVAL_REQUIRED");
        HttpResponse<String> resetReview = postJson(
                "/api/work-orders/" + firstOrderId + "/safety-permits/review",
                reviewBody(4, List.of(
                        decision("shutdown_window", "approve", null),
                        decision("emergency_work_escalation", "approve", null))),
                supervisorToken, "mysql-rework-review-0001", Map.of());
        assertThat(resetReview.statusCode()).isEqualTo(200);
        Map<String, Object> resetPermit5 = map(json(resetReview).get("permit"));
        assertThat(resetPermit5.get("version")).isEqualTo(5);
        assertThat(resetPermit5.get("result")).isEqualTo("RELEASE");

        HttpResponse<String> reworkStart = postJson(firstStartPath, startBody(5), technicianToken,
                "mysql-rework-start-0001", Map.of("X-Trace-Id", "trace-mysql-rework-0001"));
        assertThat(reworkStart.statusCode()).isEqualTo(200);
        Map<String, Object> reworkCycle = map(json(reworkStart).get("repair_cycle"));
        assertThat(((Number) reworkCycle.get("cycle_no")).intValue()).isEqualTo(2);
        assertThat(reworkCycle.get("is_rework")).isEqualTo(true);
        assertThat(reworkCycle.get("started_at")).isEqualTo("2026-12-17T01:10:00Z");
        assertThat(((Number) reworkCycle.get("pause_seconds")).longValue()).isZero();
        assertThat(reworkCycle.get("ended_at")).isNull();

        List<Map<String, Object>> reworkCycles = jdbcTemplate.queryForList(
                "select * from repair_cycle where work_order_id = ? order by cycle_no asc", firstOrderId);
        assertThat(reworkCycles).hasSize(2);
        assertThat(reworkCycles.get(0).get("cycle_no")).isEqualTo(1);
        assertThat(timestamp(reworkCycles.get(0).get("ended_at"))).isEqualTo(T1);
        Map<String, Object> cycle2Row = reworkCycles.get(1);
        assertThat(cycle2Row.get("cycle_no")).isEqualTo(2);
        assertThat(flag(cycle2Row.get("is_rework"))).isTrue();
        assertThat(timestamp(cycle2Row.get("started_at"))).isEqualTo(T2);
        assertThat(timestamp(cycle2Row.get("started_at")))
                .isAfter(timestamp(reworkCycles.get(0).get("ended_at")));
        assertThat(cycle2Row.get("ended_at")).isNull();
        assertThat(((Number) cycle2Row.get("pause_seconds")).longValue()).isZero();
        Map<String, Object> reworkOrderRow = jdbcTemplate.queryForMap(
                "select * from work_order where id = ?", firstOrderId);
        assertThat(timestamp(reworkOrderRow.get("start_repair_at"))).isEqualTo(T2);
        assertThat(timestamp(reworkOrderRow.get("submit_acceptance_at"))).isEqualTo(submitAt);
        assertThat(timestamp(reworkOrderRow.get("first_submitted_at"))).isEqualTo(submitAt);
        assertThat(timestamp(reworkOrderRow.get("accepted_acceptance_at"))).isEqualTo(T1);
        Map<String, Object> reworkAudit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'work_order.started' and object_id = ? "
                        + "order by id desc limit 1", firstOrderId);
        assertThat(parseJson(reworkAudit.get("before"))).containsEntry("status", "returned");
        Map<String, Object> reworkAfter = parseJson(reworkAudit.get("after"));
        assertThat(reworkAfter.get("cycle_no")).isEqualTo(2);
        assertThat(reworkAfter.get("is_rework")).isEqualTo(true);
        assertThat(reworkAfter.get("permit_version")).isEqualTo(5);
        assertThat(reworkAfter.get("start_repair_at")).isEqualTo("2026-12-17T01:10:00Z");
        List<Map<String, Object>> reworkHistory = jdbcTemplate.queryForList(
                "select * from work_order_status_history where work_order_id = ? order by id asc",
                firstOrderId);
        assertThat(reworkHistory).hasSize(5);
        assertThat(timestamp(reworkHistory.get(3).get("left_at"))).isEqualTo(T2);
        Map<String, Object> lastReworkHistory = reworkHistory.getLast();
        assertThat(lastReworkHistory.get("from_status")).isEqualTo("returned");
        assertThat(lastReworkHistory.get("to_status")).isEqualTo("in_progress");
        assertThat(lastReworkHistory.get("left_at")).isNull();

        long noPermitOrderId = prepareAcceptedOrder(operatorToken, supervisorToken, technicianToken,
                technicianId, "CP-01-003", "overheat", "无许可");
        String noPermitStart = "/api/work-orders/" + noPermitOrderId + "/start";
        HttpResponse<String> zeroExpected = postJson(noPermitStart, startBody(0), technicianToken,
                "mysql-gate-0001", Map.of());
        assertThat(zeroExpected.statusCode()).isEqualTo(409);
        assertThat(json(zeroExpected).get("code")).isEqualTo("SAFETY_PERMIT_NOT_RELEASED");
        HttpResponse<String> oneExpected = postJson(noPermitStart, startBody(1), technicianToken,
                "mysql-gate-0002", Map.of());
        assertThat(oneExpected.statusCode()).isEqualTo(409);
        assertThat(json(oneExpected).get("code")).isEqualTo("PERMIT_VERSION_CONFLICT");
        assertThat(jdbcTemplate.queryForObject(
                "select status from work_order where id = ?", String.class, noPermitOrderId))
                .isEqualTo("accepted");
        assertThat(countWhere("repair_cycle", "work_order_id = " + noPermitOrderId)).isZero();
        assertThat(countWhere("work_order_status_history", "work_order_id = " + noPermitOrderId))
                .isEqualTo(3);
        assertAcceptedHistoryUnchanged(noPermitOrderId);
        List<Map<String, Object>> noPermitRejected = startRejectedAudits(noPermitOrderId);
        assertThat(noPermitRejected).hasSize(2);
        assertStartRejectedAudit(noPermitRejected.get(0), "accepted",
                "SAFETY_PERMIT_NOT_RELEASED", 0, 0, null);
        assertStartRejectedAudit(noPermitRejected.get(1), "accepted",
                "PERMIT_VERSION_CONFLICT", 1, 0, null);

        long cHoldOrderId = prepareAcceptedOrder(operatorToken, supervisorToken, technicianToken,
                technicianId, "CP-01-002", "overheat", "C 类阻断");
        String cHoldConfirm = "/api/work-orders/" + cHoldOrderId + "/safety-confirmations";
        assertThat(postJson(cHoldConfirm, cConfirmBody(0, false, "未挂牌"), technicianToken,
                "mysql-gate-0003", Map.of()).statusCode()).isEqualTo(200);
        HttpResponse<String> holdStart = postJson("/api/work-orders/" + cHoldOrderId + "/start",
                startBody(1), technicianToken, "mysql-gate-0004", Map.of());
        assertThat(holdStart.statusCode()).isEqualTo(409);
        assertThat(json(holdStart).get("code")).isEqualTo("SAFETY_PERMIT_NOT_RELEASED");
        assertThat(jdbcTemplate.queryForObject(
                "select status from work_order where id = ?", String.class, cHoldOrderId))
                .isEqualTo("accepted");
        assertThat(countWhere("repair_cycle", "work_order_id = " + cHoldOrderId)).isZero();
        assertThat(countWhere("work_order_status_history", "work_order_id = " + cHoldOrderId))
                .isEqualTo(3);
        assertAcceptedHistoryUnchanged(cHoldOrderId);
        List<Map<String, Object>> holdRejected = startRejectedAudits(cHoldOrderId);
        assertThat(holdRejected).hasSize(1);
        assertStartRejectedAudit(holdRejected.getFirst(), "accepted",
                "SAFETY_PERMIT_NOT_RELEASED", 1, 1, "HOLD");

        long cFlowOrderId = prepareAcceptedOrder(operatorToken, supervisorToken, technicianToken,
                technicianId, "CP-01-002", "noise", "C 类流转");
        String cFlowConfirm = "/api/work-orders/" + cFlowOrderId + "/safety-confirmations";
        String cFlowStart = "/api/work-orders/" + cFlowOrderId + "/start";
        assertThat(postJson(cFlowConfirm, cConfirmBody(0, true, "已挂牌"), technicianToken,
                "mysql-gate-0005", Map.of()).statusCode()).isEqualTo(200);
        assertThat(postJson(cFlowConfirm, cConfirmBody(1, false, "重新未挂牌"), technicianToken,
                "mysql-gate-0006", Map.of()).statusCode()).isEqualTo(200);
        HttpResponse<String> cMismatch = postJson(cFlowStart, startBody(1), technicianToken,
                "mysql-gate-0007", Map.of());
        assertThat(cMismatch.statusCode()).isEqualTo(409);
        assertThat(json(cMismatch).get("code")).isEqualTo("PERMIT_VERSION_CONFLICT");
        HttpResponse<String> cNotReleased = postJson(cFlowStart, startBody(2), technicianToken,
                "mysql-gate-0008", Map.of());
        assertThat(cNotReleased.statusCode()).isEqualTo(409);
        assertThat(json(cNotReleased).get("code")).isEqualTo("SAFETY_PERMIT_NOT_RELEASED");
        assertThat(jdbcTemplate.queryForObject(
                "select status from work_order where id = ?", String.class, cFlowOrderId))
                .isEqualTo("accepted");
        assertThat(countWhere("repair_cycle", "work_order_id = " + cFlowOrderId)).isZero();
        assertThat(countWhere("work_order_status_history", "work_order_id = " + cFlowOrderId))
                .isEqualTo(3);
        assertAcceptedHistoryUnchanged(cFlowOrderId);
        List<Map<String, Object>> cFlowRejected = startRejectedAudits(cFlowOrderId);
        assertThat(cFlowRejected).hasSize(2);
        assertStartRejectedAudit(cFlowRejected.get(0), "accepted",
                "PERMIT_VERSION_CONFLICT", 1, 2, "HOLD");
        assertStartRejectedAudit(cFlowRejected.get(1), "accepted",
                "SAFETY_PERMIT_NOT_RELEASED", 2, 2, "HOLD");
        assertThat(postJson(cFlowConfirm, cConfirmBody(2, true, "再次挂牌"), technicianToken,
                "mysql-gate-0009", Map.of()).statusCode()).isEqualTo(200);
        HttpResponse<String> cStarted = postJson(cFlowStart, startBody(3), technicianToken,
                "mysql-gate-0010", Map.of());
        assertThat(cStarted.statusCode()).isEqualTo(200);
        assertThat(jdbcTemplate.queryForObject(
                "select status from equipment where id = ?", String.class, equipmentId("CP-01-002")))
                .isEqualTo("running");
        assertThat(startRejectedAudits(cFlowOrderId)).hasSize(2);

        long approvalOrderId = prepareAcceptedOrder(operatorToken, supervisorToken, technicianToken,
                technicianId, "CP-01-003", "vibration", "审批拒绝");
        String approvalConfirm = "/api/work-orders/" + approvalOrderId + "/safety-confirmations";
        String approvalReview = "/api/work-orders/" + approvalOrderId + "/safety-permits/review";
        assertThat(postJson(approvalConfirm, fullConfirmBody(0, fullSatisfiedChecks()), technicianToken,
                "mysql-gate-0011", Map.of()).statusCode()).isEqualTo(200);
        assertThat(postJson(approvalReview, reviewBody(1, List.of(
                        decision("shutdown_window", "reject", "不同意停机"),
                        decision("emergency_work_escalation", "approve", null))),
                supervisorToken, "mysql-gate-0012", Map.of()).statusCode()).isEqualTo(200);
        HttpResponse<String> approvalStart = postJson(
                "/api/work-orders/" + approvalOrderId + "/start", startBody(2), technicianToken,
                "mysql-gate-0013", Map.of());
        assertThat(approvalStart.statusCode()).isEqualTo(409);
        assertThat(json(approvalStart).get("code")).isEqualTo("SAFETY_PERMIT_NOT_RELEASED");
        assertThat(jdbcTemplate.queryForObject(
                "select status from work_order where id = ?", String.class, approvalOrderId))
                .isEqualTo("accepted");
        assertThat(countWhere("repair_cycle", "work_order_id = " + approvalOrderId)).isZero();
        assertThat(countWhere("work_order_status_history", "work_order_id = " + approvalOrderId))
                .isEqualTo(3);
        assertAcceptedHistoryUnchanged(approvalOrderId);
        List<Map<String, Object>> approvalRejected = startRejectedAudits(approvalOrderId);
        assertThat(approvalRejected).hasSize(1);
        assertStartRejectedAudit(approvalRejected.getFirst(), "accepted",
                "SAFETY_PERMIT_NOT_RELEASED", 2, 2, "APPROVAL_REQUIRED");

        long acceptedForOther = prepareAcceptedOrder(operatorToken, supervisorToken, technicianToken,
                technicianId, "CP-01-003", "noise", "其他维修工");
        String acceptedForOtherStart = "/api/work-orders/" + acceptedForOther + "/start";
        assertThat(postJson(acceptedForOtherStart, startBody(1), null, "mysql-auth-0001", Map.of())
                .statusCode()).isEqualTo(401);
        for (String nonTechnician : List.of(operatorToken, supervisorToken, storekeeperToken)) {
            HttpResponse<String> forbidden = postJson(acceptedForOtherStart, startBody(1),
                    nonTechnician, "mysql-auth-0002", Map.of());
            assertThat(forbidden.statusCode()).isEqualTo(403);
        }
        HttpResponse<String> otherTechnicianStart = postJson(acceptedForOtherStart, startBody(1),
                otherTechnicianToken, "mysql-auth-0003", Map.of());
        assertThat(otherTechnicianStart.statusCode()).isEqualTo(404);
        assertThat(json(otherTechnicianStart).get("code")).isEqualTo("NOT_FOUND");
        HttpResponse<String> missingStartKey = postJson(acceptedForOtherStart, startBody(1),
                technicianToken, null, Map.of());
        assertThat(missingStartKey.statusCode()).isEqualTo(400);
        assertThat(json(missingStartKey).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        for (String invalidBody : List.of("{}", "{\"expected_permit_version\":-1}",
                "{\"expected_permit_version\":2,\"extra\":true}", "{")) {
            HttpResponse<String> invalid = postJson(acceptedForOtherStart, invalidBody,
                    technicianToken, "mysql-invalid-start-0001", Map.of());
            assertThat(invalid.statusCode()).as(invalidBody).isEqualTo(400);
            assertThat(json(invalid).get("code")).as(invalidBody).isEqualTo("VALIDATION_ERROR");
        }
        HttpResponse<String> zeroOrder = postJson("/api/work-orders/0/start", startBody(1),
                technicianToken, "mysql-zero-0001", Map.of());
        assertThat(zeroOrder.statusCode()).isEqualTo(400);
        HttpResponse<String> missingOrder = postJson("/api/work-orders/99999/start", startBody(1),
                technicianToken, "mysql-missing-0001", Map.of());
        assertThat(missingOrder.statusCode()).isEqualTo(404);
        assertThat(countStartRejected(acceptedForOther)).isZero();

        long assignedOrderId = createManualOrder(supervisorToken, "CP-02-001", "overheat", "已派单");
        dispatchOrder(supervisorToken, assignedOrderId, technicianId);
        HttpResponse<String> assignedStart = postJson(
                "/api/work-orders/" + assignedOrderId + "/start", startBody(0), technicianToken,
                "mysql-state-0001", Map.of());
        assertThat(assignedStart.statusCode()).isEqualTo(409);
        assertThat(json(assignedStart).get("code")).isEqualTo("INVALID_TRANSITION");
        List<Map<String, Object>> rejected = jdbcTemplate.queryForList(
                "select * from audit_log where action = 'work_order.transition_rejected' "
                        + "and object_id = ?", assignedOrderId);
        assertThat(rejected).hasSize(1);
        assertThat(parseJson(rejected.getFirst().get("before")).get("status")).isEqualTo("assigned");
        assertThat(parseJson(rejected.getFirst().get("after")).get("attempted_action")).isEqualTo("start");
        assertThat(countWhere("repair_cycle", "work_order_id = " + assignedOrderId)).isZero();
        assertThat(countStartRejected(assignedOrderId)).isZero();

        String reworkRecordPath = "/api/work-orders/" + firstOrderId + "/repair-record";
        HttpResponse<String> recordUnauth = putJson(reworkRecordPath,
                repairRecordBody("原因", "措施", "结果", "1.00"), null, "mysql-rec-auth-0001", Map.of());
        assertThat(recordUnauth.statusCode()).isEqualTo(401);
        for (String nonTechnician : List.of(operatorToken, supervisorToken, storekeeperToken)) {
            HttpResponse<String> forbidden = putJson(reworkRecordPath,
                    repairRecordBody("原因", "措施", "结果", "1.00"), nonTechnician,
                    "mysql-rec-auth-0002", Map.of());
            assertThat(forbidden.statusCode()).isEqualTo(403);
        }
        HttpResponse<String> recordOtherTech = putJson(reworkRecordPath,
                repairRecordBody("原因", "措施", "结果", "1.00"), otherTechnicianToken,
                "mysql-rec-auth-0003", Map.of());
        assertThat(recordOtherTech.statusCode()).isEqualTo(404);
        HttpResponse<String> recordMissingKey = putJson(reworkRecordPath,
                repairRecordBody("原因", "措施", "结果", "1.00"), technicianToken, null, Map.of());
        assertThat(recordMissingKey.statusCode()).isEqualTo(400);
        assertThat(json(recordMissingKey).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");

        long acceptedOrderId = prepareAcceptedOrder(supervisorToken, supervisorToken, technicianToken,
                technicianId, "CP-02-001", "noise", "未开工");
        HttpResponse<String> recordWrongState = putJson(
                "/api/work-orders/" + acceptedOrderId + "/repair-record",
                repairRecordBody("原因", "措施", "结果", "1.00"), technicianToken,
                "mysql-rec-state-0001", Map.of());
        assertThat(recordWrongState.statusCode()).isEqualTo(409);
        assertThat(json(recordWrongState).get("code")).isEqualTo("INVALID_TRANSITION");
        List<Map<String, Object>> recordRejected = jdbcTemplate.queryForList(
                "select * from audit_log where action = 'work_order.transition_rejected' "
                        + "and object_id = ?", acceptedOrderId);
        assertThat(recordRejected).hasSize(1);
        assertThat(parseJson(recordRejected.getFirst().get("after")).get("attempted_action"))
                .isEqualTo("repair_record");

        List<String> invalidRecordBodies = List.of(
                "{}",
                repairRecordBody("", "措施", "结果", "1.00"),
                "{\"cause\":\"原因\",\"measures\":\"措施\",\"test_result\":\"结果\"}",
                repairRecordBody("原因", "措施", "结果", "-1.00"),
                repairRecordBody("原因", "措施", "结果", "1.234"),
                repairRecordBody("原因", "措施", "结果", "10000.00"),
                "{\"cause\":\"原因\",\"measures\":\"措施\",\"test_result\":\"结果\",\"labor_hours\":1.5}",
                "{\"cause\":\"原因\",\"measures\":\"措施\",\"test_result\":\"结果\",\"labor_hours\":\"1.50\",\"extra\":1}");
        for (String invalidBody : invalidRecordBodies) {
            HttpResponse<String> invalid = putJson(reworkRecordPath, invalidBody, technicianToken,
                    "mysql-rec-invalid-0001", Map.of());
            assertThat(invalid.statusCode()).as(invalidBody).isEqualTo(400);
            assertThat(json(invalid).get("code")).as(invalidBody).isEqualTo("VALIDATION_ERROR");
        }
        assertThat(countWhere("repair_record", "work_order_id = " + firstOrderId)).isZero();

        HttpResponse<String> failedRetry = putJson(reworkRecordPath,
                repairRecordBody("重试原因", "重试措施", "重试结果", "-1"), technicianToken,
                "mysql-rec-retry-0001", Map.of());
        assertThat(failedRetry.statusCode()).isEqualTo(400);
        assertThat(countWhere("idempotency_record", "idempotency_key = 'mysql-rec-retry-0001'")).isZero();
        HttpResponse<String> retried = putJson(reworkRecordPath,
                repairRecordBody("返工原因", "返工措施", "返工结果", "1.00"), technicianToken,
                "mysql-rec-retry-0001", Map.of());
        assertThat(retried.statusCode()).isEqualTo(200);
        long cycle2Id = ((Number) cycle2Row.get("id")).longValue();
        Map<String, Object> savedReworkRecord = jdbcTemplate.queryForMap(
                "select * from repair_record where repair_cycle_id = ?", cycle2Id);
        assertThat(((Number) savedReworkRecord.get("work_order_id")).longValue()).isEqualTo(firstOrderId);
    }

    @Test
    void permitChangeAndStartConcurrencyFollowsC13InMysql() throws Exception {
        long operatorId = userId("operator1");
        long technicianId = userId("technician1");
        long supervisorId = userId("supervisor1");
        String operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        String technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        String supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        long workOrderId = prepareAcceptedReleasedOrder(operatorToken, supervisorToken, technicianToken,
                technicianId, "CP-01-001", "overheat", "并发开工", false);
        String startPath = "/api/work-orders/" + workOrderId + "/start";
        String confirmPath = "/api/work-orders/" + workOrderId + "/safety-confirmations";
        String startBody = startBody(2);
        String confirmBody = fullConfirmBody(2, fullSatisfiedChecks());

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Callable<HttpResponse<String>> startTask = () -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return postJson(startPath, startBody, technicianToken, "mysql-c13-start-0001", Map.of());
            };
            Callable<HttpResponse<String>> confirmTask = () -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return postJson(confirmPath, confirmBody, technicianToken, "mysql-c13-confirm-0001", Map.of());
            };
            Future<HttpResponse<String>> startFuture = pool.submit(startTask);
            Future<HttpResponse<String>> confirmFuture = pool.submit(confirmTask);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            HttpResponse<String> startResponse = startFuture.get(30, TimeUnit.SECONDS);
            HttpResponse<String> confirmResponse = confirmFuture.get(30, TimeUnit.SECONDS);

            String status = jdbcTemplate.queryForObject(
                    "select status from work_order where id = ?", String.class, workOrderId);
            Map<String, Object> latestPermit = jdbcTemplate.queryForMap(
                    "select version, result from safety_permit where work_order_id = ? "
                            + "order by version desc limit 1", workOrderId);
            if ("in_progress".equals(status)) {
                assertThat(startResponse.statusCode()).isEqualTo(200);
                assertThat(confirmResponse.statusCode()).isEqualTo(409);
                assertThat(json(confirmResponse).get("code")).isEqualTo("INVALID_TRANSITION");
                assertThat(((Number) latestPermit.get("version")).intValue()).isEqualTo(2);
                assertThat(latestPermit.get("result")).isEqualTo("RELEASE");
                assertThat(countWhere("repair_cycle", "work_order_id = " + workOrderId)).isEqualTo(1);
                assertThat(countWhere("audit_log",
                        "action = 'work_order.started' and object_id = " + workOrderId)).isEqualTo(1);
                assertThat(countWhere("audit_log",
                        "action = 'work_order.safety_confirmed' and object_id = " + workOrderId)).isEqualTo(1);
            } else {
                assertThat(status).isEqualTo("accepted");
                assertThat(confirmResponse.statusCode()).isEqualTo(200);
                assertThat(startResponse.statusCode()).isEqualTo(409);
                assertThat(json(startResponse).get("code")).isEqualTo("PERMIT_VERSION_CONFLICT");
                assertThat(((Number) latestPermit.get("version")).intValue()).isEqualTo(3);
                assertThat(latestPermit.get("result")).isEqualTo("APPROVAL_REQUIRED");
                assertThat(countWhere("repair_cycle", "work_order_id = " + workOrderId)).isZero();
                assertThat(countWhere("audit_log",
                        "action = 'work_order.started' and object_id = " + workOrderId)).isZero();
                assertThat(countWhere("audit_log",
                        "action = 'work_order.safety_confirmed' and object_id = " + workOrderId)).isEqualTo(2);
            }
            assertThat(countWhere("repair_cycle", "work_order_id = " + workOrderId)).isLessThanOrEqualTo(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void maintenanceOnlyForActiveDowntimeLinkedToCurrentWorkOrderInMysql() throws Exception {
        long operatorId = userId("operator1");
        long technicianId = userId("technician1");
        long supervisorId = userId("supervisor1");
        String operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        String technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        String supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        long equipmentId = equipmentId("CP-01-001");

        long nonDowntimeOrderId = createManualOrder(operatorToken, "CP-01-001", "noise", "不停机工单", false);
        long downtimeOrderId = createManualOrder(operatorToken, "CP-01-001", "overheat", "停机工单", true);
        List<Map<String, Object>> links = jdbcTemplate.queryForList(
                "select dwo.work_order_id, dwo.relation_type from downtime_work_order dwo "
                        + "join downtime d on d.id = dwo.downtime_id "
                        + "where d.equipment_id = ? and d.status = 'active' order by dwo.id asc", equipmentId);
        assertThat(links).hasSize(1);
        assertThat(((Number) links.getFirst().get("work_order_id")).longValue()).isEqualTo(downtimeOrderId);
        assertThat(links.getFirst().get("relation_type")).isEqualTo("primary");
        assertThat(jdbcTemplate.queryForObject(
                "select status from equipment where id = ?", String.class, equipmentId)).isEqualTo("down");

        dispatchOrder(supervisorToken, nonDowntimeOrderId, technicianId);
        acceptOrder(technicianToken, nonDowntimeOrderId);
        confirmAndReleaseOrder(supervisorToken, technicianToken, nonDowntimeOrderId);
        HttpResponse<String> nonDowntimeStart = postJson(
                "/api/work-orders/" + nonDowntimeOrderId + "/start", startBody(2),
                technicianToken, "mysql-maintenance-0001", Map.of());
        assertThat(nonDowntimeStart.statusCode()).isEqualTo(200);
        assertThat(jdbcTemplate.queryForObject(
                "select status from equipment where id = ?", String.class, equipmentId)).isEqualTo("down");
        assertThat(countWhere("repair_cycle", "work_order_id = " + nonDowntimeOrderId)).isEqualTo(1);

        dispatchOrder(supervisorToken, downtimeOrderId, technicianId);
        acceptOrder(technicianToken, downtimeOrderId);
        confirmAndReleaseOrder(supervisorToken, technicianToken, downtimeOrderId);
        HttpResponse<String> downtimeStart = postJson(
                "/api/work-orders/" + downtimeOrderId + "/start", startBody(2),
                technicianToken, "mysql-maintenance-0002", Map.of());
        assertThat(downtimeStart.statusCode()).isEqualTo(200);
        assertThat(jdbcTemplate.queryForObject(
                "select status from equipment where id = ?", String.class, equipmentId))
                .isEqualTo("maintenance");
        assertThat(countWhere("repair_cycle", "work_order_id = " + downtimeOrderId)).isEqualTo(1);
    }

    @Test
    void pauseReplenishReserveIssueContinuePersistsMysqlRowsInMysql() throws Exception {
        long operatorId = userId("operator1");
        long technicianId = userId("technician1");
        long supervisorId = userId("supervisor1");
        long storekeeperId = userId("storekeeper1");
        String operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        String technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        String supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        String storekeeperToken = token(storekeeperId, "storekeeper1", Role.STOREKEEPER, null);
        long partId = sparePartId("SP-FILTER-001");
        long equipmentId = equipmentId("CP-01-002");
        long workOrderId = createManualOrder(operatorToken, "CP-01-002", "noise", "已接单缺备件", true);

        dispatchOrder(supervisorToken, workOrderId, technicianId);
        acceptOrder(technicianToken, workOrderId);
        HttpResponse<String> confirm = postJson(
                "/api/work-orders/" + workOrderId + "/safety-confirmations",
                cConfirmBody(0, true, "已挂牌"), technicianToken, "mysql-pause-confirm-0001", Map.of());
        assertThat(confirm.statusCode()).isEqualTo(200);
        assertThat(map(json(confirm).get("permit")).get("result")).isEqualTo("RELEASE");
        assertThat(jdbcTemplate.queryForObject(
                "select status from equipment where id = ?", String.class, equipmentId)).isEqualTo("down");
        assertThat(jdbcTemplate.queryForObject(
                "select status from downtime where equipment_id = ? and status = 'active'",
                String.class, equipmentId)).isEqualTo("active");

        HttpResponse<String> insufficient = postJson("/api/work-orders/" + workOrderId + "/reservations",
                reserveBody(partId, "1.00"), technicianToken, "mysql-pause-reserve-0001", Map.of());
        assertThat(insufficient.statusCode()).isEqualTo(409);
        assertThat(json(insufficient).get("code")).isEqualTo("INSUFFICIENT_STOCK");
        assertThat(countWhere("spare_part_reservation", "work_order_id = " + workOrderId)).isZero();

        String pausePath = "/api/work-orders/" + workOrderId + "/pause";
        String pauseBody = "{\"reason\":\"waiting_parts\",\"note\":\"缺滤芯\"}";
        HttpResponse<String> missingPauseKey = postJson(pausePath, pauseBody, technicianToken, null, Map.of());
        assertThat(missingPauseKey.statusCode()).isEqualTo(400);
        assertThat(json(missingPauseKey).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        for (String invalidBody : List.of("{}", "{\"reason\":\"other\"}",
                "{\"reason\":\"waiting_parts\",\"note\":123}",
                "{\"reason\":\"waiting_parts\",\"note\":\"" + "中".repeat(201) + "\"}",
                "{\"reason\":\"waiting_parts\",\"extra\":1}")) {
            HttpResponse<String> invalid = postJson(pausePath, invalidBody, technicianToken,
                    "mysql-pause-invalid-0001", Map.of());
            assertThat(invalid.statusCode()).as(invalidBody).isEqualTo(400);
            assertThat(json(invalid).get("code")).as(invalidBody).isEqualTo("VALIDATION_ERROR");
        }
        assertThat(countWhere("work_order_pause", "work_order_id = " + workOrderId)).isZero();
        assertThat(countWhere("audit_log",
                "action = 'work_order.paused' and object_id = " + workOrderId)).isZero();

        HttpResponse<String> paused = postJson(pausePath, pauseBody, technicianToken,
                "mysql-pause-0001", Map.of("X-Trace-Id", "trace-mysql-pause-0001"));
        assertThat(paused.statusCode()).isEqualTo(200);
        Map<String, Object> pausedBody = json(paused);
        assertThat(pausedBody.keySet()).containsExactlyInAnyOrder(
                "work_order_id", "order_no", "status", "updated_at", "pause_id");
        assertThat(((Number) pausedBody.get("work_order_id")).longValue()).isEqualTo(workOrderId);
        assertThat(pausedBody.get("status")).isEqualTo("paused");
        assertThat(pausedBody.get("updated_at")).isEqualTo("2026-12-17T01:00:00Z");
        long pauseId = ((Number) pausedBody.get("pause_id")).longValue();

        Map<String, Object> orderAfterPause = jdbcTemplate.queryForMap(
                "select * from work_order where id = ?", workOrderId);
        assertThat(orderAfterPause.get("status")).isEqualTo("paused");
        assertThat(orderAfterPause.get("paused_from_status")).isEqualTo("accepted");
        assertThat(orderAfterPause.get("pause_reason")).isEqualTo("waiting_parts");
        assertThat(orderAfterPause.get("pause_note")).isEqualTo("缺滤芯");
        assertThat(timestamp(orderAfterPause.get("pause_started_at"))).isEqualTo(T0);
        assertThat(orderAfterPause.get("pause_ended_at")).isNull();
        assertThat(orderAfterPause.get("start_repair_at")).isNull();
        assertThat(timestamp(orderAfterPause.get("accepted_at"))).isEqualTo(T0);
        assertThat(timestamp(orderAfterPause.get("updated_at"))).isEqualTo(T0);
        Map<String, Object> pauseRow = jdbcTemplate.queryForMap(
                "select * from work_order_pause where id = ?", pauseId);
        assertThat(((Number) pauseRow.get("work_order_id")).longValue()).isEqualTo(workOrderId);
        assertThat(pauseRow.get("paused_from_status")).isEqualTo("accepted");
        assertThat(pauseRow.get("reason")).isEqualTo("waiting_parts");
        assertThat(pauseRow.get("note")).isEqualTo("缺滤芯");
        assertThat(timestamp(pauseRow.get("started_at"))).isEqualTo(T0);
        assertThat(pauseRow.get("ended_at")).isNull();
        assertThat(pauseRow.get("duration_seconds")).isNull();
        assertThat(timestamp(pauseRow.get("created_at"))).isEqualTo(T0);

        List<Map<String, Object>> historyAfterPause = jdbcTemplate.queryForList(
                "select * from work_order_status_history where work_order_id = ? order by id asc",
                workOrderId);
        assertThat(historyAfterPause).hasSize(4);
        assertThat(historyAfterPause.stream().map(row -> row.get("to_status")).toList())
                .containsExactly("pending_dispatch", "assigned", "accepted", "paused");
        assertThat(timestamp(historyAfterPause.get(2).get("left_at"))).isEqualTo(T0);
        Map<String, Object> pausedHistory = historyAfterPause.get(3);
        assertThat(pausedHistory.get("from_status")).isEqualTo("accepted");
        assertThat(((Number) pausedHistory.get("operator_id")).longValue()).isEqualTo(technicianId);
        assertThat(timestamp(pausedHistory.get("entered_at"))).isEqualTo(T0);
        assertThat(pausedHistory.get("left_at")).isNull();

        Map<String, Object> pauseAudit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'work_order.paused' and object_id = ?",
                workOrderId);
        assertThat(((Number) pauseAudit.get("actor_id")).longValue()).isEqualTo(technicianId);
        assertThat(pauseAudit.get("actor_role")).isEqualTo("technician");
        assertThat(pauseAudit.get("object_type")).isEqualTo("work_order");
        assertThat(pauseAudit.get("trace_id")).isEqualTo("trace-mysql-pause-0001");
        assertThat(timestamp(pauseAudit.get("created_at"))).isEqualTo(T0);
        assertThat(parseJson(pauseAudit.get("before")))
                .containsEntry("status", "accepted").hasSize(1);
        Map<String, Object> pauseAfter = parseJson(pauseAudit.get("after"));
        assertThat(pauseAfter.keySet()).containsExactlyInAnyOrder(
                "status", "paused_from_status", "pause_reason", "pause_note",
                "pause_started_at", "pause_id");
        assertThat(pauseAfter.get("status")).isEqualTo("paused");
        assertThat(pauseAfter.get("paused_from_status")).isEqualTo("accepted");
        assertThat(pauseAfter.get("pause_reason")).isEqualTo("waiting_parts");
        assertThat(pauseAfter.get("pause_note")).isEqualTo("缺滤芯");
        assertThat(pauseAfter.get("pause_started_at")).isEqualTo("2026-12-17T01:00:00Z");
        assertThat(((Number) pauseAfter.get("pause_id")).longValue()).isEqualTo(pauseId);

        Map<String, Object> pauseIdempotency = jdbcTemplate.queryForMap(
                "select * from idempotency_record where actor_id = ? "
                        + "and endpoint = 'POST /api/work-orders/{id}/pause' "
                        + "and idempotency_key = 'mysql-pause-0001'", technicianId);
        assertThat(pauseIdempotency.get("state")).isEqualTo("completed");
        assertThat(pauseIdempotency.get("request_hash")).isEqualTo(
                HashService.requestHash("POST", pausePath, null, pauseBody));
        assertThat(((Number) pauseIdempotency.get("response_status")).intValue()).isEqualTo(200);
        HttpResponse<String> pauseReplay = postJson(pausePath,
                "{\"note\":\"缺滤芯\",\"reason\":\"waiting_parts\"}", technicianToken,
                "mysql-pause-0001", Map.of());
        assertThat(pauseReplay.statusCode()).isEqualTo(200);
        assertThat(pauseReplay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(pauseReplay)).isEqualTo(pausedBody);
        assertThat(countWhere("work_order_pause", "work_order_id = " + workOrderId)).isEqualTo(1);
        HttpResponse<String> pauseConflict = postJson(pausePath, "{\"reason\":\"waiting_parts\"}",
                technicianToken, "mysql-pause-0001", Map.of());
        assertThat(pauseConflict.statusCode()).isEqualTo(409);
        assertThat(json(pauseConflict).get("code")).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
        HttpResponse<String> secondPause = postJson(pausePath, pauseBody, technicianToken,
                "mysql-pause-0002", Map.of());
        assertThat(secondPause.statusCode()).isEqualTo(409);
        assertThat(json(secondPause).get("code")).isEqualTo("INVALID_TRANSITION");
        assertThat(countWhere("audit_log",
                "action = 'work_order.transition_rejected' and object_id = " + workOrderId)).isEqualTo(1);
        assertThat(countWhere("audit_log",
                "action = 'work_order.paused' and object_id = " + workOrderId)).isEqualTo(1);

        String continuePath = "/api/work-orders/" + workOrderId + "/continue-repair";
        HttpResponse<String> missingContinueKey = postJson(continuePath, startBody(1),
                technicianToken, null, Map.of());
        assertThat(missingContinueKey.statusCode()).isEqualTo(400);
        assertThat(json(missingContinueKey).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        for (String invalidBody : List.of("{}", "{\"expected_permit_version\":-1}",
                "{\"expected_permit_version\":2,\"extra\":true}")) {
            HttpResponse<String> invalid = postJson(continuePath, invalidBody, technicianToken,
                    "mysql-continue-invalid-0001", Map.of());
            assertThat(invalid.statusCode()).as(invalidBody).isEqualTo(400);
            assertThat(json(invalid).get("code")).as(invalidBody).isEqualTo("VALIDATION_ERROR");
        }
        HttpResponse<String> wrongVersion = postJson(continuePath, startBody(0), technicianToken,
                "mysql-continue-wrong-0001", Map.of());
        assertThat(wrongVersion.statusCode()).isEqualTo(409);
        assertThat(json(wrongVersion).get("code")).isEqualTo("PERMIT_VERSION_CONFLICT");
        HttpResponse<String> noIssue = postJson(continuePath, startBody(1), technicianToken,
                "mysql-continue-noissue-0001", Map.of());
        assertThat(noIssue.statusCode()).isEqualTo(409);
        assertThat(json(noIssue).get("code")).isEqualTo("CONTINUE_CONDITION_NOT_MET");
        assertThat(countWhere("repair_cycle", "work_order_id = " + workOrderId)).isZero();
        assertThat(countWhere("idempotency_record",
                "idempotency_key = 'mysql-continue-noissue-0001'")).isZero();

        clock.setInstant(T1);
        HttpResponse<String> received = postJson("/api/spare-parts/" + partId + "/receive",
                "{\"quantity\":\"2.00\",\"note\":\"补货\"}", storekeeperToken,
                "mysql-pause-receive-0001", Map.of());
        assertThat(received.statusCode()).isEqualTo(200);
        assertThat(jdbcTemplate.queryForObject(
                "select status from work_order where id = ?", String.class, workOrderId)).isEqualTo("paused");
        assertThat(jdbcTemplate.queryForObject(
                "select status from equipment where id = ?", String.class, equipmentId)).isEqualTo("down");
        HttpResponse<String> receiveNoIssue = postJson(continuePath, startBody(1), technicianToken,
                "mysql-continue-noissue-0002", Map.of());
        assertThat(receiveNoIssue.statusCode()).isEqualTo(409);
        assertThat(json(receiveNoIssue).get("code")).isEqualTo("CONTINUE_CONDITION_NOT_MET");

        HttpResponse<String> reserved = postJson("/api/work-orders/" + workOrderId + "/reservations",
                reserveBody(partId, "1.00"), technicianToken, "mysql-pause-reserve-0002", Map.of());
        assertThat(reserved.statusCode()).isEqualTo(201);
        long reservationId = ((Number) json(reserved).get("id")).longValue();
        assertThat(jdbcTemplate.queryForObject(
                "select status from work_order where id = ?", String.class, workOrderId)).isEqualTo("paused");
        HttpResponse<String> issued = postJson("/api/reservations/" + reservationId + "/issue",
                "{\"quantity\":\"1.00\"}", storekeeperToken, "mysql-pause-issue-0001", Map.of());
        assertThat(issued.statusCode()).isEqualTo(200);
        assertThat(jdbcTemplate.queryForObject(
                "select status from work_order where id = ?", String.class, workOrderId)).isEqualTo("paused");

        clock.setInstant(T2);
        HttpResponse<String> continued = postJson(continuePath, startBody(1), technicianToken,
                "mysql-continue-0001", Map.of("X-Trace-Id", "trace-mysql-continue-0001"));
        assertThat(continued.statusCode()).isEqualTo(200);
        Map<String, Object> continuedBody = json(continued);
        assertThat(continuedBody.keySet()).containsExactlyInAnyOrder(
                "work_order_id", "order_no", "status", "updated_at", "repair_cycle");
        assertThat(((Number) continuedBody.get("work_order_id")).longValue()).isEqualTo(workOrderId);
        assertThat(continuedBody.get("status")).isEqualTo("in_progress");
        assertThat(continuedBody.get("updated_at")).isEqualTo("2026-12-17T01:10:00Z");
        Map<String, Object> cycleBody = map(continuedBody.get("repair_cycle"));
        long cycleId = ((Number) cycleBody.get("id")).longValue();
        assertThat(cycleBody.keySet()).containsExactlyInAnyOrder(
                "id", "work_order_id", "cycle_no", "started_at", "ended_at",
                "pause_seconds", "is_rework", "created_at", "repair_record");
        assertThat(((Number) cycleBody.get("work_order_id")).longValue()).isEqualTo(workOrderId);
        assertThat(((Number) cycleBody.get("cycle_no")).intValue()).isEqualTo(1);
        assertThat(cycleBody.get("started_at")).isEqualTo("2026-12-17T01:10:00Z");
        assertThat(cycleBody.get("ended_at")).isNull();
        assertThat(((Number) cycleBody.get("pause_seconds")).longValue()).isZero();
        assertThat(cycleBody.get("is_rework")).isEqualTo(false);
        assertThat(cycleBody.get("created_at")).isEqualTo("2026-12-17T01:10:00Z");
        assertThat(cycleBody.get("repair_record")).isNull();

        Map<String, Object> orderAfterResume = jdbcTemplate.queryForMap(
                "select * from work_order where id = ?", workOrderId);
        assertThat(orderAfterResume.get("status")).isEqualTo("in_progress");
        assertThat(timestamp(orderAfterResume.get("start_repair_at"))).isEqualTo(T2);
        assertThat(timestamp(orderAfterResume.get("pause_ended_at"))).isEqualTo(T2);
        assertThat(orderAfterResume.get("paused_from_status")).isEqualTo("accepted");
        assertThat(orderAfterResume.get("pause_reason")).isEqualTo("waiting_parts");
        assertThat(orderAfterResume.get("pause_note")).isEqualTo("缺滤芯");
        assertThat(timestamp(orderAfterResume.get("pause_started_at"))).isEqualTo(T0);
        assertThat(timestamp(orderAfterResume.get("accepted_at"))).isEqualTo(T0);
        assertThat(timestamp(orderAfterResume.get("updated_at"))).isEqualTo(T2);
        assertThat(orderAfterResume.get("submit_acceptance_at")).isNull();
        assertThat(orderAfterResume.get("first_submitted_at")).isNull();
        assertThat(orderAfterResume.get("accepted_acceptance_at")).isNull();
        Map<String, Object> closedPause = jdbcTemplate.queryForMap(
                "select * from work_order_pause where id = ?", pauseId);
        assertThat(timestamp(closedPause.get("ended_at"))).isEqualTo(T2);
        assertThat(((Number) closedPause.get("duration_seconds")).longValue()).isEqualTo(600L);
        Map<String, Object> cycleRow = jdbcTemplate.queryForMap(
                "select * from repair_cycle where id = ?", cycleId);
        assertThat(cycleRow.get("cycle_no")).isEqualTo(1);
        assertThat(timestamp(cycleRow.get("started_at"))).isEqualTo(T2);
        assertThat(cycleRow.get("ended_at")).isNull();
        assertThat(((Number) cycleRow.get("pause_seconds")).longValue()).isZero();
        assertThat(flag(cycleRow.get("is_rework"))).isFalse();
        assertThat(countWhere("repair_cycle", "work_order_id = " + workOrderId)).isEqualTo(1);
        Map<String, Object> equipmentRow = jdbcTemplate.queryForMap(
                "select status, updated_at from equipment where id = ?", equipmentId);
        assertThat(equipmentRow.get("status")).isEqualTo("maintenance");
        assertThat(timestamp(equipmentRow.get("updated_at"))).isEqualTo(T2);
        assertThat(jdbcTemplate.queryForObject(
                "select status from downtime where equipment_id = ? and status = 'active'",
                String.class, equipmentId)).isEqualTo("active");

        List<Map<String, Object>> historyAfterResume = jdbcTemplate.queryForList(
                "select * from work_order_status_history where work_order_id = ? order by id asc",
                workOrderId);
        assertThat(historyAfterResume).hasSize(5);
        assertThat(historyAfterResume.stream().map(row -> row.get("to_status")).toList())
                .containsExactly("pending_dispatch", "assigned", "accepted", "paused", "in_progress");
        assertThat(timestamp(historyAfterResume.get(3).get("left_at"))).isEqualTo(T2);
        Map<String, Object> resumedHistory = historyAfterResume.get(4);
        assertThat(resumedHistory.get("from_status")).isEqualTo("paused");
        assertThat(((Number) resumedHistory.get("operator_id")).longValue()).isEqualTo(technicianId);
        assertThat(timestamp(resumedHistory.get("entered_at"))).isEqualTo(T2);
        assertThat(resumedHistory.get("left_at")).isNull();

        Map<String, Object> resumeAudit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'work_order.resumed' and object_id = ?",
                workOrderId);
        assertThat(((Number) resumeAudit.get("actor_id")).longValue()).isEqualTo(technicianId);
        assertThat(resumeAudit.get("actor_role")).isEqualTo("technician");
        assertThat(resumeAudit.get("object_type")).isEqualTo("work_order");
        assertThat(resumeAudit.get("trace_id")).isEqualTo("trace-mysql-continue-0001");
        assertThat(timestamp(resumeAudit.get("created_at"))).isEqualTo(T2);
        assertThat(parseJson(resumeAudit.get("before"))).containsEntry("status", "paused").hasSize(1);
        Map<String, Object> resumeAfter = parseJson(resumeAudit.get("after"));
        assertThat(resumeAfter.keySet()).containsExactlyInAnyOrder(
                "status", "pause_ended_at", "cycle_no", "pause_seconds", "start_repair_at");
        assertThat(resumeAfter.get("status")).isEqualTo("in_progress");
        assertThat(resumeAfter.get("pause_ended_at")).isEqualTo("2026-12-17T01:10:00Z");
        assertThat(((Number) resumeAfter.get("cycle_no")).intValue()).isEqualTo(1);
        assertThat(((Number) resumeAfter.get("pause_seconds")).longValue()).isZero();
        assertThat(resumeAfter.get("start_repair_at")).isEqualTo("2026-12-17T01:10:00Z");

        Map<String, Object> continueIdempotency = jdbcTemplate.queryForMap(
                "select * from idempotency_record where actor_id = ? "
                        + "and endpoint = 'POST /api/work-orders/{id}/continue-repair' "
                        + "and idempotency_key = 'mysql-continue-0001'", technicianId);
        assertThat(continueIdempotency.get("state")).isEqualTo("completed");
        assertThat(continueIdempotency.get("request_hash")).isEqualTo(
                HashService.requestHash("POST", continuePath, null, startBody(1)));
        assertThat(((Number) continueIdempotency.get("response_status")).intValue()).isEqualTo(200);
        HttpResponse<String> continueReplay = postJson(continuePath,
                "{\"expected_permit_version\" : 1}", technicianToken, "mysql-continue-0001", Map.of());
        assertThat(continueReplay.statusCode()).isEqualTo(200);
        assertThat(continueReplay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(continueReplay)).isEqualTo(continuedBody);
        assertThat(countWhere("repair_cycle", "work_order_id = " + workOrderId)).isEqualTo(1);
        assertThat(countWhere("audit_log",
                "action = 'work_order.resumed' and object_id = " + workOrderId)).isEqualTo(1);
        HttpResponse<String> continueConflict = postJson(continuePath, startBody(0), technicianToken,
                "mysql-continue-0001", Map.of());
        assertThat(continueConflict.statusCode()).isEqualTo(409);
        assertThat(json(continueConflict).get("code")).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
        HttpResponse<String> secondContinue = postJson(continuePath, startBody(1), technicianToken,
                "mysql-continue-0002", Map.of());
        assertThat(secondContinue.statusCode()).isEqualTo(409);
        assertThat(json(secondContinue).get("code")).isEqualTo("INVALID_TRANSITION");
        assertThat(countWhere("audit_log",
                "action = 'work_order.transition_rejected' and object_id = " + workOrderId)).isEqualTo(2);

        Map<String, Object> partRow = jdbcTemplate.queryForMap(
                "select * from spare_part where id = ?", partId);
        assertThat((BigDecimal) partRow.get("on_hand_quantity")).isEqualByComparingTo("1.00");
        assertThat((BigDecimal) partRow.get("reserved_quantity")).isEqualByComparingTo("0.00");
        assertThat((BigDecimal) partRow.get("available_quantity")).isEqualByComparingTo("1.00");
        assertThat((BigDecimal) partRow.get("issued_quantity")).isEqualByComparingTo("1.00");
        assertThat((BigDecimal) partRow.get("returned_quantity")).isEqualByComparingTo("0.00");
        Map<String, Object> reservationRow = jdbcTemplate.queryForMap(
                "select * from spare_part_reservation where id = ?", reservationId);
        assertThat(reservationRow.get("status")).isEqualTo("issued");
        assertThat((BigDecimal) reservationRow.get("issued_quantity")).isEqualByComparingTo("1.00");
        assertThat((BigDecimal) reservationRow.get("released_quantity")).isEqualByComparingTo("0.00");
        assertThat((BigDecimal) reservationRow.get("returned_quantity")).isEqualByComparingTo("0.00");
        assertThat(countWhere("stock_movement",
                "work_order_id = " + workOrderId + " and `type` = 'issue'")).isEqualTo(1);
        assertThat(countWhere("stock_movement",
                "part_id = " + partId + " and `type` = 'receive'")).isEqualTo(1);
        List<String> workOrderAuditActions = jdbcTemplate.queryForList(
                "select action from audit_log where object_type = 'work_order' and object_id = ? "
                        + "order by id asc", String.class, workOrderId);
        assertThat(workOrderAuditActions).contains(
                "work_order.created", "work_order.dispatched", "work_order.accepted",
                "work_order.safety_confirmed", "work_order.paused", "spare_part.reserved",
                "spare_part.issued", "work_order.resumed");
    }

    @Test
    void pauseAndContinueInProgressAccumulatePauseSecondsInMysql() throws Exception {
        long operatorId = userId("operator1");
        long technicianId = userId("technician1");
        long otherTechnicianId = userId("technician2");
        long supervisorId = userId("supervisor1");
        long storekeeperId = userId("storekeeper1");
        String operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        String technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        String otherTechnicianToken = token(otherTechnicianId, "technician2", Role.TECHNICIAN, "workshop_1");
        String supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        String storekeeperToken = token(storekeeperId, "storekeeper1", Role.STOREKEEPER, null);
        long equipmentId = equipmentId("CP-01-001");
        long partId = sparePartId("SP-OIL-001");
        long workOrderId = prepareAcceptedReleasedOrder(operatorToken, supervisorToken, technicianToken,
                technicianId, "CP-01-001", "overheat", "设备高温", true);
        HttpResponse<String> started = postJson("/api/work-orders/" + workOrderId + "/start",
                startBody(2), technicianToken, "mysql-p2-start-0001", Map.of());
        assertThat(started.statusCode()).isEqualTo(200);
        long cycleId = ((Number) map(json(started).get("repair_cycle")).get("id")).longValue();
        assertThat(jdbcTemplate.queryForObject(
                "select status from equipment where id = ?", String.class, equipmentId))
                .isEqualTo("maintenance");

        String pausePath = "/api/work-orders/" + workOrderId + "/pause";
        assertThat(postJson(pausePath, "{\"reason\":\"waiting_parts\"}", null,
                "mysql-p2-unauth-0001", Map.of()).statusCode()).isEqualTo(401);
        for (String forbiddenToken : List.of(operatorToken, storekeeperToken)) {
            HttpResponse<String> forbidden = postJson(pausePath, "{\"reason\":\"waiting_parts\"}",
                    forbiddenToken, "mysql-p2-forbid-0001", Map.of());
            assertThat(forbidden.statusCode()).isEqualTo(403);
            assertThat(json(forbidden).get("code")).isEqualTo("FORBIDDEN");
        }
        assertThat(postJson(pausePath, "{\"reason\":\"waiting_parts\"}", otherTechnicianToken,
                "mysql-p2-other-0001", Map.of()).statusCode()).isEqualTo(404);
        assertThat(postJson("/api/work-orders/99999/pause", "{\"reason\":\"waiting_parts\"}",
                technicianToken, "mysql-p2-missing-0001", Map.of()).statusCode()).isEqualTo(404);
        assertThat(postJson("/api/work-orders/0/pause", "{\"reason\":\"waiting_parts\"}",
                technicianToken, "mysql-p2-zero-0001", Map.of()).statusCode()).isEqualTo(400);
        for (String invalidBody : List.of("{}", "{\"reason\":\"other\"}",
                "{\"reason\":\"waiting_parts\",\"note\":123}",
                "{\"reason\":\"waiting_parts\",\"note\":\"" + "中".repeat(201) + "\"}",
                "{\"reason\":\"waiting_parts\",\"extra\":1}")) {
            HttpResponse<String> invalid = postJson(pausePath, invalidBody, technicianToken,
                    "mysql-p2-invalid-0001", Map.of());
            assertThat(invalid.statusCode()).as(invalidBody).isEqualTo(400);
            assertThat(json(invalid).get("code")).as(invalidBody).isEqualTo("VALIDATION_ERROR");
        }
        assertThat(countWhere("work_order_pause", "work_order_id = " + workOrderId)).isZero();

        clock.setInstant(T1);
        insertPermit(workOrderId, 3, "HOLD", T1, supervisorId);
        HttpResponse<String> firstPause = postJson(pausePath,
                "{\"reason\":\"waiting_parts\",\"note\":\"等零件\"}", technicianToken,
                "mysql-p2-pause-0001", Map.of("X-Trace-Id", "trace-mysql-p2-pause-0001"));
        assertThat(firstPause.statusCode()).isEqualTo(200);
        long pauseId = ((Number) json(firstPause).get("pause_id")).longValue();
        Map<String, Object> pausedOrder = jdbcTemplate.queryForMap(
                "select * from work_order where id = ?", workOrderId);
        assertThat(pausedOrder.get("status")).isEqualTo("paused");
        assertThat(pausedOrder.get("paused_from_status")).isEqualTo("in_progress");
        assertThat(pausedOrder.get("pause_reason")).isEqualTo("waiting_parts");
        assertThat(pausedOrder.get("pause_note")).isEqualTo("等零件");
        assertThat(timestamp(pausedOrder.get("pause_started_at"))).isEqualTo(T1);
        assertThat(pausedOrder.get("pause_ended_at")).isNull();
        assertThat(timestamp(pausedOrder.get("start_repair_at"))).isEqualTo(T0);
        assertThat(timestamp(pausedOrder.get("updated_at"))).isEqualTo(T1);
        Map<String, Object> firstPauseRow = jdbcTemplate.queryForMap(
                "select * from work_order_pause where id = ?", pauseId);
        assertThat(firstPauseRow.get("paused_from_status")).isEqualTo("in_progress");
        assertThat(firstPauseRow.get("note")).isEqualTo("等零件");
        assertThat(timestamp(firstPauseRow.get("started_at"))).isEqualTo(T1);
        assertThat(firstPauseRow.get("ended_at")).isNull();
        Map<String, Object> equipmentAfterPause = jdbcTemplate.queryForMap(
                "select status, updated_at from equipment where id = ?", equipmentId);
        assertThat(equipmentAfterPause.get("status")).isEqualTo("down");
        assertThat(timestamp(equipmentAfterPause.get("updated_at"))).isEqualTo(T1);
        assertThat(jdbcTemplate.queryForObject(
                "select pause_seconds from repair_cycle where id = ?", Long.class, cycleId)).isZero();

        String continuePath = "/api/work-orders/" + workOrderId + "/continue-repair";
        assertThat(postJson(continuePath, startBody(3), null,
                "mysql-p2-c-unauth-0001", Map.of()).statusCode()).isEqualTo(401);
        for (String forbiddenToken : List.of(operatorToken, storekeeperToken)) {
            HttpResponse<String> forbidden = postJson(continuePath, startBody(3), forbiddenToken,
                    "mysql-p2-c-forbid-0001", Map.of());
            assertThat(forbidden.statusCode()).isEqualTo(403);
            assertThat(json(forbidden).get("code")).isEqualTo("FORBIDDEN");
        }
        assertThat(postJson(continuePath, startBody(3), otherTechnicianToken,
                "mysql-p2-c-other-0001", Map.of()).statusCode()).isEqualTo(404);
        assertThat(postJson("/api/work-orders/99999/continue-repair", startBody(3),
                technicianToken, "mysql-p2-c-missing-0001", Map.of()).statusCode()).isEqualTo(404);
        assertThat(postJson("/api/work-orders/0/continue-repair", startBody(3),
                technicianToken, "mysql-p2-c-zero-0001", Map.of()).statusCode()).isEqualTo(400);
        assertThat(postJson(continuePath, startBody(3), technicianToken, null, Map.of()).statusCode())
                .isEqualTo(400);
        for (String invalidBody : List.of("{}", "{\"expected_permit_version\":-1}",
                "{\"expected_permit_version\":\"3\"}",
                "{\"expected_permit_version\":3,\"extra\":true}")) {
            HttpResponse<String> invalid = postJson(continuePath, invalidBody, technicianToken,
                    "mysql-p2-c-invalid-0001", Map.of());
            assertThat(invalid.statusCode()).as(invalidBody).isEqualTo(400);
            assertThat(json(invalid).get("code")).as(invalidBody).isEqualTo("VALIDATION_ERROR");
        }
        assertThat(countWhere("audit_log",
                "action = 'work_order.resumed' and object_id = " + workOrderId)).isZero();
        assertThat(countWhere("audit_log",
                "action = 'work_order.paused' and object_id = " + workOrderId)).isEqualTo(1);

        clock.setInstant(T2);
        HttpResponse<String> holdContinue = postJson(continuePath, startBody(3), technicianToken,
                "mysql-p2-continue-hold-0001", Map.of());
        assertThat(holdContinue.statusCode()).isEqualTo(409);
        assertThat(json(holdContinue).get("code")).isEqualTo("SAFETY_PERMIT_NOT_RELEASED");
        HttpResponse<String> staleContinue = postJson(continuePath, startBody(2), technicianToken,
                "mysql-p2-continue-stale-0001", Map.of());
        assertThat(staleContinue.statusCode()).isEqualTo(409);
        assertThat(json(staleContinue).get("code")).isEqualTo("PERMIT_VERSION_CONFLICT");
        insertPermit(workOrderId, 4, "RELEASE", T2, supervisorId);
        HttpResponse<String> noIssue = postJson(continuePath, startBody(4), technicianToken,
                "mysql-p2-continue-noissue-0001", Map.of());
        assertThat(noIssue.statusCode()).isEqualTo(409);
        assertThat(json(noIssue).get("code")).isEqualTo("CONTINUE_CONDITION_NOT_MET");
        assertThat(jdbcTemplate.queryForObject(
                "select status from work_order where id = ?", String.class, workOrderId)).isEqualTo("paused");
        assertThat(jdbcTemplate.queryForMap(
                "select ended_at from work_order_pause where id = ?", pauseId).get("ended_at")).isNull();

        reserveAndIssue(technicianToken, storekeeperToken, workOrderId, partId, "mysql-p2-first");
        HttpResponse<String> firstContinue = postJson(continuePath, startBody(4), technicianToken,
                "mysql-p2-continue-0001", Map.of("X-Trace-Id", "trace-mysql-p2-continue-0001"));
        assertThat(firstContinue.statusCode()).isEqualTo(200);
        Map<String, Object> firstContinueBody = json(firstContinue);
        Map<String, Object> firstCycleBody = map(firstContinueBody.get("repair_cycle"));
        assertThat(((Number) firstCycleBody.get("id")).longValue()).isEqualTo(cycleId);
        assertThat(((Number) firstCycleBody.get("cycle_no")).intValue()).isEqualTo(1);
        assertThat(firstCycleBody.get("started_at")).isEqualTo("2026-12-17T01:00:00Z");
        assertThat(firstCycleBody.get("ended_at")).isNull();
        assertThat(((Number) firstCycleBody.get("pause_seconds")).longValue()).isEqualTo(300L);
        assertThat(firstCycleBody.get("is_rework")).isEqualTo(false);
        Map<String, Object> firstClosedPause = jdbcTemplate.queryForMap(
                "select * from work_order_pause where id = ?", pauseId);
        assertThat(timestamp(firstClosedPause.get("ended_at"))).isEqualTo(T2);
        assertThat(((Number) firstClosedPause.get("duration_seconds")).longValue()).isEqualTo(300L);
        Map<String, Object> firstResumedOrder = jdbcTemplate.queryForMap(
                "select * from work_order where id = ?", workOrderId);
        assertThat(firstResumedOrder.get("status")).isEqualTo("in_progress");
        assertThat(timestamp(firstResumedOrder.get("start_repair_at"))).isEqualTo(T2);
        assertThat(timestamp(firstResumedOrder.get("pause_ended_at"))).isEqualTo(T2);
        assertThat(firstResumedOrder.get("paused_from_status")).isEqualTo("in_progress");
        assertThat(firstResumedOrder.get("pause_reason")).isEqualTo("waiting_parts");
        assertThat(firstResumedOrder.get("pause_note")).isEqualTo("等零件");
        assertThat(timestamp(firstResumedOrder.get("pause_started_at"))).isEqualTo(T1);
        Map<String, Object> firstCycleRow = jdbcTemplate.queryForMap(
                "select * from repair_cycle where id = ?", cycleId);
        assertThat(((Number) firstCycleRow.get("pause_seconds")).longValue()).isEqualTo(300L);
        assertThat(countWhere("repair_cycle", "work_order_id = " + workOrderId)).isEqualTo(1);
        Map<String, Object> firstEquipment = jdbcTemplate.queryForMap(
                "select status, updated_at from equipment where id = ?", equipmentId);
        assertThat(firstEquipment.get("status")).isEqualTo("maintenance");
        assertThat(timestamp(firstEquipment.get("updated_at"))).isEqualTo(T2);
        Map<String, Object> firstResumeAudit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'work_order.resumed' and object_id = ? "
                        + "order by id asc limit 1", workOrderId);
        assertThat(firstResumeAudit.get("trace_id")).isEqualTo("trace-mysql-p2-continue-0001");
        Map<String, Object> firstResumeAfter = parseJson(firstResumeAudit.get("after"));
        assertThat(firstResumeAfter.keySet()).containsExactlyInAnyOrder(
                "status", "pause_ended_at", "cycle_no", "pause_seconds", "start_repair_at");
        assertThat(firstResumeAfter.get("status")).isEqualTo("in_progress");
        assertThat(firstResumeAfter.get("pause_ended_at")).isEqualTo("2026-12-17T01:10:00Z");
        assertThat(((Number) firstResumeAfter.get("cycle_no")).intValue()).isEqualTo(1);
        assertThat(((Number) firstResumeAfter.get("pause_seconds")).longValue()).isEqualTo(300L);
        assertThat(firstResumeAfter.get("start_repair_at")).isEqualTo("2026-12-17T01:10:00Z");
        List<Map<String, Object>> firstHistory = jdbcTemplate.queryForList(
                "select * from work_order_status_history where work_order_id = ? order by id asc",
                workOrderId);
        assertThat(firstHistory).hasSize(6);
        assertThat(firstHistory.stream().map(row -> row.get("to_status")).toList())
                .containsExactly("pending_dispatch", "assigned", "accepted", "in_progress",
                        "paused", "in_progress");
        assertThat(timestamp(firstHistory.get(3).get("left_at"))).isEqualTo(T1);
        assertThat(timestamp(firstHistory.get(4).get("left_at"))).isEqualTo(T2);
        assertThat(firstHistory.get(5).get("left_at")).isNull();

        clock.setInstant(T0.plusSeconds(600));
        HttpResponse<String> secondPause = postJson(pausePath,
                "{\"reason\":\"waiting_parts\",\"note\":\"第二次等件\"}", technicianToken,
                "mysql-p2-pause-0002", Map.of());
        assertThat(secondPause.statusCode()).isEqualTo(200);
        long secondPauseId = ((Number) json(secondPause).get("pause_id")).longValue();
        assertThat(secondPauseId).isNotEqualTo(pauseId);
        assertThat(countWhere("work_order_pause", "work_order_id = " + workOrderId)).isEqualTo(2);
        Map<String, Object> secondPausedOrder = jdbcTemplate.queryForMap(
                "select * from work_order where id = ?", workOrderId);
        assertThat(secondPausedOrder.get("status")).isEqualTo("paused");
        assertThat(timestamp(secondPausedOrder.get("pause_started_at"))).isEqualTo(T0.plusSeconds(600));
        assertThat(secondPausedOrder.get("pause_note")).isEqualTo("第二次等件");
        assertThat(timestamp(secondPausedOrder.get("start_repair_at"))).isEqualTo(T2);
        assertThat(jdbcTemplate.queryForObject(
                "select status from equipment where id = ?", String.class, equipmentId)).isEqualTo("down");

        clock.setInstant(T0.plusSeconds(690));
        reserveAndIssue(technicianToken, storekeeperToken, workOrderId, partId, "mysql-p2-second");
        HttpResponse<String> secondContinue = postJson(continuePath, startBody(4), technicianToken,
                "mysql-p2-continue-0002", Map.of());
        assertThat(secondContinue.statusCode()).isEqualTo(200);
        Map<String, Object> secondCycleBody = map(json(secondContinue).get("repair_cycle"));
        assertThat(((Number) secondCycleBody.get("id")).longValue()).isEqualTo(cycleId);
        assertThat(((Number) secondCycleBody.get("cycle_no")).intValue()).isEqualTo(1);
        assertThat(((Number) secondCycleBody.get("pause_seconds")).longValue()).isEqualTo(390L);
        assertThat(countWhere("repair_cycle", "work_order_id = " + workOrderId)).isEqualTo(1);
        Map<String, Object> secondClosedPause = jdbcTemplate.queryForMap(
                "select * from work_order_pause where id = ?", secondPauseId);
        assertThat(timestamp(secondClosedPause.get("ended_at"))).isEqualTo(T0.plusSeconds(690));
        assertThat(((Number) secondClosedPause.get("duration_seconds")).longValue()).isEqualTo(90L);
        Map<String, Object> secondResumedOrder = jdbcTemplate.queryForMap(
                "select * from work_order where id = ?", workOrderId);
        assertThat(secondResumedOrder.get("status")).isEqualTo("in_progress");
        assertThat(timestamp(secondResumedOrder.get("start_repair_at"))).isEqualTo(T0.plusSeconds(690));
        assertThat(timestamp(secondResumedOrder.get("pause_ended_at"))).isEqualTo(T0.plusSeconds(690));
        assertThat(timestamp(secondResumedOrder.get("pause_started_at"))).isEqualTo(T0.plusSeconds(600));
        assertThat(secondResumedOrder.get("pause_note")).isEqualTo("第二次等件");
        assertThat(jdbcTemplate.queryForObject(
                "select pause_seconds from repair_cycle where id = ?", Long.class, cycleId))
                .isEqualTo(390L);
        Map<String, Object> secondResumeAudit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'work_order.resumed' and object_id = ? "
                        + "order by id desc limit 1", workOrderId);
        Map<String, Object> secondResumeAfter = parseJson(secondResumeAudit.get("after"));
        assertThat(((Number) secondResumeAfter.get("cycle_no")).intValue()).isEqualTo(1);
        assertThat(((Number) secondResumeAfter.get("pause_seconds")).longValue()).isEqualTo(390L);
        assertThat(secondResumeAfter.get("pause_ended_at")).isEqualTo("2026-12-17T01:11:30Z");
        assertThat(secondResumeAfter.get("start_repair_at")).isEqualTo("2026-12-17T01:11:30Z");
        assertThat(jdbcTemplate.queryForObject(
                "select status from equipment where id = ?", String.class, equipmentId))
                .isEqualTo("maintenance");
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from work_order_status_history where work_order_id = ?",
                Integer.class, workOrderId)).isEqualTo(8);
    }

    @Test
    void pauseAndContinueConcurrencyFollowsLockOrderInMysql() throws Exception {
        long operatorId = userId("operator1");
        long technicianId = userId("technician1");
        long supervisorId = userId("supervisor1");
        long storekeeperId = userId("storekeeper1");
        String operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        String technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        String supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        String storekeeperToken = token(storekeeperId, "storekeeper1", Role.STOREKEEPER, null);
        long workOrderId = prepareAcceptedReleasedOrder(operatorToken, supervisorToken, technicianToken,
                technicianId, "CP-01-001", "overheat", "并发暂停", false);
        String pausePath = "/api/work-orders/" + workOrderId + "/pause";
        String pauseBody = "{\"reason\":\"waiting_parts\"}";

        List<HttpResponse<String>> pauseResponses = runConcurrently(
                () -> postJson(pausePath, pauseBody, technicianToken, "mysql-c-pause-0001", Map.of()),
                () -> postJson(pausePath, pauseBody, technicianToken, "mysql-c-pause-0002", Map.of()));
        assertThat(pauseResponses.stream().filter(response -> response.statusCode() == 200).count())
                .isEqualTo(1);
        HttpResponse<String> pauseLoser = pauseResponses.stream()
                .filter(response -> response.statusCode() != 200).findFirst().orElseThrow();
        assertThat(pauseLoser.statusCode()).isEqualTo(409);
        assertThat(json(pauseLoser).get("code")).isEqualTo("INVALID_TRANSITION");
        assertThat(jdbcTemplate.queryForObject(
                "select status from work_order where id = ?", String.class, workOrderId))
                .isEqualTo("paused");
        assertThat(countWhere("work_order_pause", "work_order_id = " + workOrderId)).isEqualTo(1);
        assertThat(countWhere("audit_log",
                "action = 'work_order.paused' and object_id = " + workOrderId)).isEqualTo(1);
        assertThat(countWhere("audit_log",
                "action = 'work_order.transition_rejected' and object_id = " + workOrderId)).isEqualTo(1);
        assertThat(countWhere("work_order_status_history", "work_order_id = " + workOrderId))
                .isEqualTo(4);

        long partId = sparePartId("SP-OIL-001");
        reserveAndIssue(technicianToken, storekeeperToken, workOrderId, partId, "mysql-c-issue");
        String continuePath = "/api/work-orders/" + workOrderId + "/continue-repair";
        String continueBody = startBody(2);
        List<HttpResponse<String>> continueResponses = runConcurrently(
                () -> postJson(continuePath, continueBody, technicianToken,
                        "mysql-c-continue-0001", Map.of()),
                () -> postJson(continuePath, continueBody, technicianToken,
                        "mysql-c-continue-0002", Map.of()));
        assertThat(continueResponses.stream().filter(response -> response.statusCode() == 200).count())
                .isEqualTo(1);
        HttpResponse<String> continueLoser = continueResponses.stream()
                .filter(response -> response.statusCode() != 200).findFirst().orElseThrow();
        assertThat(continueLoser.statusCode()).isEqualTo(409);
        assertThat(json(continueLoser).get("code")).isEqualTo("INVALID_TRANSITION");
        assertThat(jdbcTemplate.queryForObject(
                "select status from work_order where id = ?", String.class, workOrderId))
                .isEqualTo("in_progress");
        List<Map<String, Object>> cycles = jdbcTemplate.queryForList(
                "select * from repair_cycle where work_order_id = ?", workOrderId);
        assertThat(cycles).hasSize(1);
        assertThat(cycles.getFirst().get("cycle_no")).isEqualTo(1);
        assertThat(cycles.getFirst().get("ended_at")).isNull();
        assertThat(((Number) cycles.getFirst().get("pause_seconds")).longValue()).isZero();
        Map<String, Object> closedPause = jdbcTemplate.queryForMap(
                "select * from work_order_pause where work_order_id = ?", workOrderId);
        assertThat(timestamp(closedPause.get("ended_at"))).isEqualTo(T0);
        assertThat(((Number) closedPause.get("duration_seconds")).longValue()).isZero();
        assertThat(countWhere("audit_log",
                "action = 'work_order.resumed' and object_id = " + workOrderId)).isEqualTo(1);
        assertThat(countWhere("audit_log",
                "action = 'work_order.transition_rejected' and object_id = " + workOrderId)).isEqualTo(2);
        assertThat(countWhere("work_order_status_history", "work_order_id = " + workOrderId))
                .isEqualTo(5);

        long secondOrderId = prepareAcceptedReleasedOrder(operatorToken, supervisorToken, technicianToken,
                technicianId, "CP-01-001", "noise", "并发暂停与许可", false);
        String secondPausePath = "/api/work-orders/" + secondOrderId + "/pause";
        String confirmPath = "/api/work-orders/" + secondOrderId + "/safety-confirmations";
        String confirmBody = fullConfirmBody(2, fullSatisfiedChecks());
        List<HttpResponse<String>> race = runConcurrently(
                () -> postJson(secondPausePath, pauseBody, technicianToken,
                        "mysql-c-pause-0003", Map.of()),
                () -> postJson(confirmPath, confirmBody, technicianToken,
                        "mysql-c-confirm-0001", Map.of()));
        HttpResponse<String> pauseRace = race.get(0);
        HttpResponse<String> confirmRace = race.get(1);
        String finalStatus = jdbcTemplate.queryForObject(
                "select status from work_order where id = ?", String.class, secondOrderId);
        Map<String, Object> latestPermit = jdbcTemplate.queryForMap(
                "select version, result from safety_permit where work_order_id = ? "
                        + "order by version desc limit 1", secondOrderId);
        if ("paused".equals(finalStatus)) {
            assertThat(pauseRace.statusCode()).isEqualTo(200);
            assertThat(confirmRace.statusCode()).isEqualTo(409);
            assertThat(json(confirmRace).get("code")).isEqualTo("INVALID_TRANSITION");
            assertThat(((Number) latestPermit.get("version")).intValue()).isEqualTo(2);
            assertThat(latestPermit.get("result")).isEqualTo("RELEASE");
            assertThat(countWhere("work_order_pause", "work_order_id = " + secondOrderId)).isEqualTo(1);
            assertThat(countWhere("audit_log",
                    "action = 'work_order.paused' and object_id = " + secondOrderId)).isEqualTo(1);
            assertThat(countWhere("audit_log",
                    "action = 'work_order.safety_confirmed' and object_id = " + secondOrderId))
                    .isEqualTo(1);
        } else {
            assertThat(finalStatus).isEqualTo("accepted");
            assertThat(confirmRace.statusCode()).isEqualTo(200);
            assertThat(pauseRace.statusCode()).isEqualTo(409);
            assertThat(json(pauseRace).get("code")).isEqualTo("SAFETY_PERMIT_NOT_RELEASED");
            assertThat(((Number) latestPermit.get("version")).intValue()).isEqualTo(3);
            assertThat(latestPermit.get("result")).isEqualTo("APPROVAL_REQUIRED");
            assertThat(countWhere("work_order_pause", "work_order_id = " + secondOrderId)).isZero();
            assertThat(countWhere("audit_log",
                    "action = 'work_order.paused' and object_id = " + secondOrderId)).isZero();
            assertThat(countWhere("audit_log",
                    "action = 'work_order.safety_confirmed' and object_id = " + secondOrderId))
                    .isEqualTo(2);
        }
    }

    @Test
    void startRollsBackNewRepairCycleWhenIdempotencyCompletionLosesOwnershipInMysql() throws Exception {
        long operatorId = userId("operator1");
        long technicianId = userId("technician1");
        long supervisorId = userId("supervisor1");
        String operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        String technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        String supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        long workOrderId = prepareAcceptedReleasedOrder(
                operatorToken, supervisorToken, technicianToken, technicianId,
                "CP-01-001", "overheat", "开工幂等回滚", true);

        Map<String, Object> orderBefore = jdbcTemplate.queryForMap(
                "select * from work_order where id = ?", workOrderId);
        Map<String, Object> equipmentBefore = jdbcTemplate.queryForMap(
                "select status, updated_at from equipment where id = ?", equipmentId("CP-01-001"));
        int historyBefore = countWhere("work_order_status_history", "work_order_id = " + workOrderId);
        int auditBefore = countWhere("audit_log", "1 = 1");
        assertThat(countWhere("repair_cycle", "work_order_id = " + workOrderId)).isZero();

        OwnerExpiringIdempotencyStore faultStore = new OwnerExpiringIdempotencyStore(
                new JdbcIdempotencyStore(jdbcTemplate), dataSource);
        IdempotentCommandExecutor executor = new IdempotentCommandExecutor(
                faultStore,
                new SpringIdempotencyTransactionRunner(transactionManager),
                jsonMapper,
                clock);
        String body = startBody(2);
        String path = "/api/work-orders/" + workOrderId + "/start";
        String key = "mysql-f11-start-0001";
        IdempotencyRequest request = new IdempotencyRequest(
                technicianId, WorkOrderProgressController.START_ENDPOINT, key,
                "POST", path, null, body);
        faultStore.armOwnerExpiryOnNextComplete();
        Throwable thrown = catchThrowable(() -> executor.execute(
                request, StartWorkOrderResponse.class, context -> new CommandResult<>(
                        200, StartWorkOrderResponse.from(workOrderProgressService.start(
                                workOrderId, body,
                                new WorkOrderActor(technicianId, "technician"), "127.0.0.1")))));
        assertThat(thrown).isInstanceOf(ApiException.class);
        ApiException error = (ApiException) thrown;
        assertThat(error.status()).isEqualTo(org.springframework.http.HttpStatus.CONFLICT);
        assertThat(error.code()).isEqualTo("IDEMPOTENCY_OWNER_LOST");

        Map<String, Object> orderAfter = jdbcTemplate.queryForMap(
                "select * from work_order where id = ?", workOrderId);
        assertThat(orderAfter.get("status")).isEqualTo("accepted");
        assertThat(orderAfter.get("start_repair_at")).isNull();
        assertThat(timestamp(orderAfter.get("updated_at")))
                .isEqualTo(timestamp(orderBefore.get("updated_at")));
        assertThat(countWhere("repair_cycle", "work_order_id = " + workOrderId)).isZero();
        assertThat(countWhere("work_order_status_history", "work_order_id = " + workOrderId))
                .isEqualTo(historyBefore);
        assertThat(countWhere("audit_log", "1 = 1")).isEqualTo(auditBefore);
        assertThat(countWhere("audit_log",
                "action = 'work_order.started' and object_id = " + workOrderId)).isZero();
        Map<String, Object> equipmentAfter = jdbcTemplate.queryForMap(
                "select status, updated_at from equipment where id = ?", equipmentId("CP-01-001"));
        assertThat(equipmentAfter.get("status")).isEqualTo(equipmentBefore.get("status"))
                .isEqualTo("down");
        assertThat(timestamp(equipmentAfter.get("updated_at")))
                .isEqualTo(timestamp(equipmentBefore.get("updated_at")));
        Map<String, Object> idem = jdbcTemplate.queryForMap(
                "select * from idempotency_record where actor_id = ? and endpoint = ? "
                        + "and idempotency_key = ?",
                technicianId, WorkOrderProgressController.START_ENDPOINT, key);
        assertThat(idem.get("state")).isEqualTo("processing");
        assertThat(idem.get("owner_token")).isEqualTo("takeover-owner-token");
        assertThat(idem.get("response_status")).isNull();
    }

    private void insertPermit(long workOrderId, int version, String result, Instant at, long createdBy) {
        LocalDateTime atLocal = LocalDateTime.ofInstant(at, ZoneOffset.UTC);
        jdbcTemplate.update("insert into safety_permit "
                        + "(work_order_id, version, risk_level, result, evaluated_at, created_by, created_at) "
                        + "values (?, ?, 'full', ?, ?, ?, ?)",
                workOrderId, version, result, atLocal, createdBy, atLocal);
    }

    private long reserveAndIssue(String technicianToken, String storekeeperToken, long workOrderId,
                                 long partId, String keyPrefix) throws Exception {
        HttpResponse<String> reserved = postJson("/api/work-orders/" + workOrderId + "/reservations",
                reserveBody(partId, "1.00"), technicianToken, nextKey(keyPrefix + "-reserve"), Map.of());
        assertThat(reserved.statusCode()).isEqualTo(201);
        long reservationId = ((Number) json(reserved).get("id")).longValue();
        HttpResponse<String> issued = postJson("/api/reservations/" + reservationId + "/issue",
                "{\"quantity\":\"1.00\"}", storekeeperToken, nextKey(keyPrefix + "-issue"), Map.of());
        assertThat(issued.statusCode()).isEqualTo(200);
        return reservationId;
    }

    private String reserveBody(long partId, String quantity) {
        return "{\"part_id\":" + partId + ",\"quantity\":\"" + quantity + "\"}";
    }

    private long sparePartId(String partCode) {
        Long id = jdbcTemplate.queryForObject(
                "select id from spare_part where part_code = ?", Long.class, partCode);
        return id == null ? 0L : id;
    }

    private List<HttpResponse<String>> runConcurrently(Callable<HttpResponse<String>> first,
                                                       Callable<HttpResponse<String>> second) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Callable<HttpResponse<String>> wrappedFirst = () -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return first.call();
            };
            Callable<HttpResponse<String>> wrappedSecond = () -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return second.call();
            };
            Future<HttpResponse<String>> firstFuture = pool.submit(wrappedFirst);
            Future<HttpResponse<String>> secondFuture = pool.submit(wrappedSecond);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            return List.of(firstFuture.get(30, TimeUnit.SECONDS), secondFuture.get(30, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }

    private void acceptOrder(String technicianToken, long workOrderId) throws Exception {
        HttpResponse<String> accept = postJson("/api/work-orders/" + workOrderId + "/accept",
                null, technicianToken, nextKey("mysql-accept"), Map.of());
        assertThat(accept.statusCode()).isEqualTo(200);
    }

    private void confirmAndReleaseOrder(String supervisorToken, String technicianToken,
                                        long workOrderId) throws Exception {
        HttpResponse<String> confirm = postJson(
                "/api/work-orders/" + workOrderId + "/safety-confirmations",
                fullConfirmBody(0, fullSatisfiedChecks()), technicianToken,
                nextKey("mysql-confirm"), Map.of());
        assertThat(confirm.statusCode()).isEqualTo(200);
        HttpResponse<String> review = postJson(
                "/api/work-orders/" + workOrderId + "/safety-permits/review",
                reviewBody(1, List.of(
                        decision("shutdown_window", "approve", null),
                        decision("emergency_work_escalation", "approve", null))),
                supervisorToken, nextKey("mysql-review"), Map.of());
        assertThat(review.statusCode()).isEqualTo(200);
    }

    private void insertResetHoldPermit(long workOrderId, int version, Instant at, long createdBy) {
        LocalDateTime atLocal = LocalDateTime.ofInstant(at, ZoneOffset.UTC);
        jdbcTemplate.update("insert into safety_permit "
                        + "(work_order_id, version, risk_level, result, evaluated_at, created_by, created_at) "
                        + "values (?, ?, 'full', 'HOLD', ?, ?, ?)",
                workOrderId, version, atLocal, createdBy, atLocal);
        Long permitId = jdbcTemplate.queryForObject(
                "select id from safety_permit where work_order_id = ? and version = ?",
                Long.class, workOrderId, version);
        assertThat(permitId).isNotNull();
        for (String code : FULL_BLOCKING) {
            insertPendingCheck(permitId, code, "blocking", atLocal);
        }
        for (String code : List.of("shutdown_window", "emergency_work_escalation")) {
            insertPendingCheck(permitId, code, "approval", atLocal);
        }
    }

    private void insertPendingCheck(long permitId, String code, String checkType, LocalDateTime at) {
        jdbcTemplate.update("insert into safety_permit_check "
                        + "(permit_id, check_code, check_type, required, status, evidence, submitted_by, "
                        + "submitted_at, reviewed_by, reviewed_at, review_comment, created_at, updated_at) "
                        + "values (?, ?, ?, 1, 'pending', null, null, null, null, null, null, ?, ?)",
                permitId, code, checkType, at, at);
    }

    private void assertReturnedOrderUnchanged(long workOrderId,
                                              List<Map<String, Object>> historyBefore,
                                              Instant submitAt, Instant acceptedAt) {
        Map<String, Object> order = jdbcTemplate.queryForMap(
                "select status, submit_acceptance_at, first_submitted_at, accepted_acceptance_at "
                        + "from work_order where id = ?", workOrderId);
        assertThat(order.get("status")).isEqualTo("returned");
        assertThat(timestamp(order.get("submit_acceptance_at"))).isEqualTo(submitAt);
        assertThat(timestamp(order.get("first_submitted_at"))).isEqualTo(submitAt);
        assertThat(timestamp(order.get("accepted_acceptance_at"))).isEqualTo(acceptedAt);
        assertThat(countWhere("repair_cycle", "work_order_id = " + workOrderId)).isEqualTo(1);
        List<Map<String, Object>> historyAfter = jdbcTemplate.queryForList(
                "select * from work_order_status_history where work_order_id = ? order by id asc",
                workOrderId);
        assertThat(historyAfter).hasSameSizeAs(historyBefore);
        assertThat(historyAfter.stream().map(row -> row.get("to_status")).toList())
                .isEqualTo(historyBefore.stream().map(row -> row.get("to_status")).toList());
        assertThat(historyAfter.getLast().get("left_at")).isNull();
    }

    private void assertAcceptedHistoryUnchanged(long workOrderId) {
        List<Map<String, Object>> history = jdbcTemplate.queryForList(
                "select * from work_order_status_history where work_order_id = ? order by id asc",
                workOrderId);
        assertThat(history).hasSize(3);
        assertThat(history.stream().map(row -> row.get("to_status")).toList())
                .containsExactly("pending_dispatch", "assigned", "accepted");
        assertThat(history.getLast().get("left_at")).isNull();
    }

    private List<Map<String, Object>> startRejectedAudits(long workOrderId) {
        return jdbcTemplate.queryForList(
                "select * from audit_log where action = 'work_order.start_rejected' "
                        + "and object_id = ? order by id asc", workOrderId);
    }

    private int countStartRejected(long workOrderId) {
        return countWhere("audit_log",
                "action = 'work_order.start_rejected' and object_id = " + workOrderId);
    }

    private Map<String, Object> latestStartRejectedAudit(long workOrderId) {
        return jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'work_order.start_rejected' "
                        + "and object_id = ? order by id desc limit 1", workOrderId);
    }

    private void assertStartRejectedAudit(Map<String, Object> row, String currentStatus,
                                          String errorCode, int expectedPermitVersion,
                                          int latestPermitVersion, String permitResult) {
        long technicianId = userId("technician1");
        assertThat(((Number) row.get("actor_id")).longValue()).isEqualTo(technicianId);
        assertThat(row.get("actor_role")).isEqualTo("technician");
        assertThat(row.get("object_type")).isEqualTo("work_order");
        assertThat(parseJson(row.get("before")).get("status")).isEqualTo(currentStatus);
        Map<String, Object> after = parseJson(row.get("after"));
        assertThat(after.keySet()).containsExactlyInAnyOrder(
                "attempted_action", "expected_from", "to_status", "error_code",
                "expected_permit_version", "latest_permit_version", "permit_result");
        assertThat(after.get("attempted_action")).isEqualTo("start");
        assertThat(after.get("expected_from")).isEqualTo("accepted/returned");
        assertThat(after.get("to_status")).isNull();
        assertThat(after.get("error_code")).isEqualTo(errorCode);
        assertThat(after.get("expected_permit_version")).isEqualTo(expectedPermitVersion);
        assertThat(after.get("latest_permit_version")).isEqualTo(latestPermitVersion);
        assertThat(after.get("permit_result")).isEqualTo(permitResult);
    }

    private long prepareAcceptedReleasedOrder(String operatorToken, String supervisorToken,
                                              String technicianToken, long technicianId,
                                              String assetCode, String faultTypeCode,
                                              String description, boolean downtime) throws Exception {
        long workOrderId = createManualOrder(operatorToken, assetCode, faultTypeCode, description, downtime);
        dispatchOrder(supervisorToken, workOrderId, technicianId);
        HttpResponse<String> accept = postJson("/api/work-orders/" + workOrderId + "/accept",
                null, technicianToken, nextKey("mysql-accept"), Map.of());
        assertThat(accept.statusCode()).isEqualTo(200);
        HttpResponse<String> confirm = postJson(
                "/api/work-orders/" + workOrderId + "/safety-confirmations",
                fullConfirmBody(0, fullSatisfiedChecks()), technicianToken,
                nextKey("mysql-confirm"), Map.of());
        assertThat(confirm.statusCode()).isEqualTo(200);
        HttpResponse<String> review = postJson(
                "/api/work-orders/" + workOrderId + "/safety-permits/review",
                reviewBody(1, List.of(
                        decision("shutdown_window", "approve", null),
                        decision("emergency_work_escalation", "approve", null))),
                supervisorToken, nextKey("mysql-review"), Map.of());
        assertThat(review.statusCode()).isEqualTo(200);
        return workOrderId;
    }

    private long prepareAcceptedOrder(String operatorToken, String supervisorToken, String technicianToken,
                                      long technicianId, String assetCode, String faultTypeCode,
                                      String description) throws Exception {
        long workOrderId = createManualOrder(operatorToken, assetCode, faultTypeCode, description, false);
        dispatchOrder(supervisorToken, workOrderId, technicianId);
        HttpResponse<String> accept = postJson("/api/work-orders/" + workOrderId + "/accept",
                null, technicianToken, nextKey("mysql-accept"), Map.of());
        assertThat(accept.statusCode()).isEqualTo(200);
        return workOrderId;
    }

    private long createManualOrder(String reporterToken, String assetCode, String faultTypeCode,
                                   String description) throws Exception {
        return createManualOrder(reporterToken, assetCode, faultTypeCode, description, false);
    }

    private long createManualOrder(String reporterToken, String assetCode, String faultTypeCode,
                                   String description, boolean downtime) throws Exception {
        long equipmentId = equipmentId(assetCode);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("equipment_id", equipmentId);
        body.put("fault_type_code", faultTypeCode);
        body.put("description", description);
        body.put("is_downtime", downtime);
        HttpResponse<String> response = postJson("/api/work-orders",
                jsonMapper.writeValueAsString(body), reporterToken, nextKey("mysql-create"), Map.of());
        assertThat(response.statusCode()).isEqualTo(201);
        return ((Number) json(response).get("work_order_id")).longValue();
    }

    private void dispatchOrder(String supervisorToken, long workOrderId, long technicianId) throws Exception {
        HttpResponse<String> dispatch = postJson("/api/work-orders/" + workOrderId + "/dispatch",
                "{\"technician_id\":" + technicianId + "}", supervisorToken,
                nextKey("mysql-dispatch"), Map.of());
        assertThat(dispatch.statusCode()).isEqualTo(200);
    }

    private void cleanupBusinessRows() {
        jdbcTemplate.update("delete from stock_movement");
        jdbcTemplate.update("delete from spare_part_reservation");
        jdbcTemplate.update("update spare_part set on_hand_quantity = 0, reserved_quantity = 0, "
                + "issued_quantity = 0, returned_quantity = 0");
        jdbcTemplate.update("delete from repair_record");
        jdbcTemplate.update("delete from repair_cycle");
        jdbcTemplate.update("delete from work_order_pause");
        jdbcTemplate.update("delete from safety_permit_check");
        jdbcTemplate.update("delete from safety_permit");
        jdbcTemplate.update("delete from work_order_source_event");
        jdbcTemplate.update("delete from work_order_status_history");
        jdbcTemplate.update("delete from downtime_work_order");
        jdbcTemplate.update("delete from downtime");
        jdbcTemplate.update("delete from equipment_event");
        jdbcTemplate.update("delete from idempotency_record");
        jdbcTemplate.update("delete from audit_log");
        jdbcTemplate.update("delete from work_order");
        jdbcTemplate.update("delete from work_order_no_seq");
        jdbcTemplate.update("delete from `user` where username in ('technician2', 'operator2', 'supervisor2')");
        jdbcTemplate.update("update equipment set status = 'running'");
    }

    private void insertUser(String username, String displayName, String role, String workshop) {
        jdbcTemplate.update("insert into `user` "
                        + "(username, password_hash, display_name, role, workshop, enabled) "
                        + "select ?, password_hash, ?, ?, ?, 1 from `user` where username = 'technician1'",
                username, displayName, role, workshop);
    }

    private String nextKey(String prefix) {
        return prefix + "-" + String.format("%04d", keySequence.incrementAndGet());
    }

    private String startBody(int expectedPermitVersion) {
        return "{\"expected_permit_version\":" + expectedPermitVersion + "}";
    }

    private Map<String, Object> check(String code, boolean satisfied, String evidence) {
        Map<String, Object> check = new LinkedHashMap<>();
        check.put("check_code", code);
        check.put("satisfied", satisfied);
        if (evidence != null) {
            check.put("evidence", evidence);
        }
        return check;
    }

    private List<Map<String, Object>> fullSatisfiedChecks() {
        List<Map<String, Object>> checks = new ArrayList<>();
        for (String code : FULL_BLOCKING) {
            checks.add(check(code, true, code + "-证据"));
        }
        return checks;
    }

    private String fullConfirmBody(int expectedVersion, List<Map<String, Object>> checks) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("expected_version", expectedVersion);
        body.put("checks", checks);
        return jsonMapper.writeValueAsString(body);
    }

    private String cConfirmBody(int expectedVersion, boolean satisfied, String evidence) {
        return fullConfirmBody(expectedVersion, List.of(check("loto", satisfied, evidence)));
    }

    private Map<String, Object> decision(String code, String decision, String comment) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("check_code", code);
        item.put("decision", decision);
        if (comment != null) {
            item.put("comment", comment);
        }
        return item;
    }

    private String reviewBody(int expectedVersion, List<Map<String, Object>> decisions) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("expected_version", expectedVersion);
        body.put("decisions", decisions);
        return jsonMapper.writeValueAsString(body);
    }

    private String repairRecordBody(String cause, String measures, String testResult, String laborHours) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("cause", cause);
        body.put("measures", measures);
        body.put("test_result", testResult);
        body.put("labor_hours", laborHours);
        return jsonMapper.writeValueAsString(body);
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

    private HttpResponse<String> postJson(String path, String body, String bearerToken,
                                          String idempotencyKey, Map<String, String> headers) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(
                URI.create("http://localhost:" + port + path));
        if (body == null) {
            builder.POST(HttpRequest.BodyPublishers.noBody());
        } else {
            builder.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body));
        }
        if (idempotencyKey != null) {
            builder.header("Idempotency-Key", idempotencyKey);
        }
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        headers.forEach(builder::header);
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> putJson(String path, String body, String bearerToken,
                                         String idempotencyKey, Map<String, String> headers) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(
                URI.create("http://localhost:" + port + path));
        if (body == null) {
            builder.PUT(HttpRequest.BodyPublishers.noBody());
        } else {
            builder.header("Content-Type", "application/json")
                    .PUT(HttpRequest.BodyPublishers.ofString(body));
        }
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
    private Map<String, Object> map(Object value) {
        return (Map<String, Object>) value;
    }

    private int countWhere(String table, String condition) {
        Integer value = jdbcTemplate.queryForObject(
                "select count(*) from " + table + " where " + condition, Integer.class);
        return value == null ? 0 : value;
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

    @TestConfiguration(proxyBeanMethods = false)
    static class TestClockConfig {

        @Bean
        @Primary
        MutableClock mutableClock() {
            return new MutableClock(T0, ZoneOffset.UTC);
        }
    }
}
