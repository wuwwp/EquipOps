package com.equipops.audit;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * JDBC audit_log query with filtered descending pagination ordered by
 * created_at then id, both descending, so pages stay stable on ties.
 */
@Repository
public class JdbcAuditLogQueryRepository implements AuditLogQueryRepository {

    private static final String AUDIT_COLUMNS = "id, actor_id, actor_role, action, object_type, object_id, "
            + "`before`, `after`, trace_id, ip, created_at";

    private final JdbcTemplate jdbcTemplate;
    private final JsonMapper jsonMapper;

    public JdbcAuditLogQueryRepository(JdbcTemplate jdbcTemplate, JsonMapper jsonMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.jsonMapper = jsonMapper;
    }

    @Override
    public List<AuditLogRow> findAuditLogs(AuditLogFilter filter, int page, int size) {
        Predicate predicate = buildPredicate(filter);
        List<Object> args = new ArrayList<>(predicate.args());
        long offset = (long) (page - 1) * size;
        args.add(size);
        args.add(offset);
        String sql = "select " + AUDIT_COLUMNS + " from audit_log " + predicate.whereSql()
                + "order by created_at desc, id desc limit ? offset ?";
        return jdbcTemplate.query(sql, this::mapRow, args.toArray());
    }

    @Override
    public long countAuditLogs(AuditLogFilter filter) {
        Predicate predicate = buildPredicate(filter);
        String sql = "select count(*) from audit_log " + predicate.whereSql();
        Long total = jdbcTemplate.queryForObject(sql, Long.class, predicate.args().toArray());
        return total == null ? 0L : total;
    }

    private Predicate buildPredicate(AuditLogFilter filter) {
        StringBuilder sql = new StringBuilder("where 1 = 1 ");
        List<Object> args = new ArrayList<>();
        if (filter.objectType() != null) {
            sql.append("and object_type = ? ");
            args.add(filter.objectType());
        }
        if (filter.objectId() != null) {
            sql.append("and object_id = ? ");
            args.add(filter.objectId());
        }
        if (filter.actorId() != null) {
            sql.append("and actor_id = ? ");
            args.add(filter.actorId());
        }
        if (filter.action() != null) {
            sql.append("and action = ? ");
            args.add(filter.action());
        }
        if (filter.from() != null) {
            sql.append("and created_at >= ? ");
            args.add(toLocalDateTime(filter.from()));
        }
        if (filter.to() != null) {
            sql.append("and created_at < ? ");
            args.add(toLocalDateTime(filter.to()));
        }
        return new Predicate(sql.toString(), args);
    }

    private AuditLogRow mapRow(java.sql.ResultSet resultSet, int rowNumber) throws java.sql.SQLException {
        return new AuditLogRow(
                resultSet.getLong("id"),
                resultSet.getObject("actor_id", Long.class),
                resultSet.getString("actor_role"),
                resultSet.getString("action"),
                resultSet.getString("object_type"),
                resultSet.getObject("object_id", Long.class),
                parseJson(resultSet.getString("before")),
                parseJson(resultSet.getString("after")),
                resultSet.getString("trace_id"),
                resultSet.getString("ip"),
                toInstant(resultSet.getObject("created_at", LocalDateTime.class)));
    }

    private Object parseJson(String json) {
        if (json == null) {
            return null;
        }
        try {
            return jsonMapper.readValue(json, Object.class);
        } catch (JacksonException exception) {
            throw new IllegalStateException("Invalid audit_log JSON payload", exception);
        }
    }

    private static LocalDateTime toLocalDateTime(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static Instant toInstant(LocalDateTime value) {
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
    }

    private record Predicate(String whereSql, List<Object> args) {
    }
}
