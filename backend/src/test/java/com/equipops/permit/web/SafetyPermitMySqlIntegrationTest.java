package com.equipops.permit.web;

import static com.equipops.testsupport.TestValues.timestamp;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.http.HttpResponse;
import java.sql.Timestamp;
import java.time.Instant;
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
import org.springframework.dao.DataAccessException;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import com.equipops.shared.canonical.HashService;
import com.equipops.shared.security.Role;
import com.equipops.testsupport.MutableClock;
import com.equipops.testsupport.MySqlTestSupport;
import com.equipops.testsupport.JsonAssertions;
import com.equipops.testsupport.JdbcRowAssertions;

/**
 * Real MySQL 8.4 verification of safety permit versions, checks, audit rows,
 * role projections, validation/state rules and concurrent same-version C-10.
 * Skipped when Docker is not available.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "JWT_SECRET=mysql-permit-jwt-secret-at-least-32-bytes-long"
        })
@Import(SafetyPermitMySqlIntegrationTest.TestClockConfig.class)
class SafetyPermitMySqlIntegrationTest extends MySqlTestSupport {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");
    private static final List<String> FULL_BLOCKING = List.of(
            "loto", "energy_isolation", "technician_qualified",
            "work_instruction_approved", "key_equipment_permit");
    private static final List<String> FULL_APPROVAL = List.of(
            "shutdown_window", "emergency_work_escalation");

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

    @BeforeEach
    void resetDatabaseAndClock() throws Exception {
        clock.setInstant(T0);
        keySequence.set(0);
        cleanupBusinessRows();
        seedDatabase();
        insertUser("supervisor2", "第二维修主管", "supervisor", null);
    }

    @Test
    void fullPermitLifecyclePersistsMysqlRowsProjectionsAuditAndIdempotency() throws Exception {
        long operatorId = userId("operator1");
        long technicianId = userId("technician1");
        long supervisorId = userId("supervisor1");
        long storekeeperId = userId("storekeeper1");
        String operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        String technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        String supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        String storekeeperToken = token(storekeeperId, "storekeeper1", Role.STOREKEEPER, null);
        long workOrderId = createAcceptedOrder(operatorToken, supervisorToken, technicianToken,
                technicianId, "CP-01-001", "overheat", "设备高温");
        String confirmPath = confirmPath(workOrderId);
        String reviewPath = reviewPath(workOrderId);
        String listPath = permitsPath(workOrderId);

        HttpResponse<String> initialSupervisor = get(listPath, supervisorToken);
        assertThat(initialSupervisor.statusCode()).isEqualTo(200);
        Map<String, Object> initialSupervisorBody = json(initialSupervisor);
        assertThat(initialSupervisorBody.get("latest_version")).isEqualTo(0);
        assertThat((List<?>) initialSupervisorBody.get("permits")).isEmpty();
        HttpResponse<String> initialOperator = get(listPath, operatorToken);
        assertThat(initialOperator.statusCode()).isEqualTo(200);
        Map<String, Object> initialOperatorBody = json(initialOperator);
        assertThat(initialOperatorBody.get("latest_version")).isEqualTo(0);
        assertThat(initialOperatorBody).containsEntry("current", null);

        String firstBody = fullConfirmBody(0, fullSatisfiedChecks());
        HttpResponse<String> confirmed = postJson(confirmPath, firstBody, technicianToken,
                "mysql-confirm-0001", Map.of("X-Trace-Id", "trace-mysql-confirm-0001"));
        assertThat(confirmed.statusCode()).isEqualTo(200);
        assertThat(confirmed.headers().firstValue("Idempotent-Replay")).isEmpty();
        Map<String, Object> confirmedBody = json(confirmed);
        assertThat(confirmedBody.keySet()).containsExactlyInAnyOrder(
                "work_order_id", "order_no", "status", "permit");
        JsonAssertions.assertFields(confirmedBody,
                "work_order_id", workOrderId, "order_no", "WO-20261217-0001", "status", "accepted");
        Map<String, Object> version1 = map(confirmedBody.get("permit"));
        long permitId1 = longValue(version1, "id");
        JsonAssertions.assertFields(version1,
                "version", 1, "risk_level", "full",
                "result", "APPROVAL_REQUIRED", "evaluated_at", "2026-12-17T01:00:00Z",
                "created_by", technicianId);
        assertThat(mapList(version1.get("checks"))).hasSize(7);

        List<Map<String, Object>> permitRows = jdbcTemplate.queryForList(
                "select * from safety_permit where work_order_id = ? order by version asc", workOrderId);
        assertThat(permitRows).hasSize(1);
        Map<String, Object> permitRow = permitRows.getFirst();
        JdbcRowAssertions.assertFields(permitRow,
                "id", permitId1, "version", 1,
                "risk_level", "full", "result", "APPROVAL_REQUIRED",
                "created_by", technicianId);
        assertThat(timestamp(permitRow.get("evaluated_at"))).isEqualTo(T0);
        assertThat(timestamp(permitRow.get("created_at"))).isEqualTo(T0);

        List<Map<String, Object>> checkRows = jdbcTemplate.queryForList(
                "select * from safety_permit_check where permit_id = ? order by id asc", permitId1);
        assertThat(checkRows).hasSize(7);
        assertThat(checkRows.stream().map(row -> row.get("check_code")).toList())
                .containsExactly("loto", "energy_isolation", "technician_qualified",
                        "work_instruction_approved", "key_equipment_permit",
                        "shutdown_window", "emergency_work_escalation");
        for (int i = 0; i < 5; i++) {
            Map<String, Object> row = checkRows.get(i);
            String code = FULL_BLOCKING.get(i);
            JdbcRowAssertions.assertBooleanColumn(row, "required", true);
            JdbcRowAssertions.assertFields(row,
                    "check_type", "blocking", "status", "satisfied",
                    "evidence", code + "-证据", "submitted_by", technicianId,
                    "reviewed_by", null, "reviewed_at", null, "review_comment", null);
            assertThat(timestamp(row.get("submitted_at"))).isEqualTo(T0);
            assertThat(timestamp(row.get("created_at"))).isEqualTo(T0);
            assertThat(timestamp(row.get("updated_at"))).isEqualTo(T0);
        }
        for (int i = 5; i < 7; i++) {
            Map<String, Object> row = checkRows.get(i);
            JdbcRowAssertions.assertBooleanColumn(row, "required", true);
            JdbcRowAssertions.assertFields(row,
                    "check_type", "approval", "status", "pending",
                    "evidence", null, "submitted_by", null, "submitted_at", null,
                    "reviewed_by", null, "reviewed_at", null, "review_comment", null);
        }

        Map<String, Object> confirmAudit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'work_order.safety_confirmed' and object_id = ?",
                workOrderId);
        assertAuditFields(confirmAudit, technicianId, "technician", "trace-mysql-confirm-0001", true);
        assertThat(parseJson(confirmAudit.get("before")))
                .containsEntry("permit_version", 0)
                .containsEntry("permit_result", "HOLD");
        Map<String, Object> confirmAfter = parseJson(confirmAudit.get("after"));
        JsonAssertions.assertFields(confirmAfter,
                "permit_version", 1, "permit_result", "APPROVAL_REQUIRED", "risk_level", "full");
        assertThat(mapList(confirmAfter.get("checks"))).hasSize(5);
        assertThat(mapList(confirmAfter.get("checks"))).allSatisfy(item ->
                assertThat(item.get("decision")).isEqualTo("satisfied"));

        Map<String, Object> confirmIdempotency = jdbcTemplate.queryForMap(
                "select * from idempotency_record where actor_id = ? "
                        + "and endpoint = 'POST /api/work-orders/{id}/safety-confirmations' "
                        + "and idempotency_key = 'mysql-confirm-0001'", technicianId);
        assertIdempotencyRow(confirmIdempotency,
                HashService.requestHash("POST", confirmPath, null, firstBody));
        Map<String, Object> storedConfirmResponse = parseJson(confirmIdempotency.get("response_body"));
        JsonAssertions.assertFields(map(storedConfirmResponse.get("permit")), "version", 1);

        String reorderedConfirm = "{\"checks\":"
                + jsonMapper.writeValueAsString(fullSatisfiedChecks()) + ",\"expected_version\":0}";
        HttpResponse<String> confirmReplay = postJson(confirmPath, reorderedConfirm, technicianToken,
                "mysql-confirm-0001", Map.of());
        assertReplay(confirmReplay, confirmedBody);
        assertThat(countWhere("safety_permit", "work_order_id = " + workOrderId)).isEqualTo(1);
        assertThat(countWhere("safety_permit_check", "permit_id = " + permitId1)).isEqualTo(7);
        assertThat(countWhere("audit_log",
                "action = 'work_order.safety_confirmed' and object_id = " + workOrderId)).isEqualTo(1);

        assertError(postJson(confirmPath, fullConfirmBody(0, fullFailedChecks("loto")),
                technicianToken, "mysql-confirm-0001", Map.of()),
                409, "IDEMPOTENCY_KEY_CONFLICT");

        HttpResponse<String> staleConfirm = postJson(confirmPath, firstBody, technicianToken,
                "mysql-confirm-0002", Map.of());
        assertError(staleConfirm, 409, "PERMIT_VERSION_CONFLICT");
        assertThat(countWhere("safety_permit", "work_order_id = " + workOrderId)).isEqualTo(1);
        assertThat(countWhere("idempotency_record",
                "idempotency_key = 'mysql-confirm-0002'")).isZero();

        String reviewBody = reviewBody(1, List.of(
                decision("shutdown_window", "approve", "同意停机窗口"),
                decision("emergency_work_escalation", "approve", null)));
        HttpResponse<String> reviewed = postJson(reviewPath, reviewBody, supervisorToken,
                "mysql-review-0001", Map.of("X-Trace-Id", "trace-mysql-review-0001"));
        assertThat(reviewed.statusCode()).isEqualTo(200);
        Map<String, Object> reviewedBody = json(reviewed);
        Map<String, Object> version2 = map(reviewedBody.get("permit"));
        long permitId2 = longValue(version2, "id");
        assertThat(permitId2).isGreaterThan(permitId1);
        JsonAssertions.assertFields(version2, "version", 2, "result", "RELEASE", "created_by", supervisorId);

        List<Map<String, Object>> permitRowsAfterReview = jdbcTemplate.queryForList(
                "select * from safety_permit where work_order_id = ? order by version asc", workOrderId);
        assertThat(permitRowsAfterReview).hasSize(2);
        JdbcRowAssertions.assertFields(permitRowsAfterReview.get(1),
                "version", 2, "result", "RELEASE", "created_by", supervisorId);
        List<Map<String, Object>> version2CheckRows = jdbcTemplate.queryForList(
                "select * from safety_permit_check where permit_id = ? order by id asc", permitId2);
        assertThat(version2CheckRows).hasSize(7);
        for (int i = 0; i < 5; i++) {
            Map<String, Object> row = version2CheckRows.get(i);
            JdbcRowAssertions.assertFields(row,
                    "status", "satisfied", "evidence", FULL_BLOCKING.get(i) + "-证据",
                    "submitted_by", technicianId, "reviewed_by", null);
            assertThat(timestamp(row.get("submitted_at"))).isEqualTo(T0);
        }
        Map<String, Object> shutdownRow = version2CheckRows.get(5);
        JdbcRowAssertions.assertFields(shutdownRow,
                "status", "approved", "reviewed_by", supervisorId, "review_comment", "同意停机窗口");
        assertThat(timestamp(shutdownRow.get("reviewed_at"))).isEqualTo(T0);
        assertThat(timestamp(shutdownRow.get("created_at"))).isEqualTo(T0);
        assertThat(timestamp(shutdownRow.get("updated_at"))).isEqualTo(T0);
        Map<String, Object> emergencyRow = version2CheckRows.get(6);
        JdbcRowAssertions.assertFields(emergencyRow,
                "status", "approved", "reviewed_by", supervisorId, "review_comment", null);

        Map<String, Object> reviewAudit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'work_order.safety_reviewed' and object_id = ?",
                workOrderId);
        assertAuditFields(reviewAudit, supervisorId, "supervisor", "trace-mysql-review-0001", false);
        assertThat(parseJson(reviewAudit.get("before")))
                .containsEntry("permit_version", 1)
                .containsEntry("permit_result", "APPROVAL_REQUIRED");
        Map<String, Object> reviewAfter = parseJson(reviewAudit.get("after"));
        JsonAssertions.assertFields(reviewAfter,
                "permit_version", 2, "permit_result", "RELEASE", "review_comment", "同意停机窗口");
        assertThat(mapList(reviewAfter.get("decisions"))).containsExactly(
                Map.of("check_code", "shutdown_window", "decision", "approved"),
                Map.of("check_code", "emergency_work_escalation", "decision", "approved"));

        Map<String, Object> reviewIdempotency = jdbcTemplate.queryForMap(
                "select * from idempotency_record where actor_id = ? "
                        + "and endpoint = 'POST /api/work-orders/{id}/safety-permits/review' "
                        + "and idempotency_key = 'mysql-review-0001'", supervisorId);
        assertIdempotencyRow(reviewIdempotency,
                HashService.requestHash("POST", reviewPath, null, reviewBody));

        HttpResponse<String> reviewReplay = postJson(reviewPath, reviewBody, supervisorToken,
                "mysql-review-0001", Map.of());
        assertReplay(reviewReplay, reviewedBody);
        assertThat(countWhere("safety_permit", "work_order_id = " + workOrderId)).isEqualTo(2);
        assertThat(countWhere("audit_log",
                "action = 'work_order.safety_reviewed' and object_id = " + workOrderId)).isEqualTo(1);

        assertError(postJson(reviewPath,
                reviewBody(1, List.of(decision("shutdown_window", "reject", "不同意"))),
                supervisorToken, "mysql-review-0001", Map.of()),
                409, "IDEMPOTENCY_KEY_CONFLICT");

        List<Map<String, Object>> resubmitChecks = fullSatisfiedChecks();
        resubmitChecks.set(0, check("loto", true, "重新确认"));
        HttpResponse<String> resubmitted = postJson(confirmPath,
                fullConfirmBody(2, resubmitChecks), technicianToken, "mysql-confirm-0003", Map.of());
        assertThat(resubmitted.statusCode()).isEqualTo(200);
        Map<String, Object> version3 = map(json(resubmitted).get("permit"));
        long permitId3 = longValue(version3, "id");
        JsonAssertions.assertFields(version3, "version", 3, "result", "APPROVAL_REQUIRED");
        List<Map<String, Object>> version3CheckRows = jdbcTemplate.queryForList(
                "select * from safety_permit_check where permit_id = ? order by id asc", permitId3);
        assertThat(version3CheckRows).hasSize(7);
        assertThat(version3CheckRows.getFirst().get("evidence")).isEqualTo("重新确认");
        for (int i = 5; i < 7; i++) {
            Map<String, Object> row = version3CheckRows.get(i);
            JdbcRowAssertions.assertFields(row,
                    "status", "pending", "reviewed_by", null,
                    "reviewed_at", null, "review_comment", null);
        }
        List<Map<String, Object>> confirmAudits = jdbcTemplate.queryForList(
                "select * from audit_log where action = 'work_order.safety_confirmed' "
                        + "and object_id = ? order by id asc", workOrderId);
        assertThat(confirmAudits).hasSize(2);
        assertThat(parseJson(confirmAudits.get(1).get("before")))
                .containsEntry("permit_version", 2)
                .containsEntry("permit_result", "RELEASE");
        assertThat(parseJson(confirmAudits.get(1).get("after")))
                .containsEntry("permit_version", 3)
                .containsEntry("permit_result", "APPROVAL_REQUIRED");

        HttpResponse<String> operatorView = get(listPath, operatorToken);
        assertThat(operatorView.statusCode()).isEqualTo(200);
        Map<String, Object> operatorBody = json(operatorView);
        assertThat(operatorBody.keySet()).containsExactlyInAnyOrder("latest_version", "current");
        JsonAssertions.assertFields(operatorBody, "latest_version", 3);
        assertThat(map(operatorBody.get("current")).keySet())
                .containsExactlyInAnyOrder("version", "result", "evaluated_at");
        JsonAssertions.assertFields(map(operatorBody.get("current")),
                "version", 3,
                "result", "APPROVAL_REQUIRED");

        HttpResponse<String> technicianView = get(listPath, technicianToken);
        assertThat(technicianView.statusCode()).isEqualTo(200);
        Map<String, Object> technicianBody = json(technicianView);
        JsonAssertions.assertFields(technicianBody, "latest_version", 3);
        List<Map<String, Object>> technicianPermits = mapList(technicianBody.get("permits"));
        assertThat(technicianPermits.stream().map(p -> (Integer) p.get("version")).toList())
                .containsExactly(1, 2, 3);
        for (Map<String, Object> permit : technicianPermits) {
            for (Map<String, Object> check : mapList(permit.get("checks"))) {
                assertThat(check).doesNotContainKey("review_comment");
            }
        }
        Map<String, Object> technicianV2Shutdown = checkByCode(
                mapList(technicianPermits.get(1).get("checks")), "shutdown_window");
        JsonAssertions.assertFields(technicianV2Shutdown, "reviewed_by", supervisorId, "evidence", null);

        HttpResponse<String> supervisorView = get(listPath, supervisorToken);
        assertThat(supervisorView.statusCode()).isEqualTo(200);
        List<Map<String, Object>> supervisorPermits = mapList(json(supervisorView).get("permits"));
        assertThat(supervisorPermits).hasSize(3);
        Map<String, Object> supervisorV2Shutdown = checkByCode(
                mapList(supervisorPermits.get(1).get("checks")), "shutdown_window");
        JsonAssertions.assertFields(supervisorV2Shutdown, "review_comment", "同意停机窗口");

        assertError(get(listPath, storekeeperToken), 403, "FORBIDDEN");

        HttpResponse<String> missingConfirmKey = postJson(confirmPath,
                fullConfirmBody(3, fullSatisfiedChecks()), technicianToken, null, Map.of());
        assertError(missingConfirmKey, 400, "IDEMPOTENCY_KEY_REQUIRED");
        HttpResponse<String> missingReviewKey = postJson(reviewPath,
                reviewBody(3, List.of(decision("shutdown_window", "approve", null))),
                supervisorToken, null, Map.of());
        assertError(missingReviewKey, 400, "IDEMPOTENCY_KEY_REQUIRED");
    }

    @Test
    void cClassValidationStateAndReturnedOrderInMysql() throws Exception {
        long operatorId = userId("operator1");
        long technicianId = userId("technician1");
        long supervisorId = userId("supervisor1");
        String operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        String technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        String supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);

        long cOrderId = createAcceptedOrder(operatorToken, supervisorToken, technicianToken,
                technicianId, "CP-01-002", "noise", "C 类异响");
        String cConfirmPath = confirmPath(cOrderId);
        String cReviewPath = reviewPath(cOrderId);

        HttpResponse<String> fullOnC = postJson(cConfirmPath,
                fullConfirmBody(0, fullSatisfiedChecks()), technicianToken, "mysql-c-0001", Map.of());
        assertError(fullOnC, 400, "VALIDATION_ERROR");
        assertThat(countWhere("safety_permit", "work_order_id = " + cOrderId)).isZero();

        HttpResponse<String> cCreated = postJson(cConfirmPath, cConfirmBody(0, true, "已挂牌"),
                technicianToken, "mysql-c-0002", Map.of());
        assertThat(cCreated.statusCode()).isEqualTo(200);
        Map<String, Object> cVersion1 = map(json(cCreated).get("permit"));
        JsonAssertions.assertFields(cVersion1, "version", 1, "risk_level", "simplified", "result", "RELEASE");
        assertThat(mapList(cVersion1.get("checks"))).hasSize(1);
        long cPermitId1 = longValue(cVersion1, "id");
        Map<String, Object> cPermitRow = jdbcTemplate.queryForMap(
                "select * from safety_permit where id = ?", cPermitId1);
        JdbcRowAssertions.assertFields(cPermitRow, "risk_level", "simplified", "result", "RELEASE");
        List<Map<String, Object>> cChecks = jdbcTemplate.queryForList(
                "select * from safety_permit_check where permit_id = ? order by id asc", cPermitId1);
        assertThat(cChecks).hasSize(1);
        JdbcRowAssertions.assertFields(cChecks.getFirst(),
                "check_code", "loto", "check_type", "blocking",
                "status", "satisfied", "evidence", "已挂牌");

        HttpResponse<String> cReview = postJson(cReviewPath,
                reviewBody(1, List.of(decision("shutdown_window", "approve", null))),
                supervisorToken, "mysql-c-0003", Map.of());
        assertError(cReview, 409, "INVALID_TRANSITION");
        assertThat(countWhere("safety_permit", "work_order_id = " + cOrderId)).isEqualTo(1);
        assertThat(countWhere("audit_log",
                "action = 'work_order.safety_reviewed' and object_id = " + cOrderId)).isZero();

        HttpResponse<String> cHold = postJson(cConfirmPath, cConfirmBody(1, false, "未挂牌"),
                technicianToken, "mysql-c-0004", Map.of());
        assertThat(cHold.statusCode()).isEqualTo(200);
        assertThat(map(json(cHold).get("permit")).get("result")).isEqualTo("HOLD");
        Map<String, Object> cPermit2 = jdbcTemplate.queryForMap(
                "select * from safety_permit where work_order_id = ? and version = 2", cOrderId);
        JdbcRowAssertions.assertFields(cPermit2, "result", "HOLD");
        Map<String, Object> cFailedCheck = jdbcTemplate.queryForMap(
                "select * from safety_permit_check where permit_id = ?",
                JdbcRowAssertions.longValue(cPermit2, "id"));
        JdbcRowAssertions.assertFields(cFailedCheck, "status", "failed", "evidence", "未挂牌");

        long aOrderId = createAcceptedOrder(operatorToken, supervisorToken, technicianToken,
                technicianId, "CP-01-001", "overheat", "A 类高温");
        String aConfirmPath = confirmPath(aOrderId);
        String aReviewPath = reviewPath(aOrderId);
        HttpResponse<String> aCreated = postJson(aConfirmPath, fullConfirmBody(0, fullSatisfiedChecks()),
                technicianToken, "mysql-a-0001", Map.of());
        assertThat(aCreated.statusCode()).isEqualTo(200);

        List<String> invalidReviewBodies = List.of(
                "{}",
                "{\"expected_version\":1}",
                "{\"expected_version\":1,\"decisions\":[]}",
                reviewBody(1, List.of(decision("shutdown_window", "approved", null))),
                reviewBody(1, List.of(decision("bogus", "approve", null))),
                reviewBody(1, List.of(decision("loto", "approve", null))),
                reviewBody(1, List.of(
                        decision("shutdown_window", "approve", null),
                        decision("shutdown_window", "reject", null))),
                reviewBody(1, List.of(decision("shutdown_window", "approve", "x".repeat(501)))),
                "{\"expected_version\":1,\"decisions\":[{\"check_code\":\"shutdown_window\","
                        + "\"decision\":\"approve\",\"extra\":true}]}");
        assertAllInvalid(aReviewPath, invalidReviewBodies, supervisorToken, "mysql-a-invalid-0001");
        assertThat(countWhere("safety_permit", "work_order_id = " + aOrderId)).isEqualTo(1);
        HttpResponse<String> staleReview = postJson(aReviewPath,
                reviewBody(0, List.of(decision("shutdown_window", "approve", null))),
                supervisorToken, "mysql-a-0002", Map.of());
        assertError(staleReview, 409, "PERMIT_VERSION_CONFLICT");

        long noPermitOrderId = createAcceptedOrder(operatorToken, supervisorToken, technicianToken,
                technicianId, "CP-01-003", "vibration", "无许可记录");
        HttpResponse<String> reviewNoPermit = postJson(reviewPath(noPermitOrderId),
                reviewBody(0, List.of(decision("shutdown_window", "approve", null))),
                supervisorToken, "mysql-nopermit-0001", Map.of());
        assertError(reviewNoPermit, 409, "PERMIT_VERSION_CONFLICT");

        long assignedOrderId = createManualOrder(operatorToken, "CP-01-003", "overheat", "已派单未接单");
        dispatchOrder(supervisorToken, assignedOrderId, technicianId);
        HttpResponse<String> confirmWrongState = postJson(confirmPath(assignedOrderId),
                fullConfirmBody(0, fullSatisfiedChecks()), technicianToken, "mysql-state-0001", Map.of());
        assertError(confirmWrongState, 409, "INVALID_TRANSITION");
        HttpResponse<String> reviewWrongState = postJson(reviewPath(assignedOrderId),
                reviewBody(1, List.of(decision("shutdown_window", "approve", null))),
                supervisorToken, "mysql-state-0002", Map.of());
        assertError(reviewWrongState, 409, "INVALID_TRANSITION");
        List<Map<String, Object>> rejectedAudits = jdbcTemplate.queryForList(
                "select * from audit_log where action = 'work_order.transition_rejected' "
                        + "and object_id = ? order by id asc", assignedOrderId);
        assertThat(rejectedAudits).hasSize(2);
        assertThat(parseJson(rejectedAudits.get(0).get("after")).get("attempted_action"))
                .isEqualTo("safety_confirm");
        assertThat(parseJson(rejectedAudits.get(1).get("after")).get("attempted_action"))
                .isEqualTo("safety_review");
        assertThat(countWhere("safety_permit", "work_order_id = " + assignedOrderId)).isZero();

        long returnedOrderId = createAcceptedOrder(supervisorToken, supervisorToken, technicianToken,
                technicianId, "CP-02-001", "overheat", "返工工单");
        jdbcTemplate.update("update work_order set status = 'returned' where id = ?", returnedOrderId);
        String returnedConfirmPath = confirmPath(returnedOrderId);
        String returnedReviewPath = reviewPath(returnedOrderId);
        HttpResponse<String> returnedConfirm = postJson(returnedConfirmPath,
                fullConfirmBody(0, fullSatisfiedChecks()), technicianToken, "mysql-returned-0001", Map.of());
        assertThat(returnedConfirm.statusCode()).isEqualTo(200);
        assertThat(map(json(returnedConfirm).get("permit")).get("result")).isEqualTo("APPROVAL_REQUIRED");
        HttpResponse<String> returnedReview = postJson(returnedReviewPath,
                reviewBody(1, List.of(
                        decision("shutdown_window", "approve", null),
                        decision("emergency_work_escalation", "approve", null))),
                supervisorToken, "mysql-returned-0002", Map.of());
        assertThat(returnedReview.statusCode()).isEqualTo(200);
        assertThat(map(json(returnedReview).get("permit")).get("result")).isEqualTo("RELEASE");
        assertThat(jdbcTemplate.queryForObject(
                "select status from work_order where id = ?", String.class, returnedOrderId))
                .isEqualTo("returned");
        assertThat(countWhere("safety_permit", "work_order_id = " + returnedOrderId)).isEqualTo(2);
    }

    @Test
    void concurrentSameVersionOnlyOneSucceedsC10InMysql() throws Exception {
        long operatorId = userId("operator1");
        long technicianId = userId("technician1");
        long supervisorId = userId("supervisor1");
        long supervisor2Id = userId("supervisor2");
        String operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        String technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        String supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        String supervisor2Token = token(supervisor2Id, "supervisor2", Role.SUPERVISOR, null);

        long workOrderId = createAcceptedOrder(operatorToken, supervisorToken, technicianToken,
                technicianId, "CP-01-001", "overheat", "并发审批");
        String confirmPath = confirmPath(workOrderId);
        String reviewPath = reviewPath(workOrderId);
        HttpResponse<String> confirmed = postJson(confirmPath, fullConfirmBody(0, fullSatisfiedChecks()),
                technicianToken, "mysql-c10-confirm-0001", Map.of());
        assertThat(confirmed.statusCode()).isEqualTo(200);

        String reviewBody1 = reviewBody(1, List.of(decision("shutdown_window", "approve", null)));
        String reviewBody2 = reviewBody(1, List.of(decision("emergency_work_escalation", "approve", null)));
        List<HttpResponse<String>> reviewResponses = runConcurrently(2, index -> {
            String body = index == 0 ? reviewBody1 : reviewBody2;
            String bearerToken = index == 0 ? supervisorToken : supervisor2Token;
            String key = index == 0 ? "mysql-c10-review-0001" : "mysql-c10-review-0002";
            return () -> postJson(reviewPath, body, bearerToken, key, Map.of());
        });
        assertSingleSuccessAndVersionConflict(reviewResponses);

        List<Map<String, Object>> permitRows = jdbcTemplate.queryForList(
                "select * from safety_permit where work_order_id = ? order by version asc", workOrderId);
        assertThat(permitRows).hasSize(2);
        JdbcRowAssertions.assertFields(permitRows.get(1), "version", 2);
        long version2Id = JdbcRowAssertions.longValue(permitRows.get(1), "id");
        List<Map<String, Object>> version2Checks = jdbcTemplate.queryForList(
                "select * from safety_permit_check where permit_id = ? order by id asc", version2Id);
        assertThat(version2Checks).hasSize(7);
        Map<String, Object> shutdownCheck = checkByCode(version2Checks, "shutdown_window");
        Map<String, Object> emergencyCheck = checkByCode(version2Checks, "emergency_work_escalation");
        long approvedCount = List.of(shutdownCheck, emergencyCheck).stream()
                .filter(row -> "approved".equals(row.get("status")))
                .count();
        assertThat(approvedCount).isEqualTo(1);
        long winnerId = "approved".equals(shutdownCheck.get("status"))
                ? JdbcRowAssertions.longValue(shutdownCheck, "reviewed_by")
                : JdbcRowAssertions.longValue(emergencyCheck, "reviewed_by");
        assertThat(winnerId).isIn(supervisorId, supervisor2Id);
        Map<String, Object> pendingCheck = "approved".equals(shutdownCheck.get("status"))
                ? emergencyCheck : shutdownCheck;
        JdbcRowAssertions.assertFields(pendingCheck, "status", "pending", "reviewed_by", null);
        assertThat(countWhere("safety_permit_check",
                "permit_id in (select id from safety_permit where work_order_id = " + workOrderId + ")"))
                .isEqualTo(14);
        List<Map<String, Object>> reviewAudits = jdbcTemplate.queryForList(
                "select * from audit_log where action = 'work_order.safety_reviewed' "
                        + "and object_id = ?", workOrderId);
        assertThat(reviewAudits).hasSize(1);
        assertThat(JdbcRowAssertions.longValue(reviewAudits.getFirst(), "actor_id")).isEqualTo(winnerId);
        assertThat(countWhere("idempotency_record",
                "endpoint = 'POST /api/work-orders/{id}/safety-permits/review' "
                        + "and state = 'completed'")).isEqualTo(1);
        assertThat(countWhere("idempotency_record", "state = 'processing'")).isZero();

        long cOrderId = createAcceptedOrder(operatorToken, supervisorToken, technicianToken,
                technicianId, "CP-01-002", "overheat", "并发确认");
        String cConfirmPath = confirmPath(cOrderId);
        String body = cConfirmBody(0, true, "并发挂牌");
        List<HttpResponse<String>> confirmResponses = runConcurrently(2, index -> {
            String key = index == 0 ? "mysql-c10-confirm-0002" : "mysql-c10-confirm-0003";
            return () -> postJson(cConfirmPath, body, technicianToken, key, Map.of());
        });
        assertSingleSuccessAndVersionConflict(confirmResponses);
        assertThat(countWhere("safety_permit", "work_order_id = " + cOrderId)).isEqualTo(1);
        assertThat(countWhere("audit_log",
                "action = 'work_order.safety_confirmed' and object_id = " + cOrderId)).isEqualTo(1);
        assertThat(countWhere("idempotency_record",
                "endpoint = 'POST /api/work-orders/{id}/safety-confirmations' "
                        + "and state = 'completed' "
                        + "and idempotency_key in ('mysql-c10-confirm-0002', 'mysql-c10-confirm-0003')"))
                .isEqualTo(1);
    }

    @Test
    void v13CheckConstraintRejectsHalfFilledOrReversedValidityAndLegacyReleaseIsRejected() throws Exception {
        long operatorId = userId("operator1");
        long technicianId = userId("technician1");
        long supervisorId = userId("supervisor1");
        String operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        String technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        String supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        Instant shiftEnd = Instant.parse("2026-12-17T08:00:00Z"); // 16:00 +08

        long workOrderId = createAcceptedOrder(operatorToken, supervisorToken, technicianToken,
                technicianId, "CP-01-002", "noise", "V13 旧放行票");

        // V13 允许双空旧票行存在（成对 CHECK 只禁止半填充）。
        jdbcTemplate.update("insert into safety_permit "
                        + "(work_order_id, version, risk_level, result, evaluated_at, created_by) "
                        + "values (?, 1, 'simplified', 'RELEASE', ?, ?)",
                workOrderId, Timestamp.from(T0), supervisorId);
        long legacyPermitId = jdbcTemplate.queryForObject(
                "select id from safety_permit where work_order_id = ? and version = 1",
                Long.class, workOrderId);
        jdbcTemplate.update("insert into safety_permit_check "
                        + "(permit_id, check_code, check_type, required, status, evidence, submitted_by, submitted_at) "
                        + "values (?, 'loto', 'blocking', 1, 'satisfied', '旧票证据', ?, ?)",
                legacyPermitId, technicianId, Timestamp.from(T0));

        HttpResponse<String> legacyStart = postJson("/api/work-orders/" + workOrderId + "/start",
                "{\"expected_permit_version\":1}", technicianToken,
                "v13-legacy-start-0001", Map.of());
        assertError(legacyStart, 409, "SAFETY_PERMIT_NOT_RELEASED");
        assertThat(jdbcTemplate.queryForObject(
                "select status from work_order where id = ?", String.class, workOrderId))
                .isEqualTo("accepted");

        assertThatThrownBy(() -> jdbcTemplate.update("insert into safety_permit "
                        + "(work_order_id, version, risk_level, result, evaluated_at, created_by, "
                        + "valid_from, valid_until) values (?, 3, 'simplified', 'HOLD', ?, ?, ?, null)",
                workOrderId, Timestamp.from(T0), supervisorId, Timestamp.from(T0)))
                .isInstanceOf(DataAccessException.class).hasMessageContaining("chk_safety_permit_validity");
        assertThatThrownBy(() -> jdbcTemplate.update("insert into safety_permit "
                        + "(work_order_id, version, risk_level, result, evaluated_at, created_by, "
                        + "valid_from, valid_until) values (?, 4, 'simplified', 'HOLD', ?, ?, null, ?)",
                workOrderId, Timestamp.from(T0), supervisorId, Timestamp.from(shiftEnd)))
                .isInstanceOf(DataAccessException.class).hasMessageContaining("chk_safety_permit_validity");
        assertThatThrownBy(() -> jdbcTemplate.update("insert into safety_permit "
                        + "(work_order_id, version, risk_level, result, evaluated_at, created_by, "
                        + "valid_from, valid_until) values (?, 5, 'simplified', 'HOLD', ?, ?, ?, ?)",
                workOrderId, Timestamp.from(T0), supervisorId,
                Timestamp.from(shiftEnd), Timestamp.from(T0)))
                .isInstanceOf(DataAccessException.class).hasMessageContaining("chk_safety_permit_validity");

        // 有效成对有效期的新票可以通过开工闸门，说明旧票失败来自有效性而非夹具本身。
        jdbcTemplate.update("insert into safety_permit "
                        + "(work_order_id, version, risk_level, result, evaluated_at, created_by, "
                        + "valid_from, valid_until) values (?, 2, 'simplified', 'RELEASE', ?, ?, ?, ?)",
                workOrderId, Timestamp.from(T0), supervisorId,
                Timestamp.from(T0), Timestamp.from(shiftEnd));
        long validPermitId = jdbcTemplate.queryForObject(
                "select id from safety_permit where work_order_id = ? and version = 2",
                Long.class, workOrderId);
        jdbcTemplate.update("insert into safety_permit_check "
                        + "(permit_id, check_code, check_type, required, status, evidence, submitted_by, "
                        + "submitted_at, created_at, updated_at) "
                        + "values (?, 'loto', 'blocking', 1, 'satisfied', '新票证据', ?, ?, ?, ?)",
                validPermitId, technicianId, Timestamp.from(T0), Timestamp.from(T0), Timestamp.from(T0));
        HttpResponse<String> validStart = postJson("/api/work-orders/" + workOrderId + "/start",
                "{\"expected_permit_version\":2}", technicianToken,
                "v13-valid-start-0001", Map.of());
        assertThat(validStart.statusCode()).isEqualTo(200);
        assertThat(json(validStart).get("status")).isEqualTo("in_progress");
    }

    private static String confirmPath(long workOrderId) {
        return "/api/work-orders/" + workOrderId + "/safety-confirmations";
    }

    private static String reviewPath(long workOrderId) {
        return "/api/work-orders/" + workOrderId + "/safety-permits/review";
    }

    private static String permitsPath(long workOrderId) {
        return "/api/work-orders/" + workOrderId + "/safety-permits";
    }

    private void assertAuditFields(Map<String, Object> audit, long actorId, String actorRole,
                                   String traceId, boolean assertIp) {
        JdbcRowAssertions.assertFields(audit,
                "actor_id", actorId, "actor_role", actorRole,
                "object_type", "work_order", "trace_id", traceId);
        assertThat(timestamp(audit.get("created_at"))).isEqualTo(T0);
        if (assertIp) {
            assertThat((String) audit.get("ip")).isNotBlank();
        }
    }

    private void assertIdempotencyRow(Map<String, Object> row, String requestHash) {
        JdbcRowAssertions.assertFields(row, "state", "completed", "request_hash", requestHash);
        assertThat(JdbcRowAssertions.intValue(row, "response_status")).isEqualTo(200);
    }

    private void assertReplay(HttpResponse<String> response, Map<String, Object> expectedBody) {
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(response)).isEqualTo(expectedBody);
    }

    private void assertAllInvalid(String path, List<String> bodies, String bearerToken, String key)
            throws Exception {
        for (String body : bodies) {
            HttpResponse<String> invalid = postJson(path, body, bearerToken, key, Map.of());
            assertThat(invalid.statusCode()).as(body).isEqualTo(400);
            assertThat(json(invalid).get("code")).as(body).isEqualTo("VALIDATION_ERROR");
        }
    }

    private void assertSingleSuccessAndVersionConflict(List<HttpResponse<String>> responses) {
        long successCount = responses.stream().filter(response -> response.statusCode() == 200).count();
        long conflictCount = responses.stream()
                .filter(response -> response.statusCode() == 409
                        && "PERMIT_VERSION_CONFLICT".equals(json(response).get("code")))
                .count();
        assertThat(successCount).isEqualTo(1);
        assertThat(conflictCount).isEqualTo(1);
    }

    private long createManualOrder(String reporterToken, String assetCode,
                                   String faultTypeCode, String description) throws Exception {
        long equipmentId = equipmentId(assetCode);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("equipment_id", equipmentId);
        body.put("fault_type_code", faultTypeCode);
        body.put("description", description);
        body.put("is_downtime", false);
        HttpResponse<String> response = postJson("/api/work-orders",
                jsonMapper.writeValueAsString(body), reporterToken, nextKey("mysql-create"), Map.of());
        assertThat(response.statusCode()).isEqualTo(201);
        return JsonAssertions.longValue(json(response), "work_order_id");
    }

    private void dispatchOrder(String supervisorToken, long workOrderId, long technicianId) throws Exception {
        HttpResponse<String> dispatch = postJson("/api/work-orders/" + workOrderId + "/dispatch",
                "{\"technician_id\":" + technicianId + "}", supervisorToken,
                nextKey("mysql-dispatch"), Map.of());
        assertThat(dispatch.statusCode()).isEqualTo(200);
    }

    private long createAcceptedOrder(String reporterToken, String supervisorToken, String technicianToken,
                                     long technicianId, String assetCode, String faultTypeCode,
                                     String description) throws Exception {
        long workOrderId = createManualOrder(reporterToken, assetCode, faultTypeCode, description);
        dispatchOrder(supervisorToken, workOrderId, technicianId);
        HttpResponse<String> accept = postJson("/api/work-orders/" + workOrderId + "/accept",
                null, technicianToken, nextKey("mysql-accept"), Map.of());
        assertThat(accept.statusCode()).isEqualTo(200);
        return workOrderId;
    }

    private void insertUser(String username, String displayName, String role, String workshop) {
        if (workshop == null) {
            jdbcTemplate.update("insert into `user` "
                            + "(username, password_hash, display_name, role, workshop, enabled) "
                            + "select ?, password_hash, ?, ?, null, 1 from `user` where username = 'supervisor1'",
                    username, displayName, role);
        } else {
            jdbcTemplate.update("insert into `user` "
                            + "(username, password_hash, display_name, role, workshop, enabled) "
                            + "select ?, password_hash, ?, ?, ?, 1 from `user` where username = 'supervisor1'",
                    username, displayName, role, workshop);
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

    private List<Map<String, Object>> fullFailedChecks(String failedCode) {
        List<Map<String, Object>> checks = new ArrayList<>();
        for (String code : FULL_BLOCKING) {
            checks.add(check(code, !code.equals(failedCode), code + "-证据"));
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

    private static Map<String, Object> checkByCode(List<Map<String, Object>> checks, String code) {
        return checks.stream()
                .filter(check -> code.equals(check.get("check_code")))
                .findFirst()
                .orElseThrow();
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

