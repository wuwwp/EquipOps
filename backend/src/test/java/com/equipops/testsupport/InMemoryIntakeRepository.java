package com.equipops.testsupport;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import com.equipops.intake.DuplicateSourceEventException;
import com.equipops.intake.IntakeRepository;

public class InMemoryIntakeRepository implements IntakeRepository {

    private final AtomicLong eventIds = new AtomicLong(1);
    private final AtomicLong sourceIds = new AtomicLong(1);
    private final Map<String, StoredEquipmentEvent> eventsBySource = new LinkedHashMap<>();
    private final Map<String, SourceEventRecord> sourceEventsBySource = new LinkedHashMap<>();

    public synchronized void clear() {
        eventIds.set(1);
        sourceIds.set(1);
        eventsBySource.clear();
        sourceEventsBySource.clear();
    }

    @Override
    public synchronized long insertEquipmentEvent(NewEquipmentEvent event) {
        String key = event.sourceType() + ":" + event.sourceEventId();
        if (eventsBySource.containsKey(key)) {
            throw new DuplicateSourceEventException(new IllegalStateException("duplicate source event"));
        }
        long id = eventIds.getAndIncrement();
        eventsBySource.put(key, new StoredEquipmentEvent(id, event));
        return id;
    }

    @Override
    public synchronized Optional<ExistingEquipmentEvent> findEquipmentEvent(String sourceType, String sourceEventId) {
        StoredEquipmentEvent stored = eventsBySource.get(sourceType + ":" + sourceEventId);
        if (stored == null) {
            return Optional.empty();
        }
        return Optional.of(new ExistingEquipmentEvent(stored.id(), stored.event().payloadHash()));
    }

    @Override
    public synchronized long insertSourceEvent(NewSourceEvent event) {
        long id = sourceIds.getAndIncrement();
        SourceEventRecord record = new SourceEventRecord(
                id,
                event.workOrderId(),
                event.equipmentEventId(),
                event.sourceType(),
                event.sourceEventId(),
                event.eventType(),
                event.eventTime(),
                event.payloadHash(),
                event.dedupReviewStatus(),
                event.dedupReviewReason());
        sourceEventsBySource.put(event.sourceType() + ":" + event.sourceEventId(), record);
        return id;
    }

    @Override
    public synchronized Optional<SourceEventRecord> findSourceEvent(String sourceType, String sourceEventId) {
        return Optional.ofNullable(sourceEventsBySource.get(sourceType + ":" + sourceEventId));
    }

    public synchronized List<StoredEquipmentEvent> equipmentEvents() {
        return List.copyOf(new ArrayList<>(eventsBySource.values()));
    }

    public synchronized List<SourceEventRecord> sourceEvents() {
        return List.copyOf(new ArrayList<>(sourceEventsBySource.values()));
    }

    public record StoredEquipmentEvent(long id, NewEquipmentEvent event) {
    }
}
