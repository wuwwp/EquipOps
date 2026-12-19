package com.equipops.bootstrap;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

class CoreSchemaMigrationTest {

    private static final List<String> CORE_TABLES = List.of(
            "workshop", "equipment_type", "fault_type", "user", "equipment", "qr_token",
            "equipment_event", "work_order", "work_order_source_event", "work_order_status_history",
            "work_order_pause", "repair_cycle", "repair_record", "acceptance_record",
            "work_order_no_seq", "safety_permit", "safety_permit_check", "spare_part",
            "spare_part_reservation", "stock_movement", "downtime", "downtime_work_order",
            "idempotency_record", "audit_log");

    private static final List<String> DEFERRED_TABLES = List.of(
            "attachment", "work_order_transfer", "work_order_correction",
            "notification", "agent_run", "agent_review", "agent_review_history");

    @Test
    void coreSchemaDeclaresAll24CoreTablesAndNoDeferredTables() throws Exception {
        ClassPathResource resource = new ClassPathResource("db/migration/V1__core_schema.sql");
        assertThat(resource.exists()).isTrue();
        String sql = new String(resource.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

        assertThat(countOccurrences(sql, "create table ")).isEqualTo(24);
        for (String table : CORE_TABLES) {
            if (table.equals("user")) {
                assertThat(sql).contains("create table `user`");
            } else {
                assertThat(sql).contains("create table " + table + " (");
            }
        }
        for (String deferred : DEFERRED_TABLES) {
            assertThat(sql).doesNotContain("create table " + deferred);
            assertThat(sql).doesNotContain("`" + deferred + "`");
        }
    }

    @Test
    void coreSchemaContainsFrozenGeneratedColumnsAndKeyConstraints() throws Exception {
        ClassPathResource resource = new ClassPathResource("db/migration/V1__core_schema.sql");
        String sql = new String(resource.getInputStream().readAllBytes(), StandardCharsets.UTF_8);

        assertThat(sql).contains("active_dedup_key varchar(128) generated always as");
        assertThat(sql).contains("active_equipment_id bigint generated always as");
        assertThat(sql).contains("active_primary_downtime_id bigint generated always as");
        assertThat(sql).contains("available_quantity decimal(12,2) generated always as");
        assertThat(sql).contains("unique key uk_work_order_active_dedup_key");
        assertThat(sql).contains("unique key uk_qr_token_active_equipment");
        assertThat(sql).contains("unique key uk_downtime_active_equipment");
        assertThat(sql).contains("unique key uk_downtime_work_order_primary");
        assertThat(sql).contains("unique key uk_safety_permit_work_order_version");
        assertThat(sql).contains("unique key uk_repair_cycle_work_order_cycle");
        assertThat(sql).contains("unique key uk_idempotency_scope");
        assertThat(sql).contains("constraint chk_spare_part_returned_le_issued");
        assertThat(sql).contains("constraint chk_reservation_returned_le_issued");
        assertThat(sql).contains("constraint chk_acceptance_record_rework_reason");
        assertThat(sql).contains("response_sla_result varchar(16) not null default 'pending'");
        assertThat(sql).contains("resolve_sla_result varchar(16) not null default 'pending'");
    }

    private static int countOccurrences(String source, String token) {
        int count = 0;
        int index = 0;
        while ((index = source.indexOf(token, index)) >= 0) {
            count++;
            index += token.length();
        }
        return count;
    }
}
