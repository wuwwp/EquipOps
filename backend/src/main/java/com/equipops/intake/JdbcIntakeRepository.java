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
            + "(equipment_id, source_type, source_event_id, event_type, occurred_at, payload, payload_hash, "
            + "received_at, created_at) values (?, ?, ?, ?, ?, ?, ?, ?, ?)";
    private static final String UPDATE_EQUIPMENT_EVENT_TIMES = "update equipment_event "
            + "set occurred_at = ?, received_at = ?, created_at = ? where id = ?";
    private static final String SELECT_EQUIPMENT_EVENT = "select id, payload_hash from equipment_event "
            + "where source_type = ? and source_event_id = ?";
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
                statement.setString(2, event.sourceType());
                statement.setString(3, event.sourceEventId());
                statement.setString(4, event.eventType());
                statement.setObject(5, toLocalDateTime(event.occurredAt()));
                statement.setString(6, event.payloadJson());
                statement.setString(7, event.payloadHash());
                statement.setObject(8, toLocalDateTime(event.receivedAt()));
                statement.setObject(9, toLocalDateTime(event.createdAt()));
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
                        resultSet.getString("payload_hash")), sourceType, sourceEventId)
                .stream().findFirst();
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
