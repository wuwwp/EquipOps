package com.equipops.repair;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.equipops.catalog.CatalogRepository.ActiveDowntimeRecord;
import com.equipops.catalog.CatalogRepository.EquipmentRecord;
import com.equipops.inventory.InventoryService;
import com.equipops.permit.PermitRepository;
import com.equipops.permit.SafetyPermitService;
import com.equipops.testsupport.InMemoryCatalogRepository;
import com.equipops.testsupport.InMemoryDowntimeRepository;
import com.equipops.testsupport.InMemoryInventoryRepository;
import com.equipops.testsupport.InMemoryPermitRepository;
import com.equipops.testsupport.InMemoryRepairRepository;
import com.equipops.testsupport.InMemoryWorkOrderRepository;
import com.equipops.testsupport.MutableClock;
import com.equipops.testsupport.RecordingAuditRecorder;
import com.equipops.workorder.WorkOrderActor;
import com.equipops.workorder.WorkOrderRepository.WorkOrderActionState;
import com.equipops.workorder.WorkOrderRepository.WorkOrderLifecycleState;
import com.equipops.workorder.WorkOrderRepository.WorkOrderRecord;

/**
 * Deterministic lock-wait interleavings: the second request waits on the
 * work_order row lock until the first transaction has taken its timestamp and
 * finished, so persisted history, pause and cycle intervals must stay ordered
 * and contiguous.
 */
class TimeOrderingInterleavingTest {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");
    private static final long EQUIPMENT_ID = 100L;
    private static final long WORK_ORDER_ID = 500L;
    private static final long TECHNICIAN_ID = 2L;
    private static final long SUPERVISOR_ID = 7L;
    private static final long OPERATOR_ID = 3L;
    private static final long STOREKEEPER_ID = 4L;
    private final ExecutorService pool = Executors.newFixedThreadPool(2);

    @AfterEach
    void tearDown() {
        pool.shutdownNow();
    }

    @Test
    void pauseAndCancelInterleavedOnWorkOrderLockKeepPauseAndHistoryAdjacent() throws Exception {
        Fixture fixture = new Fixture();
        fixture.seedAcceptedOrder();
        fixture.catalog.addActiveDowntime(EQUIPMENT_ID,
                new ActiveDowntimeRecord(1L, T0, "停机", "active"));
        fixture.catalog.linkActiveDowntimeWorkOrder(EQUIPMENT_ID, WORK_ORDER_ID);
        long partId = fixture.inventory.addSparePart("SP-TIME-000", "时序件", "个",
                new BigDecimal("0.00"), new BigDecimal("0.00"), "CNY", new BigDecimal("1.00"), T0, T0);
        Instant t1 = T0.plusSeconds(5);
        Instant t2 = T0.plusSeconds(15);
        fixture.mutableClock.setInstant(t1);
        GatedClock gatedClock = fixture.gatedClock();
        WorkOrderProgressService progressService = fixture.progressService(gatedClock);
        WorkOrderCancelService cancelService = fixture.cancelService(gatedClock);

        Future<WorkOrderProgressService.PauseResult> pauseFuture = pool.submit(() -> {
            gatedClock.gateCurrentThread();
            try {
                return progressService.pause(WORK_ORDER_ID,
                        "{\"reason\":\"waiting_parts\",\"note\":\"等件\",\"parts\":[{\"part_id\":"
                                + partId + ",\"quantity\":\"1.00\"}]}",
                        new WorkOrderActor(TECHNICIAN_ID, "technician"), "127.0.0.1");
            } finally {
                fixture.workOrders.releaseRowLock();
            }
        });
        assertThat(gatedClock.awaitGatedTime()).isTrue();
        Future<WorkOrderCancelService.CancelResult> cancelFuture = pool.submit(() -> {
            try {
                return cancelService.cancel(WORK_ORDER_ID, "{\"reason\":\"立即取消\"}",
                        new WorkOrderActor(SUPERVISOR_ID, "supervisor"), "127.0.0.1");
            } finally {
                fixture.workOrders.releaseRowLock();
            }
        });
        Thread.sleep(100);
        fixture.mutableClock.setInstant(t2);
        gatedClock.releaseGatedTime();

        assertThat(pauseFuture.get(5, TimeUnit.SECONDS).status()).isEqualTo("paused");
        assertThat(cancelFuture.get(5, TimeUnit.SECONDS).status()).isEqualTo("cancelled");

        RepairRepository.PauseRecord pause = fixture.repairs.allPauses().getFirst();
        assertThat(pause.startedAt()).isEqualTo(t1);
        assertThat(pause.endedAt()).isEqualTo(t2);
        assertThat(pause.durationSeconds()).isEqualTo(10L);
        assertThat(pause.endedAt()).isAfterOrEqualTo(pause.startedAt());

        List<InMemoryWorkOrderRepository.StatusHistoryEntry> history = fixture.workOrders.statusHistory();
        assertThat(history).hasSize(3);
        assertThat(history)
                .extracting(InMemoryWorkOrderRepository.StatusHistoryEntry::fromStatus,
                        InMemoryWorkOrderRepository.StatusHistoryEntry::toStatus,
                        InMemoryWorkOrderRepository.StatusHistoryEntry::enteredAt,
                        InMemoryWorkOrderRepository.StatusHistoryEntry::leftAt)
                .containsExactly(
                        tuple(null, "accepted", T0, t1),
                        tuple("accepted", "paused", t1, t2),
                        tuple("paused", "cancelled", t2, null));
        assertHistoryIntervalsContiguous(history);
    }

    @Test
    void continueRepairAndSubmitAcceptanceInterleavedOnWorkOrderLockKeepIntervalsOrdered()
            throws Exception {
        Fixture fixture = new Fixture();
        fixture.seedAcceptedOrder();
        WorkOrderProgressService progressService = fixture.progressService(Clock.fixed(T0, ZoneOffset.UTC));
        WorkOrderAcceptanceService acceptanceService =
                fixture.acceptanceService(Clock.fixed(T0, ZoneOffset.UTC));
        WorkOrderActor technician = new WorkOrderActor(TECHNICIAN_ID, "technician");
        assertThat(progressService.start(WORK_ORDER_ID, "{\"expected_permit_version\":1}",
                technician, "127.0.0.1").status()).isEqualTo("in_progress");
        progressService.saveRepairRecord(WORK_ORDER_ID,
                "{\"cause\":\"原因\",\"measures\":\"措施\",\"test_result\":\"结果\",\"labor_hours\":\"1.00\"}",
                technician, "127.0.0.1");
        long partId = fixture.inventory.addSparePart("SP-TIME-001", "时序件", "个",
                new BigDecimal("0.00"), new BigDecimal("0.00"), "CNY", new BigDecimal("1.00"), T0, T0);
        assertThat(progressService.pause(WORK_ORDER_ID,
                "{\"reason\":\"waiting_parts\",\"note\":\"等件\",\"parts\":[{\"part_id\":"
                        + partId + ",\"quantity\":\"1.00\"}]}",
                technician, "127.0.0.1").status()).isEqualTo("paused");
        fixture.workOrders.releaseAllRowLocks();
        fixture.inventory.insertStockMovement(partId, WORK_ORDER_ID, null, "issue",
                new BigDecimal("1.00"), STOREKEEPER_ID, null, T0);

        Instant t1 = T0.plusSeconds(10);
        Instant t2 = T0.plusSeconds(25);
        fixture.mutableClock.setInstant(t1);
        GatedClock gatedClock = fixture.gatedClock();
        WorkOrderProgressService gatedProgress = fixture.progressService(gatedClock);
        WorkOrderAcceptanceService gatedAcceptance = fixture.acceptanceService(gatedClock);

        Future<WorkOrderProgressService.ContinueResult> continueFuture = pool.submit(() -> {
            gatedClock.gateCurrentThread();
            try {
                return gatedProgress.continueRepair(WORK_ORDER_ID,
                        "{\"expected_permit_version\":1,\"expected_pause_id\":1,\"conditions_unchanged\":true}",
                        technician, "127.0.0.1");
            } finally {
                fixture.workOrders.releaseAllRowLocks();
            }
        });
        assertThat(gatedClock.awaitGatedTime()).isTrue();
        Future<WorkOrderAcceptanceService.SubmitAcceptanceResult> submitFuture = pool.submit(() -> {
            try {
                return gatedAcceptance.submitAcceptance(WORK_ORDER_ID, null,
                        technician, "127.0.0.1");
            } finally {
                fixture.workOrders.releaseRowLock();
            }
        });
        Thread.sleep(100);
        fixture.mutableClock.setInstant(t2);
        gatedClock.releaseGatedTime();

        assertThat(continueFuture.get(5, TimeUnit.SECONDS).status()).isEqualTo("in_progress");
        assertThat(submitFuture.get(5, TimeUnit.SECONDS).status()).isEqualTo("pending_acceptance");

        RepairRepository.PauseRecord pause = fixture.repairs.allPauses().getFirst();
        assertThat(pause.startedAt()).isEqualTo(T0);
        assertThat(pause.endedAt()).isEqualTo(t1);
        assertThat(pause.durationSeconds()).isEqualTo(10L);
        RepairRepository.RepairCycleRecord cycle = fixture.repairs.findLatestCycle(WORK_ORDER_ID).orElseThrow();
        assertThat(cycle.startedAt()).isEqualTo(T0);
        assertThat(cycle.endedAt()).isEqualTo(t2);
        assertThat(cycle.endedAt()).isAfterOrEqualTo(cycle.startedAt());
        assertThat(cycle.endedAt()).isAfterOrEqualTo(pause.endedAt());

        List<InMemoryWorkOrderRepository.StatusHistoryEntry> history = fixture.workOrders.statusHistory();
        assertThat(history).hasSize(5);
        assertThat(history).extracting(InMemoryWorkOrderRepository.StatusHistoryEntry::toStatus)
                .containsExactly("accepted", "in_progress", "paused", "in_progress",
                        "pending_acceptance");
        assertThat(history.get(2).leftAt()).isEqualTo(t1);
        assertThat(history.get(3).enteredAt()).isEqualTo(t1);
        assertThat(history.get(3).leftAt()).isEqualTo(t2);
        assertThat(history.get(4).enteredAt()).isEqualTo(t2);
        assertThat(history.get(4).leftAt()).isNull();
        assertHistoryIntervalsContiguous(history);
    }

    private static void assertHistoryIntervalsContiguous(
            List<InMemoryWorkOrderRepository.StatusHistoryEntry> history) {
        for (int index = 0; index < history.size() - 1; index++) {
            assertThat(history.get(index).leftAt())
                    .as("相邻历史区间衔接 index=%d", index)
                    .isEqualTo(history.get(index + 1).enteredAt());
            assertThat(history.get(index).leftAt())
                    .isAfterOrEqualTo(history.get(index).enteredAt());
        }
    }

    private static final class Fixture {

        private final MutableClock mutableClock = new MutableClock(T0, ZoneOffset.UTC);
        private final InMemoryCatalogRepository catalog = new InMemoryCatalogRepository();
        private final LockingWorkOrderRepository workOrders = new LockingWorkOrderRepository();
        private final InMemoryPermitRepository permits = new InMemoryPermitRepository(workOrders, catalog);
        private final InMemoryRepairRepository repairs = new InMemoryRepairRepository();
        private final InMemoryDowntimeRepository downtimes = new InMemoryDowntimeRepository(workOrders, catalog);
        private final InMemoryInventoryRepository inventory = new InMemoryInventoryRepository();
        private final RecordingAuditRecorder audit = new RecordingAuditRecorder();

        private Fixture() {
            catalog.addEquipment(new EquipmentRecord(
                    EQUIPMENT_ID, "CP-TIME-001", "时序设备", "air_compressor", "workshop_1",
                    "动力站房", "C", "running", LocalDate.of(2024, 1, 15), T0, T0));
        }

        private void seedAcceptedOrder() {
            workOrders.seedExistingOrder(new WorkOrderRecord(
                    WORK_ORDER_ID, "WO-20261217-0500", EQUIPMENT_ID, "air_compressor", "C",
                    "manual_report", "noise", null, "medium", "accepted",
                    "时序测试工单", "种子", false, OPERATOR_ID, T0));
            workOrders.seedActionState(WORK_ORDER_ID, TECHNICIAN_ID, SUPERVISOR_ID,
                    T0, T0, T0);
            workOrders.insertInitialStatusHistory(WORK_ORDER_ID, "accepted", OPERATOR_ID, T0);
            long permitId = permits.insertPermit(WORK_ORDER_ID, 1, "simplified", "RELEASE", T0,
                    SUPERVISOR_ID, T0, T0, T0.plusSeconds(24 * 3600));
            permits.insertPermitCheck(permitId, new PermitRepository.NewPermitCheck(
                    "loto", "blocking", true, "satisfied", "loto-证据",
                    TECHNICIAN_ID, T0, null, null, null, T0, T0));
        }

        private GatedClock gatedClock() {
            return new GatedClock(mutableClock);
        }

        private SafetyPermitService permitService(Clock clock) {
            return new SafetyPermitService(permits, audit, clock);
        }

        private InventoryService inventoryService(Clock clock) {
            return new InventoryService(inventory, workOrders, audit, clock);
        }

        private WorkOrderProgressService progressService(Clock clock) {
            return new WorkOrderProgressService(workOrders, catalog, downtimes, permitService(clock),
                    repairs, inventory, audit, clock);
        }

        private WorkOrderAcceptanceService acceptanceService(Clock clock) {
            return new WorkOrderAcceptanceService(workOrders, catalog, repairs, permitService(clock),
                    inventory, downtimes, audit, clock);
        }

        private WorkOrderCancelService cancelService(Clock clock) {
            return new WorkOrderCancelService(workOrders, catalog, downtimes, repairs,
                    inventoryService(clock), audit, clock);
        }
    }

    private static final class LockingWorkOrderRepository extends InMemoryWorkOrderRepository {

        private final ReentrantLock rowLock = new ReentrantLock(true);

        @Override
        public Optional<WorkOrderActionState> findByIdForUpdate(long id) {
            rowLock.lock();
            return super.findByIdForUpdate(id);
        }

        @Override
        public Optional<WorkOrderLifecycleState> findLifecycleForUpdate(long id) {
            rowLock.lock();
            return super.findLifecycleForUpdate(id);
        }

        private void releaseRowLock() {
            if (rowLock.isHeldByCurrentThread()) {
                rowLock.unlock();
            }
        }

        private void releaseAllRowLocks() {
            while (rowLock.isHeldByCurrentThread()) {
                rowLock.unlock();
            }
        }
    }

    private static final class GatedClock extends Clock {

        private final MutableClock delegate;
        private volatile Thread gatedThread;
        private final CountDownLatch timeTaken = new CountDownLatch(1);
        private final CountDownLatch releaseTime = new CountDownLatch(1);
        private final AtomicBoolean gated = new AtomicBoolean(false);

        private GatedClock(MutableClock delegate) {
            this.delegate = delegate;
        }

        private void gateCurrentThread() {
            this.gatedThread = Thread.currentThread();
        }

        @Override
        public ZoneId getZone() {
            return delegate.getZone();
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return delegate.withZone(zone);
        }

        @Override
        public Instant instant() {
            Instant value = delegate.instant();
            if (Thread.currentThread() == gatedThread
                    && gated.compareAndSet(false, true)) {
                timeTaken.countDown();
                try {
                    if (!releaseTime.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting to release gated clock");
                    }
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted while waiting on gated clock", exception);
                }
            }
            return value;
        }

        private boolean awaitGatedTime() throws InterruptedException {
            return timeTaken.await(5, TimeUnit.SECONDS);
        }

        private void releaseGatedTime() {
            releaseTime.countDown();
        }
    }

}
