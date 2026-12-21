package com.equipops.downtime;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Types;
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
public class JdbcDowntimeRepository implements DowntimeRepository {

    private static final String SELECT_ACTIVE_FOR_UPDATE = "select id, equipment_id, started_at, ended_at, "
            + "reason, source, status from downtime where equipment_id = ? and status = 'active' "
            + "order by id desc limit 1 for update";
    private static final String INSERT_DOWNTIME = "insert into downtime "
            + "(equipment_id, started_at, ended_at, reason, source, status, created_at) "
            + "values (?, ?, null, ?, ?, ?, ?)";
    private static final String UPDATE_STARTED_AT = "update downtime set started_at = ? "
            + "where id = ? and status = 'active'";
    private static final String SELECT_LINK = "select count(*) from downtime_work_order "
            + "where downtime_id = ? and work_order_id = ?";
    private static final String INSERT_LINK = "insert into downtime_work_order "
            + "(downtime_id, work_order_id, relation_type, created_at) values (?, ?, ?, ?)";
    private static final String COUNT_OTHER_ACTIVE_WORK_ORDERS = "select count(*) from downtime_work_order dwo "
            + "join work_order w on w.id = dwo.work_order_id "
            + "where dwo.downtime_id = ? and dwo.work_order_id <> ? "
            + "and w.status not in ('pending_close', 'completed', 'cancelled')";
    private static final String COUNT_ACTIVE_FOR_EQUIPMENT = "select count(*) from downtime "
            + "where equipment_id = ? and status = 'active'";
    private static final String COUNT_ACTIVE_LINK_TO_WORK_ORDER = "select count(*) from downtime d "
            + "join downtime_work_order dwo on dwo.downtime_id = d.id "
            + "where d.equipment_id = ? and d.status = 'active' and dwo.work_order_id = ?";
    private static final String COUNT_ACTIVE_LINKED_IN_PROGRESS = "select count(*) from downtime d "
            + "join downtime_work_order dwo on dwo.downtime_id = d.id "
            + "join work_order w on w.id = dwo.work_order_id "
            + "where d.equipment_id = ? and d.status = 'active' and w.status = 'in_progress'";
    private static final String COUNT_OTHER_ACTIVE_LINKED_IN_PROGRESS = COUNT_ACTIVE_LINKED_IN_PROGRESS
            + " and w.id <> ?";
    private static final String SELECT_LINK_RELATION = "select dwo.relation_type from downtime_work_order dwo "
            + "join downtime d on d.id = dwo.downtime_id "
            + "where dwo.downtime_id = ? and dwo.work_order_id = ? and d.status = 'active'";
    private static final String SELECT_ACTIVE_LINKED_WORK_ORDERS = "select dwo.work_order_id "
            + "from downtime_work_order dwo join work_order w on w.id = dwo.work_order_id "
            + "where dwo.downtime_id = ? and dwo.relation_type = 'linked' and dwo.work_order_id <> ? "
            + "and w.status not in ('pending_close', 'completed', 'cancelled') "
            + "order by w.created_at asc, w.id asc";
    private static final String UPDATE_RELATION_TYPE = "update downtime_work_order dwo "
            + "join downtime d on d.id = dwo.downtime_id set dwo.relation_type = ? "
            + "where dwo.downtime_id = ? and dwo.work_order_id = ? and d.status = 'active'";
    private static final String END_ACTIVE_DOWNTIME = "update downtime set status = 'ended', ended_at = ? "
            + "where id = ? and status = 'active'";

    private final JdbcTemplate jdbcTemplate;

    public JdbcDowntimeRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public Optional<DowntimeRecord> findActiveByEquipmentIdForUpdate(long equipmentId) {
        return jdbcTemplate.query(SELECT_ACTIVE_FOR_UPDATE, (resultSet, rowNumber) ->
                new DowntimeRecord(
                        resultSet.getLong("id"),
                        resultSet.getLong("equipment_id"),
                        toInstant(resultSet.getObject("started_at", LocalDateTime.class)),
                        toInstant(resultSet.getObject("ended_at", LocalDateTime.class)),
                        resultSet.getString("reason"),
                        resultSet.getString("source"),
                        resultSet.getString("status")), equipmentId)
                .stream().findFirst();
    }

    @Override
    public long create(NewDowntime downtime) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(INSERT_DOWNTIME, Statement.RETURN_GENERATED_KEYS);
            statement.setLong(1, downtime.equipmentId());
            statement.setObject(2, toLocalDateTime(downtime.startedAt()));
            if (downtime.reason() == null) {
                statement.setNull(3, Types.VARCHAR);
            } else {
                statement.setString(3, downtime.reason());
            }
            statement.setString(4, downtime.source());
            statement.setString(5, downtime.status());
            statement.setObject(6, toLocalDateTime(downtime.createdAt()));
            return statement;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("Failed to obtain downtime id");
        }
        return key.longValue();
    }

    @Override
    public void updateStartedAt(long downtimeId, Instant startedAt) {
        jdbcTemplate.update(UPDATE_STARTED_AT, toLocalDateTime(startedAt), downtimeId);
    }

    @Override
    public boolean existsLink(long downtimeId, long workOrderId) {
        Integer count = jdbcTemplate.queryForObject(SELECT_LINK, Integer.class, downtimeId, workOrderId);
        return count != null && count > 0;
    }

    @Override
    public void linkWorkOrder(long downtimeId, long workOrderId, String relationType, Instant createdAt) {
        jdbcTemplate.update(INSERT_LINK, statement -> {
            statement.setLong(1, downtimeId);
            statement.setLong(2, workOrderId);
            statement.setString(3, relationType);
            statement.setObject(4, toLocalDateTime(createdAt));
        });
    }

    @Override
    public boolean hasOtherActiveWorkOrder(long downtimeId, long excludedWorkOrderId) {
        Integer count = jdbcTemplate.queryForObject(
                COUNT_OTHER_ACTIVE_WORK_ORDERS, Integer.class, downtimeId, excludedWorkOrderId);
        return count != null && count > 0;
    }

    @Override
    public boolean hasActiveDowntime(long equipmentId) {
        Integer count = jdbcTemplate.queryForObject(
                COUNT_ACTIVE_FOR_EQUIPMENT, Integer.class, equipmentId);
        return count != null && count > 0;
    }

    @Override
    public boolean hasActiveDowntimeLinkedToWorkOrder(long equipmentId, long workOrderId) {
        Integer count = jdbcTemplate.queryForObject(
                COUNT_ACTIVE_LINK_TO_WORK_ORDER, Integer.class, equipmentId, workOrderId);
        return count != null && count > 0;
    }

    @Override
    public boolean hasActiveDowntimeLinkedInProgress(long equipmentId) {
        Integer count = jdbcTemplate.queryForObject(
                COUNT_ACTIVE_LINKED_IN_PROGRESS, Integer.class, equipmentId);
        return count != null && count > 0;
    }

    @Override
    public boolean hasOtherActiveLinkedInProgress(long equipmentId, long excludedWorkOrderId) {
        Integer count = jdbcTemplate.queryForObject(
                COUNT_OTHER_ACTIVE_LINKED_IN_PROGRESS, Integer.class, equipmentId, excludedWorkOrderId);
        return count != null && count > 0;
    }

    @Override
    public Optional<String> findRelationType(long downtimeId, long workOrderId) {
        return jdbcTemplate.query(SELECT_LINK_RELATION,
                (resultSet, rowNumber) -> resultSet.getString("relation_type"),
                downtimeId, workOrderId).stream().findFirst();
    }

    @Override
    public List<Long> findActiveLinkedWorkOrderIds(long downtimeId, long excludedWorkOrderId) {
        return jdbcTemplate.query(SELECT_ACTIVE_LINKED_WORK_ORDERS,
                (resultSet, rowNumber) -> resultSet.getLong("work_order_id"),
                downtimeId, excludedWorkOrderId);
    }

    @Override
    public int updateRelationType(long downtimeId, long workOrderId, String relationType) {
        return jdbcTemplate.update(UPDATE_RELATION_TYPE, relationType, downtimeId, workOrderId);
    }

    @Override
    public int endActiveDowntime(long downtimeId, Instant endedAt) {
        return jdbcTemplate.update(END_ACTIVE_DOWNTIME, toLocalDateTime(endedAt), downtimeId);
    }

    private static LocalDateTime toLocalDateTime(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static Instant toInstant(LocalDateTime value) {
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
    }
}
