package com.equipops.testsupport;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import com.equipops.downtime.DowntimeRepository;
import com.equipops.workorder.WorkOrderRepository.WorkOrderRecord;

public class InMemoryDowntimeRepository implements DowntimeRepository {

    private static final Set<String> INACTIVE_WORK_ORDER_STATUSES =
            Set.of("pending_close", "completed", "cancelled");

    private final AtomicLong ids = new AtomicLong(1);
    private final Map<Long, DowntimeRecord> downtimes = new LinkedHashMap<>();
    private final List<LinkRecord> links = new ArrayList<>();
    private final InMemoryWorkOrderRepository workOrderRepository;
    private final InMemoryCatalogRepository catalogRepository;

    public InMemoryDowntimeRepository() {
        this(null, null);
    }

    public InMemoryDowntimeRepository(InMemoryWorkOrderRepository workOrderRepository,
                                      InMemoryCatalogRepository catalogRepository) {
        this.workOrderRepository = workOrderRepository;
        this.catalogRepository = catalogRepository;
    }

    public synchronized void clear() {
        ids.set(1);
        downtimes.clear();
        links.clear();
    }

    @Override
    public synchronized Optional<DowntimeRecord> findActiveByEquipmentIdForUpdate(long equipmentId) {
        return downtimes.values().stream()
                .filter(downtime -> downtime.equipmentId() == equipmentId && "active".equals(downtime.status()))
                .max(Comparator.comparingLong(DowntimeRecord::id));
    }

    @Override
    public synchronized long create(NewDowntime downtime) {
        long id = ids.getAndIncrement();
        downtimes.put(id, new DowntimeRecord(
                id, downtime.equipmentId(), downtime.startedAt(), null, downtime.reason(),
                downtime.source(), downtime.status()));
        return id;
    }

    @Override
    public synchronized void updateStartedAt(long downtimeId, Instant startedAt) {
        DowntimeRecord current = downtimes.get(downtimeId);
        if (current == null) {
            return;
        }
        downtimes.put(downtimeId, new DowntimeRecord(
                current.id(), current.equipmentId(), startedAt, current.endedAt(), current.reason(),
                current.source(), current.status()));
    }

    @Override
    public synchronized boolean existsLink(long downtimeId, long workOrderId) {
        return links.stream().anyMatch(link -> link.downtimeId() == downtimeId
                && link.workOrderId() == workOrderId);
    }

    @Override
    public synchronized void linkWorkOrder(long downtimeId, long workOrderId, String relationType, Instant createdAt) {
        links.add(new LinkRecord(downtimeId, workOrderId, relationType, createdAt));
    }

    @Override
    public synchronized boolean hasOtherActiveWorkOrder(long downtimeId, long excludedWorkOrderId) {
        if (workOrderRepository == null) {
            return false;
        }
        Set<Long> linkedIds = new java.util.HashSet<>();
        for (LinkRecord link : links) {
            if (link.downtimeId() == downtimeId && link.workOrderId() != excludedWorkOrderId) {
                linkedIds.add(link.workOrderId());
            }
        }
        for (WorkOrderRecord order : workOrderRepository.allOrders()) {
            if (linkedIds.contains(order.id())
                    && !INACTIVE_WORK_ORDER_STATUSES.contains(order.status())) {
                return true;
            }
        }
        return false;
    }

    @Override
    public synchronized Optional<String> findRelationType(long downtimeId, long workOrderId) {
        DowntimeRecord downtime = downtimes.get(downtimeId);
        if (downtime == null || !"active".equals(downtime.status())) {
            return Optional.empty();
        }
        return links.stream()
                .filter(link -> link.downtimeId() == downtimeId && link.workOrderId() == workOrderId)
                .map(LinkRecord::relationType)
                .findFirst();
    }

    @Override
    public synchronized List<Long> findActiveLinkedWorkOrderIds(long downtimeId, long excludedWorkOrderId) {
        if (workOrderRepository == null) {
            return List.of();
        }
        Set<Long> linkedIds = new java.util.HashSet<>();
        for (LinkRecord link : links) {
            if (link.downtimeId() == downtimeId && "linked".equals(link.relationType())
                    && link.workOrderId() != excludedWorkOrderId) {
                linkedIds.add(link.workOrderId());
            }
        }
        return workOrderRepository.allOrders().stream()
                .filter(order -> linkedIds.contains(order.id())
                        && !INACTIVE_WORK_ORDER_STATUSES.contains(order.status()))
                .sorted(Comparator.comparing(WorkOrderRecord::createdAt)
                        .thenComparingLong(WorkOrderRecord::id))
                .map(WorkOrderRecord::id)
                .toList();
    }

    @Override
    public synchronized int updateRelationType(long downtimeId, long workOrderId, String relationType) {
        DowntimeRecord downtime = downtimes.get(downtimeId);
        if (downtime == null || !"active".equals(downtime.status())) {
            return 0;
        }
        for (int index = 0; index < links.size(); index++) {
            LinkRecord link = links.get(index);
            if (link.downtimeId() == downtimeId && link.workOrderId() == workOrderId) {
                links.set(index, new LinkRecord(
                        link.downtimeId(), link.workOrderId(), relationType, link.createdAt()));
                return 1;
            }
        }
        return 0;
    }

    @Override
    public synchronized int endActiveDowntime(long downtimeId, Instant endedAt) {
        DowntimeRecord current = downtimes.get(downtimeId);
        if (current == null || !"active".equals(current.status())) {
            return 0;
        }
        downtimes.put(downtimeId, new DowntimeRecord(
                current.id(), current.equipmentId(), current.startedAt(), endedAt, current.reason(),
                current.source(), "ended"));
        if (catalogRepository != null) {
            catalogRepository.endActiveDowntime(current.equipmentId());
        }
        return 1;
    }

    public synchronized List<DowntimeRecord> downtimes() {
        return List.copyOf(new ArrayList<>(downtimes.values()));
    }

    public synchronized List<LinkRecord> links() {
        return List.copyOf(links);
    }

    public record LinkRecord(long downtimeId, long workOrderId, String relationType, Instant createdAt) {
    }
}
