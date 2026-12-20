package com.equipops.repair;

import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

@Repository
public class JdbcRepairRepository implements RepairRepository {

    private static final String SELECT_LATEST_CYCLE = "select id, work_order_id, cycle_no, started_at, ended_at, "
            + "pause_seconds, is_rework, created_at from repair_cycle "
            + "where work_order_id = ? order by cycle_no desc limit 1";
    private static final String INSERT_CYCLE = "insert into repair_cycle "
            + "(work_order_id, cycle_no, started_at, ended_at, pause_seconds, is_rework, created_at) "
            + "values (?, ?, ?, null, 0, ?, ?)";
    private static final String SELECT_RECORD_BY_CYCLE = "select id, work_order_id, repair_cycle_id, cause, "
            + "measures, test_result, labor_hours, submitted_by, submitted_at, created_at, updated_at "
            + "from repair_record where repair_cycle_id = ?";
    private static final String INSERT_RECORD = "insert into repair_record "
            + "(work_order_id, repair_cycle_id, cause, measures, test_result, labor_hours, "
            + "submitted_by, submitted_at, created_at, updated_at) "
            + "values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
    private static final String UPDATE_RECORD = "update repair_record set cause = ?, measures = ?, test_result = ?, "
            + "labor_hours = ?, submitted_by = ?, submitted_at = ?, updated_at = ? where id = ?";

    private final JdbcTemplate jdbcTemplate;

    public JdbcRepairRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public Optional<RepairCycleRecord> findLatestCycle(long workOrderId) {
        return jdbcTemplate.query(SELECT_LATEST_CYCLE, (resultSet, rowNumber) ->
                new RepairCycleRecord(
                        resultSet.getLong("id"),
                        resultSet.getLong("work_order_id"),
                        resultSet.getInt("cycle_no"),
                        toInstant(resultSet.getObject("started_at", LocalDateTime.class)),
                        toInstant(resultSet.getObject("ended_at", LocalDateTime.class)),
                        resultSet.getLong("pause_seconds"),
                        resultSet.getBoolean("is_rework"),
                        toInstant(resultSet.getObject("created_at", LocalDateTime.class))), workOrderId)
                .stream().findFirst();
    }

    @Override
    public long insertCycle(long workOrderId, int cycleNo, Instant startedAt,
                            boolean isRework, Instant createdAt) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    INSERT_CYCLE, Statement.RETURN_GENERATED_KEYS);
            statement.setLong(1, workOrderId);
            statement.setInt(2, cycleNo);
            statement.setObject(3, toLocalDateTime(startedAt));
            statement.setInt(4, isRework ? 1 : 0);
            statement.setObject(5, toLocalDateTime(createdAt));
            return statement;
        }, keyHolder);
        return requireKey(keyHolder, "repair cycle");
    }

    @Override
    public Optional<RepairRecordRecord> findRepairRecordByCycle(long repairCycleId) {
        return jdbcTemplate.query(SELECT_RECORD_BY_CYCLE, (resultSet, rowNumber) ->
                new RepairRecordRecord(
                        resultSet.getLong("id"),
                        resultSet.getLong("work_order_id"),
                        resultSet.getLong("repair_cycle_id"),
                        resultSet.getString("cause"),
                        resultSet.getString("measures"),
                        resultSet.getString("test_result"),
                        resultSet.getBigDecimal("labor_hours"),
                        resultSet.getLong("submitted_by"),
                        toInstant(resultSet.getObject("submitted_at", LocalDateTime.class)),
                        toInstant(resultSet.getObject("created_at", LocalDateTime.class)),
                        toInstant(resultSet.getObject("updated_at", LocalDateTime.class))), repairCycleId)
                .stream().findFirst();
    }

    @Override
    public long insertRepairRecord(long workOrderId, long repairCycleId, String cause, String measures,
                                   String testResult, BigDecimal laborHours, long submittedBy,
                                   Instant submittedAt, Instant createdAt, Instant updatedAt) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    INSERT_RECORD, Statement.RETURN_GENERATED_KEYS);
            statement.setLong(1, workOrderId);
            statement.setLong(2, repairCycleId);
            statement.setString(3, cause);
            statement.setString(4, measures);
            statement.setString(5, testResult);
            statement.setBigDecimal(6, laborHours);
            statement.setLong(7, submittedBy);
            statement.setObject(8, toLocalDateTime(submittedAt));
            statement.setObject(9, toLocalDateTime(createdAt));
            statement.setObject(10, toLocalDateTime(updatedAt));
            return statement;
        }, keyHolder);
        return requireKey(keyHolder, "repair record");
    }

    @Override
    public void updateRepairRecord(long repairRecordId, String cause, String measures, String testResult,
                                   BigDecimal laborHours, long submittedBy, Instant submittedAt, Instant updatedAt) {
        jdbcTemplate.update(UPDATE_RECORD,
                cause, measures, testResult, laborHours, submittedBy,
                toLocalDateTime(submittedAt), toLocalDateTime(updatedAt), repairRecordId);
    }

    private static long requireKey(KeyHolder keyHolder, String label) {
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("Failed to obtain " + label + " id");
        }
        return key.longValue();
    }

    private static LocalDateTime toLocalDateTime(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static Instant toInstant(LocalDateTime value) {
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
    }
}
