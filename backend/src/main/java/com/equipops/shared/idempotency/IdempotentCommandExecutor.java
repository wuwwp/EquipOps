package com.equipops.shared.idempotency;

import java.security.SecureRandom;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;

import com.equipops.shared.canonical.CanonicalizationException;
import com.equipops.shared.web.ApiException;

import tools.jackson.databind.json.JsonMapper;

/**
 * Reusable write-command idempotency boundary:
 * claim/replay/conflict/in-progress -> business transaction + owner_token
 * fencing completion -> failure cleanup with owner_token condition.
 */
public class IdempotentCommandExecutor {

    private static final Logger log = LoggerFactory.getLogger(IdempotentCommandExecutor.class);
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final int MAX_LOCK_RETRIES = 2;
    private static final int MYSQL_DEADLOCK = 1213;
    private static final int MYSQL_LOCK_WAIT_TIMEOUT = 1205;

    private final IdempotencyStore store;
    private final IdempotencyTransactionRunner transactionRunner;
    private final JsonMapper jsonMapper;
    private final Clock clock;
    private final Supplier<String> ownerTokenGenerator;

    public IdempotentCommandExecutor(IdempotencyStore store,
                                     IdempotencyTransactionRunner transactionRunner,
                                     JsonMapper jsonMapper,
                                     Clock clock) {
        this(store, transactionRunner, jsonMapper, clock,
                () -> randomOwnerToken(SECURE_RANDOM));
    }

    public IdempotentCommandExecutor(IdempotencyStore store,
                                     IdempotencyTransactionRunner transactionRunner,
                                     JsonMapper jsonMapper,
                                     Clock clock,
                                     Supplier<String> ownerTokenGenerator) {
        this.store = Objects.requireNonNull(store, "store");
        this.transactionRunner = Objects.requireNonNull(transactionRunner, "transactionRunner");
        this.jsonMapper = Objects.requireNonNull(jsonMapper, "jsonMapper");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.ownerTokenGenerator = Objects.requireNonNull(ownerTokenGenerator, "ownerTokenGenerator");
    }

    public <T> IdempotencyResult<T> execute(IdempotencyRequest request,
                                            Class<T> responseType,
                                            IdempotentCommand<T> command) {
        if (request == null) {
            throw ApiException.badRequest("幂等请求不能为空");
        }
        IdempotencyKeys.requireValid(request.idempotencyKey());
        Objects.requireNonNull(responseType, "responseType");
        Objects.requireNonNull(command, "command");

        String requestHash;
        try {
            requestHash = request.requestHash();
        } catch (CanonicalizationException exception) {
            throw ApiException.badRequest("请求参数不合法");
        }

        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        String ownerToken = ownerTokenGenerator.get();
        IdempotencyClaimResult claim = claimWithLockRetry(request, requestHash, now, ownerToken);

        return switch (claim.status()) {
            case CONFLICT -> throw conflict("IDEMPOTENCY_KEY_CONFLICT", "相同 Idempotency-Key 的请求内容不一致");
            case IN_PROGRESS -> throw conflict("IDEMPOTENCY_IN_PROGRESS", "相同 Idempotency-Key 的请求正在处理中");
            case REPLAY -> replay(claim.record(), responseType);
            case OWNED -> executeOwned(request, requestHash, claim.record(), responseType, command);
        };
    }

    private IdempotencyClaimResult claimWithLockRetry(IdempotencyRequest request,
                                                      String requestHash,
                                                      Instant now,
                                                      String ownerToken) {
        IdempotencyClaimRequest claimRequest = new IdempotencyClaimRequest(
                request.actorId(),
                request.endpoint(),
                request.idempotencyKey(),
                requestHash,
                ownerToken,
                now,
                now.plus(IdempotencyConstants.LEASE_DURATION),
                now.plus(IdempotencyConstants.RETENTION_DURATION));
        int retries = 0;
        while (true) {
            try {
                return store.claim(claimRequest);
            } catch (RuntimeException exception) {
                if (!isRetryableLockFailure(exception)) {
                    throw exception;
                }
                if (retries < MAX_LOCK_RETRIES) {
                    retries++;
                    log.warn("Retrying idempotency claim after lock failure "
                                    + "[attempt={}/{} endpoint={} key={} actor_id={}]",
                            retries, MAX_LOCK_RETRIES, request.endpoint(),
                            request.idempotencyKey(), request.actorId());
                    continue;
                }
                log.error("Idempotency claim lock retries exhausted "
                                + "[attempts={} endpoint={} key={} actor_id={}]",
                        retries + 1, request.endpoint(), request.idempotencyKey(),
                        request.actorId(), exception);
                throw conflict("IDEMPOTENCY_IN_PROGRESS", "数据库并发冲突，请稍后重试");
            }
        }
    }

    private <T> IdempotencyResult<T> executeOwned(IdempotencyRequest request,
                                                  String requestHash,
                                                  IdempotencyRecord owned,
                                                  Class<T> responseType,
                                                  IdempotentCommand<T> command) {
        IdempotencyContext context = new IdempotencyContext(
                owned.id(),
                owned.ownerToken(),
                request.actorId(),
                request.endpoint(),
                request.idempotencyKey(),
                requestHash);
        int retries = 0;
        while (true) {
            try {
                CommandResult<T> outcome = transactionRunner.inReadCommitted(() -> {
                    CommandResult<T> commandResult = command.execute(context);
                    if (!commandResult.isSuccess()) {
                        throw new NonSuccessSignal(commandResult);
                    }
                    String responseBody = serializeBody(commandResult.body());
                    Instant completedAt = clock.instant().truncatedTo(ChronoUnit.MILLIS);
                    boolean completed = store.complete(
                            request.actorId(),
                            request.endpoint(),
                            request.idempotencyKey(),
                            owned.ownerToken(),
                            commandResult.status(),
                            responseBody,
                            completedAt);
                    if (!completed) {
                        throw new OwnerLostSignal();
                    }
                    return commandResult;
                });
                return new IdempotencyResult<>(outcome.status(), outcome.body(), false);
            } catch (NonSuccessSignal signal) {
                CleanupOutcome cleanup = cleanupOwnedRecord(request, owned.ownerToken());
                if (cleanup == CleanupOutcome.OWNER_LOST) {
                    throw ownerLost();
                }
                @SuppressWarnings("unchecked")
                CommandResult<T> failure = (CommandResult<T>) signal.result();
                return new IdempotencyResult<>(failure.status(), failure.body(), false);
            } catch (OwnerLostSignal signal) {
                throw ownerLost();
            } catch (RuntimeException exception) {
                if (isRetryableLockFailure(exception)) {
                    if (retries < MAX_LOCK_RETRIES) {
                        retries++;
                        log.warn("Retrying idempotent command transaction after lock failure "
                                        + "[attempt={}/{} endpoint={} key={} actor_id={}]",
                                retries, MAX_LOCK_RETRIES, request.endpoint(),
                                request.idempotencyKey(), request.actorId());
                        continue;
                    }
                    CleanupOutcome cleanup = cleanupOwnedRecord(request, owned.ownerToken());
                    if (cleanup == CleanupOutcome.OWNER_LOST) {
                        throw ownerLost();
                    }
                    log.error("Idempotent command lock retries exhausted "
                                    + "[attempts={} endpoint={} key={} actor_id={} cleanup={}]",
                            retries + 1, request.endpoint(), request.idempotencyKey(),
                            request.actorId(), cleanup);
                    throw conflict("IDEMPOTENCY_IN_PROGRESS", "数据库并发冲突，请稍后重试");
                }
                CleanupOutcome cleanup = cleanupOwnedRecord(request, owned.ownerToken());
                if (cleanup == CleanupOutcome.OWNER_LOST) {
                    throw ownerLost();
                }
                if (cleanup == CleanupOutcome.FAILED) {
                    log.error("Idempotency cleanup after business error did not delete the processing record "
                                    + "[outcome={} endpoint={} key={} actor_id={}]",
                            cleanup, request.endpoint(), request.idempotencyKey(), request.actorId());
                }
                throw exception;
            }
        }
    }

    private static boolean isRetryableLockFailure(Throwable throwable) {
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<Throwable> pending = new ArrayDeque<>();
        pending.add(throwable);
        while (!pending.isEmpty()) {
            Throwable current = pending.removeFirst();
            if (current == null || !visited.add(current)) {
                continue;
            }
            if (current instanceof SQLException sqlException) {
                for (SQLException next = sqlException; next != null; next = next.getNextException()) {
                    int errorCode = next.getErrorCode();
                    if (errorCode == MYSQL_DEADLOCK || errorCode == MYSQL_LOCK_WAIT_TIMEOUT) {
                        return true;
                    }
                    if (next.getCause() != null) {
                        pending.addLast(next.getCause());
                    }
                }
            }
            if (current.getCause() != null) {
                pending.addLast(current.getCause());
            }
        }
        return false;
    }

    private <T> IdempotencyResult<T> replay(IdempotencyRecord record, Class<T> responseType) {
        if (record.responseStatus() == null) {
            throw new IllegalStateException("Completed idempotency record has no response status");
        }
        T body;
        if (record.responseBody() == null) {
            body = null;
        } else {
            body = jsonMapper.readValue(record.responseBody(), responseType);
        }
        return new IdempotencyResult<>(record.responseStatus(), body, true);
    }

    private String serializeBody(Object body) {
        return jsonMapper.writeValueAsString(body);
    }

    private CleanupOutcome cleanupOwnedRecord(IdempotencyRequest request, String ownerToken) {
        int retries = 0;
        while (true) {
            try {
                boolean deleted = store.deleteProcessing(
                        request.actorId(), request.endpoint(), request.idempotencyKey(), ownerToken);
                return deleted ? CleanupOutcome.DELETED : CleanupOutcome.OWNER_LOST;
            } catch (RuntimeException exception) {
                if (isRetryableLockFailure(exception) && retries < MAX_LOCK_RETRIES) {
                    retries++;
                    log.warn("Retrying idempotency cleanup after lock failure "
                                    + "[attempt={}/{} endpoint={} key={} actor_id={}]",
                            retries, MAX_LOCK_RETRIES, request.endpoint(),
                            request.idempotencyKey(), request.actorId());
                    continue;
                }
                log.error("Idempotency cleanup failed "
                                + "[attempts={} endpoint={} key={} actor_id={}]",
                        retries + 1, request.endpoint(), request.idempotencyKey(),
                        request.actorId(), exception);
                return CleanupOutcome.FAILED;
            }
        }
    }

    private static ApiException conflict(String code, String message) {
        return new ApiException(HttpStatus.CONFLICT, code, message, Map.of(), null);
    }

    private static ApiException ownerLost() {
        return conflict("IDEMPOTENCY_OWNER_LOST", "幂等记录所有权已失效");
    }

    public static String newOwnerToken() {
        return randomOwnerToken(SECURE_RANDOM);
    }

    private static String randomOwnerToken(SecureRandom random) {
        byte[] bytes = new byte[16];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private enum CleanupOutcome {
        DELETED,
        OWNER_LOST,
        FAILED
    }

    private static final class NonSuccessSignal extends RuntimeException {

        private final CommandResult<?> result;

        private NonSuccessSignal(CommandResult<?> result) {
            super(null, null, false, false);
            this.result = result;
        }

        private CommandResult<?> result() {
            return result;
        }
    }

    private static final class OwnerLostSignal extends RuntimeException {

        private OwnerLostSignal() {
            super(null, null, false, false);
        }
    }
}
