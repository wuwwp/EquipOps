package com.equipops.shared.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.equipops.shared.idempotency.IdempotencyRecord;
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
                "JWT_SECRET=test-media-path-jwt-secret-at-least-32-bytes"
        })
@Import(QueryIntegrationTestConfig.class)
class ApiMediaPathIntegrationTest extends InMemoryHttpTestSupport {

    private static final long EQUIPMENT_ID = 100L;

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
        seedOrder(501L, "assigned", technicianId, operatorId);
    }

    @Test
    void encodedPathJsonWriteEnforcesMediaNegotiationBeforeClaimAndSameKeyRetryExecutes()
            throws Exception {
        String path = "/api/work-orders/%35%30%30/%64ispatch";
        String body = "{\"technician_id\":" + technicianId + "}";
        String key = "encoded-dispatch-0001";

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
        IdempotencyRecord record = idempotencyStore.allRecords().getFirst();
        assertThat(record.idempotencyKey()).isEqualTo(key);
        assertThat(record.state()).isEqualTo("completed");

        HttpResponse<String> replay = send(path, body, "application/json",
                "application/json", supervisorToken, key);
        assertThat(replay.statusCode()).isEqualTo(200);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(workOrderRepository.findById(500L).orElseThrow().status()).isEqualTo("assigned");
        assertThat(auditRecorder.entries()).hasSize(1);
    }

    @Test
    void encodedPathNoBodyRouteRejectsBeforeClaimAndAcceptsEmptyBody() throws Exception {
        String path = "/api/work-orders/%35%30%31/%61ccept";
        String key = "encoded-accept-0001";

        HttpResponse<String> notAcceptable = send(path, null, null,
                "application/xml", technicianToken, key);
        assertThat(notAcceptable.statusCode()).isEqualTo(406);
        assertError(notAcceptable, "NOT_ACCEPTABLE");
        assertNoSideEffects(501L, "assigned");

        HttpResponse<String> nonEmptyBody = send(path, "&", "application/x-www-form-urlencoded",
                "application/json", technicianToken, key);
        assertThat(nonEmptyBody.statusCode()).isEqualTo(400);
        assertError(nonEmptyBody, "VALIDATION_ERROR");
        assertNoSideEffects(501L, "assigned");

        HttpResponse<String> accepted = send(path, null, null,
                "application/json", technicianToken, key);
        assertThat(accepted.statusCode()).isEqualTo(200);
        assertThat(accepted.headers().firstValue("Content-Type"))
                .hasValueSatisfying(value -> assertThat(value).startsWith("application/json"));
        assertThat(workOrderRepository.findById(501L).orElseThrow().status()).isEqualTo("accepted");
        assertThat(auditRecorder.entries()).hasSize(1);
        assertThat(idempotencyStore.allRecords()).hasSize(1);
    }

    @Test
    void repairRecordPutRouteRejectsNonJsonEmptyBodyWith415BeforeClaimIncludingEncodedId()
            throws Exception {
        seedOrder(502L, "in_progress", technicianId, operatorId);
        repairRepository.seedCycle(1L, 502L, 1, T0.minusSeconds(60), null, 0L, false, T0);
        String recordBody = "{\"cause\":\"电机过热\",\"measures\":\"更换轴承\","
                + "\"test_result\":\"运行正常\",\"labor_hours\":\"1.50\"}";

        List<String> paths = List.of(
                "/api/work-orders/502/repair-record",
                "/api/work-orders/%35%30%32/repair-record");
        int sequence = 0;
        for (String path : paths) {
            String key = "repair-record-put-415-" + (++sequence);
            int recordsBefore = repairRepository.allRepairRecords().size();
            int auditsBefore = auditRecorder.entries().size();
            for (String contentType : List.of("text/plain", "application/xml")) {
                int claimsBefore = idempotencyStore.claimCalls();
                HttpResponse<String> unsupported = sendMethod("PUT", path, "", contentType,
                        "application/json", technicianToken, key);
                assertThat(unsupported.statusCode()).as("%s %s", path, contentType).isEqualTo(415);
                assertError(unsupported, "UNSUPPORTED_MEDIA_TYPE");
                assertThat(idempotencyStore.claimCalls()).isEqualTo(claimsBefore);
                assertThat(idempotencyStore.allRecords())
                        .noneMatch(record -> record.idempotencyKey().equals(key));
                assertThat(repairRepository.allRepairRecords()).hasSize(recordsBefore);
                assertThat(auditRecorder.entries()).hasSize(auditsBefore);
                assertThat(workOrderRepository.findByIdForUpdate(502L).orElseThrow().status())
                        .isEqualTo("in_progress");
            }
            HttpResponse<String> saved = sendMethod("PUT", path, recordBody, "application/json",
                    "application/json", technicianToken, key);
            assertThat(saved.statusCode()).isEqualTo(200);
            assertThat(saved.headers().firstValue("Idempotent-Replay")).isEmpty();
            assertThat(repairRepository.allRepairRecords()).isNotEmpty();
            assertThat(auditRecorder.entries()).hasSize(auditsBefore + 1);
            IdempotencyRecord record = idempotencyStore.allRecords().stream()
                    .filter(item -> item.idempotencyKey().equals(key))
                    .findFirst().orElseThrow();
            assertThat(record.state()).isEqualTo("completed");
            assertThat(record.endpoint()).isEqualTo("PUT /api/work-orders/{id}/repair-record");
        }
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
                "媒体路径工单", "种子", false, reporterId, T0));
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
