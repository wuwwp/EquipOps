package com.equipops.identity;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import com.equipops.shared.security.Role;

@Repository
public class JdbcUserRepository implements UserRepository {

    private static final String SELECT_COLUMNS = "id, username, password_hash, display_name, role, workshop, "
            + "enabled, failed_login_count, locked_until";
    private static final String SELECT_BY_USERNAME_FOR_UPDATE = "select " + SELECT_COLUMNS
            + " from `user` where username = ? for update";
    private static final String SELECT_BY_ID = "select " + SELECT_COLUMNS + " from `user` where id = ?";
    private static final String SELECT_BY_ID_FOR_UPDATE = "select " + SELECT_COLUMNS
            + " from `user` where id = ? for update";
    private static final String UPDATE_ACCESS = "update `user` set role = ?, workshop = ?, enabled = ? where id = ?";
    private static final String UPDATE_PASSWORD_HASH = "update `user` set password_hash = ? where id = ?";
    private static final String SELECT_ENABLED_TECHNICIANS = "select id, display_name, workshop, enabled "
            + "from `user` where role = 'technician' and enabled = 1 order by id asc";
    private static final String UPDATE_LOGIN_FAILURE = "update `user` set failed_login_count = ?, locked_until = ? "
            + "where id = ?";
    private static final String UPDATE_LOGIN_SUCCESS = "update `user` set failed_login_count = 0, locked_until = null, "
            + "last_login_at = ? where id = ?";

    private final JdbcTemplate jdbcTemplate;

    public JdbcUserRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public Optional<UserAccount> findByUsernameForUpdate(String username) {
        return jdbcTemplate.query(SELECT_BY_USERNAME_FOR_UPDATE, this::mapRow, username).stream().findFirst();
    }

    @Override
    public Optional<UserAccount> findById(long id) {
        return jdbcTemplate.query(SELECT_BY_ID, this::mapRow, id).stream().findFirst();
    }

    @Override
    public Optional<UserAccount> findByIdForUpdate(long id) {
        return jdbcTemplate.query(SELECT_BY_ID_FOR_UPDATE, this::mapRow, id).stream().findFirst();
    }

    @Override
    public void updateAccess(long userId, Role role, String workshop, boolean enabled) {
        jdbcTemplate.update(UPDATE_ACCESS, statement -> {
            statement.setString(1, role.code());
            if (workshop == null) {
                statement.setNull(2, Types.VARCHAR);
            } else {
                statement.setString(2, workshop);
            }
            statement.setBoolean(3, enabled);
            statement.setLong(4, userId);
        });
    }

    @Override
    public void updatePasswordHash(long userId, String passwordHash) {
        jdbcTemplate.update(UPDATE_PASSWORD_HASH, passwordHash, userId);
    }

    @Override
    public List<TechnicianSummary> findEnabledTechnicians() {
        return jdbcTemplate.query(SELECT_ENABLED_TECHNICIANS, (resultSet, rowNumber) ->
                new TechnicianSummary(
                        resultSet.getLong("id"),
                        resultSet.getString("display_name"),
                        resultSet.getString("workshop"),
                        resultSet.getBoolean("enabled")));
    }

    @Override
    public void updateLoginFailure(long userId, int failedLoginCount, Instant lockedUntil) {
        jdbcTemplate.update(UPDATE_LOGIN_FAILURE, statement -> {
            statement.setInt(1, failedLoginCount);
            if (lockedUntil == null) {
                statement.setNull(2, Types.TIMESTAMP);
            } else {
                statement.setObject(2, LocalDateTime.ofInstant(lockedUntil, ZoneOffset.UTC));
            }
            statement.setLong(3, userId);
        });
    }

    @Override
    public void updateLoginSuccess(long userId, Instant loginAt) {
        jdbcTemplate.update(UPDATE_LOGIN_SUCCESS, statement -> {
            statement.setObject(1, LocalDateTime.ofInstant(loginAt, ZoneOffset.UTC));
            statement.setLong(2, userId);
        });
    }

    private UserAccount mapRow(ResultSet resultSet, int rowNumber) throws SQLException {
        String roleCode = resultSet.getString("role");
        Role role = Role.fromClaim(roleCode)
                .orElseThrow(() -> new IllegalStateException("Unsupported role stored for user"));
        LocalDateTime lockedUntilLocal = resultSet.getObject("locked_until", LocalDateTime.class);
        Instant lockedUntil = lockedUntilLocal == null ? null : lockedUntilLocal.toInstant(ZoneOffset.UTC);
        return new UserAccount(
                resultSet.getLong("id"),
                resultSet.getString("username"),
                resultSet.getString("password_hash"),
                resultSet.getString("display_name"),
                role,
                resultSet.getString("workshop"),
                resultSet.getBoolean("enabled"),
                resultSet.getInt("failed_login_count"),
                lockedUntil);
    }
}
