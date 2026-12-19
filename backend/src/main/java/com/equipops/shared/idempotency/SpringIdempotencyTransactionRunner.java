package com.equipops.shared.idempotency;

import java.util.function.Supplier;

import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

public class SpringIdempotencyTransactionRunner implements IdempotencyTransactionRunner {

    private final TransactionTemplate transactionTemplate;

    public SpringIdempotencyTransactionRunner(PlatformTransactionManager transactionManager) {
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.transactionTemplate.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.transactionTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRED);
    }

    @Override
    public <T> T inReadCommitted(Supplier<T> work) {
        return transactionTemplate.execute(status -> work.get());
    }
}
