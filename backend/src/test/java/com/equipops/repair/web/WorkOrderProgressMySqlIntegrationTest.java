package com.equipops.repair.web;

import static com.equipops.testsupport.TestValues.*;
import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import com.equipops.repair.WorkOrderProgressService;
import com.equipops.shared.canonical.HashService;
import com.equipops.shared.idempotency.CommandResult;
import com.equipops.shared.idempotency.IdempotencyRequest;
import com.equipops.shared.idempotency.IdempotentCommandExecutor;
import com.equipops.shared.idempotency.JdbcIdempotencyStore;
import com.equipops.shared.idempotency.SpringIdempotencyTransactionRunner;
import com.equipops.shared.security.Role;
import com.equipops.testsupport.MutableClock;
import com.equipops.testsupport.MySqlTestSupport;
import com.equipops.testsupport.OwnerExpiringIdempotencyStore;
import com.equipops.workorder.WorkOrderActor;
import com.equipops.testsupport.JdbcRowAssertions;
import com.equipops.testsupport.JsonAssertions;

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
class WorkOrderProgressMySqlIntegrationTest extends MySqlTestSupport {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");
    private static final Instant T1 = T0.plus(Duration.ofMinutes(5));
    private static final Instant T2 = T0.plus(Duration.ofMinutes(10));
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

    @Autowired
    private MutableClock clock;

    @Autowired
    private WorkOrderProgressService workOrderProgressService;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @BeforeEach
    void resetDatabaseAndClock() throws Exception {
        clock.setInstant(T0);
        keySequence.set(0);
        cleanupBusinessRows();
        seedDatabase();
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
        assertError(missingStartKey, 400, "IDEMPOTENCY_KEY_REQUIRED");

        HttpResponse<String> started = postJson(startPath, startBody, technicianToken,
                "mysql-start-0001", Map.of("X-Trace-Id", "trace-mysql-start-0001"));
        assertThat(started.statusCode()).isEqualTo(200);
        assertThat(started.headers().firstValue("Idempotent-Replay")).isEmpty();
        Map<String, Object> startedBody = json(started);
        assertWorkOrderEnvelope(startedBody, workOrderId, "in_progress",
                "2026-12-17T01:00:00Z", "repair_cycle");
        assertThat(startedBody.get("order_no")).isEqualTo("WO-20261217-0001");
        Map<String, Object> startedCycle = map(startedBody.get("repair_cycle"));
        long cycleId = longValue(startedCycle, "id");
        assertThat(startedCycle.keySet()).containsExactlyInAnyOrder(
                "id", "work_order_id", "cycle_no", "started_at", "ended_at",
                "pause_seconds", "is_rework", "created_at", "repair_record");
        assertThat(intValue(startedCycle, "cycle_no")).isEqualTo(1);
        assertThat(longValue(startedCycle, "pause_seconds")).isZero();
        assertThat(startedCycle)
                .containsEntry("started_at", "2026-12-17T01:00:00Z")
                .containsEntry("ended_at", null)
                .containsEntry("is_rework", false)
                .containsEntry("created_at", "2026-12-17T01:00:00Z")
                .containsEntry("repair_record", null);

        Map<String, Object> workOrderRow = workOrderRow(workOrderId);
        assertThat(workOrderRow.get("status")).isEqualTo("in_progress");
        assertThat(timestamp(workOrderRow.get("start_repair_at"))).isEqualTo(T0);
        assertThat(timestamp(workOrderRow.get("updated_at"))).isEqualTo(T0);
        assertThat(timestamp(workOrderRow.get("accepted_at"))).isEqualTo(T0);
        assertThat(workOrderRow).containsEntry("pause_started_at", null);
        assertThat(workOrderRow).containsEntry("submit_acceptance_at", null);
        assertThat(workOrderRow).containsEntry("first_submitted_at", null);

        List<Map<String, Object>> cycleRows = jdbcTemplate.queryForList(
                "select * from repair_cycle where work_order_id = ? order by cycle_no asc", workOrderId);
        assertThat(cycleRows).hasSize(1);
        Map<String, Object> cycleRow = cycleRows.getFirst();
        assertThat(longValue(cycleRow, "id")).isEqualTo(cycleId);
        assertThat(cycleRow.get("cycle_no")).isEqualTo(1);
        assertThat(timestamp(cycleRow.get("started_at"))).isEqualTo(T0);
        assertThat(cycleRow).containsEntry("ended_at", null);
        assertThat(longValue(cycleRow, "pause_seconds")).isZero();
        JdbcRowAssertions.assertBooleanColumn(cycleRow, "is_rework", false);
        assertThat(timestamp(cycleRow.get("created_at"))).isEqualTo(T0);

        Map<String, Object> equipmentRow = equipmentRow(equipmentId("CP-01-001"));
        assertThat(equipmentRow.get("status")).isEqualTo("maintenance");
        assertThat(timestamp(equipmentRow.get("updated_at"))).isEqualTo(T0);

        List<Map<String, Object>> historyRows = historyRows(workOrderId);
        assertThat(historyRows).hasSize(4);
        assertThat(historyRows.stream().map(row -> row.get("to_status")).toList())
                .containsExactly("pending_dispatch", "assigned", "accepted", "in_progress");
        Map<String, Object> lastHistory = historyRows.get(3);
        assertThat(lastHistory.get("from_status")).isEqualTo("accepted");
        assertThat(longValue(lastHistory, "operator_id")).isEqualTo(technicianId);
        assertThat(timestamp(lastHistory.get("entered_at"))).isEqualTo(T0);
        assertThat(lastHistory).containsEntry("left_at", null);
        assertThat(timestamp(historyRows.get(2).get("left_at"))).isEqualTo(T0);

        Map<String, Object> startAudit = auditRow("work_order.started", workOrderId);
        assertAuditRowHeader(startAudit, technicianId, "technician", "trace-mysql-start-0001", T0);
        assertThat((String) startAudit.get("ip")).isNotBlank();
        assertThat(parseJson(startAudit.get("before"))).containsEntry("status", "accepted");
        Map<String, Object> startAfter = parseJson(startAudit.get("after"));
        assertThat(startAfter.keySet()).containsExactlyInAnyOrder(
                "status", "repair_cycle_id", "cycle_no", "is_rework",
                "permit_version", "start_repair_at");
        assertThat(longValue(startAfter, "repair_cycle_id")).isEqualTo(cycleId);
        assertThat(startAfter)
                .containsEntry("status", "in_progress")
                .containsEntry("cycle_no", 1)
                .containsEntry("is_rework", false)
                .containsEntry("permit_version", 2)
                .containsEntry("start_repair_at", "2026-12-17T01:00:00Z");

        Map<String, Object> startIdempotency = idempotencyRow(
                technicianId, "POST /api/work-orders/{id}/start", "mysql-start-0001");
        assertThat(startIdempotency.get("state")).isEqualTo("completed");
        assertThat(startIdempotency.get("request_hash")).isEqualTo(
                HashService.requestHash("POST", startPath, null, startBody));
        assertThat(intValue(startIdempotency, "response_status")).isEqualTo(200);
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
        assertError(startConflict, 409, "IDEMPOTENCY_KEY_CONFLICT");

        String recordPath = "/api/work-orders/" + workOrderId + "/repair-record";
        String firstBody = repairRecordBody("电机过热", "更换轴承并润滑", "运行30分钟温度正常", "1.50");
        HttpResponse<String> missingRecordKey = putJson(recordPath, firstBody, technicianToken, null, Map.of());
        assertError(missingRecordKey, 400, "IDEMPOTENCY_KEY_REQUIRED");

        HttpResponse<String> saved = putJson(recordPath, firstBody, technicianToken,
                "mysql-record-0001", Map.of("X-Trace-Id", "trace-mysql-record-0001"));
        assertThat(saved.statusCode()).isEqualTo(200);
        Map<String, Object> savedBody = json(saved);
        assertThat(savedBody.keySet()).containsExactlyInAnyOrder(
                "work_order_id", "order_no", "status", "updated_at", "repair_record");
        assertThat(savedBody)
                .containsEntry("status", "in_progress")
                .containsEntry("updated_at", "2026-12-17T01:00:00Z");
        Map<String, Object> savedRecord = map(savedBody.get("repair_record"));
        long recordId = longValue(savedRecord, "id");
        assertThat(longValue(savedRecord, "repair_cycle_id")).isEqualTo(cycleId);
        assertThat(longValue(savedRecord, "submitted_by")).isEqualTo(technicianId);
        assertThat(savedRecord)
                .containsEntry("labor_hours", "1.50")
                .containsEntry("submitted_at", "2026-12-17T01:00:00Z")
                .containsEntry("created_at", "2026-12-17T01:00:00Z")
                .containsEntry("updated_at", "2026-12-17T01:00:00Z");

        Map<String, Object> recordRow = jdbcTemplate.queryForMap(
                "select * from repair_record where id = ?", recordId);
        assertThat(longValue(recordRow, "work_order_id")).isEqualTo(workOrderId);
        assertThat(longValue(recordRow, "repair_cycle_id")).isEqualTo(cycleId);
        assertThat(longValue(recordRow, "submitted_by")).isEqualTo(technicianId);
        assertThat(recordRow)
                .containsEntry("cause", "电机过热")
                .containsEntry("measures", "更换轴承并润滑")
                .containsEntry("test_result", "运行30分钟温度正常")
                .containsEntry("labor_hours", new BigDecimal("1.50"));
        assertThat(timestamp(recordRow.get("submitted_at"))).isEqualTo(T0);
        assertThat(timestamp(recordRow.get("created_at"))).isEqualTo(T0);
        assertThat(timestamp(recordRow.get("updated_at"))).isEqualTo(T0);

        Map<String, Object> recordAudit = firstAudit("work_order.repair_record_saved", workOrderId);
        assertAuditRowHeader(recordAudit, technicianId, "technician", "trace-mysql-record-0001", T0);
        assertThat(recordAudit).containsEntry("before", null);
        Map<String, Object> recordAfter = parseJson(recordAudit.get("after"));
        assertThat(recordAfter.keySet()).containsExactlyInAnyOrder(
                "repair_record_id", "repair_cycle_id", "cycle_no", "cause",
                "measures", "test_result", "labor_hours");
        assertThat(longValue(recordAfter, "repair_record_id")).isEqualTo(recordId);
        assertThat(longValue(recordAfter, "repair_cycle_id")).isEqualTo(cycleId);
        assertThat(recordAfter)
                .containsEntry("cycle_no", 1)
                .containsEntry("cause", "电机过热")
                .containsEntry("measures", "更换轴承并润滑")
                .containsEntry("test_result", "运行30分钟温度正常")
                .containsEntry("labor_hours", "1.50");

        Map<String, Object> recordIdempotency = idempotencyRow(
                technicianId, "PUT /api/work-orders/{id}/repair-record", "mysql-record-0001");
        assertThat(recordIdempotency.get("state")).isEqualTo("completed");
        assertThat(recordIdempotency.get("request_hash")).isEqualTo(
                HashService.requestHash("PUT", recordPath, null, firstBody));
        assertThat(intValue(recordIdempotency, "response_status")).isEqualTo(200);
        assertThat(longValue(map(parseJson(recordIdempotency.get("response_body"))
                .get("repair_record")), "id")).isEqualTo(recordId);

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
        assertError(recordConflict, 409, "IDEMPOTENCY_KEY_CONFLICT");

        clock.setInstant(T1);
        HttpResponse<String> updated = putJson(recordPath,
                repairRecordBody("电机过热", "更换轴承、润滑并复测", "运行1小时温度正常", "2.25"),
                technicianToken, "mysql-record-0002", Map.of("X-Trace-Id", "trace-mysql-record-0002"));
        assertThat(updated.statusCode()).isEqualTo(200);
        Map<String, Object> updatedRecord = map(json(updated).get("repair_record"));
        assertThat(longValue(updatedRecord, "id")).isEqualTo(recordId);
        assertThat(updatedRecord)
                .containsEntry("labor_hours", "2.25")
                .containsEntry("created_at", "2026-12-17T01:00:00Z")
                .containsEntry("submitted_at", "2026-12-17T01:05:00Z")
                .containsEntry("updated_at", "2026-12-17T01:05:00Z");
        assertThat(countWhere("repair_record", "work_order_id = " + workOrderId)).isEqualTo(1);

        Map<String, Object> updatedRow = jdbcTemplate.queryForMap(
                "select * from repair_record where id = ?", recordId);
        assertThat(updatedRow)
                .containsEntry("measures", "更换轴承、润滑并复测")
                .containsEntry("labor_hours", new BigDecimal("2.25"));
        assertThat(timestamp(updatedRow.get("created_at"))).isEqualTo(T0);
        assertThat(timestamp(updatedRow.get("submitted_at"))).isEqualTo(T1);
        assertThat(timestamp(updatedRow.get("updated_at"))).isEqualTo(T1);

        List<Map<String, Object>> recordAudits = auditRows("work_order.repair_record_saved", workOrderId);
        assertThat(recordAudits).hasSize(2);
        Map<String, Object> updateAudit = recordAudits.get(1);
        assertThat(timestamp(updateAudit.get("created_at"))).isEqualTo(T1);
        Map<String, Object> updateBefore = parseJson(updateAudit.get("before"));
        assertThat(updateBefore.keySet()).containsExactlyInAnyOrder(
                "repair_record_id", "repair_cycle_id", "cycle_no", "cause",
                "measures", "test_result", "labor_hours");
        assertThat(longValue(updateBefore, "repair_record_id")).isEqualTo(recordId);
        assertThat(updateBefore)
                .containsEntry("cause", "电机过热")
                .containsEntry("measures", "更换轴承并润滑")
                .containsEntry("labor_hours", "1.50");
        Map<String, Object> updateAfter = parseJson(updateAudit.get("after"));
        assertThat(updateAfter)
                .containsEntry("measures", "更换轴承、润滑并复测")
                .containsEntry("labor_hours", "2.25");

        String longCause = "😀".repeat(600);
        String longTestResult = "测".repeat(600);
        HttpResponse<String> longText = putJson(recordPath,
                repairRecordBody(longCause, "更换部件", longTestResult, "0.50"),
                technicianToken, "mysql-record-0003", Map.of());
        assertThat(longText.statusCode()).isEqualTo(200);
        Map<String, Object> longRecord = map(json(longText).get("repair_record"));
        assertThat(longRecord)
                .containsEntry("cause", longCause)
                .containsEntry("test_result", longTestResult);
        Map<String, Object> longAudit = latestAudit("work_order.repair_record_saved", workOrderId);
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
        long firstCycleId = longValue(map(json(firstStart).get("repair_cycle")), "id");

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

        List<Map<String, Object>> historyBeforeFailures = historyRows(firstOrderId);
        assertThat(historyBeforeFailures).hasSize(4);
        assertThat(countWhere("repair_cycle", "work_order_id = " + firstOrderId)).isEqualTo(1);
        assertThat(countWhere("safety_permit", "work_order_id = " + firstOrderId)).isEqualTo(3);
        assertThat(countWhere("audit_log",
                "action = 'work_order.started' and object_id = " + firstOrderId)).isEqualTo(1);

        HttpResponse<String> oldVersionStart = postJson(firstStartPath, startBody(2), technicianToken,
                "mysql-rework-old-0001", Map.of());
        assertError(oldVersionStart, 409, "PERMIT_VERSION_CONFLICT");
        assertReturnedOrderUnchanged(firstOrderId, historyBeforeFailures, submitAt, T1);
        assertStartRejectedAudit(latestStartRejectedAudit(firstOrderId),
                "returned", "PERMIT_VERSION_CONFLICT", 2, 3, "HOLD");

        HttpResponse<String> reworkHoldStart = postJson(firstStartPath, startBody(3), technicianToken,
                "mysql-rework-hold-0001", Map.of());
        assertError(reworkHoldStart, 409, "SAFETY_PERMIT_NOT_RELEASED");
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
        assertThat(resetPermit4)
                .containsEntry("version", 4)
                .containsEntry("result", "APPROVAL_REQUIRED");
        HttpResponse<String> resetReview = postJson(
                "/api/work-orders/" + firstOrderId + "/safety-permits/review",
                reviewBody(4, List.of(
                        decision("shutdown_window", "approve", null),
                        decision("emergency_work_escalation", "approve", null))),
                supervisorToken, "mysql-rework-review-0001", Map.of());
        assertThat(resetReview.statusCode()).isEqualTo(200);
        Map<String, Object> resetPermit5 = map(json(resetReview).get("permit"));
        assertThat(resetPermit5)
                .containsEntry("version", 5)
                .containsEntry("result", "RELEASE");

        HttpResponse<String> reworkStart = postJson(firstStartPath, startBody(5), technicianToken,
                "mysql-rework-start-0001", Map.of("X-Trace-Id", "trace-mysql-rework-0001"));
        assertThat(reworkStart.statusCode()).isEqualTo(200);
        Map<String, Object> reworkCycle = map(json(reworkStart).get("repair_cycle"));
        assertThat(intValue(reworkCycle, "cycle_no")).isEqualTo(2);
        assertThat(longValue(reworkCycle, "pause_seconds")).isZero();
        assertThat(reworkCycle)
                .containsEntry("is_rework", true)
                .containsEntry("started_at", "2026-12-17T01:10:00Z")
                .containsEntry("ended_at", null);

        List<Map<String, Object>> reworkCycles = jdbcTemplate.queryForList(
                "select * from repair_cycle where work_order_id = ? order by cycle_no asc", firstOrderId);
        assertThat(reworkCycles).hasSize(2);
        assertThat(reworkCycles.get(0).get("cycle_no")).isEqualTo(1);
        assertThat(timestamp(reworkCycles.get(0).get("ended_at"))).isEqualTo(T1);
        Map<String, Object> cycle2Row = reworkCycles.get(1);
        assertThat(cycle2Row.get("cycle_no")).isEqualTo(2);
        JdbcRowAssertions.assertBooleanColumn(cycle2Row, "is_rework", true);
        assertThat(timestamp(cycle2Row.get("started_at"))).isEqualTo(T2);
        assertThat(timestamp(cycle2Row.get("started_at")))
                .isAfter(timestamp(reworkCycles.get(0).get("ended_at")));
        assertThat(cycle2Row).containsEntry("ended_at", null);
        assertThat(longValue(cycle2Row, "pause_seconds")).isZero();
        Map<String, Object> reworkOrderRow = workOrderRow(firstOrderId);
        assertThat(timestamp(reworkOrderRow.get("start_repair_at"))).isEqualTo(T2);
        assertThat(timestamp(reworkOrderRow.get("submit_acceptance_at"))).isEqualTo(submitAt);
        assertThat(timestamp(reworkOrderRow.get("first_submitted_at"))).isEqualTo(submitAt);
        assertThat(timestamp(reworkOrderRow.get("accepted_acceptance_at"))).isEqualTo(T1);
        Map<String, Object> reworkAudit = latestAudit("work_order.started", firstOrderId);
        assertThat(parseJson(reworkAudit.get("before"))).containsEntry("status", "returned");
        Map<String, Object> reworkAfter = parseJson(reworkAudit.get("after"));
        assertThat(reworkAfter)
                .containsEntry("cycle_no", 2)
                .containsEntry("is_rework", true)
                .containsEntry("permit_version", 5)
                .containsEntry("start_repair_at", "2026-12-17T01:10:00Z");
        List<Map<String, Object>> reworkHistory = historyRows(firstOrderId);
        assertThat(reworkHistory).hasSize(5);
        assertThat(timestamp(reworkHistory.get(3).get("left_at"))).isEqualTo(T2);
        Map<String, Object> lastReworkHistory = reworkHistory.getLast();
        assertThat(lastReworkHistory.get("from_status")).isEqualTo("returned");
        assertThat(lastReworkHistory.get("to_status")).isEqualTo("in_progress");
        assertThat(lastReworkHistory).containsEntry("left_at", null);

        long noPermitOrderId = prepareAcceptedOrder(operatorToken, supervisorToken, technicianToken,
                technicianId, "CP-01-003", "overheat", "无许可");
        String noPermitStart = "/api/work-orders/" + noPermitOrderId + "/start";
        HttpResponse<String> zeroExpected = postJson(noPermitStart, startBody(0), technicianToken,
                "mysql-gate-0001", Map.of());
        assertStartGateRejected(zeroExpected, noPermitOrderId, "SAFETY_PERMIT_NOT_RELEASED",
                0, 0, null, 1);
        HttpResponse<String> oneExpected = postJson(noPermitStart, startBody(1), technicianToken,
                "mysql-gate-0002", Map.of());
        assertStartGateRejected(oneExpected, noPermitOrderId, "PERMIT_VERSION_CONFLICT",
                1, 0, null, 2);

        long cHoldOrderId = prepareAcceptedOrder(operatorToken, supervisorToken, technicianToken,
                technicianId, "CP-01-002", "overheat", "C 类阻断");
        String cHoldConfirm = "/api/work-orders/" + cHoldOrderId + "/safety-confirmations";
        assertThat(postJson(cHoldConfirm, cConfirmBody(0, false, "未挂牌"), technicianToken,
                "mysql-gate-0003", Map.of()).statusCode()).isEqualTo(200);
        HttpResponse<String> holdStart = postJson("/api/work-orders/" + cHoldOrderId + "/start",
                startBody(1), technicianToken, "mysql-gate-0004", Map.of());
        assertStartGateRejected(holdStart, cHoldOrderId, "SAFETY_PERMIT_NOT_RELEASED",
                1, 1, "HOLD", 1);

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
        assertStartGateRejected(cMismatch, cFlowOrderId, "PERMIT_VERSION_CONFLICT",
                1, 2, "HOLD", 1);
        HttpResponse<String> cNotReleased = postJson(cFlowStart, startBody(2), technicianToken,
                "mysql-gate-0008", Map.of());
        assertStartGateRejected(cNotReleased, cFlowOrderId, "SAFETY_PERMIT_NOT_RELEASED",
                2, 2, "HOLD", 2);
        assertThat(postJson(cFlowConfirm, cConfirmBody(2, true, "再次挂牌"), technicianToken,
                "mysql-gate-0009", Map.of()).statusCode()).isEqualTo(200);
        HttpResponse<String> cStarted = postJson(cFlowStart, startBody(3), technicianToken,
                "mysql-gate-0010", Map.of());
        assertThat(cStarted.statusCode()).isEqualTo(200);
        assertThat(equipmentStatus(equipmentId("CP-01-002"))).isEqualTo("running");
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
        assertStartGateRejected(approvalStart, approvalOrderId, "SAFETY_PERMIT_NOT_RELEASED",
                2, 2, "APPROVAL_REQUIRED", 1);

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
        assertError(otherTechnicianStart, 404, "NOT_FOUND");
        HttpResponse<String> missingStartKey = postJson(acceptedForOtherStart, startBody(1),
                technicianToken, null, Map.of());
        assertError(missingStartKey, 400, "IDEMPOTENCY_KEY_REQUIRED");
        assertValidationRejected(List.of("{}", "{\"expected_permit_version\":-1}",
                        "{\"expected_permit_version\":2,\"extra\":true}", "{"),
                false, acceptedForOtherStart, technicianToken, "mysql-invalid-start-0001");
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
        assertError(assignedStart, 409, "INVALID_TRANSITION");
        List<Map<String, Object>> rejected = auditRows("work_order.transition_rejected", assignedOrderId);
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
        assertError(recordMissingKey, 400, "IDEMPOTENCY_KEY_REQUIRED");

        long acceptedOrderId = prepareAcceptedOrder(supervisorToken, supervisorToken, technicianToken,
                technicianId, "CP-02-001", "noise", "未开工");
        HttpResponse<String> recordWrongState = putJson(
                "/api/work-orders/" + acceptedOrderId + "/repair-record",
                repairRecordBody("原因", "措施", "结果", "1.00"), technicianToken,
                "mysql-rec-state-0001", Map.of());
        assertError(recordWrongState, 409, "INVALID_TRANSITION");
        List<Map<String, Object>> recordRejected =
                auditRows("work_order.transition_rejected", acceptedOrderId);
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
        assertValidationRejected(invalidRecordBodies, true, reworkRecordPath, technicianToken,
                "mysql-rec-invalid-0001");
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
        long cycle2Id = longValue(cycle2Row, "id");
        Map<String, Object> savedReworkRecord = jdbcTemplate.queryForMap(
                "select * from repair_record where repair_cycle_id = ?", cycle2Id);
        assertThat(longValue(savedReworkRecord, "work_order_id")).isEqualTo(firstOrderId);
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

        List<HttpResponse<String>> responses = runConcurrently(2, index -> index == 0
                ? () -> postJson(startPath, startBody, technicianToken, "mysql-c13-start-0001", Map.of())
                : () -> postJson(confirmPath, confirmBody, technicianToken,
                        "mysql-c13-confirm-0001", Map.of()));
        HttpResponse<String> startResponse = responses.get(0);
        HttpResponse<String> confirmResponse = responses.get(1);

        String status = orderStatus(workOrderId);
        Map<String, Object> latestPermit = jdbcTemplate.queryForMap(
                "select version, result from safety_permit where work_order_id = ? "
                        + "order by version desc limit 1", workOrderId);
        if ("in_progress".equals(status)) {
            assertThat(startResponse.statusCode()).isEqualTo(200);
            assertThat(confirmResponse.statusCode()).isEqualTo(200);
            assertThat(intValue(latestPermit, "version")).isEqualTo(3);
            assertThat(latestPermit.get("result")).isEqualTo("APPROVAL_REQUIRED");
            assertThat(countWhere("repair_cycle", "work_order_id = " + workOrderId)).isEqualTo(1);
            assertThat(countWhere("audit_log",
                    "action = 'work_order.started' and object_id = " + workOrderId)).isEqualTo(1);
            assertThat(countWhere("audit_log",
                    "action = 'work_order.safety_confirmed' and object_id = " + workOrderId)).isEqualTo(2);
        } else {
            assertThat(status).isEqualTo("accepted");
            assertThat(confirmResponse.statusCode()).isEqualTo(200);
            assertThat(startResponse.statusCode()).isEqualTo(409);
            assertThat(json(startResponse).get("code")).isEqualTo("PERMIT_VERSION_CONFLICT");
            assertThat(intValue(latestPermit, "version")).isEqualTo(3);
            assertThat(latestPermit.get("result")).isEqualTo("APPROVAL_REQUIRED");
            assertThat(countWhere("repair_cycle", "work_order_id = " + workOrderId)).isZero();
            assertThat(countWhere("audit_log",
                    "action = 'work_order.started' and object_id = " + workOrderId)).isZero();
            assertThat(countWhere("audit_log",
                    "action = 'work_order.safety_confirmed' and object_id = " + workOrderId)).isEqualTo(2);
        }
        assertThat(countWhere("repair_cycle", "work_order_id = " + workOrderId)).isLessThanOrEqualTo(1);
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
        assertThat(longValue(links.getFirst(), "work_order_id")).isEqualTo(downtimeOrderId);
        assertThat(links.getFirst().get("relation_type")).isEqualTo("primary");
        assertThat(equipmentStatus(equipmentId)).isEqualTo("down");

        dispatchOrder(supervisorToken, nonDowntimeOrderId, technicianId);
        acceptOrder(technicianToken, nonDowntimeOrderId);
        confirmAndReleaseOrder(supervisorToken, technicianToken, nonDowntimeOrderId);
        HttpResponse<String> nonDowntimeStart = postJson(
                "/api/work-orders/" + nonDowntimeOrderId + "/start", startBody(2),
                technicianToken, "mysql-maintenance-0001", Map.of());
        assertThat(nonDowntimeStart.statusCode()).isEqualTo(200);
        assertThat(equipmentStatus(equipmentId)).isEqualTo("down");
        assertThat(countWhere("repair_cycle", "work_order_id = " + nonDowntimeOrderId)).isEqualTo(1);

        dispatchOrder(supervisorToken, downtimeOrderId, technicianId);
        acceptOrder(technicianToken, downtimeOrderId);
        confirmAndReleaseOrder(supervisorToken, technicianToken, downtimeOrderId);
        HttpResponse<String> downtimeStart = postJson(
                "/api/work-orders/" + downtimeOrderId + "/start", startBody(2),
                technicianToken, "mysql-maintenance-0002", Map.of());
        assertThat(downtimeStart.statusCode()).isEqualTo(200);
        assertThat(equipmentStatus(equipmentId)).isEqualTo("maintenance");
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
        long partId = partId("SP-FILTER-001");
        long equipmentId = equipmentId("CP-01-002");
        long workOrderId = createManualOrder(operatorToken, "CP-01-002", "noise", "已接单缺备件", true);

        dispatchOrder(supervisorToken, workOrderId, technicianId);
        acceptOrder(technicianToken, workOrderId);
        HttpResponse<String> confirm = postJson(
                "/api/work-orders/" + workOrderId + "/safety-confirmations",
                cConfirmBody(0, true, "已挂牌"), technicianToken, "mysql-pause-confirm-0001", Map.of());
        assertThat(confirm.statusCode()).isEqualTo(200);
        assertThat(map(json(confirm).get("permit")).get("result")).isEqualTo("RELEASE");
        assertThat(equipmentStatus(equipmentId)).isEqualTo("down");
        assertThat(activeDowntimeStatus(equipmentId)).isEqualTo("active");

        HttpResponse<String> insufficient = postJson("/api/work-orders/" + workOrderId + "/reservations",
                reserveBody(partId, "1.00"), technicianToken, "mysql-pause-reserve-0001", Map.of());
        assertError(insufficient, 409, "INSUFFICIENT_STOCK");
        assertThat(countWhere("spare_part_reservation", "work_order_id = " + workOrderId)).isZero();

        String pausePath = "/api/work-orders/" + workOrderId + "/pause";
        String partsJson = "\"parts\":[{\"part_id\":" + partId + ",\"quantity\":\"1.00\"}]";
        String pauseBody = "{\"reason\":\"waiting_parts\",\"note\":\"缺滤芯\"," + partsJson + "}";
        HttpResponse<String> missingPauseKey = postJson(pausePath, pauseBody, technicianToken, null, Map.of());
        assertError(missingPauseKey, 400, "IDEMPOTENCY_KEY_REQUIRED");
        assertValidationRejected(List.of("{}", "{\"reason\":\"other\"}",
                        "{\"reason\":\"waiting_parts\",\"note\":123," + partsJson + "}",
                        "{\"reason\":\"waiting_parts\",\"note\":\"" + "中".repeat(201) + "\"," + partsJson + "}",
                        "{\"reason\":\"waiting_parts\",\"extra\":1," + partsJson + "}",
                        "{\"reason\":\"waiting_parts\",\"note\":\"缺滤芯\"}",
                        "{\"reason\":\"waiting_parts\",\"note\":\"缺滤芯\",\"parts\":[]}",
                        "{\"reason\":\"waiting_parts\",\"note\":\"缺滤芯\",\"parts\":[{\"part_id\":"
                                + partId + ",\"quantity\":\"1.00\"},{\"part_id\":" + partId
                                + ",\"quantity\":\"2.00\"}]}"),
                false, pausePath, technicianToken, "mysql-pause-invalid-0001");
        assertThat(countWhere("work_order_pause", "work_order_id = " + workOrderId)).isZero();
        assertThat(countWhere("audit_log",
                "action = 'work_order.paused' and object_id = " + workOrderId)).isZero();

        HttpResponse<String> paused = postJson(pausePath, pauseBody, technicianToken,
                "mysql-pause-0001", Map.of("X-Trace-Id", "trace-mysql-pause-0001"));
        assertThat(paused.statusCode()).isEqualTo(200);
        Map<String, Object> pausedBody = json(paused);
        assertWorkOrderEnvelope(pausedBody, workOrderId, "paused",
                "2026-12-17T01:00:00Z", "pause_id", "parts");
        long pauseId = longValue(pausedBody, "pause_id");

        Map<String, Object> orderAfterPause = workOrderRow(workOrderId);
        assertThat(orderAfterPause.get("status")).isEqualTo("paused");
        assertThat(orderAfterPause.get("paused_from_status")).isEqualTo("accepted");
        assertThat(orderAfterPause.get("pause_reason")).isEqualTo("waiting_parts");
        assertThat(orderAfterPause.get("pause_note")).isEqualTo("缺滤芯");
        assertThat(timestamp(orderAfterPause.get("pause_started_at"))).isEqualTo(T0);
        assertThat(orderAfterPause).containsEntry("pause_ended_at", null);
        assertThat(orderAfterPause).containsEntry("start_repair_at", null);
        assertThat(timestamp(orderAfterPause.get("accepted_at"))).isEqualTo(T0);
        assertThat(timestamp(orderAfterPause.get("updated_at"))).isEqualTo(T0);
        Map<String, Object> pauseRow = workOrderPauseRow(pauseId);
        assertThat(longValue(pauseRow, "work_order_id")).isEqualTo(workOrderId);
        assertThat(pauseRow)
                .containsEntry("paused_from_status", "accepted")
                .containsEntry("reason", "waiting_parts")
                .containsEntry("note", "缺滤芯")
                .containsEntry("ended_at", null)
                .containsEntry("duration_seconds", null);
        assertThat(timestamp(pauseRow.get("started_at"))).isEqualTo(T0);
        assertThat(timestamp(pauseRow.get("created_at"))).isEqualTo(T0);

        List<Map<String, Object>> historyAfterPause = historyRows(workOrderId);
        assertThat(historyAfterPause).hasSize(4);
        assertThat(historyAfterPause.stream().map(row -> row.get("to_status")).toList())
                .containsExactly("pending_dispatch", "assigned", "accepted", "paused");
        assertThat(timestamp(historyAfterPause.get(2).get("left_at"))).isEqualTo(T0);
        Map<String, Object> pausedHistory = historyAfterPause.get(3);
        assertThat(pausedHistory.get("from_status")).isEqualTo("accepted");
        assertThat(longValue(pausedHistory, "operator_id")).isEqualTo(technicianId);
        assertThat(timestamp(pausedHistory.get("entered_at"))).isEqualTo(T0);
        assertThat(pausedHistory).containsEntry("left_at", null);

        Map<String, Object> pauseAudit = auditRow("work_order.paused", workOrderId);
        assertAuditRowHeader(pauseAudit, technicianId, "technician", "trace-mysql-pause-0001", T0);
        assertThat(parseJson(pauseAudit.get("before")))
                .containsEntry("status", "accepted").hasSize(1);
        Map<String, Object> pauseAfter = parseJson(pauseAudit.get("after"));
        assertThat(pauseAfter.keySet()).containsExactlyInAnyOrder(
                "status", "paused_from_status", "pause_reason", "pause_note",
                "pause_started_at", "pause_id", "parts");
        assertThat(longValue(pauseAfter, "pause_id")).isEqualTo(pauseId);
        assertThat(pauseAfter)
                .containsEntry("status", "paused")
                .containsEntry("paused_from_status", "accepted")
                .containsEntry("pause_reason", "waiting_parts")
                .containsEntry("pause_note", "缺滤芯")
                .containsEntry("pause_started_at", "2026-12-17T01:00:00Z");
        assertThat((List<?>) pauseAfter.get("parts")).hasSize(1);
        JsonAssertions.assertFields(map(((List<?>) pauseAfter.get("parts")).getFirst()),
                "part_id", partId, "part_code", "SP-FILTER-001",
                "part_name", "空气滤芯", "unit", "个", "required_quantity", "1.00");
        Map<String, Object> pausePartRow = jdbcTemplate.queryForMap(
                "select * from work_order_pause_part where pause_id = ?", pauseId);
        JdbcRowAssertions.assertFields(pausePartRow, "part_id", partId,
                "required_quantity", new BigDecimal("1.00"));

        Map<String, Object> pauseIdempotency = idempotencyRow(
                technicianId, "POST /api/work-orders/{id}/pause", "mysql-pause-0001");
        assertThat(pauseIdempotency.get("state")).isEqualTo("completed");
        assertThat(pauseIdempotency.get("request_hash")).isEqualTo(
                HashService.requestHash("POST", pausePath, null, pauseBody));
        assertThat(intValue(pauseIdempotency, "response_status")).isEqualTo(200);
        HttpResponse<String> pauseReplay = postJson(pausePath,
                "{\"parts\":[{\"quantity\":\"1.00\",\"part_id\":" + partId
                        + "}],\"note\":\"缺滤芯\",\"reason\":\"waiting_parts\"}",
                technicianToken, "mysql-pause-0001", Map.of());
        assertThat(pauseReplay.statusCode()).isEqualTo(200);
        assertThat(pauseReplay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(pauseReplay)).isEqualTo(pausedBody);
        assertThat(countWhere("work_order_pause", "work_order_id = " + workOrderId)).isEqualTo(1);
        HttpResponse<String> pauseConflict = postJson(pausePath,
                "{\"reason\":\"waiting_parts\",\"note\":\"另一个备注\"," + partsJson + "}",
                technicianToken, "mysql-pause-0001", Map.of());
        assertError(pauseConflict, 409, "IDEMPOTENCY_KEY_CONFLICT");
        HttpResponse<String> secondPause = postJson(pausePath, pauseBody, technicianToken,
                "mysql-pause-0002", Map.of());
        assertError(secondPause, 409, "INVALID_TRANSITION");
        assertThat(countWhere("audit_log",
                "action = 'work_order.transition_rejected' and object_id = " + workOrderId)).isEqualTo(1);
        assertThat(countWhere("audit_log",
                "action = 'work_order.paused' and object_id = " + workOrderId)).isEqualTo(1);

        String continuePath = "/api/work-orders/" + workOrderId + "/continue-repair";
        HttpResponse<String> missingContinueKey = postJson(continuePath, continueBody(pauseId, 1),
                technicianToken, null, Map.of());
        assertError(missingContinueKey, 400, "IDEMPOTENCY_KEY_REQUIRED");
        assertValidationRejected(List.of("{}",
                        "{\"expected_permit_version\":-1,\"expected_pause_id\":" + pauseId
                                + ",\"conditions_unchanged\":true}",
                        "{\"expected_permit_version\":1,\"expected_pause_id\":0,"
                                + "\"conditions_unchanged\":true}",
                        "{\"expected_permit_version\":1,\"expected_pause_id\":" + pauseId + "}",
                        "{\"expected_permit_version\":1,\"expected_pause_id\":" + pauseId
                                + ",\"conditions_unchanged\":false}",
                        "{\"expected_permit_version\":1,\"expected_pause_id\":" + pauseId
                                + ",\"conditions_unchanged\":true,\"extra\":true}"),
                false, continuePath, technicianToken, "mysql-continue-invalid-0001");
        HttpResponse<String> wrongVersion = postJson(continuePath, continueBody(pauseId, 0),
                technicianToken, "mysql-continue-wrong-0001", Map.of());
        assertError(wrongVersion, 409, "PERMIT_VERSION_CONFLICT");
        HttpResponse<String> noIssue = postJson(continuePath, continueBody(pauseId, 1),
                technicianToken, "mysql-continue-noissue-0001", Map.of());
        assertError(noIssue, 409, "CONTINUE_CONDITION_NOT_MET");
        assertThat(countWhere("repair_cycle", "work_order_id = " + workOrderId)).isZero();
        assertThat(countWhere("idempotency_record",
                "idempotency_key = 'mysql-continue-noissue-0001'")).isZero();

        clock.setInstant(T1);
        HttpResponse<String> received = postJson("/api/spare-parts/" + partId + "/receive",
                "{\"quantity\":\"2.00\",\"note\":\"补货\"}", storekeeperToken,
                "mysql-pause-receive-0001", Map.of());
        assertThat(received.statusCode()).isEqualTo(200);
        assertThat(orderStatus(workOrderId)).isEqualTo("paused");
        assertThat(equipmentStatus(equipmentId)).isEqualTo("down");
        HttpResponse<String> receiveNoIssue = postJson(continuePath, continueBody(pauseId, 1),
                technicianToken, "mysql-continue-noissue-0002", Map.of());
        assertError(receiveNoIssue, 409, "CONTINUE_CONDITION_NOT_MET");

        HttpResponse<String> reserved = postJson("/api/work-orders/" + workOrderId + "/reservations",
                reserveBody(partId, "1.00"), technicianToken, "mysql-pause-reserve-0002", Map.of());
        assertThat(reserved.statusCode()).isEqualTo(201);
        long reservationId = longValue(json(reserved), "id");
        assertThat(orderStatus(workOrderId)).isEqualTo("paused");
        HttpResponse<String> issued = postJson("/api/reservations/" + reservationId + "/issue",
                "{\"quantity\":\"1.00\"}", storekeeperToken, "mysql-pause-issue-0001", Map.of());
        assertThat(issued.statusCode()).isEqualTo(200);
        assertThat(orderStatus(workOrderId)).isEqualTo("paused");

        clock.setInstant(T2);
        HttpResponse<String> continued = postJson(continuePath, continueBody(pauseId, 1),
                technicianToken, "mysql-continue-0001", Map.of("X-Trace-Id", "trace-mysql-continue-0001"));
        assertThat(continued.statusCode()).isEqualTo(200);
        Map<String, Object> continuedBody = json(continued);
        assertWorkOrderEnvelope(continuedBody, workOrderId, "in_progress",
                "2026-12-17T01:10:00Z", "repair_cycle");
        Map<String, Object> cycleBody = map(continuedBody.get("repair_cycle"));
        long cycleId = longValue(cycleBody, "id");
        assertThat(cycleBody.keySet()).containsExactlyInAnyOrder(
                "id", "work_order_id", "cycle_no", "started_at", "ended_at",
                "pause_seconds", "is_rework", "created_at", "repair_record");
        assertThat(longValue(cycleBody, "work_order_id")).isEqualTo(workOrderId);
        assertThat(intValue(cycleBody, "cycle_no")).isEqualTo(1);
        assertThat(longValue(cycleBody, "pause_seconds")).isZero();
        assertThat(cycleBody)
                .containsEntry("started_at", "2026-12-17T01:10:00Z")
                .containsEntry("ended_at", null)
                .containsEntry("is_rework", false)
                .containsEntry("created_at", "2026-12-17T01:10:00Z")
                .containsEntry("repair_record", null);

        Map<String, Object> orderAfterResume = workOrderRow(workOrderId);
        assertThat(orderAfterResume.get("status")).isEqualTo("in_progress");
        assertThat(timestamp(orderAfterResume.get("start_repair_at"))).isEqualTo(T2);
        assertThat(timestamp(orderAfterResume.get("pause_ended_at"))).isEqualTo(T2);
        assertThat(orderAfterResume.get("paused_from_status")).isEqualTo("accepted");
        assertThat(orderAfterResume.get("pause_reason")).isEqualTo("waiting_parts");
        assertThat(orderAfterResume.get("pause_note")).isEqualTo("缺滤芯");
        assertThat(timestamp(orderAfterResume.get("pause_started_at"))).isEqualTo(T0);
        assertThat(timestamp(orderAfterResume.get("accepted_at"))).isEqualTo(T0);
        assertThat(timestamp(orderAfterResume.get("updated_at"))).isEqualTo(T2);
        assertThat(orderAfterResume).containsEntry("submit_acceptance_at", null);
        assertThat(orderAfterResume).containsEntry("first_submitted_at", null);
        assertThat(orderAfterResume).containsEntry("accepted_acceptance_at", null);
        Map<String, Object> closedPause = workOrderPauseRow(pauseId);
        assertThat(timestamp(closedPause.get("ended_at"))).isEqualTo(T2);
        assertThat(longValue(closedPause, "duration_seconds")).isEqualTo(600L);
        Map<String, Object> cycleRow = repairCycleRow(cycleId);
        assertThat(cycleRow.get("cycle_no")).isEqualTo(1);
        assertThat(timestamp(cycleRow.get("started_at"))).isEqualTo(T2);
        assertThat(cycleRow).containsEntry("ended_at", null);
        assertThat(longValue(cycleRow, "pause_seconds")).isZero();
        JdbcRowAssertions.assertBooleanColumn(cycleRow, "is_rework", false);
        assertThat(countWhere("repair_cycle", "work_order_id = " + workOrderId)).isEqualTo(1);
        Map<String, Object> equipmentRow = equipmentRow(equipmentId);
        assertThat(equipmentRow.get("status")).isEqualTo("maintenance");
        assertThat(timestamp(equipmentRow.get("updated_at"))).isEqualTo(T2);
        assertThat(activeDowntimeStatus(equipmentId)).isEqualTo("active");

        List<Map<String, Object>> historyAfterResume = historyRows(workOrderId);
        assertThat(historyAfterResume).hasSize(5);
        assertThat(historyAfterResume.stream().map(row -> row.get("to_status")).toList())
                .containsExactly("pending_dispatch", "assigned", "accepted", "paused", "in_progress");
        assertThat(timestamp(historyAfterResume.get(3).get("left_at"))).isEqualTo(T2);
        Map<String, Object> resumedHistory = historyAfterResume.get(4);
        assertThat(resumedHistory.get("from_status")).isEqualTo("paused");
        assertThat(longValue(resumedHistory, "operator_id")).isEqualTo(technicianId);
        assertThat(timestamp(resumedHistory.get("entered_at"))).isEqualTo(T2);
        assertThat(resumedHistory).containsEntry("left_at", null);

        Map<String, Object> resumeAudit = auditRow("work_order.resumed", workOrderId);
        assertAuditRowHeader(resumeAudit, technicianId, "technician", "trace-mysql-continue-0001", T2);
        assertThat(parseJson(resumeAudit.get("before"))).containsEntry("status", "paused").hasSize(1);
        Map<String, Object> resumeAfter = parseJson(resumeAudit.get("after"));
        assertThat(resumeAfter.keySet()).containsExactlyInAnyOrder(
                "status", "pause_id", "confirmed_by", "conditions_unchanged", "permit_version",
                "pause_ended_at", "cycle_no", "pause_seconds", "start_repair_at",
                "parts_fulfilled");
        assertThat(intValue(resumeAfter, "cycle_no")).isEqualTo(1);
        assertThat(intValue(resumeAfter, "pause_id")).isEqualTo(pauseId);
        assertThat(intValue(resumeAfter, "confirmed_by")).isEqualTo(technicianId);
        assertThat(intValue(resumeAfter, "permit_version")).isEqualTo(1);
        assertThat(longValue(resumeAfter, "pause_seconds")).isZero();
        assertThat(resumeAfter)
                .containsEntry("status", "in_progress")
                .containsEntry("conditions_unchanged", true)
                .containsEntry("pause_ended_at", "2026-12-17T01:10:00Z")
                .containsEntry("start_repair_at", "2026-12-17T01:10:00Z");
        assertThat((List<?>) resumeAfter.get("parts_fulfilled")).hasSize(1);
        JsonAssertions.assertFields(map(((List<?>) resumeAfter.get("parts_fulfilled")).getFirst()),
                "part_id", partId, "part_code", "SP-FILTER-001",
                "required_quantity", "1.00", "issued_quantity", "1.00");

        Map<String, Object> continueIdempotency = idempotencyRow(
                technicianId, "POST /api/work-orders/{id}/continue-repair", "mysql-continue-0001");
        assertThat(continueIdempotency.get("state")).isEqualTo("completed");
        assertThat(continueIdempotency.get("request_hash")).isEqualTo(
                HashService.requestHash("POST", continuePath, null, continueBody(pauseId, 1)));
        assertThat(intValue(continueIdempotency, "response_status")).isEqualTo(200);
        HttpResponse<String> continueReplay = postJson(continuePath,
                "{\"conditions_unchanged\" : true, \"expected_pause_id\" : " + pauseId
                        + ", \"expected_permit_version\" : 1}",
                technicianToken, "mysql-continue-0001", Map.of());
        assertThat(continueReplay.statusCode()).isEqualTo(200);
        assertThat(continueReplay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(continueReplay)).isEqualTo(continuedBody);
        assertThat(countWhere("repair_cycle", "work_order_id = " + workOrderId)).isEqualTo(1);
        assertThat(countWhere("audit_log",
                "action = 'work_order.resumed' and object_id = " + workOrderId)).isEqualTo(1);
        HttpResponse<String> continueConflict = postJson(continuePath, continueBody(pauseId, 0),
                technicianToken,
                "mysql-continue-0001", Map.of());
        assertError(continueConflict, 409, "IDEMPOTENCY_KEY_CONFLICT");
        HttpResponse<String> secondContinue = postJson(continuePath, continueBody(pauseId, 1),
                technicianToken,
                "mysql-continue-0002", Map.of());
        assertError(secondContinue, 409, "INVALID_TRANSITION");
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
        long partId = partId("SP-OIL-001");
        long workOrderId = prepareAcceptedReleasedOrder(operatorToken, supervisorToken, technicianToken,
                technicianId, "CP-01-001", "overheat", "设备高温", true);
        HttpResponse<String> started = postJson("/api/work-orders/" + workOrderId + "/start",
                startBody(2), technicianToken, "mysql-p2-start-0001", Map.of());
        assertThat(started.statusCode()).isEqualTo(200);
        long cycleId = longValue(map(json(started).get("repair_cycle")), "id");
        assertThat(equipmentStatus(equipmentId)).isEqualTo("maintenance");

        String pausePath = "/api/work-orders/" + workOrderId + "/pause";
        String pauseBody = "{\"reason\":\"waiting_parts\",\"note\":\"等零件\",\"parts\":[{\"part_id\":"
                + partId + ",\"quantity\":\"1.00\"}]}";
        assertThat(postJson(pausePath, pauseBody, null,
                "mysql-p2-unauth-0001", Map.of()).statusCode()).isEqualTo(401);
        for (String forbiddenToken : List.of(operatorToken, storekeeperToken)) {
            HttpResponse<String> forbidden = postJson(pausePath, pauseBody,
                    forbiddenToken, "mysql-p2-forbid-0001", Map.of());
            assertError(forbidden, 403, "FORBIDDEN");
        }
        assertThat(postJson(pausePath, pauseBody, otherTechnicianToken,
                "mysql-p2-other-0001", Map.of()).statusCode()).isEqualTo(404);
        assertThat(postJson("/api/work-orders/99999/pause", pauseBody,
                technicianToken, "mysql-p2-missing-0001", Map.of()).statusCode()).isEqualTo(404);
        assertThat(postJson("/api/work-orders/0/pause", pauseBody,
                technicianToken, "mysql-p2-zero-0001", Map.of()).statusCode()).isEqualTo(400);
        assertValidationRejected(List.of("{}", "{\"reason\":\"other\"}",
                        "{\"reason\":\"waiting_parts\",\"note\":123,\"parts\":[{\"part_id\":"
                                + partId + ",\"quantity\":\"1.00\"}]}",
                        "{\"reason\":\"waiting_parts\",\"note\":\"" + "中".repeat(201)
                                + "\",\"parts\":[{\"part_id\":" + partId + ",\"quantity\":\"1.00\"}]}",
                        "{\"reason\":\"waiting_parts\",\"extra\":1,\"parts\":[{\"part_id\":"
                                + partId + ",\"quantity\":\"1.00\"}]}",
                        "{\"reason\":\"waiting_parts\",\"note\":\"等零件\"}",
                        "{\"reason\":\"waiting_parts\",\"note\":\"等零件\",\"parts\":[]}",
                        "{\"reason\":\"waiting_parts\",\"note\":\"等零件\",\"parts\":[{\"part_id\":"
                                + partId + ",\"quantity\":\"1.00\"},{\"part_id\":" + partId
                                + ",\"quantity\":\"2.00\"}]}"),
                false, pausePath, technicianToken, "mysql-p2-invalid-0001");
        assertThat(countWhere("work_order_pause", "work_order_id = " + workOrderId)).isZero();

        clock.setInstant(T1);
        insertPermit(workOrderId, 3, "HOLD", T1, supervisorId);
        HttpResponse<String> firstPause = postJson(pausePath, pauseBody, technicianToken,
                "mysql-p2-pause-0001", Map.of("X-Trace-Id", "trace-mysql-p2-pause-0001"));
        assertThat(firstPause.statusCode()).isEqualTo(200);
        long pauseId = longValue(json(firstPause), "pause_id");
        Map<String, Object> pausedOrder = workOrderRow(workOrderId);
        assertThat(pausedOrder)
                .containsEntry("status", "paused")
                .containsEntry("paused_from_status", "in_progress")
                .containsEntry("pause_reason", "waiting_parts")
                .containsEntry("pause_note", "等零件")
                .containsEntry("pause_ended_at", null);
        assertThat(timestamp(pausedOrder.get("pause_started_at"))).isEqualTo(T1);
        assertThat(timestamp(pausedOrder.get("start_repair_at"))).isEqualTo(T0);
        assertThat(timestamp(pausedOrder.get("updated_at"))).isEqualTo(T1);
        Map<String, Object> firstPauseRow = workOrderPauseRow(pauseId);
        assertThat(firstPauseRow)
                .containsEntry("paused_from_status", "in_progress")
                .containsEntry("note", "等零件")
                .containsEntry("ended_at", null);
        assertThat(timestamp(firstPauseRow.get("started_at"))).isEqualTo(T1);
        Map<String, Object> equipmentAfterPause = equipmentRow(equipmentId);
        assertThat(equipmentAfterPause.get("status")).isEqualTo("down");
        assertThat(timestamp(equipmentAfterPause.get("updated_at"))).isEqualTo(T1);
        assertThat(jdbcTemplate.queryForObject(
                "select pause_seconds from repair_cycle where id = ?", Long.class, cycleId)).isZero();

        String continuePath = "/api/work-orders/" + workOrderId + "/continue-repair";
        assertThat(postJson(continuePath, continueBody(pauseId, 3), null,
                "mysql-p2-c-unauth-0001", Map.of()).statusCode()).isEqualTo(401);
        for (String forbiddenToken : List.of(operatorToken, storekeeperToken)) {
            HttpResponse<String> forbidden = postJson(continuePath, continueBody(pauseId, 3),
                    forbiddenToken, "mysql-p2-c-forbid-0001", Map.of());
            assertError(forbidden, 403, "FORBIDDEN");
        }
        assertThat(postJson(continuePath, continueBody(pauseId, 3), otherTechnicianToken,
                "mysql-p2-c-other-0001", Map.of()).statusCode()).isEqualTo(404);
        assertThat(postJson("/api/work-orders/99999/continue-repair", continueBody(pauseId, 3),
                technicianToken, "mysql-p2-c-missing-0001", Map.of()).statusCode()).isEqualTo(404);
        assertThat(postJson("/api/work-orders/0/continue-repair", continueBody(pauseId, 3),
                technicianToken, "mysql-p2-c-zero-0001", Map.of()).statusCode()).isEqualTo(400);
        assertThat(postJson(continuePath, continueBody(pauseId, 3), technicianToken, null, Map.of())
                .statusCode()).isEqualTo(400);
        assertValidationRejected(List.of("{}",
                        "{\"expected_permit_version\":-1,\"expected_pause_id\":" + pauseId
                                + ",\"conditions_unchanged\":true}",
                        "{\"expected_permit_version\":3,\"expected_pause_id\":0,"
                                + "\"conditions_unchanged\":true}",
                        "{\"expected_permit_version\":3,\"expected_pause_id\":" + pauseId + "}",
                        "{\"expected_permit_version\":3,\"expected_pause_id\":" + pauseId
                                + ",\"conditions_unchanged\":false}",
                        "{\"expected_permit_version\":3,\"expected_pause_id\":" + pauseId
                                + ",\"conditions_unchanged\":true,\"extra\":true}"),
                false, continuePath, technicianToken, "mysql-p2-c-invalid-0001");
        assertThat(countWhere("audit_log",
                "action = 'work_order.resumed' and object_id = " + workOrderId)).isZero();
        assertThat(countWhere("audit_log",
                "action = 'work_order.paused' and object_id = " + workOrderId)).isEqualTo(1);

        clock.setInstant(T2);
        HttpResponse<String> holdContinue = postJson(continuePath, continueBody(pauseId, 3),
                technicianToken,
                "mysql-p2-continue-hold-0001", Map.of());
        assertError(holdContinue, 409, "SAFETY_PERMIT_NOT_RELEASED");
        HttpResponse<String> staleContinue = postJson(continuePath, continueBody(pauseId, 2),
                technicianToken,
                "mysql-p2-continue-stale-0001", Map.of());
        assertError(staleContinue, 409, "PERMIT_VERSION_CONFLICT");
        insertCompleteReleasedPermit(workOrderId, 4, T2, technicianId, supervisorId);
        HttpResponse<String> noIssue = postJson(continuePath, continueBody(pauseId, 4),
                technicianToken,
                "mysql-p2-continue-noissue-0001", Map.of());
        assertError(noIssue, 409, "CONTINUE_CONDITION_NOT_MET");
        assertThat(orderStatus(workOrderId)).isEqualTo("paused");
        assertThat(jdbcTemplate.queryForMap(
                "select ended_at from work_order_pause where id = ?", pauseId).get("ended_at")).isNull();

        reserveAndIssue(technicianToken, storekeeperToken, workOrderId, partId, "mysql-p2-first");
        HttpResponse<String> firstContinue = postJson(continuePath, continueBody(pauseId, 4),
                technicianToken,
                "mysql-p2-continue-0001", Map.of("X-Trace-Id", "trace-mysql-p2-continue-0001"));
        assertThat(firstContinue.statusCode()).isEqualTo(200);
        Map<String, Object> firstContinueBody = json(firstContinue);
        Map<String, Object> firstCycleBody = map(firstContinueBody.get("repair_cycle"));
        assertThat(longValue(firstCycleBody, "id")).isEqualTo(cycleId);
        assertThat(intValue(firstCycleBody, "cycle_no")).isEqualTo(1);
        assertThat(longValue(firstCycleBody, "pause_seconds")).isEqualTo(300L);
        assertThat(firstCycleBody)
                .containsEntry("started_at", "2026-12-17T01:00:00Z")
                .containsEntry("ended_at", null)
                .containsEntry("is_rework", false);
        Map<String, Object> firstClosedPause = workOrderPauseRow(pauseId);
        assertThat(timestamp(firstClosedPause.get("ended_at"))).isEqualTo(T2);
        assertThat(longValue(firstClosedPause, "duration_seconds")).isEqualTo(300L);
        Map<String, Object> firstResumedOrder = workOrderRow(workOrderId);
        assertThat(firstResumedOrder)
                .containsEntry("status", "in_progress")
                .containsEntry("paused_from_status", "in_progress")
                .containsEntry("pause_reason", "waiting_parts")
                .containsEntry("pause_note", "等零件");
        assertThat(timestamp(firstResumedOrder.get("start_repair_at"))).isEqualTo(T2);
        assertThat(timestamp(firstResumedOrder.get("pause_ended_at"))).isEqualTo(T2);
        assertThat(timestamp(firstResumedOrder.get("pause_started_at"))).isEqualTo(T1);
        Map<String, Object> firstCycleRow = repairCycleRow(cycleId);
        assertThat(longValue(firstCycleRow, "pause_seconds")).isEqualTo(300L);
        assertThat(countWhere("repair_cycle", "work_order_id = " + workOrderId)).isEqualTo(1);
        Map<String, Object> firstEquipment = equipmentRow(equipmentId);
        assertThat(firstEquipment.get("status")).isEqualTo("maintenance");
        assertThat(timestamp(firstEquipment.get("updated_at"))).isEqualTo(T2);
        Map<String, Object> firstResumeAudit = firstAudit("work_order.resumed", workOrderId);
        assertThat(firstResumeAudit.get("trace_id")).isEqualTo("trace-mysql-p2-continue-0001");
        Map<String, Object> firstResumeAfter = parseJson(firstResumeAudit.get("after"));
        assertThat(firstResumeAfter.keySet()).containsExactlyInAnyOrder(
                "status", "pause_id", "confirmed_by", "conditions_unchanged", "permit_version",
                "pause_ended_at", "cycle_no", "pause_seconds", "start_repair_at",
                "parts_fulfilled");
        assertThat(intValue(firstResumeAfter, "cycle_no")).isEqualTo(1);
        assertThat(intValue(firstResumeAfter, "pause_id")).isEqualTo(pauseId);
        assertThat(intValue(firstResumeAfter, "confirmed_by")).isEqualTo(technicianId);
        assertThat(intValue(firstResumeAfter, "permit_version")).isEqualTo(4);
        assertThat(longValue(firstResumeAfter, "pause_seconds")).isEqualTo(300L);
        assertThat(firstResumeAfter)
                .containsEntry("status", "in_progress")
                .containsEntry("conditions_unchanged", true)
                .containsEntry("pause_ended_at", "2026-12-17T01:10:00Z")
                .containsEntry("start_repair_at", "2026-12-17T01:10:00Z");
        assertThat((List<?>) firstResumeAfter.get("parts_fulfilled")).hasSize(1);
        List<Map<String, Object>> firstHistory = historyRows(workOrderId);
        assertThat(firstHistory).hasSize(6);
        assertThat(firstHistory.stream().map(row -> row.get("to_status")).toList())
                .containsExactly("pending_dispatch", "assigned", "accepted", "in_progress",
                        "paused", "in_progress");
        assertThat(timestamp(firstHistory.get(3).get("left_at"))).isEqualTo(T1);
        assertThat(timestamp(firstHistory.get(4).get("left_at"))).isEqualTo(T2);
        assertThat(firstHistory.get(5)).containsEntry("left_at", null);

        clock.setInstant(T0.plusSeconds(600));
        HttpResponse<String> secondPause = postJson(pausePath,
                "{\"reason\":\"waiting_parts\",\"note\":\"第二次等件\",\"parts\":[{\"part_id\":"
                        + partId + ",\"quantity\":\"1.00\"}]}", technicianToken,
                "mysql-p2-pause-0002", Map.of());
        assertThat(secondPause.statusCode()).isEqualTo(200);
        long secondPauseId = longValue(json(secondPause), "pause_id");
        assertThat(secondPauseId).isNotEqualTo(pauseId);
        assertThat(countWhere("work_order_pause", "work_order_id = " + workOrderId)).isEqualTo(2);
        Map<String, Object> secondPausedOrder = workOrderRow(workOrderId);
        assertThat(secondPausedOrder)
                .containsEntry("status", "paused")
                .containsEntry("pause_note", "第二次等件");
        assertThat(timestamp(secondPausedOrder.get("pause_started_at"))).isEqualTo(T0.plusSeconds(600));
        assertThat(timestamp(secondPausedOrder.get("start_repair_at"))).isEqualTo(T2);
        assertThat(equipmentStatus(equipmentId)).isEqualTo("down");

        clock.setInstant(T0.plusSeconds(690));
        reserveAndIssue(technicianToken, storekeeperToken, workOrderId, partId, "mysql-p2-second");
        HttpResponse<String> secondContinue = postJson(continuePath, continueBody(secondPauseId, 4),
                technicianToken,
                "mysql-p2-continue-0002", Map.of());
        assertThat(secondContinue.statusCode()).isEqualTo(200);
        Map<String, Object> secondCycleBody = map(json(secondContinue).get("repair_cycle"));
        assertThat(longValue(secondCycleBody, "id")).isEqualTo(cycleId);
        assertThat(intValue(secondCycleBody, "cycle_no")).isEqualTo(1);
        assertThat(longValue(secondCycleBody, "pause_seconds")).isEqualTo(390L);
        assertThat(countWhere("repair_cycle", "work_order_id = " + workOrderId)).isEqualTo(1);
        Map<String, Object> secondClosedPause = workOrderPauseRow(secondPauseId);
        assertThat(timestamp(secondClosedPause.get("ended_at"))).isEqualTo(T0.plusSeconds(690));
        assertThat(longValue(secondClosedPause, "duration_seconds")).isEqualTo(90L);
        Map<String, Object> secondResumedOrder = workOrderRow(workOrderId);
        assertThat(secondResumedOrder)
                .containsEntry("status", "in_progress")
                .containsEntry("pause_note", "第二次等件");
        assertThat(timestamp(secondResumedOrder.get("start_repair_at"))).isEqualTo(T0.plusSeconds(690));
        assertThat(timestamp(secondResumedOrder.get("pause_ended_at"))).isEqualTo(T0.plusSeconds(690));
        assertThat(timestamp(secondResumedOrder.get("pause_started_at"))).isEqualTo(T0.plusSeconds(600));
        assertThat(jdbcTemplate.queryForObject(
                "select pause_seconds from repair_cycle where id = ?", Long.class, cycleId))
                .isEqualTo(390L);
        Map<String, Object> secondResumeAudit = latestAudit("work_order.resumed", workOrderId);
        Map<String, Object> secondResumeAfter = parseJson(secondResumeAudit.get("after"));
        assertThat(intValue(secondResumeAfter, "cycle_no")).isEqualTo(1);
        assertThat(longValue(secondResumeAfter, "pause_seconds")).isEqualTo(390L);
        assertThat(intValue(secondResumeAfter, "pause_id")).isEqualTo(secondPauseId);
        assertThat(intValue(secondResumeAfter, "confirmed_by")).isEqualTo(technicianId);
        assertThat(intValue(secondResumeAfter, "permit_version")).isEqualTo(4);
        assertThat(secondResumeAfter)
                .containsEntry("status", "in_progress")
                .containsEntry("conditions_unchanged", true)
                .containsEntry("pause_ended_at", "2026-12-17T01:11:30Z")
                .containsEntry("start_repair_at", "2026-12-17T01:11:30Z");
        assertThat(equipmentStatus(equipmentId)).isEqualTo("maintenance");
        assertThat(historyRows(workOrderId)).hasSize(8);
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
        long partId = partId("SP-OIL-001");
        String pauseBody = "{\"reason\":\"waiting_parts\",\"parts\":[{\"part_id\":"
                + partId + ",\"quantity\":\"1.00\"}]}";

        List<HttpResponse<String>> pauseResponses = runConcurrently(2, index ->
                () -> postJson(pausePath, pauseBody, technicianToken,
                        index == 0 ? "mysql-c-pause-0001" : "mysql-c-pause-0002", Map.of()));
        assertThat(pauseResponses.stream().filter(response -> response.statusCode() == 200).count())
                .isEqualTo(1);
        HttpResponse<String> pauseLoser = pauseResponses.stream()
                .filter(response -> response.statusCode() != 200).findFirst().orElseThrow();
        assertError(pauseLoser, 409, "INVALID_TRANSITION");
        assertThat(orderStatus(workOrderId)).isEqualTo("paused");
        assertThat(countWhere("work_order_pause", "work_order_id = " + workOrderId)).isEqualTo(1);
        assertThat(countWhere("audit_log",
                "action = 'work_order.paused' and object_id = " + workOrderId)).isEqualTo(1);
        assertThat(countWhere("audit_log",
                "action = 'work_order.transition_rejected' and object_id = " + workOrderId)).isEqualTo(1);
        assertThat(countWhere("work_order_status_history", "work_order_id = " + workOrderId))
                .isEqualTo(4);

        reserveAndIssue(technicianToken, storekeeperToken, workOrderId, partId, "mysql-c-issue");
        long pauseId = jdbcTemplate.queryForObject(
                "select id from work_order_pause where work_order_id = ?", Long.class, workOrderId);
        String continuePath = "/api/work-orders/" + workOrderId + "/continue-repair";
        String continueBody = continueBody(pauseId, 2);
        List<HttpResponse<String>> continueResponses = runConcurrently(2, index ->
                () -> postJson(continuePath, continueBody, technicianToken,
                        index == 0 ? "mysql-c-continue-0001" : "mysql-c-continue-0002", Map.of()));
        assertThat(continueResponses.stream().filter(response -> response.statusCode() == 200).count())
                .isEqualTo(1);
        HttpResponse<String> continueLoser = continueResponses.stream()
                .filter(response -> response.statusCode() != 200).findFirst().orElseThrow();
        assertError(continueLoser, 409, "INVALID_TRANSITION");
        assertThat(orderStatus(workOrderId)).isEqualTo("in_progress");
        List<Map<String, Object>> cycles = jdbcTemplate.queryForList(
                "select * from repair_cycle where work_order_id = ?", workOrderId);
        assertThat(cycles).hasSize(1);
        assertThat(cycles.getFirst().get("cycle_no")).isEqualTo(1);
        assertThat(cycles.getFirst()).containsEntry("ended_at", null);
        assertThat(longValue(cycles.getFirst(), "pause_seconds")).isZero();
        Map<String, Object> closedPause = jdbcTemplate.queryForMap(
                "select * from work_order_pause where work_order_id = ?", workOrderId);
        assertThat(timestamp(closedPause.get("ended_at"))).isEqualTo(T0);
        assertThat(longValue(closedPause, "duration_seconds")).isZero();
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
        List<HttpResponse<String>> race = runConcurrently(2, index -> index == 0
                ? () -> postJson(secondPausePath, pauseBody, technicianToken,
                        "mysql-c-pause-0003", Map.of())
                : () -> postJson(confirmPath, confirmBody, technicianToken,
                        "mysql-c-confirm-0001", Map.of()));
        HttpResponse<String> pauseRace = race.get(0);
        HttpResponse<String> confirmRace = race.get(1);
        String finalStatus = orderStatus(secondOrderId);
        Map<String, Object> latestPermit = jdbcTemplate.queryForMap(
                "select version, result from safety_permit where work_order_id = ? "
                        + "order by version desc limit 1", secondOrderId);
        if ("paused".equals(finalStatus)) {
            assertThat(pauseRace.statusCode()).isEqualTo(200);
            assertThat(confirmRace.statusCode()).isEqualTo(409);
            assertThat(json(confirmRace).get("code")).isEqualTo("INVALID_TRANSITION");
            assertThat(intValue(latestPermit, "version")).isEqualTo(2);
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
            assertThat(intValue(latestPermit, "version")).isEqualTo(3);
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

        Map<String, Object> orderBefore = workOrderRow(workOrderId);
        Map<String, Object> equipmentBefore = equipmentRow(equipmentId("CP-01-001"));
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
        var error = assertThrowsApi(() -> executor.execute(
                request, StartWorkOrderResponse.class, context -> new CommandResult<>(
                        200, StartWorkOrderResponse.from(workOrderProgressService.start(
                                workOrderId, body,
                                new WorkOrderActor(technicianId, "technician"), "127.0.0.1")))));
        assertThat(error.status()).isEqualTo(org.springframework.http.HttpStatus.CONFLICT);
        assertThat(error.code()).isEqualTo("IDEMPOTENCY_OWNER_LOST");

        Map<String, Object> orderAfter = workOrderRow(workOrderId);
        assertThat(orderAfter.get("status")).isEqualTo("accepted");
        assertThat(orderAfter).containsEntry("start_repair_at", null);
        assertThat(timestamp(orderAfter.get("updated_at")))
                .isEqualTo(timestamp(orderBefore.get("updated_at")));
        assertThat(countWhere("repair_cycle", "work_order_id = " + workOrderId)).isZero();
        assertThat(countWhere("work_order_status_history", "work_order_id = " + workOrderId))
                .isEqualTo(historyBefore);
        assertThat(countWhere("audit_log", "1 = 1")).isEqualTo(auditBefore);
        assertThat(countWhere("audit_log",
                "action = 'work_order.started' and object_id = " + workOrderId)).isZero();
        Map<String, Object> equipmentAfter = equipmentRow(equipmentId("CP-01-001"));
        assertThat(equipmentAfter.get("status")).isEqualTo(equipmentBefore.get("status"))
                .isEqualTo("down");
        assertThat(timestamp(equipmentAfter.get("updated_at")))
                .isEqualTo(timestamp(equipmentBefore.get("updated_at")));
        Map<String, Object> idem = idempotencyRow(
                technicianId, WorkOrderProgressController.START_ENDPOINT, key);
        assertThat(idem.get("state")).isEqualTo("processing");
        assertThat(idem.get("owner_token")).isEqualTo("takeover-owner-token");
        assertThat(idem).containsEntry("response_status", null);
    }

    private String orderStatus(long workOrderId) {
        return jdbcTemplate.queryForObject(
                "select status from work_order where id = ?", String.class, workOrderId);
    }

    private String equipmentStatus(long equipmentId) {
        return jdbcTemplate.queryForObject(
                "select status from equipment where id = ?", String.class, equipmentId);
    }

    private String activeDowntimeStatus(long equipmentId) {
        return jdbcTemplate.queryForObject(
                "select status from downtime where equipment_id = ? and status = 'active'",
                String.class, equipmentId);
    }

    private Map<String, Object> workOrderRow(long workOrderId) {
        return jdbcTemplate.queryForMap("select * from work_order where id = ?", workOrderId);
    }

    private Map<String, Object> equipmentRow(long equipmentId) {
        return jdbcTemplate.queryForMap(
                "select status, updated_at from equipment where id = ?", equipmentId);
    }

    private List<Map<String, Object>> historyRows(long workOrderId) {
        return jdbcTemplate.queryForList(
                "select * from work_order_status_history where work_order_id = ? order by id asc",
                workOrderId);
    }

    private List<Map<String, Object>> auditRows(String action, long workOrderId) {
        return jdbcTemplate.queryForList(
                "select * from audit_log where action = ? and object_id = ? order by id asc",
                action, workOrderId);
    }

    private Map<String, Object> auditRow(String action, long workOrderId) {
        return jdbcTemplate.queryForMap(
                "select * from audit_log where action = ? and object_id = ?", action, workOrderId);
    }

    private Map<String, Object> firstAudit(String action, long workOrderId) {
        return jdbcTemplate.queryForMap(
                "select * from audit_log where action = ? and object_id = ? order by id asc limit 1",
                action, workOrderId);
    }

    private Map<String, Object> latestAudit(String action, long workOrderId) {
        return jdbcTemplate.queryForMap(
                "select * from audit_log where action = ? and object_id = ? order by id desc limit 1",
                action, workOrderId);
    }

    private Map<String, Object> idempotencyRow(long actorId, String endpoint, String key) {
        return jdbcTemplate.queryForMap(
                "select * from idempotency_record where actor_id = ? and endpoint = ? "
                        + "and idempotency_key = ?",
                actorId, endpoint, key);
    }

    private Map<String, Object> workOrderPauseRow(long pauseId) {
        return jdbcTemplate.queryForMap("select * from work_order_pause where id = ?", pauseId);
    }

    private Map<String, Object> repairCycleRow(long cycleId) {
        return jdbcTemplate.queryForMap("select * from repair_cycle where id = ?", cycleId);
    }

    private void assertWorkOrderEnvelope(Map<String, Object> body, long workOrderId,
                                         String status, String updatedAt, String... childKeys) {
        List<String> expectedKeys = new java.util.ArrayList<>(List.of(
                "work_order_id", "order_no", "status", "updated_at"));
        expectedKeys.addAll(List.of(childKeys));
        assertThat(body.keySet()).containsExactlyInAnyOrderElementsOf(expectedKeys);
        assertThat(longValue(body, "work_order_id")).isEqualTo(workOrderId);
        assertThat(body.get("status")).isEqualTo(status);
        assertThat(body.get("updated_at")).isEqualTo(updatedAt);
    }

    private void assertAuditRowHeader(Map<String, Object> row, long actorId, String actorRole,
                                      String traceId, Instant createdAt) {
        assertThat(longValue(row, "actor_id")).isEqualTo(actorId);
        assertThat(row.get("actor_role")).isEqualTo(actorRole);
        assertThat(row.get("object_type")).isEqualTo("work_order");
        assertThat(row.get("trace_id")).isEqualTo(traceId);
        assertThat(timestamp(row.get("created_at"))).isEqualTo(createdAt);
    }

    private void assertValidationRejected(List<String> bodies, boolean put, String path,
                                          String bearerToken, String key) throws Exception {
        for (String invalidBody : bodies) {
            HttpResponse<String> invalid = put
                    ? putJson(path, invalidBody, bearerToken, key, Map.of())
                    : postJson(path, invalidBody, bearerToken, key, Map.of());
            assertThat(invalid.statusCode()).as(invalidBody).isEqualTo(400);
            assertThat(json(invalid).get("code")).as(invalidBody).isEqualTo("VALIDATION_ERROR");
        }
    }

    private void assertStartGateRejected(HttpResponse<String> response, long workOrderId,
                                         String errorCode, int expectedPermitVersion,
                                         int latestPermitVersion, String permitResult,
                                         int expectedRejectedAudits) {
        assertError(response, 409, errorCode);
        assertThat(orderStatus(workOrderId)).isEqualTo("accepted");
        assertThat(countWhere("repair_cycle", "work_order_id = " + workOrderId)).isZero();
        assertThat(countWhere("work_order_status_history", "work_order_id = " + workOrderId))
                .isEqualTo(3);
        assertAcceptedHistoryUnchanged(workOrderId);
        List<Map<String, Object>> audits = startRejectedAudits(workOrderId);
        assertThat(audits).hasSize(expectedRejectedAudits);
        assertStartRejectedAudit(audits.getLast(), "accepted", errorCode,
                expectedPermitVersion, latestPermitVersion, permitResult);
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
        long reservationId = longValue(json(reserved), "id");
        HttpResponse<String> issued = postJson("/api/reservations/" + reservationId + "/issue",
                "{\"quantity\":\"1.00\"}", storekeeperToken, nextKey(keyPrefix + "-issue"), Map.of());
        assertThat(issued.statusCode()).isEqualTo(200);
        return reservationId;
    }

    private String reserveBody(long partId, String quantity) {
        return "{\"part_id\":" + partId + ",\"quantity\":\"" + quantity + "\"}";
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
        insertPermit(workOrderId, version, "HOLD", at, createdBy);
        Long permitId = jdbcTemplate.queryForObject(
                "select id from safety_permit where work_order_id = ? and version = ?",
                Long.class, workOrderId, version);
        assertThat(permitId).isNotNull();
        LocalDateTime atLocal = LocalDateTime.ofInstant(at, ZoneOffset.UTC);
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
        assertThat(historyAfter.getLast()).containsEntry("left_at", null);
    }

    private void assertAcceptedHistoryUnchanged(long workOrderId) {
        List<Map<String, Object>> history = jdbcTemplate.queryForList(
                "select * from work_order_status_history where work_order_id = ? order by id asc",
                workOrderId);
        assertThat(history).hasSize(3);
        assertThat(history.stream().map(row -> row.get("to_status")).toList())
                .containsExactly("pending_dispatch", "assigned", "accepted");
        assertThat(history.getLast()).containsEntry("left_at", null);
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
        assertThat(JdbcRowAssertions.longValue(row, "actor_id")).isEqualTo(technicianId);
        assertThat(row.get("actor_role")).isEqualTo("technician");
        assertThat(row.get("object_type")).isEqualTo("work_order");
        assertThat(parseJson(row.get("before")).get("status")).isEqualTo(currentStatus);
        Map<String, Object> after = parseJson(row.get("after"));
        assertThat(after.keySet()).containsExactlyInAnyOrder(
                "attempted_action", "expected_from", "to_status", "error_code",
                "expected_permit_version", "latest_permit_version", "permit_result");
        assertThat(after.get("attempted_action")).isEqualTo("start");
        assertThat(after.get("expected_from")).isEqualTo("accepted/returned");
        assertThat(after).containsEntry("to_status", null);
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
        return longValue(json(response), "work_order_id");
    }

    private void dispatchOrder(String supervisorToken, long workOrderId, long technicianId) throws Exception {
        HttpResponse<String> dispatch = postJson("/api/work-orders/" + workOrderId + "/dispatch",
                "{\"technician_id\":" + technicianId + "}", supervisorToken,
                nextKey("mysql-dispatch"), Map.of());
        assertThat(dispatch.statusCode()).isEqualTo(200);
    }

    private void insertUser(String username, String displayName, String role, String workshop) {
        jdbcTemplate.update("insert into `user` "
                        + "(username, password_hash, display_name, role, workshop, enabled) "
                        + "select ?, password_hash, ?, ?, ?, 1 from `user` where username = 'technician1'",
                username, displayName, role, workshop);
    }

    private String startBody(int expectedPermitVersion) {
        return "{\"expected_permit_version\":" + expectedPermitVersion + "}";
    }

    private String continueBody(long pauseId, int expectedPermitVersion) {
        return "{\"expected_permit_version\":" + expectedPermitVersion
                + ",\"expected_pause_id\":" + pauseId + ",\"conditions_unchanged\":true}";
    }

    private void insertCompleteReleasedPermit(long workOrderId, int version, Instant at,
                                              long assignedTo, long reviewerId) {
        LocalDateTime atLocal = LocalDateTime.ofInstant(at, ZoneOffset.UTC);
        LocalDateTime validUntil = LocalDateTime.ofInstant(at.plus(Duration.ofHours(1)), ZoneOffset.UTC);
        jdbcTemplate.update("insert into safety_permit "
                        + "(work_order_id, version, risk_level, result, evaluated_at, created_by, "
                        + "valid_from, valid_until, created_at) "
                        + "values (?, ?, 'full', 'RELEASE', ?, ?, ?, ?, ?)",
                workOrderId, version, atLocal, reviewerId, atLocal, validUntil, atLocal);
        Long permitId = jdbcTemplate.queryForObject(
                "select id from safety_permit where work_order_id = ? and version = ?",
                Long.class, workOrderId, version);
        for (String code : FULL_BLOCKING) {
            jdbcTemplate.update("insert into safety_permit_check "
                            + "(permit_id, check_code, check_type, required, status, evidence, submitted_by, "
                            + "submitted_at, reviewed_by, reviewed_at, review_comment, created_at, updated_at) "
                            + "values (?, ?, 'blocking', 1, 'satisfied', ?, ?, ?, null, null, null, ?, ?)",
                    permitId, code, code + "-证据", assignedTo, atLocal, atLocal, atLocal);
        }
        for (String code : List.of("shutdown_window", "emergency_work_escalation")) {
            jdbcTemplate.update("insert into safety_permit_check "
                            + "(permit_id, check_code, check_type, required, status, evidence, submitted_by, "
                            + "submitted_at, reviewed_by, reviewed_at, review_comment, created_at, updated_at) "
                            + "values (?, ?, 'approval', 1, 'approved', null, null, null, ?, ?, null, ?, ?)",
                    permitId, code, reviewerId, atLocal, atLocal, atLocal);
        }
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

    @TestConfiguration(proxyBeanMethods = false)
    static class TestClockConfig {

        @Bean
        @Primary
        MutableClock mutableClock() {
            return new MutableClock(T0, ZoneOffset.UTC);
        }
    }
}
