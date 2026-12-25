package com.equipops.agent.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URISyntaxException;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import com.equipops.agent.PythonAgentClient;
import com.equipops.shared.canonical.HashService;
import com.equipops.shared.security.Role;
import com.equipops.testsupport.MySqlTestSupport;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Real MySQL 8.4 verification of the AI advice P0 fixes: POST persists output
 * JSON, GET reads causes/steps from it, full/summary/audit views honor
 * requested_by, and same-key replay rejects a stale snapshot. Skipped when
 * Docker is unavailable.
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "JWT_SECRET=mysql-agent-jwt-secret-at-least-32-bytes-long",
                "AGENT_INTERNAL_TOKEN=mysql-agent-internal-token"
        })
@Import(AgentAdviceMySqlIntegrationTest.StubPythonConfig.class)
class AgentAdviceMySqlIntegrationTest extends MySqlTestSupport {

    private static final String FILE_HASH = "b".repeat(64);
    private static final String TEXT_HASH = "a".repeat(64);
    private static final String EXCERPT = "排气温度过高时应检查冷却风道";
    private static final JsonMapper PLAIN_MAPPER = JsonMapper.builder().build();

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("equipops")
            .withUsername("equipops")
            .withPassword("equipops_test");

    @DynamicPropertySource
    static void mysqlProperties(DynamicPropertyRegistry registry) throws URISyntaxException {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        Path allowlist = Path.of(Objects.requireNonNull(
                AgentAdviceMySqlIntegrationTest.class.getClassLoader().getResource("agent-allowlist.json")).toURI());
        registry.add("RAG_ALLOWLIST_FILE", allowlist::toString);
    }

    @Autowired
    private StubPythonAgentClient pythonClient;

    private long operatorId;
    private long technician1Id;
    private long technician2Id;
    private long supervisorId;
    private String operatorToken;
    private String technician1Token;
    private String technician2Token;
    private String supervisorToken;
    private long workOrderId;

    @BeforeEach
    void resetDatabaseAndClock() throws Exception {
        keySequence.set(0);
        pythonClient.calls.set(0);
        pythonClient.lastRequest.set(null);
        cleanupBusinessRows();
        seedDatabase();
        jdbcTemplate.update("insert into `user` (username, password_hash, display_name, role, workshop, enabled) "
                + "select 'technician2', password_hash, '另一维修工', 'technician', 'workshop_1', 1 "
                + "from `user` where username = 'technician1'");
        operatorId = userId("operator1");
        technician1Id = userId("technician1");
        technician2Id = userId("technician2");
        supervisorId = userId("supervisor1");
        operatorToken = token(operatorId, "operator1", Role.OPERATOR, "workshop_1");
        technician1Token = token(technician1Id, "technician1", Role.TECHNICIAN, "workshop_1");
        technician2Token = token(technician2Id, "technician2", Role.TECHNICIAN, "workshop_1");
        supervisorToken = token(supervisorId, "supervisor1", Role.SUPERVISOR, null);
        workOrderId = insertInProgressOrder();
    }

    @Test
    void agentRunIdMustBePositiveAndNumeric() throws Exception {
        for (String path : List.of(
                "/api/agent-runs/0", "/api/agent-runs/-1", "/api/agent-runs/not-a-number")) {
            HttpResponse<String> response = get(path, supervisorToken);
            assertError(response, 400, "VALIDATION_ERROR");
        }
    }

    @Test
    void advicePersistsOutputJsonAndGetRunProjectsFullSummaryAndAudit() throws Exception {
        String path = "/api/work-orders/" + workOrderId + "/advice";
        HttpResponse<String> created = postJson(path, null, technician1Token, "mysql-ai-0001", Map.of());
        assertThat(created.statusCode()).as(created.body()).isEqualTo(200);
        Map<String, Object> createdBody = json(created);
        long runId = longValue(createdBody, "agent_run_id");
        assertThat(created.headers().firstValue("Idempotent-Replay")).isEmpty();
        assertThat(mapList(createdBody.get("causes"))).hasSize(1);
        assertThat(mapList(createdBody.get("steps"))).hasSize(1);
        assertThat(pythonClient.calls.get()).isEqualTo(1);

        Map<String, Object> runRow = jdbcTemplate.queryForMap(
                "select requested_by, idempotency_record_id, request_hash, snapshot_stale, output "
                        + "from agent_run where id = ?", runId);
        assertThat(longValue(runRow, "requested_by")).isEqualTo(technician1Id);
        Integer stale = jdbcTemplate.queryForObject(
                "select snapshot_stale from agent_run where id = ?", Integer.class, runId);
        assertThat(stale).isZero();
        String outputJson = (String) runRow.get("output");
        JsonNode output = jsonMapper.readTree(outputJson);
        assertThat(output.get("causes").size()).isEqualTo(1);
        assertThat(output.get("steps").size()).isEqualTo(1);

        HttpResponse<String> requesterView = get("/api/agent-runs/" + runId, technician1Token);
        assertThat(requesterView.statusCode()).as(requesterView.body()).isEqualTo(200);
        Map<String, Object> requesterBody = json(requesterView);
        assertThat(requesterBody.get("view")).isEqualTo("full");
        assertThat(requesterBody.keySet()).containsExactlyInAnyOrder(
                "agent_run_id", "work_order_id", "view", "status", "evidence_label", "display_reason",
                "snapshot_stale", "review_required", "created_at", "model", "index_version",
                "evidence_conflict", "input_redacted", "redacted_fields", "context_summary",
                "causes", "steps", "part_suggestions", "citations", "local_excerpts");
        assertThat(requesterBody.get("snapshot_stale")).isEqualTo(false);
        assertThat(map(requesterBody.get("context_summary")).keySet())
                .containsExactlyInAnyOrder("work_order", "telemetry", "similar_work_orders");
        assertThat(requesterBody.get("causes")).isEqualTo(createdBody.get("causes"));
        assertThat(requesterBody.get("steps")).isEqualTo(createdBody.get("steps"));

        HttpResponse<String> auditView = get("/api/agent-runs/" + runId, supervisorToken);
        assertThat(auditView.statusCode()).as(auditView.body()).isEqualTo(200);
        Map<String, Object> auditBody = json(auditView);
        assertThat(auditBody.get("view")).isEqualTo("audit");
        assertThat(auditBody.keySet()).containsExactlyInAnyOrder(
                "agent_run_id", "work_order_id", "view", "status", "evidence_label", "display_reason",
                "snapshot_stale", "review_required", "created_at", "model", "index_version",
                "evidence_conflict", "input_redacted", "redacted_fields", "context_summary",
                "causes", "steps", "part_suggestions", "citations", "local_excerpts",
                "requested_by", "error_code", "skip_reason", "license_validation", "prompt_hash",
                "raw_response_sha256", "response_hash", "request_hash", "latency_ms", "attempt_count",
                "usage", "stage_timings", "sufficiency_judge", "model_citation_stats",
                "part_suggestion_drops", "dropped_chunk_ids", "sent_chunk_ids", "sent_chunks",
                "captured_at", "telemetry_latest_at", "repair_cycle_id", "work_order_status_history_id",
                "permit_version", "trimmed_sections", "external_sanitization");
        assertThat(auditBody.get("causes")).isEqualTo(createdBody.get("causes"));
        assertThat(auditBody.get("steps")).isEqualTo(createdBody.get("steps"));

        jdbcTemplate.update("update work_order set assigned_to = ? where id = ?", technician2Id, workOrderId);
        HttpResponse<String> nonRequesterView = get("/api/agent-runs/" + runId, technician2Token);
        assertThat(nonRequesterView.statusCode()).as(nonRequesterView.body()).isEqualTo(200);
        Map<String, Object> nonRequesterBody = json(nonRequesterView);
        assertThat(nonRequesterBody.get("view")).isEqualTo("summary");
        assertThat(nonRequesterBody.keySet()).containsExactlyInAnyOrder(
                "agent_run_id", "work_order_id", "view", "status", "evidence_label", "display_reason",
                "snapshot_stale", "review_required", "created_at", "model", "index_version");
        assertThat(nonRequesterBody).doesNotContainKeys("causes", "steps");
    }

    @Test
    void sameKeyReplayReturnsCachedResponseThenRejectsStaleSnapshotWithoutCallingPythonAgain() throws Exception {
        String path = "/api/work-orders/" + workOrderId + "/advice";
        HttpResponse<String> created = postJson(path, null, technician1Token, "mysql-ai-0002", Map.of());
        assertThat(created.statusCode()).as(created.body()).isEqualTo(200);
        Map<String, Object> createdBody = json(created);

        HttpResponse<String> replay = postJson(path, null, technician1Token, "mysql-ai-0002", Map.of());
        assertThat(replay.statusCode()).as(replay.body()).isEqualTo(200);
        assertThat(replay.headers().firstValue("Idempotent-Replay")).contains("true");
        assertThat(json(replay)).isEqualTo(createdBody);
        assertThat(pythonClient.calls.get()).isEqualTo(1);

        long oldHistoryId = jdbcTemplate.queryForObject(
                "select id from work_order_status_history where work_order_id = ? and left_at is null",
                Long.class, workOrderId);
        jdbcTemplate.update("update work_order_status_history set left_at = now(3) where id = ?", oldHistoryId);
        jdbcTemplate.update("insert into work_order_status_history "
                        + "(work_order_id, from_status, to_status, operator_id, entered_at, left_at) "
                        + "values (?, 'in_progress', 'in_progress', ?, now(3), null)",
                workOrderId, technician1Id);

        HttpResponse<String> staleReplay = postJson(path, null, technician1Token, "mysql-ai-0002", Map.of());
        assertError(staleReplay, 409, "INVALID_TRANSITION");
        assertThat(staleReplay.headers().firstValue("Idempotent-Replay")).isEmpty();
        assertThat(countWhere("agent_run", "work_order_id = " + workOrderId)).isEqualTo(1);
        assertThat(countWhere("idempotency_record",
                "actor_id = " + technician1Id + " and idempotency_key = 'mysql-ai-0002' and state = 'completed'"))
                .isEqualTo(1);
        assertThat(pythonClient.calls.get()).isEqualTo(1);
    }

    @Test
    void similarHistoryFiltersBeforeBudgetAcrossSqlPythonAndSummary() throws Exception {
        long currentEquipment = equipmentId("CP-01-001");
        long otherEquipment = equipmentId("CP-01-003");
        for (int i = 1; i <= 6; i++) {
            insertCompletedHistory("WO-MYSQL-AI-H" + i, currentEquipment, "overheat",
                    operatorId, technician1Id, "2026-12-17 01:0" + i + ":00.000",
                    "可见原因" + i, "可见措施" + i, "可见结果" + i);
        }
        insertCompletedHistory("WO-MYSQL-AI-HR", otherEquipment, "overheat",
                technician1Id, technician2Id, "2026-12-17 01:09:00.000",
                "可见报修原因", "可见报修措施", "可见报修结果");
        insertCompletedHistory("WO-MYSQL-AI-HX1", currentEquipment, "overheat",
                operatorId, technician2Id, "2026-12-17 01:10:00.000",
                "不可见同设备他人原因", "不可见措施1", "不可见结果1");
        insertCompletedHistory("WO-MYSQL-AI-HX2", otherEquipment, "noise",
                operatorId, technician1Id, "2026-12-17 01:11:00.000",
                "不可见不同设备类型原因", "不可见措施2", "不可见结果2");
        long incomplete = insertCompletedHistory("WO-MYSQL-AI-HX3", currentEquipment, "overheat",
                operatorId, technician1Id, "2026-12-17 01:12:00.000",
                "不可见未完成原因", "不可见措施3", "不可见结果3");
        jdbcTemplate.update("update work_order set status = 'assigned', closed_at = null where id = ?", incomplete);

        List<String> expectedSqlOrder = jdbcTemplate.queryForList(
                "select wo.order_no from work_order wo "
                        + "where wo.status = 'completed' and wo.id <> ? "
                        + "and (wo.assigned_to = ? or wo.reporter_id = ?) "
                        + "and (wo.equipment_id = ? or wo.fault_type_code = ?) "
                        + "order by coalesce(wo.closed_at, wo.updated_at) desc limit 5",
                String.class, workOrderId, technician1Id, technician1Id, currentEquipment, "overheat");
        assertThat(expectedSqlOrder).containsExactly(
                "WO-MYSQL-AI-HR", "WO-MYSQL-AI-H6", "WO-MYSQL-AI-H5", "WO-MYSQL-AI-H4", "WO-MYSQL-AI-H3");

        HttpResponse<String> created = postJson("/api/work-orders/" + workOrderId + "/advice",
                null, technician1Token, "mysql-ai-hist-1", Map.of());
        assertThat(created.statusCode()).as(created.body()).isEqualTo(200);
        Map<String, Object> createdBody = json(created);

        JsonNode pythonRequest = PLAIN_MAPPER.readTree(pythonClient.lastRequest.get());
        List<String> pythonHistory = new ArrayList<>();
        pythonRequest.get("history").forEach(item -> pythonHistory.add(item.get("source_work_order_no").asText()));
        assertThat(pythonHistory).isEqualTo(expectedSqlOrder);
        String pythonHistoryJson = pythonRequest.get("history").toString();
        assertThat(pythonHistoryJson).doesNotContain("不可见",
                "WO-MYSQL-AI-HX1", "WO-MYSQL-AI-HX2", "WO-MYSQL-AI-HX3");

        Map<String, Object> summary = map(createdBody.get("context_summary"));
        List<Map<String, Object>> summaryHistory = mapList(summary.get("similar_work_orders"));
        assertThat(summaryHistory).extracting(item -> item.get("source_work_order_no"))
                .containsExactlyElementsOf(expectedSqlOrder);
        assertThat(summaryHistory).allSatisfy(item -> assertThat(item.keySet())
                .containsExactlyInAnyOrder("source_work_order_no", "completed_at", "cause", "measures", "test_result"));
        assertThat(jsonMapper.writeValueAsString(summaryHistory)).doesNotContain("不可见",
                "WO-MYSQL-AI-HX1", "WO-MYSQL-AI-HX2", "WO-MYSQL-AI-HX3");

        long runId = longValue(createdBody, "agent_run_id");
        Map<String, Object> full = json(get("/api/agent-runs/" + runId, technician1Token));
        assertThat(map(full.get("context_summary")).get("similar_work_orders")).isEqualTo(summaryHistory);
    }

    @Test
    void budgetTrimmedHistoryStaysConsistentBetweenPythonRequestAndSummary() throws Exception {
        long currentEquipment = equipmentId("CP-01-001");
        jdbcTemplate.update("update work_order set description = ? where id = ?",
                "故障描述".repeat(35), workOrderId);
        jdbcTemplate.update("insert into repair_cycle "
                        + "(work_order_id, cycle_no, started_at, ended_at, pause_seconds, is_rework) "
                        + "values (?, 1, now(3), null, 0, 0)", workOrderId);
        Long cycleId = jdbcTemplate.queryForObject(
                "select id from repair_cycle where work_order_id = ?", Long.class, workOrderId);
        jdbcTemplate.update("insert into repair_record "
                        + "(work_order_id, repair_cycle_id, cause, measures, test_result, labor_hours, "
                        + "submitted_by, submitted_at) values (?, ?, ?, ?, ?, 1.00, ?, now(3))",
                workOrderId, cycleId, "当前原因" + "丁".repeat(80), "当前措施" + "戊".repeat(80),
                "当前结果" + "己".repeat(80), technician1Id);
        for (int i = 1; i <= 5; i++) {
            insertCompletedHistory("WO-MYSQL-AI-B" + i, currentEquipment, "overheat",
                    operatorId, technician1Id, "2026-12-17 01:0" + i + ":00.000",
                    "长原因" + "甲".repeat(90) + i, "长措施" + "乙".repeat(90) + i,
                    "长结果" + "丙".repeat(70) + i);
        }
        HttpResponse<String> created = postJson("/api/work-orders/" + workOrderId + "/advice",
                jsonMapper.writeValueAsString(Map.of("query", "排查".repeat(50))),
                technician1Token, "mysql-ai-hist-2");
        assertThat(created.statusCode()).as(created.body()).isEqualTo(200);
        Map<String, Object> createdBody = json(created);

        JsonNode pythonRequest = PLAIN_MAPPER.readTree(pythonClient.lastRequest.get());
        List<String> pythonHistory = new ArrayList<>();
        pythonRequest.get("history").forEach(item -> pythonHistory.add(item.get("source_work_order_no").asText()));
        List<Map<String, Object>> summaryHistory = mapList(
                map(createdBody.get("context_summary")).get("similar_work_orders"));

        assertThat(pythonHistory).isNotEmpty().hasSizeLessThan(5);
        assertThat(summaryHistory).extracting(item -> item.get("source_work_order_no"))
                .containsExactlyElementsOf(pythonHistory);
        assertThat(pythonHistory).containsExactlyElementsOf(
                java.util.stream.IntStream.range(0, pythonHistory.size())
                        .mapToObj(i -> "WO-MYSQL-AI-B" + (5 - i)).toList());
    }

    private long insertCompletedHistory(String orderNo, long equipmentId, String faultTypeCode,
                                        long reporterId, long assignedTo, String closedAt,
                                        String cause, String measures, String testResult) {
        jdbcTemplate.update("insert into work_order "
                        + "(order_no, equipment_id, equipment_type, sla_class, source_type, fault_type_code, "
                        + "priority, status, title, description, is_downtime, reporter_id, assigned_to, "
                        + "assigned_by, assigned_at, accepted_at, start_repair_at, submit_acceptance_at, "
                        + "first_submitted_at, accepted_acceptance_at, closed_at, closed_by, dedup_key, "
                        + "created_at, updated_at) "
                        + "values (?, ?, 'air_compressor', 'A', 'manual_report', ?, 'medium', 'completed', "
                        + "'历史工单', '历史描述', 0, ?, ?, ?, '2026-12-17 01:00:00.000', "
                        + "'2026-12-17 01:00:00.000', '2026-12-17 01:00:00.000', '2026-12-17 01:00:00.000', "
                        + "'2026-12-17 01:00:00.000', '2026-12-17 01:00:00.000', ?, ?, ?, "
                        + "'2026-12-17 01:00:00.000', '2026-12-17 01:00:00.000')",
                orderNo, equipmentId, faultTypeCode, reporterId, assignedTo, supervisorId,
                closedAt, supervisorId, "mysql-ai-history:" + orderNo);
        long id = orderId(orderNo);
        jdbcTemplate.update("insert into repair_cycle "
                        + "(work_order_id, cycle_no, started_at, ended_at, pause_seconds, is_rework) "
                        + "values (?, 1, '2026-12-17 01:00:00.000', ?, 0, 0)", id, closedAt);
        Long cycleId = jdbcTemplate.queryForObject(
                "select id from repair_cycle where work_order_id = ?", Long.class, id);
        jdbcTemplate.update("insert into repair_record "
                        + "(work_order_id, repair_cycle_id, cause, measures, test_result, labor_hours, "
                        + "submitted_by, submitted_at) values (?, ?, ?, ?, ?, 1.00, ?, ?)",
                id, cycleId, cause, measures, testResult, technician1Id, closedAt);
        return id;
    }

    private long insertInProgressOrder() {
        long equipmentId = equipmentId("CP-01-001");
        jdbcTemplate.update("insert into work_order "
                        + "(order_no, equipment_id, equipment_type, sla_class, source_type, fault_type_code, "
                        + "priority, status, title, description, is_downtime, reporter_id, assigned_to, "
                        + "assigned_by, assigned_at, accepted_at, start_repair_at, dedup_key, created_at, updated_at) "
                        + "values ('WO-MYSQL-AI-0001', ?, 'air_compressor', 'A', 'manual_report', 'overheat', "
                        + "'high', 'in_progress', 'MySQL AI 高温', '设备高温', 0, ?, ?, ?, now(3), now(3), now(3), "
                        + "'mysql-ai:cp01001:overheat', now(3), now(3))",
                equipmentId, operatorId, technician1Id, supervisorId);
        long id = orderId("WO-MYSQL-AI-0001");
        jdbcTemplate.update("insert into work_order_status_history "
                        + "(work_order_id, from_status, to_status, operator_id, entered_at, left_at) "
                        + "values (?, 'accepted', 'in_progress', ?, now(3), null)",
                id, technician1Id);
        return id;
    }

    @TestConfiguration
    static class StubPythonConfig {
        @Bean
        @Primary
        StubPythonAgentClient stubPythonAgentClient() {
            return new StubPythonAgentClient();
        }
    }

    static class StubPythonAgentClient implements PythonAgentClient {
        final AtomicInteger calls = new AtomicInteger();
        final AtomicReference<String> lastRequest = new AtomicReference<>();

        @Override
        public PythonResponse advise(String requestJson, String internalToken, long timeoutMillis) {
            calls.incrementAndGet();
            lastRequest.set(requestJson);
            try {
                return new PythonResponse(200, PLAIN_MAPPER.writeValueAsString(payload()));
            } catch (Exception exception) {
                throw new PythonAgentException(
                        PythonAgentException.Kind.INVALID_RESPONSE, 500, "stub serialization failed");
            }
        }
    }

    private static Map<String, Object> payload() {
        Map<String, Object> chunk = new LinkedHashMap<>();
        chunk.put("chunk_id", "c1");
        chunk.put("doc_id", "doc_demo");
        chunk.put("title", "演示手册");
        chunk.put("page", 1);
        chunk.put("section", "示例章节");
        chunk.put("file_hash", FILE_HASH);
        chunk.put("text_hash", TEXT_HASH);
        chunk.put("license_status", "confirmed");
        chunk.put("license_tag", "external_ok");
        chunk.put("applicable_equipment_types", List.of("air_compressor"));
        Map<String, Object> citation = new LinkedHashMap<>();
        citation.put("citation_id", "C1");
        citation.put("doc_id", "doc_demo");
        citation.put("title", "演示手册");
        citation.put("page", 1);
        citation.put("section", "示例章节");
        citation.put("chunk_id", "c1");
        citation.put("text_hash", TEXT_HASH);
        citation.put("file_hash", FILE_HASH);
        citation.put("license_status", "confirmed");
        citation.put("license_tag", "external_ok");
        citation.put("excerpt", EXCERPT);
        citation.put("excerpt_hash", HashService.excerptHash(EXCERPT));
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("status", "succeeded");
        payload.put("evidence_label", "sufficient");
        payload.put("evidence_conflict", false);
        payload.put("error_code", null);
        payload.put("skip_reason", null);
        payload.put("license_validation", "passed");
        payload.put("index_version", "idx-test");
        payload.put("prompt_hash", "p".repeat(64));
        payload.put("raw_response_sha256", "r".repeat(64));
        payload.put("model", Map.of("name", "qwen-flash", "version", "qwen-flash"));
        payload.put("temperature", 0);
        payload.put("attempt_count", 1);
        payload.put("usage", Map.of("prompt_tokens", 100, "completion_tokens", 50));
        payload.put("stage_timings", Map.of("model_call", 12));
        payload.put("model_citation_stats", Map.of("raw_total", 1, "invalid", 0));
        payload.put("dropped_chunk_ids", List.of());
        payload.put("sent_chunk_ids", List.of("c1"));
        payload.put("sent_chunks", List.of(chunk));
        payload.put("citations", List.of(citation));
        payload.put("local_excerpts", List.of());
        payload.put("causes", List.of(Map.of(
                "text", "冷却风道或散热器堵塞导致排气温度升高。", "citation_ids", List.of("C1"))));
        payload.put("steps", List.of(Map.of(
                "text", "安全停机并执行 LOTO 后检查散热器积灰。", "citation_ids", List.of("C1"))));
        payload.put("part_suggestions", List.of());
        return payload;
    }
}