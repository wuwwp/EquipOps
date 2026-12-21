package com.equipops.repair;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import com.equipops.catalog.CatalogRepository.EquipmentRecord;
import com.equipops.downtime.DowntimeRepository;
import com.equipops.inventory.InventoryActor;
import com.equipops.inventory.InventoryService;
import com.equipops.shared.audit.AuditEntry;
import com.equipops.testsupport.InMemoryCatalogRepository;
import com.equipops.testsupport.InMemoryDowntimeRepository;
import com.equipops.testsupport.InMemoryInventoryRepository;
import com.equipops.testsupport.InMemoryRepairRepository;
import com.equipops.testsupport.InMemoryWorkOrderRepository;
import com.equipops.testsupport.MutableClock;
import com.equipops.testsupport.RecordingAuditRecorder;
import com.equipops.workorder.WorkOrderActor;
import com.equipops.workorder.WorkOrderRepository.WorkOrderActionState;
import com.equipops.workorder.WorkOrderRepository.WorkOrderRecord;

import tools.jackson.databind.json.JsonMapper;

/**
 * Verifies the frozen /cancel lock order: unlocked work-order read ->
 * equipment lock -> work_order lock -> spare_part locks by id ascending ->
 * reservation lock, with the equipment lock taken even when no downtime is
 * linked.
 */
class WorkOrderCancelLockOrderTest {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");
    private static final long EQUIPMENT_ID = 100L;
    private static final long WORK_ORDER_ID = 500L;
    private static final long SUPERVISOR_ID = 7L;

    @Test
    void cancelLocksEquipmentFirstThenWorkOrderPartsAscendingAndReservations() {
        List<String> events = new ArrayList<>();
        InMemoryWorkOrderRepository workOrders = new InMemoryWorkOrderRepository() {
            @Override
            public synchronized Optional<WorkOrderRecord> findById(long id) {
                events.add("workOrder.readUnlocked");
                return super.findById(id);
            }

            @Override
            public synchronized Optional<WorkOrderActionState> findByIdForUpdate(long id) {
                events.add("workOrder.lock");
                return super.findByIdForUpdate(id);
            }

            @Override
            public synchronized int updateCancelled(long workOrderId, String fromStatus, String cancelReason,
                                                    Instant pauseEndedAt, Instant updatedAt) {
                events.add("workOrder.updateCancelled");
                return super.updateCancelled(workOrderId, fromStatus, cancelReason, pauseEndedAt, updatedAt);
            }
        };
        InMemoryCatalogRepository catalog = new InMemoryCatalogRepository() {
            @Override
            public synchronized Optional<EquipmentRecord> lockEquipmentById(long id) {
                events.add("equipment.lock");
                return super.lockEquipmentById(id);
            }
        };
        InMemoryInventoryRepository inventory = new InMemoryInventoryRepository() {
            @Override
            public synchronized List<ReservationRecord> findReservationsByWorkOrderId(long workOrderId) {
                events.add("reservation.candidates");
                return super.findReservationsByWorkOrderId(workOrderId);
            }

            @Override
            public synchronized Optional<SparePartRecord> lockSparePartById(long id) {
                events.add("sparePart.lock:" + id);
                return super.lockSparePartById(id);
            }

            @Override
            public synchronized List<ReservationRecord> lockReservationsByWorkOrderId(long workOrderId) {
                events.add("reservation.lock");
                return super.lockReservationsByWorkOrderId(workOrderId);
            }
        };
        InMemoryRepairRepository repairs = new InMemoryRepairRepository();
        RecordingAuditRecorder auditRecorder = new RecordingAuditRecorder();

        catalog.addEquipment(new EquipmentRecord(
                EQUIPMENT_ID, "CP-01-002", "2号空压机", "air_compressor", "workshop_1",
                "动力站房", "C", "running", LocalDate.of(2024, 3, 10), T0, T0));
        workOrders.seedExistingOrder(new WorkOrderRecord(
                WORK_ORDER_ID, "WO-20261217-0001", EQUIPMENT_ID, "air_compressor", "C",
                "manual_report", "noise", null, "medium", "accepted", "CP-01-002 异常噪声",
                "锁序测试", false, null, T0));
        workOrders.insertInitialStatusHistory(WORK_ORDER_ID, "accepted", null, T0);

        long partOne = inventory.addSparePart("SP-A", "备件A", null, "个", "备件库",
                new BigDecimal("5.00"), new BigDecimal("1.00"), new BigDecimal("0.00"),
                new BigDecimal("0.00"), new BigDecimal("0.00"), "CNY", new BigDecimal("10.00"), T0, T0);
        long partTwo = inventory.addSparePart("SP-B", "备件B", null, "个", "备件库",
                new BigDecimal("5.00"), new BigDecimal("1.00"), new BigDecimal("0.00"),
                new BigDecimal("0.00"), new BigDecimal("0.00"), "CNY", new BigDecimal("10.00"), T0, T0);
        inventory.insertStockMovement(partOne, null, null, "receive",
                new BigDecimal("5.00"), SUPERVISOR_ID, "期初库存", T0);
        inventory.insertStockMovement(partTwo, null, null, "receive",
                new BigDecimal("5.00"), SUPERVISOR_ID, "期初库存", T0);
        long firstReservation = inventory.insertReservation(
                WORK_ORDER_ID, partTwo, new BigDecimal("1.00"), 3L, T0, T0);
        long secondReservation = inventory.insertReservation(
                WORK_ORDER_ID, partOne, new BigDecimal("1.00"), 3L, T0, T0);

        
        InventoryService inventoryService = new InventoryService(
                inventory, workOrders, auditRecorder, Clock.fixed(T0, ZoneOffset.UTC));
        InMemoryDowntimeRepository downtimeRepository =
                new InMemoryDowntimeRepository(workOrders, catalog);
        WorkOrderCancelService service = new WorkOrderCancelService(
                workOrders, catalog, downtimeRepository, repairs, inventoryService,
                auditRecorder, Clock.fixed(T0, ZoneOffset.UTC));

        WorkOrderCancelService.CancelResult result = service.cancel(
                WORK_ORDER_ID, "{\"reason\":\"锁序验证\"}",
                new WorkOrderActor(SUPERVISOR_ID, "supervisor"), "127.0.0.1");

        assertThat(result.status()).isEqualTo("cancelled");
        int readIndex = events.indexOf("workOrder.readUnlocked");
        int equipmentLockIndex = events.indexOf("equipment.lock");
        int workOrderLockIndex = events.indexOf("workOrder.lock");
        int candidatesIndex = events.indexOf("reservation.candidates");
        int partOneLockIndex = events.indexOf("sparePart.lock:" + partOne);
        int partTwoLockIndex = events.indexOf("sparePart.lock:" + partTwo);
        int reservationLockIndex = events.indexOf("reservation.lock");
        assertThat(readIndex).isZero();
        assertThat(equipmentLockIndex).isEqualTo(1);
        assertThat(workOrderLockIndex).isEqualTo(2);
        assertThat(candidatesIndex).isGreaterThan(workOrderLockIndex);
        assertThat(partOneLockIndex).isGreaterThan(candidatesIndex);
        assertThat(partTwoLockIndex).isGreaterThan(partOneLockIndex);
        assertThat(reservationLockIndex).isGreaterThan(partTwoLockIndex);
        assertThat(events.indexOf("workOrder.updateCancelled")).isGreaterThan(reservationLockIndex);
        assertThat(inventory.findReservationById(firstReservation).orElseThrow().status())
                .isEqualTo("released");
        assertThat(inventory.findReservationById(secondReservation).orElseThrow().status())
                .isEqualTo("released");
        List<AuditEntry> cancelAudits = auditRecorder.entries().stream()
                .filter(entry -> entry.action().equals("work_order.cancelled"))
                .toList();
        assertThat(cancelAudits).hasSize(1);
        List<Long> releasedIds = ((List<?>) cancelAudits.getFirst().after().get("released_reservation_ids"))
                .stream()
                .map(item -> ((Number) item).longValue())
                .toList();
        assertThat(releasedIds).containsExactlyInAnyOrder(firstReservation, secondReservation);
    }

    @Test
    void cancelReadsNowOnlyAfterAllSparePartLocksAreAcquired() throws Exception {
        Instant t1 = T0.plusSeconds(120);
        MutableClock clock = new MutableClock(T0, ZoneOffset.UTC);
        CountDownLatch firstPartLockEntered = new CountDownLatch(1);
        CountDownLatch releaseFirstPartLock = new CountDownLatch(1);
        InMemoryWorkOrderRepository workOrders = new InMemoryWorkOrderRepository();
        InMemoryCatalogRepository catalog = new InMemoryCatalogRepository();
        long blockerPartId = 1L;
        InMemoryInventoryRepository inventory = new InMemoryInventoryRepository() {
            @Override
            public Optional<SparePartRecord> lockSparePartById(long id) {
                if (id == blockerPartId) {
                    firstPartLockEntered.countDown();
                    try {
                        if (!releaseFirstPartLock.await(5, TimeUnit.SECONDS)) {
                            throw new IllegalStateException("first part lock gate timeout");
                        }
                    } catch (InterruptedException exception) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("interrupted at first part lock gate", exception);
                    }
                }
                return super.lockSparePartById(id);
            }
        };
        InMemoryRepairRepository repairs = new InMemoryRepairRepository();
        RecordingAuditRecorder auditRecorder = new RecordingAuditRecorder();

        catalog.addEquipment(new EquipmentRecord(
                EQUIPMENT_ID, "CP-01-002", "2号空压机", "air_compressor", "workshop_1",
                "动力站房", "C", "running", LocalDate.of(2024, 3, 10), T0, T0));
        workOrders.seedExistingOrder(new WorkOrderRecord(
                WORK_ORDER_ID, "WO-20261217-0001", EQUIPMENT_ID, "air_compressor", "C",
                "manual_report", "noise", null, "medium", "accepted", "CP-01-002 异常噪声",
                "锁后取时测试", false, null, T0));
        workOrders.insertInitialStatusHistory(WORK_ORDER_ID, "accepted", null, T0);
        long partOne = inventory.addSparePart("SP-LOCK-1", "先锁备件", null, "个", "备件库",
                new BigDecimal("5.00"), new BigDecimal("1.00"), new BigDecimal("0.00"),
                new BigDecimal("0.00"), new BigDecimal("0.00"), "CNY", new BigDecimal("10.00"), T0, T0);
        long partTwo = inventory.addSparePart("SP-LOCK-2", "后锁备件", null, "个", "备件库",
                new BigDecimal("5.00"), new BigDecimal("1.00"), new BigDecimal("0.00"),
                new BigDecimal("0.00"), new BigDecimal("0.00"), "CNY", new BigDecimal("10.00"), T0, T0);
        assertThat(partOne).isEqualTo(blockerPartId);
        inventory.insertStockMovement(partOne, null, null, "receive",
                new BigDecimal("5.00"), SUPERVISOR_ID, "期初库存", T0);
        inventory.insertStockMovement(partTwo, null, null, "receive",
                new BigDecimal("5.00"), SUPERVISOR_ID, "期初库存", T0);
        inventory.insertReservation(WORK_ORDER_ID, partOne, new BigDecimal("1.00"), 3L, T0, T0);
        inventory.insertReservation(WORK_ORDER_ID, partTwo, new BigDecimal("1.00"), 3L, T0, T0);

        InventoryService inventoryService = new InventoryService(
                inventory, workOrders, auditRecorder, clock);
        InMemoryDowntimeRepository downtimeRepository =
                new InMemoryDowntimeRepository(workOrders, catalog);
        WorkOrderCancelService service = new WorkOrderCancelService(
                workOrders, catalog, downtimeRepository, repairs, inventoryService,
                auditRecorder, clock);

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<WorkOrderCancelService.CancelResult> cancelFuture = pool.submit(() -> service.cancel(
                    WORK_ORDER_ID, "{\"reason\":\"锁后取时\"}",
                    new WorkOrderActor(SUPERVISOR_ID, "supervisor"), "127.0.0.1"));
            assertThat(firstPartLockEntered.await(5, TimeUnit.SECONDS)).isTrue();
            clock.setInstant(t1);
            InventoryActor storekeeper = new InventoryActor(4L, "storekeeper", null);
            InventoryService.ReceiveResult received = inventoryService.receive(
                    partTwo, "{\"quantity\":\"1.00\"}", storekeeper, "127.0.0.1");
            assertThat(received.movement().createdAt()).isEqualTo(t1);
            releaseFirstPartLock.countDown();
            WorkOrderCancelService.CancelResult result = cancelFuture.get(5, TimeUnit.SECONDS);

            assertThat(result.updatedAt()).isAfterOrEqualTo(received.movement().createdAt());
            assertThat(result.updatedAt()).isEqualTo(t1);
            AuditEntry cancelAudit = auditRecorder.entries().stream()
                    .filter(entry -> entry.action().equals("work_order.cancelled"))
                    .findFirst().orElseThrow();
            assertThat(cancelAudit.createdAt()).isAfterOrEqualTo(received.movement().createdAt());
            assertThat(inventory.findReservationById(1L).orElseThrow().updatedAt())
                    .isEqualTo(t1);
            assertThat(inventory.findSparePartById(partTwo).orElseThrow().updatedAt())
                    .isEqualTo(t1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void cancelLocksOnlyOpenReservationPartsAndSkipsReturnedReservationPart() {
        List<String> events = new ArrayList<>();
        InMemoryWorkOrderRepository workOrders = new InMemoryWorkOrderRepository();
        InMemoryCatalogRepository catalog = new InMemoryCatalogRepository();
        InMemoryInventoryRepository inventory = new InMemoryInventoryRepository() {
            @Override
            public synchronized Optional<SparePartRecord> lockSparePartById(long id) {
                events.add("sparePart.lock:" + id);
                return super.lockSparePartById(id);
            }

            @Override
            public synchronized List<ReservationRecord> lockReservationsByWorkOrderId(long workOrderId) {
                List<ReservationRecord> locked = super.lockReservationsByWorkOrderId(workOrderId);
                events.add("reservation.lock:" + locked.stream()
                        .map(ReservationRecord::id)
                        .toList());
                return locked;
            }
        };
        InMemoryRepairRepository repairs = new InMemoryRepairRepository();
        RecordingAuditRecorder auditRecorder = new RecordingAuditRecorder();

        catalog.addEquipment(new EquipmentRecord(
                EQUIPMENT_ID, "CP-01-002", "2号空压机", "air_compressor", "workshop_1",
                "动力站房", "C", "running", LocalDate.of(2024, 3, 10), T0, T0));
        workOrders.seedExistingOrder(new WorkOrderRecord(
                WORK_ORDER_ID, "WO-20261217-0001", EQUIPMENT_ID, "air_compressor", "C",
                "manual_report", "noise", null, "medium", "accepted", "CP-01-002 异常噪声",
                "锁范围测试", false, null, T0));
        workOrders.insertInitialStatusHistory(WORK_ORDER_ID, "accepted", null, T0);

        long returnedPart = inventory.addSparePart("SP-RETURNED", "已退备件", null, "个", "备件库",
                new BigDecimal("5.00"), new BigDecimal("0.00"), new BigDecimal("1.00"),
                new BigDecimal("1.00"), new BigDecimal("0.00"), "CNY", new BigDecimal("10.00"), T0, T0);
        long activePart = inventory.addSparePart("SP-ACTIVE", "活跃备件", null, "个", "备件库",
                new BigDecimal("5.00"), new BigDecimal("1.00"), new BigDecimal("0.00"),
                new BigDecimal("0.00"), new BigDecimal("0.00"), "CNY", new BigDecimal("10.00"), T0, T0);
        inventory.insertStockMovement(returnedPart, null, null, "receive",
                new BigDecimal("5.00"), SUPERVISOR_ID, "期初库存", T0);
        inventory.insertStockMovement(returnedPart, WORK_ORDER_ID, null, "issue",
                new BigDecimal("1.00"), SUPERVISOR_ID, null, T0);
        inventory.insertStockMovement(returnedPart, WORK_ORDER_ID, null, "return",
                new BigDecimal("1.00"), SUPERVISOR_ID, null, T0);
        inventory.insertStockMovement(activePart, null, null, "receive",
                new BigDecimal("5.00"), SUPERVISOR_ID, "期初库存", T0);
        long returnedReservation = inventory.insertReservation(
                WORK_ORDER_ID, returnedPart, new BigDecimal("1.00"), 3L, T0, T0);
        inventory.setReservationProgress(returnedReservation,
                new BigDecimal("1.00"), new BigDecimal("0.00"), new BigDecimal("1.00"),
                "returned", T0);
        long activeReservation = inventory.insertReservation(
                WORK_ORDER_ID, activePart, new BigDecimal("1.00"), 3L, T0, T0);

        InventoryService inventoryService = new InventoryService(
                inventory, workOrders, auditRecorder, Clock.fixed(T0, ZoneOffset.UTC));
        InMemoryDowntimeRepository downtimeRepository =
                new InMemoryDowntimeRepository(workOrders, catalog);
        WorkOrderCancelService service = new WorkOrderCancelService(
                workOrders, catalog, downtimeRepository, repairs, inventoryService,
                auditRecorder, Clock.fixed(T0, ZoneOffset.UTC));

        WorkOrderCancelService.CancelResult result = service.cancel(
                WORK_ORDER_ID, "{\"reason\":\"锁范围验证\"}",
                new WorkOrderActor(SUPERVISOR_ID, "supervisor"), "127.0.0.1");

        assertThat(result.status()).isEqualTo("cancelled");
        assertThat(events).contains("sparePart.lock:" + activePart);
        assertThat(events).doesNotContain("sparePart.lock:" + returnedPart);
        int partLockIndex = events.indexOf("sparePart.lock:" + activePart);
        int reservationLockIndex = events.stream()
                .filter(event -> event.startsWith("reservation.lock:"))
                .map(events::indexOf)
                .findFirst().orElseThrow();
        assertThat(reservationLockIndex).isGreaterThan(partLockIndex);
        assertThat(events.get(reservationLockIndex))
                .isEqualTo("reservation.lock:[" + activeReservation + "]");
        assertThat(inventory.findReservationById(returnedReservation).orElseThrow().status())
                .isEqualTo("returned");
        assertThat(inventory.findReservationById(activeReservation).orElseThrow().status())
                .isEqualTo("released");
    }
}
