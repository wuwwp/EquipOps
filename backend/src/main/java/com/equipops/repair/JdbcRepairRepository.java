package com.equipops.repair;

import java.math.BigDecimal;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

@Repository
public class JdbcRepairRepository implements RepairRepository {

    private static final String CYCLE_COLUMNS = "id, work_order_id, cycle_no, started_at, ended_at, "
            + "pause_seconds, is_rework, created_at";
    private static final String SELECT_LATEST_CYCLE = "select " + CYCLE_COLUMNS + " from repair_cycle "
            + "where work_order_id = ? order by cycle_no desc limit 1";
    private static final String SELECT_CYCLES_BY_WORK_ORDER = "select " + CYCLE_COLUMNS
            + " from repair_cycle where work_order_id = ? order by cycle_no asc, id asc";
    private static final String ACCEPTANCE_RECORD_COLUMNS = "id, work_order_id, repair_cycle_id, result, "
            + "comment, rework_reason, accepted_by, accepted_at, created_at";
    private static final String SELECT_ACCEPTANCE_RECORDS_BY_WORK_ORDER = "select "
            + ACCEPTANCE_RECORD_COLUMNS + " from acceptance_record where work_order_id = ? order by id asc";
    private static final String INSERT_CYCLE = "insert into repair_cycle "
            + "(work_order_id, cycle_no, started_at, ended_at, pause_seconds, is_rework, created_at) "
            + "values (?, ?, ?, null, 0, ?, ?)";
    private static final String ACCUMULATE_PAUSE_SECONDS = "update repair_cycle "
            + "set pause_seconds = pause_seconds + ? where id = ?";
    private static final String END_CYCLE = "update repair_cycle set ended_at = ? "
            + "where id = ? and ended_at is null";
    private static final String INSERT_ACCEPTANCE_RECORD = "insert into acceptance_record "
            + "(work_order_id, repair_cycle_id, result, comment, rework_reason, accepted_by, "
            + "accepted_at, created_at) values (?, ?, ?, ?, ?, ?, ?, ?)";
    private static final String SELECT_ACCEPTANCE_RECORD_BY_CYCLE = "select id, work_order_id, "
            + "repair_cycle_id, result, comment, rework_reason, accepted_by, accepted_at, created_at "
            + "from acceptance_record where repair_cycle_id = ?";
    private static final String PAUSE_COLUMNS = "id, work_order_id, paused_from_status, reason, note, "
            + "started_at, ended_at, duration_seconds, issue_baseline_movement_id, created_at";
    private static final String INSERT_PAUSE = "insert into work_order_pause "
            + "(work_order_id, paused_from_status, reason, note, started_at, ended_at, "
            + "duration_seconds, issue_baseline_movement_id, created_at) "
            + "values (?, ?, ?, ?, ?, null, null, ?, ?)";
    private static final String SELECT_OPEN_PAUSE_FOR_UPDATE = "select " + PAUSE_COLUMNS
            + " from work_order_pause where work_order_id = ? and ended_at is null "
            + "order by id desc limit 1 for update";
    private static final String SELECT_OPEN_PAUSE = "select " + PAUSE_COLUMNS
            + " from work_order_pause where work_order_id = ? and ended_at is null "
            + "order by id desc limit 1";
    private static final String INSERT_PAUSE_PART = "insert into work_order_pause_part "
            + "(pause_id, part_id, required_quantity, created_at) values (?, ?, ?, ?)";
    private static final String SELECT_PAUSE_PARTS = "select id, pause_id, part_id, required_quantity, "
            + "created_at from work_order_pause_part where pause_id = ? order by id asc";
    private static final String CLOSE_PAUSE = "update work_order_pause set ended_at = ?, "
            + "duration_seconds = ? where id = ? and ended_at is null";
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
        return jdbcTemplate.query(SELECT_LATEST_CYCLE, this::mapCycle, workOrderId)
                .stream().findFirst();
    }

    @Override
    public List<RepairCycleRecord> findCyclesByWorkOrderId(long workOrderId) {
        return jdbcTemplate.query(SELECT_CYCLES_BY_WORK_ORDER, this::mapCycle, workOrderId);
    }

    @Override
    public List<AcceptanceRecordRecord> findAcceptanceRecordsByWorkOrderId(long workOrderId) {
        return jdbcTemplate.query(SELECT_ACCEPTANCE_RECORDS_BY_WORK_ORDER, this::mapAcceptanceRecord, workOrderId);
    }

    private RepairCycleRecord mapCycle(java.sql.ResultSet resultSet, int rowNumber) throws java.sql.SQLException {
        return new RepairCycleRecord(
                resultSet.getLong("id"),
                resultSet.getLong("work_order_id"),
                resultSet.getInt("cycle_no"),
                toInstant(resultSet.getObject("started_at", LocalDateTime.class)),
                toInstant(resultSet.getObject("ended_at", LocalDateTime.class)),
                resultSet.getLong("pause_seconds"),
                resultSet.getBoolean("is_rework"),
                toInstant(resultSet.getObject("created_at", LocalDateTime.class)));
    }

    private AcceptanceRecordRecord mapAcceptanceRecord(java.sql.ResultSet resultSet, int rowNumber)
            throws java.sql.SQLException {
        return new AcceptanceRecordRecord(
                resultSet.getLong("id"),
                resultSet.getLong("work_order_id"),
                resultSet.getLong("repair_cycle_id"),
                resultSet.getString("result"),
                resultSet.getString("comment"),
                resultSet.getString("rework_reason"),
                resultSet.getLong("accepted_by"),
                toInstant(resultSet.getObject("accepted_at", LocalDateTime.class)),
                toInstant(resultSet.getObject("created_at", LocalDateTime.class)));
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
    public int accumulatePauseSeconds(long repairCycleId, long pauseSeconds) {
        return jdbcTemplate.update(ACCUMULATE_PAUSE_SECONDS, pauseSeconds, repairCycleId);
    }

    @Override
    public int endCycle(long repairCycleId, Instant endedAt) {
        return jdbcTemplate.update(END_CYCLE, toLocalDateTime(endedAt), repairCycleId);
    }

    @Override
    public long insertAcceptanceRecord(long workOrderId, long repairCycleId, String result, String comment,
                                       String reworkReason, long acceptedBy, Instant acceptedAt,
                                       Instant createdAt) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    INSERT_ACCEPTANCE_RECORD, Statement.RETURN_GENERATED_KEYS);
            statement.setLong(1, workOrderId);
            statement.setLong(2, repairCycleId);
            statement.setString(3, result);
            if (comment == null) {
                statement.setNull(4, java.sql.Types.VARCHAR);
            } else {
                statement.setString(4, comment);
            }
            if (reworkReason == null) {
                statement.setNull(5, java.sql.Types.VARCHAR);
            } else {
                statement.setString(5, reworkReason);
            }
            statement.setLong(6, acceptedBy);
            statement.setObject(7, toLocalDateTime(acceptedAt));
            statement.setObject(8, toLocalDateTime(createdAt));
            return statement;
        }, keyHolder);
        return requireKey(keyHolder, "acceptance record");
    }

    @Override
    public Optional<AcceptanceRecordRecord> findAcceptanceRecordByCycle(long repairCycleId) {
        return jdbcTemplate.query(SELECT_ACCEPTANCE_RECORD_BY_CYCLE, (resultSet, rowNumber) ->
                new AcceptanceRecordRecord(
                        resultSet.getLong("id"),
                        resultSet.getLong("work_order_id"),
                        resultSet.getLong("repair_cycle_id"),
                        resultSet.getString("result"),
                        resultSet.getString("comment"),
                        resultSet.getString("rework_reason"),
                        resultSet.getLong("accepted_by"),
                        toInstant(resultSet.getObject("accepted_at", LocalDateTime.class)),
                        toInstant(resultSet.getObject("created_at", LocalDateTime.class))), repairCycleId)
                .stream().findFirst();
    }

    @Override
    public long insertPause(long workOrderId, String pausedFromStatus, String reason, String note,
                            Instant startedAt, Instant createdAt, long issueBaselineMovementId) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    INSERT_PAUSE, Statement.RETURN_GENERATED_KEYS);
            statement.setLong(1, workOrderId);
            statement.setString(2, pausedFromStatus);
            statement.setString(3, reason);
            if (note == null) {
                statement.setNull(4, java.sql.Types.VARCHAR);
            } else {
                statement.setString(4, note);
            }
            statement.setObject(5, toLocalDateTime(startedAt));
            statement.setLong(6, issueBaselineMovementId);
            statement.setObject(7, toLocalDateTime(createdAt));
            return statement;
        }, keyHolder);
        return requireKey(keyHolder, "work order pause");
    }

    @Override
    public long insertPausePart(long pauseId, long partId, BigDecimal requiredQuantity, Instant createdAt) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    INSERT_PAUSE_PART, Statement.RETURN_GENERATED_KEYS);
            statement.setLong(1, pauseId);
            statement.setLong(2, partId);
            statement.setBigDecimal(3, requiredQuantity);
            statement.setObject(4, toLocalDateTime(createdAt));
            return statement;
        }, keyHolder);
        return requireKey(keyHolder, "work order pause part");
    }

    @Override
    public List<PausePartRecord> findPauseParts(long pauseId) {
        return jdbcTemplate.query(SELECT_PAUSE_PARTS, (resultSet, rowNumber) ->
                new PausePartRecord(
                        resultSet.getLong("id"),
                        resultSet.getLong("pause_id"),
                        resultSet.getLong("part_id"),
                        resultSet.getBigDecimal("required_quantity"),
                        toInstant(resultSet.getObject("created_at", LocalDateTime.class))), pauseId);
    }

    @Override
    public Optional<PauseRecord> findOpenPause(long workOrderId) {
        return jdbcTemplate.query(SELECT_OPEN_PAUSE, this::mapPause, workOrderId)
                .stream().findFirst();
    }

    @Override
    public Optional<PauseRecord> findOpenPauseForUpdate(long workOrderId) {
        return jdbcTemplate.query(SELECT_OPEN_PAUSE_FOR_UPDATE, this::mapPause, workOrderId)
                .stream().findFirst();
    }

    private PauseRecord mapPause(java.sql.ResultSet resultSet, int rowNumber) throws java.sql.SQLException {
        return new PauseRecord(
                resultSet.getLong("id"),
                resultSet.getLong("work_order_id"),
                resultSet.getString("paused_from_status"),
                resultSet.getString("reason"),
                resultSet.getString("note"),
                toInstant(resultSet.getObject("started_at", LocalDateTime.class)),
                toInstant(resultSet.getObject("ended_at", LocalDateTime.class)),
                resultSet.getObject("duration_seconds", Long.class),
                resultSet.getLong("issue_baseline_movement_id"),
                toInstant(resultSet.getObject("created_at", LocalDateTime.class)));
    }

    @Override
    public int closePause(long pauseId, Instant endedAt, long durationSeconds) {
        return jdbcTemplate.update(CLOSE_PAUSE,
                toLocalDateTime(endedAt), durationSeconds, pauseId);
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
