package com.equipops.testsupport;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import com.equipops.shared.idempotency.IdempotencyTransactionRunner;

/**
 * Test transaction boundary with per-thread pending effects: effects are
 * merged into committed state only when work returns normally.
 */
public class TestTransactionRunner implements IdempotencyTransactionRunner {

    private final ThreadLocal<Map<String, Integer>> pending = new ThreadLocal<>();
    private final Map<String, Integer> committed = new ConcurrentHashMap<>();

    @Override
    public <T> T inReadCommitted(Supplier<T> work) {
        if (pending.get() != null) {
            throw new IllegalStateException("Nested transactions are not supported in this test runner");
        }
        pending.set(new HashMap<>());
        try {
            T result = work.get();
            merge(pending.get());
            return result;
        } finally {
            pending.remove();
        }
    }

    public void recordEffect(String effect) {
        Map<String, Integer> current = pending.get();
        if (current == null) {
            throw new IllegalStateException("Effects must be recorded inside a transaction");
        }
        current.merge(effect, 1, Integer::sum);
    }

    public int committedCount(String effect) {
        return committed.getOrDefault(effect, 0);
    }

    public int totalCommitted() {
        return committed.values().stream().mapToInt(Integer::intValue).sum();
    }

    public void clear() {
        committed.clear();
        pending.remove();
    }

    private synchronized void merge(Map<String, Integer> effects) {
        effects.forEach((effect, count) -> committed.merge(effect, count, Integer::sum));
    }
}
