package com.equipops.shared.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import java.time.Clock;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.BeanCreationException;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import com.equipops.testsupport.NoOpTransactionManager;
import com.equipops.testsupport.TestTransactionRunner;

import tools.jackson.databind.json.JsonMapper;

class IdempotencyConfigTest {

    @Test
    void productionConfigFailsFastWhenNoTransactionManagerExists() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            registerCommon(context);
            context.register(IdempotencyConfig.class);

            assertThatThrownBy(context::refresh)
                    .isInstanceOf(BeanCreationException.class)
                    .satisfies(thrown -> {
                        Throwable root = thrown;
                        while (root.getCause() != null) {
                            root = root.getCause();
                        }
                        assertThat(root)
                                .isInstanceOf(IllegalStateException.class)
                                .hasMessageContaining("PlatformTransactionManager")
                                .hasMessageContaining("TestTransactionRunner");
                    });
        }
    }

    @Test
    void productionConfigCreatesSpringRunnerWhenTransactionManagerExists() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            registerCommon(context);
            context.registerBean(PlatformTransactionManager.class, NoOpTransactionManager::new);
            context.register(IdempotencyConfig.class);
            context.refresh();

            assertThat(context.getBean(IdempotencyTransactionRunner.class))
                    .isInstanceOf(SpringIdempotencyTransactionRunner.class);
            assertThat(context.getBean(IdempotentCommandExecutor.class)).isNotNull();
        }
    }

    @Test
    void explicitPrimaryTestRunnerAllowsContextWithoutTransactionManager() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            registerCommon(context);
            IdempotencyTransactionRunner testRunner = new TestTransactionRunner();
            context.registerBean("testTransactionRunner", IdempotencyTransactionRunner.class,
                    () -> testRunner, definition -> definition.setPrimary(true));
            context.register(IdempotencyConfig.class);
            context.refresh();

            assertThat(context.getBean(IdempotencyTransactionRunner.class))
                    .isInstanceOf(TestTransactionRunner.class);
            assertThat(context.getBean(IdempotentCommandExecutor.class)).isNotNull();
        }
    }

    private static void registerCommon(AnnotationConfigApplicationContext context) {
        context.registerBean(JdbcTemplate.class, () -> mock(JdbcTemplate.class));
        context.registerBean(JsonMapper.class, () -> JsonMapper.builder().build());
        context.registerBean(Clock.class, Clock::systemUTC);
    }
}
