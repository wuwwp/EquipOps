package com.equipops.shared.idempotency;

import java.time.Clock;
import java.util.function.Supplier;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import tools.jackson.databind.json.JsonMapper;

/**
 * Wires the reusable idempotency executor for write controllers. Slice tests
 * that exclude the datasource can override the store/runner with @Primary
 * beans; when no transaction manager exists the runner falls back to direct
 * execution so non-database contexts can still start.
 */
@Configuration
public class IdempotencyConfig {

    @Bean
    public IdempotencyStore idempotencyStore(JdbcTemplate jdbcTemplate) {
        return new JdbcIdempotencyStore(jdbcTemplate);
    }

    @Bean
    public IdempotencyTransactionRunner idempotencyTransactionRunner(
            ObjectProvider<PlatformTransactionManager> transactionManagers) {
        PlatformTransactionManager transactionManager = transactionManagers.getIfAvailable();
        if (transactionManager == null) {
            return new DirectIdempotencyTransactionRunner();
        }
        return new SpringIdempotencyTransactionRunner(transactionManager);
    }

    @Bean
    public IdempotentCommandExecutor idempotentCommandExecutor(IdempotencyStore idempotencyStore,
                                                               IdempotencyTransactionRunner transactionRunner,
                                                               JsonMapper jsonMapper,
                                                               Clock clock) {
        return new IdempotentCommandExecutor(idempotencyStore, transactionRunner, jsonMapper, clock);
    }

    private static final class DirectIdempotencyTransactionRunner implements IdempotencyTransactionRunner {

        @Override
        public <T> T inReadCommitted(Supplier<T> work) {
            return work.get();
        }
    }
}
