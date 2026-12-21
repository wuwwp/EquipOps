package com.equipops.permit.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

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
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.equipops.catalog.CatalogRepository.EquipmentRecord;
import com.equipops.catalog.CatalogRepository.FaultTypeDetailRecord;
import com.equipops.permit.PermitRepository.PermitRecord;
import com.equipops.shared.audit.AuditEntry;
import com.equipops.shared.canonical.HashService;
import com.equipops.shared.idempotency.IdempotencyRecord;
import com.equipops.shared.security.JwtTokenService;
import com.equipops.shared.security.Role;
import com.equipops.testsupport.InMemoryCatalogRepository;
import com.equipops.testsupport.InMemoryDowntimeRepository;
import com.equipops.testsupport.InMemoryIdempotencyStore;
import com.equipops.testsupport.InMemoryIntakeRepository;
import com.equipops.testsupport.InMemoryPermitRepository;
import com.equipops.testsupport.InMemoryUserRepository;
import com.equipops.testsupport.InMemoryWorkOrderRepository;
import com.equipops.testsupport.MutableClock;
import com.equipops.testsupport.RecordingAuditRecorder;
import com.equipops.testsupport.TestTransactionRunner;
import com.equipops.workorder.WorkOrderRepository.WorkOrderRecord;

import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                        + "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration,"
                        + "com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration",
                "JWT_SECRET=test-permit-jwt-secret-at-least-32-bytes-long"
        })
@Import(SafetyPermitHttpIntegrationTest.TestConfig.class)
class SafetyPermitHttpIntegrationTest {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");
    private static final long EQUIPMENT_A = 100L;
    private static final long EQUIPMENT_C = 200L;
    private static final long EQUIPMENT_B = 300L;
    private static final long EQUIPMENT_OTHER_WORKSHOP = 400L;
    private static final List<String> FULL_BLOCKING = List.of(
            "loto", "energy_isolation", "technician_qualified",
            "work_instruction_approved", "key_equipment_permit");
    private static final List<String> FULL_APPROVAL = List.of(
            "shutdown_window", "emergency_work_escalation");

    @LocalServerPort
    private int port;

    private final HttpClient httpClient = HttpClient.newHttpClient();
    private final AtomicInteger keySequence = new AtomicInteger();

    @Autowired
    private MutableClock clock;

    @Autowired
    private InMemoryCatalogRepository catalogRepository;

    @Autowired
    private InMemoryUserRepository userRepository;

    @Autowired
    private InMemoryWorkOrderRepository workOrderRepository;

    @Autowired
    private InMemoryIntakeRepository intakeRepository;

    @Autowired
    private InMemoryDowntimeRepository downtimeRepository;

    @Autowired
    private InMemoryPermitRepository permitRepository;

    @Autowired
    private RecordingAuditRecorder auditRecorder;

    @Autowired
    private InMemoryIdempotencyStore idempotencyStore;

    @Autowired
    private TestTransactionRunner transactionRunner;

    @Autowired
    private JwtTokenService jwtTokenService;

    @Autowired
    private JsonMapper jsonMapper;

    @MockitoBean
    private JdbcTemplate jdbcTemplate;

    private long operatorId;
    private long otherOperatorId;
    private long technicianId;
    private long otherTechnicianId;
    private long supervisorId;
    private long storekeeperId;
    private String operatorToken;
    private String otherOperatorToken;
    private String technicianToken;
    private String otherTechnicianToken;
    private String supervisorToken;
    private String storekeeperToken;

    @BeforeEach
    void resetData() {
        clock.setInstant(T0);
        keySequence.set(0);
        catalogRepository.clear();
        userRepository.clear();
        workOrderRepository.clear();
        intakeRepository.clear();
        downtimeRepository.clear();
        permitRepository.clear();
        auditRecorder.clear();
        idempotencyStore.clear();
        transactionRunner.clear();

        operatorId = userRepository.addUser(
                "operator1", "演示操作工", "DemoPass123", Role.OPERATOR, "workshop_1", true);
        otherOperatorId = userRepository.addUser(
                "operator2", "二车间操作工", "DemoPass123", Role.OPERATOR, "workshop_2", true);
        technicianId = userRepository.addUser(
                "technician1", "演示维修工", "DemoPass123", Role.TECHNICIAN, "workshop_1", true);
        otherTechnicianId = userRepository.addUser(
                "technician2", "另一维修工", "DemoPass123", Role.TECHNICIAN, "workshop_1", true);
        supervisorId = userRepository.addUser(
                "supervisor1", "演示维修主管", "DemoPass123", Role.SUPERVISOR, null, true);
        storekeeperId = userRepository.addUser(
                "storekeeper1", "演示备件员", "DemoPass123", Role.STOREKEEPER, null, true);
        operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        otherOperatorToken = token(otherOperatorId, "operator2", Role.OPERATOR, "workshop_2");
        technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        otherTechnicianToken = token(otherTechnicianId, "technician2", Role.TECHNICIAN, "workshop_1");
        supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        storekeeperToken = token(storekeeperId, "storekeeper1", Role.STOREKEEPER, null);

        catalogRepository.addEquipment(equipment(EQUIPMENT_A, "CP-01-001", "1号空压机", "workshop_1", "A"));
        catalogRepository.addEquipment(equipment(EQUIPMENT_C, "CP-01-002", "2号空压机", "workshop_1", "C"));
        catalogRepository.addEquipment(equipment(EQUIPMENT_B, "CP-01-003", "3号空压机", "workshop_1", "B"));
        catalogRepository.addEquipment(
                equipment(EQUIPMENT_OTHER_WORKSHOP, "CP-02-001", "二车间空压机", "workshop_2", "B"));
        catalogRepository.addFaultType(new FaultTypeDetailRecord(
                "overheat", "排气温度高", "urgent", "air_compressor",
                List.of("E057", "高温", "排气温度高")), true);
        catalogRepository.addFaultType(new FaultTypeDetailRecord(
                "noise", "异常噪声", "medium", "air_compressor",
                List.of("E034", "异响", "噪声")), true);
    }

    @Test
    void fullPermitLifecycleVersionsProjectionsAuditAndIdempotency() throws Exception {
        long workOrderId = prepareAcceptedOrder(EQUIPMENT_A, "overheat", "设备高温",
                operatorToken, technicianId, technicianToken);
        String listPath = "/api/work-orders/" + workOrderId + "/safety-permits";
        String confirmPath = "/api/work-orders/" + workOrderId + "/safety-confirmations";
        String reviewPath = "/api/work-orders/" + workOrderId + "/safety-permits/review";

        HttpResponse<String> initialSupervisor = getJson(listPath, supervisorToken);
        assertThat(initialSupervisor.statusCode()).isEqualTo(200);
        Map<String, Object> initialSupervisorBody = json(initialSupervisor);
        assertThat(initialSupervisorBody.keySet()).containsExactlyInAnyOrder("latest_version", "permits");
        assertThat(((Number) initialSupervisorBody.get("latest_version")).intValue()).isZero();
        assertThat((List<?>) initialSupervisorBody.get("permits")).isEmpty();

        HttpResponse<String> initialOperator = getJson(listPath, operatorToken);
        assertThat(initialOperator.statusCode()).isEqualTo(200);
        Map<String, Object> initialOperatorBody = json(initialOperator);
        assertThat(initialOperatorBody.keySet()).containsExactlyInAnyOrder("latest_version", "current");
        assertThat(((Number) initialOperatorBody.get("latest_version")).intValue()).isZero();
        assertThat(initialOperatorBody.get("current")).isNull();

        HttpResponse<String> initialTechnician = getJson(listPath, technicianToken);
        assertThat(initialTechnician.statusCode()).isEqualTo(200);
        assertThat(json(initialTechnician).keySet()).containsExactlyInAnyOrder("latest_version", "permits");
        assertThat(((Number) json(initialTechnician).get("latest_version")).intValue()).isZero();
        assertThat((List<?>) json(initialTechnician).get("permits")).isEmpty();

        String firstBody = fullConfirmBody(0, fullSatisfiedChecks());
        HttpResponse<String> unauthorizedConfirm = postJson(confirmPath, firstBody, null, "confirm-unauth-0001", Map.of());
        assertThat(unauthorizedConfirm.statusCode()).isEqualTo(401);
        for (String nonTechnician : List.of(operatorToken, supervisorToken, storekeeperToken)) {
            HttpResponse<String> forbidden = postJson(confirmPath, firstBody, nonTechnician, "confirm-forbid-0001", Map.of());
            assertThat(forbidden.statusCode()).isEqualTo(403);
            assertThat(json(forbidden).get("code")).isEqualTo("FORBIDDEN");
        }
        HttpResponse<String> notOwn = postJson(confirmPath, firstBody, otherTechnicianToken, "confirm-other-0001", Map.of());
        assertThat(notOwn.statusCode()).isEqualTo(404);
        assertThat(json(notOwn).get("code")).isEqualTo("NOT_FOUND");
        HttpResponse<String> missingKey = postJson(confirmPath, firstBody, technicianToken, null, Map.of());
        assertThat(missingKey.statusCode()).isEqualTo(400);
        assertThat(json(missingKey).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        assertThat(permitRepository.allPermits()).isEmpty();

        HttpResponse<String> confirmed = postJson(confirmPath, firstBody, technicianToken,
                "confirm-key-0001", Map.of("X-Trace-Id", "trace-confirm-0001"));
        assertThat(confirmed.statusCode()).isEqualTo(200);
        assertThat(confirmed.headers().firstValue("Idempotent-Replay")).isEmpty();
        Map<String, Object> confirmedBody = json(confirmed);
        assertThat(confirmedBody.keySet()).containsExactlyInAnyOrder(
                "work_order_id", "order_no", "status", "permit");
        assertThat(((Number) confirmedBody.get("work_order_id")).longValue()).isEqualTo(workOrderId);
        assertThat(confirmedBody.get("order_no")).isEqualTo("WO-20261217-0001");
        assertThat(confirmedBody.get("status")).isEqualTo("accepted");
        Map<String, Object> version1 = map(confirmedBody.get("permit"));
        assertThat(version1.keySet()).containsExactlyInAnyOrder(
                "id", "work_order_id", "version", "risk_level", "result",
                "evaluated_at", "created_by", "created_at", "checks");
        long permitId1 = ((Number) version1.get("id")).longValue();
        assertThat(((Number) version1.get("work_order_id")).longValue()).isEqualTo(workOrderId);
        assertThat(((Number) version1.get("version")).intValue()).isEqualTo(1);
        assertThat(version1.get("risk_level")).isEqualTo("full");
        assertThat(version1.get("result")).isEqualTo("APPROVAL_REQUIRED");
        assertThat(version1.get("evaluated_at")).isEqualTo("2026-12-17T01:00:00Z");
        assertThat(((Number) version1.get("created_by")).longValue()).isEqualTo(technicianId);
        assertThat(version1.get("created_at")).isEqualTo("2026-12-17T01:00:00Z");
        List<Map<String, Object>> version1Checks = maps(version1.get("checks"));
        assertThat(version1Checks).hasSize(7);
        assertThat(version1Checks.stream().map(check -> (String) check.get("check_code")).toList())
                .containsExactly("loto", "energy_isolation", "technician_qualified",
                        "work_instruction_approved", "key_equipment_permit",
                        "shutdown_window", "emergency_work_escalation");
        for (String code : FULL_BLOCKING) {
            Map<String, Object> check = checkByCode(version1Checks, code);
            assertThat(((Number) check.get("permit_id")).longValue()).isEqualTo(permitId1);
            assertThat(check.get("check_type")).isEqualTo("blocking");
            assertThat(check.get("required")).isEqualTo(true);
            assertThat(check.get("status")).isEqualTo("satisfied");
            assertThat(check.get("evidence")).isEqualTo(code + "-证据");
            assertThat(((Number) check.get("submitted_by")).longValue()).isEqualTo(technicianId);
            assertThat(check.get("submitted_at")).isEqualTo("2026-12-17T01:00:00Z");
            assertThat(check.get("reviewed_by")).isNull();
            assertThat(check.get("reviewed_at")).isNull();
            assertThat(check.get("review_comment")).isNull();
            assertThat(check.get("created_at")).isEqualTo("2026-12-17T01:00:00Z");
            assertThat(check.get("updated_at")).isEqualTo("2026-12-17T01:00:00Z");
        }
        for (String code : FULL_APPROVAL) {
            Map<String, Object> check = checkByCode(version1Checks, code);
            assertThat(check.get("check_type")).isEqualTo("approval");
            assertThat(check.get("required")).isEqualTo(true);
            assertThat(check.get("status")).isEqualTo("pending");
            assertThat(check.get("evidence")).isNull();
            assertThat(check.get("submitted_by")).isNull();
            assertThat(check.get("submitted_at")).isNull();
            assertThat(check.get("reviewed_by")).isNull();
            assertThat(check.get("reviewed_at")).isNull();
            assertThat(check.get("review_comment")).isNull();
        }

        List<AuditEntry> confirmedAudits = auditsWithAction("work_order.safety_confirmed");
        assertThat(confirmedAudits).hasSize(1);
        AuditEntry confirmAudit = confirmedAudits.getFirst();
        assertThat(confirmAudit.actorId()).isEqualTo(technicianId);
        assertThat(confirmAudit.actorRole()).isEqualTo("technician");
        assertThat(confirmAudit.objectType()).isEqualTo("work_order");
        assertThat(confirmAudit.objectId()).isEqualTo(workOrderId);
        assertThat(confirmAudit.before())
                .containsEntry("permit_version", 0)
                .containsEntry("permit_result", "HOLD");
        assertThat(confirmAudit.after())
                .containsEntry("permit_version", 1)
                .containsEntry("permit_result", "APPROVAL_REQUIRED")
                .containsEntry("risk_level", "full");
        assertThat(maps(confirmAudit.after().get("checks"))).hasSize(5);
        assertThat(maps(confirmAudit.after().get("checks")).stream()
                .map(item -> item.get("decision")).toList()).containsOnly("satisfied");
        assertThat(confirmAudit.traceId()).isEqualTo("trace-confirm-0001");
        assertThat(confirmAudit.ip()).isNotBlank();
        assertThat(confirmAudit.createdAt()).isEqualTo(T0);

        IdempotencyRecord confirmRecord = idempotencyStore.allRecords().stream()
                .filter(record -> record.endpoint().equals("POST /api/work-orders/{id}/safety-confirmations"))
                .findFirst().orElseThrow();
        assertThat(confirmRecord.actorId()).isEqualTo(technicianId);
        assertThat(confirmRecord.idempotencyKey()).isEqualTo("confirm-key-0001");
        assertThat(confirmRecord.responseStatus()).isEqualTo(200);
        assertThat(confirmRecord.requestHash()).isEqualTo(HashService.requestHash(
                "POST", confirmPath, null, firstBody));

        String reorderedConfirm = "{\"checks\":"
                + jsonMapper.writeValueAsString(fullSatisfiedChecks()) + ",\"expected_version\":0}";
        HttpResponse<String> confirmReplay = postJson(confirmPath, reorderedConfirm, technicianToken,
                "confirm-key-0001", Map.of());
        assertThat(confirmReplay.statusCode()).isEqualTo(200);
        assertThat(confirmReplay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(confirmReplay)).isEqualTo(confirmedBody);
        assertThat(permitRepository.allPermits()).hasSize(1);
        assertThat(auditsWithAction("work_order.safety_confirmed")).hasSize(1);

        HttpResponse<String> confirmConflict = postJson(confirmPath,
                fullConfirmBody(0, fullFailedChecks("loto")), technicianToken, "confirm-key-0001", Map.of());
        assertThat(confirmConflict.statusCode()).isEqualTo(409);
        assertThat(json(confirmConflict).get("code")).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
        HttpResponse<String> confirmInvalidUtf8 = postBytes(confirmPath,
                jsonWithInvalidUtf8Byte("{\"expected_version\":0,\"checks\":[{\"check_code\":\"loto\","
                        + "\"satisfied\":true,\"evidence\":\"", "\"}]}"),
                technicianToken, "confirm-key-0001", Map.of());
        assertThat(confirmInvalidUtf8.statusCode()).isEqualTo(400);
        assertThat(json(confirmInvalidUtf8).get("code")).isEqualTo("VALIDATION_ERROR");
        HttpResponse<String> confirmTypeError = postJson(confirmPath, "{}", technicianToken,
                "confirm-key-0001", Map.of());
        assertThat(confirmTypeError.statusCode()).isEqualTo(400);
        assertThat(json(confirmTypeError).get("code")).isEqualTo("VALIDATION_ERROR");
        assertThat(permitRepository.allPermits()).hasSize(1);
        assertThat(auditsWithAction("work_order.safety_confirmed")).hasSize(1);

        HttpResponse<String> staleConfirm = postJson(confirmPath, firstBody, technicianToken,
                "confirm-key-0002", Map.of());
        assertThat(staleConfirm.statusCode()).isEqualTo(409);
        assertThat(json(staleConfirm).get("code")).isEqualTo("PERMIT_VERSION_CONFLICT");
        assertThat(permitRepository.allPermits()).hasSize(1);
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> record.idempotencyKey().equals("confirm-key-0002"));

        String reviewBody = reviewBody(1, List.of(
                decision("shutdown_window", "approve", "同意停机窗口"),
                decision("emergency_work_escalation", "approve", null)));
        HttpResponse<String> unauthorizedReview = postJson(reviewPath, reviewBody, null, "review-unauth-0001", Map.of());
        assertThat(unauthorizedReview.statusCode()).isEqualTo(401);
        for (String nonSupervisor : List.of(operatorToken, technicianToken, storekeeperToken)) {
            HttpResponse<String> forbidden = postJson(reviewPath, reviewBody, nonSupervisor, "review-forbid-0001", Map.of());
            assertThat(forbidden.statusCode()).isEqualTo(403);
            assertThat(json(forbidden).get("code")).isEqualTo("FORBIDDEN");
        }
        HttpResponse<String> missingReviewKey = postJson(reviewPath, reviewBody, supervisorToken, null, Map.of());
        assertThat(missingReviewKey.statusCode()).isEqualTo(400);
        assertThat(json(missingReviewKey).get("code")).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");

        HttpResponse<String> reviewed = postJson(reviewPath, reviewBody, supervisorToken,
                "review-key-0001", Map.of("X-Trace-Id", "trace-review-0001"));
        assertThat(reviewed.statusCode()).isEqualTo(200);
        Map<String, Object> reviewedBody = json(reviewed);
        assertThat(reviewedBody.keySet()).containsExactlyInAnyOrder(
                "work_order_id", "order_no", "status", "permit");
        Map<String, Object> version2 = map(reviewedBody.get("permit"));
        long permitId2 = ((Number) version2.get("id")).longValue();
        assertThat(permitId2).isGreaterThan(permitId1);
        assertThat(((Number) version2.get("version")).intValue()).isEqualTo(2);
        assertThat(version2.get("risk_level")).isEqualTo("full");
        assertThat(version2.get("result")).isEqualTo("RELEASE");
        assertThat(((Number) version2.get("created_by")).longValue()).isEqualTo(supervisorId);
        assertThat(version2.get("evaluated_at")).isEqualTo("2026-12-17T01:00:00Z");
        List<Map<String, Object>> version2Checks = maps(version2.get("checks"));
        assertThat(version2Checks).hasSize(7);
        for (String code : FULL_BLOCKING) {
            Map<String, Object> check = checkByCode(version2Checks, code);
            assertThat(check.get("status")).isEqualTo("satisfied");
            assertThat(check.get("evidence")).isEqualTo(code + "-证据");
            assertThat(((Number) check.get("submitted_by")).longValue()).isEqualTo(technicianId);
            assertThat(check.get("submitted_at")).isEqualTo("2026-12-17T01:00:00Z");
            assertThat(check.get("reviewed_by")).isNull();
        }
        Map<String, Object> shutdownDecision = checkByCode(version2Checks, "shutdown_window");
        assertThat(shutdownDecision.get("status")).isEqualTo("approved");
        assertThat(((Number) shutdownDecision.get("reviewed_by")).longValue()).isEqualTo(supervisorId);
        assertThat(shutdownDecision.get("reviewed_at")).isEqualTo("2026-12-17T01:00:00Z");
        assertThat(shutdownDecision.get("review_comment")).isEqualTo("同意停机窗口");
        Map<String, Object> emergencyDecision = checkByCode(version2Checks, "emergency_work_escalation");
        assertThat(emergencyDecision.get("status")).isEqualTo("approved");
        assertThat(emergencyDecision.get("reviewed_by")).isEqualTo(supervisorId == 0 ? null : (int) supervisorId);
        assertThat(emergencyDecision.get("reviewed_at")).isEqualTo("2026-12-17T01:00:00Z");
        assertThat(emergencyDecision.get("review_comment")).isNull();

        List<AuditEntry> reviewedAudits = auditsWithAction("work_order.safety_reviewed");
        assertThat(reviewedAudits).hasSize(1);
        AuditEntry reviewAudit = reviewedAudits.getFirst();
        assertThat(reviewAudit.actorId()).isEqualTo(supervisorId);
        assertThat(reviewAudit.actorRole()).isEqualTo("supervisor");
        assertThat(reviewAudit.objectType()).isEqualTo("work_order");
        assertThat(reviewAudit.objectId()).isEqualTo(workOrderId);
        assertThat(reviewAudit.before())
                .containsEntry("permit_version", 1)
                .containsEntry("permit_result", "APPROVAL_REQUIRED");
        assertThat(reviewAudit.after())
                .containsEntry("permit_version", 2)
                .containsEntry("permit_result", "RELEASE")
                .containsEntry("review_comment", "同意停机窗口");
        assertThat(reviewAudit.after()).doesNotContainKey("truncated_fields");
        assertThat(maps(reviewAudit.after().get("decisions"))).containsExactly(
                Map.of("check_code", "shutdown_window", "decision", "approved"),
                Map.of("check_code", "emergency_work_escalation", "decision", "approved"));
        assertThat(reviewAudit.traceId()).isEqualTo("trace-review-0001");
        assertThat(reviewAudit.createdAt()).isEqualTo(T0);

        IdempotencyRecord reviewRecord = idempotencyStore.allRecords().stream()
                .filter(record -> record.endpoint().equals("POST /api/work-orders/{id}/safety-permits/review"))
                .findFirst().orElseThrow();
        assertThat(reviewRecord.actorId()).isEqualTo(supervisorId);
        assertThat(reviewRecord.idempotencyKey()).isEqualTo("review-key-0001");
        assertThat(reviewRecord.responseStatus()).isEqualTo(200);
        assertThat(reviewRecord.requestHash()).isEqualTo(HashService.requestHash(
                "POST", reviewPath, null, reviewBody));

        HttpResponse<String> reviewReplay = postJson(reviewPath, reviewBody, supervisorToken,
                "review-key-0001", Map.of());
        assertThat(reviewReplay.statusCode()).isEqualTo(200);
        assertThat(reviewReplay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(reviewReplay)).isEqualTo(reviewedBody);
        assertThat(permitRepository.allPermits()).hasSize(2);
        assertThat(auditsWithAction("work_order.safety_reviewed")).hasSize(1);

        HttpResponse<String> reviewConflict = postJson(reviewPath,
                reviewBody(1, List.of(decision("shutdown_window", "reject", "不同意"))),
                supervisorToken, "review-key-0001", Map.of());
        assertThat(reviewConflict.statusCode()).isEqualTo(409);
        assertThat(json(reviewConflict).get("code")).isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
        HttpResponse<String> reviewInvalidUtf8 = postBytes(reviewPath,
                jsonWithInvalidUtf8Byte("{\"expected_version\":1,\"decisions\":[{\"check_code\":\"shutdown_window\","
                        + "\"decision\":\"approve\",\"comment\":\"", "\"}]}"),
                supervisorToken, "review-key-0001", Map.of());
        assertThat(reviewInvalidUtf8.statusCode()).isEqualTo(400);
        assertThat(json(reviewInvalidUtf8).get("code")).isEqualTo("VALIDATION_ERROR");
        HttpResponse<String> reviewTypeError = postJson(reviewPath, "{}", supervisorToken,
                "review-key-0001", Map.of());
        assertThat(reviewTypeError.statusCode()).isEqualTo(400);
        assertThat(json(reviewTypeError).get("code")).isEqualTo("VALIDATION_ERROR");
        assertThat(permitRepository.allPermits()).hasSize(2);
        assertThat(auditsWithAction("work_order.safety_reviewed")).hasSize(1);

        List<Map<String, Object>> resubmitChecks = fullSatisfiedChecks();
        resubmitChecks.set(0, check("loto", true, "重新确认-loto"));
        HttpResponse<String> resubmitted = postJson(confirmPath,
                fullConfirmBody(2, resubmitChecks), technicianToken, "confirm-key-0003", Map.of());
        assertThat(resubmitted.statusCode()).isEqualTo(200);
        Map<String, Object> version3 = map(json(resubmitted).get("permit"));
        assertThat(((Number) version3.get("version")).intValue()).isEqualTo(3);
        assertThat(version3.get("result")).isEqualTo("APPROVAL_REQUIRED");
        List<Map<String, Object>> version3Checks = maps(version3.get("checks"));
        assertThat(checkByCode(version3Checks, "loto").get("evidence")).isEqualTo("重新确认-loto");
        for (String code : FULL_APPROVAL) {
            Map<String, Object> approval = checkByCode(version3Checks, code);
            assertThat(approval.get("status")).isEqualTo("pending");
            assertThat(approval.get("reviewed_by")).isNull();
            assertThat(approval.get("reviewed_at")).isNull();
            assertThat(approval.get("review_comment")).isNull();
            assertThat(approval.get("submitted_by")).isNull();
            assertThat(approval.get("submitted_at")).isNull();
        }
        AuditEntry thirdConfirmAudit = auditsWithAction("work_order.safety_confirmed").getLast();
        assertThat(thirdConfirmAudit.before())
                .containsEntry("permit_version", 2)
                .containsEntry("permit_result", "RELEASE");
        assertThat(thirdConfirmAudit.after())
                .containsEntry("permit_version", 3)
                .containsEntry("permit_result", "APPROVAL_REQUIRED");

        HttpResponse<String> operatorAfter = getJson(listPath, operatorToken);
        assertThat(operatorAfter.statusCode()).isEqualTo(200);
        Map<String, Object> operatorAfterBody = json(operatorAfter);
        assertThat(operatorAfterBody.keySet()).containsExactlyInAnyOrder("latest_version", "current");
        assertThat(((Number) operatorAfterBody.get("latest_version")).intValue()).isEqualTo(3);
        assertThat(map(operatorAfterBody.get("current")).keySet())
                .containsExactlyInAnyOrder("version", "result", "evaluated_at");
        assertThat(((Number) map(operatorAfterBody.get("current")).get("version")).intValue()).isEqualTo(3);
        assertThat(map(operatorAfterBody.get("current")).get("result")).isEqualTo("APPROVAL_REQUIRED");

        HttpResponse<String> technicianHistory = getJson(listPath, technicianToken);
        Map<String, Object> technicianHistoryBody = json(technicianHistory);
        assertThat(((Number) technicianHistoryBody.get("latest_version")).intValue()).isEqualTo(3);
        List<Map<String, Object>> technicianPermits = maps(technicianHistoryBody.get("permits"));
        assertThat(technicianPermits).hasSize(3);
        assertThat(technicianPermits.stream().map(p -> ((Number) p.get("version")).intValue()).toList())
                .containsExactly(1, 2, 3);
        for (Map<String, Object> permit : technicianPermits) {
            for (Map<String, Object> check : maps(permit.get("checks"))) {
                assertThat(check).doesNotContainKey("review_comment");
            }
        }

        HttpResponse<String> supervisorHistory = getJson(listPath, supervisorToken);
        Map<String, Object> supervisorHistoryBody = json(supervisorHistory);
        assertThat(((Number) supervisorHistoryBody.get("latest_version")).intValue()).isEqualTo(3);
        List<Map<String, Object>> supervisorPermits = maps(supervisorHistoryBody.get("permits"));
        assertThat(supervisorPermits).hasSize(3);
        Map<String, Object> historyVersion2 = supervisorPermits.get(1);
        assertThat(checkByCode(maps(historyVersion2.get("checks")), "shutdown_window").get("review_comment"))
                .isEqualTo("同意停机窗口");
        Map<String, Object> historyVersion3 = supervisorPermits.get(2);
        assertThat(((Number) historyVersion3.get("version")).intValue()).isEqualTo(3);
        assertThat(historyVersion3.get("created_by")).isEqualTo((int) technicianId);
    }

    @Test
    void holdPartialApprovalAndRejectResetFlows() throws Exception {
        long workOrderId = prepareAcceptedOrder(EQUIPMENT_A, "overheat", "设备高温",
                operatorToken, technicianId, technicianToken);
        String confirmPath = "/api/work-orders/" + workOrderId + "/safety-confirmations";
        String reviewPath = "/api/work-orders/" + workOrderId + "/safety-permits/review";

        HttpResponse<String> hold = postJson(confirmPath,
                fullConfirmBody(0, fullFailedChecks("loto")), technicianToken, "hold-key-0001", Map.of());
        assertThat(hold.statusCode()).isEqualTo(200);
        Map<String, Object> holdPermit = map(json(hold).get("permit"));
        assertThat(holdPermit.get("result")).isEqualTo("HOLD");
        List<Map<String, Object>> holdChecks = maps(holdPermit.get("checks"));
        assertThat(checkByCode(holdChecks, "loto").get("status")).isEqualTo("failed");
        assertThat(checkByCode(holdChecks, "loto").get("evidence")).isEqualTo("loto-证据");
        assertThat(checkByCode(holdChecks, "energy_isolation").get("status")).isEqualTo("satisfied");

        HttpResponse<String> recovered = postJson(confirmPath,
                fullConfirmBody(1, fullSatisfiedChecks()), technicianToken, "hold-key-0002", Map.of());
        assertThat(recovered.statusCode()).isEqualTo(200);
        Map<String, Object> version2 = map(json(recovered).get("permit"));
        assertThat(((Number) version2.get("version")).intValue()).isEqualTo(2);
        assertThat(version2.get("result")).isEqualTo("APPROVAL_REQUIRED");

        HttpResponse<String> partialReview = postJson(reviewPath,
                reviewBody(2, List.of(decision("shutdown_window", "approve", "同意"))),
                supervisorToken, "hold-key-0003", Map.of());
        assertThat(partialReview.statusCode()).isEqualTo(200);
        Map<String, Object> version3 = map(json(partialReview).get("permit"));
        assertThat(((Number) version3.get("version")).intValue()).isEqualTo(3);
        assertThat(version3.get("result")).isEqualTo("APPROVAL_REQUIRED");
        assertThat(checkByCode(maps(version3.get("checks")), "shutdown_window").get("status"))
                .isEqualTo("approved");
        assertThat(checkByCode(maps(version3.get("checks")), "emergency_work_escalation").get("status"))
                .isEqualTo("pending");

        HttpResponse<String> release = postJson(reviewPath,
                reviewBody(3, List.of(decision("emergency_work_escalation", "approve", null))),
                supervisorToken, "hold-key-0004", Map.of());
        assertThat(release.statusCode()).isEqualTo(200);
        Map<String, Object> version4 = map(json(release).get("permit"));
        assertThat(((Number) version4.get("version")).intValue()).isEqualTo(4);
        assertThat(version4.get("result")).isEqualTo("RELEASE");

        long returnedOrderId = seedOrder(700L, EQUIPMENT_B, "noise", "returned", technicianId, operatorId);
        String returnedConfirmPath = "/api/work-orders/" + returnedOrderId + "/safety-confirmations";
        String returnedReviewPath = "/api/work-orders/" + returnedOrderId + "/safety-permits/review";
        HttpResponse<String> returnedConfirm = postJson(returnedConfirmPath,
                fullConfirmBody(0, fullSatisfiedChecks()), technicianToken, "returned-key-0001", Map.of());
        assertThat(returnedConfirm.statusCode()).isEqualTo(200);
        assertThat(map(json(returnedConfirm).get("permit")).get("result")).isEqualTo("APPROVAL_REQUIRED");

        HttpResponse<String> rejectedReview = postJson(returnedReviewPath,
                reviewBody(1, List.of(
                        decision("shutdown_window", "reject", "缺少加班审批"),
                        decision("emergency_work_escalation", "approve", null))),
                supervisorToken, "returned-key-0002", Map.of());
        assertThat(rejectedReview.statusCode()).isEqualTo(200);
        Map<String, Object> rejectedPermit = map(json(rejectedReview).get("permit"));
        assertThat(rejectedPermit.get("result")).isEqualTo("APPROVAL_REQUIRED");
        List<Map<String, Object>> rejectedChecks = maps(rejectedPermit.get("checks"));
        assertThat(checkByCode(rejectedChecks, "shutdown_window").get("status")).isEqualTo("rejected");
        assertThat(checkByCode(rejectedChecks, "shutdown_window").get("review_comment"))
                .isEqualTo("缺少加班审批");
        assertThat(checkByCode(rejectedChecks, "emergency_work_escalation").get("status")).isEqualTo("approved");
        AuditEntry rejectAudit = auditsWithAction("work_order.safety_reviewed").getLast();
        assertThat(rejectAudit.after())
                .containsEntry("permit_result", "APPROVAL_REQUIRED")
                .containsEntry("review_comment", "缺少加班审批");
        assertThat(maps(rejectAudit.after().get("decisions"))).containsExactly(
                Map.of("check_code", "shutdown_window", "decision", "rejected"),
                Map.of("check_code", "emergency_work_escalation", "decision", "approved"));

        HttpResponse<String> resetConfirm = postJson(returnedConfirmPath,
                fullConfirmBody(2, fullSatisfiedChecks()), technicianToken, "returned-key-0003", Map.of());
        assertThat(resetConfirm.statusCode()).isEqualTo(200);
        Map<String, Object> resetPermit = map(json(resetConfirm).get("permit"));
        assertThat(((Number) resetPermit.get("version")).intValue()).isEqualTo(3);
        assertThat(resetPermit.get("result")).isEqualTo("APPROVAL_REQUIRED");
        for (String code : FULL_APPROVAL) {
            Map<String, Object> approval = checkByCode(maps(resetPermit.get("checks")), code);
            assertThat(approval.get("status")).isEqualTo("pending");
            assertThat(approval.get("reviewed_by")).isNull();
            assertThat(approval.get("reviewed_at")).isNull();
            assertThat(approval.get("review_comment")).isNull();
        }
    }

    @Test
    void cClassSimplifiedChecksRejectFullChecksAndCClassReview() throws Exception {
        long workOrderId = prepareAcceptedOrder(EQUIPMENT_C, "overheat", "C 类高温",
                operatorToken, technicianId, technicianToken);
        String confirmPath = "/api/work-orders/" + workOrderId + "/safety-confirmations";
        String reviewPath = "/api/work-orders/" + workOrderId + "/safety-permits/review";
        String listPath = "/api/work-orders/" + workOrderId + "/safety-permits";

        HttpResponse<String> fullOnC = postJson(confirmPath,
                fullConfirmBody(0, fullSatisfiedChecks()), technicianToken, "c-key-0001", Map.of());
        assertThat(fullOnC.statusCode()).isEqualTo(400);
        assertThat(json(fullOnC).get("code")).isEqualTo("VALIDATION_ERROR");

        String cBody = cConfirmBody(0, true, "已挂牌");
        HttpResponse<String> created = postJson(confirmPath, cBody, technicianToken, "c-key-0002", Map.of());
        assertThat(created.statusCode()).isEqualTo(200);
        Map<String, Object> version1 = map(json(created).get("permit"));
        assertThat(((Number) version1.get("version")).intValue()).isEqualTo(1);
        assertThat(version1.get("risk_level")).isEqualTo("simplified");
        assertThat(version1.get("result")).isEqualTo("RELEASE");
        List<Map<String, Object>> checks = maps(version1.get("checks"));
        assertThat(checks).hasSize(1);
        assertThat(checks.getFirst().keySet()).containsExactlyInAnyOrder(
                "id", "permit_id", "check_code", "check_type", "required", "status",
                "evidence", "submitted_by", "submitted_at", "reviewed_by", "reviewed_at",
                "review_comment", "created_at", "updated_at");
        assertThat(checks.getFirst().get("check_code")).isEqualTo("loto");
        assertThat(checks.getFirst().get("check_type")).isEqualTo("blocking");
        assertThat(checks.getFirst().get("status")).isEqualTo("satisfied");
        assertThat(checks.getFirst().get("evidence")).isEqualTo("已挂牌");

        HttpResponse<String> cReview = postJson(reviewPath,
                reviewBody(1, List.of(decision("shutdown_window", "approve", null))),
                supervisorToken, "c-key-0003", Map.of());
        assertThat(cReview.statusCode()).isEqualTo(409);
        assertThat(json(cReview).get("code")).isEqualTo("INVALID_TRANSITION");
        assertThat(permitRepository.allPermits()).hasSize(1);
        assertThat(auditsWithAction("work_order.safety_reviewed")).isEmpty();

        HttpResponse<String> hold = postJson(confirmPath, cConfirmBody(1, false, "未挂牌"),
                technicianToken, "c-key-0004", Map.of());
        assertThat(hold.statusCode()).isEqualTo(200);
        Map<String, Object> version2 = map(json(hold).get("permit"));
        assertThat(version2.get("result")).isEqualTo("HOLD");
        assertThat(maps(version2.get("checks")).getFirst().get("status")).isEqualTo("failed");
        AuditEntry holdAudit = auditsWithAction("work_order.safety_confirmed").get(1);
        assertThat(holdAudit.before())
                .containsEntry("permit_version", 1)
                .containsEntry("permit_result", "RELEASE");
        assertThat(holdAudit.after())
                .containsEntry("risk_level", "simplified")
                .containsEntry("permit_result", "HOLD");

        HttpResponse<String> released = postJson(confirmPath, cConfirmBody(2, true, "重新挂牌"),
                technicianToken, "c-key-0005", Map.of());
        assertThat(released.statusCode()).isEqualTo(200);
        assertThat(map(json(released).get("permit")).get("result")).isEqualTo("RELEASE");

        HttpResponse<String> operatorView = getJson(listPath, operatorToken);
        assertThat(operatorView.statusCode()).isEqualTo(200);
        assertThat(((Number) json(operatorView).get("latest_version")).intValue()).isEqualTo(3);
        assertThat(map(json(operatorView).get("current")).get("result")).isEqualTo("RELEASE");
    }

    @Test
    void requestValidationStateRulesPermissionsAndFailureRetry() throws Exception {
        long workOrderId = prepareAcceptedOrder(EQUIPMENT_A, "overheat", "设备高温",
                operatorToken, technicianId, technicianToken);
        String confirmPath = "/api/work-orders/" + workOrderId + "/safety-confirmations";
        String reviewPath = "/api/work-orders/" + workOrderId + "/safety-permits/review";
        String listPath = "/api/work-orders/" + workOrderId + "/safety-permits";

        List<String> invalidConfirmBodies = List.of(
                "{}",
                "{\"checks\":[]}",
                "{\"expected_version\":0}",
                "{\"expected_version\":-1,\"checks\":" + jsonMapper.writeValueAsString(fullSatisfiedChecks()) + "}",
                fullConfirmBody(0, List.of()),
                fullConfirmBody(0, withoutCode("loto")),
                fullConfirmBody(0, withReplacedCode("loto", "bogus")),
                fullConfirmBody(0, withDuplicateCode("loto")),
                fullConfirmBody(0, withApprovalCodeIncluded()),
                "{\"expected_version\":0,\"checks\":[{\"check_code\":\"loto\"}]}",
                "{\"expected_version\":0,\"checks\":[{\"check_code\":\"loto\",\"satisfied\":true,\"extra\":1},"
                        + "{\"check_code\":\"energy_isolation\",\"satisfied\":true},"
                        + "{\"check_code\":\"technician_qualified\",\"satisfied\":true},"
                        + "{\"check_code\":\"work_instruction_approved\",\"satisfied\":true},"
                        + "{\"check_code\":\"key_equipment_permit\",\"satisfied\":true}]}",
                "{\"expected_version\":0,\"checks\":" + jsonMapper.writeValueAsString(fullSatisfiedChecks())
                        + ",\"extra\":true}",
                "{");
        for (String invalidBody : invalidConfirmBodies) {
            HttpResponse<String> invalid = postJson(confirmPath, invalidBody, technicianToken,
                    "validate-confirm-0001", Map.of());
            assertThat(invalid.statusCode()).as(invalidBody).isEqualTo(400);
            assertThat(json(invalid).get("code")).as(invalidBody).isEqualTo("VALIDATION_ERROR");
        }
        HttpResponse<String> missingConfirmBody = postJson(confirmPath, null, technicianToken,
                "validate-confirm-0002", Map.of());
        assertThat(missingConfirmBody.statusCode()).isEqualTo(400);
        assertThat(json(missingConfirmBody).get("code")).isEqualTo("VALIDATION_ERROR");
        HttpResponse<String> zeroId = postJson("/api/work-orders/0/safety-confirmations",
                fullConfirmBody(0, fullSatisfiedChecks()), technicianToken, "validate-confirm-0003", Map.of());
        assertThat(zeroId.statusCode()).isEqualTo(400);
        HttpResponse<String> badId = postJson("/api/work-orders/abc/safety-confirmations",
                fullConfirmBody(0, fullSatisfiedChecks()), technicianToken, "validate-confirm-0004", Map.of());
        assertThat(badId.statusCode()).isEqualTo(400);
        HttpResponse<String> missingOrder = postJson("/api/work-orders/99999/safety-confirmations",
                fullConfirmBody(0, fullSatisfiedChecks()), technicianToken, "validate-confirm-0005", Map.of());
        assertThat(missingOrder.statusCode()).isEqualTo(404);
        assertThat(permitRepository.allPermits()).isEmpty();
        assertThat(auditsWithAction("work_order.safety_confirmed")).isEmpty();

        HttpResponse<String> failedConfirm = postJson(confirmPath,
                fullConfirmBody(5, fullSatisfiedChecks()), technicianToken, "retry-confirm-0001", Map.of());
        assertThat(failedConfirm.statusCode()).isEqualTo(409);
        assertThat(json(failedConfirm).get("code")).isEqualTo("PERMIT_VERSION_CONFLICT");
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> record.idempotencyKey().equals("retry-confirm-0001"));
        HttpResponse<String> retriedConfirm = postJson(confirmPath,
                fullConfirmBody(0, fullSatisfiedChecks()), technicianToken, "retry-confirm-0001", Map.of());
        assertThat(retriedConfirm.statusCode()).isEqualTo(200);

        List<String> invalidReviewBodies = List.of(
                "{}",
                "{\"expected_version\":1}",
                "{\"decisions\":[]}",
                "{\"expected_version\":1,\"decisions\":[]}",
                "{\"expected_version\":-1,\"decisions\":[{\"check_code\":\"shutdown_window\",\"decision\":\"approve\"}]}",
                reviewBody(1, List.of(decision("shutdown_window", "approved", null))),
                reviewBody(1, List.of(decision("bogus", "approve", null))),
                reviewBody(1, List.of(decision("loto", "approve", null))),
                reviewBody(1, List.of(
                        decision("shutdown_window", "approve", null),
                        decision("shutdown_window", "reject", null))),
                reviewBody(1, List.of(decision("shutdown_window", "approve", "x".repeat(501)))),
                "{\"expected_version\":1,\"decisions\":[{\"check_code\":\"shutdown_window\","
                        + "\"decision\":\"approve\",\"extra\":true}]}",
                "{");
        for (String invalidBody : invalidReviewBodies) {
            HttpResponse<String> invalid = postJson(reviewPath, invalidBody, supervisorToken,
                    "validate-review-0001", Map.of());
            assertThat(invalid.statusCode()).as(invalidBody).isEqualTo(400);
            assertThat(json(invalid).get("code")).as(invalidBody).isEqualTo("VALIDATION_ERROR");
        }
        HttpResponse<String> reviewStale = postJson(reviewPath,
                reviewBody(0, List.of(decision("shutdown_window", "approve", null))),
                supervisorToken, "validate-review-0002", Map.of());
        assertThat(reviewStale.statusCode()).isEqualTo(409);
        assertThat(json(reviewStale).get("code")).isEqualTo("PERMIT_VERSION_CONFLICT");

        long noPermitOrderId = prepareAcceptedOrder(EQUIPMENT_B, "noise", "异响",
                operatorToken, technicianId, technicianToken);
        HttpResponse<String> reviewNoPermit = postJson(
                "/api/work-orders/" + noPermitOrderId + "/safety-permits/review",
                reviewBody(0, List.of(decision("shutdown_window", "approve", null))),
                supervisorToken, "validate-review-0003", Map.of());
        assertThat(reviewNoPermit.statusCode()).isEqualTo(409);
        assertThat(json(reviewNoPermit).get("code")).isEqualTo("PERMIT_VERSION_CONFLICT");

        long assignedOrderId = prepareAssignedOrder(EQUIPMENT_B, "overheat", "已派单未接单",
                operatorToken, technicianId);
        HttpResponse<String> confirmWrongState = postJson(
                "/api/work-orders/" + assignedOrderId + "/safety-confirmations",
                fullConfirmBody(0, fullSatisfiedChecks()), technicianToken, "validate-state-0001", Map.of());
        assertThat(confirmWrongState.statusCode()).isEqualTo(409);
        assertThat(json(confirmWrongState).get("code")).isEqualTo("INVALID_TRANSITION");
        HttpResponse<String> reviewWrongState = postJson(
                "/api/work-orders/" + assignedOrderId + "/safety-permits/review",
                reviewBody(1, List.of(decision("shutdown_window", "approve", null))),
                supervisorToken, "validate-state-0002", Map.of());
        assertThat(reviewWrongState.statusCode()).isEqualTo(409);
        assertThat(json(reviewWrongState).get("code")).isEqualTo("INVALID_TRANSITION");
        List<AuditEntry> rejectedAudits = auditsWithAction("work_order.transition_rejected");
        assertThat(rejectedAudits).hasSize(2);
        assertThat(rejectedAudits.get(0).before()).containsEntry("status", "assigned");
        assertThat(rejectedAudits.get(0).after())
                .containsEntry("attempted_action", "safety_confirm")
                .containsEntry("expected_from", "accepted/returned")
                .containsEntry("error_code", "INVALID_TRANSITION");
        assertThat(rejectedAudits.get(1).after())
                .containsEntry("attempted_action", "safety_review");

        long inProgressOrderId = seedOrder(710L, EQUIPMENT_A, "overheat", "in_progress",
                technicianId, operatorId);
        HttpResponse<String> inProgressConfirm = postJson(
                "/api/work-orders/" + inProgressOrderId + "/safety-confirmations",
                fullConfirmBody(0, fullSatisfiedChecks()), technicianToken, "validate-state-0003", Map.of());
        assertThat(inProgressConfirm.statusCode()).isEqualTo(409);
        assertThat(json(inProgressConfirm).get("code")).isEqualTo("INVALID_TRANSITION");

        HttpResponse<String> storekeeper = getJson(listPath, storekeeperToken);
        assertThat(storekeeper.statusCode()).isEqualTo(403);
        assertThat(json(storekeeper).get("code")).isEqualTo("FORBIDDEN");
        HttpResponse<String> unauth = getJson(listPath, null);
        assertThat(unauth.statusCode()).isEqualTo(401);
        HttpResponse<String> otherWorkshopOperator = getJson(listPath, otherOperatorToken);
        assertThat(otherWorkshopOperator.statusCode()).isEqualTo(404);
        assertThat(json(otherWorkshopOperator).get("code")).isEqualTo("NOT_FOUND");
        HttpResponse<String> otherTechnician = getJson(listPath, otherTechnicianToken);
        assertThat(otherTechnician.statusCode()).isEqualTo(404);
        HttpResponse<String> missingListOrder = getJson("/api/work-orders/99999/safety-permits", supervisorToken);
        assertThat(missingListOrder.statusCode()).isEqualTo(404);
        HttpResponse<String> zeroListOrder = getJson("/api/work-orders/0/safety-permits", supervisorToken);
        assertThat(zeroListOrder.statusCode()).isEqualTo(400);

        long technicianReportedId = createManualOrder(
                EQUIPMENT_OTHER_WORKSHOP, "noise", "维修工代报", technicianToken);
        HttpResponse<String> dispatch = postJson("/api/work-orders/" + technicianReportedId + "/dispatch",
                "{\"technician_id\":" + otherTechnicianId + "}", supervisorToken, "scope-dispatch-0001", Map.of());
        assertThat(dispatch.statusCode()).isEqualTo(200);
        HttpResponse<String> technicianReportedList = getJson(
                "/api/work-orders/" + technicianReportedId + "/safety-permits", technicianToken);
        assertThat(technicianReportedList.statusCode()).isEqualTo(200);
        assertThat(technicianReportedList.body()).contains("\"latest_version\":0");
        HttpResponse<String> technicianReportedConfirm = postJson(
                "/api/work-orders/" + technicianReportedId + "/safety-confirmations",
                fullConfirmBody(0, fullSatisfiedChecks()), technicianToken, "scope-confirm-0001", Map.of());
        assertThat(technicianReportedConfirm.statusCode()).isEqualTo(404);
        assertThat(json(technicianReportedConfirm).get("code")).isEqualTo("NOT_FOUND");
    }

    @Test
    void blockingSetCompletenessAndDecidedItemPrecheckRejectBeforeClaimAndKeepReplay()
            throws Exception {
        long workOrderId = prepareAcceptedOrder(EQUIPMENT_A, "overheat", "完整集合预检",
                operatorToken, technicianId, technicianToken);
        String confirmPath = "/api/work-orders/" + workOrderId + "/safety-confirmations";
        String reviewPath = "/api/work-orders/" + workOrderId + "/safety-permits/review";

        List<String> incompleteA = List.of(
                fullConfirmBody(0, withoutCode("loto")),
                fullConfirmBody(0, List.of(
                        check("loto", true, "e"), check("energy_isolation", true, "e"))),
                fullConfirmBody(0, List.of(
                        check("loto", true, "e"), check("energy_isolation", true, "e"),
                        check("technician_qualified", true, "e"))));
        int claimsBeforeInvalid = idempotencyStore.claimCalls();
        int sequence = 0;
        for (String body : incompleteA) {
            HttpResponse<String> response = postJson(confirmPath, body, technicianToken,
                    "incomplete-a-fresh-" + (++sequence), Map.of());
            assertThat(response.statusCode()).as(body).isEqualTo(400);
            assertThat(json(response).get("code")).as(body).isEqualTo("VALIDATION_ERROR");
        }
        assertThat(idempotencyStore.claimCalls()).isEqualTo(claimsBeforeInvalid);
        assertThat(permitRepository.allPermits()).isEmpty();
        assertThat(auditsWithAction("work_order.safety_confirmed")).isEmpty();

        long cOrderId = prepareAcceptedOrder(EQUIPMENT_C, "overheat", "C 类集合预检",
                operatorToken, technicianId, technicianToken);
        String cConfirmPath = "/api/work-orders/" + cOrderId + "/safety-confirmations";
        List<String> incompleteC = List.of(
                fullConfirmBody(0, fullSatisfiedChecks()),
                fullConfirmBody(0, List.of(
                        check("loto", true, "e"), check("energy_isolation", true, "e"))),
                fullConfirmBody(0, List.of(check("energy_isolation", true, "e"))));
        int claimsBeforeCInvalid = idempotencyStore.claimCalls();
        sequence = 0;
        for (String body : incompleteC) {
            HttpResponse<String> response = postJson(cConfirmPath, body, technicianToken,
                    "incomplete-c-fresh-" + (++sequence), Map.of());
            assertThat(response.statusCode()).as(body).isEqualTo(400);
            assertThat(json(response).get("code")).as(body).isEqualTo("VALIDATION_ERROR");
        }
        assertThat(idempotencyStore.claimCalls()).isEqualTo(claimsBeforeCInvalid);
        assertThat(permitRepository.allPermits()).isEmpty();

        String confirmBody = fullConfirmBody(0, fullSatisfiedChecks());
        String confirmKey = "precheck-confirm-success";
        HttpResponse<String> confirmed = postJson(confirmPath, confirmBody, technicianToken,
                confirmKey, Map.of());
        assertThat(confirmed.statusCode()).isEqualTo(200);
        IdempotencyRecord completedConfirm = findRecord(confirmKey);
        int permitsAfterConfirm = permitRepository.allPermits().size();
        int confirmAuditsAfter = auditsWithAction("work_order.safety_confirmed").size();
        int claimsAfterSuccess = idempotencyStore.claimCalls();
        sequence = 0;
        for (String body : incompleteA) {
            HttpResponse<String> fresh = postJson(confirmPath, body, technicianToken,
                    "incomplete-a-after-" + (++sequence), Map.of());
            assertThat(fresh.statusCode()).as(body).isEqualTo(400);
            assertThat(json(fresh).get("code")).as(body).isEqualTo("VALIDATION_ERROR");
            HttpResponse<String> reused = postJson(confirmPath, body, technicianToken,
                    confirmKey, Map.of());
            assertThat(reused.statusCode()).as(body).isEqualTo(400);
            assertThat(json(reused).get("code")).as(body).isEqualTo("VALIDATION_ERROR");
        }
        assertThat(idempotencyStore.claimCalls()).isEqualTo(claimsAfterSuccess);
        assertThat(findRecord(confirmKey)).isEqualTo(completedConfirm);
        assertThat(permitRepository.allPermits()).hasSize(permitsAfterConfirm);
        assertThat(auditsWithAction("work_order.safety_confirmed")).hasSize(confirmAuditsAfter);

        HttpResponse<String> replayConfirm = postJson(confirmPath, confirmBody, technicianToken,
                confirmKey, Map.of());
        assertThat(replayConfirm.statusCode()).isEqualTo(200);
        assertThat(replayConfirm.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(replayConfirm)).isEqualTo(json(confirmed));

        String originalReviewBody = reviewBody(1,
                List.of(decision("shutdown_window", "approve", null)));
        String reviewKey = "precheck-review-success";
        HttpResponse<String> reviewed = postJson(reviewPath, originalReviewBody, supervisorToken,
                reviewKey, Map.of());
        assertThat(reviewed.statusCode()).isEqualTo(200);
        IdempotencyRecord completedReview = findRecord(reviewKey);
        int permitsAfterReview = permitRepository.allPermits().size();
        int reviewAuditsAfter = auditsWithAction("work_order.safety_reviewed").size();
        int claimsBeforeDecided = idempotencyStore.claimCalls();
        String duplicateApprovedBody = reviewBody(2,
                List.of(decision("shutdown_window", "approve", null)));
        HttpResponse<String> freshDuplicate = postJson(reviewPath, duplicateApprovedBody,
                supervisorToken, "decided-approved-fresh", Map.of());
        assertThat(freshDuplicate.statusCode()).isEqualTo(400);
        assertThat(json(freshDuplicate).get("code")).isEqualTo("VALIDATION_ERROR");
        HttpResponse<String> reusedDuplicate = postJson(reviewPath, duplicateApprovedBody,
                supervisorToken, reviewKey, Map.of());
        assertThat(reusedDuplicate.statusCode()).isEqualTo(400);
        assertThat(json(reusedDuplicate).get("code")).isEqualTo("VALIDATION_ERROR");
        assertThat(idempotencyStore.claimCalls()).isEqualTo(claimsBeforeDecided);
        assertThat(permitRepository.allPermits()).hasSize(permitsAfterReview);
        assertThat(auditsWithAction("work_order.safety_reviewed")).hasSize(reviewAuditsAfter);
        assertThat(findRecord(reviewKey)).isEqualTo(completedReview);

        HttpResponse<String> replayReview = postJson(reviewPath, originalReviewBody, supervisorToken,
                reviewKey, Map.of());
        assertThat(replayReview.statusCode()).isEqualTo(200);
        assertThat(replayReview.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(replayReview)).isEqualTo(json(reviewed));

        long rejectedOrderId = prepareAcceptedOrder(EQUIPMENT_B, "noise", "已拒绝项预检",
                operatorToken, technicianId, technicianToken);
        String rejectedConfirmPath = "/api/work-orders/" + rejectedOrderId + "/safety-confirmations";
        String rejectedReviewPath = "/api/work-orders/" + rejectedOrderId + "/safety-permits/review";
        assertThat(postJson(rejectedConfirmPath, fullConfirmBody(0, fullSatisfiedChecks()),
                technicianToken, "precheck-rejected-confirm", Map.of()).statusCode()).isEqualTo(200);
        assertThat(postJson(rejectedReviewPath, reviewBody(1, List.of(
                        decision("shutdown_window", "reject", "缺少审批"))),
                supervisorToken, "precheck-rejected-review", Map.of()).statusCode()).isEqualTo(200);
        int claimsBeforeRejected = idempotencyStore.claimCalls();
        HttpResponse<String> duplicateRejected = postJson(rejectedReviewPath,
                reviewBody(2, List.of(decision("shutdown_window", "reject", "再次拒绝"))),
                supervisorToken, "decided-rejected-fresh", Map.of());
        assertThat(duplicateRejected.statusCode()).isEqualTo(400);
        assertThat(json(duplicateRejected).get("code")).isEqualTo("VALIDATION_ERROR");
        assertThat(idempotencyStore.claimCalls()).isEqualTo(claimsBeforeRejected);
    }

    @Test
    void confirmationPrecheckDoesNotLeakOutOfScopeOrMissingWorkOrdersAndKeepsOwnReplay()
            throws Exception {
        long ownOrderId = prepareAcceptedOrder(EQUIPMENT_A, "overheat", "本人 A 类",
                operatorToken, technicianId, technicianToken);
        String ownPath = "/api/work-orders/" + ownOrderId + "/safety-confirmations";

        String lotoOnlyBody = fullConfirmBody(0, List.of(check("loto", true, "e")));
        int claimsBeforeOwnInvalid = idempotencyStore.claimCalls();
        HttpResponse ownInvalid = postJson(ownPath, lotoOnlyBody, technicianToken,
                "scope-own-invalid-0001", Map.of());
        assertThat(ownInvalid.statusCode()).isEqualTo(400);
        assertThat(json(ownInvalid).get("code")).isEqualTo("VALIDATION_ERROR");
        assertThat(idempotencyStore.claimCalls()).isEqualTo(claimsBeforeOwnInvalid);
        assertThat(permitRepository.allPermits()).isEmpty();
        assertThat(auditsWithAction("work_order.safety_confirmed")).isEmpty();

        String ownSuccessBody = fullConfirmBody(0, fullSatisfiedChecks());
        String ownSuccessKey = "scope-own-success-0001";
        HttpResponse ownSuccess = postJson(ownPath, ownSuccessBody, technicianToken,
                ownSuccessKey, Map.of());
        assertThat(ownSuccess.statusCode()).isEqualTo(200);
        IdempotencyRecord completedOwn = findRecord(ownSuccessKey);
        int permitsAfterOwnSuccess = permitRepository.allPermits().size();
        int auditsAfterOwnSuccess = auditsWithAction("work_order.safety_confirmed").size();

        long otherA = prepareAcceptedOrder(EQUIPMENT_A, "noise", "他人 A 类",
                operatorToken, otherTechnicianId, otherTechnicianToken);
        long otherB = prepareAcceptedOrder(EQUIPMENT_B, "overheat", "他人 B 类",
                operatorToken, otherTechnicianId, otherTechnicianToken);
        long otherC = prepareAcceptedOrder(EQUIPMENT_C, "overheat", "他人 C 类",
                operatorToken, otherTechnicianId, otherTechnicianToken);
        List<String> outOfScopePaths = List.of(
                "/api/work-orders/99999/safety-confirmations",
                "/api/work-orders/" + otherA + "/safety-confirmations",
                "/api/work-orders/" + otherB + "/safety-confirmations",
                "/api/work-orders/" + otherC + "/safety-confirmations");
        List<String> bodies = List.of(lotoOnlyBody, fullConfirmBody(0, fullSatisfiedChecks()));
        int sequence = 0;
        for (String path : outOfScopePaths) {
            for (String body : bodies) {
                String key = "scope-out-of-range-" + (++sequence);
                HttpResponse response = postJson(path, body, technicianToken, key, Map.of());
                assertThat(response.statusCode()).as(path + " " + body).isEqualTo(404);
                assertThat(json(response).get("code")).isEqualTo("NOT_FOUND");
                assertThat(permitRepository.allPermits()).hasSize(permitsAfterOwnSuccess);
                assertThat(auditsWithAction("work_order.safety_confirmed"))
                        .hasSize(auditsAfterOwnSuccess);
                assertThat(idempotencyStore.allRecords())
                        .noneMatch(record -> record.idempotencyKey().equals(key));
            }
        }
        assertThat(findRecord(ownSuccessKey)).isEqualTo(completedOwn);
        HttpResponse replay = postJson(ownPath, ownSuccessBody, technicianToken,
                ownSuccessKey, Map.of());
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(replay)).isEqualTo(json(ownSuccess));
        assertThat(findRecord(ownSuccessKey)).isEqualTo(completedOwn);
        assertThat(permitRepository.allPermits()).hasSize(permitsAfterOwnSuccess);
        assertThat(auditsWithAction("work_order.safety_confirmed"))
                .hasSize(auditsAfterOwnSuccess);
    }

    @Test
    void cClassInvalidSetsAndRejectedDecisionCompletedSuccessKeysRejectBeforeClaimAndReplay()
            throws Exception {
        long cOrderId = prepareAcceptedOrder(EQUIPMENT_C, "overheat", "C 类成功键",
                operatorToken, technicianId, technicianToken);
        String cConfirmPath = "/api/work-orders/" + cOrderId + "/safety-confirmations";
        String cBody = cConfirmBody(0, true, "已挂牌");
        String cKey = "c-replay-success-0001";
        HttpResponse created = postJson(cConfirmPath, cBody, technicianToken, cKey, Map.of());
        assertThat(created.statusCode()).isEqualTo(200);
        IdempotencyRecord completedC = findRecord(cKey);
        int permitsAfterC = permitRepository.allPermits().size();
        int auditsAfterC = auditsWithAction("work_order.safety_confirmed").size();
        int claimsBeforeCInvalid = idempotencyStore.claimCalls();
        List<String> invalidC = List.of(
                fullConfirmBody(0, fullSatisfiedChecks()),
                fullConfirmBody(0, List.of(
                        check("loto", true, "e"), check("energy_isolation", true, "e"))),
                fullConfirmBody(0, List.of(check("energy_isolation", true, "e"))));
        int sequence = 0;
        for (String body : invalidC) {
            HttpResponse fresh = postJson(cConfirmPath, body, technicianToken,
                    "c-invalid-fresh-" + (++sequence), Map.of());
            assertThat(fresh.statusCode()).as(body).isEqualTo(400);
            assertThat(json(fresh).get("code")).as(body).isEqualTo("VALIDATION_ERROR");
            HttpResponse reused = postJson(cConfirmPath, body, technicianToken, cKey, Map.of());
            assertThat(reused.statusCode()).as(body).isEqualTo(400);
            assertThat(json(reused).get("code")).as(body).isEqualTo("VALIDATION_ERROR");
        }
        assertThat(idempotencyStore.claimCalls()).isEqualTo(claimsBeforeCInvalid);
        assertThat(findRecord(cKey)).isEqualTo(completedC);
        assertThat(permitRepository.allPermits()).hasSize(permitsAfterC);
        assertThat(auditsWithAction("work_order.safety_confirmed")).hasSize(auditsAfterC);
        HttpResponse replayC = postJson(cConfirmPath, cBody, technicianToken, cKey, Map.of());
        assertThat(replayC.statusCode()).isEqualTo(200);
        assertThat(replayC.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(replayC)).isEqualTo(json(created));

        long rejectedOrderId = prepareAcceptedOrder(EQUIPMENT_B, "noise", "已拒绝重复审批成功键",
                operatorToken, technicianId, technicianToken);
        String rejectedConfirmPath = "/api/work-orders/" + rejectedOrderId + "/safety-confirmations";
        String rejectedReviewPath = "/api/work-orders/" + rejectedOrderId + "/safety-permits/review";
        assertThat(postJson(rejectedConfirmPath, fullConfirmBody(0, fullSatisfiedChecks()),
                technicianToken, "rejected-key-confirm-0001", Map.of()).statusCode()).isEqualTo(200);
        String rejectedReviewBody = reviewBody(1,
                List.of(decision("shutdown_window", "reject", "缺少审批")));
        String rejectedReviewKey = "rejected-key-review-success";
        HttpResponse rejectedReview = postJson(rejectedReviewPath, rejectedReviewBody,
                supervisorToken, rejectedReviewKey, Map.of());
        assertThat(rejectedReview.statusCode()).isEqualTo(200);
        IdempotencyRecord completedRejectedReview = findRecord(rejectedReviewKey);
        int permitsAfterRejectedReview = permitRepository.allPermits().size();
        int reviewAuditsAfter = auditsWithAction("work_order.safety_reviewed").size();
        int claimsBeforeRejectedReuse = idempotencyStore.claimCalls();
        String duplicateRejectedBody = reviewBody(2,
                List.of(decision("shutdown_window", "reject", "再次拒绝")));
        HttpResponse freshDuplicate = postJson(rejectedReviewPath, duplicateRejectedBody,
                supervisorToken, "decided-rejected-fresh-0001", Map.of());
        assertThat(freshDuplicate.statusCode()).isEqualTo(400);
        assertThat(json(freshDuplicate).get("code")).isEqualTo("VALIDATION_ERROR");
        HttpResponse reusedDuplicate = postJson(rejectedReviewPath, duplicateRejectedBody,
                supervisorToken, rejectedReviewKey, Map.of());
        assertThat(reusedDuplicate.statusCode()).isEqualTo(400);
        assertThat(json(reusedDuplicate).get("code")).isEqualTo("VALIDATION_ERROR");
        assertThat(idempotencyStore.claimCalls()).isEqualTo(claimsBeforeRejectedReuse);
        assertThat(findRecord(rejectedReviewKey)).isEqualTo(completedRejectedReview);
        assertThat(permitRepository.allPermits()).hasSize(permitsAfterRejectedReview);
        assertThat(permitRepository.findLatestPermit(rejectedOrderId).orElseThrow().version())
                .isEqualTo(2);
        assertThat(auditsWithAction("work_order.safety_reviewed")).hasSize(reviewAuditsAfter);
        HttpResponse replayRejectedReview = postJson(rejectedReviewPath, rejectedReviewBody,
                supervisorToken, rejectedReviewKey, Map.of());
        assertThat(replayRejectedReview.statusCode()).isEqualTo(200);
        assertThat(replayRejectedReview.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(replayRejectedReview)).isEqualTo(json(rejectedReview));
    }

    @Test
    void longReviewCommentsAreTruncatedInAuditAfterButKeptVerbatimOnChecks() throws Exception {
        long workOrderId = prepareAcceptedOrder(EQUIPMENT_A, "overheat", "长审批意见",
                operatorToken, technicianId, technicianToken);
        String confirmPath = "/api/work-orders/" + workOrderId + "/safety-confirmations";
        String reviewPath = "/api/work-orders/" + workOrderId + "/safety-permits/review";
        HttpResponse<String> confirmed = postJson(confirmPath, fullConfirmBody(0, fullSatisfiedChecks()),
                technicianToken, "long-comment-key-0001", Map.of());
        assertThat(confirmed.statusCode()).isEqualTo(200);

        String firstComment = "😀".repeat(400);
        String secondComment = "乙".repeat(400);
        HttpResponse<String> reviewed = postJson(reviewPath,
                reviewBody(1, List.of(
                        decision("shutdown_window", "approve", firstComment),
                        decision("emergency_work_escalation", "reject", secondComment))),
                supervisorToken, "long-comment-key-0002", Map.of());
        assertThat(reviewed.statusCode()).isEqualTo(200);
        Map<String, Object> permit = map(json(reviewed).get("permit"));
        List<Map<String, Object>> checks = maps(permit.get("checks"));
        assertThat(checkByCode(checks, "shutdown_window").get("review_comment")).isEqualTo(firstComment);
        assertThat(checkByCode(checks, "emergency_work_escalation").get("review_comment"))
                .isEqualTo(secondComment);

        AuditEntry audit = auditsWithAction("work_order.safety_reviewed").getFirst();
        String auditComment = (String) audit.after().get("review_comment");
        assertThat(auditComment.codePointCount(0, auditComment.length())).isEqualTo(500);
        assertThat(auditComment).isEqualTo(firstComment + "; " + "乙".repeat(98));
        assertThat(audit.after().get("truncated_fields")).isEqualTo(List.of("review_comment"));
    }

    @Test
    void unknownAndWrongCategoryCheckCodesAreRejectedBeforeIdempotencyClaim() throws Exception {
        long workOrderId = prepareAcceptedOrder(EQUIPMENT_A, "overheat", "静态枚举",
                operatorToken, technicianId, technicianToken);
        String confirmPath = "/api/work-orders/" + workOrderId + "/safety-confirmations";
        String reviewPath = "/api/work-orders/" + workOrderId + "/safety-permits/review";

        String confirmKey = "static-confirm-success";
        assertThat(postJson(confirmPath, fullConfirmBody(0, fullSatisfiedChecks()), technicianToken,
                confirmKey, Map.of()).statusCode()).isEqualTo(200);
        IdempotencyRecord completedConfirm = idempotencyStore.allRecords().stream()
                .filter(record -> confirmKey.equals(record.idempotencyKey()))
                .findFirst().orElseThrow();
        int permitsAfterConfirm = permitRepository.allPermits().size();
        int confirmAuditsAfterSuccess = auditsWithAction("work_order.safety_confirmed").size();
        int claimsBeforeConfirmInvalid = idempotencyStore.claimCalls();
        List<String> invalidConfirmBodies = List.of(
                fullConfirmBody(0, withReplacedCode("loto", "unknown_check")),
                fullConfirmBody(0, withApprovalCodeIncluded()));
        int sequence = 0;
        for (String invalidBody : invalidConfirmBodies) {
            HttpResponse<String> fresh = postJson(confirmPath, invalidBody, technicianToken,
                    "static-confirm-fresh-" + (++sequence), Map.of());
            assertThat(fresh.statusCode()).as(invalidBody).isEqualTo(400);
            assertThat(json(fresh).get("code")).as(invalidBody).isEqualTo("VALIDATION_ERROR");
            HttpResponse<String> reused = postJson(confirmPath, invalidBody, technicianToken,
                    confirmKey, Map.of());
            assertThat(reused.statusCode()).as(invalidBody).isEqualTo(400);
            assertThat(json(reused).get("code")).as(invalidBody).isEqualTo("VALIDATION_ERROR");
        }
        assertThat(idempotencyStore.claimCalls()).isEqualTo(claimsBeforeConfirmInvalid);
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> record.idempotencyKey().startsWith("static-confirm-fresh-"));
        assertThat(findRecord(confirmKey)).isEqualTo(completedConfirm);
        assertThat(permitRepository.allPermits()).hasSize(permitsAfterConfirm);
        assertThat(permitRepository.allPermits()).hasSize(1);
        assertThat(auditsWithAction("work_order.safety_confirmed"))
                .hasSize(confirmAuditsAfterSuccess);
        assertThat(workOrderRepository.findById(workOrderId).orElseThrow().status())
                .isEqualTo("accepted");

        String reviewKey = "static-review-success";
        HttpResponse<String> reviewed = postJson(reviewPath, reviewBody(1, List.of(
                decision("shutdown_window", "approve", null),
                decision("emergency_work_escalation", "approve", null))),
                supervisorToken, reviewKey, Map.of());
        assertThat(reviewed.statusCode()).isEqualTo(200);
        IdempotencyRecord completedReview = findRecord(reviewKey);
        int permitsAfterReview = permitRepository.allPermits().size();
        assertThat(permitsAfterReview).isEqualTo(2);
        int reviewAuditsAfterSuccess = auditsWithAction("work_order.safety_reviewed").size();
        int claimsBeforeReviewInvalid = idempotencyStore.claimCalls();
        List<String> invalidReviewBodies = List.of(
                reviewBody(2, List.of(decision("unknown_check", "approve", null))),
                reviewBody(2, List.of(decision("loto", "approve", null))));
        sequence = 0;
        for (String invalidBody : invalidReviewBodies) {
            HttpResponse<String> fresh = postJson(reviewPath, invalidBody, supervisorToken,
                    "static-review-fresh-" + (++sequence), Map.of());
            assertThat(fresh.statusCode()).as(invalidBody).isEqualTo(400);
            assertThat(json(fresh).get("code")).as(invalidBody).isEqualTo("VALIDATION_ERROR");
            HttpResponse<String> reused = postJson(reviewPath, invalidBody, supervisorToken,
                    reviewKey, Map.of());
            assertThat(reused.statusCode()).as(invalidBody).isEqualTo(400);
            assertThat(json(reused).get("code")).as(invalidBody).isEqualTo("VALIDATION_ERROR");
        }
        assertThat(idempotencyStore.claimCalls()).isEqualTo(claimsBeforeReviewInvalid);
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> record.idempotencyKey().startsWith("static-review-fresh-"));
        assertThat(findRecord(reviewKey)).isEqualTo(completedReview);
        assertThat(permitRepository.allPermits()).hasSize(permitsAfterReview);
        assertThat(permitRepository.findLatestPermit(workOrderId).orElseThrow().version())
                .isEqualTo(2);
        assertThat(auditsWithAction("work_order.safety_reviewed"))
                .hasSize(reviewAuditsAfterSuccess);
        assertThat(workOrderRepository.findById(workOrderId).orElseThrow().status())
                .isEqualTo("accepted");
    }

    private IdempotencyRecord findRecord(String key) {
        return idempotencyStore.allRecords().stream()
                .filter(record -> key.equals(record.idempotencyKey()))
                .findFirst().orElseThrow();
    }

    private long prepareAcceptedOrder(long equipmentId, String faultTypeCode, String description,
                                      String reporterToken, long technicianId, String technicianBearer)
            throws Exception {
        long workOrderId = createManualOrder(equipmentId, faultTypeCode, description, reporterToken);
        HttpResponse<String> dispatch = postJson("/api/work-orders/" + workOrderId + "/dispatch",
                "{\"technician_id\":" + technicianId + "}", supervisorToken, nextKey("setup-dispatch"), Map.of());
        assertThat(dispatch.statusCode()).isEqualTo(200);
        HttpResponse<String> accept = postJson("/api/work-orders/" + workOrderId + "/accept",
                null, technicianBearer, nextKey("setup-accept"), Map.of());
        assertThat(accept.statusCode()).isEqualTo(200);
        return workOrderId;
    }

    private long prepareAssignedOrder(long equipmentId, String faultTypeCode, String description,
                                      String reporterToken, long technicianId) throws Exception {
        long workOrderId = createManualOrder(equipmentId, faultTypeCode, description, reporterToken);
        HttpResponse<String> dispatch = postJson("/api/work-orders/" + workOrderId + "/dispatch",
                "{\"technician_id\":" + technicianId + "}", supervisorToken, nextKey("setup-dispatch"), Map.of());
        assertThat(dispatch.statusCode()).isEqualTo(200);
        return workOrderId;
    }

    private long createManualOrder(long equipmentId, String faultTypeCode, String description,
                                   String reporterToken) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("equipment_id", equipmentId);
        body.put("fault_type_code", faultTypeCode);
        body.put("description", description);
        body.put("is_downtime", false);
        HttpResponse<String> response = postJson("/api/work-orders",
                jsonMapper.writeValueAsString(body), reporterToken, nextKey("setup-create"), Map.of());
        assertThat(response.statusCode()).isEqualTo(201);
        return ((Number) json(response).get("work_order_id")).longValue();
    }

    private long seedOrder(long id, long equipmentId, String faultTypeCode, String status,
                           long assignedTo, long reporterId) {
        workOrderRepository.seedExistingOrder(new WorkOrderRecord(
                id, "WO-20261217-" + String.format("%04d", id), equipmentId, "air_compressor", "A",
                "manual_report", faultTypeCode, null, "urgent", status,
                "CP 工单", "种子工单", false, reporterId, T0));
        workOrderRepository.seedActionState(id, assignedTo, supervisorId, T0, null, T0);
        return id;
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

    private List<Map<String, Object>> fullSatisfiedChecksReordered() {
        List<Map<String, Object>> checks = fullSatisfiedChecks();
        List<Map<String, Object>> reversed = new ArrayList<>(checks);
        java.util.Collections.reverse(reversed);
        return reversed;
    }

    private List<Map<String, Object>> fullFailedChecks(String failedCode) {
        List<Map<String, Object>> checks = new ArrayList<>();
        for (String code : FULL_BLOCKING) {
            checks.add(check(code, !code.equals(failedCode), code + "-证据"));
        }
        return checks;
    }

    private List<Map<String, Object>> withoutCode(String removedCode) {
        List<Map<String, Object>> checks = new ArrayList<>();
        for (Map<String, Object> check : fullSatisfiedChecks()) {
            if (!removedCode.equals(check.get("check_code"))) {
                checks.add(check);
            }
        }
        return checks;
    }

    private List<Map<String, Object>> withReplacedCode(String oldCode, String newCode) {
        List<Map<String, Object>> checks = new ArrayList<>();
        for (Map<String, Object> check : fullSatisfiedChecks()) {
            if (oldCode.equals(check.get("check_code"))) {
                Map<String, Object> replacement = new LinkedHashMap<>(check);
                replacement.put("check_code", newCode);
                checks.add(replacement);
            } else {
                checks.add(check);
            }
        }
        return checks;
    }

    private List<Map<String, Object>> withDuplicateCode(String duplicatedCode) {
        List<Map<String, Object>> checks = new ArrayList<>(fullSatisfiedChecks());
        for (Map<String, Object> check : fullSatisfiedChecks()) {
            if (duplicatedCode.equals(check.get("check_code"))) {
                checks.add(new LinkedHashMap<>(check));
                break;
            }
        }
        return checks;
    }

    private List<Map<String, Object>> withApprovalCodeIncluded() {
        List<Map<String, Object>> checks = withoutCode("loto");
        checks.add(check("shutdown_window", true, "approval-as-check"));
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

    private List<AuditEntry> auditsWithAction(String action) {
        return auditRecorder.entries().stream()
                .filter(entry -> entry.action().equals(action))
                .toList();
    }

    private EquipmentRecord equipment(long id, String assetCode, String name, String workshop, String criticality) {
        return new EquipmentRecord(
                id, assetCode, name, "air_compressor", workshop, "动力站房", criticality,
                "running", LocalDate.of(2024, 1, 15), T0, T0);
    }

    private String token(long userId, String username, Role role, String workshop) {
        return jwtTokenService.issue(userId, username, role.code(), workshop).value();
    }

    private HttpResponse<String> getJson(String path, String bearerToken) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(
                URI.create("http://localhost:" + port + path)).GET();
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> postBytes(String path, byte[] body, String bearerToken,
                                           String idempotencyKey, Map<String, String> headers) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        if (idempotencyKey != null) {
            builder.header("Idempotency-Key", idempotencyKey);
        }
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        headers.forEach(builder::header);
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static byte[] jsonWithInvalidUtf8Byte(String prefix, String suffix) {
        byte[] prefixBytes = prefix.getBytes(StandardCharsets.UTF_8);
        byte[] suffixBytes = suffix.getBytes(StandardCharsets.UTF_8);
        byte[] result = Arrays.copyOf(prefixBytes, prefixBytes.length + 1 + suffixBytes.length);
        result[prefixBytes.length] = (byte) 0xFF;
        System.arraycopy(suffixBytes, 0, result, prefixBytes.length + 1, suffixBytes.length);
        return result;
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

    @TestConfiguration(proxyBeanMethods = false)
    static class TestConfig {

        @Bean
        @Primary
        MutableClock mutableClock() {
            return new MutableClock(T0, ZoneOffset.UTC);
        }

        @Bean
        @Primary
        InMemoryCatalogRepository inMemoryCatalogRepository() {
            return new InMemoryCatalogRepository();
        }

        @Bean
        @Primary
        InMemoryUserRepository inMemoryUserRepository() {
            return new InMemoryUserRepository();
        }

        @Bean
        @Primary
        InMemoryWorkOrderRepository inMemoryWorkOrderRepository() {
            return new InMemoryWorkOrderRepository();
        }

        @Bean
        @Primary
        InMemoryIntakeRepository inMemoryIntakeRepository() {
            return new InMemoryIntakeRepository();
        }

        @Bean
        @Primary
        InMemoryDowntimeRepository inMemoryDowntimeRepository(
                InMemoryWorkOrderRepository workOrderRepository,
                InMemoryCatalogRepository catalogRepository) {
            return new InMemoryDowntimeRepository(workOrderRepository, catalogRepository);
        }

        @Bean
        @Primary
        InMemoryPermitRepository inMemoryPermitRepository(InMemoryWorkOrderRepository workOrderRepository,
                                                          InMemoryCatalogRepository catalogRepository) {
            return new InMemoryPermitRepository(workOrderRepository, catalogRepository);
        }

        @Bean
        @Primary
        RecordingAuditRecorder recordingAuditRecorder() {
            return new RecordingAuditRecorder();
        }

        @Bean
        @Primary
        InMemoryIdempotencyStore inMemoryIdempotencyStore() {
            return new InMemoryIdempotencyStore();
        }

        @Bean
        @Primary
        TestTransactionRunner testTransactionRunner() {
            return new TestTransactionRunner();
        }
    }
}
