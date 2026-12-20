package com.equipops.shared.idempotency;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

class IdempotencyCollationMigrationTest {

    @Test
    void v2MigrationSwitchesIdempotencyIdentityColumnsToAsciiBinary() throws Exception {
        ClassPathResource resource = new ClassPathResource(
                "db/migration/V2__idempotency_ascii_binary.sql");
        assertThat(resource.exists()).isTrue();
        String sql = new String(resource.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

        assertThat(sql).contains("alter table idempotency_record");
        assertThat(sql).contains("modify column endpoint varchar(255) character set ascii collate ascii_bin not null");
        assertThat(sql).contains("modify column idempotency_key varchar(64) character set ascii collate ascii_bin not null");
        assertThat(sql).contains("modify column owner_token varchar(64) character set ascii collate ascii_bin not null");
    }
}
