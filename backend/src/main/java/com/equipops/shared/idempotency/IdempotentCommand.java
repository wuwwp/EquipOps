package com.equipops.shared.idempotency;

@FunctionalInterface
public interface IdempotentCommand<T> {

    CommandResult<T> execute(IdempotencyContext context);
}
