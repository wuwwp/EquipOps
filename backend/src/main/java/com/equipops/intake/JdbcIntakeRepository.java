package com.equipops.intake;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Repository
public class JdbcIntakeRepository implements IntakeRepository {

    private static final String INSERT_EQUIPMENT_EVENT = "insert into equipment_event "
            + "(equipment_id, alarm_episode_id, result_work_order_id, source_type, source_event_id, "
            + "event_type, aggregated, occurred_at, payload, payload_hash, received_at, created_at) "
            + "values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
    private static final String UPDATE_EQUIPMENT_EVENT_TIMES = "update equipment_event "
            + "set occurred_at = ?, received_at = ?, created_at = ? where id = ?";
    private static final String UPDATE_EQUIPMENT_EVENT_EPISODE = "update equipment_event "
            + "set alarm_episode_id = ?, result_work_order_id = ?, aggregated = ? where id = ?";
    private static final String SELECT_EQUIPMENT_EVENT = "select id, payload_hash, alarm_episode_id, "
            + "result_work_order_id, aggregated from equipment_event "
            + "where source_type = ? and source_event_id = ?";
    private static final String EPISODE_COLUMNS = "id, equipment_id, fault_type_code, work_order_id, status, "
            + "started_at, last_seen_at, recovered_at, window_started_at, window_count, occurrence_count, "
            + "recovery_event_id, created_at, updated_at";
    private static final String INSERT_ALARM_EPISODE = "insert into alarm_episode "
            + "(equipment_id, fault_type_code, work_order_id, status, started_at, last_seen_at, "
            + "window_started_at, window_count, occurrence_count, created_at, updated_at) "
            + "values (?, ?, ?, 'active', ?, ?, ?, ?, ?, ?, ?)";
    private static final String SELECT_ACTIVE_EPISODE_FOR_UPDATE = "select " + EPISODE_COLUMNS
            + " from alarm_episode where equipment_id = ? and fault_type_code = ? and status = 'active' "
            + "for update";
    private static final String SELECT_EPISODE_BY_ID = "select " + EPISODE_COLUMNS
            + " from alarm_episode where id = ?";
    private static final String UPDATE_ALARM_EPISODE_PROGRESS = "update alarm_episode "
            + "set work_order_id = ?, last_seen_at = ?, window_started_at = ?, window_count = ?, "
            + "occurrence_count = ?, updated_at = ? where id = ? and status = 'active'";
    private static final String RECOVER_ALARM_EPISODE = "update alarm_episode "
            + "set status = 'recovered', recovered_at = ?, recovery_event_id = ?, updated_at = ? "
            + "where id = ? and status = 'active'";
    private static final String EPISODE_FILTER = " from alarm_episode "
            + "where (status = coalesce(?, status)) and (equipment_id = coalesce(?, equipment_id))";
    private static final String COUNT_ALARM_EPISODES = "select count(*)" + EPISODE_FILTER;
    private static final String SELECT_ALARM_EPISODES = "select " + EPISODE_COLUMNS + EPISODE_FILTER
            + " order by started_at desc, id desc limit ? offset ?";
    private static final String INSERT_SOURCE_EVENT = "insert into work_order_source_event "
            + "(work_order_id, equipment_event_id, source_type, source_event_id, event_type, event_time, "
            + "payload_hash, dedup_review_status, dedup_review_reason, created_at) "
            + "values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
    private static final String SELECT_SOURCE_EVENT = "select id, work_order_id, equipment_event_id, source_type, "
            + "source_event_id, event_type, event_time, payload_hash, dedup_review_status, dedup_review_reason "
            + "from work_order_source_event where source_type = ? and source_event_id = ?";
    private static final String COUNT_SOURCE_EVENTS = "select count(*) from work_order_source_event "
            + "where dedup_review_status = ?";
    private static final String SELECT_SOURCE_EVENT_PAGE = "select wose.id, wose.work_order_id, wose.source_type, "
            + "wose.source_event_id, wose.event_type, wose.event_time, wose.dedup_review_status, "
            + "wose.dedup_review_reason, wose.reviewed_by, wose.reviewed_at, wose.review_comment, ee.payload "
            + "from work_order_source_event wose "
            + "join equipment_event ee on ee.id = wose.equipment_event_id "
            + "where wose.dedup_review_status = ? "
            + "order by wose.created_at desc, wose.id desc limit ? offset ?";
    private static final String SELECT_SOURCE_EVENTS_BY_WORK_ORDER = "select wose.id, wose.work_order_id, "
            + "wose.source_type, wose.source_event_id, wose.event_type, wose.event_time, "
            + "wose.dedup_review_status, wose.dedup_review_reason, wose.reviewed_by, wose.reviewed_at, "
            + "wose.review_comment, ee.payload "
            + "from work_order_source_event wose "
            + "join equipment_event ee on ee.id = wose.equipment_event_id "
            + "where wose.work_order_id = ? order by wose.id asc";
    private static final String LOCK_SOURCE_EVENT_FOR_REVIEW = "select id, work_order_id, dedup_review_status "
            + "from work_order_source_event where id = ? for update";
    private static final String MARK_SOURCE_EVENT_REVIEWED = "update work_order_source_event "
            + "set dedup_review_status = ?, reviewed_by = ?, reviewed_at = ?, review_comment = ? "
            + "where id = ? and dedup_review_status = 'pending'";

    private final JdbcTemplate jdbcTemplate;
    private final JsonMapper jsonMapper;

    public JdbcIntakeRepository(JdbcTemplate jdbcTemplate, JsonMapper jsonMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.jsonMapper = jsonMapper;
    }

    @Override
    public long insertEquipmentEvent(NewEquipmentEvent event) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        try {
            jdbcTemplate.update(connection -> {
                PreparedStatement statement = connection.prepareStatement(
                        INSERT_EQUIPMENT_EVENT, Statement.RETURN_GENERATED_KEYS);
                statement.setLong(1, event.equipmentId());
                setNullableLong(statement, 2, event.alarmEpisodeId());
                setNullableLong(statement, 3, event.resultWorkOrderId());
                statement.setString(4, event.sourceType());
                statement.setString(5, event.sourceEventId());
                statement.setString(6, event.eventType());
                statement.setInt(7, event.aggregated() ? 1 : 0);
                statement.setObject(8, toLocalDateTime(event.occurredAt()));
                statement.setString(9, event.payloadJson());
                statement.setString(10, event.payloadHash());
                statement.setObject(11, toLocalDateTime(event.receivedAt()));
                statement.setObject(12, toLocalDateTime(event.createdAt()));
                return statement;
            }, keyHolder);
        } catch (DuplicateKeyException exception) {
            throw new DuplicateSourceEventException(exception);
        }
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("Failed to obtain equipment event id");
        }
        return key.longValue();
    }

    @Override
    public void updateEquipmentEventTimes(long equipmentEventId, Instant occurredAt,
                                          Instant receivedAt, Instant createdAt) {
        int updated = jdbcTemplate.update(UPDATE_EQUIPMENT_EVENT_TIMES, statement -> {
            statement.setObject(1, toLocalDateTime(occurredAt));
            statement.setObject(2, toLocalDateTime(receivedAt));
            statement.setObject(3, toLocalDateTime(createdAt));
            statement.setLong(4, equipmentEventId);
        });
        if (updated != 1) {
            throw new IllegalStateException("Failed to update equipment event times: id="
                    + equipmentEventId + ", updated=" + updated);
        }
    }

    @Override
    public Optional<ExistingEquipmentEvent> findEquipmentEvent(String sourceType, String sourceEventId) {
        return jdbcTemplate.query(SELECT_EQUIPMENT_EVENT, (resultSet, rowNumber) ->
                new ExistingEquipmentEvent(
                        resultSet.getLong("id"),
                        resultSet.getString("payload_hash"),
                        resultSet.getObject("alarm_episode_id", Long.class),
                        resultSet.getObject("result_work_order_id", Long.class),
                        resultSet.getBoolean("aggregated")), sourceType, sourceEventId)
                .stream().findFirst();
    }

    @Override
    public void updateEquipmentEventEpisode(long equipmentEventId, Long alarmEpisodeId,
                                            Long resultWorkOrderId, boolean aggregated) {
        int updated = jdbcTemplate.update(UPDATE_EQUIPMENT_EVENT_EPISODE, statement -> {
            setNullableLong(statement, 1, alarmEpisodeId);
            setNullableLong(statement, 2, resultWorkOrderId);
            statement.setInt(3, aggregated ? 1 : 0);
            statement.setLong(4, equipmentEventId);
        });
        if (updated != 1) {
            throw new IllegalStateException("Failed to update equipment event episode: id="
                    + equipmentEventId + ", updated=" + updated);
        }
    }

    @Override
    public long insertAlarmEpisode(long equipmentId, String faultTypeCode, long workOrderId,
                                   Instant startedAt, Instant lastSeenAt, Instant windowStartedAt,
                                   int windowCount, int occurrenceCount,
                                   Instant createdAt, Instant updatedAt) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        try {
            jdbcTemplate.update(connection -> {
                PreparedStatement statement = connection.prepareStatement(
                        INSERT_ALARM_EPISODE, Statement.RETURN_GENERATED_KEYS);
                statement.setLong(1, equipmentId);
                statement.setString(2, faultTypeCode);
                statement.setLong(3, workOrderId);
                statement.setObject(4, toLocalDateTime(startedAt));
                statement.setObject(5, toLocalDateTime(lastSeenAt));
                statement.setObject(6, toLocalDateTime(windowStartedAt));
                statement.setInt(7, windowCount);
                statement.setInt(8, occurrenceCount);
                statement.setObject(9, toLocalDateTime(createdAt));
                statement.setObject(10, toLocalDateTime(updatedAt));
                return statement;
            }, keyHolder);
        } catch (DuplicateKeyException exception) {
            throw new DuplicateAlarmEpisodeException(exception);
        }
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("Failed to obtain alarm episode id");
        }
        return key.longValue();
    }

    @Override
    public Optional<AlarmEpisodeRecord> lockActiveAlarmEpisode(long equipmentId, String faultTypeCode) {
        return jdbcTemplate.query(SELECT_ACTIVE_EPISODE_FOR_UPDATE, this::mapAlarmEpisode,
                        equipmentId, faultTypeCode)
                .stream().findFirst();
    }

    @Override
    public Optional<AlarmEpisodeRecord> findAlarmEpisodeById(long episodeId) {
        return jdbcTemplate.query(SELECT_EPISODE_BY_ID, this::mapAlarmEpisode, episodeId)
                .stream().findFirst();
    }

    @Override
    public int updateAlarmEpisodeProgress(long episodeId, long workOrderId, Instant lastSeenAt,
                                          Instant windowStartedAt, int windowCount,
                                          int occurrenceCount, Instant updatedAt) {
        return jdbcTemplate.update(UPDATE_ALARM_EPISODE_PROGRESS,
                workOrderId, toLocalDateTime(lastSeenAt), toLocalDateTime(windowStartedAt),
                windowCount, occurrenceCount, toLocalDateTime(updatedAt), episodeId);
    }

    @Override
    public int recoverAlarmEpisode(long episodeId, Instant recoveredAt, String recoveryEventId,
                                   Instant updatedAt) {
        return jdbcTemplate.update(RECOVER_ALARM_EPISODE,
                toLocalDateTime(recoveredAt), recoveryEventId, toLocalDateTime(updatedAt), episodeId);
    }

    @Override
    public long countActiveAlarmEpisodes(long equipmentId) {
        Long count = jdbcTemplate.queryForObject(
                "select count(*) from alarm_episode where equipment_id = ? and status = 'active'",
                Long.class, equipmentId);
        return count == null ? 0L : count;
    }

    @Override
    public long countAlarmEpisodes(String status, Long equipmentId) {
        Long count = jdbcTemplate.queryForObject(COUNT_ALARM_EPISODES, (resultSet, rowNumber) -> {
            long value = resultSet.getLong(1);
            return resultSet.wasNull() ? 0L : value;
        }, status, equipmentId);
        return count == null ? 0L : count;
    }

    @Override
    public List<AlarmEpisodeRecord> findAlarmEpisodes(String status, Long equipmentId, int page, int size) {
        long offset = (long) (page - 1) * size;
        return jdbcTemplate.query(SELECT_ALARM_EPISODES, this::mapAlarmEpisode,
                status, equipmentId, size, offset);
    }

    private AlarmEpisodeRecord mapAlarmEpisode(java.sql.ResultSet resultSet, int rowNumber)
            throws java.sql.SQLException {
        return new AlarmEpisodeRecord(
                resultSet.getLong("id"),
                resultSet.getLong("equipment_id"),
                resultSet.getString("fault_type_code"),
                resultSet.getLong("work_order_id"),
                resultSet.getString("status"),
                toInstant(resultSet.getObject("started_at", LocalDateTime.class)),
                toInstant(resultSet.getObject("last_seen_at", LocalDateTime.class)),
                toInstant(resultSet.getObject("recovered_at", LocalDateTime.class)),
                toInstant(resultSet.getObject("window_started_at", LocalDateTime.class)),
                resultSet.getInt("window_count"),
                resultSet.getInt("occurrence_count"),
                resultSet.getString("recovery_event_id"),
                toInstant(resultSet.getObject("created_at", LocalDateTime.class)),
                toInstant(resultSet.getObject("updated_at", LocalDateTime.class)));
    }

    private static void setNullableLong(PreparedStatement statement, int index, Long value)
            throws java.sql.SQLException {
        if (value == null) {
            statement.setNull(index, Types.BIGINT);
        } else {
            statement.setLong(index, value);
        }
    }

    @Override
    public long insertSourceEvent(NewSourceEvent event) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    INSERT_SOURCE_EVENT, Statement.RETURN_GENERATED_KEYS);
            statement.setLong(1, event.workOrderId());
            statement.setLong(2, event.equipmentEventId());
            statement.setString(3, event.sourceType());
            statement.setString(4, event.sourceEventId());
            statement.setString(5, event.eventType());
            statement.setObject(6, toLocalDateTime(event.eventTime()));
            statement.setString(7, event.payloadHash());
            statement.setString(8, event.dedupReviewStatus());
            if (event.dedupReviewReason() == null) {
                statement.setNull(9, Types.VARCHAR);
            } else {
                statement.setString(9, event.dedupReviewReason());
            }
            statement.setObject(10, toLocalDateTime(event.createdAt()));
            return statement;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("Failed to obtain work order source event id");
        }
        return key.longValue();
    }

    @Override
    public Optional<SourceEventRecord> findSourceEvent(String sourceType, String sourceEventId) {
        return jdbcTemplate.query(SELECT_SOURCE_EVENT, (resultSet, rowNumber) ->
                new SourceEventRecord(
                        resultSet.getLong("id"),
                        resultSet.getLong("work_order_id"),
                        resultSet.getLong("equipment_event_id"),
                        resultSet.getString("source_type"),
                        resultSet.getString("source_event_id"),
                        resultSet.getString("event_type"),
                        toInstant(resultSet.getObject("event_time", LocalDateTime.class)),
                        resultSet.getString("payload_hash"),
                        resultSet.getString("dedup_review_status"),
                        resultSet.getString("dedup_review_reason")), sourceType, sourceEventId)
                .stream().findFirst();
    }

    @Override
    public SourceEventPage findSourceEvents(String dedupReviewStatus, int page, int size) {
        Long total = jdbcTemplate.queryForObject(
                COUNT_SOURCE_EVENTS, Long.class, dedupReviewStatus);
        long offset = (long) (page - 1) * size;
        List<SourceEventView> items = jdbcTemplate.query(SELECT_SOURCE_EVENT_PAGE,
                this::mapSourceEventView, dedupReviewStatus, size, offset);
        return new SourceEventPage(items, total == null ? 0L : total);
    }

    @Override
    public List<SourceEventView> findSourceEventsByWorkOrderId(long workOrderId) {
        return jdbcTemplate.query(SELECT_SOURCE_EVENTS_BY_WORK_ORDER,
                this::mapSourceEventView, workOrderId);
    }

    @Override
    public Optional<SourceEventReviewState> lockSourceEventForReview(long eventRowId) {
        return jdbcTemplate.query(LOCK_SOURCE_EVENT_FOR_REVIEW, (resultSet, rowNumber) ->
                new SourceEventReviewState(
                        resultSet.getLong("id"),
                        resultSet.getLong("work_order_id"),
                        resultSet.getString("dedup_review_status")), eventRowId)
                .stream().findFirst();
    }

    @Override
    public boolean markSourceEventReviewed(long eventRowId, String dedupReviewStatus, long reviewedBy,
                                           Instant reviewedAt, String reviewComment) {
        int updated = jdbcTemplate.update(MARK_SOURCE_EVENT_REVIEWED, statement -> {
            statement.setString(1, dedupReviewStatus);
            statement.setLong(2, reviewedBy);
            statement.setObject(3, toLocalDateTime(reviewedAt));
            statement.setString(4, reviewComment);
            statement.setLong(5, eventRowId);
        });
        return updated == 1;
    }

    private SourceEventView mapSourceEventView(java.sql.ResultSet resultSet, int rowNumber)
            throws java.sql.SQLException {
        String payloadJson = resultSet.getString("payload");
        String sourceFaultCode = null;
        String rawFaultText = null;
        if (payloadJson != null) {
            try {
                JsonNode payload = jsonMapper.readTree(payloadJson);
                sourceFaultCode = textField(payload, "alarm_code");
                rawFaultText = textField(payload, "raw_fault_text");
                if (rawFaultText == null) {
                    rawFaultText = textField(payload, "description");
                }
            } catch (JacksonException exception) {
                throw new IllegalStateException("Invalid equipment_event.payload JSON", exception);
            }
        }
        return new SourceEventView(
                resultSet.getLong("id"),
                resultSet.getLong("work_order_id"),
                resultSet.getString("source_type"),
                resultSet.getString("source_event_id"),
                resultSet.getString("event_type"),
                toInstant(resultSet.getObject("event_time", LocalDateTime.class)),
                sourceFaultCode,
                rawFaultText,
                resultSet.getString("dedup_review_status"),
                resultSet.getString("dedup_review_reason"),
                resultSet.getObject("reviewed_by", Long.class),
                toInstant(resultSet.getObject("reviewed_at", LocalDateTime.class)),
                resultSet.getString("review_comment"));
    }

    private static String textField(JsonNode payload, String field) {
        JsonNode value = payload.get(field);
        return value == null || value.isNull() ? null : value.stringValue();
    }

    private static LocalDateTime toLocalDateTime(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static Instant toInstant(LocalDateTime value) {
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
    }
}
