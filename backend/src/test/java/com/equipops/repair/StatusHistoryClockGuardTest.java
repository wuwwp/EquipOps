package com.equipops.repair;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;

import com.equipops.catalog.CatalogRepository.EquipmentRecord;
import com.equipops.inventory.InventoryService;
import com.equipops.permit.PermitRepository;
import com.equipops.permit.SafetyPermitService;
import com.equipops.shared.security.Role;
import com.equipops.testsupport.InMemoryCatalogRepository;
import com.equipops.testsupport.InMemoryDowntimeRepository;
import com.equipops.testsupport.InMemoryInventoryRepository;
import com.equipops.testsupport.InMemoryPermitRepository;
import com.equipops.testsupport.InMemoryRepairRepository;
import com.equipops.testsupport.InMemoryUserRepository;
import com.equipops.testsupport.InMemoryWorkOrderRepository;
import com.equipops.testsupport.MutableClock;
import com.equipops.testsupport.RecordingAuditRecorder;
import com.equipops.testsupport.TestTransactionRunner;
import com.equipops.workorder.WorkOrderActionService;
import com.equipops.workorder.WorkOrderActor;
import com.equipops.workorder.WorkOrderRepository.WorkOrderRecord;

/**
 * Every status transition must close exactly one open status-history row with
 * entered_at <= now and roll back the whole transition on clock rollback;
 * same-millisecond transitions produce zero-length intervals.
 */
class StatusHistoryClockGuardTest {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");
    private static final Instant ROLLBACK_NOW = T0.minusMillis(1);
    private static final long EQUIPMENT_ID = 100L;
    private static final long WORK_ORDER_ID = 500L;
    private static final long TECHNICIAN_ID = 2L;
    private static final long OPERATOR_ID = 3L;
    private static final long SUPERVISOR_ID = 7L;

    @Test
    void dispatchRollsBackOnClockRollbackAndSucceedsWithZeroDurationAtSameMillisecond() {
        Fixture fixture = new Fixture("pending_dispatch", null, null);
        long technicianId = fixture.users.addUser(
                "tech1", "维修工", "DemoPass123", Role.TECHNICIAN, "workshop_1", true);
        WorkOrderActor supervisor = new WorkOrderActor(SUPERVISOR_ID, "supervisor");
        String body = "{\"technician_id\":" + technicianId + "}";
        fixture.assertRollsBackThenSucceeds("pending_dispatch",
                () -> fixture.actions.dispatch(WORK_ORDER_ID, body, supervisor, "127.0.0.1"),
                "assigned", () -> { }, () -> { });
    }

    @Test
    void acceptRollsBackOnClockRollbackAndSucceedsWithZeroDurationAtSameMillisecond() {
        Fixture fixture = new Fixture("assigned", TECHNICIAN_ID, null);
        WorkOrderActor technician = new WorkOrderActor(TECHNICIAN_ID, "technician");
        fixture.assertRollsBackThenSucceeds("assigned",
                () -> fixture.actions.accept(WORK_ORDER_ID, technician, "127.0.0.1"),
                "accepted", () -> { }, () -> { });
    }

    @Test
    void startRollsBackOnClockRollbackAndSucceedsWithZeroDurationAtSameMillisecond() {
        Fixture fixture = new Fixture("accepted", TECHNICIAN_ID, "C");
        fixture.seedPermit("RELEASE");
        WorkOrderActor technician = new WorkOrderActor(TECHNICIAN_ID, "technician");
        fixture.assertRollsBackThenSucceeds("accepted",
                () -> fixture.progress.start(WORK_ORDER_ID, "{\"expected_permit_version\":1}",
                        technician, "127.0.0.1"),
                "in_progress",
                () -> assertThat(fixture.repairs.allCycles()).isEmpty(),
                () -> assertThat(fixture.repairs.allCycles()).hasSize(1));
    }

    @Test
    void pauseRollsBackOnClockRollbackAndSucceedsWithZeroDurationAtSameMillisecond() {
        Fixture fixture = new Fixture("accepted", TECHNICIAN_ID, "C");
        fixture.seedPermit("RELEASE");
        long partId = fixture.inventory.addSparePart("SP-CLOCK-001", "时钟件", "个",
                new BigDecimal("0.00"), new BigDecimal("0.00"), "CNY", new BigDecimal("1.00"), T0, T0);
        WorkOrderActor technician = new WorkOrderActor(TECHNICIAN_ID, "technician");
        fixture.assertRollsBackThenSucceeds("accepted",
                () -> fixture.progress.pause(WORK_ORDER_ID,
                        "{\"reason\":\"waiting_parts\",\"note\":\"等件\",\"parts\":[{\"part_id\":"
                                + partId + ",\"quantity\":\"1.00\"}]}",
                        technician, "127.0.0.1"),
                "paused",
                () -> assertThat(fixture.repairs.allPauses()).isEmpty(),
                () -> assertThat(fixture.repairs.allPauses()).hasSize(1));
    }

    @Test
    void continueRepairRollsBackOnClockRollbackAndSucceedsWithZeroDurationAtSameMillisecond() {
        Fixture fixture = new Fixture("paused", TECHNICIAN_ID, "C");
        fixture.seedPermit("RELEASE");
        fixture.repairs.insertPause(WORK_ORDER_ID, "accepted", "waiting_parts", "等件",
                T0.minusSeconds(60), T0.minusSeconds(60), 0L);
        fixture.inventory.insertStockMovement(1L, WORK_ORDER_ID, null, "issue",
                new BigDecimal("1.00"), SUPERVISOR_ID, null, T0.minusSeconds(30));
        WorkOrderActor technician = new WorkOrderActor(TECHNICIAN_ID, "technician");
        fixture.assertRollsBackThenSucceeds("paused",
                () -> fixture.progress.continueRepair(WORK_ORDER_ID,
                        "{\"expected_permit_version\":1,\"expected_pause_id\":1,\"conditions_unchanged\":true}",
                        technician, "127.0.0.1"),
                "in_progress",
                () -> {
                    assertThat(fixture.repairs.allCycles()).isEmpty();
                    assertThat(fixture.repairs.allPauses().getFirst().endedAt()).isNull();
                },
                () -> {
                    assertThat(fixture.repairs.allCycles()).hasSize(1);
                    assertThat(fixture.repairs.allPauses().getFirst().endedAt()).isEqualTo(T0);
                });
    }

    @Test
    void submitAcceptanceRollsBackOnClockRollbackAndSucceedsWithZeroDurationAtSameMillisecond() {
        Fixture fixture = new Fixture("in_progress", TECHNICIAN_ID, "C");
        fixture.repairs.seedCycle(1L, WORK_ORDER_ID, 1, T0.minusSeconds(60), null,
                0L, false, T0.minusSeconds(60));
        fixture.repairs.insertRepairRecord(WORK_ORDER_ID, 1L, "原因", "措施", "结果",
                new BigDecimal("1.00"), TECHNICIAN_ID, T0.minusSeconds(30),
                T0.minusSeconds(30), T0.minusSeconds(30));
        WorkOrderActor technician = new WorkOrderActor(TECHNICIAN_ID, "technician");
        fixture.assertRollsBackThenSucceeds("in_progress",
                () -> fixture.acceptance.submitAcceptance(WORK_ORDER_ID, null, technician, "127.0.0.1"),
                "pending_acceptance",
                () -> assertThat(fixture.repairs.findLatestCycle(WORK_ORDER_ID).orElseThrow().endedAt())
                        .isNull(),
                () -> assertThat(fixture.repairs.findLatestCycle(WORK_ORDER_ID).orElseThrow().endedAt())
                        .isEqualTo(T0));
    }

    @Test
    void acceptancePassedRollsBackOnClockRollbackAndSucceedsWithZeroDurationAtSameMillisecond() {
        Fixture fixture = pendingAcceptanceFixture();
        AcceptanceActor operator = new AcceptanceActor(OPERATOR_ID, "operator", "workshop_1");
        fixture.assertRollsBackThenSucceeds("pending_acceptance",
                () -> fixture.acceptance.recordAcceptance(WORK_ORDER_ID,
                        "{\"result\":\"passed\",\"comment\":\"通过\"}", operator, "127.0.0.1"),
                "pending_close",
                () -> assertThat(fixture.repairs.allAcceptanceRecords()).isEmpty(),
                () -> assertThat(fixture.repairs.allAcceptanceRecords()).hasSize(1));
    }

    @Test
    void acceptanceRejectedRollsBackOnClockRollbackAndSucceedsWithZeroDurationAtSameMillisecond() {
        Fixture fixture = pendingAcceptanceFixture();
        AcceptanceActor operator = new AcceptanceActor(OPERATOR_ID, "operator", "workshop_1");
        fixture.assertRollsBackThenSucceeds("pending_acceptance",
                () -> fixture.acceptance.recordAcceptance(WORK_ORDER_ID,
                        "{\"result\":\"rejected\",\"rework_reason\":\"返工\"}", operator, "127.0.0.1"),
                "returned",
                () -> {
                    assertThat(fixture.repairs.allAcceptanceRecords()).isEmpty();
                    assertThat(fixture.permits.allPermits()).isEmpty();
                },
                () -> {
                    assertThat(fixture.repairs.allAcceptanceRecords()).hasSize(1);
                    assertThat(fixture.permits.allPermits()).hasSize(1);
                });
    }

    @Test
    void closeRollsBackOnClockRollbackAndSucceedsWithZeroDurationAtSameMillisecond() {
        Fixture fixture = new Fixture("pending_close", TECHNICIAN_ID, "C");
        WorkOrderActor supervisor = new WorkOrderActor(SUPERVISOR_ID, "supervisor");
        fixture.assertRollsBackThenSucceeds("pending_close",
                () -> fixture.acceptance.close(WORK_ORDER_ID, null, supervisor, "127.0.0.1"),
                "completed", () -> { }, () -> { });
    }

    @Test
    void cancelRollsBackOnClockRollbackAndSucceedsWithZeroDurationAtSameMillisecond() {
        Fixture fixture = new Fixture("accepted", TECHNICIAN_ID, "C");
        WorkOrderActor supervisor = new WorkOrderActor(SUPERVISOR_ID, "supervisor");
        fixture.assertRollsBackThenSucceeds("accepted",
                () -> fixture.cancel.cancel(WORK_ORDER_ID, "{\"reason\":\"取消\"}",
                        supervisor, "127.0.0.1"),
                "cancelled", () -> { }, () -> { });
    }

    private static Fixture pendingAcceptanceFixture() {
        Fixture fixture = new Fixture("pending_acceptance", TECHNICIAN_ID, "C");
        fixture.repairs.seedCycle(1L, WORK_ORDER_ID, 1, T0.minusSeconds(60), T0.minusSeconds(30),
                0L, false, T0.minusSeconds(60));
        return fixture;
    }

    private static final class Fixture {

        private final MutableClock clock = new MutableClock(T0, ZoneOffset.UTC);
        private final InMemoryCatalogRepository catalog = new InMemoryCatalogRepository();
        private final InMemoryUserRepository users = new InMemoryUserRepository();
        private final InMemoryWorkOrderRepository workOrders = new InMemoryWorkOrderRepository();
        private final InMemoryDowntimeRepository downtimes =
                new InMemoryDowntimeRepository(workOrders, catalog);
        private final InMemoryPermitRepository permits =
                new InMemoryPermitRepository(workOrders, catalog);
        private final InMemoryRepairRepository repairs = new InMemoryRepairRepository();
        private final InMemoryInventoryRepository inventory = new InMemoryInventoryRepository();
        private final RecordingAuditRecorder audit = new RecordingAuditRecorder();
        private final TestTransactionRunner transactions = new TestTransactionRunner(
                catalog, workOrders, downtimes, permits, repairs, inventory, audit);
        private final SafetyPermitService permitService = new SafetyPermitService(permits, audit, clock);
        private final InventoryService inventoryService =
                new InventoryService(inventory, workOrders, audit, clock);
        private final WorkOrderActionService actions =
                new WorkOrderActionService(workOrders, users, audit, clock);
        private final WorkOrderProgressService progress = new WorkOrderProgressService(
                workOrders, catalog, downtimes, permitService, repairs, inventory, audit, clock);
        private final WorkOrderAcceptanceService acceptance = new WorkOrderAcceptanceService(
                workOrders, catalog, repairs, permitService, inventory, downtimes, audit, clock);
        private final WorkOrderCancelService cancel = new WorkOrderCancelService(
                workOrders, catalog, downtimes, repairs, inventoryService, audit, clock);

        private Fixture(String status, Long assignedTo, String slaClass) {
            catalog.addEquipment(new EquipmentRecord(
                    EQUIPMENT_ID, "CP-01-002", "2号空压机", "air_compressor", "workshop_1",
                    "动力站房", slaClass == null ? "A" : slaClass, "running",
                    LocalDate.of(2024, 3, 10), T0, T0));
            workOrders.seedExistingOrder(new WorkOrderRecord(
                    WORK_ORDER_ID, "WO-20261217-0500", EQUIPMENT_ID, "air_compressor",
                    slaClass == null ? "A" : slaClass, "manual_report", "overheat", null,
                    "urgent", status, "状态历史测试", "种子", false, OPERATOR_ID, T0));
            workOrders.seedActionState(WORK_ORDER_ID, assignedTo,
                    assignedTo == null ? null : SUPERVISOR_ID, T0, T0, T0);
            workOrders.insertInitialStatusHistory(WORK_ORDER_ID, status, null, T0);
        }

        private void seedPermit(String result) {
            Instant validFrom = "RELEASE".equals(result) ? T0.minusSeconds(3600) : null;
            Instant validUntil = "RELEASE".equals(result) ? T0.plusSeconds(24 * 3600) : null;
            long permitId = permits.insertPermit(WORK_ORDER_ID, 1, "simplified", result, T0,
                    SUPERVISOR_ID, T0, validFrom, validUntil);
            if ("RELEASE".equals(result)) {
                permits.insertPermitCheck(permitId, new PermitRepository.NewPermitCheck(
                        "loto", "blocking", true, "satisfied", "loto-证据",
                        TECHNICIAN_ID, T0, null, null, null, T0, T0));
            }
        }

        private void assertRollsBackThenSucceeds(String currentStatus, Supplier<Object> action,
                                                 String targetStatus, Runnable rollbackAssertions,
                                                 Runnable successAssertions) {
            clock.setInstant(ROLLBACK_NOW);
            assertThatThrownBy(() -> transactions.inReadCommitted(action))
                    .isInstanceOf(IllegalStateException.class);
            assertUnchanged(currentStatus);
            rollbackAssertions.run();
            clock.setInstant(T0);
            transactions.inReadCommitted(action);
            assertZeroDurationTransition(currentStatus, targetStatus);
            successAssertions.run();
        }

        private void assertUnchanged(String status) {
            assertThat(workOrders.findById(WORK_ORDER_ID).orElseThrow().status()).isEqualTo(status);
            List<InMemoryWorkOrderRepository.StatusHistoryEntry> history = historyFor();
            assertThat(history).hasSize(1);
            assertThat(history.getFirst().leftAt()).isNull();
            assertThat(history.getFirst().enteredAt()).isEqualTo(T0);
            assertThat(audit.entries()).isEmpty();
        }

        private void assertZeroDurationTransition(String fromStatus, String toStatus) {
            List<InMemoryWorkOrderRepository.StatusHistoryEntry> history = historyFor();
            assertThat(history).hasSize(2);
            InMemoryWorkOrderRepository.StatusHistoryEntry previous = history.get(0);
            InMemoryWorkOrderRepository.StatusHistoryEntry next = history.get(1);
            assertThat(previous.toStatus()).isEqualTo(fromStatus);
            assertThat(previous.leftAt()).isEqualTo(T0);
            assertThat(previous.leftAt()).isAfterOrEqualTo(previous.enteredAt());
            assertThat(next.fromStatus()).isEqualTo(fromStatus);
            assertThat(next.toStatus()).isEqualTo(toStatus);
            assertThat(next.enteredAt()).isEqualTo(T0);
            assertThat(next.leftAt()).isNull();
            assertThat(workOrders.findById(WORK_ORDER_ID).orElseThrow().status()).isEqualTo(toStatus);
        }

        private List<InMemoryWorkOrderRepository.StatusHistoryEntry> historyFor() {
            return workOrders.statusHistory().stream()
                    .filter(entry -> entry.workOrderId() == WORK_ORDER_ID)
                    .toList();
        }
    }
}
