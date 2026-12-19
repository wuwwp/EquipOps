package com.equipops.shared.idempotency;

import java.util.function.Supplier;

/**
 * Runs the command handler and idempotency completion in one READ_COMMITTED
 * transaction; any RuntimeException rolls the whole transaction back.
 */
@FunctionalInterface
public interface IdempotencyTransactionRunner {

    <T> T inReadCommitted(Supplier<T> work);
}
