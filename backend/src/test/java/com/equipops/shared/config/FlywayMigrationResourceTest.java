package com.equipops.shared.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

class FlywayMigrationResourceTest {

    @Test
    void skeletonMigrationIsPresentOnClasspath() throws Exception {
        ClassPathResource resource = new ClassPathResource("db/migration/V0__skeleton_bootstrap.sql");

        assertThat(resource.exists()).isTrue();
        String sql = new String(resource.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(sql).containsIgnoringCase("select 1");
    }
}
