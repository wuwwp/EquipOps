package com.equipops.shared.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.equipops.shared.security.Role;
import com.equipops.testsupport.InMemoryHttpTestSupport;
import com.equipops.testsupport.QueryIntegrationTestConfig;
import com.equipops.workorder.WorkOrderRepository.WorkOrderRecord;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                        + "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration,"
                        + "com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration",
                "JWT_SECRET=test-context-path-jwt-secret-at-least-32-bytes",
                "server.servlet.context-path=/equipops"
        })
@Import(QueryIntegrationTestConfig.class)
class ApiMediaContextPathIntegrationTest extends InMemoryHttpTestSupport {

    private static final long EQUIPMENT_ID = 100L;
    private static final String CONTEXT = "/equipops";

    @MockitoBean
    private JdbcTemplate jdbcTemplate;

    private long operatorId;
    private long technicianId;
    private long supervisorId;
    private String technicianToken;
    private String supervisorToken;

    @BeforeEach
    void resetData() {
        operatorId = addUser("operator1", "演示操作工", Role.OPERATOR, "workshop_1");
        technicianId = addUser("technician1", "演示维修工", Role.TECHNICIAN, "workshop_1");
        supervisorId = addUser("supervisor1", "演示维修主管", Role.SUPERVISOR, null);
        technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);

        catalogRepository.addEquipment(equipment(EQUIPMENT_ID, "CP-01-001", "1号空压机", "A"));
        catalogRepository.addFaultType(faultType("overheat", "排气温度高", "urgent",
                "E057", "高温", "排气温度高"), true);

        seedOrder(500L, "pending_dispatch", null, operatorId);
        seedOrder(501L, "pending_dispatch", null, operatorId);
        seedOrder(502L, "assigned", technicianId, operatorId);
    }

    @Test
    void nonRootContextPathEnforcesMediaNegotiationBeforeClaimAndRetryExecutes() throws Exception {
        String path = CONTEXT + "/api/work-orders/500/dispatch";
        String body = "{\"technician_id\":" + technicianId + "}";
        String key = "ctx-dispatch-0001";

        HttpResponse<String> notAcceptable = send(path, body, "application/json",
                "application/xml", supervisorToken, key);
        assertThat(notAcceptable.statusCode()).isEqualTo(406);
        assertError(notAcceptable, "NOT_ACCEPTABLE");
        assertNoSideEffects(500L, "pending_dispatch");

        HttpResponse<String> unsupported = send(path, body, "text/plain",
                "application/json", supervisorToken, key);
        assertThat(unsupported.statusCode()).isEqualTo(415);
        assertError(unsupported, "UNSUPPORTED_MEDIA_TYPE");
        assertNoSideEffects(500L, "pending_dispatch");

        HttpResponse<String> created = send(path, body, "application/json",
                "application/json", supervisorToken, key);
        assertThat(created.statusCode()).isEqualTo(200);
        assertThat(created.headers().firstValue("Content-Type"))
                .hasValueSatisfying(value -> assertThat(value).startsWith("application/json"));
        assertThat(created.headers().firstValue("Idempotent-Replay")).isEmpty();
        assertThat(workOrderRepository.findById(500L).orElseThrow().status()).isEqualTo("assigned");
        assertThat(auditRecorder.entries()).hasSize(1);
        assertThat(idempotencyStore.allRecords()).hasSize(1);
    }

    @Test
    void nonRootContextPathWithEncodedPathSegmentsIsFilteredAndRetries() throws Exception {
        String path = CONTEXT + "/api/work-orders/%35%30%31/%64ispatch";
        String body = "{\"technician_id\":" + technicianId + "}";
        String key = "ctx-encoded-dispatch-0001";

        HttpResponse<String> notAcceptable = send(path, body, "application/json",
                "application/xml", supervisorToken, key);
        assertThat(notAcceptable.statusCode()).isEqualTo(406);
        assertError(notAcceptable, "NOT_ACCEPTABLE");
        assertNoSideEffects(501L, "pending_dispatch");

        HttpResponse<String> unsupported = send(path, body, "text/plain",
                "application/json", supervisorToken, key);
        assertThat(unsupported.statusCode()).isEqualTo(415);
        assertError(unsupported, "UNSUPPORTED_MEDIA_TYPE");
        assertNoSideEffects(501L, "pending_dispatch");

        HttpResponse<String> created = send(path, body, "application/json",
                "application/json", supervisorToken, key);
        assertThat(created.statusCode()).isEqualTo(200);
        assertThat(workOrderRepository.findById(501L).orElseThrow().status()).isEqualTo("assigned");
        assertThat(auditRecorder.entries()).hasSize(1);
    }

    @Test
    void nonRootContextPathNoBodyRouteRejectsNonEmptyBodyBeforeClaim() throws Exception {
        String path = CONTEXT + "/api/work-orders/%35%30%32/%61ccept";
        String key = "ctx-encoded-accept-0001";

        HttpResponse<String> notAcceptable = send(path, null, null,
                "application/xml", technicianToken, key);
        assertThat(notAcceptable.statusCode()).isEqualTo(406);
        assertError(notAcceptable, "NOT_ACCEPTABLE");
        assertNoSideEffects(502L, "assigned");

        HttpResponse<String> nonEmpty = send(path, "&", "application/x-www-form-urlencoded",
                "application/json", technicianToken, key);
        assertThat(nonEmpty.statusCode()).isEqualTo(400);
        assertError(nonEmpty, "VALIDATION_ERROR");
        assertNoSideEffects(502L, "assigned");

        HttpResponse<String> accepted = send(path, null, null,
                "application/json", technicianToken, key);
        assertThat(accepted.statusCode()).isEqualTo(200);
        assertThat(workOrderRepository.findById(502L).orElseThrow().status()).isEqualTo("accepted");
        assertThat(auditRecorder.entries()).hasSize(1);
    }

    @Test
    void nonRootContextPathRepairRecordPutRejectsNonJsonEmptyBodyBeforeClaim() throws Exception {
        seedOrder(503L, "in_progress", technicianId, operatorId);
        repairRepository.seedCycle(1L, 503L, 1, T0.minusSeconds(60), null, 0L, false, T0);
        String path = CONTEXT + "/api/work-orders/%35%30%33/repair-record";
        String key = "ctx-repair-record-415-0001";
        int claimsBefore = idempotencyStore.claimCalls();

        HttpResponse<String> unsupported = sendMethod("PUT", path, "", "text/plain",
                "application/json", technicianToken, key);
        assertThat(unsupported.statusCode()).isEqualTo(415);
        assertError(unsupported, "UNSUPPORTED_MEDIA_TYPE");
        assertThat(idempotencyStore.claimCalls()).isEqualTo(claimsBefore);
        assertThat(idempotencyStore.allRecords()).isEmpty();
        assertThat(repairRepository.allRepairRecords()).isEmpty();
        assertThat(auditRecorder.entries()).isEmpty();
        assertThat(workOrderRepository.findByIdForUpdate(503L).orElseThrow().status())
                .isEqualTo("in_progress");

        String body = "{\"cause\":\"原因\",\"measures\":\"措施\",\"test_result\":\"结果\","
                + "\"labor_hours\":\"1.00\"}";
        HttpResponse<String> saved = sendMethod("PUT", path, body, "application/json",
                "application/json", technicianToken, key);
        assertThat(saved.statusCode()).isEqualTo(200);
        assertThat(saved.headers().firstValue("Idempotent-Replay")).isEmpty();
        assertThat(repairRepository.allRepairRecords()).hasSize(1);
        assertThat(auditRecorder.entries()).hasSize(1);
        assertThat(idempotencyStore.allRecords()).anyMatch(record ->
                record.idempotencyKey().equals(key) && "completed".equals(record.state()));
    }

    private void assertNoSideEffects(long workOrderId, String expectedStatus) {
        assertThat(workOrderRepository.findById(workOrderId).orElseThrow().status())
                .isEqualTo(expectedStatus);
        assertThat(auditRecorder.entries()).isEmpty();
        assertThat(idempotencyStore.allRecords()).isEmpty();
        assertThat(idempotencyStore.claimCalls()).isZero();
    }

    private void assertError(HttpResponse<String> response, String code) throws Exception {
        assertThat(response.headers().firstValue("Content-Type"))
                .hasValueSatisfying(value -> assertThat(value).startsWith("application/json"));
        Map<String, Object> body = json(response);
        assertThat(body.get("code")).isEqualTo(code);
    }

    private void seedOrder(long id, String status, Long assignedTo, long reporterId) {
        workOrderRepository.seedExistingOrder(new WorkOrderRecord(
                id, "WO-20261217-" + String.format("%04d", id), EQUIPMENT_ID, "air_compressor", "A",
                "manual_report", "overheat", null, "urgent", status,
                "上下文路径工单", "种子", false, reporterId, T0));
        workOrderRepository.seedActionState(id, assignedTo, supervisorId, T0, T0, T0);
        workOrderRepository.insertInitialStatusHistory(id, status, reporterId, T0);
    }

    private HttpResponse<String> send(String path, String body, String contentType,
                                      String accept, String token, String key) throws Exception {
        return sendMethod("POST", path, body, contentType, accept, token, key);
    }

    private HttpResponse<String> sendMethod(String method, String path, String body,
                                            String contentType, String accept,
                                            String token, String key) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(
                URI.create("http://localhost:" + port + path));
        if (contentType != null) {
            builder.header("Content-Type", contentType);
        }
        if (accept != null) {
            builder.header("Accept", accept);
        }
        builder.method(method, body == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body));
        applyHeaders(builder, method, path, token, key, Map.of());
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}
