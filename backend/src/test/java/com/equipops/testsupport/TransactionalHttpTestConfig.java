package com.equipops.testsupport;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/**
 * In-memory test wiring for HTTP tests whose scenarios verify transactional
 * rollback of inventory rows and audit entries. Same beans as
 * {@link QueryIntegrationTestConfig}, with the transaction runner registering
 * both transactional resources.
 */
@TestConfiguration(proxyBeanMethods = false)
public class TransactionalHttpTestConfig extends InMemoryIntegrationTestConfig {

    @Bean
    @Primary
    TestTransactionRunner testTransactionRunner(InMemoryInventoryRepository inventoryRepository,
                                                RecordingAuditRecorder auditRecorder) {
        return new TestTransactionRunner(inventoryRepository, auditRecorder);
    }
}
