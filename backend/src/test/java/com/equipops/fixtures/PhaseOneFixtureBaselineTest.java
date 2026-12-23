package com.equipops.fixtures;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class PhaseOneFixtureBaselineTest {

    private static final Path FIXTURE_DIR = Path.of("..", "tests", "fixtures", "phase1");
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private static final Set<String> FROZEN_AUDIT_ACTIONS = Set.of(
            "auth.login_failed",
            "work_order.created", "work_order.merged", "work_order.dedup_reviewed",
            "work_order.dispatched", "work_order.accepted",
            "work_order.safety_confirmed", "work_order.safety_reviewed",
            "work_order.started", "work_order.paused", "work_order.resumed",
            "work_order.repair_record_saved", "work_order.submitted_for_acceptance",
            "work_order.acceptance_passed", "work_order.acceptance_rejected",
            "work_order.closed", "work_order.cancelled", "work_order.transition_rejected",
            "spare_part.received", "spare_part.reserved", "spare_part.issued",
            "spare_part.returned", "spare_part.released");

    private static final Set<String> WORK_ORDER_STATUSES = Set.of(
            "pending_dispatch", "assigned", "accepted", "in_progress", "paused",
            "pending_acceptance", "returned", "pending_close", "completed", "cancelled");

    @Test
    void fixedClockIsConsistent() throws Exception {
        JsonNode clock = readJson("fixed-clock.json");
        assertThat(OffsetDateTime.parse(clock.get("start_local").stringValue()).toInstant())
                .isEqualTo(OffsetDateTime.parse(clock.get("start_utc").stringValue()).toInstant());
        assertThat(clock.get("fast_forward_supported").booleanValue()).isTrue();
    }

    @Test
    void e2eFixedDataCoversAllRequiredScenarios() throws Exception {
        JsonNode e2e = readJson("e2e-fixed-data.json");
        assertThat(e2e.get("equipment").get("CP-01-001").get("criticality").stringValue()).isEqualTo("A");
        assertThat(e2e.get("equipment").get("CP-01-002").get("criticality").stringValue()).isEqualTo("C");
        assertThat(e2e.get("spare_parts").get("SP-OIL-001").get("initial_on_hand").stringValue()).isEqualTo("3.00");
        assertThat(e2e.get("spare_parts").get("SP-FILTER-001").get("initial_on_hand").stringValue()).isEqualTo("0.00");
        assertThat(e2e.get("spare_parts").get("SP-OIL-001").get("opening_movements").get(0).get("note").stringValue())
                .isEqualTo("期初库存");
        assertThat(e2e.get("spare_parts").get("SP-FILTER-001").get("opening_movements")).isEmpty();

        Set<String> scenarioIds = new HashSet<>();
        for (JsonNode scenario : e2e.get("scenarios")) {
            scenarioIds.add(scenario.get("id").stringValue());
            assertThat(scenario.get("final_status").stringValue()).isIn(WORK_ORDER_STATUSES);
            assertThat(scenario.get("final_inventory").isObject()).isTrue();
            assertThat(scenario.get("downtime").isObject()).isTrue();
            assertThat(scenario.get("equipment_final_status").stringValue()).isNotBlank();
            assertThat(scenario.get("key_audit_actions").size()).isPositive();
            for (JsonNode action : scenario.get("key_audit_actions")) {
                assertThat(FROZEN_AUDIT_ACTIONS).contains(action.stringValue());
            }
        }
        assertThat(scenarioIds).containsExactlyInAnyOrder("E2E-01", "E2E-02", "E2E-03", "E2E-04", "E2E-05", "A-01");
    }

    @Test
    void goldenWorkOrdersJsonlHasTenCompleteRecords() throws Exception {
        List<String> lines = Files.readAllLines(FIXTURE_DIR.resolve("golden-work-orders.jsonl"), StandardCharsets.UTF_8)
                .stream().filter(line -> !line.isBlank()).toList();
        assertThat(lines).hasSize(10);

        Set<String> ids = new HashSet<>();
        for (String line : lines) {
            JsonNode record = MAPPER.readTree(line);
            String id = record.get("id").stringValue();
            ids.add(id);
            assertThat(record.get("covers").isArray()).isTrue();
            assertThat(record.get("covers").size()).isPositive();
            assertThat(record.get("fixed_data").isObject()).isTrue();
            assertThat(record.get("timeline").isArray()).isTrue();
            assertThat(record.get("timeline").size()).isPositive();

            JsonNode expected = record.get("expected");
            assertThat(expected.get("work_order").get("status").stringValue())
                    .as("%s work_order.status", id).isIn(WORK_ORDER_STATUSES);
            assertThat(expected.get("work_order").get("order_no").stringValue()).isNotBlank();
            assertTimestampsAreUtc(expected.get("work_order"), id);

            JsonNode permit = expected.get("safety_permit");
            assertThat(permit.isObject()).as("%s safety_permit", id).isTrue();
            assertThat(permit.has("latest_version")).isTrue();
            assertThat(permit.get("versions").isArray()).isTrue();

            JsonNode inventory = expected.get("inventory");
            assertThat(inventory.isObject()).as("%s inventory", id).isTrue();
            assertThat(inventory.propertyNames()).contains("SP-OIL-001");
            for (String partCode : inventory.propertyNames()) {
                JsonNode part = inventory.get(partCode);
                for (String field : List.of("on_hand_quantity", "reserved_quantity", "available_quantity",
                        "issued_quantity", "returned_quantity")) {
                    assertThat(part.get(field).stringValue()).as("%s %s.%s", id, partCode, field)
                            .matches("^-?\\d+\\.\\d{2}$");
                }
            }

            JsonNode audit = expected.get("audit");
            assertThat(audit.isArray()).as("%s audit", id).isTrue();
            assertThat(audit.size()).as("%s audit not empty", id).isPositive();
            for (JsonNode entry : audit) {
                assertThat(FROZEN_AUDIT_ACTIONS).as("%s audit action", id).contains(entry.get("action").stringValue());
                assertThat(entry.get("object_type").stringValue()).isIn("work_order", "spare_part");
            }

            assertThat(expected.get("notifications").isNull()).as("%s notifications placeholder", id).isTrue();
            assertThat(expected.get("sla").isNull()).as("%s sla placeholder", id).isTrue();
            assertThat(record.get("deferred").has("notifications")).isTrue();
            assertThat(record.get("deferred").has("sla")).isTrue();
        }
        assertThat(ids).containsExactlyInAnyOrder("GW-01", "GW-02", "GW-03", "GW-04", "GW-05",
                "GW-06", "GW-07", "GW-08", "GW-09", "GW-10");
    }

    @Test
    void concurrencyFixtureCoversRequiredCasesAndExcludesAiReview() throws Exception {
        JsonNode fixture = readJson("concurrency-cases.json");
        Set<String> ids = new HashSet<>();
        for (JsonNode entry : fixture.get("cases")) {
            ids.add(entry.get("id").stringValue());
            assertThat(entry.get("unique_expectation").stringValue()).isNotBlank();
        }
        for (int i = 2; i <= 19; i++) {
            assertThat(ids).contains("C-" + String.format("%02d", i));
        }
        assertThat(ids).contains("C-01", "C-01b", "C-04b", "C-04c");
        assertThat(ids).doesNotContain("C-20");
    }

    @Test
    void permissionAndProjectionFixtureMatchesFrozenDecisions() throws Exception {
        JsonNode fixture = readJson("permission-cases.json");
        assertThat(fixture.get("endpoint_roles").size()).isEqualTo(36);
        JsonNode projection = fixture.get("projection_fields");
        assertThat(projection.get("basic_block_all_except_storekeeper").size()).isEqualTo(29);
        assertThat(projection.get("storekeeper_basic_subset")).hasSize(9);
        assertThat(projection.get("never_exposed_phase1")).extracting(JsonNode::stringValue)
                .contains("active_dedup_key", "dedup_key", "due_response_at",
                        "response_sla_result", "password_hash", "owner_token");
    }

    @Test
    void otherFixtureSkeletonsAreComplete() throws Exception {
        JsonNode idempotency = readJson("idempotency-cases.json");
        assertThat(idempotency.get("cases").size()).isEqualTo(10);
        assertThat(integralIntNode(idempotency.get("constants").get("lease_seconds"), "lease_seconds")).isEqualTo(300);
        assertThat(integralIntNode(idempotency.get("constants").get("retention_seconds"), "retention_seconds")).isEqualTo(86400);
        assertThat(integralIntNode(idempotency.get("constants").get("idempotent_write_count"), "idempotent_write_count")).isEqualTo(20);
        JsonNode permit = readJson("safety-permit-cases.json");
        assertThat(permit.get("check_sets").get("full_A_B").get("blocking").size()).isEqualTo(5);
        assertThat(permit.get("check_sets").get("full_A_B").get("approval").size()).isEqualTo(2);
        assertThat(permit.get("check_sets").get("simplified_C").get("blocking").size()).isEqualTo(1);
        assertThat(permit.get("cases").size()).isEqualTo(11);

        JsonNode downtime = readJson("downtime-cases.json");
        assertThat(downtime.get("cases").size()).isEqualTo(10);

        JsonNode inventory = readJson("inventory-invariants.json");
        assertThat(inventory.get("invariants")).extracting(node -> node.get("id").stringValue())
                .containsExactlyInAnyOrder("I-01", "I-02", "I-03", "I-04", "I-05", "I-06");
        assertThat(inventory.get("initial_seed").get("SP-OIL-001").get("on_hand_quantity").stringValue())
                .isEqualTo("3.00");
        assertThat(inventory.get("initial_seed").get("SP-FILTER-001").get("on_hand_quantity").stringValue())
                .isEqualTo("0.00");
        assertThat(inventory.get("initial_seed").get("SP-FILTER-001").get("movements")).isEmpty();
    }

    private static void assertTimestampsAreUtc(JsonNode workOrder, String id) {
        workOrder.properties().forEach(entry -> {
            if (entry.getKey().endsWith("_at") && !entry.getValue().isNull()) {
                String value = entry.getValue().stringValue();
                assertThat(value).as("%s %s must be UTC ISO-8601", id, entry.getKey()).endsWith("Z");
                assertThat(OffsetDateTime.parse(value).toInstant()).isNotNull();
            }
        });
    }

    private static JsonNode readJson(String fileName) throws Exception {
        return MAPPER.readTree(Files.readString(FIXTURE_DIR.resolve(fileName), StandardCharsets.UTF_8));
    }
    private static int integralIntNode(JsonNode node, String field) {
        assertThat(node.isIntegralNumber()).as("%s must be an integral JSON node", field).isTrue();
        return node.intValue();
    }

}
