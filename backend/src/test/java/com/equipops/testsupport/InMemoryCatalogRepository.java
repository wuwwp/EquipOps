package com.equipops.testsupport;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import com.equipops.catalog.CatalogRepository;

public class InMemoryCatalogRepository implements CatalogRepository {

    private final Map<Long, EquipmentRecord> equipmentById = new HashMap<>();
    private final Map<String, TokenState> tokens = new HashMap<>();
    private final Map<Long, ActiveDowntimeRecord> activeDowntimes = new HashMap<>();
    private final Map<Long, Set<Long>> activeDowntimeWorkOrderLinks = new HashMap<>();
    private final Map<Long, List<OpenWorkOrderRecord>> openWorkOrders = new HashMap<>();
    private final List<FaultTypeState> faultTypes = new ArrayList<>();

    public synchronized void clear() {
        equipmentById.clear();
        tokens.clear();
        activeDowntimes.clear();
        activeDowntimeWorkOrderLinks.clear();
        openWorkOrders.clear();
        faultTypes.clear();
    }

    public synchronized void linkActiveDowntimeWorkOrder(long equipmentId, long workOrderId) {
        activeDowntimeWorkOrderLinks.computeIfAbsent(equipmentId, ignored -> new HashSet<>()).add(workOrderId);
    }

    public synchronized void addEquipment(EquipmentRecord equipment) {
        equipmentById.put(equipment.id(), equipment);
    }

    public synchronized void addQrToken(String token, long equipmentId, boolean active) {
        tokens.put(token, new TokenState(equipmentId, active));
    }

    public synchronized void revokeToken(String token) {
        TokenState existing = tokens.get(token);
        if (existing != null) {
            tokens.put(token, new TokenState(existing.equipmentId(), false));
        }
    }

    public synchronized void addActiveDowntime(long equipmentId, ActiveDowntimeRecord downtime) {
        activeDowntimes.put(equipmentId, downtime);
    }

    public synchronized void endActiveDowntime(long equipmentId) {
        activeDowntimes.remove(equipmentId);
    }

    public synchronized void addOpenWorkOrder(long equipmentId, OpenWorkOrderRecord workOrder) {
        openWorkOrders.computeIfAbsent(equipmentId, ignored -> new ArrayList<>()).add(workOrder);
    }

    public synchronized void addFaultType(FaultTypeRecord faultType, boolean active) {
        faultTypes.add(new FaultTypeState(
                new FaultTypeDetailRecord(
                        faultType.code(), faultType.name(), faultType.defaultPriority(),
                        faultType.equipmentType(), List.of()),
                active));
    }

    public synchronized void addFaultType(FaultTypeDetailRecord faultType, boolean active) {
        faultTypes.add(new FaultTypeState(faultType, active));
    }

    @Override
    public synchronized Optional<EquipmentRecord> findEquipmentByActiveQrToken(String token) {
        TokenState state = tokens.get(token);
        if (state == null || !state.active()) {
            return Optional.empty();
        }
        return Optional.ofNullable(equipmentById.get(state.equipmentId()));
    }

    @Override
    public synchronized List<EquipmentRecord> findEquipment(int page, int size) {
        List<EquipmentRecord> sorted = equipmentById.values().stream()
                .sorted(Comparator
                        .comparing(EquipmentRecord::createdAt, Comparator.nullsLast(Comparator.reverseOrder()))
                        .thenComparing(EquipmentRecord::id, Comparator.reverseOrder()))
                .toList();
        int from = Math.min(sorted.size(), (page - 1) * size);
        int to = Math.min(sorted.size(), from + size);
        return List.copyOf(sorted.subList(from, to));
    }

    @Override
    public synchronized long countEquipment() {
        return equipmentById.size();
    }

    @Override
    public synchronized Optional<EquipmentRecord> findEquipmentById(long id) {
        return Optional.ofNullable(equipmentById.get(id));
    }

    @Override
    public synchronized Optional<EquipmentRecord> lockEquipmentById(long id) {
        return Optional.ofNullable(equipmentById.get(id));
    }

    @Override
    public synchronized Optional<EquipmentRecord> lockEquipmentByAssetCode(String assetCode) {
        return equipmentById.values().stream()
                .filter(equipment -> equipment.assetCode().equals(assetCode))
                .findFirst();
    }

    @Override
    public synchronized Optional<FaultTypeDetailRecord> findActiveFaultTypeByCode(String code) {
        return faultTypes.stream()
                .filter(FaultTypeState::active)
                .map(FaultTypeState::faultType)
                .filter(faultType -> faultType.code().equals(code))
                .findFirst();
    }

    public synchronized Optional<FaultTypeDetailRecord> findFaultTypeByCode(String code) {
        return faultTypes.stream()
                .map(FaultTypeState::faultType)
                .filter(faultType -> faultType.code().equals(code))
                .findFirst();
    }

    @Override
    public synchronized List<FaultTypeDetailRecord> findActiveFaultTypeDetails() {
        return faultTypes.stream()
                .filter(FaultTypeState::active)
                .map(FaultTypeState::faultType)
                .sorted(Comparator.comparing(FaultTypeDetailRecord::code))
                .toList();
    }

    @Override
    public synchronized void updateEquipmentStatus(long equipmentId, String status, Instant updatedAt) {
        EquipmentRecord current = equipmentById.get(equipmentId);
        if (current == null) {
            return;
        }
        equipmentById.put(equipmentId, new EquipmentRecord(
                current.id(), current.assetCode(), current.name(), current.equipmentType(),
                current.workshop(), current.location(), current.criticality(), status,
                current.commissionedOn(), current.createdAt(), updatedAt));
    }

    @Override
    public synchronized Optional<ActiveDowntimeRecord> findActiveDowntime(long equipmentId) {
        return Optional.ofNullable(activeDowntimes.get(equipmentId));
    }

    @Override
    public synchronized boolean hasActiveDowntimeLinkedToWorkOrder(long equipmentId, long workOrderId) {
        return activeDowntimes.containsKey(equipmentId)
                && activeDowntimeWorkOrderLinks.getOrDefault(equipmentId, Set.of()).contains(workOrderId);
    }

    @Override
    public synchronized List<OpenWorkOrderRecord> findOpenWorkOrders(long equipmentId) {
        return List.copyOf(openWorkOrders.getOrDefault(equipmentId, List.of()));
    }

    @Override
    public synchronized List<FaultTypeRecord> findActiveFaultTypes() {
        return faultTypes.stream()
                .filter(FaultTypeState::active)
                .map(FaultTypeState::faultType)
                .sorted(Comparator.comparing(FaultTypeDetailRecord::code))
                .map(faultType -> new FaultTypeRecord(
                        faultType.code(), faultType.name(), faultType.defaultPriority(), faultType.equipmentType()))
                .toList();
    }

    private record TokenState(long equipmentId, boolean active) {
    }

    private record FaultTypeState(FaultTypeDetailRecord faultType, boolean active) {
    }
}
