package com.equipops.inventory.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.equipops.catalog.CatalogRepository.EquipmentRecord;
import com.equipops.catalog.CatalogRepository.FaultTypeDetailRecord;
import com.equipops.inventory.InventoryRepository.ReservationRecord;
import com.equipops.shared.audit.AuditEntry;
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
                "JWT_SECRET=test-reservation-conflict-jwt-secret-at-least-32-bytes"
        })
@Import(ReservationConflictHttpIntegrationTest.TestConfig.class)
class ReservationConflictHttpIntegrationTest {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");
    private static final long EQUIPMENT_ID = 100L;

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
    private BarrierInventoryRepository inventoryRepository;

    @Autowired
    private RecordingAuditRecorder auditRecorder;

    @Autowired
    private InMemoryIdempotencyStore idempotencyStore;

    @Autowired
    private JwtTokenService jwtTokenService;

    @Autowired
    private JsonMapper jsonMapper;

    @MockitoBean
    private JdbcTemplate jdbcTemplate;

    private long operatorId;
    private long technicianId;
    private long supervisorId;
    private long storekeeperId;
    private String operatorToken;
    private String technicianToken;
    private String supervisorToken;
    private String storekeeperToken;
    private long oilPartId;

    @BeforeEach
    void resetData() {
        clock.setInstant(T0);
        keySequence.set(0);
        catalogRepository.clear();
        userRepository.clear();
        workOrderRepository.clear();
        inventoryRepository.clear();
        auditRecorder.clear();
        idempotencyStore.clear();

        operatorId = userRepository.addUser(
                "operator1", "演示操作工", "DemoPass123", Role.OPERATOR, "workshop_1", true);
        technicianId = userRepository.addUser(
                "technician1", "演示维修工", "DemoPass123", Role.TECHNICIAN, "workshop_1", true);
        supervisorId = userRepository.addUser(
                "supervisor1", "演示维修主管", "DemoPass123", Role.SUPERVISOR, null, true);
        storekeeperId = userRepository.addUser(
                "storekeeper1", "演示备件员", "DemoPass123", Role.STOREKEEPER, null, true);
        operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        storekeeperToken = token(storekeeperId, "storekeeper1", Role.STOREKEEPER, null);

        catalogRepository.addEquipment(new EquipmentRecord(
                EQUIPMENT_ID, "CP-01-001", "1号空压机", "air_compressor", "workshop_1",
                "动力站房", "A", "running", LocalDate.of(2024, 1, 15), T0, T0));
        catalogRepository.addFaultType(new FaultTypeDetailRecord(
                "overheat", "排气温度高", "urgent", "air_compressor",
                List.of("E057", "高温", "排气温度高")), true);
        oilPartId = inventoryRepository.addSparePart(
                "SP-OIL-001", "空压机油", "20L/桶", "桶", "备件库",
                new BigDecimal("3.00"), new BigDecimal("0.00"), new BigDecimal("0.00"),
                new BigDecimal("0.00"), new BigDecimal("2.00"), "CNY", new BigDecimal("320.00"),
                T0, T0);
        inventoryRepository.insertStockMovement(oilPartId, null, null, "receive",
                new BigDecimal("3.00"), storekeeperId, "期初库存", T0.minusSeconds(3600));
    }

    @Test
    void concurrentIssueSameReservationDifferentKeysOnlyOneSucceedsForC03() throws Exception {
        long orderId = seedOrder(931L, "accepted", technicianId, operatorId, "overheat");
        long reservationId = reserve(orderId, oilPartId, "2.00", "f4-setup-reserve");
        inventoryRepository.armConcurrentSnapshotBarrier(2, true);
        String path = "/api/reservations/" + reservationId + "/issue";

        List<HttpResponse<String>> responses = runConcurrently(2, index ->
                () -> postJson(path, "{\"quantity\":\"1.00\"}", storekeeperToken,
                        "f4-issue-key-" + index, Map.of()));

        assertThat(responses.stream().filter(response -> response.statusCode() == 200).count())
                .isEqualTo(1);
        List<HttpResponse<String>> conflicts = responses.stream()
                .filter(response -> response.statusCode() == 409).toList();
        assertThat(conflicts).hasSize(1);
        assertThat(json(conflicts.getFirst()).get("code")).isEqualTo("RESERVATION_EXCEEDED");
        ReservationRecord reservation = inventoryRepository.findReservationById(reservationId).orElseThrow();
        assertThat(reservation.status()).isEqualTo("partially_issued");
        assertThat(reservation.issuedQuantity()).isEqualByComparingTo("1.00");
        assertThat(inventoryRepository.findSparePartById(oilPartId).orElseThrow().issuedQuantity())
                .isEqualByComparingTo("1.00");
        assertThat(inventoryRepository.findSparePartById(oilPartId).orElseThrow().reservedQuantity())
                .isEqualByComparingTo("1.00");
        assertThat(inventoryRepository.findSparePartById(oilPartId).orElseThrow().onHandQuantity())
                .isEqualByComparingTo("2.00");
        assertThat(inventoryRepository.allMovements().stream()
                .filter(movement -> "issue".equals(movement.type())).count()).isEqualTo(1);
        assertThat(auditsWithAction("spare_part.issued")).hasSize(1);
    }

    @Test
    void sequentialPartialIssuesOnSameReservationBothSucceed() throws Exception {
        long orderId = seedOrder(932L, "accepted", technicianId, operatorId, "overheat");
        long reservationId = reserve(orderId, oilPartId, "2.00", "f4-seq-reserve");
        String path = "/api/reservations/" + reservationId + "/issue";
        assertThat(postJson(path, "{\"quantity\":\"1.00\"}", storekeeperToken,
                "f4-seq-issue-0001", Map.of()).statusCode()).isEqualTo(200);
        assertThat(postJson(path, "{\"quantity\":\"1.00\"}", storekeeperToken,
                "f4-seq-issue-0002", Map.of()).statusCode()).isEqualTo(200);
        ReservationRecord reservation = inventoryRepository.findReservationById(reservationId).orElseThrow();
        assertThat(reservation.status()).isEqualTo("issued");
        assertThat(reservation.issuedQuantity()).isEqualByComparingTo("2.00");
        assertThat(inventoryRepository.allMovements().stream()
                .filter(movement -> "issue".equals(movement.type())).count()).isEqualTo(2);
        assertThat(auditsWithAction("spare_part.issued")).hasSize(2);
    }

    @ParameterizedTest
    @ValueSource(ints = {1205, 1213})
    void issueRetryAfterLockFailureReusesFirstSnapshotAndRejectsSecondKey(int lockErrorCode)
            throws Exception {
        long orderId = seedOrder(935L, "accepted", technicianId, operatorId, "overheat");
        long reservationId = reserve(orderId, oilPartId, "2.00",
                "retry-issue-reserve-" + lockErrorCode);
        inventoryRepository.armConcurrentSnapshotBarrier(
                2, true, Set.of("active"), lockErrorCode);
        String path = "/api/reservations/" + reservationId + "/issue";

        List<HttpResponse<String>> responses = runConcurrently(2, index ->
                () -> postJson(path, "{\"quantity\":\"1.00\"}", storekeeperToken,
                        "retry-issue-key-" + lockErrorCode + "-" + index, Map.of()));

        assertThat(responses.stream().filter(response -> response.statusCode() == 200).count())
                .isEqualTo(1);
        List<HttpResponse<String>> conflicts = responses.stream()
                .filter(response -> response.statusCode() == 409).toList();
        assertThat(conflicts).hasSize(1);
        assertThat(json(conflicts.getFirst()).get("code")).isEqualTo("RESERVATION_EXCEEDED");
        ReservationRecord reservation = inventoryRepository.findReservationById(reservationId).orElseThrow();
        assertThat(reservation.status()).isEqualTo("partially_issued");
        assertThat(reservation.issuedQuantity()).isEqualByComparingTo("1.00");
        assertThat(inventoryRepository.findSparePartById(oilPartId).orElseThrow().issuedQuantity())
                .isEqualByComparingTo("1.00");
        assertThat(inventoryRepository.allMovements().stream()
                .filter(movement -> "issue".equals(movement.type())).count()).isEqualTo(1);
        assertThat(auditsWithAction("spare_part.issued")).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(ints = {1205, 1213})
    void returnRetryAfterLockFailureReusesFirstSnapshotAndRejectsSecondKey(int lockErrorCode)
            throws Exception {
        long orderId = seedOrder(936L, "accepted", technicianId, operatorId, "overheat");
        long reservationId = reserve(orderId, oilPartId, "2.00",
                "retry-return-reserve-" + lockErrorCode);
        assertThat(postJson("/api/reservations/" + reservationId + "/issue",
                "{\"quantity\":\"2.00\"}", storekeeperToken,
                "retry-return-setup-issue-" + lockErrorCode, Map.of()).statusCode()).isEqualTo(200);
        inventoryRepository.armConcurrentSnapshotBarrier(
                2, true, Set.of("issued"), lockErrorCode);
        String path = "/api/reservations/" + reservationId + "/return";

        List<HttpResponse<String>> responses = runConcurrently(2, index ->
                () -> postJson(path, "{\"quantity\":\"1.00\"}", storekeeperToken,
                        "retry-return-key-" + lockErrorCode + "-" + index, Map.of()));

        assertThat(responses.stream().filter(response -> response.statusCode() == 200).count())
                .isEqualTo(1);
        List<HttpResponse<String>> conflicts = responses.stream()
                .filter(response -> response.statusCode() == 409).toList();
        assertThat(conflicts).hasSize(1);
        assertThat(json(conflicts.getFirst()).get("code")).isEqualTo("RETURN_EXCEEDED");
        ReservationRecord reservation = inventoryRepository.findReservationById(reservationId).orElseThrow();
        assertThat(reservation.returnedQuantity()).isEqualByComparingTo("1.00");
        assertThat(inventoryRepository.allMovements().stream()
                .filter(movement -> "return".equals(movement.type())).count()).isEqualTo(1);
        assertThat(auditsWithAction("spare_part.returned")).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(ints = {1205, 1213})
    void releaseRetryAfterLockFailureReusesFirstSnapshotAndRejectsSecondKey(int lockErrorCode)
            throws Exception {
        long orderId = seedOrder(937L, "accepted", technicianId, operatorId, "overheat");
        long reservationId = reserve(orderId, oilPartId, "2.00",
                "retry-release-reserve-" + lockErrorCode);
        inventoryRepository.armConcurrentSnapshotBarrier(
                2, true, Set.of("active"), lockErrorCode);
        String path = "/api/reservations/" + reservationId + "/release";

        List<HttpResponse<String>> responses = runConcurrently(2, index ->
                () -> postJson(path, null, supervisorToken,
                        "retry-release-key-" + lockErrorCode + "-" + index, Map.of()));

        assertThat(responses.stream().filter(response -> response.statusCode() == 200).count())
                .isEqualTo(1);
        List<HttpResponse<String>> conflicts = responses.stream()
                .filter(response -> response.statusCode() == 409).toList();
        assertThat(conflicts).hasSize(1);
        assertThat(json(conflicts.getFirst()).get("code")).isEqualTo("INVALID_TRANSITION");
        ReservationRecord reservation = inventoryRepository.findReservationById(reservationId).orElseThrow();
        assertThat(reservation.status()).isEqualTo("released");
        assertThat(inventoryRepository.findSparePartById(oilPartId).orElseThrow().reservedQuantity())
                .isEqualByComparingTo("0.00");
        assertThat(auditsWithAction("spare_part.released")).hasSize(1);
    }

    @Test
    void issueAndReleaseInterleavedWithLockRetryReuseSnapshotsAndOnlyOneWins() throws Exception {
        long orderId = seedOrder(938L, "accepted", technicianId, operatorId, "overheat");
        long reservationId = reserve(orderId, oilPartId, "2.00", "interleave-issue-release-reserve");
        inventoryRepository.armConcurrentSnapshotBarrier(2, true, Set.of("active"), 1205);
        String issuePath = "/api/reservations/" + reservationId + "/issue";
        String releasePath = "/api/reservations/" + reservationId + "/release";

        List<HttpResponse<String>> responses = runConcurrently(2, index -> index == 0
                ? () -> postJson(issuePath, "{\"quantity\":\"1.00\"}", storekeeperToken,
                        "interleave-issue-release-issue", Map.of())
                : () -> postJson(releasePath, null, supervisorToken,
                        "interleave-issue-release-release", Map.of()));

        HttpResponse<String> issueResponse = responses.getFirst();
        HttpResponse<String> releaseResponse = responses.get(1);
        assertThat(List.of(issueResponse.statusCode(), releaseResponse.statusCode()))
                .containsExactlyInAnyOrder(200, 409);
        ReservationRecord reservation = inventoryRepository.findReservationById(reservationId).orElseThrow();
        if (issueResponse.statusCode() == 200) {
            assertThat(json(releaseResponse).get("code")).isEqualTo("INVALID_TRANSITION");
            assertThat(reservation.status()).isEqualTo("partially_issued");
            assertThat(reservation.issuedQuantity()).isEqualByComparingTo("1.00");
            assertThat(auditsWithAction("spare_part.issued")).hasSize(1);
            assertThat(auditsWithAction("spare_part.released")).isEmpty();
        } else {
            assertThat(json(issueResponse).get("code")).isEqualTo("RESERVATION_EXCEEDED");
            assertThat(reservation.status()).isEqualTo("released");
            assertThat(reservation.issuedQuantity()).isEqualByComparingTo("0.00");
            assertThat(auditsWithAction("spare_part.issued")).isEmpty();
            assertThat(auditsWithAction("spare_part.released")).hasSize(1);
        }
        assertThat(inventoryRepository.allMovements().stream()
                .filter(movement -> "issue".equals(movement.type())).count())
                .isEqualTo(issueResponse.statusCode() == 200 ? 1 : 0);
    }

    @Test
    void returnAndReleaseInterleavedWithLockRetryReuseSnapshotsAndOnlyOneWins() throws Exception {
        long orderId = seedOrder(939L, "accepted", technicianId, operatorId, "overheat");
        long reservationId = reserve(orderId, oilPartId, "2.00", "interleave-return-release-reserve");
        assertThat(postJson("/api/reservations/" + reservationId + "/issue",
                "{\"quantity\":\"1.00\"}", storekeeperToken,
                "interleave-return-release-setup", Map.of()).statusCode()).isEqualTo(200);
        inventoryRepository.armConcurrentSnapshotBarrier(
                2, true, Set.of("partially_issued"), 1213);
        String returnPath = "/api/reservations/" + reservationId + "/return";
        String releasePath = "/api/reservations/" + reservationId + "/release";

        List<HttpResponse<String>> responses = runConcurrently(2, index -> index == 0
                ? () -> postJson(returnPath, "{\"quantity\":\"1.00\"}", storekeeperToken,
                        "interleave-return-release-return", Map.of())
                : () -> postJson(releasePath, null, supervisorToken,
                        "interleave-return-release-release", Map.of()));

        HttpResponse<String> returnResponse = responses.getFirst();
        HttpResponse<String> releaseResponse = responses.get(1);
        assertThat(List.of(returnResponse.statusCode(), releaseResponse.statusCode()))
                .containsExactlyInAnyOrder(200, 409);
        ReservationRecord reservation = inventoryRepository.findReservationById(reservationId).orElseThrow();
        if (returnResponse.statusCode() == 200) {
            assertThat(json(releaseResponse).get("code")).isEqualTo("INVALID_TRANSITION");
            assertThat(reservation.status()).isEqualTo("returned");
            assertThat(reservation.returnedQuantity()).isEqualByComparingTo("1.00");
            assertThat(auditsWithAction("spare_part.returned")).hasSize(1);
            assertThat(auditsWithAction("spare_part.released")).isEmpty();
        } else {
            assertThat(json(returnResponse).get("code")).isEqualTo("RETURN_EXCEEDED");
            assertThat(reservation.status()).isEqualTo("released");
            assertThat(reservation.returnedQuantity()).isEqualByComparingTo("0.00");
            assertThat(auditsWithAction("spare_part.returned")).isEmpty();
            assertThat(auditsWithAction("spare_part.released")).hasSize(1);
        }
    }

    @Test
    void issueFirstThenReleaseReturns409ForC15() throws Exception {
        long orderId = seedOrder(933L, "accepted", technicianId, operatorId, "overheat");
        long reservationId = reserve(orderId, oilPartId, "2.00", "f4-c15-reserve");
        HttpResponse<String> issued = postJson("/api/reservations/" + reservationId + "/issue",
                "{\"quantity\":\"2.00\"}", storekeeperToken, "f4-c15-issue-0001", Map.of());
        assertThat(issued.statusCode()).isEqualTo(200);
        HttpResponse<String> released = postJson("/api/reservations/" + reservationId + "/release",
                null, supervisorToken, "f4-c15-release-0001", Map.of());
        assertThat(released.statusCode()).isEqualTo(409);
        assertThat(json(released).get("code")).isEqualTo("INVALID_TRANSITION");
        assertThat(inventoryRepository.findReservationById(reservationId).orElseThrow().status())
                .isEqualTo("issued");
        assertThat(inventoryRepository.findSparePartById(oilPartId).orElseThrow().reservedQuantity())
                .isEqualByComparingTo("0.00");
        assertThat(auditsWithAction("spare_part.released")).isEmpty();
    }

    @Test
    void duplicateReturnOnSameReservationReturns409ForC16() throws Exception {
        long orderId = seedOrder(934L, "accepted", technicianId, operatorId, "overheat");
        long reservationId = reserve(orderId, oilPartId, "1.00", "f4-c16-reserve");
        assertThat(postJson("/api/reservations/" + reservationId + "/issue",
                "{\"quantity\":\"1.00\"}", storekeeperToken, "f4-c16-issue-0001", Map.of())
                .statusCode()).isEqualTo(200);
        String returnPath = "/api/reservations/" + reservationId + "/return";
        assertThat(postJson(returnPath, "{\"quantity\":\"1.00\"}", storekeeperToken,
                "f4-c16-return-0001", Map.of()).statusCode()).isEqualTo(200);
        HttpResponse<String> second = postJson(returnPath, "{\"quantity\":\"1.00\"}", storekeeperToken,
                "f4-c16-return-0002", Map.of());
        assertThat(second.statusCode()).isEqualTo(409);
        assertThat(json(second).get("code")).isEqualTo("RETURN_EXCEEDED");
        assertThat(inventoryRepository.findReservationById(reservationId).orElseThrow().status())
                .isEqualTo("returned");
        assertThat(inventoryRepository.allMovements().stream()
                .filter(movement -> "return".equals(movement.type())).count()).isEqualTo(1);
        assertThat(auditsWithAction("spare_part.returned")).hasSize(1);
    }

    private long seedOrder(long id, String status, Long assignedTo, Long reporterId, String faultTypeCode) {
        workOrderRepository.seedExistingOrder(new WorkOrderRecord(
                id, "WO-20261217-" + String.format("%04d", id), EQUIPMENT_ID, "air_compressor",
                "A", "manual_report", faultTypeCode, null, "urgent", status,
                "CP 工单", "种子工单", false, reporterId, T0));
        workOrderRepository.seedActionState(id, assignedTo, supervisorId, T0, T0, T0);
        return id;
    }

    private long reserve(long workOrderId, long partId, String quantity, String key) throws Exception {
        HttpResponse<String> response = postJson("/api/work-orders/" + workOrderId + "/reservations",
                "{\"part_id\":" + partId + ",\"quantity\":\"" + quantity + "\"}",
                technicianToken, key, Map.of());
        assertThat(response.statusCode()).isEqualTo(201);
        return ((Number) json(response).get("id")).longValue();
    }

    private List<HttpResponse<String>> runConcurrently(int count,
            java.util.function.IntFunction<Callable<HttpResponse<String>>> taskFactory) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(count);
        try {
            CountDownLatch ready = new CountDownLatch(count);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<HttpResponse<String>>> futures = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                Callable<HttpResponse<String>> action = taskFactory.apply(i);
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await(5, TimeUnit.SECONDS);
                    return action.call();
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<HttpResponse<String>> responses = new ArrayList<>();
            for (Future<HttpResponse<String>> future : futures) {
                responses.add(future.get(30, TimeUnit.SECONDS));
            }
            return responses;
        } finally {
            pool.shutdownNow();
        }
    }

    private List<AuditEntry> auditsWithAction(String action) {
        return auditRecorder.entries().stream()
                .filter(entry -> entry.action().equals(action))
                .toList();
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

    @SuppressWarnings("unchecked")
    private Map<String, Object> json(HttpResponse<String> response) {
        return jsonMapper.readValue(response.body(), Map.class);
    }

    static final class BarrierInventoryRepository extends InMemoryInventoryRepository {

        private volatile CountDownLatch snapshotBarrier;
        private volatile boolean serializeFirstWriter;
        private volatile Set<String> barrierStatuses = Set.of("active");
        private volatile int injectedLockErrorCode;
        private final AtomicBoolean injectedFailureConsumed = new AtomicBoolean();
        private final AtomicInteger lockEntries = new AtomicInteger();
        private volatile CountDownLatch firstWriteDone = new CountDownLatch(1);

        void armConcurrentSnapshotBarrier(int parties, boolean serializeWriter) {
            armConcurrentSnapshotBarrier(parties, serializeWriter, Set.of("active"), 0);
        }

        void armConcurrentSnapshotBarrier(int parties, boolean serializeWriter,
                                          Set<String> statuses, int lockErrorCode) {
            snapshotBarrier = new CountDownLatch(parties);
            serializeFirstWriter = serializeWriter;
            barrierStatuses = Set.copyOf(statuses);
            injectedLockErrorCode = lockErrorCode;
            injectedFailureConsumed.set(false);
            lockEntries.set(0);
            firstWriteDone = new CountDownLatch(1);
        }

        @Override
        public Optional<ReservationRecord> findReservationById(long id) {
            Optional<ReservationRecord> snapshot = super.findReservationById(id);
            CountDownLatch barrier = snapshotBarrier;
            if (barrier != null && snapshot.isPresent()
                    && barrierStatuses.contains(snapshot.get().status())) {
                barrier.countDown();
                try {
                    if (!barrier.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("snapshot barrier timeout");
                    }
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("interrupted at snapshot barrier", exception);
                }
            }
            return snapshot;
        }

        @Override
        public Optional<ReservationRecord> lockReservationById(long id) {
            if (serializeFirstWriter && lockEntries.incrementAndGet() == 2) {
                try {
                    if (!firstWriteDone.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("reservation row lock wait timeout");
                    }
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("interrupted at reservation row lock", exception);
                }
                if (injectedLockErrorCode > 0 && injectedFailureConsumed.compareAndSet(false, true)) {
                    throw injectedLockFailure(injectedLockErrorCode);
                }
            }
            return super.lockReservationById(id);
        }

        private static DeadlockLoserDataAccessException injectedLockFailure(int errorCode) {
            String sqlState = errorCode == 1213 ? "40001" : "HY000";
            return new DeadlockLoserDataAccessException("injected lock failure",
                    new SQLException("injected lock failure", sqlState, errorCode));
        }

        @Override
        public int issueReservation(long reservationId, BigDecimal quantity, Instant updatedAt) {
            int updated = super.issueReservation(reservationId, quantity, updatedAt);
            if (updated == 1) {
                firstWriteDone.countDown();
            }
            return updated;
        }

        @Override
        public int returnReservation(long reservationId, BigDecimal quantity,
                                     BigDecimal releaseRemaining, Instant updatedAt) {
            int updated = super.returnReservation(reservationId, quantity, releaseRemaining, updatedAt);
            if (updated == 1) {
                firstWriteDone.countDown();
            }
            return updated;
        }

        @Override
        public int releaseReservation(long reservationId, BigDecimal remainingQuantity, Instant updatedAt) {
            int updated = super.releaseReservation(reservationId, remainingQuantity, updatedAt);
            if (updated == 1) {
                firstWriteDone.countDown();
            }
            return updated;
        }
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
        BarrierInventoryRepository barrierInventoryRepository() {
            return new BarrierInventoryRepository();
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
