package com.equipops.shared.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.equipops.shared.canonical.HashService;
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
                "JWT_SECRET=test-no-body-jwt-secret-at-least-32-bytes"
        })
@Import(QueryIntegrationTestConfig.class)
class NoBodyEndpointsHttpIntegrationTest extends InMemoryHttpTestSupport {

    private static final long EQUIPMENT_ID = 100L;

    @MockitoBean
    private JdbcTemplate jdbcTemplate;

    private long technicianId;
    private long supervisorId;
    private String technicianToken;
    private String supervisorToken;
    private long partId;
    private long reservationId;

    @BeforeEach
    void resetData() {
        resetInMemoryBackend();

        long operatorId = addUser("operator1", "演示操作工", Role.OPERATOR, "workshop_1");
        technicianId = addUser("technician1", "演示维修工", Role.TECHNICIAN, "workshop_1");
        supervisorId = addUser("supervisor1", "演示维修主管", Role.SUPERVISOR, null);
        technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);

        catalogRepository.addEquipment(equipment(EQUIPMENT_ID, "CP-01-001", "1号空压机", "A"));

        seedOrder(500L, "assigned", technicianId, operatorId);
        seedOrder(501L, "in_progress", technicianId, operatorId);
        repairRepository.seedCycle(1L, 501L, 1, T0.minusSeconds(60), null, 0L, false, T0);
        repairRepository.insertRepairRecord(501L, 1L, "原因", "措施", "结果",
                new BigDecimal("1.00"), technicianId, T0, T0, T0);
        seedOrder(502L, "pending_close", technicianId, operatorId);

        partId = inventoryRepository.addSparePart("SP-NOBODY-1", "无请求体备件", null, "个", "备件库",
                new BigDecimal("3.00"), new BigDecimal("1.00"), new BigDecimal("0.00"),
                new BigDecimal("0.00"), new BigDecimal("0.00"), "CNY", new BigDecimal("10.00"), T0, T0);
        inventoryRepository.insertStockMovement(partId, null, null, "receive",
                new BigDecimal("3.00"), supervisorId, "期初库存", T0);
        seedOrder(503L, "accepted", technicianId, operatorId);
        reservationId = inventoryRepository.insertReservation(
                503L, partId, new BigDecimal("1.00"), technicianId, T0, T0);
    }

    @Test
    void nonEmptyRawBytesOnAllFourNoBodyEndpointsReturn400ValidationErrorRegardlessOfContentType()
            throws Exception {
        List<NoBodyEndpoint> endpoints = noBodyEndpoints();
        List<BodyVariant> variants = List.of(
                new BodyVariant("missing-ct", null, "{}"),
                new BodyVariant("text-plain", "text/plain", "{}"),
                new BodyVariant("application-json", "application/json", "{}"),
                new BodyVariant("blank-missing-ct", null, "   "),
                new BodyVariant("blank-json", "application/json", "   "));
        int sequence = 0;
        for (NoBodyEndpoint endpoint : endpoints) {
            for (BodyVariant variant : variants) {
                String key = "nobody-" + endpoint.name() + "-" + variant.name() + "-" + (++sequence);
                int claimsBefore = idempotencyStore.claimCalls();
                int ordersBefore = workOrderRepository.allOrders().size();
                int auditsBefore = auditRecorderSize();
                HttpResponse<String> response = sendRaw(
                        endpoint.path(), variant.body(), variant.contentType(), endpoint.token(), key);
                assertRejected(endpoint.name() + " " + variant.name(), response, key, claimsBefore);
                assertThat(workOrderRepository.allOrders()).hasSize(ordersBefore);
                assertNoSideEffects(auditsBefore);
            }
        }
    }

    @Test
    void formMultipartChunkedAndMalformedBodiesOnAllFourNoBodyEndpointsReturn400BeforeClaim()
            throws Exception {
        List<NoBodyEndpoint> endpoints = noBodyEndpoints();
        String multipartEmptyFile = "--EquipOpsBoundary\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"empty.txt\"\r\n"
                + "Content-Type: text/plain\r\n\r\n\r\n"
                + "--EquipOpsBoundary--\r\n";
        List<RawBodyCase> cases = List.of(
                new RawBodyCase("form-empty-pair", "application/x-www-form-urlencoded", "&", false),
                new RawBodyCase("form-equals", "application/x-www-form-urlencoded", "=", false),
                new RawBodyCase("form-key-value", "application/x-www-form-urlencoded", "a=1", false),
                new RawBodyCase("form-empty-pairs", "application/x-www-form-urlencoded", "&&=&", false),
                new RawBodyCase("multipart-empty-file",
                        "multipart/form-data; boundary=EquipOpsBoundary", multipartEmptyFile, false),
                new RawBodyCase("multipart-illegal",
                        "multipart/form-data; boundary=EquipOpsBoundary", "not a multipart body", false),
                new RawBodyCase("multipart-missing-boundary",
                        "multipart/form-data", "anything", false),
                new RawBodyCase("invalid-content-type-charset",
                        "application/x-www-form-urlencoded; charset=no-such-charset", "a=1", false),
                new RawBodyCase("chunked-form-non-empty",
                        "application/x-www-form-urlencoded", "&", true));
        int sequence = 0;
        List<String> orderStatusesBefore = orderStatuses();
        for (NoBodyEndpoint endpoint : endpoints) {
            for (RawBodyCase variant : cases) {
                String key = "nobody-raw-" + endpoint.name() + "-" + variant.name() + "-" + (++sequence);
                int claimsBefore = idempotencyStore.claimCalls();
                int auditsBefore = auditRecorderSize();
                HttpResponse<String> response = sendStreamBody(
                        endpoint.path(), variant.body(), variant.contentType(),
                        endpoint.token(), key, variant.chunked());
                assertRejected(endpoint.name() + " " + variant.name(), response, key, claimsBefore);
                assertThat(orderStatuses()).isEqualTo(orderStatusesBefore);
                assertNoSideEffects(auditsBefore);
            }
        }
    }

    @Test
    void chunkedZeroByteBodyOnAllFourNoBodyEndpointsIsAcceptedAsEmpty() throws Exception {
        assertChunkedEmptySuccess("POST /api/work-orders/{id}/accept",
                "/api/work-orders/500/accept", technicianToken, "chunked-accept-empty-0001");
        resetData();
        assertChunkedEmptySuccess("POST /api/work-orders/{id}/submit-acceptance",
                "/api/work-orders/501/submit-acceptance", technicianToken,
                "chunked-submit-empty-0001");
        resetData();
        assertChunkedEmptySuccess("POST /api/work-orders/{id}/close",
                "/api/work-orders/502/close", supervisorToken, "chunked-close-empty-0001");
        resetData();
        assertChunkedEmptySuccess("POST /api/reservations/{id}/release",
                "/api/reservations/" + reservationId + "/release", supervisorToken,
                "chunked-release-empty-0001");
    }

    @Test
    void zeroByteBodiesWithHostileContentTypesSucceedAndReplayOnAllFourNoBodyEndpoints()
            throws Exception {
        List<HostileContentType> contentTypes = List.of(
                new HostileContentType("multipart-no-boundary", "multipart/form-data"),
                new HostileContentType("illegal-content-type", "not-a-media-type"),
                new HostileContentType("illegal-charset",
                        "application/json; charset=no-such-charset"));
        List<ZeroByteMode> modes = List.of(
                new ZeroByteMode("content-length-zero", false),
                new ZeroByteMode("chunked-zero", true));
        int sequence = 0;
        for (ZeroByteMode mode : modes) {
            for (HostileContentType contentType : contentTypes) {
                for (int endpointIndex = 0; endpointIndex < 4; endpointIndex++) {
                    resetData();
                    NoBodyEndpoint endpoint = noBodyEndpoints().get(endpointIndex);
                    String key = "zero-hostile-" + mode.name() + "-" + contentType.name()
                            + "-" + endpoint.name() + "-" + (++sequence);
                    HttpResponse<String> first = sendEmptyBody(
                            endpoint, contentType.value(), key, mode.chunked());
                    assertThat(first.statusCode())
                            .as("%s %s %s", endpoint.name(), mode.name(), contentType.name())
                            .isEqualTo(200);
                    assertThat(first.headers().firstValue("Idempotent-Replay")).isEmpty();
                    assertRequestHashRecorded(key, endpoint.path());
                    assertApplied(endpoint);
                    int auditsAfterFirst = auditRecorderSize();

                    HttpResponse<String> replay = sendEmptyBody(
                            endpoint, contentType.value(), key, mode.chunked());
                    assertThat(replay.statusCode())
                            .as("%s %s %s replay", endpoint.name(), mode.name(), contentType.name())
                            .isEqualTo(200);
                    assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
                    assertThat(json(replay)).isEqualTo(json(first));
                    assertThat(auditRecorderSize()).isEqualTo(auditsAfterFirst);
                    assertApplied(endpoint);
                }
            }
        }
    }

    private List<NoBodyEndpoint> noBodyEndpoints() {
        return List.of(
                new NoBodyEndpoint("accept", "/api/work-orders/500/accept", technicianToken),
                new NoBodyEndpoint("submit", "/api/work-orders/501/submit-acceptance", technicianToken),
                new NoBodyEndpoint("close", "/api/work-orders/502/close", supervisorToken),
                new NoBodyEndpoint("release", "/api/reservations/" + reservationId + "/release",
                        supervisorToken));
    }

    private void assertApplied(NoBodyEndpoint endpoint) {
        switch (endpoint.name()) {
            case "accept" -> assertThat(workOrderRepository.findById(500L).orElseThrow().status())
                    .isEqualTo("accepted");
            case "submit" -> assertThat(workOrderRepository.findById(501L).orElseThrow().status())
                    .isEqualTo("pending_acceptance");
            case "close" -> assertThat(workOrderRepository.findById(502L).orElseThrow().status())
                    .isEqualTo("completed");
            case "release" -> assertThat(inventoryRepository.findReservationById(reservationId)
                    .orElseThrow().status()).isEqualTo("released");
            default -> throw new IllegalArgumentException(endpoint.name());
        }
    }

    private void assertChunkedEmptySuccess(String endpoint, String path, String token, String key)
            throws Exception {
        HttpResponse<String> response = sendStreamBody(
                path, "", "application/x-www-form-urlencoded", token, key, true);
        assertThat(response.statusCode()).as(endpoint).isEqualTo(200);
        assertRequestHashRecorded(key, path);
    }

    private void assertRejected(String label, HttpResponse<String> response, String key,
                                int claimsBefore) throws Exception {
        assertThat(response.statusCode()).as(label).isEqualTo(400);
        assertThat(json(response).get("code")).as(label).isEqualTo("VALIDATION_ERROR");
        assertThat(idempotencyStore.claimCalls()).as(label).isEqualTo(claimsBefore);
        assertThat(idempotencyStore.allRecords())
                .noneMatch(record -> record.idempotencyKey().equals(key));
    }

    private void assertNoSideEffects(int auditsBefore) throws Exception {
        assertThat(inventoryRepository.findReservationById(reservationId).orElseThrow().status())
                .isEqualTo("active");
        assertThat(auditRecorderSize()).isEqualTo(auditsBefore);
    }

    private void assertRequestHashRecorded(String key, String path) {
        IdempotencyRecord record = idempotencyStore.allRecords().stream()
                .filter(item -> item.idempotencyKey().equals(key))
                .findFirst().orElseThrow();
        assertThat(record.requestHash()).isEqualTo(HashService.requestHash("POST", path, null, null));
    }

    private List<String> orderStatuses() {
        return workOrderRepository.allOrders().stream()
                .map(order -> order.id() + ":" + order.status())
                .toList();
    }

    @Test
    void emptyBodySuccessKeepsIdempotencyRequestBodyNullForAllFourNoBodyEndpoints()
            throws Exception {
        assertEmptyBodySuccess("POST /api/work-orders/{id}/accept",
                "/api/work-orders/500/accept", technicianToken, "nobody-accept-empty-0001");
        assertEmptyBodySuccess("POST /api/work-orders/{id}/submit-acceptance",
                "/api/work-orders/501/submit-acceptance", technicianToken,
                "nobody-submit-empty-0001");
        assertEmptyBodySuccess("POST /api/work-orders/{id}/close",
                "/api/work-orders/502/close", supervisorToken, "nobody-close-empty-0001");
        assertEmptyBodySuccess("POST /api/reservations/{id}/release",
                "/api/reservations/" + reservationId + "/release", supervisorToken,
                "nobody-release-empty-0001");

        HttpResponse<String> replayAccept = sendRaw(
                "/api/work-orders/500/accept", "", null, technicianToken, "nobody-accept-empty-0001");
        assertThat(replayAccept.statusCode()).isEqualTo(200);
        assertThat(replayAccept.headers().firstValue("Idempotent-Replay")).contains("true");
        HttpResponse<String> replayWithTextPlainEmpty = sendRaw(
                "/api/work-orders/500/accept", "", "text/plain", technicianToken,
                "nobody-accept-empty-0001");
        assertThat(replayWithTextPlainEmpty.statusCode()).isEqualTo(200);
        assertThat(replayWithTextPlainEmpty.headers().firstValue("Idempotent-Replay")).contains("true");
    }

    private void assertEmptyBodySuccess(String endpoint, String path, String token, String key)
            throws Exception {
        HttpResponse<String> response = sendRaw(path, null, null, token, key);
        assertThat(response.statusCode()).as(path).isEqualTo(200);
        assertRequestHashRecorded(key, path);
    }

    private int auditRecorderSize() {
        return auditRecorder.entries().size();
    }

    private void seedOrder(long id, String status, long assignedTo, Long reporterId) {
        workOrderRepository.seedExistingOrder(new WorkOrderRecord(
                id, "WO-20261217-" + String.format("%04d", id), EQUIPMENT_ID, "air_compressor", "A",
                "manual_report", "overheat", null, "urgent", status,
                "无请求体工单", "种子", false, reporterId, T0));
        workOrderRepository.seedActionState(id, assignedTo, supervisorId, T0, T0, T0);
        workOrderRepository.insertInitialStatusHistory(id, status, reporterId, T0);
    }

    private HttpResponse<String> sendRaw(String path, String body, String contentType,
                                         String token, String key) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(
                URI.create("http://localhost:" + port + path));
        if (contentType != null) {
            builder.header("Content-Type", contentType);
        }
        builder.POST(body == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body));
        applyHeaders(builder, "POST", path, token, key, Map.of());
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> sendStreamBody(String path, String body, String contentType,
                                                String token, String key, boolean chunked) throws Exception {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        HttpRequest.BodyPublisher publisher = chunked
                ? HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(bytes))
                : HttpRequest.BodyPublishers.ofByteArray(bytes);
        HttpRequest.Builder builder = HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + path))
                .POST(publisher);
        if (contentType != null) {
            builder.header("Content-Type", contentType);
        }
        applyHeaders(builder, "POST", path, token, key, Map.of());
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> sendEmptyBody(NoBodyEndpoint endpoint, String contentType,
                                               String key, boolean chunked) throws Exception {
        return chunked
                ? sendStreamBody(endpoint.path(), "", contentType, endpoint.token(), key, true)
                : sendRaw(endpoint.path(), "", contentType, endpoint.token(), key);
    }

    private record NoBodyEndpoint(String name, String path, String token) {
    }

    private record BodyVariant(String name, String contentType, String body) {
    }

    private record RawBodyCase(String name, String contentType, String body, boolean chunked) {
    }

    private record HostileContentType(String name, String value) {
    }

    private record ZeroByteMode(String name, boolean chunked) {
    }
}
