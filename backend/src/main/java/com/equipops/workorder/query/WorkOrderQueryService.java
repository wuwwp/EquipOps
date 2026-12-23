package com.equipops.workorder.query;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import org.springframework.stereotype.Service;

import com.equipops.intake.IntakeRepository;
import com.equipops.intake.IntakeRepository.SourceEventView;
import com.equipops.inventory.InventoryRepository;
import com.equipops.inventory.InventoryRepository.ReservationRecord;
import com.equipops.inventory.InventoryRepository.SparePartRecord;
import com.equipops.inventory.InventoryRepository.StockMovementRecord;
import com.equipops.permit.PermitRepository;
import com.equipops.permit.PermitRepository.PermitRecord;
import com.equipops.repair.RepairRepository;
import com.equipops.repair.RepairRepository.AcceptanceRecordRecord;
import com.equipops.repair.RepairRepository.PausePartRecord;
import com.equipops.repair.RepairRepository.PauseRecord;
import com.equipops.repair.RepairRepository.RepairCycleRecord;
import com.equipops.repair.RepairRepository.RepairRecordRecord;
import com.equipops.shared.web.ApiException;
import com.equipops.workorder.query.WorkOrderQueryRepository.WorkOrderFilter;
import com.equipops.workorder.query.WorkOrderQueryRepository.WorkOrderRow;

/**
 * Read-side work-order queries. Scope checks happen before any child block is
 * loaded; detail blocks are only fetched for roles that receive them.
 */
@Service
public class WorkOrderQueryService {

    private static final Set<String> ROLES = Set.of("operator", "technician", "supervisor", "storekeeper");
    private static final int MAX_PAGE_SIZE = 100;

    private final WorkOrderQueryRepository workOrderQueryRepository;
    private final IntakeRepository intakeRepository;
    private final PermitRepository permitRepository;
    private final RepairRepository repairRepository;
    private final InventoryRepository inventoryRepository;

    public WorkOrderQueryService(WorkOrderQueryRepository workOrderQueryRepository,
                                 IntakeRepository intakeRepository,
                                 PermitRepository permitRepository,
                                 RepairRepository repairRepository,
                                 InventoryRepository inventoryRepository) {
        this.workOrderQueryRepository = workOrderQueryRepository;
        this.intakeRepository = intakeRepository;
        this.permitRepository = permitRepository;
        this.repairRepository = repairRepository;
        this.inventoryRepository = inventoryRepository;
    }

    public WorkOrderPage list(String status, Long equipmentId, Long assignedTo, String faultTypeCode,
                              String slaClass, String role, long actorId, String workshop,
                              int page, int size) {
        if (role == null || !ROLES.contains(role)) {
            throw ApiException.forbidden("无权限执行该操作");
        }
        if (page < 1 || size < 1 || size > MAX_PAGE_SIZE) {
            throw ApiException.badRequest("分页参数不合法");
        }
        WorkOrderFilter filter = new WorkOrderFilter(
                status, equipmentId, assignedTo, faultTypeCode, slaClass, role, actorId, workshop);
        long total = workOrderQueryRepository.countWorkOrders(filter);
        long offset = (long) (page - 1) * size;
        List<WorkOrderRow> items = offset >= total
                ? List.of()
                : workOrderQueryRepository.findWorkOrders(filter, page, size);
        return new WorkOrderPage(items, page, size, total);
    }

    public WorkOrderDetailData detail(long workOrderId, String role, long actorId, String workshop) {
        if (role == null || !ROLES.contains(role)) {
            throw ApiException.forbidden("无权限执行该操作");
        }
        if (workOrderId < 1) {
            throw ApiException.badRequest("工单 ID 不合法");
        }
        WorkOrderRow row = workOrderQueryRepository.findWorkOrderById(workOrderId)
                .orElseThrow(() -> ApiException.notFound("工单不存在"));
        if (!canView(row, role, actorId, workshop)) {
            throw ApiException.notFound("工单不存在");
        }
        List<SourceEventView> sourceEvents = List.of();
        List<PermitRecord> permits = List.of();
        List<RepairCycleDetail> repairCycles = List.of();
        List<AcceptanceRecordRecord> acceptanceRecords = List.of();
        List<ReservationRecord> reservations = List.of();
        PauseDetail pause = null;
        switch (role) {
            case "operator" -> {
                sourceEvents = intakeRepository.findSourceEventsByWorkOrderId(workOrderId);
                permits = permitRepository.findLatestPermit(workOrderId).map(List::of).orElse(List.of());
                acceptanceRecords = repairRepository.findAcceptanceRecordsByWorkOrderId(workOrderId);
                reservations = inventoryRepository.findReservationsByWorkOrderId(workOrderId);
            }
            case "technician", "supervisor" -> {
                sourceEvents = intakeRepository.findSourceEventsByWorkOrderId(workOrderId);
                permits = permitRepository.findAllPermits(workOrderId);
                repairCycles = repairRepository.findCyclesByWorkOrderId(workOrderId).stream()
                        .map(cycle -> new RepairCycleDetail(
                                cycle,
                                repairRepository.findRepairRecordByCycle(cycle.id()).orElse(null)))
                        .toList();
                acceptanceRecords = repairRepository.findAcceptanceRecordsByWorkOrderId(workOrderId);
                reservations = inventoryRepository.findReservationsByWorkOrderId(workOrderId);
                pause = loadPauseDetail(workOrderId);
            }
            case "storekeeper" -> reservations = inventoryRepository.findReservationsByWorkOrderId(workOrderId);
            default -> throw ApiException.forbidden("无权限执行该操作");
        }
        return new WorkOrderDetailData(
                row, sourceEvents, permits, repairCycles, acceptanceRecords, reservations, pause);
    }

    private PauseDetail loadPauseDetail(long workOrderId) {
        Optional<PauseRecord> openPause = repairRepository.findOpenPause(workOrderId);
        if (openPause.isEmpty()) {
            return null;
        }
        PauseRecord pause = openPause.get();
        List<PausePartRecord> pauseParts = repairRepository.findPauseParts(pause.id());
        if (pauseParts.isEmpty()) {
            return new PauseDetail(pause, List.of());
        }
        List<StockMovementRecord> movements = inventoryRepository.findMovementsByWorkOrderId(workOrderId);
        List<PausePartDetail> parts = new ArrayList<>();
        for (PausePartRecord pausePart : pauseParts) {
            SparePartRecord part = inventoryRepository.findSparePartById(pausePart.partId())
                    .orElseThrow(() -> new IllegalStateException(
                            "Pause part disappeared: part_id=" + pausePart.partId()));
            BigDecimal issued = BigDecimal.ZERO.setScale(2, RoundingMode.UNNECESSARY);
            for (StockMovementRecord movement : movements) {
                if (movement.partId() == pausePart.partId()
                        && "issue".equals(movement.type())
                        && movement.id() > pause.issueBaselineMovementId()) {
                    issued = issued.add(movement.quantity());
                }
            }
            issued = issued.setScale(2, RoundingMode.UNNECESSARY);
            parts.add(new PausePartDetail(
                    part.id(), part.partCode(), part.name(), part.unit(),
                    pausePart.requiredQuantity(), issued,
                    issued.compareTo(pausePart.requiredQuantity()) >= 0));
        }
        return new PauseDetail(pause, List.copyOf(parts));
    }

    private boolean canView(WorkOrderRow row, String role, long actorId, String workshop) {
        return switch (role) {
            case "supervisor" -> true;
            case "operator" -> (workshop != null && workshop.equals(row.workshop()))
                    || Long.valueOf(actorId).equals(row.reporterId());
            case "technician" -> Long.valueOf(actorId).equals(row.assignedTo())
                    || Long.valueOf(actorId).equals(row.reporterId());
            case "storekeeper" -> workOrderQueryRepository.hasSparePartLink(row.id());
            default -> false;
        };
    }

    public record WorkOrderPage(List<WorkOrderRow> items, int page, int size, long total) {
    }

    public record RepairCycleDetail(RepairCycleRecord cycle, RepairRecordRecord record) {
    }

    public record PausePartDetail(
            long partId,
            String partCode,
            String partName,
            String unit,
            BigDecimal requiredQuantity,
            BigDecimal issuedQuantity,
            boolean satisfied) {
    }

    public record PauseDetail(PauseRecord pause, List<PausePartDetail> parts) {
    }

    public record WorkOrderDetailData(
            WorkOrderRow row,
            List<SourceEventView> sourceEvents,
            List<PermitRecord> permits,
            List<RepairCycleDetail> repairCycles,
            List<AcceptanceRecordRecord> acceptanceRecords,
            List<ReservationRecord> reservations,
            PauseDetail pause) {
    }
}
