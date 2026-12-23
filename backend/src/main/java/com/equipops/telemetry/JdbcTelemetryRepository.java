package com.equipops.telemetry;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class JdbcTelemetryRepository implements TelemetryRepository {

    private static final String COLUMNS =
            "id, equipment_id, source_event_id, occurred_at, received_at, payload";
    private static final String SELECT_LATEST = "select " + COLUMNS + " from equipment_event "
            + "where equipment_id = ? and source_type = 'telemetry' and event_type = 'telemetry' "
            + "order by occurred_at desc, id desc limit 1";
    private static final String SELECT_RECENT = "select " + COLUMNS + " from equipment_event "
            + "where equipment_id = ? and source_type = 'telemetry' and event_type = 'telemetry' "
            + "order by occurred_at desc, id desc limit ?";

    private final JdbcTemplate jdbcTemplate;

    public JdbcTelemetryRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public Optional<TelemetryEventRecord> findLatestByEquipment(long equipmentId) {
        return jdbcTemplate.query(SELECT_LATEST, this::map, equipmentId).stream().findFirst();
    }

    @Override
    public List<TelemetryEventRecord> findRecentByEquipment(long equipmentId, int limit) {
        return jdbcTemplate.query(SELECT_RECENT, this::map, equipmentId, limit);
    }

    private TelemetryEventRecord map(java.sql.ResultSet resultSet, int rowNumber) throws java.sql.SQLException {
        return new TelemetryEventRecord(
                resultSet.getLong("id"),
                resultSet.getLong("equipment_id"),
                resultSet.getString("source_event_id"),
                toInstant(resultSet.getObject("occurred_at", LocalDateTime.class)),
                toInstant(resultSet.getObject("received_at", LocalDateTime.class)),
                resultSet.getString("payload"));
    }

    private static Instant toInstant(LocalDateTime value) {
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
    }
}