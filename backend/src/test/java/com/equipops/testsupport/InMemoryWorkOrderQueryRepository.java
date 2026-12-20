package com.equipops.testsupport;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import com.equipops.catalog.CatalogRepository.FaultTypeDetailRecord;
import com.equipops.catalog.CatalogRepository.EquipmentRecord;
import com.equipops.workorder.WorkOrderRepository.WorkOrderActionState;
import com.equipops.workorder.WorkOrderRepository.WorkOrderLifecycleState;
import com.equipops.workorder.WorkOrderRepository.WorkOrderRecord;
import com.equipops.workorder.query.WorkOrderQueryRepository;

public class InMemoryWorkOrderQueryRepository implements WorkOrderQueryRepository {

    private final InMemoryWorkOrderRepository workOrderRepository;
    private final InMemoryCatalogRepository catalogRepository;
    private final InMemoryInventoryRepository inventoryRepository;

    public InMemoryWorkOrderQueryRepository(InMemoryWorkOrderRepository workOrderRepository,
                                            InMemoryCatalogRepository catalogRepository,
                                            InMemoryInventoryRepository inventoryRepository) {
        this.workOrderRepository = workOrderRepository;
        this.catalogRepository = catalogRepository;
        this.inventoryRepository = inventoryRepository;
    }

    @Override
    public List<WorkOrderRow> findWorkOrders(WorkOrderFilter filter, int page, int size) {
        List<WorkOrderRow> matching = rows().stream()
                .filter(row -> matchesFilter(row, filter))
                .filter(row -> matchesScope(row, filter))
                .sorted(Comparator
                        .comparing(WorkOrderRow::createdAt, Comparator.nullsLast(Comparator.reverseOrder()))
                        .thenComparing(Comparator.comparingLong(WorkOrderRow::id).reversed()))
                .toList();
        long offset = (long) (page - 1) * size;
        if (offset >= matching.size()) {
            return List.of();
        }
        int from = (int) offset;
        int to = Math.min(matching.size(), from + size);
        return List.copyOf(matching.subList(from, to));
    }

    @Override
    public long countWorkOrders(WorkOrderFilter filter) {
        return rows().stream()
                .filter(row -> matchesFilter(row, filter))
                .filter(row -> matchesScope(row, filter))
                .count();
    }

    @Override
    public Optional<WorkOrderRow> findWorkOrderById(long id) {
        return rows().stream()
                .filter(row -> row.id() == id)
                .findFirst();
    }

    @Override
    public boolean hasSparePartLink(long workOrderId) {
        return !inventoryRepository.findReservationsByWorkOrderId(workOrderId).isEmpty()
                || !inventoryRepository.findMovementsByWorkOrderId(workOrderId).isEmpty();
    }

    private boolean matchesFilter(WorkOrderRow row, WorkOrderFilter filter) {
        return (filter.status() == null || filter.status().equals(row.status()))
                && (filter.equipmentId() == null || filter.equipmentId() == row.equipmentId())
                && (filter.assignedTo() == null || Objects.equals(filter.assignedTo(), row.assignedTo()))
                && (filter.faultTypeCode() == null || filter.faultTypeCode().equals(row.faultTypeCode()))
                && (filter.slaClass() == null || filter.slaClass().equals(row.slaClass()));
    }

    private boolean matchesScope(WorkOrderRow row, WorkOrderFilter filter) {
        return switch (filter.role()) {
            case "supervisor" -> true;
            case "operator" -> (filter.actorWorkshop() != null && filter.actorWorkshop().equals(row.workshop()))
                    || Long.valueOf(filter.actorId()).equals(row.reporterId());
            case "technician" -> Long.valueOf(filter.actorId()).equals(row.assignedTo())
                    || Long.valueOf(filter.actorId()).equals(row.reporterId());
            case "storekeeper" -> hasSparePartLink(row.id());
            default -> throw new IllegalArgumentException("Unsupported role: " + filter.role());
        };
    }

    private List<WorkOrderRow> rows() {
        Map<Long, WorkOrderRow> rows = new LinkedHashMap<>();
        for (WorkOrderRecord order : workOrderRepository.allOrders()) {
            Optional<EquipmentRecord> equipment = catalogRepository.findEquipmentById(order.equipmentId());
            Optional<FaultTypeDetailRecord> faultType = catalogRepository.findFaultTypeByCode(order.faultTypeCode());
            if (equipment.isEmpty() || faultType.isEmpty()) {
                continue;
            }
            WorkOrderActionState state = workOrderRepository.findByIdForUpdate(order.id()).orElseThrow();
            WorkOrderLifecycleState lifecycle = workOrderRepository.findLifecycleForUpdate(order.id()).orElseThrow();
            rows.put(order.id(), new WorkOrderRow(
                    order.id(),
                    order.orderNo(),
                    order.equipmentId(),
                    equipment.get().assetCode(),
                    equipment.get().name(),
                    equipment.get().workshop(),
                    order.equipmentType(),
                    order.status(),
                    order.faultTypeCode(),
                    faultType.get().name(),
                    order.priority(),
                    order.title(),
                    order.description(),
                    order.isDowntime(),
                    order.reporterId(),
                    state.assignedTo(),
                    state.assignedBy(),
                    state.assignedAt(),
                    state.acceptedAt(),
                    state.startRepairAt(),
                    lifecycle.submitAcceptanceAt(),
                    lifecycle.firstSubmittedAt(),
                    lifecycle.acceptedAcceptanceAt(),
                    lifecycle.closedAt(),
                    lifecycle.closedBy(),
                    workOrderRepository.cancelReason(order.id()),
                    order.slaClass(),
                    order.createdAt(),
                    state.updatedAt()));
        }
        return new ArrayList<>(rows.values());
    }
}
