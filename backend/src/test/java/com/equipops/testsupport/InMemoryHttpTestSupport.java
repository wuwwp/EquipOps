package com.equipops.testsupport;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;

import com.equipops.catalog.CatalogRepository.EquipmentRecord;
import com.equipops.catalog.CatalogRepository.FaultTypeDetailRecord;
import com.equipops.shared.audit.AuditEntry;
import com.equipops.shared.security.Role;

/**
 * Base for HTTP integration tests wired with {@link QueryIntegrationTestConfig}.
 * Clears every in-memory store before each test so scenarios stay isolated; each
 * test seeds its own users, catalog and domain rows afterwards.
 */
public abstract class InMemoryHttpTestSupport extends HttpTestSupport {

    public static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");

    @Autowired
    protected MutableClock clock;
    @Autowired
    protected InMemoryCatalogRepository catalogRepository;
    @Autowired
    protected InMemoryUserRepository userRepository;
    @Autowired
    protected InMemoryWorkOrderRepository workOrderRepository;
    @Autowired
    protected InMemoryIntakeRepository intakeRepository;
    @Autowired
    protected InMemoryDowntimeRepository downtimeRepository;
    @Autowired
    protected InMemoryPermitRepository permitRepository;
    @Autowired
    protected InMemoryRepairRepository repairRepository;
    @Autowired
    protected InMemoryInventoryRepository inventoryRepository;
    @Autowired
    protected RecordingAuditRecorder auditRecorder;
    @Autowired
    protected InMemoryIdempotencyStore idempotencyStore;
    @Autowired
    protected TestTransactionRunner transactionRunner;

    @BeforeEach
    protected void resetInMemoryBackend() {
        clock.setInstant(T0);
        keySequence.set(0);
        catalogRepository.clear();
        userRepository.clear();
        workOrderRepository.clear();
        intakeRepository.clear();
        downtimeRepository.clear();
        permitRepository.clear();
        repairRepository.clear();
        inventoryRepository.clear();
        auditRecorder.clear();
        idempotencyStore.clear();
        transactionRunner.clear();
    }

    protected long addUser(String username, String displayName, Role role, String workshop) {
        return userRepository.addUser(username, displayName, "DemoPass123", role, workshop, true);
    }

    protected EquipmentRecord equipment(long id, String assetCode, String name, String criticality) {
        return equipment(id, assetCode, name, "workshop_1", criticality);
    }

    protected EquipmentRecord equipment(long id, String assetCode, String name, String workshop,
                                        String criticality) {
        return new EquipmentRecord(
                id, assetCode, name, "air_compressor", workshop, "动力站房", criticality,
                "running", LocalDate.of(2024, 1, 15), T0, T0);
    }

    protected FaultTypeDetailRecord faultType(String code, String name, String priority, String... keywords) {
        return new FaultTypeDetailRecord(code, name, priority, "air_compressor", List.of(keywords));
    }

    protected List<AuditEntry> auditsWithAction(String action) {
        return auditRecorder.entries().stream()
                .filter(entry -> entry.action().equals(action))
                .toList();
    }
}
