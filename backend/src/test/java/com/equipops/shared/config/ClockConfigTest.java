package com.equipops.shared.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

class ClockConfigTest {

    @Test
    void providesUtcSystemClockByDefault() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext(ClockConfig.class)) {
            Clock clock = context.getBean(Clock.class);
            assertThat(clock.getZone()).isEqualTo(ZoneOffset.UTC);
        }
    }

    @Test
    void testsCanInjectAFixedClock() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.register(ClockConfig.class, FixedClockConfig.class);
            context.refresh();

            Clock clock = context.getBean(Clock.class);
            assertThat(clock.instant()).isEqualTo(Instant.parse("2026-12-17T01:00:00Z"));
            assertThat(clock.getZone()).isEqualTo(ZoneOffset.ofHours(8));
        }
    }

    @Configuration
    static class FixedClockConfig {

        @Bean
        @Primary
        Clock fixedClock() {
            return Clock.fixed(Instant.parse("2026-12-17T01:00:00Z"), ZoneOffset.ofHours(8));
        }
    }
}
