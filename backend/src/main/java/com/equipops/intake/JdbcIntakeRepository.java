package com.equipops.intake;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Optional;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

@Repository
public class JdbcIntakeRepository implements IntakeRepository {

    private static final String INSERT_EQUIPMENT_EVENT = "insert into equipment_event "
            + "(equipment_id, source_type, source_event_id, event_type, occurred_at, payload, payload_hash, "
            + "received_at, created_at) values (?, ?, ?, ?, ?, ?, ?, ?, ?)";
    private static final String SELECT_EQUIPMENT_EVENT = "select id, payload_hash from equipment_event "
            + "where source_type = ? and source_event_id = ?";
    private static final String INSERT_SOURCE_EVENT = "insert into work_order_source_event "
            + "(work_order_id, equipment_event_id, source_type, source_event_id, event_type, event_time, "
            + "payload_hash, dedup_review_status, dedup_review_reason, created_at) "
            + "values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
    private static final String SELECT_SOURCE_EVENT = "select id, work_order_id, equipment_event_id, source_type, "
            + "source_event_id, event_type, event_time, payload_hash, dedup_review_status, dedup_review_reason "
            + "from work_order_source_event where source_type = ? and source_event_id = ?";

    private final JdbcTemplate jdbcTemplate;

    public JdbcIntakeRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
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

    private static LocalDateTime toLocalDateTime(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static Instant toInstant(LocalDateTime value) {
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
    }
}
