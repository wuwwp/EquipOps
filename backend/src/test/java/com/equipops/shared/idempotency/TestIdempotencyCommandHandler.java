package com.equipops.shared.idempotency;

import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Test-only command handler demonstrating the reusable executor without
 * exposing any business HTTP route.
 */
public final class TestIdempotencyCommandHandler implements IdempotentCommand<Map<String, Object>> {

    private final Consumer<IdempotencyContext> effect;
    private final AtomicInteger executions = new AtomicInteger();
    private final Queue<Function<IdempotencyContext, CommandResult<Map<String, Object>>>> behaviors =
            new ConcurrentLinkedQueue<>();

    public TestIdempotencyCommandHandler(Consumer<IdempotencyContext> effect) {
        this.effect = effect;
    }

    public TestIdempotencyCommandHandler enqueue(
            Function<IdempotencyContext, CommandResult<Map<String, Object>>> behavior) {
        behaviors.add(behavior);
        return this;
    }

    public TestIdempotencyCommandHandler enqueueSuccess(int status, Map<String, Object> body) {
        return enqueue(context -> new CommandResult<>(status, body));
    }

    public TestIdempotencyCommandHandler enqueueFailure(int status, Map<String, Object> body) {
        return enqueue(context -> new CommandResult<>(status, body));
    }

    public TestIdempotencyCommandHandler enqueueThrow(RuntimeException exception) {
        return enqueue(context -> {
            throw exception;
        });
    }

    public int executions() {
        return executions.get();
    }

    @Override
    public CommandResult<Map<String, Object>> execute(IdempotencyContext context) {
        executions.incrementAndGet();
        effect.accept(context);
        Function<IdempotencyContext, CommandResult<Map<String, Object>>> behavior = behaviors.poll();
        if (behavior == null) {
            return new CommandResult<>(200, Map.of("ok", true, "endpoint", context.endpoint()));
        }
        return behavior.apply(context);
    }
}
