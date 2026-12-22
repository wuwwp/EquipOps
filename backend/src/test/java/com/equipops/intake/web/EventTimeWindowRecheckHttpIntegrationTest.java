package com.equipops.intake.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import com.equipops.catalog.CatalogRepository.EquipmentRecord;
import com.equipops.catalog.CatalogRepository.FaultTypeDetailRecord;
import com.equipops.downtime.DowntimeRepository.NewDowntime;
import com.equipops.shared.security.Role;
import com.equipops.testsupport.HttpTestSupport;
import com.equipops.testsupport.InMemoryCatalogRepository;
import com.equipops.testsupport.InMemoryDowntimeRepository;
import com.equipops.testsupport.InMemoryIdempotencyStore;
import com.equipops.testsupport.InMemoryIntakeRepository;
import com.equipops.testsupport.InMemoryUserRepository;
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
                "JWT_SECRET=test-event-window-jwt-secret-at-least-32-bytes",
                "ALARM_API_KEY=test-event-window-alarm-key"
        })
@Import(EventTimeWindowRecheckHttpIntegrationTest.TestConfig.class)
class EventTimeWindowRecheckHttpIntegrationTest extends HttpTestSupport {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");
    private static final String EXACT_24H_UTC = "2026-12-16T01:00:00Z";
    private static final String EXACT_24H_OFFSET = "2026-12-16T09:00:00+08:00";
    private static final String ALARM_KEY = "test-event-window-alarm-key";

    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    @Autowired
    private MutableClock clock;

    @Autowired
    private GatedCatalogRepository catalogRepository;

    @Autowired
    private InMemoryUserRepository userRepository;

    @Autowired
    private GatedWorkOrderRepository workOrderRepository;

    @Autowired
    private InMemoryIntakeRepository intakeRepository;

    @Autowired
    private InMemoryDowntimeRepository downtimeRepository;

    @Autowired
    private RecordingAuditRecorder auditRecorder;

    @Autowired
    private InMemoryIdempotencyStore idempotencyStore;

    @MockitoBean
    private JdbcTemplate jdbcTemplate;

    private long operatorId;
    private long supervisorId;
    private String operatorToken;
    private String supervisorToken;

    @BeforeEach
    void resetData() {
        clock.setInstant(T0);
        keySequence.set(0);
        catalogRepository.disarm();
        catalogRepository.clear();
        userRepository.clear();
        workOrderRepository.clear();
        intakeRepository.clear();
        downtimeRepository.clear();
        auditRecorder.clear();
        idempotencyStore.clear();

        operatorId = userRepository.addUser(
                "operator1", "演示操作工", "DemoPass123", Role.OPERATOR, "workshop_1", true);
        supervisorId = userRepository.addUser(
                "supervisor1", "演示维修主管", "DemoPass123", Role.SUPERVISOR, null, true);
        operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        catalogRepository.addFaultType(new FaultTypeDetailRecord(
                "overheat", "排气温度高", "urgent", "air_compressor",
                List.of("E057", "高温", "排气温度高")), true);
        for (int index = 0; index < 4; index++) {
            long id = 100L + index;
            catalogRepository.addEquipment(new EquipmentRecord(
                    id, "CP-01-" + String.format("%03d", index + 1), "空压机" + (index + 1),
                    "air_compressor", "workshop_1", "动力站房", "A", "running",
                    LocalDate.of(2024, 1, 15), T0, T0));
        }
    }

    @Test
    void manualReportRechecksWindowAfterLockForNewAndExistingDowntimeBranches() throws Exception {
        HttpResponse<String> newExact = postManual("manual-new-exact",
                manualBody(100L, EXACT_24H_UTC, true), operatorToken);
        assertStatus(newExact, 201);
        assertNewDowntimeStartedAt(Instant.parse(EXACT_24H_UTC));
        assertThat(intakeRepository.equipmentEvents().getFirst().event().occurredAt())
                .isEqualTo(Instant.parse(EXACT_24H_UTC));

        long existingDowntimeId = seedActiveDowntime(101L, T0);
        HttpResponse<String> mergeExact = postManual("manual-merge-exact",
                manualBody(101L, EXACT_24H_UTC, false), operatorToken);
        assertStatus(mergeExact, 201);
        assertLinkedDowntimeStartedAt(existingDowntimeId, Instant.parse(EXACT_24H_UTC));

        Counts newBranchBefore = counts();
        catalogRepository.arm(102L, null);
        HttpResponse<String> newOutOfWindow = sendGated(() ->
                postManual("manual-new-late", manualBody(102L, EXACT_24H_UTC, true), operatorToken));
        assertOutOfWindow(newOutOfWindow, newBranchBefore);
        assertThat(catalogRepository.findEquipmentById(102L).orElseThrow().status()).isEqualTo("running");

        long existingForLate = seedActiveDowntime(103L, T0);
        Counts mergeBranchBefore = counts();
        catalogRepository.arm(103L, null);
        HttpResponse<String> mergeOutOfWindow = sendGated(() ->
                postManual("manual-merge-late", manualBody(103L, EXACT_24H_UTC, false), operatorToken));
        assertOutOfWindow(mergeOutOfWindow, mergeBranchBefore);
        assertThat(downtimeById(existingForLate).startedAt()).isEqualTo(T0);
    }

    @Test
    void integrationAlarmRechecksWindowAfterLockForNewAndExistingDowntimeBranches() throws Exception {
        String equipmentCode100 = catalogRepository.findEquipmentById(100L).orElseThrow().assetCode();
        HttpResponse<String> newExact = postAlarm(ALARM_KEY,
                alarmBody(equipmentCode100, UUID.randomUUID().toString(), EXACT_24H_OFFSET, true),
                Map.of());
        assertStatus(newExact, 201);
        assertNewDowntimeStartedAt(Instant.parse(EXACT_24H_UTC));

        long existingDowntimeId = seedActiveDowntime(101L, T0);
        String equipmentCode101 = catalogRepository.findEquipmentById(101L).orElseThrow().assetCode();
        HttpResponse<String> mergeExact = postAlarm(ALARM_KEY,
                alarmBody(equipmentCode101, UUID.randomUUID().toString(), EXACT_24H_OFFSET, false),
                Map.of());
        assertStatus(mergeExact, 201);
        assertLinkedDowntimeStartedAt(existingDowntimeId, Instant.parse(EXACT_24H_UTC));

        String equipmentCode102 = catalogRepository.findEquipmentById(102L).orElseThrow().assetCode();
        Counts newBranchBefore = counts();
        catalogRepository.arm(102L, equipmentCode102);
        HttpResponse<String> newOutOfWindow = sendGated(() -> postAlarm(ALARM_KEY,
                alarmBody(equipmentCode102, UUID.randomUUID().toString(), EXACT_24H_OFFSET, true),
                Map.of()));
        assertOutOfWindow(newOutOfWindow, newBranchBefore);

        long existingForLate = seedActiveDowntime(103L, T0);
        String equipmentCode103 = catalogRepository.findEquipmentById(103L).orElseThrow().assetCode();
        Counts mergeBranchBefore = counts();
        catalogRepository.arm(103L, equipmentCode103);
        HttpResponse<String> mergeOutOfWindow = sendGated(() -> postAlarm(ALARM_KEY,
                alarmBody(equipmentCode103, UUID.randomUUID().toString(), EXACT_24H_OFFSET, false),
                Map.of()));
        assertOutOfWindow(mergeOutOfWindow, mergeBranchBefore);
        assertThat(downtimeById(existingForLate).startedAt()).isEqualTo(T0);
    }

    @Test
    void simulatedAlarmRechecksWindowAfterLockForNewAndExistingDowntimeBranches() throws Exception {
        HttpResponse<String> newExact = postSimulated(100L, EXACT_24H_OFFSET, true, "sim-new-exact");
        assertStatus(newExact, 201);
        assertNewDowntimeStartedAt(Instant.parse(EXACT_24H_UTC));

        long existingDowntimeId = seedActiveDowntime(101L, T0);
        HttpResponse<String> mergeExact = postSimulated(
                101L, EXACT_24H_OFFSET, false, "sim-merge-exact");
        assertStatus(mergeExact, 201);
        assertLinkedDowntimeStartedAt(existingDowntimeId, Instant.parse(EXACT_24H_UTC));

        Counts newBranchBefore = counts();
        catalogRepository.arm(102L, null);
        HttpResponse<String> newOutOfWindow = sendGated(() ->
                postSimulated(102L, EXACT_24H_OFFSET, true, "sim-new-late"));
        assertOutOfWindow(newOutOfWindow, newBranchBefore);
        assertThat(catalogRepository.findEquipmentById(102L).orElseThrow().status()).isEqualTo("running");

        long existingForLate = seedActiveDowntime(103L, T0);
        Counts mergeBranchBefore = counts();
        catalogRepository.arm(103L, null);
        HttpResponse<String> mergeOutOfWindow = sendGated(() ->
                postSimulated(103L, EXACT_24H_OFFSET, false, "sim-merge-late"));
        assertOutOfWindow(mergeOutOfWindow, mergeBranchBefore);
        assertThat(downtimeById(existingForLate).startedAt()).isEqualTo(T0);
    }

    @Test
    void eventWindowIsRecheckedAfterOpenWorkOrderLockWaitForAllThreeEntrypoints() throws Exception {
        long openOrderId = 8000L;
        workOrderRepository.seedExistingOrder(new WorkOrderRecord(
                openOrderId, "WO-20261217-8000", 103L, "air_compressor", "A", "manual_report",
                "overheat", null, "urgent", "pending_dispatch", "已有开放工单", "种子",
                false, operatorId, T0.minusSeconds(7200)));

        Counts manualBefore = counts();
        workOrderRepository.arm(103L, "overheat");
        HttpResponse<String> manualOutOfWindow = sendWorkOrderGated(() ->
                postManual("manual-wo-lock-late", manualBody(103L, EXACT_24H_UTC, false), operatorToken));
        assertOutOfWindow(manualOutOfWindow, manualBefore);
        assertThat(workOrderRepository.findById(openOrderId).orElseThrow().status())
                .isEqualTo("pending_dispatch");

        String equipmentCode103 = catalogRepository.findEquipmentById(103L).orElseThrow().assetCode();
        Counts alarmBefore = counts();
        workOrderRepository.arm(103L, "overheat");
        HttpResponse<String> alarmOutOfWindow = sendWorkOrderGated(() -> postAlarm(ALARM_KEY,
                alarmBody(equipmentCode103, UUID.randomUUID().toString(), EXACT_24H_OFFSET, false),
                Map.of()));
        assertOutOfWindow(alarmOutOfWindow, alarmBefore);

        Counts simulatedBefore = counts();
        workOrderRepository.arm(103L, "overheat");
        HttpResponse<String> simulatedOutOfWindow = sendWorkOrderGated(() ->
                postSimulated(103L, EXACT_24H_OFFSET, false, "sim-wo-lock-late"));
        assertOutOfWindow(simulatedOutOfWindow, simulatedBefore);
        assertThat(catalogRepository.findEquipmentById(103L).orElseThrow().status()).isEqualTo("running");
    }

    @Test
    void manualReportDefaultOccurredAtUsesFinalNowAfterWorkOrderLockWait() throws Exception {
        workOrderRepository.arm(102L, "overheat");
        Instant finalNow = T0.plusSeconds(2);
        HttpResponse<String> response = sendWorkOrderGatedAt(finalNow, () ->
                postManual("manual-default-final-now", manualBody(102L, null, true), operatorToken));
        assertStatus(response, 201);
        assertThat(intakeRepository.equipmentEvents().getFirst().event().occurredAt())
                .isEqualTo(finalNow);
        assertThat(intakeRepository.equipmentEvents().getFirst().event().receivedAt())
                .isEqualTo(finalNow);
        assertThat(intakeRepository.sourceEvents().getFirst().eventTime()).isEqualTo(finalNow);
        assertThat(downtimeRepository.downtimes()).singleElement()
                .satisfies(downtime -> assertThat(downtime.startedAt()).isEqualTo(finalNow));
    }

    private static void assertStatus(HttpResponse<String> response, int status) {
        assertThat(response.statusCode()).isEqualTo(status);
    }

    private void assertNewDowntimeStartedAt(Instant expected) {
        assertThat(downtimeRepository.downtimes()).hasSize(1);
        assertThat(downtimeRepository.downtimes().getFirst().startedAt()).isEqualTo(expected);
    }

    private void assertLinkedDowntimeStartedAt(long downtimeId, Instant expected) {
        assertThat(downtimeById(downtimeId).startedAt()).isEqualTo(expected);
        assertThat(downtimeRepository.links().stream()
                .filter(link -> link.downtimeId() == downtimeId))
                .singleElement()
                .satisfies(link -> assertThat(link.relationType()).isEqualTo("linked"));
    }

    private HttpResponse<String> sendWorkOrderGated(Callable<HttpResponse<String>> request) throws Exception {
        return sendWorkOrderGatedAt(T0.plusSeconds(1), request);
    }

    private HttpResponse<String> sendWorkOrderGatedAt(Instant advancedNow,
                                                     Callable<HttpResponse<String>> request) throws Exception {
        Future<HttpResponse<String>> future = executor.submit(request);
        assertThat(workOrderRepository.awaitLockEntered()).isTrue();
        clock.setInstant(advancedNow);
        workOrderRepository.releaseLock();
        HttpResponse<String> response = future.get(5, TimeUnit.SECONDS);
        workOrderRepository.disarm();
        clock.setInstant(T0);
        return response;
    }

    private void assertOutOfWindow(HttpResponse<String> response, Counts before) {
        assertError(response, 400, "EVENT_TIME_OUT_OF_RANGE");
        Counts after = counts();
        assertThat(after.orders()).isEqualTo(before.orders());
        assertThat(after.equipmentEvents()).isEqualTo(before.equipmentEvents());
        assertThat(after.sourceEvents()).isEqualTo(before.sourceEvents());
        assertThat(after.downtimes()).isEqualTo(before.downtimes());
        assertThat(after.links()).isEqualTo(before.links());
        assertThat(after.histories()).isEqualTo(before.histories());
        assertThat(after.audits()).isEqualTo(before.audits());
        assertThat(after.idempotencyRecords()).isEqualTo(before.idempotencyRecords());
        assertThat(after.sequence()).isEqualTo(before.sequence());
        assertThat(after.equipmentStates()).isEqualTo(before.equipmentStates());
    }

    private HttpResponse<String> sendGated(Callable<HttpResponse<String>> request) throws Exception {
        Future<HttpResponse<String>> future = executor.submit(request);
        assertThat(catalogRepository.awaitLockEntered()).isTrue();
        clock.setInstant(T0.plusSeconds(1));
        catalogRepository.releaseLock();
        HttpResponse<String> response = future.get(5, TimeUnit.SECONDS);
        catalogRepository.disarm();
        clock.setInstant(T0);
        return response;
    }

    private long seedActiveDowntime(long equipmentId, Instant startedAt) {
        return downtimeRepository.create(new NewDowntime(
                equipmentId, startedAt, "已有停机", "manual_report", "active", T0));
    }

    private com.equipops.downtime.DowntimeRepository.DowntimeRecord downtimeById(long id) {
        return downtimeRepository.downtimes().stream()
                .filter(downtime -> downtime.id() == id)
                .findFirst().orElseThrow();
    }

    private Counts counts() {
        StringBuilder equipmentStates = new StringBuilder();
        for (long id = 100L; id <= 103L; id++) {
            var equipment = catalogRepository.findEquipmentById(id).orElseThrow();
            equipmentStates.append(id).append(':')
                    .append(equipment.status()).append(':')
                    .append(equipment.updatedAt()).append(';');
        }
        return new Counts(
                workOrderRepository.allOrders().size(),
                intakeRepository.equipmentEvents().size(),
                intakeRepository.sourceEvents().size(),
                downtimeRepository.downtimes().size(),
                downtimeRepository.links().size(),
                workOrderRepository.statusHistory().size(),
                auditRecorder.entries().size(),
                idempotencyStore.allRecords().size(),
                workOrderRepository.sequenceFor("20261217"),
                equipmentStates.toString());
    }

    private String manualBody(long equipmentId, String occurredAt, boolean isDowntime) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("equipment_id", equipmentId);
        body.put("fault_type_code", "overheat");
        body.put("description", "事件窗口复核");
        body.put("is_downtime", isDowntime);
        if (occurredAt != null) {
            body.put("occurred_at", occurredAt);
        }
        return jsonMapper.writeValueAsString(body);
    }

    private String alarmBody(String equipmentCode, String sourceEventId, String occurredAt,
                             boolean isDowntime) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("equipment_code", equipmentCode);
        body.put("source_event_id", sourceEventId);
        body.put("occurred_at", occurredAt);
        body.put("fault_type_code", "overheat");
        body.put("is_downtime", isDowntime);
        return jsonMapper.writeValueAsString(body);
    }

    private String simulatedBody(String occurredAt, boolean isDowntime) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("occurred_at", occurredAt);
        body.put("fault_type_code", "overheat");
        body.put("is_downtime", isDowntime);
        return jsonMapper.writeValueAsString(body);
    }

    private HttpResponse<String> postManual(String keyPrefix, String body, String token) throws Exception {
        return postJson("/api/work-orders", body, token, nextKey(keyPrefix), Map.of());
    }

    private HttpResponse<String> postSimulated(long equipmentId, String occurredAt,
                                               boolean isDowntime, String keyPrefix) throws Exception {
        return postJson("/api/equipment/" + equipmentId + "/simulated-alarms",
                simulatedBody(occurredAt, isDowntime), supervisorToken, keyPrefix, Map.of());
    }

    private record Counts(int orders, int equipmentEvents, int sourceEvents, int downtimes,
                          int links, int histories, int audits, int idempotencyRecords,
                          int sequence, String equipmentStates) {
    }

    static final class GatedCatalogRepository extends InMemoryCatalogRepository {

        private volatile long gatedEquipmentId = -1L;
        private volatile String gatedAssetCode;
        private volatile CountDownLatch lockEntered = new CountDownLatch(1);
        private volatile CountDownLatch releaseLock = new CountDownLatch(1);

        void arm(long equipmentId, String assetCode) {
            gatedEquipmentId = equipmentId;
            gatedAssetCode = assetCode;
            lockEntered = new CountDownLatch(1);
            releaseLock = new CountDownLatch(1);
        }

        void disarm() {
            gatedEquipmentId = -1L;
            gatedAssetCode = null;
        }

        boolean awaitLockEntered() throws InterruptedException {
            return lockEntered.await(5, TimeUnit.SECONDS);
        }

        void releaseLock() {
            releaseLock.countDown();
        }

        @Override
        public Optional<EquipmentRecord> lockEquipmentById(long id) {
            if (id == gatedEquipmentId) {
                awaitGate();
            }
            return super.lockEquipmentById(id);
        }

        @Override
        public Optional<EquipmentRecord> lockEquipmentByAssetCode(String assetCode) {
            if (gatedAssetCode != null && gatedAssetCode.equals(assetCode)) {
                awaitGate();
            }
            return super.lockEquipmentByAssetCode(assetCode);
        }

        private void awaitGate() {
            lockEntered.countDown();
            try {
                if (!releaseLock.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("event window lock gate timeout");
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted at event window lock gate", exception);
            }
        }
    }

    static final class GatedWorkOrderRepository extends InMemoryWorkOrderRepository {

        private volatile long gatedEquipmentId = -1L;
        private volatile String gatedFaultTypeCode;
        private volatile CountDownLatch lockEntered = new CountDownLatch(1);
        private volatile CountDownLatch releaseLock = new CountDownLatch(1);

        void arm(long equipmentId, String faultTypeCode) {
            gatedEquipmentId = equipmentId;
            gatedFaultTypeCode = faultTypeCode;
            lockEntered = new CountDownLatch(1);
            releaseLock = new CountDownLatch(1);
        }

        void disarm() {
            gatedEquipmentId = -1L;
            gatedFaultTypeCode = null;
        }

        boolean awaitLockEntered() throws InterruptedException {
            return lockEntered.await(5, TimeUnit.SECONDS);
        }

        void releaseLock() {
            releaseLock.countDown();
        }

        @Override
        public Optional<WorkOrderRecord> findOpenByDedupKeyForUpdate(long equipmentId, String faultTypeCode) {
            if (equipmentId == gatedEquipmentId
                    && faultTypeCode != null && faultTypeCode.equals(gatedFaultTypeCode)) {
                lockEntered.countDown();
                try {
                    if (!releaseLock.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("work order lock gate timeout");
                    }
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("interrupted at work order lock gate", exception);
                }
            }
            return super.findOpenByDedupKeyForUpdate(equipmentId, faultTypeCode);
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
        GatedCatalogRepository gatedCatalogRepository() {
            return new GatedCatalogRepository();
        }

        @Bean
        @Primary
        InMemoryUserRepository inMemoryUserRepository() {
            return new InMemoryUserRepository();
        }

        @Bean
        @Primary
        GatedWorkOrderRepository gatedWorkOrderRepository() {
            return new GatedWorkOrderRepository();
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
                GatedCatalogRepository catalogRepository) {
            return new InMemoryDowntimeRepository(workOrderRepository, catalogRepository);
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
