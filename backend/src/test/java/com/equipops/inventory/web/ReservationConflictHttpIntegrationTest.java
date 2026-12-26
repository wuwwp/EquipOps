package com.equipops.inventory.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.net.http.HttpResponse;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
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
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.equipops.catalog.CatalogRepository.EquipmentRecord;
import com.equipops.catalog.CatalogRepository.FaultTypeDetailRecord;
import com.equipops.inventory.InventoryRepository.ReservationRecord;
import com.equipops.inventory.InventoryRepository.SparePartRecord;
import com.equipops.shared.audit.AuditEntry;
import com.equipops.shared.idempotency.IdempotencyClaimRequest;
import com.equipops.shared.idempotency.IdempotencyClaimResult;
import com.equipops.shared.security.Role;
import com.equipops.testsupport.HttpTestSupport;
import com.equipops.testsupport.InMemoryCatalogRepository;
import com.equipops.testsupport.InMemoryDowntimeRepository;
import com.equipops.testsupport.InMemoryIdempotencyStore;
import com.equipops.testsupport.InMemoryIntakeRepository;
import com.equipops.testsupport.InMemoryInventoryRepository;
import com.equipops.testsupport.InMemoryPermitRepository;
import com.equipops.testsupport.InMemoryRepairRepository;
import com.equipops.testsupport.InMemoryUserRepository;
import com.equipops.testsupport.InMemoryWorkOrderQueryRepository;
import com.equipops.testsupport.InMemoryWorkOrderRepository;
import com.equipops.testsupport.MutableClock;
import com.equipops.testsupport.RecordingAuditRecorder;
import com.equipops.testsupport.TestTransactionRunner;
import com.equipops.workorder.WorkOrderRepository.WorkOrderRecord;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                        + "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration,"
                        + "com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration",
                "JWT_SECRET=test-reservation-conflict-jwt-secret-at-least-32-bytes"
        })
@Import(ReservationConflictHttpIntegrationTest.TestConfig.class)
class ReservationConflictHttpIntegrationTest extends HttpTestSupport {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");
    private static final long EQUIPMENT_ID = 100L;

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
    private GatedIdempotencyStore idempotencyStore;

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
        operatorId = addUser("operator1", "演示操作工", Role.OPERATOR, "workshop_1");
        technicianId = addUser("technician1", "演示维修工", Role.TECHNICIAN, "workshop_1");
        supervisorId = addUser("supervisor1", "演示维修主管", Role.SUPERVISOR, null);
        storekeeperId = addUser("storekeeper1", "演示备件员", Role.STOREKEEPER, null);
        operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        technicianToken = token(technicianId, "technician1", Role.TECHNICIAN, "workshop_1");
        supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        storekeeperToken = token(storekeeperId, "storekeeper1", Role.STOREKEEPER, null);
        catalogRepository.addEquipment(new EquipmentRecord(EQUIPMENT_ID, "CP-01-001", "1号空压机", "air_compressor", "workshop_1",
                "动力站房", "A", "running", LocalDate.of(2024, 1, 15), T0, T0));
        catalogRepository.addFaultType(new FaultTypeDetailRecord("overheat", "排气温度高", "urgent", "air_compressor",
                List.of("E057", "高温", "排气温度高")), true);
        oilPartId = inventoryRepository.addSparePart("SP-OIL-001", "空压机油", "20L/桶", "桶", "备件库",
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
        String path = reservationPath(reservationId, "issue");
        List<HttpResponse<String>> responses = runConcurrently(2, index ->
                () -> postJson(path, "{\"quantity\":\"1.00\"}", storekeeperToken, "f4-issue-key-" + index, Map.of()));
        assertOneSuccessOneConflict(responses, "RESERVATION_EXCEEDED");
        assertSinglePartialIssueCommitted(reservationId);
        assertPartQty(oilPartId, "issued", "1.00", "reserved", "1.00", "on_hand", "2.00");
    }

    @Test
    void issueBlockedAtClaimAfterFirstSnapshotOnlyOneConcurrentPartialIssueWins() throws Exception {
        long orderId = seedOrder(940L, "accepted", technicianId, operatorId, "overheat");
        long reservationId = reserve(orderId, oilPartId, "2.00", "claim-gate-reserve");
        String path = reservationPath(reservationId, "issue");
        HttpResponse<String> second = runBlockedAtClaim("claim-gate-issue-B", 0,
                () -> postJson(path, "{\"quantity\":\"1.00\"}", storekeeperToken, "claim-gate-issue-B", Map.of()),
                () -> postJson(path, "{\"quantity\":\"1.00\"}", storekeeperToken, "claim-gate-issue-A", Map.of()));
        assertError(second, 409, "RESERVATION_EXCEEDED");
        assertSinglePartialIssueCommitted(reservationId);
        assertThat(idempotencyStore.allRecords()).noneMatch(record -> record.idempotencyKey().equals("claim-gate-issue-B"));
        assertThat(idempotencyStore.allRecords()).anyMatch(record -> record.idempotencyKey().equals("claim-gate-issue-A")
                        && "completed".equals(record.state()));
    }

    private record BlockedGateScenario(String label, long orderId, boolean claimGate, int lockErrorCode) {
        @Override
        public String toString() {
            return label;
        }
    }

    private static List<BlockedGateScenario> blockedGateScenarios() {
        return List.of(new BlockedGateScenario("claim-1205", 941L, true, 1205),
                new BlockedGateScenario("claim-1213", 941L, true, 1213),
                new BlockedGateScenario("lock-1205", 942L, false, 1205),
                new BlockedGateScenario("lock-1213", 942L, false, 1213));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("blockedGateScenarios")
    void issueBlockedAtGateDuringLockRetryAfterFirstSnapshotOnlyOneWins(BlockedGateScenario scenario) throws Exception {
        long orderId = seedOrder(scenario.orderId(), "accepted", technicianId, operatorId, "overheat");
        String prefix = scenario.claimGate() ? "claim-lock-failure" : "business-lock-failure";
        long reservationId = reserve(orderId, oilPartId, "2.00", prefix + "-reserve-" + scenario.lockErrorCode());
        String path = reservationPath(reservationId, "issue");
        String blockedKey = prefix + "-B-" + scenario.lockErrorCode();
        Callable<HttpResponse<String>> blocked = () -> postJson(path, "{\"quantity\":\"1.00\"}",
                storekeeperToken, blockedKey, Map.of());
        Callable<HttpResponse<String>> winner = () -> postJson(path, "{\"quantity\":\"1.00\"}",
                storekeeperToken, prefix + "-A-" + scenario.lockErrorCode(), Map.of());
        HttpResponse<String> second = scenario.claimGate()
                ? runBlockedAtClaim(blockedKey, scenario.lockErrorCode(), blocked, winner)
                : runBlockedAtLockGate(scenario.lockErrorCode(), blocked, winner);
        assertError(second, 409, "RESERVATION_EXCEEDED");
        assertSinglePartialIssueCommitted(reservationId);
        assertThat(idempotencyStore.allRecords()).noneMatch(record -> record.idempotencyKey().equals(blockedKey));
        if (scenario.claimGate()) {
            assertThat(idempotencyStore.allRecords()).anyMatch(record -> record.idempotencyKey()
                            .equals(prefix + "-A-" + scenario.lockErrorCode())
                            && "completed".equals(record.state()));
        }
    }

    @Test
    void returnBlockedAtClaimAfterReleaseCommitsConflictsOnFixedSnapshot() throws Exception {
        long orderId = seedOrder(943L, "accepted", technicianId, operatorId, "overheat");
        long reservationId = reserve(orderId, oilPartId, "2.00", "return-release-reserve");
        assertStatus(issue(reservationId, "1.00", "return-release-setup-issue"), 200);
        HttpResponse<String> returnResponse = runBlockedAtClaim("return-release-blocked-return", 0,
                () -> postJson(reservationPath(reservationId, "return"), "{\"quantity\":\"1.00\"}",
                        storekeeperToken, "return-release-blocked-return", Map.of()),
                () -> postJson(reservationPath(reservationId, "release"), null, supervisorToken,
                        "return-release-wins-release", Map.of()));
        assertError(returnResponse, 409, "RETURN_EXCEEDED");
        assertReservationState(reservationId, "status", "released", "issued", "1.00", "returned", "0.00");
        assertThat(movementCount("return")).isZero();
        assertThat(auditsWithAction("spare_part.released")).hasSize(1);
        assertThat(auditsWithAction("spare_part.returned")).isEmpty();
    }

    @Test
    void releaseBlockedAtClaimAfterIssueCommitsConflictsOnFixedSnapshot() throws Exception {
        long orderId = seedOrder(944L, "accepted", technicianId, operatorId, "overheat");
        long reservationId = reserve(orderId, oilPartId, "2.00", "release-issue-reserve");
        HttpResponse<String> releaseResponse = runBlockedAtClaim("release-issue-blocked-release", 0,
                () -> postJson(reservationPath(reservationId, "release"), null, supervisorToken,
                        "release-issue-blocked-release", Map.of()),
                () -> postJson(reservationPath(reservationId, "issue"), "{\"quantity\":\"1.00\"}",
                        storekeeperToken, "release-issue-wins-issue", Map.of()));
        assertError(releaseResponse, 409, "INVALID_TRANSITION");
        assertSinglePartialIssueCommitted(reservationId);
        assertThat(auditsWithAction("spare_part.released")).isEmpty();
    }

    @Test
    void completedKeyReplayKeepsPriorityAfterLaterProgressChanges() throws Exception {
        long orderId = seedOrder(945L, "accepted", technicianId, operatorId, "overheat");
        long reservationId = reserve(orderId, oilPartId, "2.00", "replay-progress-reserve");
        String path = reservationPath(reservationId, "issue");
        String body = "{\"quantity\":\"1.00\"}";
        HttpResponse<String> first = postJson(path, body, storekeeperToken, "replay-progress-key-0001", Map.of());
        assertStatus(first, 200);
        assertStatus(issue(reservationId, "1.00", "replay-progress-key-0002"), 200);
        assertReservationState(reservationId, "status", "issued", "issued", "2.00");
        HttpResponse<String> replay = postJson(path, body, storekeeperToken, "replay-progress-key-0001", Map.of());
        assertStatus(replay, 200);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(replay)).isEqualTo(json(first));
        assertThat(movementCount("issue")).isEqualTo(2);
        assertThat(auditsWithAction("spare_part.issued")).hasSize(2);
    }

    @Test
    void sequentialPartialIssuesOnSameReservationBothSucceed() throws Exception {
        long orderId = seedOrder(932L, "accepted", technicianId, operatorId, "overheat");
        long reservationId = reserve(orderId, oilPartId, "2.00", "f4-seq-reserve");
        assertStatus(issue(reservationId, "1.00", "f4-seq-issue-0001"), 200);
        assertStatus(issue(reservationId, "1.00", "f4-seq-issue-0002"), 200);
        assertReservationState(reservationId, "status", "issued", "issued", "2.00");
        assertThat(movementCount("issue")).isEqualTo(2);
        assertThat(auditsWithAction("spare_part.issued")).hasSize(2);
    }

    @ParameterizedTest
    @ValueSource(ints = {1205, 1213})
    void issueRetryAfterLockFailureReusesFirstSnapshotAndRejectsSecondKey(int lockErrorCode) throws Exception {
        long orderId = seedOrder(935L, "accepted", technicianId, operatorId, "overheat");
        long reservationId = reserve(orderId, oilPartId, "2.00", "retry-issue-reserve-" + lockErrorCode);
        String path = reservationPath(reservationId, "issue");
        List<HttpResponse<String>> responses = runLockRetryRace(lockErrorCode, Set.of("active"),
                path, "{\"quantity\":\"1.00\"}", storekeeperToken, "retry-issue-key-");
        assertOneSuccessOneConflict(responses, "RESERVATION_EXCEEDED");
        assertReservationState(reservationId, "status", "partially_issued", "issued", "1.00");
        assertPartQty(oilPartId, "issued", "1.00");
        assertThat(movementCount("issue")).isEqualTo(1);
        assertThat(auditsWithAction("spare_part.issued")).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(ints = {1205, 1213})
    void returnRetryAfterLockFailureReusesFirstSnapshotAndRejectsSecondKey(int lockErrorCode) throws Exception {
        long orderId = seedOrder(936L, "accepted", technicianId, operatorId, "overheat");
        long reservationId = reserve(orderId, oilPartId, "2.00", "retry-return-reserve-" + lockErrorCode);
        assertStatus(postJson(reservationPath(reservationId, "issue"), "{\"quantity\":\"2.00\"}",
                storekeeperToken, "retry-return-setup-issue-" + lockErrorCode, Map.of()), 200);
        String path = reservationPath(reservationId, "return");
        List<HttpResponse<String>> responses = runLockRetryRace(lockErrorCode, Set.of("issued"),
                path, "{\"quantity\":\"1.00\"}", storekeeperToken, "retry-return-key-");
        assertOneSuccessOneConflict(responses, "RETURN_EXCEEDED");
        assertReservationState(reservationId, "returned", "1.00");
        assertThat(movementCount("return")).isEqualTo(1);
        assertThat(auditsWithAction("spare_part.returned")).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(ints = {1205, 1213})
    void releaseRetryAfterLockFailureReusesFirstSnapshotAndRejectsSecondKey(int lockErrorCode) throws Exception {
        long orderId = seedOrder(937L, "accepted", technicianId, operatorId, "overheat");
        long reservationId = reserve(orderId, oilPartId, "2.00", "retry-release-reserve-" + lockErrorCode);
        String path = reservationPath(reservationId, "release");
        List<HttpResponse<String>> responses = runLockRetryRace(lockErrorCode, Set.of("active"),
                path, null, supervisorToken, "retry-release-key-");
        assertOneSuccessOneConflict(responses, "INVALID_TRANSITION");
        assertReservationState(reservationId, "status", "released");
        assertPartQty(oilPartId, "reserved", "0.00");
        assertThat(auditsWithAction("spare_part.released")).hasSize(1);
    }

    @Test
    void issueAndReleaseInterleavedWithLockRetryReuseSnapshotsAndOnlyOneWins() throws Exception {
        long orderId = seedOrder(938L, "accepted", technicianId, operatorId, "overheat");
        long reservationId = reserve(orderId, oilPartId, "2.00", "interleave-issue-release-reserve");
        inventoryRepository.armConcurrentSnapshotBarrier(2, true, Set.of("active"), 1205);
        String issuePath = reservationPath(reservationId, "issue");
        String releasePath = reservationPath(reservationId, "release");
        List<HttpResponse<String>> responses = runConcurrently(2, index -> index == 0
                ? () -> postJson(issuePath, "{\"quantity\":\"1.00\"}", storekeeperToken,
                        "interleave-issue-release-issue", Map.of())
                : () -> postJson(releasePath, null, supervisorToken, "interleave-issue-release-release", Map.of()));
        HttpResponse<String> issueResponse = responses.getFirst();
        HttpResponse<String> releaseResponse = responses.get(1);
        assertThat(List.of(issueResponse.statusCode(), releaseResponse.statusCode())).containsExactlyInAnyOrder(200, 409);
        if (issueResponse.statusCode() == 200) {
            assertThat(json(releaseResponse).get("code")).isEqualTo("INVALID_TRANSITION");
            assertReservationState(reservationId, "status", "partially_issued", "issued", "1.00");
            assertThat(auditsWithAction("spare_part.issued")).hasSize(1);
            assertThat(auditsWithAction("spare_part.released")).isEmpty();
        } else {
            assertThat(json(issueResponse).get("code")).isEqualTo("RESERVATION_EXCEEDED");
            assertReservationState(reservationId, "status", "released", "issued", "0.00");
            assertThat(auditsWithAction("spare_part.issued")).isEmpty();
            assertThat(auditsWithAction("spare_part.released")).hasSize(1);
        }
        assertThat(movementCount("issue")).isEqualTo(issueResponse.statusCode() == 200 ? 1 : 0);
    }

    @Test
    void returnAndReleaseInterleavedWithLockRetryReuseSnapshotsAndOnlyOneWins() throws Exception {
        long orderId = seedOrder(939L, "accepted", technicianId, operatorId, "overheat");
        long reservationId = reserve(orderId, oilPartId, "2.00", "interleave-return-release-reserve");
        assertStatus(issue(reservationId, "1.00", "interleave-return-release-setup"), 200);
        inventoryRepository.armConcurrentSnapshotBarrier(2, true, Set.of("partially_issued"), 1213);
        String returnPath = reservationPath(reservationId, "return");
        String releasePath = reservationPath(reservationId, "release");
        List<HttpResponse<String>> responses = runConcurrently(2, index -> index == 0
                ? () -> postJson(returnPath, "{\"quantity\":\"1.00\"}", storekeeperToken,
                        "interleave-return-release-return", Map.of())
                : () -> postJson(releasePath, null, supervisorToken, "interleave-return-release-release", Map.of()));
        HttpResponse<String> returnResponse = responses.getFirst();
        HttpResponse<String> releaseResponse = responses.get(1);
        assertThat(List.of(returnResponse.statusCode(), releaseResponse.statusCode())).containsExactlyInAnyOrder(200, 409);
        if (returnResponse.statusCode() == 200) {
            assertThat(json(releaseResponse).get("code")).isEqualTo("INVALID_TRANSITION");
            assertReservationState(reservationId, "status", "returned", "returned", "1.00");
            assertThat(auditsWithAction("spare_part.returned")).hasSize(1);
            assertThat(auditsWithAction("spare_part.released")).isEmpty();
        } else {
            assertThat(json(returnResponse).get("code")).isEqualTo("RETURN_EXCEEDED");
            assertReservationState(reservationId, "status", "released", "returned", "0.00");
            assertThat(auditsWithAction("spare_part.returned")).isEmpty();
            assertThat(auditsWithAction("spare_part.released")).hasSize(1);
        }
    }

    private record MissingReservationScenario(String label, long orderId, String operation, String setupIssueQuantity,
            String body, boolean supervisor, String quantityField, String expectedStatus,
            String movementType, String auditAction) {
        @Override
        public String toString() {
            return label;
        }
    }

    private static List<MissingReservationScenario> missingReservationScenarios() {
        return List.of(new MissingReservationScenario("issue", 950L, "issue", null,
                        "{\"quantity\":\"1.00\"}", false, "issued", null,
                        "issue", "spare_part.issued"),
                new MissingReservationScenario("return", 951L, "return", "2.00",
                        "{\"quantity\":\"1.00\"}", false, "returned", null,
                        "return", "spare_part.returned"),
                new MissingReservationScenario("release", 952L, "release", null,
                        null, true, null, "released", null, "spare_part.released"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("missingReservationScenarios")
    void missingReservationKeepsConflictAndReplayPriorityOverNotFound(MissingReservationScenario scenario) throws Exception {
        long orderId = seedOrder(scenario.orderId(), "accepted", technicianId, operatorId, "overheat");
        String prefix = "missing-" + scenario.label();
        long reservationId = reserve(orderId, oilPartId, "2.00", prefix + "-reserve");
        if (scenario.setupIssueQuantity() != null) {
            assertStatus(postJson(reservationPath(reservationId, "issue"),
                    mutationBody(scenario.setupIssueQuantity()), storekeeperToken,
                    prefix + "-setup-issue", Map.of()), 200);
        }
        String token = scenario.supervisor() ? supervisorToken : storekeeperToken;
        String path = reservationPath(reservationId, scenario.operation());
        String missingPath = "/api/reservations/987654321/" + scenario.operation();
        String key = prefix + "-success-key";
        HttpResponse<String> first = postJson(path, scenario.body(), token, key, Map.of());
        assertStatus(first, 200);
        int auditsAfterSuccess = auditRecorder.entries().size();
        HttpResponse<String> conflict = postJson(missingPath, scenario.body(), token, key, Map.of());
        assertError(conflict, 409, "IDEMPOTENCY_KEY_CONFLICT");
        assertMissingReservationEffect(scenario, reservationId, auditsAfterSuccess);
        String newKey = prefix + "-new-key";
        assertError(postJson(missingPath, scenario.body(), token, newKey, Map.of()), 404, "NOT_FOUND");
        assertThat(idempotencyStore.allRecords()).noneMatch(record -> record.idempotencyKey().equals(newKey));
        assertMissingReservationEffect(scenario, reservationId, auditsAfterSuccess);
        HttpResponse<String> replay = postJson(path, scenario.body(), token, key, Map.of());
        assertStatus(replay, 200);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(replay)).isEqualTo(json(first));
        assertMissingReservationEffect(scenario, reservationId, auditsAfterSuccess);
    }

    private void assertMissingReservationEffect(MissingReservationScenario scenario, long reservationId, int auditsAfterSuccess) {
        if (scenario.quantityField() != null) {
            assertReservationState(reservationId, scenario.quantityField(), "1.00");
        }
        if (scenario.expectedStatus() != null) {
            assertReservationState(reservationId, "status", scenario.expectedStatus());
        }
        if (scenario.movementType() != null) {
            assertThat(movementCount(scenario.movementType())).isEqualTo(1);
        }
        assertThat(auditsWithAction(scenario.auditAction())).hasSize(1);
        assertThat(auditRecorder.entries()).hasSize(auditsAfterSuccess);
    }

    @Test
    void issueFirstThenReleaseReturns409ForC15() throws Exception {
        long orderId = seedOrder(933L, "accepted", technicianId, operatorId, "overheat");
        long reservationId = reserve(orderId, oilPartId, "2.00", "f4-c15-reserve");
        assertStatus(postJson(reservationPath(reservationId, "issue"), mutationBody("2.00"),
                storekeeperToken, "f4-c15-issue-0001", Map.of()), 200);
        assertError(postJson(reservationPath(reservationId, "release"), null, supervisorToken,
                "f4-c15-release-0001", Map.of()), 409, "INVALID_TRANSITION");
        assertReservationState(reservationId, "status", "issued");
        assertPartQty(oilPartId, "reserved", "0.00");
        assertThat(auditsWithAction("spare_part.released")).isEmpty();
    }

    @Test
    void duplicateReturnOnSameReservationReturns409ForC16() throws Exception {
        long orderId = seedOrder(934L, "accepted", technicianId, operatorId, "overheat");
        long reservationId = reserve(orderId, oilPartId, "1.00", "f4-c16-reserve");
        assertStatus(issue(reservationId, "1.00", "f4-c16-issue-0001"), 200);
        String returnPath = reservationPath(reservationId, "return");
        assertStatus(postJson(returnPath, mutationBody("1.00"), storekeeperToken, "f4-c16-return-0001", Map.of()), 200);
        assertError(postJson(returnPath, mutationBody("1.00"), storekeeperToken,
                "f4-c16-return-0002", Map.of()), 409, "RETURN_EXCEEDED");
        assertReservationState(reservationId, "status", "returned");
        assertThat(movementCount("return")).isEqualTo(1);
        assertThat(auditsWithAction("spare_part.returned")).hasSize(1);
    }

    private void assertSinglePartialIssueCommitted(long reservationId) {
        assertReservationState(reservationId, "status", "partially_issued", "issued", "1.00");
        assertThat(movementCount("issue")).isEqualTo(1);
        assertThat(auditsWithAction("spare_part.issued")).hasSize(1);
    }

    private HttpResponse<String> runBlockedAtClaim(String blockedKey, int lockErrorCode,
            Callable<HttpResponse<String>> blockedRequest,
            Callable<HttpResponse<String>> concurrentRequest) throws Exception {
        idempotencyStore.armClaimGate(blockedKey, lockErrorCode);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<HttpResponse<String>> blocked = pool.submit(blockedRequest);
            assertThat(idempotencyStore.awaitGateEntered()).isTrue();
            HttpResponse<String> first = concurrentRequest.call();
            assertStatus(first, 200);
            idempotencyStore.releaseGate();
            return blocked.get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
            idempotencyStore.disarm();
        }
    }

    private HttpResponse<String> runBlockedAtLockGate(int lockErrorCode, Callable<HttpResponse<String>> blockedRequest,
            Callable<HttpResponse<String>> concurrentRequest) throws Exception {
        inventoryRepository.armLockGate(lockErrorCode);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<HttpResponse<String>> blocked = pool.submit(blockedRequest);
            assertThat(inventoryRepository.awaitLockGateEntered()).isTrue();
            HttpResponse<String> first = concurrentRequest.call();
            assertStatus(first, 200);
            inventoryRepository.releaseLockGate();
            return blocked.get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
            inventoryRepository.disarmLockGate();
        }
    }

    private List<HttpResponse<String>> runLockRetryRace(int lockErrorCode,
            Set<String> barrierStatuses, String path, String body, String token, String keyPrefix)
            throws Exception {
        inventoryRepository.armConcurrentSnapshotBarrier(2, true, barrierStatuses, lockErrorCode);
        return runConcurrently(2, index -> () -> postJson(path, body, token, keyPrefix + lockErrorCode + "-" + index, Map.of()));
    }

    private List<HttpResponse<String>> assertOneSuccessOneConflict(List<HttpResponse<String>> responses, String conflictCode) {
        assertThat(statusResponses(responses, 200)).hasSize(1);
        List<HttpResponse<String>> conflicts = statusResponses(responses, 409);
        assertThat(conflicts).hasSize(1);
        assertThat(json(conflicts.getFirst()).get("code")).isEqualTo(conflictCode);
        return conflicts;
    }

    private static List<HttpResponse<String>> statusResponses(List<HttpResponse<String>> responses, int status) {
        return responses.stream().filter(response -> response.statusCode() == status).toList();
    }

    private HttpResponse<String> issue(long reservationId, String quantity, String key) throws Exception {
        return postJson(reservationPath(reservationId, "issue"), mutationBody(quantity), storekeeperToken, key, Map.of());
    }

    private static String reservationPath(long reservationId, String action) {
        return "/api/reservations/" + reservationId + "/" + action;
    }

    private static String mutationBody(String quantity) {
        return "{\"quantity\":\"" + quantity + "\"}";
    }

    private void assertStatus(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).isEqualTo(status);
    }

    private SparePartRecord part(long id) {
        return inventoryRepository.findSparePartById(id).orElseThrow();
    }

    private ReservationRecord reservation(long id) {
        return inventoryRepository.findReservationById(id).orElseThrow();
    }

    private long movementCount(String type) {
        return inventoryRepository.allMovements().stream().filter(movement -> type.equals(movement.type())).count();
    }

    private void assertPartQty(long partId, String... fieldValues) {
        SparePartRecord part = part(partId);
        for (int index = 0; index < fieldValues.length; index += 2) {
            String field = fieldValues[index];
            BigDecimal actual = switch (field) {
                case "on_hand" -> part.onHandQuantity();
                case "reserved" -> part.reservedQuantity();
                case "issued" -> part.issuedQuantity();
                default -> throw new IllegalArgumentException("unknown part field " + field);
            };
            assertThat(actual).as("part %d %s", partId, field).isEqualByComparingTo(fieldValues[index + 1]);
        }
    }

    private void assertReservationState(long reservationId, String... fieldValues) {
        ReservationRecord reservation = reservation(reservationId);
        for (int index = 0; index < fieldValues.length; index += 2) {
            String field = fieldValues[index];
            String expected = fieldValues[index + 1];
            switch (field) {
                case "status" -> assertThat(reservation.status()).as("reservation %d status", reservationId).isEqualTo(expected);
                case "issued" -> assertThat(reservation.issuedQuantity()).isEqualByComparingTo(expected);
                case "returned" -> assertThat(reservation.returnedQuantity()).isEqualByComparingTo(expected);
                default -> throw new IllegalArgumentException("unknown reservation field " + field);
            }
        }
    }

    private long addUser(String username, String displayName, Role role, String workshop) {
        return userRepository.addUser(username, displayName, "DemoPass123", role, workshop, true);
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
        assertStatus(response, 201);
        return longValue(json(response), "id");
    }

    private List<AuditEntry> auditsWithAction(String action) {
        return auditRecorder.entries().stream().filter(entry -> entry.action().equals(action)).toList();
    }

    static final class GatedIdempotencyStore extends InMemoryIdempotencyStore {
        private volatile String gatedKey;
        private volatile int gateLockErrorCode;
        private volatile CountDownLatch gateEntered = new CountDownLatch(1);
        private volatile CountDownLatch gateRelease = new CountDownLatch(1);
        private final AtomicBoolean gateConsumed = new AtomicBoolean();

        void armClaimGate(String idempotencyKey, int lockErrorCode) {
            gatedKey = idempotencyKey;
            gateLockErrorCode = lockErrorCode;
            gateEntered = new CountDownLatch(1);
            gateRelease = new CountDownLatch(1);
            gateConsumed.set(false);
        }

        void disarm() {
            gatedKey = null;
            gateLockErrorCode = 0;
            gateRelease.countDown();
        }
        boolean awaitGateEntered() throws InterruptedException { return gateEntered.await(5, TimeUnit.SECONDS); }
        void releaseGate() { gateRelease.countDown(); }
        @Override
        public IdempotencyClaimResult claim(IdempotencyClaimRequest request) {
            String key = gatedKey;
            if (key != null && key.equals(request.idempotencyKey()) && gateConsumed.compareAndSet(false, true)) {
                gateEntered.countDown();
                try {
                    if (!gateRelease.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("idempotency claim gate timeout");
                    }
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("interrupted at idempotency claim gate", exception);
                }
                if (gateLockErrorCode > 0) {
                    throw injectedLockFailure(gateLockErrorCode);
                }
            }
            return super.claim(request);
        }

        private static DeadlockLoserDataAccessException injectedLockFailure(int errorCode) {
            String sqlState = errorCode == 1213 ? "40001" : "HY000";
            return new DeadlockLoserDataAccessException("injected claim lock failure",
                    new SQLException("injected claim lock failure", sqlState, errorCode));
        }
    }

    static final class BarrierInventoryRepository extends InMemoryInventoryRepository {

        private volatile CountDownLatch snapshotBarrier;
        private volatile boolean serializeFirstWriter;
        private volatile Set<String> barrierStatuses = Set.of("active");
        private volatile int injectedLockErrorCode;
        private final AtomicBoolean injectedFailureConsumed = new AtomicBoolean();
        private final AtomicInteger lockEntries = new AtomicInteger();
        private volatile CountDownLatch firstWriteDone = new CountDownLatch(1);
        private final AtomicBoolean lockGateArmed = new AtomicBoolean();
        private volatile int lockGateErrorCode;
        private volatile CountDownLatch lockGateEntered = new CountDownLatch(1);
        private volatile CountDownLatch lockGateRelease = new CountDownLatch(1);

        @Override
        public void clear() {
            super.clear();
            snapshotBarrier = null;
            serializeFirstWriter = false;
            barrierStatuses = Set.of("active");
            injectedLockErrorCode = 0;
            injectedFailureConsumed.set(false);
            lockEntries.set(0);
            firstWriteDone = new CountDownLatch(1);
            lockGateArmed.set(false);
            lockGateErrorCode = 0;
            lockGateEntered = new CountDownLatch(1);
            lockGateRelease = new CountDownLatch(1);
        }

        void armLockGate(int lockErrorCode) {
            lockGateErrorCode = lockErrorCode;
            lockGateEntered = new CountDownLatch(1);
            lockGateRelease = new CountDownLatch(1);
            lockGateArmed.set(true);
        }

        void disarmLockGate() {
            lockGateArmed.set(false);
            lockGateErrorCode = 0;
            lockGateRelease.countDown();
        }

        boolean awaitLockGateEntered() throws InterruptedException {
            return lockGateEntered.await(5, TimeUnit.SECONDS);
        }
        void releaseLockGate() { lockGateRelease.countDown(); }
        void armConcurrentSnapshotBarrier(int parties, boolean serializeWriter) {
            armConcurrentSnapshotBarrier(parties, serializeWriter, Set.of("active"), 0);
        }
        void armConcurrentSnapshotBarrier(int parties, boolean serializeWriter, Set<String> statuses, int lockErrorCode) {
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
            if (barrier != null && snapshot.isPresent() && barrierStatuses.contains(snapshot.get().status())) {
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
            if (lockGateArmed.compareAndSet(true, false)) {
                lockGateEntered.countDown();
                try {
                    if (!lockGateRelease.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("reservation lock gate timeout");
                    }
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("interrupted at reservation lock gate", exception);
                }
                if (lockGateErrorCode > 0) {
                    throw injectedLockFailure(lockGateErrorCode);
                }
            }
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
        public int returnReservation(long reservationId, BigDecimal quantity, BigDecimal releaseRemaining, Instant updatedAt) {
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
        MutableClock mutableClock() { return new MutableClock(T0, ZoneOffset.UTC); }
        @Bean
        @Primary
        InMemoryCatalogRepository inMemoryCatalogRepository() { return new InMemoryCatalogRepository(); }
        @Bean
        @Primary
        InMemoryUserRepository inMemoryUserRepository() { return new InMemoryUserRepository(); }
        @Bean
        @Primary
        InMemoryWorkOrderRepository inMemoryWorkOrderRepository() {
            return new InMemoryWorkOrderRepository();
        }

        @Bean
        @Primary
        InMemoryWorkOrderQueryRepository inMemoryWorkOrderQueryRepository(
                InMemoryWorkOrderRepository workOrderRepository,
                InMemoryCatalogRepository catalogRepository,
                InMemoryInventoryRepository inventoryRepository) {
            return new InMemoryWorkOrderQueryRepository(
                    workOrderRepository, catalogRepository, inventoryRepository);
        }

        @Bean
        @Primary
        InMemoryIntakeRepository inMemoryIntakeRepository() { return new InMemoryIntakeRepository(); }
        @Bean
        @Primary
        InMemoryDowntimeRepository inMemoryDowntimeRepository(InMemoryWorkOrderRepository workOrderRepository,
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
        InMemoryRepairRepository inMemoryRepairRepository() { return new InMemoryRepairRepository(); }
        @Bean
        @Primary
        BarrierInventoryRepository barrierInventoryRepository() { return new BarrierInventoryRepository(); }
        @Bean
        @Primary
        RecordingAuditRecorder recordingAuditRecorder() { return new RecordingAuditRecorder(); }
        @Bean
        @Primary
        GatedIdempotencyStore gatedIdempotencyStore() { return new GatedIdempotencyStore(); }
        @Bean
        @Primary
        TestTransactionRunner testTransactionRunner() { return new TestTransactionRunner(); }
    }
}
