package com.equipops.testsupport;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import com.equipops.intake.DuplicateAlarmEpisodeException;
import com.equipops.intake.DuplicateSourceEventException;
import com.equipops.intake.IntakeRepository;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

public class InMemoryIntakeRepository implements IntakeRepository, TestTransactionalResource {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private final AtomicLong eventIds = new AtomicLong(1);
    private final AtomicLong sourceIds = new AtomicLong(1);
    private final AtomicLong episodeIds = new AtomicLong(1);
    private final Map<String, StoredEquipmentEvent> eventsBySource = new LinkedHashMap<>();
    private final Map<Long, StoredEquipmentEvent> eventsById = new LinkedHashMap<>();
    private final Map<String, StoredSourceEvent> sourceEventsBySource = new LinkedHashMap<>();
    private final Map<Long, StoredSourceEvent> sourceEventsById = new LinkedHashMap<>();
    private final Map<Long, AlarmEpisodeRecord> episodes = new LinkedHashMap<>();

    public synchronized void clear() {
        eventIds.set(1);
        sourceIds.set(1);
        episodeIds.set(1);
        eventsBySource.clear();
        eventsById.clear();
        sourceEventsBySource.clear();
        sourceEventsById.clear();
        episodes.clear();
    }

    @Override
    public synchronized long insertEquipmentEvent(NewEquipmentEvent event) {
        String key = event.sourceType() + ":" + event.sourceEventId();
        if (eventsBySource.containsKey(key)) {
            throw new DuplicateSourceEventException(new IllegalStateException("duplicate source event"));
        }
        long id = eventIds.getAndIncrement();
        StoredEquipmentEvent stored = new StoredEquipmentEvent(id, event);
        eventsBySource.put(key, stored);
        eventsById.put(id, stored);
        return id;
    }

    @Override
    public synchronized void updateEquipmentEventTimes(long equipmentEventId, Instant occurredAt,
                                                       Instant receivedAt, Instant createdAt) {
        StoredEquipmentEvent stored = eventsById.get(equipmentEventId);
        if (stored == null) {
            throw new IllegalStateException("Equipment event not found: id=" + equipmentEventId);
        }
        NewEquipmentEvent current = stored.event();
        NewEquipmentEvent updated = new NewEquipmentEvent(
                current.equipmentId(), current.sourceType(), current.sourceEventId(),
                current.eventType(), occurredAt, current.payloadJson(), current.payloadHash(),
                receivedAt, createdAt, current.alarmEpisodeId(), current.resultWorkOrderId(),
                current.aggregated());
        StoredEquipmentEvent updatedStored = new StoredEquipmentEvent(stored.id(), updated);
        eventsById.put(equipmentEventId, updatedStored);
        eventsBySource.put(updated.sourceType() + ":" + updated.sourceEventId(), updatedStored);
    }

    @Override
    public synchronized Optional<ExistingEquipmentEvent> findEquipmentEvent(String sourceType, String sourceEventId) {
        StoredEquipmentEvent stored = eventsBySource.get(sourceType + ":" + sourceEventId);
        if (stored == null) {
            return Optional.empty();
        }
        NewEquipmentEvent event = stored.event();
        return Optional.of(new ExistingEquipmentEvent(
                stored.id(), event.payloadHash(), event.alarmEpisodeId(),
                event.resultWorkOrderId(), event.aggregated()));
    }

    @Override
    public synchronized void updateEquipmentEventEpisode(long equipmentEventId, Long alarmEpisodeId,
                                                         Long resultWorkOrderId, boolean aggregated) {
        StoredEquipmentEvent stored = eventsById.get(equipmentEventId);
        if (stored == null) {
            throw new IllegalStateException("Equipment event not found: id=" + equipmentEventId);
        }
        NewEquipmentEvent current = stored.event();
        NewEquipmentEvent updated = new NewEquipmentEvent(
                current.equipmentId(), current.sourceType(), current.sourceEventId(),
                current.eventType(), current.occurredAt(), current.payloadJson(), current.payloadHash(),
                current.receivedAt(), current.createdAt(), alarmEpisodeId,
                resultWorkOrderId, aggregated);
        StoredEquipmentEvent updatedStored = new StoredEquipmentEvent(stored.id(), updated);
        eventsById.put(equipmentEventId, updatedStored);
        eventsBySource.put(updated.sourceType() + ":" + updated.sourceEventId(), updatedStored);
    }

    @Override
    public synchronized long insertAlarmEpisode(long equipmentId, String faultTypeCode, long workOrderId,
                                                Instant startedAt, Instant lastSeenAt,
                                                Instant windowStartedAt, int windowCount,
                                                int occurrenceCount, Instant createdAt, Instant updatedAt) {
        for (AlarmEpisodeRecord episode : episodes.values()) {
            if ("active".equals(episode.status())
                    && episode.equipmentId() == equipmentId
                    && episode.faultTypeCode().equals(faultTypeCode)) {
                throw new DuplicateAlarmEpisodeException(
                        new IllegalStateException("Active alarm episode already exists"));
            }
        }
        long id = episodeIds.getAndIncrement();
        episodes.put(id, new AlarmEpisodeRecord(
                id, equipmentId, faultTypeCode, workOrderId, "active", startedAt, lastSeenAt,
                null, windowStartedAt, windowCount, occurrenceCount, null, createdAt, updatedAt));
        return id;
    }

    @Override
    public synchronized Optional<AlarmEpisodeRecord> lockActiveAlarmEpisode(long equipmentId,
                                                                            String faultTypeCode) {
        return episodes.values().stream()
                .filter(episode -> "active".equals(episode.status())
                        && episode.equipmentId() == equipmentId
                        && episode.faultTypeCode().equals(faultTypeCode))
                .findFirst();
    }

    @Override
    public synchronized Optional<AlarmEpisodeRecord> findAlarmEpisodeById(long episodeId) {
        return Optional.ofNullable(episodes.get(episodeId));
    }

    @Override
    public synchronized int updateAlarmEpisodeProgress(long episodeId, long workOrderId,
                                                       Instant lastSeenAt, Instant windowStartedAt,
                                                       int windowCount, int occurrenceCount,
                                                       Instant updatedAt) {
        AlarmEpisodeRecord current = episodes.get(episodeId);
        if (current == null || !"active".equals(current.status())) {
            return 0;
        }
        episodes.put(episodeId, new AlarmEpisodeRecord(
                current.id(), current.equipmentId(), current.faultTypeCode(), workOrderId,
                current.status(), current.startedAt(), lastSeenAt, current.recoveredAt(),
                windowStartedAt, windowCount, occurrenceCount, current.recoveryEventId(),
                current.createdAt(), updatedAt));
        return 1;
    }

    @Override
    public synchronized int recoverAlarmEpisode(long episodeId, Instant recoveredAt,
                                                String recoveryEventId, Instant updatedAt) {
        AlarmEpisodeRecord current = episodes.get(episodeId);
        if (current == null || !"active".equals(current.status())) {
            return 0;
        }
        episodes.put(episodeId, new AlarmEpisodeRecord(
                current.id(), current.equipmentId(), current.faultTypeCode(), current.workOrderId(),
                "recovered", current.startedAt(), current.lastSeenAt(), recoveredAt,
                current.windowStartedAt(), current.windowCount(), current.occurrenceCount(),
                recoveryEventId, current.createdAt(), updatedAt));
        return 1;
    }

    @Override
    public synchronized long countActiveAlarmEpisodes(long equipmentId) {
        return episodes.values().stream()
                .filter(episode -> "active".equals(episode.status())
                        && episode.equipmentId() == equipmentId)
                .count();
    }

    @Override
    public synchronized long countAlarmEpisodes(String status, Long equipmentId) {
        return filteredEpisodes(status, equipmentId).size();
    }

    @Override
    public synchronized List<AlarmEpisodeRecord> findAlarmEpisodes(String status, Long equipmentId,
                                                                   int page, int size) {
        List<AlarmEpisodeRecord> sorted = filteredEpisodes(status, equipmentId);
        int from = Math.min(sorted.size(), (page - 1) * size);
        int to = Math.min(sorted.size(), from + size);
        return List.copyOf(sorted.subList(from, to));
    }

    private List<AlarmEpisodeRecord> filteredEpisodes(String status, Long equipmentId) {
        return episodes.values().stream()
                .filter(episode -> status == null || status.equals(episode.status()))
                .filter(episode -> equipmentId == null || episode.equipmentId() == equipmentId)
                .sorted(Comparator.comparing(AlarmEpisodeRecord::startedAt,
                                Comparator.nullsLast(Comparator.reverseOrder()))
                        .thenComparing(Comparator.comparingLong(AlarmEpisodeRecord::id).reversed()))
                .toList();
    }

    public synchronized List<AlarmEpisodeRecord> allAlarmEpisodes() {
        return List.copyOf(episodes.values());
    }

    @Override
    public synchronized long insertSourceEvent(NewSourceEvent event) {
        long id = sourceIds.getAndIncrement();
        StoredSourceEvent stored = new StoredSourceEvent(
                id,
                event.workOrderId(),
                event.equipmentEventId(),
                event.sourceType(),
                event.sourceEventId(),
                event.eventType(),
                event.eventTime(),
                event.payloadHash(),
                event.dedupReviewStatus(),
                event.dedupReviewReason(),
                event.createdAt(),
                null,
                null,
                null);
        sourceEventsBySource.put(event.sourceType() + ":" + event.sourceEventId(), stored);
        sourceEventsById.put(id, stored);
        return id;
    }

    @Override
    public synchronized Optional<SourceEventRecord> findSourceEvent(String sourceType, String sourceEventId) {
        StoredSourceEvent stored = sourceEventsBySource.get(sourceType + ":" + sourceEventId);
        return stored == null ? Optional.empty() : Optional.of(stored.toRecord());
    }

    @Override
    public synchronized SourceEventPage findSourceEvents(String dedupReviewStatus, int page, int size) {
        List<StoredSourceEvent> matching = sourceEventsById.values().stream()
                .filter(event -> event.dedupReviewStatus().equals(dedupReviewStatus))
                .sorted(Comparator.comparing(StoredSourceEvent::createdAt).reversed()
                        .thenComparing(Comparator.comparingLong(StoredSourceEvent::id).reversed()))
                .toList();
        long offset = (long) (page - 1) * size;
        int from = (int) Math.min(matching.size(), offset);
        int to = (int) Math.min(matching.size(), offset + size);
        List<SourceEventView> items = matching.subList(from, to).stream()
                .map(this::toView)
                .toList();
        return new SourceEventPage(items, matching.size());
    }

    @Override
    public synchronized List<SourceEventView> findSourceEventsByWorkOrderId(long workOrderId) {
        return sourceEventsById.values().stream()
                .filter(event -> event.workOrderId() == workOrderId)
                .sorted(Comparator.comparingLong(StoredSourceEvent::id))
                .map(this::toView)
                .toList();
    }

    @Override
    public synchronized Optional<SourceEventReviewState> lockSourceEventForReview(long eventRowId) {
        StoredSourceEvent stored = sourceEventsById.get(eventRowId);
        if (stored == null) {
            return Optional.empty();
        }
        return Optional.of(new SourceEventReviewState(
                stored.id(), stored.workOrderId(), stored.dedupReviewStatus()));
    }

    @Override
    public synchronized boolean markSourceEventReviewed(long eventRowId, String dedupReviewStatus, long reviewedBy,
                                                        Instant reviewedAt, String reviewComment) {
        StoredSourceEvent stored = sourceEventsById.get(eventRowId);
        if (stored == null || !"pending".equals(stored.dedupReviewStatus())) {
            return false;
        }
        StoredSourceEvent updated = stored.reviewed(
                dedupReviewStatus, reviewedBy, reviewedAt, reviewComment);
        String key = stored.sourceType() + ":" + stored.sourceEventId();
        sourceEventsBySource.put(key, updated);
        sourceEventsById.put(eventRowId, updated);
        return true;
    }

    public synchronized List<StoredEquipmentEvent> equipmentEvents() {
        return List.copyOf(new ArrayList<>(eventsById.values()));
    }

    public synchronized List<SourceEventRecord> sourceEvents() {
        return sourceEventsById.values().stream().map(StoredSourceEvent::toRecord).toList();
    }

    public synchronized List<Instant> sourceEventCreatedAtTimes() {
        return sourceEventsById.values().stream().map(StoredSourceEvent::createdAt).toList();
    }

    @Override
    public synchronized Object snapshot() {
        return new Snapshot(
                eventIds.get(), sourceIds.get(), episodeIds.get(),
                new LinkedHashMap<>(eventsBySource), new LinkedHashMap<>(eventsById),
                new LinkedHashMap<>(sourceEventsBySource), new LinkedHashMap<>(sourceEventsById),
                new LinkedHashMap<>(episodes));
    }

    @Override
    @SuppressWarnings("unchecked")
    public synchronized void restore(Object snapshotState) {
        Snapshot snapshot = (Snapshot) snapshotState;
        eventIds.set(snapshot.eventIds());
        sourceIds.set(snapshot.sourceIds());
        episodeIds.set(snapshot.episodeIds());
        eventsBySource.clear();
        eventsBySource.putAll(snapshot.eventsBySource());
        eventsById.clear();
        eventsById.putAll(snapshot.eventsById());
        sourceEventsBySource.clear();
        sourceEventsBySource.putAll(snapshot.sourceEventsBySource());
        sourceEventsById.clear();
        sourceEventsById.putAll(snapshot.sourceEventsById());
        episodes.clear();
        episodes.putAll(snapshot.episodes());
    }

    private record Snapshot(
            long eventIds,
            long sourceIds,
            long episodeIds,
            Map<String, StoredEquipmentEvent> eventsBySource,
            Map<Long, StoredEquipmentEvent> eventsById,
            Map<String, StoredSourceEvent> sourceEventsBySource,
            Map<Long, StoredSourceEvent> sourceEventsById,
            Map<Long, AlarmEpisodeRecord> episodes) {
    }

    private SourceEventView toView(StoredSourceEvent event) {
        StoredEquipmentEvent equipmentEvent = eventsById.get(event.equipmentEventId());
        String sourceFaultCode = null;
        String rawFaultText = null;
        if (equipmentEvent != null) {
            try {
                JsonNode payload = MAPPER.readTree(equipmentEvent.event().payloadJson());
                sourceFaultCode = textField(payload, "alarm_code");
                rawFaultText = textField(payload, "raw_fault_text");
                if (rawFaultText == null) {
                    rawFaultText = textField(payload, "description");
                }
            } catch (JacksonException exception) {
                throw new IllegalStateException("Invalid in-memory event payload JSON", exception);
            }
        }
        return new SourceEventView(
                event.id(),
                event.workOrderId(),
                event.sourceType(),
                event.sourceEventId(),
                event.eventType(),
                event.eventTime(),
                sourceFaultCode,
                rawFaultText,
                event.dedupReviewStatus(),
                event.dedupReviewReason(),
                event.reviewedBy(),
                event.reviewedAt(),
                event.reviewComment());
    }

    private static String textField(JsonNode payload, String field) {
        JsonNode value = payload.get(field);
        return value == null || value.isNull() ? null : value.stringValue();
    }

    public record StoredEquipmentEvent(long id, NewEquipmentEvent event) {
    }

    private record StoredSourceEvent(
            long id,
            long workOrderId,
            long equipmentEventId,
            String sourceType,
            String sourceEventId,
            String eventType,
            Instant eventTime,
            String payloadHash,
            String dedupReviewStatus,
            String dedupReviewReason,
            Instant createdAt,
            Long reviewedBy,
            Instant reviewedAt,
            String reviewComment) {

        private SourceEventRecord toRecord() {
            return new SourceEventRecord(
                    id, workOrderId, equipmentEventId, sourceType, sourceEventId, eventType,
                    eventTime, payloadHash, dedupReviewStatus, dedupReviewReason);
        }

        private StoredSourceEvent reviewed(String reviewStatus, long reviewedBy,
                                           Instant reviewedAt, String reviewComment) {
            return new StoredSourceEvent(id, workOrderId, equipmentEventId, sourceType,
                    sourceEventId, eventType, eventTime, payloadHash, reviewStatus,
                    dedupReviewReason, createdAt, reviewedBy, reviewedAt, reviewComment);
        }
    }
}
