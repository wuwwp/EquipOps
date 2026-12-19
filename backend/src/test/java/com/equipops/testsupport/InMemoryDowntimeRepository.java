package com.equipops.testsupport;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import com.equipops.downtime.DowntimeRepository;

public class InMemoryDowntimeRepository implements DowntimeRepository {

    private final AtomicLong ids = new AtomicLong(1);
    private final Map<Long, DowntimeRecord> downtimes = new LinkedHashMap<>();
    private final List<LinkRecord> links = new ArrayList<>();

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
                id, downtime.equipmentId(), downtime.startedAt(), downtime.reason(),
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
                current.id(), current.equipmentId(), startedAt, current.reason(),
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

    public synchronized List<DowntimeRecord> downtimes() {
        return List.copyOf(new ArrayList<>(downtimes.values()));
    }

    public synchronized List<LinkRecord> links() {
        return List.copyOf(links);
    }

    public record LinkRecord(long downtimeId, long workOrderId, String relationType, Instant createdAt) {
    }
}
