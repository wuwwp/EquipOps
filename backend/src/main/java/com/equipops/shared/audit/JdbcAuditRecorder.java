package com.equipops.shared.audit;

import java.sql.Types;
import java.time.LocalDateTime;
import java.time.ZoneOffset;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import tools.jackson.databind.json.JsonMapper;

/**
 * Appends audit rows using the caller's active transaction.
 */
@Repository
public class JdbcAuditRecorder implements AuditRecorder {

    private static final String INSERT_SQL = "insert into audit_log "
            + "(actor_id, actor_role, action, object_type, object_id, `before`, `after`, trace_id, ip, created_at) "
            + "values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private final JdbcTemplate jdbcTemplate;
    private final JsonMapper jsonMapper;

    public JdbcAuditRecorder(JdbcTemplate jdbcTemplate, JsonMapper jsonMapper) {
        this.jdbcTemplate = jdbcTemplate;
        this.jsonMapper = jsonMapper;
    }

    @Override
    public void record(AuditEntry entry) {
        String beforeJson = entry.before() == null ? null : jsonMapper.writeValueAsString(entry.before());
        String afterJson = entry.after() == null ? null : jsonMapper.writeValueAsString(entry.after());
        jdbcTemplate.update(INSERT_SQL, statement -> {
            if (entry.actorId() == null) {
                statement.setNull(1, Types.BIGINT);
            } else {
                statement.setLong(1, entry.actorId());
            }
            if (entry.actorRole() == null) {
                statement.setNull(2, Types.VARCHAR);
            } else {
                statement.setString(2, entry.actorRole());
            }
            statement.setString(3, entry.action());
            statement.setString(4, entry.objectType());
            if (entry.objectId() == null) {
                statement.setNull(5, Types.BIGINT);
            } else {
                statement.setLong(5, entry.objectId());
            }
            if (beforeJson == null) {
                statement.setNull(6, Types.VARCHAR);
            } else {
                statement.setString(6, beforeJson);
            }
            if (afterJson == null) {
                statement.setNull(7, Types.VARCHAR);
            } else {
                statement.setString(7, afterJson);
            }
            if (entry.traceId() == null) {
                statement.setNull(8, Types.VARCHAR);
            } else {
                statement.setString(8, entry.traceId());
            }
            if (entry.ip() == null) {
                statement.setNull(9, Types.VARCHAR);
            } else {
                statement.setString(9, entry.ip());
            }
            statement.setObject(10, LocalDateTime.ofInstant(entry.createdAt(), ZoneOffset.UTC));
        });
    }
}
