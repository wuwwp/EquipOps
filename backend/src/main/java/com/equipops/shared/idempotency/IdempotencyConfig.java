package com.equipops.shared.idempotency;

import java.time.Clock;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import tools.jackson.databind.json.JsonMapper;

/**
 * Wires the reusable idempotency executor for write controllers. Production
 * wiring requires a PlatformTransactionManager and fails fast without it;
 * slice tests explicitly provide their own IdempotencyTransactionRunner bean
 * (for example TestTransactionRunner), so the production runner is never
 * instantiated in those contexts.
 */
@Configuration
public class IdempotencyConfig {

    @Bean
    public IdempotencyStore idempotencyStore(JdbcTemplate jdbcTemplate) {
        return new JdbcIdempotencyStore(jdbcTemplate);
    }

    @Bean
    @Lazy
    public IdempotencyTransactionRunner idempotencyTransactionRunner(
            ObjectProvider<PlatformTransactionManager> transactionManagers) {
        PlatformTransactionManager transactionManager = transactionManagers.getIfAvailable();
        if (transactionManager == null) {
            throw new IllegalStateException(
                    "IdempotencyConfig requires a PlatformTransactionManager bean; production idempotency "
                            + "must run inside a transaction and must not fall back to direct execution. "
                            + "Test configurations must explicitly provide an IdempotencyTransactionRunner "
                            + "bean such as TestTransactionRunner.");
        }
        return new SpringIdempotencyTransactionRunner(transactionManager);
    }

    @Bean
    public IdempotentCommandExecutor idempotentCommandExecutor(
            IdempotencyStore idempotencyStore,
            IdempotencyTransactionRunner transactionRunner,
            JsonMapper jsonMapper,
            Clock clock,
            ObjectProvider<IdempotentReplayGuard> replayGuards) {
        return new IdempotentCommandExecutor(
                idempotencyStore, transactionRunner, jsonMapper, clock,
                () -> IdempotentCommandExecutor.newOwnerToken(),
                replayGuards.getIfAvailable(() -> IdempotentReplayGuard.NOOP));
    }
}
