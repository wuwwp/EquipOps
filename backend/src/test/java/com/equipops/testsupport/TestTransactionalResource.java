package com.equipops.testsupport;

/**
 * Minimal snapshot/rollback hook for in-memory repositories used inside the
 * test transaction runner.
 */
public interface TestTransactionalResource {

    Object snapshot();

    void restore(Object snapshot);
}
