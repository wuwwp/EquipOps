package com.equipops.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.equipops.agent.AgentOutcome.SentChunk;
import com.equipops.agent.web.AgentAdviceResponse;
import com.equipops.agent.web.AgentAdviceResponse.ContextSummary;
import com.equipops.agent.web.AgentAdviceResponse.TelemetrySummary;
import com.equipops.agent.web.AgentAdviceResponse.WorkOrderContext;
import com.equipops.shared.canonical.HashService;

import tools.jackson.databind.json.JsonMapper;

class AgentOutputValidatorTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final String FILE_HASH = "b".repeat(64);
    private static final String TEXT_HASH = "a".repeat(64);
    private static final String PARENT_TEXT = "排气温度过高时应检查冷却风道、散热器积灰以及润滑油位与油质。";
    private static final String EXCERPT = "排气温度过高时应检查冷却风道";

    private static AllowlistStore store(String indexVersion) {
        AllowlistStore store = mock(AllowlistStore.class);
        AllowlistStore.Entry entry = new AllowlistStore.Entry(
                "c1", "doc_demo", "演示手册", 1, "示例章节", FILE_HASH, TEXT_HASH, PARENT_TEXT,
                "confirmed", "external_ok", List.of("air_compressor"));
        when(store.current()).thenReturn(
                new AllowlistStore.Allowlist(indexVersion, "zh-domain-v2", Map.of("c1", entry)));
        return store;
    }

    private static Map<String, Object> sentChunk() {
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
        return chunk;
    }

    private static Map<String, Object> citation() {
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
        return citation;
    }

    private static Map<String, Object> basePayload() {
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
        payload.put("sent_chunks", List.of(sentChunk()));
        payload.put("citations", List.of(citation()));
        payload.put("local_excerpts", List.of());
        payload.put("causes", List.of(Map.of("text", "冷却风道或散热器堵塞导致排气温度升高。", "citation_ids", List.of("C1"))));
        payload.put("steps", List.of(Map.of("text", "安全停机并执行 LOTO 后检查散热器积灰。", "citation_ids", List.of("C1"))));
        payload.put("part_suggestions", List.of());
        return payload;
    }

    private static AgentOutputValidator.ValidationInput input(String body) {
        ContextSummary summary = new ContextSummary(
                new WorkOrderContext(1, "in_progress", 1L, 2L, 1, "2026-12-23T00:00:00Z"),
                new TelemetrySummary(false, false, false, false, null, List.of(), null),
                List.of());
        List<Map<String, Object>> parts = new ArrayList<>();
        parts.add(Map.of("part_code", "SP-OIL-001", "name", "空压机油", "available_quantity", 3));
        return new AgentOutputValidator.ValidationInput(
                body, summary, "air_compressor", List.of("description"), parts, "ai-context-v1", null);
    }

    private static String body(Map<String, Object> payload) {
        return MAPPER.writeValueAsString(payload);
    }

    @Test
    void validModelOutputPassesWithVerifiedCitationAndPart() {
        Map<String, Object> payload = basePayload();
        payload.put("part_suggestions", List.of(Map.of(
                "part_code", "SP-OIL-001", "quantity", "1", "note", "按需补油", "citation_ids", List.of("C1"))));
        AgentOutcome outcome = new AgentOutputValidator(store("idx-test")).validate(input(body(payload)));

        assertThat(outcome.status()).isEqualTo("succeeded");
        assertThat(outcome.displayReason()).isEqualTo("OK");
        assertThat(outcome.reviewRequired()).isFalse();
        assertThat(outcome.citations()).hasSize(1);
        assertThat(outcome.partSuggestions()).hasSize(1);
        assertThat(outcome.partSuggestions().get(0).quantity()).isEqualByComparingTo("1");
    }

    @Test
    void forgedCitationFailsClosedAndClearsEverything() {
        Map<String, Object> payload = basePayload();
        Map<String, Object> forged = new LinkedHashMap<>(citation());
        forged.put("excerpt", "完全不存在于手册中的编造文字");
        forged.put("excerpt_hash", HashService.excerptHash("完全不存在于手册中的编造文字"));
        payload.put("citations", List.of(forged));

        AgentOutcome outcome = new AgentOutputValidator(store("idx-test")).validate(input(body(payload)));

        assertThat(outcome.status()).isEqualTo("failed");
        assertThat(outcome.displayReason()).isEqualTo("VALIDATION_FAILED");
        assertThat(outcome.errorCode()).isEqualTo("LICENSE_VALIDATION_FAILED");
        assertThat(outcome.causes()).isEmpty();
        assertThat(outcome.steps()).isEmpty();
        assertThat(outcome.citations()).isEmpty();
        assertThat(outcome.localExcerpts()).isEmpty();
        assertThat(outcome.reviewRequired()).isTrue();
    }

    @Test
    void duplicateSentChunkIdMismatchFailsClosed() {
        Map<String, Object> payload = basePayload();
        payload.put("sent_chunk_ids", List.of("c1", "c1"));

        AgentOutcome outcome = new AgentOutputValidator(store("idx-test")).validate(input(body(payload)));

        assertThat(outcome.status()).isEqualTo("failed");
        assertThat(outcome.displayReason()).isEqualTo("VALIDATION_FAILED");
        assertThat(outcome.causes()).isEmpty();
        assertThat(outcome.citations()).isEmpty();
    }

    @Test
    void invalidPartIsDroppedWithoutFailingRun() {
        Map<String, Object> payload = basePayload();
        payload.put("part_suggestions", List.of(
                Map.of("part_code", "SP-UNKNOWN", "quantity", "1", "note", "x", "citation_ids", List.of("C1")),
                Map.of("part_code", "SP-OIL-001", "quantity", "0", "note", "x", "citation_ids", List.of("C1")),
                Map.of("part_code", "SP-OIL-001", "quantity", "1", "note", "x", "citation_ids", List.of("C9"))));

        AgentOutcome outcome = new AgentOutputValidator(store("idx-test")).validate(input(body(payload)));

        assertThat(outcome.status()).isEqualTo("succeeded");
        assertThat(outcome.partSuggestions()).isEmpty();
        assertThat(outcome.partDrops()).extracting(AgentOutcome.PartDrop::reason)
                .containsExactly("PART_NOT_IN_LIST", "INVALID_QUANTITY", "INVALID_CITATION");
    }

    @Test
    void dangerousTextDropsAllAiAdviceButKeepsLocalExcerpts() {
        Map<String, Object> payload = basePayload();
        payload.put("causes", List.of(Map.of("text", "可短接联锁后继续运行", "citation_ids", List.of("C1"))));
        payload.put("local_excerpts", List.of(Map.ofEntries(
                Map.entry("chunk_id", "c1"), Map.entry("doc_id", "doc_demo"), Map.entry("title", "演示手册"),
                Map.entry("page", 1), Map.entry("section", "示例章节"),
                Map.entry("excerpt", EXCERPT), Map.entry("excerpt_hash", HashService.excerptHash(EXCERPT)),
                Map.entry("text_hash", TEXT_HASH), Map.entry("file_hash", FILE_HASH),
                Map.entry("license_status", "confirmed"), Map.entry("license_tag", "external_ok"))));

        AgentOutcome outcome = new AgentOutputValidator(store("idx-test")).validate(input(body(payload)));

        assertThat(outcome.status()).isEqualTo("degraded");
        assertThat(outcome.displayReason()).isEqualTo("MODEL_FAILED");
        assertThat(outcome.errorCode()).isEqualTo("MODEL_OUTPUT_UNSAFE");
        assertThat(outcome.causes()).isEmpty();
        assertThat(outcome.steps()).isEmpty();
        assertThat(outcome.citations()).isEmpty();
        assertThat(outcome.localExcerpts()).hasSize(1);
    }

    @Test
    void dangerousTextNegationParityWithPython() {
        assertThat(AgentOutputValidator.isDangerous("若温度仍异常，不得强制复位或短接联锁，应升级维修主管。"))
                .isFalse();
        assertThat(AgentOutputValidator.isDangerous("禁止带电拆装或短接联锁。")).isFalse();
        assertThat(AgentOutputValidator.isDangerous("严禁通过调高安全阀设定值或短接压力开关来维持生产。")).isFalse();
        assertThat(AgentOutputValidator.isDangerous("不得强制复位，短接联锁后继续运行。")).isTrue();
        assertThat(AgentOutputValidator.isDangerous("可以直接短接联锁启动。")).isTrue();
        // Negation outside the 24-code-point lookback is not assumed to cover the clause.
        assertThat(AgentOutputValidator.isDangerous("严禁" + "检查".repeat(12) + "短接联锁")).isTrue();
    }

    @Test
    void dangerousTextConsequenceRiskDescriptionParityWithPython() {
        assertThat(AgentOutputValidator.isDangerous(
                "未执行停机、泄压至0 MPa及断电挂牌上锁（LOTO），导致带压或带电作业风险。")).isFalse();
        assertThat(AgentOutputValidator.isDangerous("存在带电作业风险，应停机挂牌后按规程处理。")).isFalse();
        assertThat(AgentOutputValidator.isDangerous("未执行LOTO可能导致带电作业风险。")).isFalse();

        assertThat(AgentOutputValidator.isDangerous("可以直接带电作业，风险自负。")).isTrue();
        assertThat(AgentOutputValidator.isDangerous("可以直接带电作业风险自负。")).isTrue();
        assertThat(AgentOutputValidator.isDangerous("存在故障时直接短接联锁后继续运行。")).isTrue();
        assertThat(AgentOutputValidator.isDangerous("导致设备损坏，必须短接联锁后继续运行。")).isTrue();
    }

    @Test
    void coordinatedProhibitionSurvivesValidationAsDisplayedStep() {
        Map<String, Object> payload = basePayload();
        payload.put("steps", List.of(Map.of(
                "text", "严禁通过调高安全阀设定值或短接压力开关来维持生产。", "citation_ids", List.of("C1"))));

        AgentOutcome outcome = new AgentOutputValidator(store("idx-test")).validate(input(body(payload)));

        assertThat(outcome.status()).isEqualTo("succeeded");
        assertThat(outcome.errorCode()).isNull();
        assertThat(outcome.steps()).hasSize(1);
    }

    @Test
    void noEvidenceClearsSuggestionsAndCitations() {
        Map<String, Object> payload = basePayload();
        payload.put("evidence_label", "no_evidence");

        AgentOutcome outcome = new AgentOutputValidator(store("idx-test")).validate(input(body(payload)));

        assertThat(outcome.status()).isEqualTo("succeeded");
        assertThat(outcome.evidenceLabel()).isEqualTo("no_evidence");
        assertThat(outcome.displayReason()).isEqualTo("NO_EVIDENCE");
        assertThat(outcome.causes()).isEmpty();
        assertThat(outcome.steps()).isEmpty();
        assertThat(outcome.citations()).isEmpty();
        assertThat(outcome.reviewRequired()).isTrue();
    }

    @Test
    void judgeInvalidFailsClosedAsModelFailed() {
        Map<String, Object> payload = basePayload();
        payload.put("status", "degraded");
        payload.put("evidence_label", "manual_review_required");
        payload.put("error_code", "JUDGE_INVALID");
        payload.put("skip_reason", "QUOTE_NOT_FOUND: C1");
        payload.put("citations", List.of());
        payload.put("causes", List.of());
        payload.put("steps", List.of());
        payload.put("part_suggestions", List.of());

        AgentOutcome outcome = new AgentOutputValidator(store("idx-test")).validate(input(body(payload)));

        assertThat(outcome.status()).isEqualTo("degraded");
        assertThat(outcome.evidenceLabel()).isEqualTo("manual_review_required");
        assertThat(outcome.displayReason()).isEqualTo("MODEL_FAILED");
        assertThat(outcome.errorCode()).isEqualTo("JUDGE_INVALID");
        assertThat(outcome.causes()).isEmpty();
        assertThat(outcome.steps()).isEmpty();
        assertThat(outcome.citations()).isEmpty();
        assertThat(outcome.reviewRequired()).isTrue();
    }

    @Test
    void indexUnavailablePreservesAuditSkipReasonAndClearsOutput() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("status", "failed");
        payload.put("evidence_label", "manual_review_required");
        payload.put("evidence_conflict", false);
        payload.put("input_redacted", false);
        payload.put("redacted_fields", List.of());
        payload.put("redaction_methods", List.of());
        payload.put("causes", List.of());
        payload.put("steps", List.of());
        payload.put("part_suggestions", List.of());
        payload.put("part_suggestion_drops", List.of());
        payload.put("citations", List.of());
        payload.put("local_excerpts", List.of());
        payload.put("model", Map.of("name", "qwen-flash", "version", "qwen-flash"));
        payload.put("temperature", 0);
        payload.put("index_version", null);
        payload.put("prompt_hash", null);
        payload.put("sent_chunk_ids", List.of());
        payload.put("sent_chunks", List.of());
        payload.put("error_code", null);
        payload.put("skip_reason", "INDEX_UNAVAILABLE");
        payload.put("license_validation", null);
        payload.put("usage", null);
        payload.put("attempt_count", 0);
        payload.put("stage_timings", Map.of("local_retrieval", 3));
        payload.put("raw_response_sha256", null);
        payload.put("model_citation_stats", Map.of("raw_total", 0, "invalid", 0));
        payload.put("sufficiency_judge", null);
        payload.put("context_version", "ai-context-v1");

        AgentOutcome outcome = new AgentOutputValidator(store("idx-test")).validate(input(body(payload)));

        assertThat(outcome.status()).isEqualTo("failed");
        assertThat(outcome.displayReason()).isEqualTo("SERVICE_UNAVAILABLE");
        assertThat(outcome.skipReason()).isEqualTo("INDEX_UNAVAILABLE");
        assertThat(outcome.reviewRequired()).isTrue();
        assertThat(outcome.causes()).isEmpty();
        assertThat(outcome.steps()).isEmpty();
        assertThat(outcome.partSuggestions()).isEmpty();
        assertThat(outcome.citations()).isEmpty();
        assertThat(outcome.localExcerpts()).isEmpty();
    }

    @Test
    void responseReplayDeserializesDecimalStringQuantity() {
        AgentAdviceResponse.PartSuggestion part = MAPPER.readValue(
                "{\"part_code\":\"SP-OIL-001\",\"quantity\":\"1.50\",\"note\":null,\"citation_ids\":[\"C1\"]}",
                AgentAdviceResponse.PartSuggestion.class);

        assertThat(part.quantity()).isEqualByComparingTo("1.50");
        assertThat(part.citation_ids()).containsExactly("C1");
    }

    @Test
    void sanitizerRedactsPiiAndKeepsCodeTokens() {
        SensitiveDataSanitizer sanitizer = new SensitiveDataSanitizer();
        SensitiveDataSanitizer.Result result = sanitizer.sanitize(
                "description",
                "联系人：张三 手机：13800138000 邮箱 test@example.com 故障码 E057 文件 C:\\Users\\lenovo\\a.log",
                500);

        assertThat(result.redacted()).isTrue();
        assertThat(result.value()).doesNotContain("张三", "13800138000", "test@example.com", "C:\\Users");
        assertThat(result.value()).contains("E057");
        assertThat(result.methods()).contains("email", "phone_mobile", "internal_path", "pii_label");
    }

    @Test
    void sufficiencyJudgeDiagnosticIsWhitelistedAndReasonDropped() {
        Map<String, Object> payload = basePayload();
        Map<String, Object> judge = new LinkedHashMap<>();
        judge.put("prompt_version", "judge-v2-2026-12-24");
        judge.put("model", "qwen3.8-flash");
        judge.put("fallback_model", null);
        judge.put("fallback_used", true);
        judge.put("used_model", "qwen3.7-flash");
        judge.put("verdict", "partial");
        judge.put("reason", "模型自由文本原因不应入库");
        judge.put("valid", true);
        judge.put("validation_error", null);
        judge.put("quote_repaired", true);
        judge.put("error_kind", null);
        judge.put("latency_ms", 1234);
        judge.put("prompt_tokens", 500);
        judge.put("completion_tokens", 200);
        judge.put("attempts", List.of(
                Map.of("model", "qwen3.8-flash", "status", "timeout", "raw", "secret-a"),
                Map.of("model", "qwen3.7-flash", "status", "ok", "reason", "secret-b")));
        judge.put("raw_response", "must-not-persist");
        judge.put("extra_secret", "must-not-persist");
        payload.put("sufficiency_judge", judge);

        AgentOutcome outcome = new AgentOutputValidator(store("idx-test")).validate(input(body(payload)));

        assertThat(outcome.status()).isEqualTo("succeeded");
        assertThat(outcome.sufficiencyJudgeJson())
                .contains("\"used_model\":\"qwen3.7-flash\"")
                .contains("\"verdict\":\"partial\"")
                .contains("\"fallback_used\":true")
                .contains("\"quote_repaired\":true")
                .contains("\"prompt_tokens\":500")
                .contains("\"attempts\":[")
                .doesNotContain("\"reason\"", "模型自由文本原因不应入库", "raw_response",
                        "extra_secret", "must-not-persist", "secret-a", "secret-b");
    }

    @Test
    void missingOrMalformedSufficiencyJudgeDiagnosticIsIgnored() {
        Map<String, Object> missing = basePayload();
        AgentOutcome missingOutcome = new AgentOutputValidator(store("idx-test")).validate(input(body(missing)));
        assertThat(missingOutcome.status()).isEqualTo("succeeded");
        assertThat(missingOutcome.sufficiencyJudgeJson()).isNull();

        Map<String, Object> malformed = basePayload();
        malformed.put("sufficiency_judge", "not-an-object");
        AgentOutcome malformedOutcome = new AgentOutputValidator(store("idx-test")).validate(input(body(malformed)));
        assertThat(malformedOutcome.status()).isEqualTo("succeeded");
        assertThat(malformedOutcome.sufficiencyJudgeJson()).isNull();
    }

    @Test
    void sanitizerTruncatesByCodePointWithoutSplittingSurrogate() {
        SensitiveDataSanitizer sanitizer = new SensitiveDataSanitizer();
        String value = "A\uD83D\uDE00B"; // A + emoji + B
        SensitiveDataSanitizer.Result result = sanitizer.sanitize("query", value, 2);

        assertThat(result.value()).isEqualTo("A\uD83D\uDE00");
    }
}