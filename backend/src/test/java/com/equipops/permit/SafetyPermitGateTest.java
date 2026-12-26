package com.equipops.permit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.equipops.catalog.CatalogRepository.EquipmentRecord;
import com.equipops.permit.PermitRepository.NewPermitCheck;
import com.equipops.permit.PermitRepository.PermitRecord;
import com.equipops.testsupport.InMemoryCatalogRepository;
import com.equipops.testsupport.InMemoryPermitRepository;
import com.equipops.testsupport.InMemoryWorkOrderRepository;
import com.equipops.testsupport.MutableClock;
import com.equipops.testsupport.RecordingAuditRecorder;
import com.equipops.workorder.WorkOrderRepository.WorkOrderRecord;

/**
 * Service-level permit gate tests for legacy/half-filled validity rows and
 * assignment/shift/standard-check bases. Real MySQL covers the DB CHECK
 * constraint separately because in-memory test doubles do not enforce it.
 */
class SafetyPermitGateTest {

    private static final long WORK_ORDER_ID = 1L;
    private static final long FULL_WORK_ORDER_ID = 2L;
    private static final long EQUIPMENT_ID = 10L;
    private static final long TECHNICIAN_ID = 20L;
    private static final long OTHER_TECHNICIAN_ID = 21L;
    private static final long SUPERVISOR_ID = 30L;
    private static final Instant T0 = Instant.parse("2026-12-17T07:50:00Z"); // 15:50 +08
    private static final Instant SHIFT_END = Instant.parse("2026-12-17T08:00:00Z"); // 16:00 +08
    private static final Instant NEXT_MIDNIGHT = Instant.parse("2026-12-17T16:00:00Z"); // 00:00 +08 next day

    private final MutableClock clock = new MutableClock(T0, ZoneOffset.UTC);
    private final InMemoryCatalogRepository catalog = new InMemoryCatalogRepository();
    private final InMemoryWorkOrderRepository workOrders = new InMemoryWorkOrderRepository();
    private final InMemoryPermitRepository permits = new InMemoryPermitRepository(workOrders, catalog);
    private final RecordingAuditRecorder audit = new RecordingAuditRecorder();
    private final SafetyPermitService service = new SafetyPermitService(permits, audit, clock);

    @BeforeEach
    void setUp() {
        catalog.addEquipment(new EquipmentRecord(
                EQUIPMENT_ID, "CP-01-002", "2号空压机", "air_compressor", "workshop_1",
                "动力站房", "C", "running", LocalDate.of(2024, 1, 15), T0, T0));
        workOrders.seedExistingOrder(new WorkOrderRecord(
                WORK_ORDER_ID, "WO-20261217-0001", EQUIPMENT_ID, "air_compressor", "C",
                "manual_report", "overheat", null, "urgent", "accepted",
                "许可闸门测试", "种子", false, 40L, T0));
        workOrders.seedActionState(WORK_ORDER_ID, TECHNICIAN_ID, SUPERVISOR_ID, T0, T0, T0);
        workOrders.seedExistingOrder(new WorkOrderRecord(
                FULL_WORK_ORDER_ID, "WO-20261217-0002", EQUIPMENT_ID, "air_compressor", "A",
                "manual_report", "overheat", null, "urgent", "accepted",
                "全等级标准集合", "种子", false, 40L, T0));
        workOrders.seedActionState(FULL_WORK_ORDER_ID, TECHNICIAN_ID, SUPERVISOR_ID, T0, T0, T0);
    }

    @Test
    void legacyAndHalfFilledValidityRowsAreRejected() {
        long legacy = insertRelease(WORK_ORDER_ID, 1, "simplified", T0, T0, null, null);
        insertLotoCheck(legacy, TECHNICIAN_ID, T0, T0);
        assertGateRejected(1, T0);

        long missingUntil = insertRelease(WORK_ORDER_ID, 2, "simplified", T0, T0, T0, null);
        insertLotoCheck(missingUntil, TECHNICIAN_ID, T0, T0);
        assertGateRejected(2, T0);

        long missingFrom = insertRelease(WORK_ORDER_ID, 3, "simplified", T0, T0, null, SHIFT_END);
        insertLotoCheck(missingFrom, TECHNICIAN_ID, T0, T0);
        assertGateRejected(3, T0);
    }

    @Test
    void validityUsesHalfOpenIntervalAtShiftEnd() {
        long permit = insertRelease(WORK_ORDER_ID, 1, "simplified", T0, T0, T0, SHIFT_END);
        insertLotoCheck(permit, TECHNICIAN_ID, T0, T0);

        assertGateRejected(1, T0.minusMillis(1));
        assertThat(service.requireReleased(WORK_ORDER_ID, 1, T0).version()).isEqualTo(1);
        assertThat(service.requireReleased(WORK_ORDER_ID, 1, SHIFT_END.minusMillis(1)).version())
                .isEqualTo(1);
        assertGateRejected(1, SHIFT_END);
    }

    @Test
    void standardCheckSetAssignmentAndShiftInstanceAreEnforced() {
        long noChecks = insertRelease(WORK_ORDER_ID, 1, "simplified", T0, T0, T0, SHIFT_END);
        assertThat(noChecks).isPositive();
        assertGateRejected(1, T0);

        long wrongSubmitter = insertRelease(WORK_ORDER_ID, 2, "simplified", T0, T0, T0, SHIFT_END);
        insertLotoCheck(wrongSubmitter, OTHER_TECHNICIAN_ID, T0, T0);
        assertGateRejected(2, T0);

        long valid = insertRelease(WORK_ORDER_ID, 3, "simplified", T0, T0, T0, SHIFT_END);
        insertLotoCheck(valid, TECHNICIAN_ID, T0, T0);
        PermitRecord released = service.requireReleased(WORK_ORDER_ID, 3, T0);
        assertThat(released.validFrom()).isEqualTo(T0);
        assertThat(released.validUntil()).isEqualTo(SHIFT_END);

        workOrders.seedActionState(WORK_ORDER_ID, OTHER_TECHNICIAN_ID, SUPERVISOR_ID, T0, T0, T0);
        assertGateRejected(3, T0);

        workOrders.seedActionState(WORK_ORDER_ID, TECHNICIAN_ID, SUPERVISOR_ID, T0, T0, T0);
        Instant nextShift = Instant.parse("2026-12-17T08:01:00Z"); // 16:01 +08
        long crossShift = insertRelease(WORK_ORDER_ID, 4, "simplified", nextShift, nextShift,
                nextShift, NEXT_MIDNIGHT);
        insertLotoCheck(crossShift, TECHNICIAN_ID, T0, nextShift);
        assertGateRejected(4, nextShift.plusSeconds(30));

        long fullWithOnlyLoto = insertRelease(FULL_WORK_ORDER_ID, 1, "full", T0, T0, T0, SHIFT_END);
        insertLotoCheck(fullWithOnlyLoto, TECHNICIAN_ID, T0, T0);
        assertThatThrownBy(() -> service.requireReleased(FULL_WORK_ORDER_ID, 1, T0))
                .isInstanceOf(PermitGateException.class)
                .extracting(exception -> ((PermitGateException) exception).code())
                .isEqualTo("SAFETY_PERMIT_NOT_RELEASED");
    }

    private long insertRelease(long workOrderId, int version, String riskLevel,
                               Instant evaluatedAt, Instant createdAt,
                               Instant validFrom, Instant validUntil) {
        return permits.insertPermit(workOrderId, version, riskLevel, "RELEASE", evaluatedAt,
                SUPERVISOR_ID, createdAt, validFrom, validUntil);
    }

    private void insertLotoCheck(long permitId, long submittedBy, Instant submittedAt, Instant evaluatedAt) {
        permits.insertPermitCheck(permitId, new NewPermitCheck(
                "loto", "blocking", true, "satisfied", "已挂牌",
                submittedBy, submittedAt, null, null, null, evaluatedAt, evaluatedAt));
    }

    private void assertGateRejected(int expectedVersion, Instant now) {
        assertThatThrownBy(() -> service.requireReleased(WORK_ORDER_ID, expectedVersion, now))
                .isInstanceOf(PermitGateException.class)
                .satisfies(exception -> {
                    PermitGateException gate = (PermitGateException) exception;
                    assertThat(gate.code()).isEqualTo("SAFETY_PERMIT_NOT_RELEASED");
                    assertThat(gate.status()).isEqualTo(org.springframework.http.HttpStatus.CONFLICT);
                });
    }
}