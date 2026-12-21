package com.equipops.intake;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.equipops.catalog.CatalogRepository.EquipmentRecord;
import com.equipops.catalog.CatalogRepository.FaultTypeDetailRecord;
import com.equipops.downtime.DowntimeService;
import com.equipops.shared.audit.AuditEntry;
import com.equipops.testsupport.InMemoryCatalogRepository;
import com.equipops.testsupport.InMemoryDowntimeRepository;
import com.equipops.testsupport.InMemoryIntakeRepository;
import com.equipops.testsupport.InMemoryWorkOrderRepository;
import com.equipops.testsupport.MutableClock;
import com.equipops.testsupport.RecordingAuditRecorder;
import com.equipops.workorder.DuplicateDedupKeyException;
import com.equipops.workorder.OrderNoAllocator;
import com.equipops.workorder.WorkOrderRepository;

import tools.jackson.databind.json.JsonMapper;

class IntakeServiceTest {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");

    private MutableClock clock;
    private InMemoryCatalogRepository catalogRepository;
    private InMemoryIntakeRepository intakeRepository;
    private InMemoryWorkOrderRepository workOrderDelegate;
    private InMemoryDowntimeRepository downtimeRepository;
    private RecordingAuditRecorder auditRecorder;
    private JsonMapper jsonMapper;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(T0, ZoneOffset.UTC);
        catalogRepository = new InMemoryCatalogRepository();
        intakeRepository = new InMemoryIntakeRepository();
        workOrderDelegate = new InMemoryWorkOrderRepository();
        downtimeRepository = new InMemoryDowntimeRepository(workOrderDelegate, catalogRepository);
        auditRecorder = new RecordingAuditRecorder();
        jsonMapper = JsonMapper.builder().build();

        catalogRepository.addEquipment(new EquipmentRecord(
                100L, "CP-01-001", "1号空压机", "air_compressor", "workshop_1", "动力站房", "A",
                "running", LocalDate.of(2024, 1, 15), T0, T0));
        catalogRepository.addFaultType(new FaultTypeDetailRecord(
                "overheat", "排气温度高", "urgent", "air_compressor",
                List.of("E057", "高温", "排气温度高")), true);
        catalogRepository.addFaultType(new FaultTypeDetailRecord(
                "oil_leak", "润滑油泄漏", "high", "air_compressor",
                List.of("E045", "漏油", "渗油")), true);
    }

    @Test
    void duplicateDedupKeyInsertFallsBackToExistingOpenWorkOrderMergeWithFinalLockTime() {
        Instant finalTime = T0.plusSeconds(30);
        workOrderDelegate.seedExistingOrder(new WorkOrderRepository.WorkOrderRecord(
                5L, "WO-20261217-0001", 100L, "air_compressor", "A", "manual_report",
                "overheat", null, "urgent", "pending_dispatch", "CP-01-001 排气温度高", "原报修",
                true, 1L, T0));
        RaceSimulatingWorkOrderRepository racingRepository =
                new RaceSimulatingWorkOrderRepository(workOrderDelegate, clock, finalTime);
        IntakeService service = newService(racingRepository);

        IntakeResult result = service.handleManualReport(
                new IntakeActor(1L, "operator", "workshop_1"),
                "{\"equipment_id\":100,\"fault_type_code\":\"overheat\",\"description\":\"再次报修\","
                        + "\"is_downtime\":true}",
                "127.0.0.1");

        assertThat(racingRepository.insertAttempts).isEqualTo(1);
        assertThat(result.status()).isEqualTo(200);
        assertThat(result.merged()).isTrue();
        assertThat(result.duplicate()).isFalse();
        assertThat(result.workOrderId()).isEqualTo(5L);
        assertThat(result.orderNo()).isEqualTo("WO-20261217-0001");
        assertThat(result.workOrderStatus()).isEqualTo("pending_dispatch");
        assertThat(result.dedupReviewStatus()).isEqualTo("none");
        assertThat(result.dedupReviewReason()).isNull();
        assertThat(workOrderDelegate.allOrders()).hasSize(1);
        assertThat(workOrderDelegate.statusHistory()).isEmpty();
        assertThat(intakeRepository.equipmentEvents()).hasSize(1);
        InMemoryIntakeRepository.StoredEquipmentEvent equipmentEvent =
                intakeRepository.equipmentEvents().getFirst();
        assertThat(equipmentEvent.event().occurredAt()).isEqualTo(finalTime);
        assertThat(equipmentEvent.event().receivedAt()).isEqualTo(finalTime);
        assertThat(equipmentEvent.event().createdAt()).isEqualTo(finalTime);
        assertThat(intakeRepository.sourceEvents()).hasSize(1);
        assertThat(intakeRepository.sourceEvents().getFirst().workOrderId()).isEqualTo(5L);
        assertThat(intakeRepository.sourceEvents().getFirst().sourceEventId())
                .isEqualTo(result.sourceEventId());
        assertThat(intakeRepository.sourceEvents().getFirst().eventTime()).isEqualTo(finalTime);
        assertThat(intakeRepository.sourceEventCreatedAtTimes()).containsExactly(finalTime);
        assertThat(downtimeRepository.downtimes()).hasSize(1);
        assertThat(downtimeRepository.downtimes().getFirst().startedAt()).isEqualTo(finalTime);
        var downtimeId = downtimeRepository.downtimes().getFirst().id();
        assertThat(downtimeRepository.links()).containsExactly(
                new InMemoryDowntimeRepository.LinkRecord(downtimeId, 5L, "primary", finalTime));
        assertThat(catalogRepository.findEquipmentById(100L).orElseThrow().updatedAt())
                .isEqualTo(finalTime);
        assertThat(auditRecorder.entries()).hasSize(1);
        AuditEntry audit = auditRecorder.entries().getFirst();
        assertThat(audit.action()).isEqualTo("work_order.merged");
        assertThat(audit.objectId()).isEqualTo(5L);
        assertThat(audit.createdAt()).isEqualTo(finalTime);
        assertThat(audit.before()).containsEntry("work_order_id", 5L)
                .containsEntry("status", "pending_dispatch");
        assertThat(audit.after()).containsEntry("order_no", "WO-20261217-0001")
                .containsEntry("dedup_review_status", "none");
    }

    @Test
    void mergedReportWithDefaultOccurredAtUsesFinalTimeAfterWorkOrderLockWait() {
        Instant finalTime = T0.plusSeconds(60);
        InMemoryWorkOrderRepository delayedRepository =
                new DelayingOpenLockWorkOrderRepository(clock, finalTime);
        delayedRepository.seedExistingOrder(new WorkOrderRepository.WorkOrderRecord(
                5L, "WO-20261217-0001", 100L, "air_compressor", "A", "manual_report",
                "overheat", null, "urgent", "pending_dispatch", "CP-01-001 排气温度高", "原报修",
                true, 1L, T0));
        IntakeService service = newService(delayedRepository);

        IntakeResult result = service.handleManualReport(
                new IntakeActor(1L, "operator", "workshop_1"),
                "{\"equipment_id\":100,\"fault_type_code\":\"overheat\",\"description\":\"缺省时间并入\","
                        + "\"is_downtime\":true}",
                "127.0.0.1");

        assertThat(result.status()).isEqualTo(200);
        assertThat(result.merged()).isTrue();
        assertThat(result.workOrderId()).isEqualTo(5L);
        assertThat(intakeRepository.equipmentEvents()).hasSize(1);
        InMemoryIntakeRepository.StoredEquipmentEvent equipmentEvent =
                intakeRepository.equipmentEvents().getFirst();
        assertThat(equipmentEvent.event().occurredAt()).isEqualTo(finalTime);
        assertThat(equipmentEvent.event().receivedAt()).isEqualTo(finalTime);
        assertThat(equipmentEvent.event().createdAt()).isEqualTo(finalTime);
        assertThat(intakeRepository.sourceEvents().getFirst().eventTime()).isEqualTo(finalTime);
        assertThat(intakeRepository.sourceEventCreatedAtTimes()).containsExactly(finalTime);
        assertThat(downtimeRepository.downtimes()).hasSize(1);
        assertThat(downtimeRepository.downtimes().getFirst().startedAt()).isEqualTo(finalTime);
        var downtimeId = downtimeRepository.downtimes().getFirst().id();
        assertThat(downtimeRepository.links()).containsExactly(
                new InMemoryDowntimeRepository.LinkRecord(downtimeId, 5L, "primary", finalTime));
        assertThat(auditRecorder.entries()).hasSize(1);
        assertThat(auditRecorder.entries().getFirst().action()).isEqualTo("work_order.merged");
        assertThat(auditRecorder.entries().getFirst().createdAt()).isEqualTo(finalTime);
    }

    @Test
    void mergeDedupWindowIncludesExactly300SecondsAndFlagsLaterEvents() {
        clock.setInstant(T0.plus(Duration.ofMinutes(10)));
        workOrderDelegate.seedExistingOrder(new WorkOrderRepository.WorkOrderRecord(
                5L, "WO-20261217-0001", 100L, "air_compressor", "A", "manual_report",
                "overheat", null, "urgent", "pending_dispatch", "CP-01-001 排气温度高", "原报修",
                true, 1L, T0));
        IntakeService service = newService(workOrderDelegate);

        IntakeResult atBoundary = service.handleManualReport(
                new IntakeActor(1L, "operator", "workshop_1"),
                "{\"equipment_id\":100,\"fault_type_code\":\"overheat\","
                        + "\"description\":\"300秒边界\","
                        + "\"occurred_at\":\"2026-12-17T09:05:00+08:00\"}",
                "127.0.0.1");
        assertThat(atBoundary.status()).isEqualTo(200);
        assertThat(atBoundary.merged()).isTrue();
        assertThat(atBoundary.dedupReviewStatus()).isEqualTo("none");
        assertThat(atBoundary.dedupReviewReason()).isNull();

        IntakeResult afterBoundary = service.handleManualReport(
                new IntakeActor(1L, "operator", "workshop_1"),
                "{\"equipment_id\":100,\"fault_type_code\":\"overheat\","
                        + "\"description\":\"300秒后1毫秒\","
                        + "\"occurred_at\":\"2026-12-17T09:05:00.001+08:00\"}",
                "127.0.0.1");
        assertThat(afterBoundary.status()).isEqualTo(200);
        assertThat(afterBoundary.merged()).isTrue();
        assertThat(afterBoundary.dedupReviewStatus()).isEqualTo("pending");
        assertThat(afterBoundary.dedupReviewReason()).isEqualTo("over_300s");
        assertThat(workOrderDelegate.allOrders()).hasSize(1);
        assertThat(intakeRepository.sourceEvents()).hasSize(2);
    }

    @Test
    void orderNoAllocatorFormatsShanghaiDateAndExpandsBeyondFourDigits() {
        StubSequenceRepository sequenceRepository = new StubSequenceRepository();
        sequenceRepository.nextSequence = 12345;
        OrderNoAllocator allocator = new OrderNoAllocator(sequenceRepository);

        String lateUtcOrderNo = allocator.next(Instant.parse("2026-12-17T16:00:00Z"));
        assertThat(sequenceRepository.lastBizDate).isEqualTo("20261218");
        assertThat(lateUtcOrderNo).isEqualTo("WO-20261218-12345");

        sequenceRepository.nextSequence = 1;
        String morningOrderNo = allocator.next(Instant.parse("2026-12-17T01:00:00Z"));
        assertThat(sequenceRepository.lastBizDate).isEqualTo("20261217");
        assertThat(morningOrderNo).isEqualTo("WO-20261217-0001");
    }

    private IntakeService newService(WorkOrderRepository workOrderRepository) {
        return new IntakeService(
                catalogRepository,
                intakeRepository,
                workOrderRepository,
                new OrderNoAllocator(workOrderRepository),
                new DowntimeService(downtimeRepository, catalogRepository),
                auditRecorder,
                jsonMapper,
                clock);
    }

    private static final class RaceSimulatingWorkOrderRepository implements WorkOrderRepository {

        private final InMemoryWorkOrderRepository delegate;
        private final MutableClock clock;
        private final Instant raceInstant;
        private int findOpenCalls;
        private int insertAttempts;

        private RaceSimulatingWorkOrderRepository(InMemoryWorkOrderRepository delegate,
                                                  MutableClock clock, Instant raceInstant) {
            this.delegate = delegate;
            this.clock = clock;
            this.raceInstant = raceInstant;
        }

        @Override
        public Optional<WorkOrderRecord> findOpenByDedupKeyForUpdate(long equipmentId, String faultTypeCode) {
            findOpenCalls++;
            if (findOpenCalls == 1) {
                return Optional.empty();
            }
            return delegate.findOpenByDedupKeyForUpdate(equipmentId, faultTypeCode);
        }

        @Override
        public Optional<WorkOrderRecord> findById(long id) {
            return delegate.findById(id);
        }

        @Override
        public Optional<WorkOrderActionState> findByIdForUpdate(long id) {
            return delegate.findByIdForUpdate(id);
        }

        @Override
        public Optional<WorkOrderLifecycleState> findLifecycleForUpdate(long id) {
            return delegate.findLifecycleForUpdate(id);
        }

        @Override
        public long insert(NewWorkOrder workOrder) {
            insertAttempts++;
            clock.setInstant(raceInstant);
            throw new DuplicateDedupKeyException(new IllegalStateException("simulated race"));
        }

        @Override
        public int updateDispatched(long workOrderId, long technicianId, long assignedBy,
                                    Instant assignedAt, Instant updatedAt) {
            return delegate.updateDispatched(workOrderId, technicianId, assignedBy, assignedAt, updatedAt);
        }

        @Override
        public int updateAccepted(long workOrderId, long technicianId, Instant acceptedAt, Instant updatedAt) {
            return delegate.updateAccepted(workOrderId, technicianId, acceptedAt, updatedAt);
        }

        @Override
        public int updateStarted(long workOrderId, String fromStatus, Instant startRepairAt, Instant updatedAt) {
            return delegate.updateStarted(workOrderId, fromStatus, startRepairAt, updatedAt);
        }

        @Override
        public int updatePaused(long workOrderId, String fromStatus, String reason, String note,
                                Instant pauseStartedAt, Instant updatedAt) {
            return delegate.updatePaused(workOrderId, fromStatus, reason, note, pauseStartedAt, updatedAt);
        }

        @Override
        public int updateResumed(long workOrderId, Instant pauseEndedAt, Instant startRepairAt, Instant updatedAt) {
            return delegate.updateResumed(workOrderId, pauseEndedAt, startRepairAt, updatedAt);
        }

        @Override
        public int updateSubmittedForAcceptance(long workOrderId, Instant submitAcceptanceAt, Instant updatedAt) {
            return delegate.updateSubmittedForAcceptance(workOrderId, submitAcceptanceAt, updatedAt);
        }

        @Override
        public int updateAcceptancePassed(long workOrderId, Instant acceptedAcceptanceAt, Instant updatedAt) {
            return delegate.updateAcceptancePassed(workOrderId, acceptedAcceptanceAt, updatedAt);
        }

        @Override
        public int updateAcceptanceRejected(long workOrderId, Instant acceptedAcceptanceAt, Instant updatedAt) {
            return delegate.updateAcceptanceRejected(workOrderId, acceptedAcceptanceAt, updatedAt);
        }

        @Override
        public int updateClosed(long workOrderId, long closedBy, Instant closedAt, Instant updatedAt) {
            return delegate.updateClosed(workOrderId, closedBy, closedAt, updatedAt);
        }

        @Override
        public void insertInitialStatusHistory(long workOrderId, String toStatus, Long operatorId, Instant enteredAt) {
            delegate.insertInitialStatusHistory(workOrderId, toStatus, operatorId, enteredAt);
        }

        @Override
        public void closeCurrentStatusHistory(long workOrderId, Instant leftAt) {
            delegate.closeCurrentStatusHistory(workOrderId, leftAt);
        }

        @Override
        public void insertStatusHistory(long workOrderId, String fromStatus, String toStatus,
                                        Long operatorId, Instant enteredAt) {
            delegate.insertStatusHistory(workOrderId, fromStatus, toStatus, operatorId, enteredAt);
        }

        @Override
        public int nextOrderNoSequence(String bizDate) {
            return delegate.nextOrderNoSequence(bizDate);
        }
    }

    private static final class DelayingOpenLockWorkOrderRepository extends InMemoryWorkOrderRepository {

        private final MutableClock clock;
        private final Instant advancedTo;
        private boolean delayed;

        private DelayingOpenLockWorkOrderRepository(MutableClock clock, Instant advancedTo) {
            this.clock = clock;
            this.advancedTo = advancedTo;
        }

        @Override
        public synchronized Optional<WorkOrderRecord> findOpenByDedupKeyForUpdate(
                long equipmentId, String faultTypeCode) {
            if (!delayed) {
                delayed = true;
                clock.setInstant(advancedTo);
            }
            return super.findOpenByDedupKeyForUpdate(equipmentId, faultTypeCode);
        }
    }

    private static final class StubSequenceRepository implements WorkOrderRepository {

        private int nextSequence;
        private String lastBizDate;

        @Override
        public Optional<WorkOrderRecord> findOpenByDedupKeyForUpdate(long equipmentId, String faultTypeCode) {
            return Optional.empty();
        }

        @Override
        public Optional<WorkOrderRecord> findById(long id) {
            return Optional.empty();
        }

        @Override
        public Optional<WorkOrderActionState> findByIdForUpdate(long id) {
            return Optional.empty();
        }

        @Override
        public Optional<WorkOrderLifecycleState> findLifecycleForUpdate(long id) {
            return Optional.empty();
        }

        @Override
        public long insert(NewWorkOrder workOrder) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int updateDispatched(long workOrderId, long technicianId, long assignedBy,
                                    Instant assignedAt, Instant updatedAt) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int updateAccepted(long workOrderId, long technicianId, Instant acceptedAt, Instant updatedAt) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int updateStarted(long workOrderId, String fromStatus, Instant startRepairAt, Instant updatedAt) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int updatePaused(long workOrderId, String fromStatus, String reason, String note,
                                Instant pauseStartedAt, Instant updatedAt) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int updateResumed(long workOrderId, Instant pauseEndedAt, Instant startRepairAt, Instant updatedAt) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int updateSubmittedForAcceptance(long workOrderId, Instant submitAcceptanceAt, Instant updatedAt) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int updateAcceptancePassed(long workOrderId, Instant acceptedAcceptanceAt, Instant updatedAt) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int updateAcceptanceRejected(long workOrderId, Instant acceptedAcceptanceAt, Instant updatedAt) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int updateClosed(long workOrderId, long closedBy, Instant closedAt, Instant updatedAt) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void insertInitialStatusHistory(long workOrderId, String toStatus, Long operatorId, Instant enteredAt) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void closeCurrentStatusHistory(long workOrderId, Instant leftAt) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void insertStatusHistory(long workOrderId, String fromStatus, String toStatus,
                                        Long operatorId, Instant enteredAt) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int nextOrderNoSequence(String bizDate) {
            lastBizDate = bizDate;
            return nextSequence;
        }
    }
}
