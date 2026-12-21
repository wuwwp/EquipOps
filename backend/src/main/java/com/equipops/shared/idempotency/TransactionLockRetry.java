package com.equipops.shared.idempotency;

import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;

import com.equipops.shared.web.ApiException;

/**
 * Shared retry policy for MySQL deadlock (1213) / lock-wait timeout (1205)
 * failures. Each attempt runs the whole READ_COMMITTED transaction again after
 * rollback; retries are bounded to two (three attempts in total).
 */
public final class TransactionLockRetry {

    public static final int MAX_LOCK_RETRIES = 2;
    private static final int MYSQL_DEADLOCK = 1213;
    private static final int MYSQL_LOCK_WAIT_TIMEOUT = 1205;
    private static final Logger log = LoggerFactory.getLogger(TransactionLockRetry.class);

    private TransactionLockRetry() {
    }

    public record Attempt<T>(T value, RuntimeException exhaustedFailure, int attempts) {

        public boolean exhausted() {
            return exhaustedFailure != null;
        }
    }

    /**
     * Runs the whole transaction repeatedly when it fails with a retryable
     * MySQL lock failure. Non-lock failures propagate immediately. When retries
     * are exhausted the last lock failure is returned in {@link Attempt} so
     * callers can apply their own cleanup semantics before throwing 409.
     */
    public static <T> Attempt<T> inReadCommitted(IdempotencyTransactionRunner transactionRunner,
                                                 Supplier<T> work,
                                                 String operation) {
        int retries = 0;
        while (true) {
            try {
                return new Attempt<>(transactionRunner.inReadCommitted(work), null, retries + 1);
            } catch (RuntimeException exception) {
                if (!isRetryableLockFailure(exception)) {
                    throw exception;
                }
                if (retries < MAX_LOCK_RETRIES) {
                    retries++;
                    log.warn("Retrying transaction after lock failure "
                                    + "[operation={} attempt={}/{}]",
                            operation, retries, MAX_LOCK_RETRIES);
                    continue;
                }
                log.error("Transaction lock retries exhausted [operation={} attempts={}]",
                        operation, retries + 1, exception);
                return new Attempt<>(null, exception, retries + 1);
            }
        }
    }

    /**
     * Runs the whole transaction with lock retry and converts exhausted retries
     * into the shared 409 IDEMPOTENCY_IN_PROGRESS concurrency response.
     */
    public static <T> T inReadCommittedWithRetry(IdempotencyTransactionRunner transactionRunner,
                                                 Supplier<T> work,
                                                 String operation) {
        Attempt<T> attempt = inReadCommitted(transactionRunner, work, operation);
        if (attempt.exhausted()) {
            throw concurrentConflict();
        }
        return attempt.value();
    }

    public static boolean isRetryableLockFailure(Throwable throwable) {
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

    public static ApiException concurrentConflict() {
        return new ApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_IN_PROGRESS",
                "数据库并发冲突，请稍后重试", Map.of(), null);
    }
}
