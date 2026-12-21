package com.equipops.permit;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

@Repository
public class JdbcPermitRepository implements PermitRepository {

    private static final String LOCK_WORK_ORDER = "select id, order_no, status, assigned_to, sla_class "
            + "from work_order where id = ? for update";
    private static final String FIND_WORK_ORDER_SCOPE = "select w.id, w.order_no, w.status, w.assigned_to, "
            + "w.reporter_id, w.sla_class, e.workshop from work_order w "
            + "join equipment e on e.id = w.equipment_id where w.id = ?";
    private static final String PERMIT_COLUMNS = "id, work_order_id, version, risk_level, result, "
            + "evaluated_at, created_by, created_at";
    private static final String FIND_WORK_ORDER_SLA_CLASS = "select sla_class from work_order where id = ?";
    private static final String SELECT_LATEST_PERMIT = "select " + PERMIT_COLUMNS + " from safety_permit "
            + "where work_order_id = ? order by version desc limit 1";
    private static final String SELECT_PERMITS = "select " + PERMIT_COLUMNS + " from safety_permit "
            + "where work_order_id = ? order by version asc";
    private static final String CHECK_COLUMNS = "id, permit_id, check_code, check_type, required, status, "
            + "evidence, submitted_by, submitted_at, reviewed_by, reviewed_at, review_comment, "
            + "created_at, updated_at";
    private static final String SELECT_CHECKS = "select " + CHECK_COLUMNS + " from safety_permit_check "
            + "where permit_id = ? order by id asc";
    private static final String INSERT_PERMIT = "insert into safety_permit "
            + "(work_order_id, version, risk_level, result, evaluated_at, created_by, created_at) "
            + "values (?, ?, ?, ?, ?, ?, ?)";
    private static final String INSERT_CHECK = "insert into safety_permit_check "
            + "(permit_id, check_code, check_type, required, status, evidence, submitted_by, submitted_at, "
            + "reviewed_by, reviewed_at, review_comment, created_at, updated_at) "
            + "values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private final JdbcTemplate jdbcTemplate;

    public JdbcPermitRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public Optional<WorkOrderLockRecord> lockWorkOrder(long workOrderId) {
        return jdbcTemplate.query(LOCK_WORK_ORDER, (resultSet, rowNumber) ->
                new WorkOrderLockRecord(
                        resultSet.getLong("id"),
                        resultSet.getString("order_no"),
                        resultSet.getString("status"),
                        resultSet.getObject("assigned_to", Long.class),
                        resultSet.getString("sla_class")), workOrderId).stream().findFirst();
    }

    @Override
    public Optional<WorkOrderScopeRecord> findWorkOrderScope(long workOrderId) {
        return jdbcTemplate.query(FIND_WORK_ORDER_SCOPE, (resultSet, rowNumber) ->
                new WorkOrderScopeRecord(
                        resultSet.getLong("id"),
                        resultSet.getString("order_no"),
                        resultSet.getString("status"),
                        resultSet.getObject("assigned_to", Long.class),
                        resultSet.getObject("reporter_id", Long.class),
                        resultSet.getString("sla_class"),
                        resultSet.getString("workshop")), workOrderId).stream().findFirst();
    }

    @Override
    public Optional<String> findWorkOrderSlaClass(long workOrderId) {
        return jdbcTemplate.query(FIND_WORK_ORDER_SLA_CLASS,
                (resultSet, rowNumber) -> resultSet.getString("sla_class"), workOrderId)
                .stream().findFirst();
    }

    @Override
    public Optional<PermitRecord> findLatestPermit(long workOrderId) {
        return jdbcTemplate.query(SELECT_LATEST_PERMIT, this::mapPermit, workOrderId)
                .stream().findFirst()
                .map(permit -> withChecks(permit, findChecks(permit.id())));
    }

    @Override
    public List<PermitRecord> findAllPermits(long workOrderId) {
        List<PermitRecord> permits = jdbcTemplate.query(SELECT_PERMITS, this::mapPermit, workOrderId);
        List<PermitRecord> result = new ArrayList<>(permits.size());
        for (PermitRecord permit : permits) {
            result.add(withChecks(permit, findChecks(permit.id())));
        }
        return result;
    }

    @Override
    public long insertPermit(long workOrderId, int version, String riskLevel, String result,
                             Instant evaluatedAt, Long createdBy, Instant createdAt) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    INSERT_PERMIT, Statement.RETURN_GENERATED_KEYS);
            statement.setLong(1, workOrderId);
            statement.setInt(2, version);
            statement.setString(3, riskLevel);
            statement.setString(4, result);
            statement.setObject(5, toLocalDateTime(evaluatedAt));
            if (createdBy == null) {
                statement.setNull(6, Types.BIGINT);
            } else {
                statement.setLong(6, createdBy);
            }
            statement.setObject(7, toLocalDateTime(createdAt));
            return statement;
        }, keyHolder);
        return requireKey(keyHolder, "safety permit");
    }

    @Override
    public long insertPermitCheck(long permitId, NewPermitCheck check) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(
                    INSERT_CHECK, Statement.RETURN_GENERATED_KEYS);
            statement.setLong(1, permitId);
            statement.setString(2, check.checkCode());
            statement.setString(3, check.checkType());
            statement.setInt(4, check.required() ? 1 : 0);
            statement.setString(5, check.status());
            if (check.evidence() == null) {
                statement.setNull(6, Types.VARCHAR);
            } else {
                statement.setString(6, check.evidence());
            }
            setNullableLong(statement, 7, check.submittedBy());
            if (check.submittedAt() == null) {
                statement.setNull(8, Types.TIMESTAMP);
            } else {
                statement.setObject(8, toLocalDateTime(check.submittedAt()));
            }
            setNullableLong(statement, 9, check.reviewedBy());
            if (check.reviewedAt() == null) {
                statement.setNull(10, Types.TIMESTAMP);
            } else {
                statement.setObject(10, toLocalDateTime(check.reviewedAt()));
            }
            if (check.reviewComment() == null) {
                statement.setNull(11, Types.VARCHAR);
            } else {
                statement.setString(11, check.reviewComment());
            }
            statement.setObject(12, toLocalDateTime(check.createdAt()));
            statement.setObject(13, toLocalDateTime(check.updatedAt()));
            return statement;
        }, keyHolder);
        return requireKey(keyHolder, "safety permit check");
    }

    private List<PermitCheckRecord> findChecks(long permitId) {
        return jdbcTemplate.query(SELECT_CHECKS, (resultSet, rowNumber) ->
                new PermitCheckRecord(
                        resultSet.getLong("id"),
                        resultSet.getLong("permit_id"),
                        resultSet.getString("check_code"),
                        resultSet.getString("check_type"),
                        resultSet.getBoolean("required"),
                        resultSet.getString("status"),
                        resultSet.getString("evidence"),
                        resultSet.getObject("submitted_by", Long.class),
                        toInstant(resultSet.getObject("submitted_at", LocalDateTime.class)),
                        resultSet.getObject("reviewed_by", Long.class),
                        toInstant(resultSet.getObject("reviewed_at", LocalDateTime.class)),
                        resultSet.getString("review_comment"),
                        toInstant(resultSet.getObject("created_at", LocalDateTime.class)),
                        toInstant(resultSet.getObject("updated_at", LocalDateTime.class))), permitId);
    }

    private PermitRecord mapPermit(java.sql.ResultSet resultSet, int rowNumber) throws java.sql.SQLException {
        return new PermitRecord(
                resultSet.getLong("id"),
                resultSet.getLong("work_order_id"),
                resultSet.getInt("version"),
                resultSet.getString("risk_level"),
                resultSet.getString("result"),
                toInstant(resultSet.getObject("evaluated_at", LocalDateTime.class)),
                resultSet.getObject("created_by", Long.class),
                toInstant(resultSet.getObject("created_at", LocalDateTime.class)),
                List.of());
    }

    private static PermitRecord withChecks(PermitRecord permit, List<PermitCheckRecord> checks) {
        return new PermitRecord(
                permit.id(), permit.workOrderId(), permit.version(), permit.riskLevel(),
                permit.result(), permit.evaluatedAt(), permit.createdBy(), permit.createdAt(), checks);
    }

    private static void setNullableLong(PreparedStatement statement, int index, Long value)
            throws java.sql.SQLException {
        if (value == null) {
            statement.setNull(index, Types.BIGINT);
        } else {
            statement.setLong(index, value);
        }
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
