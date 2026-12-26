package com.equipops.shared.security;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;

import com.equipops.identity.UserAccount;

/**
 * MySQL implementation of {@link SessionRepository}. Timestamps are stored in
 * UTC datetime(3), matching the rest of the schema.
 */
public class JdbcSessionRepository implements SessionRepository {

    private static final String INSERT_SESSION = "insert into user_session "
            + "(session_hash, user_id, created_at, last_seen_at, idle_expires_at, expires_at, revoked_at, revoke_reason) "
            + "values (?, ?, ?, ?, ?, ?, null, null)";

    private static final String SELECT_JOIN_USER = "select s.session_hash, s.user_id, s.created_at, "
            + "s.last_seen_at, s.idle_expires_at, s.expires_at, s.revoked_at, s.revoke_reason, "
            + "u.id as u_id, u.username, u.password_hash, u.display_name, u.role, u.workshop, u.enabled, "
            + "u.failed_login_count, u.locked_until "
            + "from user_session s join `user` u on u.id = s.user_id where s.session_hash = ?";

    private static final String TOUCH_SESSION = "update user_session "
            + "set last_seen_at = ?, idle_expires_at = least(?, expires_at) "
            + "where session_hash = ? and revoked_at is null "
            + "and expires_at > ? and idle_expires_at > ? and last_seen_at <= ?";

    private static final String REVOKE_BY_HASH = "update user_session "
            + "set revoked_at = ?, revoke_reason = ? where session_hash = ? and revoked_at is null";

    private static final String SELECT_ACTIVE_HASHES = "select session_hash from user_session "
            + "where user_id = ? and revoked_at is null";

    private static final String REVOKE_ALL_FOR_USER = "update user_session "
            + "set revoked_at = ?, revoke_reason = ? where user_id = ? and revoked_at is null";

    private static final String DELETE_STALE = "delete from user_session "
            + "where expires_at < ? or revoked_at < ? order by id limit ?";

    private static final String COUNT_ACTIVE = "select count(*) from user_session "
            + "where user_id = ? and revoked_at is null and expires_at > ? and idle_expires_at > ?";

    private final JdbcTemplate jdbcTemplate;

    public JdbcSessionRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public void create(SessionCreation creation) {
        jdbcTemplate.update(INSERT_SESSION, statement -> {
            statement.setString(1, creation.sessionHash());
            statement.setLong(2, creation.userId());
            statement.setObject(3, utc(creation.createdAt()));
            statement.setObject(4, utc(creation.createdAt()));
            statement.setObject(5, utc(creation.idleExpiresAt()));
            statement.setObject(6, utc(creation.expiresAt()));
        });
    }

    @Override
    public Optional<SessionRecord> findByHash(String sessionHash) {
        return jdbcTemplate.query(SELECT_JOIN_USER, this::mapJoinedRow, sessionHash)
                .stream().findFirst();
    }

    @Override
    public int touch(String sessionHash, Instant now, Instant newIdleExpiresAt, Instant activityCutoff) {
        return jdbcTemplate.update(TOUCH_SESSION, statement -> {
            statement.setObject(1, utc(now));
            statement.setObject(2, utc(newIdleExpiresAt));
            statement.setString(3, sessionHash);
            statement.setObject(4, utc(now));
            statement.setObject(5, utc(now));
            statement.setObject(6, utc(activityCutoff));
        });
    }

    @Override
    public int revokeByHash(String sessionHash, String reason, Instant now) {
        return jdbcTemplate.update(REVOKE_BY_HASH, statement -> {
            statement.setObject(1, utc(now));
            statement.setString(2, reason);
            statement.setString(3, sessionHash);
        });
    }

    @Override
    public List<String> revokeAllForUser(long userId, String reason, Instant now) {
        List<String> hashes = jdbcTemplate.queryForList(SELECT_ACTIVE_HASHES, String.class, userId);
        jdbcTemplate.update(REVOKE_ALL_FOR_USER, statement -> {
            statement.setObject(1, utc(now));
            statement.setString(2, reason);
            statement.setLong(3, userId);
        });
        return hashes;
    }

    @Override
    public int deleteStale(Instant cutoff, int batchSize) {
        return jdbcTemplate.update(DELETE_STALE, statement -> {
            statement.setObject(1, utc(cutoff));
            statement.setObject(2, utc(cutoff));
            statement.setInt(3, batchSize);
        });
    }

    @Override
    public boolean hasActiveSession(long userId, Instant now) {
        Integer count = jdbcTemplate.queryForObject(COUNT_ACTIVE, Integer.class,
                userId, utc(now), utc(now));
        return count != null && count > 0;
    }

    private SessionRecord mapJoinedRow(ResultSet resultSet, int rowNumber) throws SQLException {
        String roleCode = resultSet.getString("role");
        Role role = Role.fromClaim(roleCode)
                .orElseThrow(() -> new IllegalStateException("Unsupported role stored for user"));
        LocalDateTime lockedUntilLocal = resultSet.getObject("locked_until", LocalDateTime.class);
        Instant lockedUntil = lockedUntilLocal == null ? null : lockedUntilLocal.toInstant(ZoneOffset.UTC);
        UserAccount user = new UserAccount(
                resultSet.getLong("u_id"),
                resultSet.getString("username"),
                resultSet.getString("password_hash"),
                resultSet.getString("display_name"),
                role,
                resultSet.getString("workshop"),
                resultSet.getBoolean("enabled"),
                resultSet.getInt("failed_login_count"),
                lockedUntil);
        return new SessionRecord(
                resultSet.getString("session_hash"),
                resultSet.getLong("user_id"),
                instant(resultSet, "created_at"),
                instant(resultSet, "last_seen_at"),
                instant(resultSet, "idle_expires_at"),
                instant(resultSet, "expires_at"),
                instant(resultSet, "revoked_at"),
                resultSet.getString("revoke_reason"),
                user);
    }

    private static Instant instant(ResultSet resultSet, String column) throws SQLException {
        LocalDateTime value = resultSet.getObject(column, LocalDateTime.class);
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
    }

    private static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}