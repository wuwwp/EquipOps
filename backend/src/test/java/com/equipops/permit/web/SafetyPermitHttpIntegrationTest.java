package com.equipops.permit.web;

import static com.equipops.testsupport.TestValues.jsonWithInvalidUtf8Byte;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.equipops.shared.audit.AuditEntry;
import com.equipops.shared.canonical.HashService;
import com.equipops.shared.idempotency.IdempotencyRecord;
import com.equipops.shared.security.Role;
import com.equipops.testsupport.InMemoryHttpTestSupport;
import com.equipops.testsupport.QueryIntegrationTestConfig;
import com.equipops.workorder.WorkOrderRepository.WorkOrderRecord;
import com.equipops.testsupport.JsonAssertions;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                        + "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration,"
                        + "com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration",
                "JWT_SECRET=test-permit-jwt-secret-at-least-32-bytes-long"
        })
@Import(QueryIntegrationTestConfig.class)
class SafetyPermitHttpIntegrationTest extends InMemoryHttpTestSupport {

    private static final long EQUIPMENT_A = 100L;
    private static final long EQUIPMENT_C = 200L;
    private static final long EQUIPMENT_B = 300L;
    private static final long EQUIPMENT_OTHER_WORKSHOP = 400L;
    private static final List<String> FULL_BLOCKING = List.of(
            "loto", "energy_isolation", "technician_qualified",
            "work_instruction_approved", "key_equipment_permit");
    private static final List<String> FULL_APPROVAL = List.of(
            "shutdown_window", "emergency_work_escalation");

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
    void setUpFixtures() {
        operatorId = addUser("operator1", "演示操作工", Role.OPERATOR, "workshop_1");
        otherOperatorId = addUser("operator2", "二车间操作工", Role.OPERATOR, "workshop_2");
        technicianId = addUser("technician1", "演示维修工", Role.TECHNICIAN, "workshop_1");
        otherTechnicianId = addUser("technician2", "另一维修工", Role.TECHNICIAN, "workshop_1");
        supervisorId = addUser("supervisor1", "演示维修主管", Role.SUPERVISOR, null);
        storekeeperId = addUser("storekeeper1", "演示备件员", Role.STOREKEEPER, null);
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
        catalogRepository.addFaultType(
                faultType("overheat", "排气温度高", "urgent", "E057", "高温", "排气温度高"), true);
        catalogRepository.addFaultType(
                faultType("noise", "异常噪声", "medium", "E034", "异响", "噪声"), true);
    }

    @Test
    void fullPermitLifecycleVersionsProjectionsAuditAndIdempotency() throws Exception {
        long workOrderId = prepareAcceptedOrder(EQUIPMENT_A, "overheat", "设备高温",
                operatorToken, technicianId, technicianToken);
        String listPath = permitsPath(workOrderId);
        String confirmPath = confirmPath(workOrderId);
        String reviewPath = reviewPath(workOrderId);

        HttpResponse<String> initialSupervisor = get(listPath, supervisorToken);
        assertThat(initialSupervisor.statusCode()).isEqualTo(200);
        Map<String, Object> initialSupervisorBody = json(initialSupervisor);
        assertThat(initialSupervisorBody.keySet()).containsExactlyInAnyOrder("latest_version", "permits");
        assertThat(intValue(initialSupervisorBody, "latest_version")).isZero();
        assertThat((List<?>) initialSupervisorBody.get("permits")).isEmpty();

        HttpResponse<String> initialOperator = get(listPath, operatorToken);
        assertThat(initialOperator.statusCode()).isEqualTo(200);
        Map<String, Object> initialOperatorBody = json(initialOperator);
        assertThat(initialOperatorBody.keySet()).containsExactlyInAnyOrder("latest_version", "current");
        assertThat(intValue(initialOperatorBody, "latest_version")).isZero();
        assertThat(initialOperatorBody).containsEntry("current", null);

        HttpResponse<String> initialTechnician = get(listPath, technicianToken);
        assertThat(initialTechnician.statusCode()).isEqualTo(200);
        Map<String, Object> initialTechnicianBody = json(initialTechnician);
        assertThat(initialTechnicianBody.keySet()).containsExactlyInAnyOrder("latest_version", "permits");
        assertThat(intValue(initialTechnicianBody, "latest_version")).isZero();
        assertThat((List<?>) initialTechnicianBody.get("permits")).isEmpty();

        String firstBody = fullConfirmBody(0, fullSatisfiedChecks());
        HttpResponse<String> unauthorizedConfirm = postJson(
                confirmPath, firstBody, null, "confirm-unauth-0001", Map.of());
        assertThat(unauthorizedConfirm.statusCode()).isEqualTo(401);
        for (String nonTechnician : List.of(operatorToken, supervisorToken, storekeeperToken)) {
            HttpResponse<String> forbidden = postJson(
                    confirmPath, firstBody, nonTechnician, "confirm-forbid-0001", Map.of());
            assertError(forbidden, 403, "FORBIDDEN");
        }
        assertError(postJson(confirmPath, firstBody, otherTechnicianToken, "confirm-other-0001", Map.of()),
                404, "NOT_FOUND");
        assertError(postJson(confirmPath, firstBody, technicianToken, null, Map.of()),
                400, "IDEMPOTENCY_KEY_REQUIRED");
        assertThat(permitRepository.allPermits()).isEmpty();

        HttpResponse<String> confirmed = postJson(confirmPath, firstBody, technicianToken,
                "confirm-key-0001", Map.of("X-Trace-Id", "trace-confirm-0001"));
        assertThat(confirmed.statusCode()).isEqualTo(200);
        assertThat(confirmed.headers().firstValue("Idempotent-Replay")).isEmpty();
        Map<String, Object> confirmedBody = json(confirmed);
        assertThat(confirmedBody.keySet()).containsExactlyInAnyOrder(
                "work_order_id", "order_no", "status", "permit");
        JsonAssertions.assertFields(confirmedBody,
                "work_order_id", workOrderId, "order_no", "WO-20261217-0001", "status", "accepted");
        Map<String, Object> version1 = map(confirmedBody.get("permit"));
        assertThat(version1.keySet()).containsExactlyInAnyOrder(
                "id", "work_order_id", "version", "risk_level", "result",
                "evaluated_at", "created_by", "created_at", "valid_from", "valid_until", "checks");
        long permitId1 = longValue(version1, "id");
        JsonAssertions.assertFields(version1,
                "work_order_id", workOrderId, "version", 1,
                "risk_level", "full", "result", "APPROVAL_REQUIRED",
                "evaluated_at", "2026-12-17T01:00:00Z", "created_by", technicianId,
                "created_at", "2026-12-17T01:00:00Z");
        List<Map<String, Object>> version1Checks = mapList(version1.get("checks"));
        assertThat(version1Checks).hasSize(7);
        assertThat(version1Checks.stream().map(check -> (String) check.get("check_code")).toList())
                .containsExactly("loto", "energy_isolation", "technician_qualified",
                        "work_instruction_approved", "key_equipment_permit",
                        "shutdown_window", "emergency_work_escalation");
        for (String code : FULL_BLOCKING) {
            assertCheckFields(version1Checks, code,
                    "permit_id", permitId1, "check_type", "blocking",
                    "required", true, "status", "satisfied",
                    "evidence", code + "-证据", "submitted_by", technicianId,
                    "submitted_at", "2026-12-17T01:00:00Z",
                    "reviewed_by", null, "reviewed_at", null, "review_comment", null,
                    "created_at", "2026-12-17T01:00:00Z", "updated_at", "2026-12-17T01:00:00Z");
        }
        for (String code : FULL_APPROVAL) {
            assertCheckFields(version1Checks, code,
                    "check_type", "approval", "required", true, "status", "pending",
                    "evidence", null, "submitted_by", null, "submitted_at", null,
                    "reviewed_by", null, "reviewed_at", null, "review_comment", null);
        }

        List<AuditEntry> confirmedAudits = auditsWithAction("work_order.safety_confirmed");
        assertThat(confirmedAudits).hasSize(1);
        AuditEntry confirmAudit = confirmedAudits.getFirst();
        assertAuditIdentity(confirmAudit, technicianId, "technician", workOrderId, "trace-confirm-0001");
        assertThat(confirmAudit.before())
                .containsEntry("permit_version", 0)
                .containsEntry("permit_result", "HOLD");
        assertThat(confirmAudit.after())
                .containsEntry("permit_version", 1)
                .containsEntry("permit_result", "APPROVAL_REQUIRED")
                .containsEntry("risk_level", "full");
        assertThat(mapList(confirmAudit.after().get("checks"))).hasSize(5);
        assertThat(mapList(confirmAudit.after().get("checks")).stream()
                .map(item -> item.get("decision")).toList()).containsOnly("satisfied");
        assertThat(confirmAudit.ip()).isNotBlank();

        IdempotencyRecord confirmRecord = findRecordByEndpoint(
                "POST /api/work-orders/{id}/safety-confirmations");
        assertIdempotencyRecord(confirmRecord, technicianId, "confirm-key-0001",
                HashService.requestHash("POST", confirmPath, null, firstBody));

        String reorderedConfirm = "{\"checks\":"
                + jsonMapper.writeValueAsString(fullSatisfiedChecks()) + ",\"expected_version\":0}";
        HttpResponse<String> confirmReplay = postJson(confirmPath, reorderedConfirm, technicianToken,
                "confirm-key-0001", Map.of());
        assertReplay(confirmReplay, confirmedBody);
        assertThat(permitRepository.allPermits()).hasSize(1);
        assertThat(auditsWithAction("work_order.safety_confirmed")).hasSize(1);

        assertError(postJson(confirmPath, fullConfirmBody(0, fullFailedChecks("loto")),
                technicianToken, "confirm-key-0001", Map.of()),
                409, "IDEMPOTENCY_KEY_CONFLICT");
        HttpResponse<String> confirmInvalidUtf8 = postBytes(confirmPath,
                jsonWithInvalidUtf8Byte("{\"expected_version\":0,\"checks\":[{\"check_code\":\"loto\","
                        + "\"satisfied\":true,\"evidence\":\"", "\"}]}"),
                technicianToken, "confirm-key-0001", Map.of());
        assertError(confirmInvalidUtf8, 400, "VALIDATION_ERROR");
        HttpResponse<String> confirmTypeError = postJson(confirmPath, "{}", technicianToken,
                "confirm-key-0001", Map.of());
        assertError(confirmTypeError, 400, "VALIDATION_ERROR");
        assertThat(permitRepository.allPermits()).hasSize(1);
        assertThat(auditsWithAction("work_order.safety_confirmed")).hasSize(1);

        HttpResponse<String> staleConfirm = postJson(confirmPath, firstBody, technicianToken,
                "confirm-key-0002", Map.of());
        assertError(staleConfirm, 409, "PERMIT_VERSION_CONFLICT");
        assertThat(permitRepository.allPermits()).hasSize(1);
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> record.idempotencyKey().equals("confirm-key-0002"));

        String reviewBody = reviewBody(1, List.of(
                decision("shutdown_window", "approve", "同意停机窗口"),
                decision("emergency_work_escalation", "approve", null)));
        HttpResponse<String> unauthorizedReview = postJson(
                reviewPath, reviewBody, null, "review-unauth-0001", Map.of());
        assertThat(unauthorizedReview.statusCode()).isEqualTo(401);
        for (String nonSupervisor : List.of(operatorToken, technicianToken, storekeeperToken)) {
            HttpResponse<String> forbidden = postJson(
                    reviewPath, reviewBody, nonSupervisor, "review-forbid-0001", Map.of());
            assertError(forbidden, 403, "FORBIDDEN");
        }
        assertError(postJson(reviewPath, reviewBody, supervisorToken, null, Map.of()),
                400, "IDEMPOTENCY_KEY_REQUIRED");

        HttpResponse<String> reviewed = postJson(reviewPath, reviewBody, supervisorToken,
                "review-key-0001", Map.of("X-Trace-Id", "trace-review-0001"));
        assertThat(reviewed.statusCode()).isEqualTo(200);
        Map<String, Object> reviewedBody = json(reviewed);
        assertThat(reviewedBody.keySet()).containsExactlyInAnyOrder(
                "work_order_id", "order_no", "status", "permit");
        Map<String, Object> version2 = map(reviewedBody.get("permit"));
        long permitId2 = longValue(version2, "id");
        assertThat(permitId2).isGreaterThan(permitId1);
        JsonAssertions.assertFields(version2,
                "version", 2, "risk_level", "full",
                "result", "RELEASE", "created_by", supervisorId,
                "evaluated_at", "2026-12-17T01:00:00Z");
        List<Map<String, Object>> version2Checks = mapList(version2.get("checks"));
        assertThat(version2Checks).hasSize(7);
        for (String code : FULL_BLOCKING) {
            assertCheckFields(version2Checks, code,
                    "status", "satisfied", "evidence", code + "-证据",
                    "submitted_by", technicianId, "submitted_at", "2026-12-17T01:00:00Z",
                    "reviewed_by", null);
        }
        assertCheckFields(version2Checks, "shutdown_window",
                "status", "approved", "reviewed_by", supervisorId,
                "reviewed_at", "2026-12-17T01:00:00Z", "review_comment", "同意停机窗口");
        Map<String, Object> emergencyDecision = checkByCode(version2Checks, "emergency_work_escalation");
        assertThat(emergencyDecision.get("status")).isEqualTo("approved");
        assertThat(emergencyDecision.get("reviewed_by"))
                .isEqualTo(supervisorId == 0 ? null : (int) supervisorId);
        JsonAssertions.assertFields(emergencyDecision,
                "reviewed_at", "2026-12-17T01:00:00Z", "review_comment", null);

        List<AuditEntry> reviewedAudits = auditsWithAction("work_order.safety_reviewed");
        assertThat(reviewedAudits).hasSize(1);
        AuditEntry reviewAudit = reviewedAudits.getFirst();
        assertAuditIdentity(reviewAudit, supervisorId, "supervisor", workOrderId, "trace-review-0001");
        assertThat(reviewAudit.before())
                .containsEntry("permit_version", 1)
                .containsEntry("permit_result", "APPROVAL_REQUIRED");
        assertThat(reviewAudit.after())
                .containsEntry("permit_version", 2)
                .containsEntry("permit_result", "RELEASE")
                .containsEntry("review_comment", "同意停机窗口");
        assertThat(reviewAudit.after()).doesNotContainKey("truncated_fields");
        assertThat(mapList(reviewAudit.after().get("decisions"))).containsExactly(
                Map.of("check_code", "shutdown_window", "decision", "approved"),
                Map.of("check_code", "emergency_work_escalation", "decision", "approved"));

        IdempotencyRecord reviewRecord = findRecordByEndpoint(
                "POST /api/work-orders/{id}/safety-permits/review");
        assertIdempotencyRecord(reviewRecord, supervisorId, "review-key-0001",
                HashService.requestHash("POST", reviewPath, null, reviewBody));

        HttpResponse<String> reviewReplay = postJson(reviewPath, reviewBody, supervisorToken,
                "review-key-0001", Map.of());
        assertReplay(reviewReplay, reviewedBody);
        assertThat(permitRepository.allPermits()).hasSize(2);
        assertThat(auditsWithAction("work_order.safety_reviewed")).hasSize(1);

        assertError(postJson(reviewPath,
                reviewBody(1, List.of(decision("shutdown_window", "reject", "不同意"))),
                supervisorToken, "review-key-0001", Map.of()),
                409, "IDEMPOTENCY_KEY_CONFLICT");
        HttpResponse<String> reviewInvalidUtf8 = postBytes(reviewPath,
                jsonWithInvalidUtf8Byte("{\"expected_version\":1,\"decisions\":[{\"check_code\":\"shutdown_window\","
                        + "\"decision\":\"approve\",\"comment\":\"", "\"}]}"),
                supervisorToken, "review-key-0001", Map.of());
        assertError(reviewInvalidUtf8, 400, "VALIDATION_ERROR");
        HttpResponse<String> reviewTypeError = postJson(reviewPath, "{}", supervisorToken,
                "review-key-0001", Map.of());
        assertError(reviewTypeError, 400, "VALIDATION_ERROR");
        assertThat(permitRepository.allPermits()).hasSize(2);
        assertThat(auditsWithAction("work_order.safety_reviewed")).hasSize(1);

        List<Map<String, Object>> resubmitChecks = fullSatisfiedChecks();
        resubmitChecks.set(0, check("loto", true, "重新确认-loto"));
        HttpResponse<String> resubmitted = postJson(confirmPath,
                fullConfirmBody(2, resubmitChecks), technicianToken, "confirm-key-0003", Map.of());
        assertThat(resubmitted.statusCode()).isEqualTo(200);
        Map<String, Object> version3 = map(json(resubmitted).get("permit"));
        JsonAssertions.assertFields(version3, "version", 3, "result", "APPROVAL_REQUIRED");
        List<Map<String, Object>> version3Checks = mapList(version3.get("checks"));
        assertThat(checkByCode(version3Checks, "loto").get("evidence")).isEqualTo("重新确认-loto");
        for (String code : FULL_APPROVAL) {
            assertCheckFields(version3Checks, code,
                    "status", "pending", "reviewed_by", null, "reviewed_at", null,
                    "review_comment", null, "submitted_by", null, "submitted_at", null);
        }
        AuditEntry thirdConfirmAudit = auditsWithAction("work_order.safety_confirmed").getLast();
        assertThat(thirdConfirmAudit.before())
                .containsEntry("permit_version", 2)
                .containsEntry("permit_result", "RELEASE");
        assertThat(thirdConfirmAudit.after())
                .containsEntry("permit_version", 3)
                .containsEntry("permit_result", "APPROVAL_REQUIRED");

        HttpResponse<String> operatorAfter = get(listPath, operatorToken);
        assertThat(operatorAfter.statusCode()).isEqualTo(200);
        Map<String, Object> operatorAfterBody = json(operatorAfter);
        assertThat(operatorAfterBody.keySet()).containsExactlyInAnyOrder("latest_version", "current");
        assertThat(intValue(operatorAfterBody, "latest_version")).isEqualTo(3);
        assertThat(map(operatorAfterBody.get("current")).keySet())
                .containsExactlyInAnyOrder("version", "result", "evaluated_at");
        JsonAssertions.assertFields(map(operatorAfterBody.get("current")),
                "version", 3, "result", "APPROVAL_REQUIRED");

        HttpResponse<String> technicianHistory = get(listPath, technicianToken);
        Map<String, Object> technicianHistoryBody = json(technicianHistory);
        assertThat(intValue(technicianHistoryBody, "latest_version")).isEqualTo(3);
        List<Map<String, Object>> technicianPermits = mapList(technicianHistoryBody.get("permits"));
        assertThat(technicianPermits).hasSize(3);
        assertThat(technicianPermits.stream().map(p -> JsonAssertions.intValue(p, "version")).toList())
                .containsExactly(1, 2, 3);
        for (Map<String, Object> permit : technicianPermits) {
            for (Map<String, Object> check : mapList(permit.get("checks"))) {
                assertThat(check).doesNotContainKey("review_comment");
            }
        }

        HttpResponse<String> supervisorHistory = get(listPath, supervisorToken);
        Map<String, Object> supervisorHistoryBody = json(supervisorHistory);
        assertThat(intValue(supervisorHistoryBody, "latest_version")).isEqualTo(3);
        List<Map<String, Object>> supervisorPermits = mapList(supervisorHistoryBody.get("permits"));
        assertThat(supervisorPermits).hasSize(3);
        Map<String, Object> historyVersion2 = supervisorPermits.get(1);
        assertThat(checkByCode(mapList(historyVersion2.get("checks")), "shutdown_window").get("review_comment"))
                .isEqualTo("同意停机窗口");
        Map<String, Object> historyVersion3 = supervisorPermits.get(2);
        assertThat(intValue(historyVersion3, "version")).isEqualTo(3);
        assertThat(historyVersion3.get("created_by")).isEqualTo((int) technicianId);
    }

    @Test
    void holdPartialApprovalAndRejectResetFlows() throws Exception {
        long workOrderId = prepareAcceptedOrder(EQUIPMENT_A, "overheat", "设备高温",
                operatorToken, technicianId, technicianToken);
        String confirmPath = confirmPath(workOrderId);
        String reviewPath = reviewPath(workOrderId);

        HttpResponse<String> hold = postJson(confirmPath,
                fullConfirmBody(0, fullFailedChecks("loto")), technicianToken, "hold-key-0001", Map.of());
        assertThat(hold.statusCode()).isEqualTo(200);
        Map<String, Object> holdPermit = map(json(hold).get("permit"));
        assertThat(holdPermit.get("result")).isEqualTo("HOLD");
        List<Map<String, Object>> holdChecks = mapList(holdPermit.get("checks"));
        assertCheckFields(holdChecks, "loto", "status", "failed", "evidence", "loto-证据");
        assertCheckFields(holdChecks, "energy_isolation", "status", "satisfied");

        HttpResponse<String> recovered = postJson(confirmPath,
                fullConfirmBody(1, fullSatisfiedChecks()), technicianToken, "hold-key-0002", Map.of());
        assertThat(recovered.statusCode()).isEqualTo(200);
        Map<String, Object> version2 = map(json(recovered).get("permit"));
        JsonAssertions.assertFields(version2, "version", 2, "result", "APPROVAL_REQUIRED");

        HttpResponse<String> partialReview = postJson(reviewPath,
                reviewBody(2, List.of(decision("shutdown_window", "approve", "同意"))),
                supervisorToken, "hold-key-0003", Map.of());
        assertThat(partialReview.statusCode()).isEqualTo(200);
        Map<String, Object> version3 = map(json(partialReview).get("permit"));
        JsonAssertions.assertFields(version3, "version", 3, "result", "APPROVAL_REQUIRED");
        assertCheckFields(mapList(version3.get("checks")), "shutdown_window", "status", "approved");
        assertCheckFields(mapList(version3.get("checks")), "emergency_work_escalation", "status", "pending");

        HttpResponse<String> release = postJson(reviewPath,
                reviewBody(3, List.of(decision("emergency_work_escalation", "approve", null))),
                supervisorToken, "hold-key-0004", Map.of());
        assertThat(release.statusCode()).isEqualTo(200);
        Map<String, Object> version4 = map(json(release).get("permit"));
        JsonAssertions.assertFields(version4, "version", 4, "result", "RELEASE");

        long returnedOrderId = seedOrder(700L, EQUIPMENT_B, "noise", "returned", technicianId, operatorId);
        String returnedConfirmPath = confirmPath(returnedOrderId);
        String returnedReviewPath = reviewPath(returnedOrderId);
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
        List<Map<String, Object>> rejectedChecks = mapList(rejectedPermit.get("checks"));
        assertCheckFields(rejectedChecks, "shutdown_window",
                "status", "rejected", "review_comment", "缺少加班审批");
        assertCheckFields(rejectedChecks, "emergency_work_escalation", "status", "approved");
        AuditEntry rejectAudit = auditsWithAction("work_order.safety_reviewed").getLast();
        assertThat(rejectAudit.after())
                .containsEntry("permit_result", "APPROVAL_REQUIRED")
                .containsEntry("review_comment", "缺少加班审批");
        assertThat(mapList(rejectAudit.after().get("decisions"))).containsExactly(
                Map.of("check_code", "shutdown_window", "decision", "rejected"),
                Map.of("check_code", "emergency_work_escalation", "decision", "approved"));

        HttpResponse<String> resetConfirm = postJson(returnedConfirmPath,
                fullConfirmBody(2, fullSatisfiedChecks()), technicianToken, "returned-key-0003", Map.of());
        assertThat(resetConfirm.statusCode()).isEqualTo(200);
        Map<String, Object> resetPermit = map(json(resetConfirm).get("permit"));
        JsonAssertions.assertFields(resetPermit, "version", 3, "result", "APPROVAL_REQUIRED");
        for (String code : FULL_APPROVAL) {
            assertCheckFields(mapList(resetPermit.get("checks")), code,
                    "status", "pending", "reviewed_by", null,
                    "reviewed_at", null, "review_comment", null);
        }
    }

    @Test
    void cClassSimplifiedChecksRejectFullChecksAndCClassReview() throws Exception {
        long workOrderId = prepareAcceptedOrder(EQUIPMENT_C, "overheat", "C 类高温",
                operatorToken, technicianId, technicianToken);
        String confirmPath = confirmPath(workOrderId);
        String reviewPath = reviewPath(workOrderId);
        String listPath = permitsPath(workOrderId);

        HttpResponse<String> fullOnC = postJson(confirmPath,
                fullConfirmBody(0, fullSatisfiedChecks()), technicianToken, "c-key-0001", Map.of());
        assertError(fullOnC, 400, "VALIDATION_ERROR");

        String cBody = cConfirmBody(0, true, "已挂牌");
        HttpResponse<String> created = postJson(confirmPath, cBody, technicianToken, "c-key-0002", Map.of());
        assertThat(created.statusCode()).isEqualTo(200);
        Map<String, Object> version1 = map(json(created).get("permit"));
        JsonAssertions.assertFields(version1, "version", 1, "risk_level", "simplified", "result", "RELEASE");
        List<Map<String, Object>> checks = mapList(version1.get("checks"));
        assertThat(checks).hasSize(1);
        assertThat(checks.getFirst().keySet()).containsExactlyInAnyOrder(
                "id", "permit_id", "check_code", "check_type", "required", "status",
                "evidence", "submitted_by", "submitted_at", "reviewed_by", "reviewed_at",
                "review_comment", "created_at", "updated_at");
        JsonAssertions.assertFields(checks.getFirst(),
                "check_code", "loto", "check_type", "blocking",
                "status", "satisfied", "evidence", "已挂牌");

        HttpResponse<String> cReview = postJson(reviewPath,
                reviewBody(1, List.of(decision("shutdown_window", "approve", null))),
                supervisorToken, "c-key-0003", Map.of());
        assertError(cReview, 409, "INVALID_TRANSITION");
        assertThat(permitRepository.allPermits()).hasSize(1);
        assertThat(auditsWithAction("work_order.safety_reviewed")).isEmpty();

        HttpResponse<String> hold = postJson(confirmPath, cConfirmBody(1, false, "未挂牌"),
                technicianToken, "c-key-0004", Map.of());
        assertThat(hold.statusCode()).isEqualTo(200);
        Map<String, Object> version2 = map(json(hold).get("permit"));
        assertThat(version2.get("result")).isEqualTo("HOLD");
        assertThat(mapList(version2.get("checks")).getFirst().get("status")).isEqualTo("failed");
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

        HttpResponse<String> operatorView = get(listPath, operatorToken);
        assertThat(operatorView.statusCode()).isEqualTo(200);
        assertThat(intValue(json(operatorView), "latest_version")).isEqualTo(3);
        assertThat(map(json(operatorView).get("current")).get("result")).isEqualTo("RELEASE");
    }

    @Test
    void requestValidationStateRulesPermissionsAndFailureRetry() throws Exception {
        long workOrderId = prepareAcceptedOrder(EQUIPMENT_A, "overheat", "设备高温",
                operatorToken, technicianId, technicianToken);
        String confirmPath = confirmPath(workOrderId);
        String reviewPath = reviewPath(workOrderId);
        String listPath = permitsPath(workOrderId);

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
        assertAllInvalid(confirmPath, invalidConfirmBodies, technicianToken, "validate-confirm-0001");
        HttpResponse<String> missingConfirmBody = postJson(confirmPath, null, technicianToken,
                "validate-confirm-0002", Map.of());
        assertError(missingConfirmBody, 400, "VALIDATION_ERROR");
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
        assertError(failedConfirm, 409, "PERMIT_VERSION_CONFLICT");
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
        assertAllInvalid(reviewPath, invalidReviewBodies, supervisorToken, "validate-review-0001");
        HttpResponse<String> reviewStale = postJson(reviewPath,
                reviewBody(0, List.of(decision("shutdown_window", "approve", null))),
                supervisorToken, "validate-review-0002", Map.of());
        assertError(reviewStale, 409, "PERMIT_VERSION_CONFLICT");

        long noPermitOrderId = prepareAcceptedOrder(EQUIPMENT_B, "noise", "异响",
                operatorToken, technicianId, technicianToken);
        HttpResponse<String> reviewNoPermit = postJson(reviewPath(noPermitOrderId),
                reviewBody(0, List.of(decision("shutdown_window", "approve", null))),
                supervisorToken, "validate-review-0003", Map.of());
        assertError(reviewNoPermit, 409, "PERMIT_VERSION_CONFLICT");

        long assignedOrderId = prepareAssignedOrder(EQUIPMENT_B, "overheat", "已派单未接单",
                operatorToken, technicianId);
        HttpResponse<String> confirmWrongState = postJson(confirmPath(assignedOrderId),
                fullConfirmBody(0, fullSatisfiedChecks()), technicianToken, "validate-state-0001", Map.of());
        assertError(confirmWrongState, 409, "INVALID_TRANSITION");
        HttpResponse<String> reviewWrongState = postJson(reviewPath(assignedOrderId),
                reviewBody(1, List.of(decision("shutdown_window", "approve", null))),
                supervisorToken, "validate-state-0002", Map.of());
        assertError(reviewWrongState, 409, "INVALID_TRANSITION");
        List<AuditEntry> rejectedAudits = auditsWithAction("work_order.transition_rejected");
        assertThat(rejectedAudits).hasSize(2);
        assertThat(rejectedAudits.get(0).before()).containsEntry("status", "assigned");
        assertThat(rejectedAudits.get(0).after())
                .containsEntry("attempted_action", "safety_confirm")
                .containsEntry("expected_from", "accepted/returned/paused/in_progress")
                .containsEntry("error_code", "INVALID_TRANSITION");
        assertThat(rejectedAudits.get(1).after())
                .containsEntry("attempted_action", "safety_review");

        long inProgressOrderId = seedOrder(710L, EQUIPMENT_A, "overheat", "in_progress",
                technicianId, operatorId);
        HttpResponse<String> inProgressConfirm = postJson(confirmPath(inProgressOrderId),
                fullConfirmBody(0, fullSatisfiedChecks()), technicianToken, "validate-state-0003", Map.of());
        assertThat(inProgressConfirm.statusCode()).isEqualTo(200);
        assertThat(json(inProgressConfirm).get("status")).isEqualTo("in_progress");
        assertThat(map(json(inProgressConfirm).get("permit")).get("version")).isEqualTo(1);

        assertError(get(listPath, storekeeperToken), 403, "FORBIDDEN");
        HttpResponse<String> unauth = get(listPath, null);
        assertThat(unauth.statusCode()).isEqualTo(401);
        assertError(get(listPath, otherOperatorToken), 404, "NOT_FOUND");
        HttpResponse<String> otherTechnician = get(listPath, otherTechnicianToken);
        assertThat(otherTechnician.statusCode()).isEqualTo(404);
        HttpResponse<String> missingListOrder = get("/api/work-orders/99999/safety-permits", supervisorToken);
        assertThat(missingListOrder.statusCode()).isEqualTo(404);
        HttpResponse<String> zeroListOrder = get("/api/work-orders/0/safety-permits", supervisorToken);
        assertThat(zeroListOrder.statusCode()).isEqualTo(400);

        long technicianReportedId = createManualOrder(
                EQUIPMENT_OTHER_WORKSHOP, "noise", "维修工代报", technicianToken);
        HttpResponse<String> dispatch = postJson("/api/work-orders/" + technicianReportedId + "/dispatch",
                "{\"technician_id\":" + otherTechnicianId + "}", supervisorToken, "scope-dispatch-0001", Map.of());
        assertThat(dispatch.statusCode()).isEqualTo(200);
        HttpResponse<String> technicianReportedList = get(
                permitsPath(technicianReportedId), technicianToken);
        assertThat(technicianReportedList.statusCode()).isEqualTo(200);
        assertThat(technicianReportedList.body()).contains("\"latest_version\":0");
        HttpResponse<String> technicianReportedConfirm = postJson(confirmPath(technicianReportedId),
                fullConfirmBody(0, fullSatisfiedChecks()), technicianToken, "scope-confirm-0001", Map.of());
        assertError(technicianReportedConfirm, 404, "NOT_FOUND");
    }

    @Test
    void blockingSetCompletenessAndDecidedItemPrecheckRejectBeforeClaimAndKeepReplay()
            throws Exception {
        long workOrderId = prepareAcceptedOrder(EQUIPMENT_A, "overheat", "完整集合预检",
                operatorToken, technicianId, technicianToken);
        String confirmPath = confirmPath(workOrderId);
        String reviewPath = reviewPath(workOrderId);

        List<String> incompleteA = List.of(
                fullConfirmBody(0, withoutCode("loto")),
                fullConfirmBody(0, List.of(
                        check("loto", true, "e"), check("energy_isolation", true, "e"))),
                fullConfirmBody(0, List.of(
                        check("loto", true, "e"), check("energy_isolation", true, "e"),
                        check("technician_qualified", true, "e"))));
        int claimsBeforeInvalid = idempotencyStore.claimCalls();
        assertInvalidFreshBodies(confirmPath, incompleteA, technicianToken, "incomplete-a-fresh-");
        assertThat(idempotencyStore.claimCalls()).isEqualTo(claimsBeforeInvalid);
        assertThat(permitRepository.allPermits()).isEmpty();
        assertThat(auditsWithAction("work_order.safety_confirmed")).isEmpty();

        long cOrderId = prepareAcceptedOrder(EQUIPMENT_C, "overheat", "C 类集合预检",
                operatorToken, technicianId, technicianToken);
        String cConfirmPath = confirmPath(cOrderId);
        List<String> incompleteC = List.of(
                fullConfirmBody(0, fullSatisfiedChecks()),
                fullConfirmBody(0, List.of(
                        check("loto", true, "e"), check("energy_isolation", true, "e"))),
                fullConfirmBody(0, List.of(check("energy_isolation", true, "e"))));
        int claimsBeforeCInvalid = idempotencyStore.claimCalls();
        assertInvalidFreshBodies(cConfirmPath, incompleteC, technicianToken, "incomplete-c-fresh-");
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
        assertInvalidFreshAndReused(confirmPath, incompleteA, technicianToken,
                "incomplete-a-after-", confirmKey);
        assertThat(idempotencyStore.claimCalls()).isEqualTo(claimsAfterSuccess);
        assertThat(findRecord(confirmKey)).isEqualTo(completedConfirm);
        assertThat(permitRepository.allPermits()).hasSize(permitsAfterConfirm);
        assertThat(auditsWithAction("work_order.safety_confirmed")).hasSize(confirmAuditsAfter);

        HttpResponse<String> replayConfirm = postJson(confirmPath, confirmBody, technicianToken,
                confirmKey, Map.of());
        assertReplay(replayConfirm, json(confirmed));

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
        assertError(postJson(reviewPath, duplicateApprovedBody, supervisorToken,
                "decided-approved-fresh", Map.of()), 400, "VALIDATION_ERROR");
        assertError(postJson(reviewPath, duplicateApprovedBody, supervisorToken,
                reviewKey, Map.of()), 400, "VALIDATION_ERROR");
        assertThat(idempotencyStore.claimCalls()).isEqualTo(claimsBeforeDecided);
        assertThat(permitRepository.allPermits()).hasSize(permitsAfterReview);
        assertThat(auditsWithAction("work_order.safety_reviewed")).hasSize(reviewAuditsAfter);
        assertThat(findRecord(reviewKey)).isEqualTo(completedReview);

        HttpResponse<String> replayReview = postJson(reviewPath, originalReviewBody, supervisorToken,
                reviewKey, Map.of());
        assertReplay(replayReview, json(reviewed));

        long rejectedOrderId = prepareAcceptedOrder(EQUIPMENT_B, "noise", "已拒绝项预检",
                operatorToken, technicianId, technicianToken);
        String rejectedConfirmPath = confirmPath(rejectedOrderId);
        String rejectedReviewPath = reviewPath(rejectedOrderId);
        assertThat(postJson(rejectedConfirmPath, fullConfirmBody(0, fullSatisfiedChecks()),
                technicianToken, "precheck-rejected-confirm", Map.of()).statusCode()).isEqualTo(200);
        assertThat(postJson(rejectedReviewPath, reviewBody(1, List.of(
                        decision("shutdown_window", "reject", "缺少审批"))),
                supervisorToken, "precheck-rejected-review", Map.of()).statusCode()).isEqualTo(200);
        int claimsBeforeRejected = idempotencyStore.claimCalls();
        HttpResponse<String> duplicateRejected = postJson(rejectedReviewPath,
                reviewBody(2, List.of(decision("shutdown_window", "reject", "再次拒绝"))),
                supervisorToken, "decided-rejected-fresh", Map.of());
        assertError(duplicateRejected, 400, "VALIDATION_ERROR");
        assertThat(idempotencyStore.claimCalls()).isEqualTo(claimsBeforeRejected);
    }

    @Test
    void confirmationPrecheckDoesNotLeakOutOfScopeOrMissingWorkOrdersAndKeepsOwnReplay()
            throws Exception {
        long ownOrderId = prepareAcceptedOrder(EQUIPMENT_A, "overheat", "本人 A 类",
                operatorToken, technicianId, technicianToken);
        String ownPath = confirmPath(ownOrderId);

        String lotoOnlyBody = fullConfirmBody(0, List.of(check("loto", true, "e")));
        int claimsBeforeOwnInvalid = idempotencyStore.claimCalls();
        HttpResponse ownInvalid = postJson(ownPath, lotoOnlyBody, technicianToken,
                "scope-own-invalid-0001", Map.of());
        assertError(ownInvalid, 400, "VALIDATION_ERROR");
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
                confirmPath(otherA),
                confirmPath(otherB),
                confirmPath(otherC));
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
        assertReplay(replay, json(ownSuccess));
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
        String cConfirmPath = confirmPath(cOrderId);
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
        assertInvalidFreshAndReused(cConfirmPath, invalidC, technicianToken,
                "c-invalid-fresh-", cKey);
        assertThat(idempotencyStore.claimCalls()).isEqualTo(claimsBeforeCInvalid);
        assertThat(findRecord(cKey)).isEqualTo(completedC);
        assertThat(permitRepository.allPermits()).hasSize(permitsAfterC);
        assertThat(auditsWithAction("work_order.safety_confirmed")).hasSize(auditsAfterC);
        HttpResponse replayC = postJson(cConfirmPath, cBody, technicianToken, cKey, Map.of());
        assertReplay(replayC, json(created));

        long rejectedOrderId = prepareAcceptedOrder(EQUIPMENT_B, "noise", "已拒绝重复审批成功键",
                operatorToken, technicianId, technicianToken);
        String rejectedConfirmPath = confirmPath(rejectedOrderId);
        String rejectedReviewPath = reviewPath(rejectedOrderId);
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
        assertError(postJson(rejectedReviewPath, duplicateRejectedBody, supervisorToken,
                "decided-rejected-fresh-0001", Map.of()), 400, "VALIDATION_ERROR");
        assertError(postJson(rejectedReviewPath, duplicateRejectedBody, supervisorToken,
                rejectedReviewKey, Map.of()), 400, "VALIDATION_ERROR");
        assertThat(idempotencyStore.claimCalls()).isEqualTo(claimsBeforeRejectedReuse);
        assertThat(findRecord(rejectedReviewKey)).isEqualTo(completedRejectedReview);
        assertThat(permitRepository.allPermits()).hasSize(permitsAfterRejectedReview);
        assertThat(permitRepository.findLatestPermit(rejectedOrderId).orElseThrow().version())
                .isEqualTo(2);
        assertThat(auditsWithAction("work_order.safety_reviewed")).hasSize(reviewAuditsAfter);
        HttpResponse replayRejectedReview = postJson(rejectedReviewPath, rejectedReviewBody,
                supervisorToken, rejectedReviewKey, Map.of());
        assertReplay(replayRejectedReview, json(rejectedReview));
    }

    @Test
    void longReviewCommentsAreTruncatedInAuditAfterButKeptVerbatimOnChecks() throws Exception {
        long workOrderId = prepareAcceptedOrder(EQUIPMENT_A, "overheat", "长审批意见",
                operatorToken, technicianId, technicianToken);
        String confirmPath = confirmPath(workOrderId);
        String reviewPath = reviewPath(workOrderId);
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
        List<Map<String, Object>> checks = mapList(map(json(reviewed).get("permit")).get("checks"));
        assertCheckFields(checks, "shutdown_window", "review_comment", firstComment);
        assertCheckFields(checks, "emergency_work_escalation", "review_comment", secondComment);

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
        String confirmPath = confirmPath(workOrderId);
        String reviewPath = reviewPath(workOrderId);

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
        assertInvalidFreshAndReused(confirmPath, invalidConfirmBodies, technicianToken,
                "static-confirm-fresh-", confirmKey);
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
        assertInvalidFreshAndReused(reviewPath, invalidReviewBodies, supervisorToken,
                "static-review-fresh-", reviewKey);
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

    @Test
    void permitValidityShiftBoundaryResubmitAndCrossShiftApprovalRules() throws Exception {
        Instant at1550 = Instant.parse("2026-12-17T07:50:00Z"); // 15:50 +08
        Instant at1559 = Instant.parse("2026-12-17T07:59:00Z"); // 15:59 +08
        Instant at1600 = Instant.parse("2026-12-17T08:00:00Z"); // 16:00 +08
        Instant nextMidnight = Instant.parse("2026-12-17T16:00:00Z"); // 00:00 +08 next day
        clock.setInstant(at1550);

        long inProgressOrderId = prepareAcceptedOrder(EQUIPMENT_C, "noise", "15:59 可开工",
                operatorToken, technicianId, technicianToken);
        long acceptedOrderId = prepareAcceptedOrder(EQUIPMENT_C, "overheat", "16:00 旧票拒绝",
                operatorToken, technicianId, technicianToken);
        long crossShiftOrderId = prepareAcceptedOrder(EQUIPMENT_A, "overheat", "跨班审批",
                operatorToken, technicianId, technicianToken);

        HttpResponse<String> inProgressRelease = postJson(confirmPath(inProgressOrderId),
                cConfirmBody(0, true, "已挂牌"), technicianToken, "validity-ip-confirm-0001", Map.of());
        assertThat(inProgressRelease.statusCode()).isEqualTo(200);
        Map<String, Object> inProgressPermit = map(json(inProgressRelease).get("permit"));
        assertThat(inProgressPermit.get("result")).isEqualTo("RELEASE");
        assertThat(inProgressPermit.get("valid_from")).isEqualTo(at1550.toString());
        assertThat(inProgressPermit.get("valid_until")).isEqualTo(at1600.toString());

        HttpResponse<String> acceptedRelease = postJson(confirmPath(acceptedOrderId),
                cConfirmBody(0, true, "已挂牌"), technicianToken, "validity-ac-confirm-0001", Map.of());
        assertThat(acceptedRelease.statusCode()).isEqualTo(200);
        assertThat(map(json(acceptedRelease).get("permit")).get("valid_until"))
                .isEqualTo(at1600.toString());

        HttpResponse<String> crossShiftConfirm = postJson(confirmPath(crossShiftOrderId),
                fullConfirmBody(0, fullSatisfiedChecks()), technicianToken,
                "validity-cross-confirm-0001", Map.of());
        assertThat(crossShiftConfirm.statusCode()).isEqualTo(200);
        assertThat(map(json(crossShiftConfirm).get("permit")).get("result"))
                .isEqualTo("APPROVAL_REQUIRED");

        clock.setInstant(at1559);
        HttpResponse<String> startedBeforeBoundary = postJson(
                "/api/work-orders/" + inProgressOrderId + "/start",
                "{\"expected_permit_version\":1}", technicianToken,
                "validity-ip-start-0001", Map.of());
        assertThat(startedBeforeBoundary.statusCode()).isEqualTo(200);
        assertThat(json(startedBeforeBoundary).get("status")).isEqualTo("in_progress");

        clock.setInstant(at1600);
        HttpResponse<String> expiredStart = postJson(
                "/api/work-orders/" + acceptedOrderId + "/start",
                "{\"expected_permit_version\":1}", technicianToken,
                "validity-ac-start-0001", Map.of());
        assertError(expiredStart, 409, "SAFETY_PERMIT_NOT_RELEASED");
        assertThat(workOrderRepository.findById(acceptedOrderId).orElseThrow().status())
                .isEqualTo("accepted");

        HttpResponse<String> crossShiftReview = postJson(reviewPath(crossShiftOrderId),
                reviewBody(1, List.of(
                        decision("shutdown_window", "approve", null),
                        decision("emergency_work_escalation", "approve", null))),
                supervisorToken, "validity-cross-review-0001", Map.of());
        assertError(crossShiftReview, 409, "INVALID_TRANSITION");
        assertThat(permitRepository.findLatestPermit(crossShiftOrderId).orElseThrow().version())
                .isEqualTo(1);
        assertThat(permitRepository.findLatestPermit(crossShiftOrderId).orElseThrow().result())
                .isEqualTo("APPROVAL_REQUIRED");

        // 16:00 在修跨班旧票失效后，允许保持 in_progress 原状态重新确认。
        HttpResponse<String> inProgressReconfirm = postJson(confirmPath(inProgressOrderId),
                cConfirmBody(1, true, "跨班重新挂牌"), technicianToken,
                "validity-ip-confirm-0002", Map.of());
        assertThat(inProgressReconfirm.statusCode()).isEqualTo(200);
        Map<String, Object> inProgressReconfirmBody = json(inProgressReconfirm);
        assertThat(inProgressReconfirmBody.get("status")).isEqualTo("in_progress");
        Map<String, Object> secondInProgressPermit = map(inProgressReconfirmBody.get("permit"));
        assertThat(intValue(secondInProgressPermit, "version")).isEqualTo(2);
        assertThat(secondInProgressPermit.get("result")).isEqualTo("RELEASE");
        assertThat(secondInProgressPermit.get("valid_from")).isEqualTo(at1600.toString());
        assertThat(secondInProgressPermit.get("valid_until")).isEqualTo(nextMidnight.toString());

        // 16:00 新放行有效到次日 00:00，可正常开工。
        HttpResponse<String> newShiftRelease = postJson(confirmPath(acceptedOrderId),
                cConfirmBody(1, true, "16 点重新挂牌"), technicianToken,
                "validity-ac-confirm-0002", Map.of());
        assertThat(newShiftRelease.statusCode()).isEqualTo(200);
        Map<String, Object> newShiftPermit = map(json(newShiftRelease).get("permit"));
        assertThat(intValue(newShiftPermit, "version")).isEqualTo(2);
        assertThat(newShiftPermit.get("valid_from")).isEqualTo(at1600.toString());
        assertThat(newShiftPermit.get("valid_until")).isEqualTo(nextMidnight.toString());
        HttpResponse<String> newShiftStart = postJson(
                "/api/work-orders/" + acceptedOrderId + "/start",
                "{\"expected_permit_version\":2}", technicianToken,
                "validity-ac-start-0002", Map.of());
        assertThat(newShiftStart.statusCode()).isEqualTo(200);

        // 跨班后需维修工重新确认，主管才能重新审批放行。
        HttpResponse<String> reconfirmed = postJson(confirmPath(crossShiftOrderId),
                fullConfirmBody(1, fullSatisfiedChecks()), technicianToken,
                "validity-cross-confirm-0002", Map.of());
        assertThat(reconfirmed.statusCode()).isEqualTo(200);
        assertThat(map(json(reconfirmed).get("permit")).get("result")).isEqualTo("APPROVAL_REQUIRED");
        HttpResponse<String> reviewedAfterReconfirm = postJson(reviewPath(crossShiftOrderId),
                reviewBody(2, List.of(
                        decision("shutdown_window", "approve", null),
                        decision("emergency_work_escalation", "approve", null))),
                supervisorToken, "validity-cross-review-0002", Map.of());
        assertThat(reviewedAfterReconfirm.statusCode()).isEqualTo(200);
        Map<String, Object> reapprovedPermit = map(json(reviewedAfterReconfirm).get("permit"));
        assertThat(intValue(reapprovedPermit, "version")).isEqualTo(3);
        assertThat(reapprovedPermit.get("result")).isEqualTo("RELEASE");
        assertThat(reapprovedPermit.get("valid_from")).isEqualTo(at1600.toString());
        assertThat(reapprovedPermit.get("valid_until")).isEqualTo(nextMidnight.toString());

        // 16:00 新票到次日 00:00 即拒绝，半开区间 [valid_from, valid_until)。
        catalogRepository.addEquipment(equipment(210L, "CP-01-009", "备用空压机", "C"));
        long midnightOrderId = prepareAcceptedOrder(210L, "noise", "到点拒绝",
                operatorToken, technicianId, technicianToken);
        HttpResponse<String> midnightRelease = postJson(confirmPath(midnightOrderId),
                cConfirmBody(0, true, "16 点放行"), technicianToken,
                "validity-midnight-confirm-0001", Map.of());
        assertThat(midnightRelease.statusCode()).isEqualTo(200);
        assertThat(map(json(midnightRelease).get("permit")).get("valid_until"))
                .isEqualTo(nextMidnight.toString());
        clock.setInstant(nextMidnight);
        String midnightTechnicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        HttpResponse<String> midnightStart = postJson(
                "/api/work-orders/" + midnightOrderId + "/start",
                "{\"expected_permit_version\":1}", midnightTechnicianToken,
                "validity-midnight-start-0001", Map.of());
        assertError(midnightStart, 409, "SAFETY_PERMIT_NOT_RELEASED");
        assertThat(workOrderRepository.findById(midnightOrderId).orElseThrow().status())
                .isEqualTo("accepted");
    }

    private static String permitsPath(long workOrderId) {
        return "/api/work-orders/" + workOrderId + "/safety-permits";
    }

    private static String confirmPath(long workOrderId) {
        return "/api/work-orders/" + workOrderId + "/safety-confirmations";
    }

    private static String reviewPath(long workOrderId) {
        return "/api/work-orders/" + workOrderId + "/safety-permits/review";
    }

    private void assertCheckFields(List<Map<String, Object>> checks, String code, Object... keyValues) {
        JsonAssertions.assertFields(checkByCode(checks, code), keyValues);
    }

    private void assertAuditIdentity(AuditEntry audit, long actorId, String actorRole,
                                     long objectId, String traceId) {
        assertThat(audit.actorId()).isEqualTo(actorId);
        assertThat(audit.actorRole()).isEqualTo(actorRole);
        assertThat(audit.objectType()).isEqualTo("work_order");
        assertThat(audit.objectId()).isEqualTo(objectId);
        assertThat(audit.traceId()).isEqualTo(traceId);
        assertThat(audit.createdAt()).isEqualTo(T0);
    }

    private void assertIdempotencyRecord(IdempotencyRecord record, long actorId, String key,
                                         String requestHash) {
        assertThat(record.actorId()).isEqualTo(actorId);
        assertThat(record.idempotencyKey()).isEqualTo(key);
        assertThat(record.responseStatus()).isEqualTo(200);
        assertThat(record.requestHash()).isEqualTo(requestHash);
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

    private void assertInvalidFreshBodies(String path, List<String> bodies, String bearerToken,
                                          String keyPrefix) throws Exception {
        int sequence = 0;
        for (String body : bodies) {
            HttpResponse<String> fresh = postJson(path, body, bearerToken,
                    keyPrefix + (++sequence), Map.of());
            assertThat(fresh.statusCode()).as(body).isEqualTo(400);
            assertThat(json(fresh).get("code")).as(body).isEqualTo("VALIDATION_ERROR");
        }
    }

    private void assertInvalidFreshAndReused(String path, List<String> bodies, String bearerToken,
                                             String keyPrefix, String reusedKey) throws Exception {
        int sequence = 0;
        for (String body : bodies) {
            HttpResponse<String> fresh = postJson(path, body, bearerToken,
                    keyPrefix + (++sequence), Map.of());
            assertThat(fresh.statusCode()).as(body).isEqualTo(400);
            assertThat(json(fresh).get("code")).as(body).isEqualTo("VALIDATION_ERROR");
            HttpResponse<String> reused = postJson(path, body, bearerToken, reusedKey, Map.of());
            assertThat(reused.statusCode()).as(body).isEqualTo(400);
            assertThat(json(reused).get("code")).as(body).isEqualTo("VALIDATION_ERROR");
        }
    }

    private IdempotencyRecord findRecord(String key) {
        return idempotencyStore.allRecords().stream()
                .filter(record -> key.equals(record.idempotencyKey()))
                .findFirst().orElseThrow();
    }

    private IdempotencyRecord findRecordByEndpoint(String endpoint) {
        return idempotencyStore.allRecords().stream()
                .filter(record -> record.endpoint().equals(endpoint))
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
        return JsonAssertions.longValue(json(response), "work_order_id");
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

    private static Map<String, Object> checkByCode(List<Map<String, Object>> checks, String code) {
        return checks.stream()
                .filter(check -> code.equals(check.get("check_code")))
                .findFirst()
                .orElseThrow();
    }
}
