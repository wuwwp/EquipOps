package com.equipops.testsupport;

import java.time.Instant;
import java.time.ZoneOffset;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

@TestConfiguration(proxyBeanMethods = false)
abstract class InMemoryIntegrationTestConfig {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");

    @Bean
    @Primary
    MutableClock mutableClock() {
        return new MutableClock(T0, ZoneOffset.UTC);
    }

    @Bean
    @Primary
    InMemoryCatalogRepository inMemoryCatalogRepository() {
        return new InMemoryCatalogRepository();
    }

    @Bean
    @Primary
    InMemoryUserRepository inMemoryUserRepository() {
        return new InMemoryUserRepository();
    }

    @Bean
    @Primary
    InMemoryTelemetryRepository inMemoryTelemetryRepository(
            InMemoryIntakeRepository inMemoryIntakeRepository) {
        return new InMemoryTelemetryRepository(inMemoryIntakeRepository);
    }

    @Bean
    @Primary
    InMemoryWorkOrderRepository inMemoryWorkOrderRepository() {
        return new InMemoryWorkOrderRepository();
    }

    @Bean
    @Primary
    InMemoryIntakeRepository inMemoryIntakeRepository() {
        return new InMemoryIntakeRepository();
    }

    @Bean
    @Primary
    InMemoryDowntimeRepository inMemoryDowntimeRepository(
            InMemoryWorkOrderRepository workOrderRepository,
            InMemoryCatalogRepository catalogRepository) {
        return new InMemoryDowntimeRepository(workOrderRepository, catalogRepository);
    }

    @Bean
    @Primary
    InMemoryPermitRepository inMemoryPermitRepository(InMemoryWorkOrderRepository workOrderRepository,
                                                      InMemoryCatalogRepository catalogRepository) {
        return new InMemoryPermitRepository(workOrderRepository, catalogRepository);
    }

    @Bean
    @Primary
    InMemoryRepairRepository inMemoryRepairRepository() {
        return new InMemoryRepairRepository();
    }

    @Bean
    @Primary
    InMemoryInventoryRepository inMemoryInventoryRepository() {
        return new InMemoryInventoryRepository();
    }

    @Bean
    @Primary
    RecordingAuditRecorder recordingAuditRecorder() {
        return new RecordingAuditRecorder();
    }

    @Bean
    @Primary
    InMemoryIdempotencyStore inMemoryIdempotencyStore() {
        return new InMemoryIdempotencyStore();
    }

    @Bean
    @Primary
    InMemoryWorkOrderQueryRepository inMemoryWorkOrderQueryRepository(
            InMemoryWorkOrderRepository workOrderRepository,
            InMemoryCatalogRepository catalogRepository,
            InMemoryInventoryRepository inventoryRepository) {
        return new InMemoryWorkOrderQueryRepository(
                workOrderRepository, catalogRepository, inventoryRepository);
    }

    @Bean
    @Primary
    InMemoryAuditLogQueryRepository inMemoryAuditLogQueryRepository(
            RecordingAuditRecorder recordingAuditRecorder) {
        return new InMemoryAuditLogQueryRepository(recordingAuditRecorder);
    }
}
