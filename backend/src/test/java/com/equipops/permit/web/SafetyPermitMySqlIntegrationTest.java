package com.equipops.permit.web;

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
class SafetyPermitMySqlIntegrationTest {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");
    private static final String PASSWORD = "DemoPass123";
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

    @BeforeEach
    void resetDatabaseAndClock() throws Exception {
        clock.setInstant(T0);
        keySequence.set(0);
        cleanupBusinessRows();
        DatabaseSeeder.seed(dataSource, PASSWORD);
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
        String confirmPath = "/api/work-orders/" + workOrderId + "/safety-confirmations";
        String reviewPath = "/api/work-orders/" + workOrderId + "/safety-permits/review";
        String listPath = "/api/work-orders/" + workOrderId + "/safety-permits";

        HttpResponse<String> initialSupervisor = getJson(listPath, supervisorToken);
        assertThat(initialSupervisor.statusCode()).isEqualTo(200);
        assertThat(json(initialSupervisor).get("latest_version")).isEqualTo(0);
        assertThat((List<?>) json(initialSupervisor).get("permits")).isEmpty();
        HttpResponse<String> initialOperator = getJson(listPath, operatorToken);
        assertThat(initialOperator.statusCode()).isEqualTo(200);
        assertThat(json(initialOperator).get("latest_version")).isEqualTo(0);
        assertThat(json(initialOperator).get("current")).isNull();

        String firstBody = fullConfirmBody(0, fullSatisfiedChecks());
        HttpResponse<String> confirmed = postJson(confirmPath, firstBody, technicianToken,
                "mysql-confirm-0001", Map.of("X-Trace-Id", "trace-mysql-confirm-0001"));
        assertThat(confirmed.statusCode()).isEqualTo(200);
        assertThat(confirmed.headers().firstValue("Idempotent-Replay")).isEmpty();
        Map<String, Object> confirmedBody = json(confirmed);
        assertThat(confirmedBody.keySet()).containsExactlyInAnyOrder(
                "work_order_id", "order_no", "status", "permit");
        assertThat(((Number) confirmedBody.get("work_order_id")).longValue()).isEqualTo(workOrderId);
        assertThat(confirmedBody.get("order_no")).isEqualTo("WO-20261217-0001");
        assertThat(confirmedBody.get("status")).isEqualTo("accepted");
        Map<String, Object> version1 = map(confirmedBody.get("permit"));
        long permitId1 = ((Number) version1.get("id")).longValue();
        assertThat(version1.get("version")).isEqualTo(1);
        assertThat(version1.get("risk_level")).isEqualTo("full");
        assertThat(version1.get("result")).isEqualTo("APPROVAL_REQUIRED");
        assertThat(version1.get("evaluated_at")).isEqualTo("2026-12-17T01:00:00Z");
        assertThat(((Number) version1.get("created_by")).longValue()).isEqualTo(technicianId);
        assertThat(maps(version1.get("checks"))).hasSize(7);

        List<Map<String, Object>> permitRows = jdbcTemplate.queryForList(
                "select * from safety_permit where work_order_id = ? order by version asc", workOrderId);
        assertThat(permitRows).hasSize(1);
        Map<String, Object> permitRow = permitRows.getFirst();
        assertThat(((Number) permitRow.get("id")).longValue()).isEqualTo(permitId1);
        assertThat(permitRow.get("version")).isEqualTo(1);
        assertThat(permitRow.get("risk_level")).isEqualTo("full");
        assertThat(permitRow.get("result")).isEqualTo("APPROVAL_REQUIRED");
        assertThat(timestamp(permitRow.get("evaluated_at"))).isEqualTo(T0);
        assertThat(((Number) permitRow.get("created_by")).longValue()).isEqualTo(technicianId);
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
            assertThat(row.get("check_type")).isEqualTo("blocking");
            assertThat(flag(row.get("required"))).isTrue();
            assertThat(row.get("status")).isEqualTo("satisfied");
            assertThat(row.get("evidence")).isEqualTo(code + "-证据");
            assertThat(((Number) row.get("submitted_by")).longValue()).isEqualTo(technicianId);
            assertThat(timestamp(row.get("submitted_at"))).isEqualTo(T0);
            assertThat(row.get("reviewed_by")).isNull();
            assertThat(row.get("reviewed_at")).isNull();
            assertThat(row.get("review_comment")).isNull();
            assertThat(timestamp(row.get("created_at"))).isEqualTo(T0);
            assertThat(timestamp(row.get("updated_at"))).isEqualTo(T0);
        }
        for (int i = 5; i < 7; i++) {
            Map<String, Object> row = checkRows.get(i);
            assertThat(row.get("check_type")).isEqualTo("approval");
            assertThat(flag(row.get("required"))).isTrue();
            assertThat(row.get("status")).isEqualTo("pending");
            assertThat(row.get("evidence")).isNull();
            assertThat(row.get("submitted_by")).isNull();
            assertThat(row.get("submitted_at")).isNull();
            assertThat(row.get("reviewed_by")).isNull();
            assertThat(row.get("reviewed_at")).isNull();
            assertThat(row.get("review_comment")).isNull();
        }

        Map<String, Object> confirmAudit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'work_order.safety_confirmed' and object_id = ?",
                workOrderId);
        assertThat(((Number) confirmAudit.get("actor_id")).longValue()).isEqualTo(technicianId);
        assertThat(confirmAudit.get("actor_role")).isEqualTo("technician");
        assertThat(confirmAudit.get("object_type")).isEqualTo("work_order");
        assertThat(confirmAudit.get("trace_id")).isEqualTo("trace-mysql-confirm-0001");
        assertThat((String) confirmAudit.get("ip")).isNotBlank();
        assertThat(timestamp(confirmAudit.get("created_at"))).isEqualTo(T0);
        assertThat(parseJson(confirmAudit.get("before")))
                .containsEntry("permit_version", 0)
                .containsEntry("permit_result", "HOLD");
        Map<String, Object> confirmAfter = parseJson(confirmAudit.get("after"));
        assertThat(confirmAfter.get("permit_version")).isEqualTo(1);
        assertThat(confirmAfter.get("permit_result")).isEqualTo("APPROVAL_REQUIRED");
        assertThat(confirmAfter.get("risk_level")).isEqualTo("full");
        assertThat(maps(confirmAfter.get("checks"))).hasSize(5);
        assertThat(maps(confirmAfter.get("checks"))).allSatisfy(item ->
                assertThat(item.get("decision")).isEqualTo("satisfied"));

        Map<String, Object> confirmIdempotency = jdbcTemplate.queryForMap(
                "select * from idempotency_record where actor_id = ? "
                        + "and endpoint = 'POST /api/work-orders/{id}/safety-confirmations' "
                        + "and idempotency_key = 'mysql-confirm-0001'", technicianId);
        assertThat(confirmIdempotency.get("state")).isEqualTo("completed");
        assertThat(confirmIdempotency.get("request_hash")).isEqualTo(
                HashService.requestHash("POST", confirmPath, null, firstBody));
        assertThat(((Number) confirmIdempotency.get("response_status")).intValue()).isEqualTo(200);
        Map<String, Object> storedConfirmResponse = parseJson(confirmIdempotency.get("response_body"));
        assertThat(map(storedConfirmResponse.get("permit")).get("version")).isEqualTo(1);

        String reorderedConfirm = "{\"checks\":"
                + jsonMapper.writeValueAsString(fullSatisfiedChecks()) + ",\"expected_version\":0}";
        HttpResponse<String> confirmReplay = postJson(confirmPath, reorderedConfirm, technicianToken,
                "mysql-confirm-0001", Map.of());
        assertThat(confirmReplay.statusCode()).isEqualTo(200);
        assertThat(confirmReplay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(confirmReplay)).isEqualTo(confirmedBody);
        assertThat(countWhere("safety_permit", "work_order_id = " + workOrderId)).isEqualTo(1);
        assertThat(countWhere("safety_permit_check", "permit_id = " + permitId1)).isEqualTo(7);
        assertThat(countWhere("audit_log",
                "action = 'work_order.safety_confirmed' and object_id = " + workOrderId)).isEqualTo(1);

        HttpResponse<String> confirmConflict = postJson(confirmPath,
                fullConfirmBody(0, fullFailedChecks("loto")), technicianToken,
                "mysql-confirm-0001", Map.of());
        assertThat(confirmConflict.statusCode()).isEqualTo(409);
        assertThat(json(confirmConflict).get("code")).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");

        HttpResponse<String> staleConfirm = postJson(confirmPath, firstBody, technicianToken,
                "mysql-confirm-0002", Map.of());
        assertThat(staleConfirm.statusCode()).isEqualTo(409);
        assertThat(json(staleConfirm).get("code")).isEqualTo("PERMIT_VERSION_CONFLICT");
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
        long permitId2 = ((Number) version2.get("id")).longValue();
        assertThat(permitId2).isGreaterThan(permitId1);
        assertThat(version2.get("version")).isEqualTo(2);
        assertThat(version2.get("result")).isEqualTo("RELEASE");
        assertThat(((Number) version2.get("created_by")).longValue()).isEqualTo(supervisorId);

        List<Map<String, Object>> permitRowsAfterReview = jdbcTemplate.queryForList(
                "select * from safety_permit where work_order_id = ? order by version asc", workOrderId);
        assertThat(permitRowsAfterReview).hasSize(2);
        assertThat(permitRowsAfterReview.get(1).get("version")).isEqualTo(2);
        assertThat(permitRowsAfterReview.get(1).get("result")).isEqualTo("RELEASE");
        assertThat(((Number) permitRowsAfterReview.get(1).get("created_by")).longValue())
                .isEqualTo(supervisorId);
        List<Map<String, Object>> version2CheckRows = jdbcTemplate.queryForList(
                "select * from safety_permit_check where permit_id = ? order by id asc", permitId2);
        assertThat(version2CheckRows).hasSize(7);
        for (int i = 0; i < 5; i++) {
            Map<String, Object> row = version2CheckRows.get(i);
            assertThat(row.get("status")).isEqualTo("satisfied");
            assertThat(row.get("evidence")).isEqualTo(FULL_BLOCKING.get(i) + "-证据");
            assertThat(((Number) row.get("submitted_by")).longValue()).isEqualTo(technicianId);
            assertThat(timestamp(row.get("submitted_at"))).isEqualTo(T0);
            assertThat(row.get("reviewed_by")).isNull();
        }
        Map<String, Object> shutdownRow = version2CheckRows.get(5);
        assertThat(shutdownRow.get("status")).isEqualTo("approved");
        assertThat(((Number) shutdownRow.get("reviewed_by")).longValue()).isEqualTo(supervisorId);
        assertThat(timestamp(shutdownRow.get("reviewed_at"))).isEqualTo(T0);
        assertThat(shutdownRow.get("review_comment")).isEqualTo("同意停机窗口");
        assertThat(timestamp(shutdownRow.get("created_at"))).isEqualTo(T0);
        assertThat(timestamp(shutdownRow.get("updated_at"))).isEqualTo(T0);
        Map<String, Object> emergencyRow = version2CheckRows.get(6);
        assertThat(emergencyRow.get("status")).isEqualTo("approved");
        assertThat(((Number) emergencyRow.get("reviewed_by")).longValue()).isEqualTo(supervisorId);
        assertThat(emergencyRow.get("review_comment")).isNull();

        Map<String, Object> reviewAudit = jdbcTemplate.queryForMap(
                "select * from audit_log where action = 'work_order.safety_reviewed' and object_id = ?",
                workOrderId);
        assertThat(((Number) reviewAudit.get("actor_id")).longValue()).isEqualTo(supervisorId);
        assertThat(reviewAudit.get("actor_role")).isEqualTo("supervisor");
        assertThat(reviewAudit.get("object_type")).isEqualTo("work_order");
        assertThat(reviewAudit.get("trace_id")).isEqualTo("trace-mysql-review-0001");
        assertThat(timestamp(reviewAudit.get("created_at"))).isEqualTo(T0);
        assertThat(parseJson(reviewAudit.get("before")))
                .containsEntry("permit_version", 1)
                .containsEntry("permit_result", "APPROVAL_REQUIRED");
        Map<String, Object> reviewAfter = parseJson(reviewAudit.get("after"));
        assertThat(reviewAfter.get("permit_version")).isEqualTo(2);
        assertThat(reviewAfter.get("permit_result")).isEqualTo("RELEASE");
        assertThat(reviewAfter.get("review_comment")).isEqualTo("同意停机窗口");
        assertThat(maps(reviewAfter.get("decisions"))).containsExactly(
                Map.of("check_code", "shutdown_window", "decision", "approved"),
                Map.of("check_code", "emergency_work_escalation", "decision", "approved"));

        Map<String, Object> reviewIdempotency = jdbcTemplate.queryForMap(
                "select * from idempotency_record where actor_id = ? "
                        + "and endpoint = 'POST /api/work-orders/{id}/safety-permits/review' "
                        + "and idempotency_key = 'mysql-review-0001'", supervisorId);
        assertThat(reviewIdempotency.get("state")).isEqualTo("completed");
        assertThat(reviewIdempotency.get("request_hash")).isEqualTo(
                HashService.requestHash("POST", reviewPath, null, reviewBody));
        assertThat(((Number) reviewIdempotency.get("response_status")).intValue()).isEqualTo(200);

        HttpResponse<String> reviewReplay = postJson(reviewPath, reviewBody, supervisorToken,
                "mysql-review-0001", Map.of());
        assertThat(reviewReplay.statusCode()).isEqualTo(200);
        assertThat(reviewReplay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(reviewReplay)).isEqualTo(reviewedBody);
        assertThat(countWhere("safety_permit", "work_order_id = " + workOrderId)).isEqualTo(2);
        assertThat(countWhere("audit_log",
                "action = 'work_order.safety_reviewed' and object_id = " + workOrderId)).isEqualTo(1);

        HttpResponse<String> reviewConflict = postJson(reviewPath,
                reviewBody(1, List.of(decision("shutdown_window", "reject", "不同意"))),
                supervisorToken, "mysql-review-0001", Map.of());
        assertThat(reviewConflict.statusCode()).isEqualTo(409);
        assertThat(json(reviewConflict).get("code")).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");

        List<Map<String, Object>> resubmitChecks = fullSatisfiedChecks();
        resubmitChecks.set(0, check("loto", true, "重新确认"));
        HttpResponse<String> resubmitted = postJson(confirmPath,
                fullConfirmBody(2, resubmitChecks), technicianToken, "mysql-confirm-0003", Map.of());
        assertThat(resubmitted.statusCode()).isEqualTo(200);
        Map<String, Object> version3 = map(json(resubmitted).get("permit"));
        long permitId3 = ((Number) version3.get("id")).longValue();
        assertThat(version3.get("version")).isEqualTo(3);
        assertThat(version3.get("result")).isEqualTo("APPROVAL_REQUIRED");
        List<Map<String, Object>> version3CheckRows = jdbcTemplate.queryForList(
                "select * from safety_permit_check where permit_id = ? order by id asc", permitId3);
        assertThat(version3CheckRows).hasSize(7);
        assertThat(version3CheckRows.getFirst().get("evidence")).isEqualTo("重新确认");
        for (int i = 5; i < 7; i++) {
            Map<String, Object> row = version3CheckRows.get(i);
            assertThat(row.get("status")).isEqualTo("pending");
            assertThat(row.get("reviewed_by")).isNull();
            assertThat(row.get("reviewed_at")).isNull();
            assertThat(row.get("review_comment")).isNull();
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

        HttpResponse<String> operatorView = getJson(listPath, operatorToken);
        assertThat(operatorView.statusCode()).isEqualTo(200);
        Map<String, Object> operatorBody = json(operatorView);
        assertThat(operatorBody.keySet()).containsExactlyInAnyOrder("latest_version", "current");
        assertThat(operatorBody.get("latest_version")).isEqualTo(3);
        assertThat(map(operatorBody.get("current")).keySet())
                .containsExactlyInAnyOrder("version", "result", "evaluated_at");
        assertThat(map(operatorBody.get("current")).get("version")).isEqualTo(3);
        assertThat(map(operatorBody.get("current")).get("result")).isEqualTo("APPROVAL_REQUIRED");

        HttpResponse<String> technicianView = getJson(listPath, technicianToken);
        assertThat(technicianView.statusCode()).isEqualTo(200);
        Map<String, Object> technicianBody = json(technicianView);
        assertThat(technicianBody.get("latest_version")).isEqualTo(3);
        List<Map<String, Object>> technicianPermits = maps(technicianBody.get("permits"));
        assertThat(technicianPermits.stream().map(p -> (Integer) p.get("version")).toList())
                .containsExactly(1, 2, 3);
        for (Map<String, Object> permit : technicianPermits) {
            for (Map<String, Object> check : maps(permit.get("checks"))) {
                assertThat(check).doesNotContainKey("review_comment");
            }
        }
        Map<String, Object> technicianV2Shutdown = checkByCode(
                maps(technicianPermits.get(1).get("checks")), "shutdown_window");
        assertThat(((Number) technicianV2Shutdown.get("reviewed_by")).longValue()).isEqualTo(supervisorId);
        assertThat(technicianV2Shutdown.get("evidence")).isNull();

        HttpResponse<String> supervisorView = getJson(listPath, supervisorToken);
        assertThat(supervisorView.statusCode()).isEqualTo(200);
        List<Map<String, Object>> supervisorPermits = maps(json(supervisorView).get("permits"));
        assertThat(supervisorPermits).hasSize(3);
        Map<String, Object> supervisorV2Shutdown = checkByCode(
                maps(supervisorPermits.get(1).get("checks")), "shutdown_window");
        assertThat(supervisorV2Shutdown.get("review_comment")).isEqualTo("同意停机窗口");

        HttpResponse<String> storekeeperView = getJson(listPath, storekeeperToken);
        assertThat(storekeeperView.statusCode()).isEqualTo(403);
        assertThat(json(storekeeperView).get("code")).isEqualTo("FORBIDDEN");

        HttpResponse<String> missingConfirmKey = postJson(confirmPath,
                fullConfirmBody(3, fullSatisfiedChecks()), technicianToken, null, Map.of());
        assertThat(missingConfirmKey.statusCode()).isEqualTo(400);
        assertThat(json(missingConfirmKey).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        HttpResponse<String> missingReviewKey = postJson(reviewPath,
                reviewBody(3, List.of(decision("shutdown_window", "approve", null))),
                supervisorToken, null, Map.of());
        assertThat(missingReviewKey.statusCode()).isEqualTo(400);
        assertThat(json(missingReviewKey).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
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
        String cConfirmPath = "/api/work-orders/" + cOrderId + "/safety-confirmations";
        String cReviewPath = "/api/work-orders/" + cOrderId + "/safety-permits/review";

        HttpResponse<String> fullOnC = postJson(cConfirmPath,
                fullConfirmBody(0, fullSatisfiedChecks()), technicianToken, "mysql-c-0001", Map.of());
        assertThat(fullOnC.statusCode()).isEqualTo(400);
        assertThat(json(fullOnC).get("code")).isEqualTo("VALIDATION_ERROR");
        assertThat(countWhere("safety_permit", "work_order_id = " + cOrderId)).isZero();

        HttpResponse<String> cCreated = postJson(cConfirmPath, cConfirmBody(0, true, "已挂牌"),
                technicianToken, "mysql-c-0002", Map.of());
        assertThat(cCreated.statusCode()).isEqualTo(200);
        Map<String, Object> cVersion1 = map(json(cCreated).get("permit"));
        assertThat(cVersion1.get("version")).isEqualTo(1);
        assertThat(cVersion1.get("risk_level")).isEqualTo("simplified");
        assertThat(cVersion1.get("result")).isEqualTo("RELEASE");
        assertThat(maps(cVersion1.get("checks"))).hasSize(1);
        long cPermitId1 = ((Number) cVersion1.get("id")).longValue();
        Map<String, Object> cPermitRow = jdbcTemplate.queryForMap(
                "select * from safety_permit where id = ?", cPermitId1);
        assertThat(cPermitRow.get("risk_level")).isEqualTo("simplified");
        assertThat(cPermitRow.get("result")).isEqualTo("RELEASE");
        List<Map<String, Object>> cChecks = jdbcTemplate.queryForList(
                "select * from safety_permit_check where permit_id = ? order by id asc", cPermitId1);
        assertThat(cChecks).hasSize(1);
        assertThat(cChecks.getFirst().get("check_code")).isEqualTo("loto");
        assertThat(cChecks.getFirst().get("check_type")).isEqualTo("blocking");
        assertThat(cChecks.getFirst().get("status")).isEqualTo("satisfied");
        assertThat(cChecks.getFirst().get("evidence")).isEqualTo("已挂牌");

        HttpResponse<String> cReview = postJson(cReviewPath,
                reviewBody(1, List.of(decision("shutdown_window", "approve", null))),
                supervisorToken, "mysql-c-0003", Map.of());
        assertThat(cReview.statusCode()).isEqualTo(409);
        assertThat(json(cReview).get("code")).isEqualTo("INVALID_TRANSITION");
        assertThat(countWhere("safety_permit", "work_order_id = " + cOrderId)).isEqualTo(1);
        assertThat(countWhere("audit_log",
                "action = 'work_order.safety_reviewed' and object_id = " + cOrderId)).isZero();

        HttpResponse<String> cHold = postJson(cConfirmPath, cConfirmBody(1, false, "未挂牌"),
                technicianToken, "mysql-c-0004", Map.of());
        assertThat(cHold.statusCode()).isEqualTo(200);
        assertThat(map(json(cHold).get("permit")).get("result")).isEqualTo("HOLD");
        Map<String, Object> cPermit2 = jdbcTemplate.queryForMap(
                "select * from safety_permit where work_order_id = ? and version = 2", cOrderId);
        assertThat(cPermit2.get("result")).isEqualTo("HOLD");
        Map<String, Object> cFailedCheck = jdbcTemplate.queryForMap(
                "select * from safety_permit_check where permit_id = ?",
                ((Number) cPermit2.get("id")).longValue());
        assertThat(cFailedCheck.get("status")).isEqualTo("failed");
        assertThat(cFailedCheck.get("evidence")).isEqualTo("未挂牌");

        long aOrderId = createAcceptedOrder(operatorToken, supervisorToken, technicianToken,
                technicianId, "CP-01-001", "overheat", "A 类高温");
        String aConfirmPath = "/api/work-orders/" + aOrderId + "/safety-confirmations";
        String aReviewPath = "/api/work-orders/" + aOrderId + "/safety-permits/review";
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
        for (String invalidBody : invalidReviewBodies) {
            HttpResponse<String> invalid = postJson(aReviewPath, invalidBody, supervisorToken,
                    "mysql-a-invalid-0001", Map.of());
            assertThat(invalid.statusCode()).as(invalidBody).isEqualTo(400);
            assertThat(json(invalid).get("code")).as(invalidBody).isEqualTo("VALIDATION_ERROR");
        }
        assertThat(countWhere("safety_permit", "work_order_id = " + aOrderId)).isEqualTo(1);
        HttpResponse<String> staleReview = postJson(aReviewPath,
                reviewBody(0, List.of(decision("shutdown_window", "approve", null))),
                supervisorToken, "mysql-a-0002", Map.of());
        assertThat(staleReview.statusCode()).isEqualTo(409);
        assertThat(json(staleReview).get("code")).isEqualTo("PERMIT_VERSION_CONFLICT");

        long noPermitOrderId = createAcceptedOrder(operatorToken, supervisorToken, technicianToken,
                technicianId, "CP-01-003", "vibration", "无许可记录");
        HttpResponse<String> reviewNoPermit = postJson(
                "/api/work-orders/" + noPermitOrderId + "/safety-permits/review",
                reviewBody(0, List.of(decision("shutdown_window", "approve", null))),
                supervisorToken, "mysql-nopermit-0001", Map.of());
        assertThat(reviewNoPermit.statusCode()).isEqualTo(409);
        assertThat(json(reviewNoPermit).get("code")).isEqualTo("PERMIT_VERSION_CONFLICT");

        long assignedOrderId = createManualOrder(operatorToken, "CP-01-003", "overheat", "已派单未接单");
        dispatchOrder(supervisorToken, assignedOrderId, technicianId);
        HttpResponse<String> confirmWrongState = postJson(
                "/api/work-orders/" + assignedOrderId + "/safety-confirmations",
                fullConfirmBody(0, fullSatisfiedChecks()), technicianToken, "mysql-state-0001", Map.of());
        assertThat(confirmWrongState.statusCode()).isEqualTo(409);
        assertThat(json(confirmWrongState).get("code")).isEqualTo("INVALID_TRANSITION");
        HttpResponse<String> reviewWrongState = postJson(
                "/api/work-orders/" + assignedOrderId + "/safety-permits/review",
                reviewBody(1, List.of(decision("shutdown_window", "approve", null))),
                supervisorToken, "mysql-state-0002", Map.of());
        assertThat(reviewWrongState.statusCode()).isEqualTo(409);
        assertThat(json(reviewWrongState).get("code")).isEqualTo("INVALID_TRANSITION");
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
        String returnedConfirmPath = "/api/work-orders/" + returnedOrderId + "/safety-confirmations";
        String returnedReviewPath = "/api/work-orders/" + returnedOrderId + "/safety-permits/review";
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
        String confirmPath = "/api/work-orders/" + workOrderId + "/safety-confirmations";
        String reviewPath = "/api/work-orders/" + workOrderId + "/safety-permits/review";
        HttpResponse<String> confirmed = postJson(confirmPath, fullConfirmBody(0, fullSatisfiedChecks()),
                technicianToken, "mysql-c10-confirm-0001", Map.of());
        assertThat(confirmed.statusCode()).isEqualTo(200);

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            String body1 = reviewBody(1, List.of(decision("shutdown_window", "approve", null)));
            String body2 = reviewBody(1, List.of(decision("emergency_work_escalation", "approve", null)));
            Callable<HttpResponse<String>> task1 = () -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return postJson(reviewPath, body1, supervisorToken, "mysql-c10-review-0001", Map.of());
            };
            Callable<HttpResponse<String>> task2 = () -> {
                ready.countDown();
                start.await(5, TimeUnit.SECONDS);
                return postJson(reviewPath, body2, supervisor2Token, "mysql-c10-review-0002", Map.of());
            };
            Future<HttpResponse<String>> future1 = pool.submit(task1);
            Future<HttpResponse<String>> future2 = pool.submit(task2);
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            HttpResponse<String> response1 = future1.get(30, TimeUnit.SECONDS);
            HttpResponse<String> response2 = future2.get(30, TimeUnit.SECONDS);

            List<HttpResponse<String>> responses = List.of(response1, response2);
            long successCount = responses.stream().filter(response -> response.statusCode() == 200).count();
            long conflictCount = responses.stream()
                    .filter(response -> response.statusCode() == 409
                            && "PERMIT_VERSION_CONFLICT".equals(json(response).get("code")))
                    .count();
            assertThat(successCount).isEqualTo(1);
            assertThat(conflictCount).isEqualTo(1);

            List<Map<String, Object>> permitRows = jdbcTemplate.queryForList(
                    "select * from safety_permit where work_order_id = ? order by version asc", workOrderId);
            assertThat(permitRows).hasSize(2);
            assertThat(permitRows.get(1).get("version")).isEqualTo(2);
            long version2Id = ((Number) permitRows.get(1).get("id")).longValue();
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
                    ? ((Number) shutdownCheck.get("reviewed_by")).longValue()
                    : ((Number) emergencyCheck.get("reviewed_by")).longValue();
            assertThat(winnerId).isIn(supervisorId, supervisor2Id);
            Map<String, Object> pendingCheck = "approved".equals(shutdownCheck.get("status"))
                    ? emergencyCheck : shutdownCheck;
            assertThat(pendingCheck.get("status")).isEqualTo("pending");
            assertThat(pendingCheck.get("reviewed_by")).isNull();
            assertThat(countWhere("safety_permit_check",
                    "permit_id in (select id from safety_permit where work_order_id = " + workOrderId + ")"))
                    .isEqualTo(14);
            List<Map<String, Object>> reviewAudits = jdbcTemplate.queryForList(
                    "select * from audit_log where action = 'work_order.safety_reviewed' "
                            + "and object_id = ?", workOrderId);
            assertThat(reviewAudits).hasSize(1);
            assertThat(((Number) reviewAudits.getFirst().get("actor_id")).longValue()).isEqualTo(winnerId);
            assertThat(countWhere("idempotency_record",
                    "endpoint = 'POST /api/work-orders/{id}/safety-permits/review' "
                            + "and state = 'completed'")).isEqualTo(1);
            assertThat(countWhere("idempotency_record", "state = 'processing'")).isZero();
        } finally {
            pool.shutdownNow();
        }

        long cOrderId = createAcceptedOrder(operatorToken, supervisorToken, technicianToken,
                technicianId, "CP-01-002", "overheat", "并发确认");
        String cConfirmPath = "/api/work-orders/" + cOrderId + "/safety-confirmations";
        ExecutorService confirmPool = Executors.newFixedThreadPool(2);
        CountDownLatch confirmReady = new CountDownLatch(2);
        CountDownLatch confirmStart = new CountDownLatch(1);
        try {
            String body = cConfirmBody(0, true, "并发挂牌");
            Callable<HttpResponse<String>> task1 = () -> {
                confirmReady.countDown();
                confirmStart.await(5, TimeUnit.SECONDS);
                return postJson(cConfirmPath, body, technicianToken, "mysql-c10-confirm-0002", Map.of());
            };
            Callable<HttpResponse<String>> task2 = () -> {
                confirmReady.countDown();
                confirmStart.await(5, TimeUnit.SECONDS);
                return postJson(cConfirmPath, body, technicianToken, "mysql-c10-confirm-0003", Map.of());
            };
            Future<HttpResponse<String>> future1 = confirmPool.submit(task1);
            Future<HttpResponse<String>> future2 = confirmPool.submit(task2);
            assertThat(confirmReady.await(5, TimeUnit.SECONDS)).isTrue();
            confirmStart.countDown();
            List<HttpResponse<String>> responses = List.of(
                    future1.get(30, TimeUnit.SECONDS), future2.get(30, TimeUnit.SECONDS));
            long successCount = responses.stream().filter(response -> response.statusCode() == 200).count();
            long conflictCount = responses.stream()
                    .filter(response -> response.statusCode() == 409
                            && "PERMIT_VERSION_CONFLICT".equals(json(response).get("code")))
                    .count();
            assertThat(successCount).isEqualTo(1);
            assertThat(conflictCount).isEqualTo(1);
            assertThat(countWhere("safety_permit", "work_order_id = " + cOrderId)).isEqualTo(1);
            assertThat(countWhere("audit_log",
                    "action = 'work_order.safety_confirmed' and object_id = " + cOrderId)).isEqualTo(1);
            assertThat(countWhere("idempotency_record",
                    "endpoint = 'POST /api/work-orders/{id}/safety-confirmations' "
                            + "and state = 'completed' "
                            + "and idempotency_key in ('mysql-c10-confirm-0002', 'mysql-c10-confirm-0003')"))
                    .isEqualTo(1);
        } finally {
            confirmPool.shutdownNow();
        }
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
        return ((Number) json(response).get("work_order_id")).longValue();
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

    private void cleanupBusinessRows() {
        jdbcTemplate.update("delete from stock_movement");
        jdbcTemplate.update("delete from spare_part_reservation");
        jdbcTemplate.update("update spare_part set on_hand_quantity = 0, reserved_quantity = 0, "
                + "issued_quantity = 0, returned_quantity = 0");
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
        jdbcTemplate.update("delete from `user` where username in ('supervisor2', 'operator2', 'technician2')");
        jdbcTemplate.update("update equipment set status = 'running'");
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

    private String nextKey(String prefix) {
        return prefix + "-" + String.format("%04d", keySequence.incrementAndGet());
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

    private HttpResponse<String> getJson(String path, String bearerToken) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(
                URI.create("http://localhost:" + port + path)).GET();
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
    private Map<String, Object> map(Object value) {
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> maps(Object value) {
        return (List<Map<String, Object>>) value;
    }

    private Map<String, Object> checkByCode(List<Map<String, Object>> checks, String code) {
        return checks.stream()
                .filter(check -> code.equals(check.get("check_code")))
                .findFirst()
                .orElseThrow();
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
