package com.equipops.workorder;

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

@Repository
public class JdbcWorkOrderRepository implements WorkOrderRepository {

    private static final String OPEN_STATUSES = "'pending_dispatch', 'assigned', 'accepted', 'in_progress', "
            + "'paused', 'pending_acceptance', 'returned'";
    private static final String COLUMNS = "id, order_no, equipment_id, equipment_type, sla_class, source_type, "
            + "fault_type_code, source_fault_code, priority, status, title, description, is_downtime, "
            + "reporter_id, created_at";
    private static final String SELECT_OPEN_BY_DEDUP_FOR_UPDATE = "select " + COLUMNS
            + " from work_order where equipment_id = ? and fault_type_code = ? and status in (" + OPEN_STATUSES + ") "
            + "order by id asc limit 1 for update";
    private static final String SELECT_BY_ID = "select " + COLUMNS + " from work_order where id = ?";
    private static final String INSERT_WORK_ORDER = "insert into work_order "
            + "(order_no, equipment_id, equipment_type, sla_class, source_type, fault_type_code, "
            + "source_fault_code, priority, status, title, description, is_downtime, reporter_id, "
            + "dedup_key, created_at, updated_at) "
            + "values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
    private static final String SELECT_ACTION_STATE_FOR_UPDATE = "select id, order_no, status, assigned_to, "
            + "assigned_by, assigned_at, accepted_at, start_repair_at, updated_at, paused_from_status, "
            + "pause_reason, pause_note, pause_started_at, pause_ended_at "
            + "from work_order where id = ? for update";
    private static final String UPDATE_STARTED = "update work_order set status = 'in_progress', "
            + "start_repair_at = ?, updated_at = ? where id = ? and status = ?";
    private static final String UPDATE_PAUSED = "update work_order set status = 'paused', "
            + "paused_from_status = ?, pause_reason = ?, pause_note = ?, pause_started_at = ?, "
            + "pause_ended_at = null, updated_at = ? where id = ? and status = ?";
    private static final String UPDATE_RESUMED = "update work_order set status = 'in_progress', "
            + "pause_ended_at = ?, start_repair_at = ?, updated_at = ? where id = ? and status = 'paused'";
    private static final String SELECT_LIFECYCLE_FOR_UPDATE = "select id, order_no, equipment_id, sla_class, "
            + "status, assigned_to, reporter_id, submit_acceptance_at, first_submitted_at, "
            + "accepted_acceptance_at, closed_at, closed_by from work_order where id = ? for update";
    private static final String UPDATE_SUBMITTED_FOR_ACCEPTANCE = "update work_order "
            + "set status = 'pending_acceptance', submit_acceptance_at = ?, "
            + "first_submitted_at = coalesce(first_submitted_at, ?), updated_at = ? "
            + "where id = ? and status = 'in_progress'";
    private static final String UPDATE_ACCEPTANCE_PASSED = "update work_order "
            + "set status = 'pending_close', accepted_acceptance_at = ?, updated_at = ? "
            + "where id = ? and status = 'pending_acceptance'";
    private static final String UPDATE_ACCEPTANCE_REJECTED = "update work_order "
            + "set status = 'returned', accepted_acceptance_at = ?, updated_at = ? "
            + "where id = ? and status = 'pending_acceptance'";
    private static final String UPDATE_CLOSED = "update work_order "
            + "set status = 'completed', closed_at = ?, closed_by = ?, updated_at = ? "
            + "where id = ? and status = 'pending_close'";
    private static final String UPDATE_CANCELLED = "update work_order "
            + "set status = 'cancelled', cancel_reason = ?, "
            + "pause_ended_at = coalesce(?, pause_ended_at), updated_at = ? "
            + "where id = ? and status = ?";
    private static final String COUNT_OTHER_IN_PROGRESS = "select count(*) from work_order "
            + "where equipment_id = ? and status = 'in_progress' and id <> ?";
    private static final String UPDATE_DISPATCHED = "update work_order set status = 'assigned', assigned_to = ?, "
            + "assigned_by = ?, assigned_at = ?, updated_at = ? where id = ? and status = 'pending_dispatch'";
    private static final String UPDATE_ACCEPTED = "update work_order set status = 'accepted', "
            + "accepted_at = coalesce(accepted_at, ?), updated_at = ? "
            + "where id = ? and status = 'assigned' and assigned_to = ?";
    private static final String CLOSE_CURRENT_HISTORY = "update work_order_status_history set left_at = ? "
            + "where work_order_id = ? and left_at is null";
    private static final String INSERT_STATUS_HISTORY = "insert into work_order_status_history "
            + "(work_order_id, from_status, to_status, operator_id, reason, entered_at, left_at) "
            + "values (?, ?, ?, ?, null, ?, null)";
    private static final String INSERT_INITIAL_HISTORY = "insert into work_order_status_history "
            + "(work_order_id, from_status, to_status, operator_id, reason, entered_at, left_at) "
            + "values (?, null, ?, ?, null, ?, null)";
    private static final String INSERT_SEQUENCE_ROW = "insert into work_order_no_seq (biz_date, last_seq) "
            + "values (?, 0) on duplicate key update last_seq = last_seq";
    private static final String SELECT_SEQUENCE_FOR_UPDATE = "select last_seq from work_order_no_seq "
            + "where biz_date = ? for update";
    private static final String UPDATE_SEQUENCE = "update work_order_no_seq set last_seq = ? where biz_date = ?";

    private final JdbcTemplate jdbcTemplate;

    public JdbcWorkOrderRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public Optional<WorkOrderRecord> findOpenByDedupKeyForUpdate(long equipmentId, String faultTypeCode) {
        return jdbcTemplate.query(SELECT_OPEN_BY_DEDUP_FOR_UPDATE, this::mapRow, equipmentId, faultTypeCode)
                .stream().findFirst();
    }

    @Override
    public Optional<WorkOrderRecord> findById(long id) {
        return jdbcTemplate.query(SELECT_BY_ID, this::mapRow, id).stream().findFirst();
    }

    @Override
    public Optional<WorkOrderActionState> findByIdForUpdate(long id) {
        return jdbcTemplate.query(SELECT_ACTION_STATE_FOR_UPDATE, (resultSet, rowNumber) ->
                new WorkOrderActionState(
                        resultSet.getLong("id"),
                        resultSet.getString("order_no"),
                        resultSet.getString("status"),
                        resultSet.getObject("assigned_to", Long.class),
                        resultSet.getObject("assigned_by", Long.class),
                        toInstant(resultSet.getObject("assigned_at", LocalDateTime.class)),
                        toInstant(resultSet.getObject("accepted_at", LocalDateTime.class)),
                        toInstant(resultSet.getObject("start_repair_at", LocalDateTime.class)),
                        toInstant(resultSet.getObject("updated_at", LocalDateTime.class)),
                        resultSet.getString("paused_from_status"),
                        resultSet.getString("pause_reason"),
                        resultSet.getString("pause_note"),
                        toInstant(resultSet.getObject("pause_started_at", LocalDateTime.class)),
                        toInstant(resultSet.getObject("pause_ended_at", LocalDateTime.class))), id)
                .stream().findFirst();
    }

    @Override
    public Optional<WorkOrderLifecycleState> findLifecycleForUpdate(long id) {
        return jdbcTemplate.query(SELECT_LIFECYCLE_FOR_UPDATE, (resultSet, rowNumber) ->
                new WorkOrderLifecycleState(
                        resultSet.getLong("id"),
                        resultSet.getString("order_no"),
                        resultSet.getLong("equipment_id"),
                        resultSet.getString("sla_class"),
                        resultSet.getString("status"),
                        resultSet.getObject("assigned_to", Long.class),
                        resultSet.getObject("reporter_id", Long.class),
                        toInstant(resultSet.getObject("submit_acceptance_at", LocalDateTime.class)),
                        toInstant(resultSet.getObject("first_submitted_at", LocalDateTime.class)),
                        toInstant(resultSet.getObject("accepted_acceptance_at", LocalDateTime.class)),
                        toInstant(resultSet.getObject("closed_at", LocalDateTime.class)),
                        resultSet.getObject("closed_by", Long.class)), id)
                .stream().findFirst();
    }

    @Override
    public long insert(NewWorkOrder workOrder) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        try {
            jdbcTemplate.update(connection -> {
                PreparedStatement statement = connection.prepareStatement(
                        INSERT_WORK_ORDER, Statement.RETURN_GENERATED_KEYS);
                statement.setString(1, workOrder.orderNo());
                statement.setLong(2, workOrder.equipmentId());
                statement.setString(3, workOrder.equipmentType());
                statement.setString(4, workOrder.slaClass());
                statement.setString(5, workOrder.sourceType());
                statement.setString(6, workOrder.faultTypeCode());
                if (workOrder.sourceFaultCode() == null) {
                    statement.setNull(7, Types.VARCHAR);
                } else {
                    statement.setString(7, workOrder.sourceFaultCode());
                }
                statement.setString(8, workOrder.priority());
                statement.setString(9, workOrder.status());
                statement.setString(10, workOrder.title());
                if (workOrder.description() == null) {
                    statement.setNull(11, Types.VARCHAR);
                } else {
                    statement.setString(11, workOrder.description());
                }
                statement.setInt(12, workOrder.isDowntime() ? 1 : 0);
                if (workOrder.reporterId() == null) {
                    statement.setNull(13, Types.BIGINT);
                } else {
                    statement.setLong(13, workOrder.reporterId());
                }
                statement.setString(14, workOrder.dedupKey());
                statement.setObject(15, toLocalDateTime(workOrder.createdAt()));
                statement.setObject(16, toLocalDateTime(workOrder.updatedAt()));
                return statement;
            }, keyHolder);
        } catch (DuplicateKeyException exception) {
            if (isActiveDedupKeyViolation(exception)) {
                throw new DuplicateDedupKeyException(exception);
            }
            throw exception;
        }
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("Failed to obtain work order id");
        }
        return key.longValue();
    }

    @Override
    public void insertInitialStatusHistory(long workOrderId, String toStatus, Long operatorId, Instant enteredAt) {
        jdbcTemplate.update(INSERT_INITIAL_HISTORY, statement -> {
            statement.setLong(1, workOrderId);
            statement.setString(2, toStatus);
            if (operatorId == null) {
                statement.setNull(3, Types.BIGINT);
            } else {
                statement.setLong(3, operatorId);
            }
            statement.setObject(4, toLocalDateTime(enteredAt));
        });
    }

    @Override
    public int updateDispatched(long workOrderId, long technicianId, long assignedBy,
                                Instant assignedAt, Instant updatedAt) {
        return jdbcTemplate.update(UPDATE_DISPATCHED,
                technicianId, assignedBy, toLocalDateTime(assignedAt), toLocalDateTime(updatedAt), workOrderId);
    }

    @Override
    public int updateAccepted(long workOrderId, long technicianId, Instant acceptedAt, Instant updatedAt) {
        return jdbcTemplate.update(UPDATE_ACCEPTED,
                toLocalDateTime(acceptedAt), toLocalDateTime(updatedAt), workOrderId, technicianId);
    }

    @Override
    public int updateStarted(long workOrderId, String fromStatus, Instant startRepairAt, Instant updatedAt) {
        return jdbcTemplate.update(UPDATE_STARTED,
                toLocalDateTime(startRepairAt), toLocalDateTime(updatedAt), workOrderId, fromStatus);
    }

    @Override
    public int updatePaused(long workOrderId, String fromStatus, String reason, String note,
                            Instant pauseStartedAt, Instant updatedAt) {
        return jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(UPDATE_PAUSED);
            statement.setString(1, fromStatus);
            statement.setString(2, reason);
            if (note == null) {
                statement.setNull(3, Types.VARCHAR);
            } else {
                statement.setString(3, note);
            }
            statement.setObject(4, toLocalDateTime(pauseStartedAt));
            statement.setObject(5, toLocalDateTime(updatedAt));
            statement.setLong(6, workOrderId);
            statement.setString(7, fromStatus);
            return statement;
        });
    }

    @Override
    public int updateResumed(long workOrderId, Instant pauseEndedAt, Instant startRepairAt, Instant updatedAt) {
        return jdbcTemplate.update(UPDATE_RESUMED,
                toLocalDateTime(pauseEndedAt), toLocalDateTime(startRepairAt),
                toLocalDateTime(updatedAt), workOrderId);
    }

    @Override
    public int updateSubmittedForAcceptance(long workOrderId, Instant submitAcceptanceAt, Instant updatedAt) {
        return jdbcTemplate.update(UPDATE_SUBMITTED_FOR_ACCEPTANCE,
                toLocalDateTime(submitAcceptanceAt), toLocalDateTime(submitAcceptanceAt),
                toLocalDateTime(updatedAt), workOrderId);
    }

    @Override
    public int updateAcceptancePassed(long workOrderId, Instant acceptedAcceptanceAt, Instant updatedAt) {
        return jdbcTemplate.update(UPDATE_ACCEPTANCE_PASSED,
                toLocalDateTime(acceptedAcceptanceAt), toLocalDateTime(updatedAt), workOrderId);
    }

    @Override
    public int updateAcceptanceRejected(long workOrderId, Instant acceptedAcceptanceAt, Instant updatedAt) {
        return jdbcTemplate.update(UPDATE_ACCEPTANCE_REJECTED,
                toLocalDateTime(acceptedAcceptanceAt), toLocalDateTime(updatedAt), workOrderId);
    }

    @Override
    public int updateClosed(long workOrderId, long closedBy, Instant closedAt, Instant updatedAt) {
        return jdbcTemplate.update(UPDATE_CLOSED,
                toLocalDateTime(closedAt), closedBy, toLocalDateTime(updatedAt), workOrderId);
    }

    @Override
    public int updateCancelled(long workOrderId, String fromStatus, String cancelReason,
                               Instant pauseEndedAt, Instant updatedAt) {
        return jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(UPDATE_CANCELLED);
            statement.setString(1, cancelReason);
            if (pauseEndedAt == null) {
                statement.setNull(2, Types.TIMESTAMP);
            } else {
                statement.setObject(2, toLocalDateTime(pauseEndedAt));
            }
            statement.setObject(3, toLocalDateTime(updatedAt));
            statement.setLong(4, workOrderId);
            statement.setString(5, fromStatus);
            return statement;
        });
    }

    @Override
    public boolean existsOtherInProgressForEquipment(long equipmentId, long excludedWorkOrderId) {
        Integer count = jdbcTemplate.queryForObject(
                COUNT_OTHER_IN_PROGRESS, Integer.class, equipmentId, excludedWorkOrderId);
        return count != null && count > 0;
    }

    @Override
    public void closeCurrentStatusHistory(long workOrderId, Instant leftAt) {
        jdbcTemplate.update(CLOSE_CURRENT_HISTORY, toLocalDateTime(leftAt), workOrderId);
    }

    @Override
    public void insertStatusHistory(long workOrderId, String fromStatus, String toStatus,
                                    Long operatorId, Instant enteredAt) {
        jdbcTemplate.update(INSERT_STATUS_HISTORY, statement -> {
            statement.setLong(1, workOrderId);
            statement.setString(2, fromStatus);
            statement.setString(3, toStatus);
            if (operatorId == null) {
                statement.setNull(4, Types.BIGINT);
            } else {
                statement.setLong(4, operatorId);
            }
            statement.setObject(5, toLocalDateTime(enteredAt));
        });
    }

    @Override
    public int nextOrderNoSequence(String bizDate) {
        jdbcTemplate.update(INSERT_SEQUENCE_ROW, bizDate);
        List<Integer> current = jdbcTemplate.query(SELECT_SEQUENCE_FOR_UPDATE,
                (resultSet, rowNumber) -> resultSet.getInt("last_seq"), bizDate);
        int next = (current.isEmpty() ? 0 : current.getFirst()) + 1;
        jdbcTemplate.update(UPDATE_SEQUENCE, next, bizDate);
        return next;
    }

    private WorkOrderRecord mapRow(java.sql.ResultSet resultSet, int rowNumber) throws java.sql.SQLException {
        LocalDateTime createdAt = resultSet.getObject("created_at", LocalDateTime.class);
        return new WorkOrderRecord(
                resultSet.getLong("id"),
                resultSet.getString("order_no"),
                resultSet.getLong("equipment_id"),
                resultSet.getString("equipment_type"),
                resultSet.getString("sla_class"),
                resultSet.getString("source_type"),
                resultSet.getString("fault_type_code"),
                resultSet.getString("source_fault_code"),
                resultSet.getString("priority"),
                resultSet.getString("status"),
                resultSet.getString("title"),
                resultSet.getString("description"),
                resultSet.getBoolean("is_downtime"),
                resultSet.getObject("reporter_id", Long.class),
                toInstant(createdAt));
    }

    private static boolean isActiveDedupKeyViolation(DuplicateKeyException exception) {
        String message = exception.getMessage();
        return message != null && message.contains("active_dedup_key");
    }

    private static LocalDateTime toLocalDateTime(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static Instant toInstant(LocalDateTime value) {
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
    }
}
