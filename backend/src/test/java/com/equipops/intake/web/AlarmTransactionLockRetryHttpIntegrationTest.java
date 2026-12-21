package com.equipops.intake.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
import com.equipops.shared.audit.AuditEntry;
import com.equipops.shared.idempotency.IdempotencyTransactionRunner;
import com.equipops.testsupport.InMemoryCatalogRepository;
import com.equipops.testsupport.InMemoryDowntimeRepository;
import com.equipops.testsupport.InMemoryIntakeRepository;
import com.equipops.testsupport.InMemoryUserRepository;
import com.equipops.testsupport.InMemoryWorkOrderRepository;
import com.equipops.testsupport.MutableClock;
import com.equipops.testsupport.RecordingAuditRecorder;
import com.equipops.testsupport.TestTransactionRunner;

import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                        + "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration,"
                        + "com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration",
                "JWT_SECRET=test-alarm-retry-jwt-secret-at-least-32-bytes",
                "ALARM_API_KEY=test-current-alarm-key"
        })
@Import(AlarmTransactionLockRetryHttpIntegrationTest.TestConfig.class)
class AlarmTransactionLockRetryHttpIntegrationTest {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");
    private static final String ALARM_KEY = "test-current-alarm-key";

    @LocalServerPort
    private int port;

    private final HttpClient httpClient = HttpClient.newHttpClient();

    @Autowired
    private InMemoryCatalogRepository catalogRepository;

    @Autowired
    private InMemoryWorkOrderRepository workOrderRepository;

    @Autowired
    private InMemoryIntakeRepository intakeRepository;

    @Autowired
    private InMemoryDowntimeRepository downtimeRepository;

    @Autowired
    private RecordingAuditRecorder auditRecorder;

    @Autowired
    private ScriptedLockFailureTransactionRunner transactionRunner;

    @Autowired
    private JsonMapper jsonMapper;

    @MockitoBean
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void resetData() {
        catalogRepository.clear();
        workOrderRepository.clear();
        intakeRepository.clear();
        downtimeRepository.clear();
        auditRecorder.clear();
        transactionRunner.reset();

        catalogRepository.addEquipment(new EquipmentRecord(
                100L, "CP-01-001", "1号空压机", "air_compressor", "workshop_1",
                "动力站房", "A", "running", LocalDate.of(2024, 1, 15), T0, T0));
        catalogRepository.addFaultType(new FaultTypeDetailRecord(
                "overheat", "排气温度高", "urgent", "air_compressor",
                List.of("E057", "高温", "排气温度高")), true);
    }

    @Test
    void alarmTransactionRetriesLockFailuresAndPersistsSingleSourceEventWorkOrderDowntimeAudit()
            throws Exception {
        transactionRunner.enqueueLockFailures(1205, 1213);

        HttpResponse<String> response = postAlarm(UUID.randomUUID().toString());

        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(transactionRunner.attempts()).isEqualTo(3);
        assertThat(intakeRepository.equipmentEvents()).hasSize(1);
        assertThat(intakeRepository.sourceEvents()).hasSize(1);
        assertThat(workOrderRepository.allOrders()).hasSize(1);
        assertThat(workOrderRepository.allOrders().getFirst().status()).isEqualTo("pending_dispatch");
        assertThat(downtimeRepository.downtimes()).hasSize(1);
        assertThat(downtimeRepository.downtimes().getFirst().status()).isEqualTo("active");
        assertThat(auditRecorder.entries()).hasSize(1);
        AuditEntry audit = auditRecorder.entries().getFirst();
        assertThat(audit.action()).isEqualTo("work_order.created");
        assertThat(catalogRepository.findEquipmentById(100L).orElseThrow().status())
                .isEqualTo("down");
    }

    @Test
    void alarmReturns409AfterThreeLockFailuresAndLeavesNoBusinessResidue() throws Exception {
        transactionRunner.enqueueLockFailures(1213, 1205, 1213);

        HttpResponse<String> response = postAlarm(UUID.randomUUID().toString());

        assertThat(response.statusCode()).isEqualTo(409);
        Map<String, Object> body = jsonMapper.readValue(response.body(), Map.class);
        assertThat(body.get("code")).isEqualTo("IDEMPOTENCY_IN_PROGRESS");
        assertThat(body.get("message")).isEqualTo("数据库并发冲突，请稍后重试");
        assertThat(transactionRunner.attempts()).isEqualTo(3);
        assertThat(intakeRepository.equipmentEvents()).isEmpty();
        assertThat(intakeRepository.sourceEvents()).isEmpty();
        assertThat(workOrderRepository.allOrders()).isEmpty();
        assertThat(downtimeRepository.downtimes()).isEmpty();
        assertThat(auditRecorder.entries()).isEmpty();
        assertThat(catalogRepository.findEquipmentById(100L).orElseThrow().status())
                .isEqualTo("running");
    }

    private HttpResponse<String> postAlarm(String sourceEventId) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("equipment_code", "CP-01-001");
        body.put("source_event_id", sourceEventId);
        body.put("occurred_at", "2026-12-17T09:00:00+08:00");
        body.put("alarm_code", "E057");
        body.put("fault_type_code", "overheat");
        body.put("raw_fault_text", "排气温度高");
        body.put("is_downtime", true);
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create("http://localhost:" + port + "/api/integrations/alarms"))
                .header("Content-Type", "application/json")
                .header("X-Alarm-Key", ALARM_KEY)
                .POST(HttpRequest.BodyPublishers.ofString(jsonMapper.writeValueAsString(body)))
                .build();
        return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
    }

    static final class ScriptedLockFailureTransactionRunner implements IdempotencyTransactionRunner {

        private final TestTransactionRunner delegate;
        private final Deque<Integer> lockFailures = new ConcurrentLinkedDeque<>();
        private final AtomicInteger attempts = new AtomicInteger();

        private ScriptedLockFailureTransactionRunner(TestTransactionRunner delegate) {
            this.delegate = delegate;
        }

        void enqueueLockFailures(int... errorCodes) {
            for (int errorCode : errorCodes) {
                lockFailures.add(errorCode);
            }
        }

        void reset() {
            lockFailures.clear();
            attempts.set(0);
        }

        int attempts() {
            return attempts.get();
        }

        @Override
        public <T> T inReadCommitted(Supplier<T> work) {
            attempts.incrementAndGet();
            Integer errorCode = lockFailures.poll();
            if (errorCode == null) {
                return delegate.inReadCommitted(work);
            }
            return delegate.inReadCommitted(() -> {
                work.get();
                String sqlState = errorCode == 1213 ? "40001" : "HY000";
                throw new DeadlockLoserDataAccessException("injected lock failure",
                        new SQLException("injected lock failure", sqlState, errorCode));
            });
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
        RecordingAuditRecorder recordingAuditRecorder() {
            return new RecordingAuditRecorder();
        }

        @Bean
        @Primary
        ScriptedLockFailureTransactionRunner scriptedLockFailureTransactionRunner(
                InMemoryCatalogRepository catalogRepository,
                InMemoryWorkOrderRepository workOrderRepository,
                InMemoryIntakeRepository intakeRepository,
                InMemoryDowntimeRepository downtimeRepository,
                RecordingAuditRecorder auditRecorder) {
            return new ScriptedLockFailureTransactionRunner(new TestTransactionRunner(
                    catalogRepository, workOrderRepository, intakeRepository,
                    downtimeRepository, auditRecorder));
        }
    }
}
