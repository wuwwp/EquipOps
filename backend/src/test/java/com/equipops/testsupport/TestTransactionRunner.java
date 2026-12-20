package com.equipops.testsupport;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import com.equipops.shared.idempotency.IdempotencyTransactionRunner;

/**
 * Test transaction boundary with per-thread pending effects: effects are
 * merged into committed state only when work returns normally. Registered
 * transactional resources are snapshotted/restored so in-memory state also
 * rolls back on exceptions.
 */
public class TestTransactionRunner implements IdempotencyTransactionRunner {

    private final ThreadLocal<Map<String, Integer>> pending = new ThreadLocal<>();
    private final Map<String, Integer> committed = new ConcurrentHashMap<>();
    private final List<TestTransactionalResource> resources;
    private final Object resourceLock = new Object();

    public TestTransactionRunner() {
        this.resources = List.of();
    }

    public TestTransactionRunner(TestTransactionalResource... resources) {
        this.resources = List.of(resources);
    }

    @Override
    public <T> T inReadCommitted(Supplier<T> work) {
        if (resources.isEmpty()) {
            return runTransaction(work);
        }
        synchronized (resourceLock) {
            return runTransaction(work);
        }
    }

    private <T> T runTransaction(Supplier<T> work) {
        if (pending.get() != null) {
            throw new IllegalStateException("Nested transactions are not supported in this test runner");
        }
        List<Object> snapshots = resources.stream().map(TestTransactionalResource::snapshot).toList();
        pending.set(new HashMap<>());
        try {
            T result = work.get();
            merge(pending.get());
            return result;
        } catch (RuntimeException | Error exception) {
            for (int index = resources.size() - 1; index >= 0; index--) {
                resources.get(index).restore(snapshots.get(index));
            }
            throw exception;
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
