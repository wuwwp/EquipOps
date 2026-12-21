package com.equipops.shared.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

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
import com.equipops.shared.canonical.HashService;
import com.equipops.shared.idempotency.IdempotencyRecord;
import com.equipops.shared.security.JwtTokenService;
import com.equipops.shared.security.Role;
import com.equipops.testsupport.InMemoryCatalogRepository;
import com.equipops.testsupport.InMemoryDowntimeRepository;
import com.equipops.testsupport.InMemoryIdempotencyStore;
import com.equipops.testsupport.InMemoryIntakeRepository;
import com.equipops.testsupport.InMemoryInventoryRepository;
import com.equipops.testsupport.InMemoryPermitRepository;
import com.equipops.testsupport.InMemoryRepairRepository;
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
                "JWT_SECRET=test-no-body-jwt-secret-at-least-32-bytes"
        })
@Import(NoBodyEndpointsHttpIntegrationTest.TestConfig.class)
class NoBodyEndpointsHttpIntegrationTest {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");
    private static final long EQUIPMENT_ID = 100L;

    @LocalServerPort
    private int port;

    private final HttpClient httpClient = HttpClient.newHttpClient();

    @Autowired
    private MutableClock clock;

    @Autowired
    private InMemoryCatalogRepository catalogRepository;

    @Autowired
    private InMemoryUserRepository userRepository;

    @Autowired
    private InMemoryWorkOrderRepository workOrderRepository;

    @Autowired
    private InMemoryInventoryRepository inventoryRepository;

    @Autowired
    private InMemoryRepairRepository repairRepository;

    @Autowired
    private InMemoryIdempotencyStore idempotencyStore;

    @Autowired
    private JwtTokenService jwtTokenService;

    @Autowired
    private JsonMapper jsonMapper;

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
        clock.setInstant(T0);
        catalogRepository.clear();
        userRepository.clear();
        workOrderRepository.clear();
        inventoryRepository.clear();
        repairRepository.clear();
        idempotencyStore.clear();

        long operatorId = userRepository.addUser(
                "operator1", "演示操作工", "DemoPass123", Role.OPERATOR, "workshop_1", true);
        technicianId = userRepository.addUser(
                "technician1", "演示维修工", "DemoPass123", Role.TECHNICIAN, "workshop_1", true);
        supervisorId = userRepository.addUser(
                "supervisor1", "演示维修主管", "DemoPass123", Role.SUPERVISOR, null, true);
        technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);

        catalogRepository.addEquipment(new EquipmentRecord(
                EQUIPMENT_ID, "CP-01-001", "1号空压机", "air_compressor", "workshop_1",
                "动力站房", "A", "running", LocalDate.of(2024, 1, 15), T0, T0));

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
        List<NoBodyEndpoint> endpoints = List.of(
                new NoBodyEndpoint("accept", "/api/work-orders/500/accept", technicianToken),
                new NoBodyEndpoint("submit", "/api/work-orders/501/submit-acceptance", technicianToken),
                new NoBodyEndpoint("close", "/api/work-orders/502/close", supervisorToken),
                new NoBodyEndpoint("release", "/api/reservations/" + reservationId + "/release",
                        supervisorToken));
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
                int auditsBefore = auditLogSize();
                HttpResponse<String> response = sendRaw(
                        endpoint.path(), variant.body(), variant.contentType(), endpoint.token(), key);
                assertThat(response.statusCode())
                        .as("%s %s", endpoint.name(), variant.name())
                        .isEqualTo(400);
                assertThat(json(response).get("code"))
                        .as("%s %s", endpoint.name(), variant.name())
                        .isEqualTo("VALIDATION_ERROR");
                assertThat(idempotencyStore.claimCalls()).isEqualTo(claimsBefore);
                assertThat(idempotencyStore.allRecords())
                        .noneMatch(record -> record.idempotencyKey().equals(key));
                assertThat(workOrderRepository.allOrders()).hasSize(ordersBefore);
                assertThat(inventoryRepository.findReservationById(reservationId).orElseThrow().status())
                        .isEqualTo("active");
                assertThat(auditLogSize()).isEqualTo(auditsBefore);
            }
        }
    }

    @Test
    void formMultipartChunkedAndMalformedBodiesOnAllFourNoBodyEndpointsReturn400BeforeClaim()
            throws Exception {
        List<NoBodyEndpoint> endpoints = List.of(
                new NoBodyEndpoint("accept", "/api/work-orders/500/accept", technicianToken),
                new NoBodyEndpoint("submit", "/api/work-orders/501/submit-acceptance", technicianToken),
                new NoBodyEndpoint("close", "/api/work-orders/502/close", supervisorToken),
                new NoBodyEndpoint("release", "/api/reservations/" + reservationId + "/release",
                        supervisorToken));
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
                int auditsBefore = auditLogSize();
                HttpResponse<String> response = sendStreamBody(
                        endpoint.path(), variant.body(), variant.contentType(),
                        endpoint.token(), key, variant.chunked());
                assertThat(response.statusCode())
                        .as("%s %s", endpoint.name(), variant.name())
                        .isEqualTo(400);
                assertThat(json(response).get("code"))
                        .as("%s %s", endpoint.name(), variant.name())
                        .isEqualTo("VALIDATION_ERROR");
                assertThat(idempotencyStore.claimCalls())
                        .as("%s %s", endpoint.name(), variant.name())
                        .isEqualTo(claimsBefore);
                assertThat(idempotencyStore.allRecords())
                        .noneMatch(record -> record.idempotencyKey().equals(key));
                assertThat(orderStatuses()).isEqualTo(orderStatusesBefore);
                assertThat(inventoryRepository.findReservationById(reservationId).orElseThrow().status())
                        .isEqualTo("active");
                assertThat(auditLogSize()).isEqualTo(auditsBefore);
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
                    HttpResponse<String> first = mode.chunked()
                            ? sendStreamBody(endpoint.path(), "", contentType.value(),
                                    endpoint.token(), key, true)
                            : sendRaw(endpoint.path(), "", contentType.value(),
                                    endpoint.token(), key);
                    assertThat(first.statusCode())
                            .as("%s %s %s", endpoint.name(), mode.name(), contentType.name())
                            .isEqualTo(200);
                    assertThat(first.headers().firstValue("Idempotent-Replay")).isEmpty();
                    IdempotencyRecord record = idempotencyStore.allRecords().stream()
                            .filter(item -> item.idempotencyKey().equals(key))
                            .findFirst().orElseThrow();
                    assertThat(record.requestHash()).isEqualTo(
                            HashService.requestHash("POST", endpoint.path(), null, null));
                    assertApplied(endpoint);
                    int auditsAfterFirst = auditRecorderSize();

                    HttpResponse<String> replay = mode.chunked()
                            ? sendStreamBody(endpoint.path(), "", contentType.value(),
                                    endpoint.token(), key, true)
                            : sendRaw(endpoint.path(), "", contentType.value(),
                                    endpoint.token(), key);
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
        HttpResponse<String> response = sendNoBody(path, token, key);
        assertThat(response.statusCode()).as(path).isEqualTo(200);
        IdempotencyRecord record = idempotencyStore.allRecords().stream()
                .filter(item -> item.idempotencyKey().equals(key))
                .findFirst().orElseThrow();
        assertThat(record.requestHash()).isEqualTo(HashService.requestHash("POST", path, null, null));
    }

    private int auditLogSize() {
        return auditRecorderSize();
    }

    @Autowired
    private RecordingAuditRecorder auditRecorder;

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

    private String token(long userId, String username, Role role, String workshop) {
        return jwtTokenService.issue(userId, username, role.code(), workshop).value();
    }

    private HttpResponse<String> sendRaw(String path, String body, String contentType,
                                         String token, String key) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + path))
                .header("Idempotency-Key", key)
                .header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        if (contentType != null) {
            builder.header("Content-Type", contentType);
        }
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
                .header("Idempotency-Key", key)
                .header("Authorization", "Bearer " + token)
                .POST(publisher);
        if (contentType != null) {
            builder.header("Content-Type", contentType);
        }
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> sendNoBody(String path, String token, String key) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + path))
                .header("Idempotency-Key", key)
                .header("Authorization", "Bearer " + token)
                .POST(HttpRequest.BodyPublishers.noBody());
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> json(HttpResponse<String> response) {
        return jsonMapper.readValue(response.body(), Map.class);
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
        InMemoryRepairRepository inMemoryRepairRepository() {
            return new InMemoryRepairRepository();
        }

        @Bean
        @Primary
        InMemoryInventoryRepository inMemoryInventoryRepository() {
            return new InMemoryInventoryRepository();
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
