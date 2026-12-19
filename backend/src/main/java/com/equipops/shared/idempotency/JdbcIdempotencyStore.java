package com.equipops.shared.idempotency;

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

/**
 * MySQL implementation of the idempotency record store. Claim/complete/delete
 * operations use unique-key and conditional-update fencing so the business
 * transaction can own the completion update.
 */
public class JdbcIdempotencyStore implements IdempotencyStore {

    private static final String COLUMNS = "id, actor_id, endpoint, idempotency_key, request_hash, state, "
            + "owner_token, lease_expires_at, response_status, response_body, resource_id, created_at, "
            + "completed_at, expires_at";
    private static final String SELECT_BY_SCOPE = "select " + COLUMNS
            + " from idempotency_record where actor_id = ? and endpoint = ? and idempotency_key = ?";
    private static final String INSERT_PROCESSING = "insert into idempotency_record "
            + "(actor_id, endpoint, idempotency_key, request_hash, state, owner_token, lease_expires_at, "
            + "created_at, expires_at) values (?, ?, ?, ?, 'processing', ?, ?, ?, ?)";
    private static final String DELETE_EXPIRED = "delete from idempotency_record "
            + "where id = ? and expires_at <= ?";
    private static final String TAKE_OVER = "update idempotency_record set owner_token = ?, lease_expires_at = ? "
            + "where actor_id = ? and endpoint = ? and idempotency_key = ? "
            + "and state = 'processing' and lease_expires_at < ?";
    private static final String COMPLETE = "update idempotency_record "
            + "set state = 'completed', response_status = ?, response_body = ?, completed_at = ? "
            + "where actor_id = ? and endpoint = ? and idempotency_key = ? "
            + "and state = 'processing' and owner_token = ?";
    private static final String DELETE_PROCESSING = "delete from idempotency_record "
            + "where actor_id = ? and endpoint = ? and idempotency_key = ? "
            + "and state = 'processing' and owner_token = ?";

    private final JdbcTemplate jdbcTemplate;

    public JdbcIdempotencyStore(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public IdempotencyClaimResult claim(IdempotencyClaimRequest request) {
        for (int attempt = 0; attempt < IdempotencyConstants.MAX_CLAIM_ATTEMPTS; attempt++) {
            Optional<IdempotencyRecord> existing = findByScope(
                    request.actorId(), request.endpoint(), request.idempotencyKey());
            if (existing.isPresent()) {
                IdempotencyRecord record = existing.get();
                if (record.isExpiredAt(request.now())) {
                    if (deleteExpired(record.id(), request.now())) {
                        continue;
                    }
                    continue;
                }
                if (!record.requestHash().equals(request.requestHash())) {
                    return IdempotencyClaimResult.conflict();
                }
                if (record.isCompleted()) {
                    return IdempotencyClaimResult.replay(record);
                }
                if (!record.isLeaseExpiredAt(request.now())) {
                    return IdempotencyClaimResult.inProgress();
                }
                if (takeOver(request)) {
                    IdempotencyRecord takenOver = new IdempotencyRecord(
                            record.id(),
                            record.actorId(),
                            record.endpoint(),
                            record.idempotencyKey(),
                            record.requestHash(),
                            record.state(),
                            request.ownerToken(),
                            request.leaseExpiresAt(),
                            record.responseStatus(),
                            record.responseBody(),
                            record.resourceId(),
                            record.createdAt(),
                            record.completedAt(),
                            record.expiresAt());
                    return IdempotencyClaimResult.owned(takenOver);
                }
                continue;
            }

            try {
                long id = insertProcessing(request);
                IdempotencyRecord created = new IdempotencyRecord(
                        id,
                        request.actorId(),
                        request.endpoint(),
                        request.idempotencyKey(),
                        request.requestHash(),
                        "processing",
                        request.ownerToken(),
                        request.leaseExpiresAt(),
                        null,
                        null,
                        null,
                        request.now(),
                        null,
                        request.expiresAt());
                return IdempotencyClaimResult.owned(created);
            } catch (DuplicateKeyException duplicateKeyException) {
                // Another request inserted the same scope; re-read and apply replay/conflict/lease rules.
            }
        }
        throw new IllegalStateException("Unable to claim idempotency record after retries");
    }

    @Override
    public boolean complete(long actorId,
                            String endpoint,
                            String idempotencyKey,
                            String ownerToken,
                            int responseStatus,
                            String responseBody,
                            Instant completedAt) {
        int updated = jdbcTemplate.update(COMPLETE, statement -> {
            statement.setInt(1, responseStatus);
            if (responseBody == null) {
                statement.setNull(2, Types.VARCHAR);
            } else {
                statement.setString(2, responseBody);
            }
            statement.setObject(3, toLocalDateTime(completedAt));
            statement.setLong(4, actorId);
            statement.setString(5, endpoint);
            statement.setString(6, idempotencyKey);
            statement.setString(7, ownerToken);
        });
        return updated == 1;
    }

    @Override
    public boolean deleteProcessing(long actorId, String endpoint, String idempotencyKey, String ownerToken) {
        int deleted = jdbcTemplate.update(DELETE_PROCESSING,
                actorId, endpoint, idempotencyKey, ownerToken);
        return deleted == 1;
    }

    @Override
    public Optional<IdempotencyRecord> findByScope(long actorId, String endpoint, String idempotencyKey) {
        List<IdempotencyRecord> rows = jdbcTemplate.query(SELECT_BY_SCOPE, this::mapRecord,
                actorId, endpoint, idempotencyKey);
        return rows.stream().findFirst();
    }

    private long insertProcessing(IdempotencyClaimRequest request) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbcTemplate.update(connection -> {
            PreparedStatement statement = connection.prepareStatement(INSERT_PROCESSING, Statement.RETURN_GENERATED_KEYS);
            statement.setLong(1, request.actorId());
            statement.setString(2, request.endpoint());
            statement.setString(3, request.idempotencyKey());
            statement.setString(4, request.requestHash());
            statement.setString(5, request.ownerToken());
            statement.setObject(6, toLocalDateTime(request.leaseExpiresAt()));
            statement.setObject(7, toLocalDateTime(request.now()));
            statement.setObject(8, toLocalDateTime(request.expiresAt()));
            return statement;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("Failed to obtain idempotency record id");
        }
        return key.longValue();
    }

    private boolean deleteExpired(long recordId, Instant now) {
        int deleted = jdbcTemplate.update(DELETE_EXPIRED, recordId, toLocalDateTime(now));
        return deleted == 1;
    }

    private boolean takeOver(IdempotencyClaimRequest request) {
        int updated = jdbcTemplate.update(TAKE_OVER, statement -> {
            statement.setString(1, request.ownerToken());
            statement.setObject(2, toLocalDateTime(request.leaseExpiresAt()));
            statement.setLong(3, request.actorId());
            statement.setString(4, request.endpoint());
            statement.setString(5, request.idempotencyKey());
            statement.setObject(6, toLocalDateTime(request.now()));
        });
        return updated == 1;
    }

    private IdempotencyRecord mapRecord(java.sql.ResultSet resultSet, int rowNumber) throws java.sql.SQLException {
        return new IdempotencyRecord(
                resultSet.getLong("id"),
                resultSet.getLong("actor_id"),
                resultSet.getString("endpoint"),
                resultSet.getString("idempotency_key"),
                resultSet.getString("request_hash"),
                resultSet.getString("state"),
                resultSet.getString("owner_token"),
                toInstant(resultSet.getObject("lease_expires_at", LocalDateTime.class)),
                resultSet.getObject("response_status", Integer.class),
                resultSet.getString("response_body"),
                resultSet.getObject("resource_id", Long.class),
                toInstant(resultSet.getObject("created_at", LocalDateTime.class)),
                toInstant(resultSet.getObject("completed_at", LocalDateTime.class)),
                toInstant(resultSet.getObject("expires_at", LocalDateTime.class)));
    }

    private static LocalDateTime toLocalDateTime(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private static Instant toInstant(LocalDateTime value) {
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
    }
}
