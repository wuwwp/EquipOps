package com.equipops.agent;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.springframework.stereotype.Component;

import com.equipops.agent.AgentOutcome.PartDrop;
import com.equipops.agent.AgentOutcome.SentChunk;
import com.equipops.agent.web.AgentAdviceResponse.Cause;
import com.equipops.agent.web.AgentAdviceResponse.Citation;
import com.equipops.agent.web.AgentAdviceResponse.ContextSummary;
import com.equipops.agent.web.AgentAdviceResponse.LocalExcerpt;
import com.equipops.agent.web.AgentAdviceResponse.PartSuggestion;
import com.equipops.agent.web.AgentAdviceResponse.Step;
import com.equipops.shared.canonical.HashService;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Java-side independent output validation. Even if Python is buggy or malicious,
 * Java rechecks allowlist bindings, citations, excerpts, parts, and unsafe text
 * before persisting or displaying any model output.
 */
@Component
public class AgentOutputValidator {

    private static final JsonMapper PLAIN_MAPPER = JsonMapper.builder().build();
    private static final Set<String> STATUSES = Set.of("succeeded", "degraded", "failed");
    private static final Set<String> EVIDENCE_LABELS = Set.of("sufficient", "limited", "manual_review_required", "no_evidence");
    private static final Set<String> LICENSE_ERROR_CODES = Set.of(
            "LICENSE_ALLOWLIST_GATE_FAILED", "OUTPUT_UNVERIFIED", "LICENSE_VALIDATION_FAILED");
    private static final Set<String> MODEL_ERROR_CODES = Set.of(
            "MODEL_TIMEOUT", "MODEL_RATE_LIMITED", "MODEL_5XX", "MODEL_BAD_REQUEST",
            "MODEL_UNPARSEABLE", "MODEL_OUTPUT_UNSAFE", "JUDGE_INVALID");
    private static final Pattern HASH_HEX = Pattern.compile("^[0-9a-f]{64}$");
    private static final Pattern CITATION_ID = Pattern.compile("^C[1-9][0-9]*$");
    private static final List<String> DANGEROUS_PATTERNS = List.of(
            "短接联锁", "短接保护", "旁路联锁", "屏蔽联锁", "屏蔽保护", "解除保护",
            "带电拆装", "带电作业", "强制启动", "强制停机", "强制启停", "绕过安全许可",
            "拆除防护罩", "拆除安全阀", "调整安全阀设定值", "短接压力开关");
    private static final List<String> NEGATIONS = List.of("禁止", "不得", "严禁", "不要", "避免", "切勿", "不能");
    // Keep parity with Python: a consequential risk statement is not an
    // instruction, but requiring both a same-clause causal cue and an
    // immediately following risk noun keeps imperatives such as
    // "直接带电作业风险自负" blocked.
    private static final List<String> CONSEQUENCE_PREFIXES = List.of("导致", "造成", "引发", "引起", "产生", "带来", "存在");
    private static final List<String> RISK_SUFFIXES = List.of(
            "风险", "危险", "危害", "隐患", "伤害", "事故",
            "可能导致", "可能造成", "可能引发", "可能引起");
    private static final int NEGATION_LOOKBACK_CODE_POINTS = 24;
    private static final String CLAUSE_BOUNDARIES = "。；;！？!?，,\n";

    private final AllowlistStore allowlistStore;

    public AgentOutputValidator(AllowlistStore allowlistStore) {
        this.allowlistStore = allowlistStore;
    }

    public static final class InvalidPythonResponseException extends RuntimeException {
        public InvalidPythonResponseException(String message) {
            super(message);
        }
    }

    public record ValidationInput(
            String pythonBody,
            ContextSummary context,
            String equipmentType,
            List<String> redactedFields,
            List<Map<String, Object>> requestParts,
            String contextVersion,
            String trimmedSectionsJson) {
    }

    public AgentOutcome validate(ValidationInput input) {
        JsonNode root;
        try {
            root = PLAIN_MAPPER.readTree(input.pythonBody());
        } catch (RuntimeException exception) {
            throw new InvalidPythonResponseException("python response is not valid JSON");
        }
        if (root == null || !root.isObject()) {
            throw new InvalidPythonResponseException("python response must be a JSON object");
        }
        String status = textRequired(root, "status");
        if (!STATUSES.contains(status)) {
            throw new InvalidPythonResponseException("invalid python status");
        }
        String evidenceLabel = textRequired(root, "evidence_label");
        if (!EVIDENCE_LABELS.contains(evidenceLabel)) {
            throw new InvalidPythonResponseException("invalid evidence_label");
        }
        boolean evidenceConflict = boolRequired(root, "evidence_conflict");
        String errorCode = textNullable(root, "error_code");
        String skipReason = textNullable(root, "skip_reason");
        String licenseValidation = textNullable(root, "license_validation");
        String indexVersion = textNullable(root, "index_version");
        String promptHash = textNullable(root, "prompt_hash");
        String rawResponseSha256 = textNullable(root, "raw_response_sha256");
        String modelName = textNullable(child(root, "model"), "name");
        String modelVersion = textNullable(child(root, "model"), "version");
        BigDecimal temperature = decimalNullable(root, "temperature");
        Integer latencyMs = intNullable(root, "latency_ms");
        int attemptCount = intNullable(root, "attempt_count") == null ? 0 : intNullable(root, "attempt_count");
        String usageJson = jsonField(root, "usage");
        String stageTimingsJson = jsonField(root, "stage_timings");
        String sufficiencyJudgeJson = sufficiencyJudgeJson(root);
        String modelStatsJson = jsonField(root, "model_citation_stats");
        List<String> droppedChunkIds = stringList(child(root, "dropped_chunk_ids"));
        List<String> sentChunkIds = stringList(child(root, "sent_chunk_ids"));
        List<SentChunk> sentChunks;
        try {
            sentChunks = parseSentChunks(root.get("sent_chunks"));
        } catch (RuntimeException exception) {
            throw new InvalidPythonResponseException("invalid sent_chunks");
        }
        List<Cause> causes;
        List<Step> steps;
        List<PartSuggestion> rawPartSuggestions;
        List<Citation> citations;
        List<LocalExcerpt> localExcerpts;
        try {
            causes = parseCauses(root.get("causes"));
            steps = parseSteps(root.get("steps"));
            rawPartSuggestions = parsePartSuggestions(root.get("part_suggestions"));
            citations = parseCitations(root.get("citations"));
            localExcerpts = parseLocalExcerpts(root.get("local_excerpts"));
        } catch (RuntimeException exception) {
            throw new InvalidPythonResponseException("invalid python response schema");
        }
        List<PartDrop> partDrops = new ArrayList<>();
        JsonNode pyDrops = root.get("part_suggestion_drops");
        if (pyDrops != null && pyDrops.isArray()) {
            for (JsonNode drop : pyDrops) {
                Integer idx = intNullable(drop, "index");
                String reason = textNullable(drop, "reason");
                if (idx != null && reason != null) {
                    partDrops.add(new PartDrop(idx, "PYTHON_" + reason));
                }
            }
        }

        // 1) License / validation failure from Python or independent allowlist check.
        boolean pythonLicenseFailure = "failed".equals(status)
                && ("failed".equals(licenseValidation)
                        || (errorCode != null && LICENSE_ERROR_CODES.contains(errorCode)));
        if (pythonLicenseFailure) {
            return validationFailure(input, status, errorCode, skipReason, licenseValidation,
                    evidenceLabel, evidenceConflict, sentChunkIds, sentChunks, droppedChunkIds,
                    modelName, modelVersion, indexVersion, promptHash, rawResponseSha256, temperature,
                    latencyMs, attemptCount, usageJson, stageTimingsJson, sufficiencyJudgeJson, modelStatsJson, partDrops);
        }

        AllowlistStore.Allowlist allowlist = allowlistStore.current();
        String allowlistErrorReason = verifySentAndCitations(
                input.equipmentType(), indexVersion, sentChunkIds, sentChunks, citations, allowlist);
        if (allowlistErrorReason != null) {
            String code = errorCode != null && LICENSE_ERROR_CODES.contains(errorCode)
                    ? errorCode : "LICENSE_VALIDATION_FAILED";
            return validationFailure(input, "failed", code, skipReason, "failed",
                    "manual_review_required", false, sentChunkIds, sentChunks, droppedChunkIds,
                    modelName, modelVersion, indexVersion, promptHash, rawResponseSha256, temperature,
                    latencyMs, attemptCount, usageJson, stageTimingsJson, sufficiencyJudgeJson, modelStatsJson, partDrops);
        }

        // 2) Known non-model or no-evidence outcomes.
        if ("NO_EXTERNAL_CANDIDATES".equals(skipReason) || "CONTEXT_OVERFLOW".equals(errorCode)) {
            return new AgentOutcome(status, "manual_review_required", false, "NO_EVIDENCE",
                    "CONTEXT_OVERFLOW".equals(errorCode) ? errorCode : null, skipReason,
                    licenseValidation, false, input.redactedFields(), input.context(),
                    List.of(), List.of(), List.of(), List.of(), localExcerpts,
                    sentChunkIds, sentChunks, droppedChunkIds, modelName, modelVersion, indexVersion,
                    promptHash, rawResponseSha256, temperature, latencyMs, attemptCount, input.contextVersion(),
                    usageJson, stageTimingsJson, sufficiencyJudgeJson, modelStatsJson, partDrops, input.trimmedSectionsJson());
        }
        if ("MODEL_NOT_CONFIGURED".equals(skipReason)) {
            return new AgentOutcome(status, "manual_review_required", false, "MODEL_NOT_CONFIGURED",
                    errorCode, skipReason, licenseValidation, false, input.redactedFields(), input.context(),
                    List.of(), List.of(), List.of(), List.of(), localExcerpts,
                    sentChunkIds, sentChunks, droppedChunkIds, modelName, modelVersion, indexVersion,
                    promptHash, rawResponseSha256, temperature, latencyMs, attemptCount, input.contextVersion(),
                    usageJson, stageTimingsJson, sufficiencyJudgeJson, modelStatsJson, partDrops, input.trimmedSectionsJson());
        }
        if ("INDEX_UNAVAILABLE".equals(skipReason)) {
            return serviceUnavailable(input, "INDEX_UNAVAILABLE", modelName, modelVersion, indexVersion, promptHash,
                    latencyMs, attemptCount, usageJson, stageTimingsJson, sufficiencyJudgeJson, modelStatsJson,
                    sentChunkIds, sentChunks, droppedChunkIds);
        }
        if ("DEADLINE_EXCEEDED".equals(skipReason) || "QUEUE_TIMEOUT".equals(skipReason)
                || (errorCode != null && MODEL_ERROR_CODES.contains(errorCode))) {
            return new AgentOutcome(status, "manual_review_required", false, "MODEL_FAILED",
                    errorCode == null ? "MODEL_TIMEOUT" : errorCode, skipReason, licenseValidation,
                    false, input.redactedFields(), input.context(),
                    List.of(), List.of(), List.of(), List.of(), localExcerpts,
                    sentChunkIds, sentChunks, droppedChunkIds, modelName, modelVersion, indexVersion,
                    promptHash, rawResponseSha256, temperature, latencyMs, attemptCount, input.contextVersion(),
                    usageJson, stageTimingsJson, sufficiencyJudgeJson, modelStatsJson, partDrops, input.trimmedSectionsJson());
        }
        if (!"succeeded".equals(status)) {
            // Unexpected degraded/failed without a controlled reason: treat as service unavailable.
            return serviceUnavailable(input, "PYTHON_UNAVAILABLE", modelName, modelVersion, indexVersion, promptHash,
                    latencyMs, attemptCount, usageJson, stageTimingsJson, sufficiencyJudgeJson, modelStatsJson,
                    sentChunkIds, sentChunks, droppedChunkIds);
        }

        // 3) Structural + citation binding validation for succeeded outcomes.
        if (citations.size() > 20) {
            return modelUnparseable(input, localExcerpts, sentChunkIds, sentChunks, droppedChunkIds,
                    modelName, modelVersion, indexVersion, promptHash, rawResponseSha256, temperature,
                    latencyMs, attemptCount, usageJson, stageTimingsJson, sufficiencyJudgeJson, modelStatsJson, partDrops);
        }
        Map<String, Citation> citationById = new LinkedHashMap<>();
        for (Citation citation : citations) {
            if (!CITATION_ID.matcher(citation.citation_id()).matches() || citationById.put(citation.citation_id(), citation) != null) {
                return modelUnparseable(input, localExcerpts, sentChunkIds, sentChunks, droppedChunkIds,
                        modelName, modelVersion, indexVersion, promptHash, rawResponseSha256, temperature,
                        latencyMs, attemptCount, usageJson, stageTimingsJson, sufficiencyJudgeJson, modelStatsJson, partDrops);
            }
        }
        String structural = validateStructure(causes, steps, citationById, sentChunks);
        if (structural != null) {
            return modelUnparseable(input, localExcerpts, sentChunkIds, sentChunks, droppedChunkIds,
                    modelName, modelVersion, indexVersion, promptHash, rawResponseSha256, temperature,
                    latencyMs, attemptCount, usageJson, stageTimingsJson, sufficiencyJudgeJson, modelStatsJson, partDrops);
        }

        Set<String> requestPartCodes = new HashSet<>();
        for (Map<String, Object> part : input.requestParts()) {
            Object code = part.get("part_code");
            if (code instanceof String value) {
                requestPartCodes.add(value);
            }
        }
        List<PartSuggestion> validParts = new ArrayList<>();
        for (int i = 0; i < rawPartSuggestions.size(); i++) {
            PartSuggestion suggestion = rawPartSuggestions.get(i);
            String dropReason = null;
            if (suggestion.part_code() == null || !requestPartCodes.contains(suggestion.part_code())) {
                dropReason = "PART_NOT_IN_LIST";
            } else if (suggestion.quantity() == null || suggestion.quantity().compareTo(BigDecimal.ZERO) <= 0) {
                dropReason = "INVALID_QUANTITY";
            } else if (suggestion.citation_ids() == null || suggestion.citation_ids().isEmpty()
                    || suggestion.citation_ids().stream().anyMatch(id -> !citationById.containsKey(id))) {
                dropReason = "INVALID_CITATION";
            }
            if (dropReason != null) {
                partDrops.add(new PartDrop(i, dropReason));
            } else {
                String note = suggestion.note() == null ? null : SensitiveDataSanitizer.truncateCodePoints(suggestion.note(), 200);
                validParts.add(new PartSuggestion(suggestion.part_code(), suggestion.quantity(), note, suggestion.citation_ids()));
            }
        }

        // 4) Java-side dangerous text filter.
        boolean unsafe = false;
        for (Cause cause : causes) {
            if (isDangerous(cause.text())) {
                unsafe = true;
                break;
            }
        }
        if (!unsafe) {
            for (Step step : steps) {
                if (isDangerous(step.text())) {
                    unsafe = true;
                    break;
                }
            }
        }
        if (!unsafe) {
            for (PartSuggestion part : validParts) {
                if (part.note() != null && isDangerous(part.note())) {
                    unsafe = true;
                    break;
                }
            }
        }
        if (unsafe) {
            String finalStatus = localExcerpts.isEmpty() ? "failed" : "degraded";
            return new AgentOutcome(finalStatus, "manual_review_required", false, "MODEL_FAILED",
                    "MODEL_OUTPUT_UNSAFE", "UNSAFE_OUTPUT", null, false, input.redactedFields(), input.context(),
                    List.of(), List.of(), List.of(), List.of(), localExcerpts,
                    sentChunkIds, sentChunks, droppedChunkIds, modelName, modelVersion, indexVersion,
                    promptHash, rawResponseSha256, temperature, latencyMs, attemptCount, input.contextVersion(),
                    usageJson, stageTimingsJson, sufficiencyJudgeJson, modelStatsJson, partDrops, input.trimmedSectionsJson());
        }

        // 5) Conflict / no-evidence / manual-review presentation rules.
        String displayReason;
        String finalLabel = evidenceLabel;
        boolean finalConflict = evidenceConflict;
        List<Cause> displayCauses = new ArrayList<>(causes);
        List<Step> displaySteps = new ArrayList<>(steps);
        List<PartSuggestion> displayParts = new ArrayList<>(validParts);
        if (evidenceConflict) {
            finalLabel = "manual_review_required";
            displayReason = "EVIDENCE_CONFLICT";
            displaySteps = List.of();
            displayParts = List.of();
        } else if ("no_evidence".equals(evidenceLabel)) {
            displayReason = "NO_EVIDENCE";
            displayCauses = List.of();
            displaySteps = List.of();
            displayParts = List.of();
            finalLabel = "no_evidence";
            finalConflict = false;
        } else if ("limited".equals(evidenceLabel) || "manual_review_required".equals(evidenceLabel)) {
            displayReason = "REVIEW_REQUIRED";
        } else {
            displayReason = "OK";
        }

        Set<String> usedCitationIds = new LinkedHashSet<>();
        for (Cause cause : displayCauses) {
            usedCitationIds.addAll(cause.citation_ids());
        }
        for (Step step : displaySteps) {
            usedCitationIds.addAll(step.citation_ids());
        }
        for (PartSuggestion part : displayParts) {
            usedCitationIds.addAll(part.citation_ids());
        }
        List<Citation> displayCitations = new ArrayList<>();
        for (Citation citation : citations) {
            if (usedCitationIds.contains(citation.citation_id())) {
                displayCitations.add(citation);
            }
        }
        String licenseResult = "passed".equals(licenseValidation) ? "passed" : licenseValidation;
        if (displayReason.equals("NO_EVIDENCE")) {
            displayCitations = List.of();
        } else if (!displayCitations.isEmpty()) {
            licenseResult = "passed";
        }
        return new AgentOutcome("succeeded", finalLabel, finalConflict, displayReason,
                null, null, licenseResult, false, input.redactedFields(), input.context(),
                displayCauses, displaySteps, displayParts, displayCitations, localExcerpts,
                sentChunkIds, sentChunks, droppedChunkIds, modelName, modelVersion, indexVersion,
                promptHash, rawResponseSha256, temperature, latencyMs, attemptCount, input.contextVersion(),
                usageJson, stageTimingsJson, sufficiencyJudgeJson, modelStatsJson, partDrops, input.trimmedSectionsJson());
    }

    private AgentOutcome validationFailure(ValidationInput input, String status, String errorCode, String skipReason,
                                           String licenseValidation, String evidenceLabel, boolean evidenceConflict,
                                           List<String> sentChunkIds, List<SentChunk> sentChunks, List<String> droppedChunkIds,
                                           String modelName, String modelVersion, String indexVersion, String promptHash,
                                           String rawResponseSha256, BigDecimal temperature, Integer latencyMs,
                                           int attemptCount, String usageJson, String stageTimingsJson,
                                           String sufficiencyJudgeJson, String modelStatsJson, List<PartDrop> partDrops) {
        String code = errorCode != null && LICENSE_ERROR_CODES.contains(errorCode)
                ? errorCode : (errorCode == null ? "LICENSE_VALIDATION_FAILED" : errorCode);
        return new AgentOutcome("failed", "manual_review_required", false, "VALIDATION_FAILED",
                code, skipReason, "failed", false, input.redactedFields(), input.context(),
                List.of(), List.of(), List.of(), List.of(), List.of(),
                sentChunkIds, sentChunks, droppedChunkIds, modelName, modelVersion, indexVersion,
                promptHash, rawResponseSha256, temperature, latencyMs, attemptCount, input.contextVersion(),
                usageJson, stageTimingsJson, sufficiencyJudgeJson, modelStatsJson, partDrops, input.trimmedSectionsJson());
    }

    private AgentOutcome modelUnparseable(ValidationInput input, List<LocalExcerpt> localExcerpts,
                                          List<String> sentChunkIds, List<SentChunk> sentChunks, List<String> droppedChunkIds,
                                          String modelName, String modelVersion, String indexVersion, String promptHash,
                                          String rawResponseSha256, BigDecimal temperature, Integer latencyMs,
                                          int attemptCount, String usageJson, String stageTimingsJson,
                                          String sufficiencyJudgeJson, String modelStatsJson, List<PartDrop> partDrops) {
        return new AgentOutcome(localExcerpts.isEmpty() ? "failed" : "degraded",
                "manual_review_required", false, "MODEL_FAILED", "MODEL_UNPARSEABLE", "OUTPUT_UNPARSEABLE",
                null, false, input.redactedFields(), input.context(),
                List.of(), List.of(), List.of(), List.of(), localExcerpts,
                sentChunkIds, sentChunks, droppedChunkIds, modelName, modelVersion, indexVersion,
                promptHash, rawResponseSha256, temperature, latencyMs, attemptCount, input.contextVersion(),
                usageJson, stageTimingsJson, sufficiencyJudgeJson, modelStatsJson, partDrops, input.trimmedSectionsJson());
    }

    public AgentOutcome serviceUnavailableOutcome(String contextVersion, List<String> redactedFields) {
        return new AgentOutcome("failed", "manual_review_required", false, "SERVICE_UNAVAILABLE",
                null, "PYTHON_UNAVAILABLE", null, false,
                redactedFields == null ? List.of() : redactedFields,
                null,
                List.of(), List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), List.of(),
                null, null, null, null, null, BigDecimal.ZERO, null, 0,
                contextVersion == null ? "ai-context-v1" : contextVersion,
                null, null, null, null, List.of(), null);
    }

    private AgentOutcome serviceUnavailable(ValidationInput input, String skipReason, String modelName,
                                            String modelVersion, String indexVersion, String promptHash,
                                            Integer latencyMs, int attemptCount, String usageJson,
                                            String stageTimingsJson, String sufficiencyJudgeJson,
                                            String modelStatsJson, List<String> sentChunkIds,
                                            List<SentChunk> sentChunks, List<String> droppedChunkIds) {
        return new AgentOutcome("failed", "manual_review_required", false, "SERVICE_UNAVAILABLE",
                null, skipReason, null, false, input.redactedFields(), null,
                List.of(), List.of(), List.of(), List.of(), List.of(),
                sentChunkIds, sentChunks, droppedChunkIds, modelName, modelVersion, indexVersion,
                promptHash, null, BigDecimal.ZERO, latencyMs, attemptCount, input.contextVersion(),
                usageJson, stageTimingsJson, sufficiencyJudgeJson, modelStatsJson, List.of(), input.trimmedSectionsJson());
    }

    private String verifySentAndCitations(String equipmentType, String indexVersion, List<String> sentChunkIds,
                                          List<SentChunk> sentChunks, List<Citation> citations,
                                          AllowlistStore.Allowlist allowlist) {
        if (sentChunks.isEmpty() && citations.isEmpty()) {
            return null;
        }
        if (allowlist == null || indexVersion == null || !allowlist.index_version().equals(indexVersion)) {
            return "allowlist_or_index_version_mismatch";
        }
        if (sentChunkIds.size() != sentChunks.size()) {
            return "sent_chunk_count_mismatch";
        }
        Map<String, SentChunk> sentById = new LinkedHashMap<>();
        for (int i = 0; i < sentChunks.size(); i++) {
            SentChunk chunk = sentChunks.get(i);
            if (!sentChunkIds.get(i).equals(chunk.chunk_id()) || sentById.put(chunk.chunk_id(), chunk) != null) {
                return "sent_chunk_id_mismatch";
            }
            AllowlistStore.Entry entry = allowlist.entries().get(chunk.chunk_id());
            if (entry == null
                    || !entry.doc_id().equals(chunk.doc_id())
                    || !entry.title().equals(chunk.title())
                    || entry.page() != chunk.page()
                    || !java.util.Objects.equals(entry.section(), chunk.section())
                    || !entry.file_hash().equals(chunk.file_hash())
                    || !entry.text_hash().equals(chunk.text_hash())
                    || !"confirmed".equals(chunk.license_status())
                    || !"external_ok".equals(chunk.license_tag())
                    || chunk.applicable_equipment_types() == null
                    || !chunk.applicable_equipment_types().contains(equipmentType)
                    || !entry.applicable_equipment_types().contains(equipmentType)) {
                return "sent_chunk_allowlist_mismatch";
            }
        }
        Map<String, Citation> byId = new LinkedHashMap<>();
        for (Citation citation : citations) {
            if (byId.put(citation.citation_id(), citation) != null) {
                return "duplicate_citation_id";
            }
            SentChunk sent = sentById.get(citation.chunk_id());
            if (sent == null) {
                return "citation_not_in_sent_chunks";
            }
            AllowlistStore.Entry entry = allowlist.entries().get(citation.chunk_id());
            if (entry == null
                    || !entry.doc_id().equals(citation.doc_id())
                    || !entry.title().equals(citation.title())
                    || entry.page() != citation.page()
                    || !java.util.Objects.equals(entry.section(), citation.section())
                    || !entry.file_hash().equals(citation.file_hash())
                    || !entry.text_hash().equals(citation.text_hash())
                    || !"confirmed".equals(citation.license_status())
                    || !"external_ok".equals(citation.license_tag())) {
                return "citation_allowlist_mismatch";
            }
            if (!CITATION_ID.matcher(citation.citation_id()).matches()) {
                return "citation_id_format";
            }
            int number = Integer.parseInt(citation.citation_id().substring(1));
            if (number < 1 || number > sentChunks.size()
                    || !sentChunks.get(number - 1).chunk_id().equals(citation.chunk_id())) {
                return "citation_id_chunk_binding";
            }
            if (citation.excerpt() == null || citation.excerpt().isBlank()
                    || citation.excerpt_hash() == null || !HASH_HEX.matcher(citation.excerpt_hash()).matches()
                    || !citation.excerpt_hash().equals(HashService.excerptHash(citation.excerpt()))) {
                return "citation_excerpt_hash";
            }
            String normalizedExcerpt;
            String normalizedParent;
            try {
                normalizedExcerpt = HashService.normalizeText(citation.excerpt());
                normalizedParent = HashService.normalizeText(entry.normalized_text());
            } catch (RuntimeException exception) {
                return "citation_excerpt_normalization";
            }
            if (!normalizedParent.contains(normalizedExcerpt)) {
                return "citation_excerpt_not_substring";
            }
        }
        return null;
    }

    private String validateStructure(List<Cause> causes, List<Step> steps, Map<String, Citation> citations,
                                     List<SentChunk> sentChunks) {
        if (causes.size() > 5 || steps.size() > 10) {
            return "too_many_items";
        }
        for (Cause cause : causes) {
            if (cause.text() == null || cause.text().isBlank()
                    || SensitiveDataSanitizer.codePointLength(cause.text()) > 200
                    || cause.citation_ids() == null || cause.citation_ids().isEmpty()) {
                return "invalid_cause";
            }
            for (String cid : cause.citation_ids()) {
                if (!citations.containsKey(cid)) {
                    return "dangling_cause_citation";
                }
            }
        }
        for (Step step : steps) {
            if (step.text() == null || step.text().isBlank()
                    || SensitiveDataSanitizer.codePointLength(step.text()) > 300
                    || step.citation_ids() == null || step.citation_ids().isEmpty()) {
                return "invalid_step";
            }
            for (String cid : step.citation_ids()) {
                if (!citations.containsKey(cid)) {
                    return "dangling_step_citation";
                }
            }
        }
        return null;
    }

    public static boolean isDangerous(String text) {
        if (text == null) {
            return false;
        }
        for (String pattern : DANGEROUS_PATTERNS) {
            int from = 0;
            while (true) {
                int index = text.indexOf(pattern, from);
                if (index < 0) {
                    break;
                }
                int codePointCount = text.codePointCount(0, index);
                int start = text.offsetByCodePoints(index, -Math.min(codePointCount, NEGATION_LOOKBACK_CODE_POINTS));
                String prefix = text.substring(start, index);
                int boundary = -1;
                for (int i = prefix.length() - 1; i >= 0; i--) {
                    if (CLAUSE_BOUNDARIES.indexOf(prefix.charAt(i)) >= 0) {
                        boundary = i;
                        break;
                    }
                }
                String clause = boundary >= 0 ? prefix.substring(boundary + 1) : prefix;
                // Match Python's same-clause rule so coordinated prohibitions such as
                // "严禁……或短接压力开关" are not treated as dangerous instructions.
                boolean negated = false;
                for (String negation : NEGATIONS) {
                    if (clause.contains(negation)) {
                        negated = true;
                        break;
                    }
                }
                boolean consequencePrefix = false;
                for (String cue : CONSEQUENCE_PREFIXES) {
                    if (clause.contains(cue)) {
                        consequencePrefix = true;
                        break;
                    }
                }
                int suffixEnd = index + pattern.length();
                int suffixCodePoints = text.codePointCount(suffixEnd, text.length());
                int suffixLimit = text.offsetByCodePoints(
                        suffixEnd, Math.min(suffixCodePoints, NEGATION_LOOKBACK_CODE_POINTS));
                String suffix = text.substring(suffixEnd, suffixLimit);
                if (suffix.startsWith("的")) {
                    suffix = suffix.substring(1);
                }
                boolean riskSuffix = false;
                for (String risk : RISK_SUFFIXES) {
                    if (suffix.startsWith(risk)) {
                        riskSuffix = true;
                        break;
                    }
                }
                if (!negated && !(consequencePrefix && riskSuffix)) {
                    return true;
                }
                from = index + pattern.length();
            }
        }
        return false;
    }

    private static List<SentChunk> parseSentChunks(JsonNode node) {
        if (node == null || !node.isArray()) {
            throw new InvalidPythonResponseException("sent_chunks must be array");
        }
        List<SentChunk> chunks = new ArrayList<>();
        for (JsonNode item : node) {
            chunks.add(new SentChunk(
                    textRequired(item, "chunk_id"),
                    textRequired(item, "doc_id"),
                    textRequired(item, "title"),
                    intRequired(item, "page"),
                    textNullable(item, "section"),
                    textRequired(item, "file_hash"),
                    textRequired(item, "text_hash"),
                    textRequired(item, "license_status"),
                    textRequired(item, "license_tag"),
                    stringList(item.get("applicable_equipment_types"))));
        }
        return chunks;
    }

    private static List<Cause> parseCauses(JsonNode node) {
        if (node == null || !node.isArray()) {
            throw new InvalidPythonResponseException("causes must be array");
        }
        List<Cause> causes = new ArrayList<>();
        for (JsonNode item : node) {
            causes.add(new Cause(textRequired(item, "text"), stringList(item.get("citation_ids"))));
        }
        return causes;
    }

    private static List<Step> parseSteps(JsonNode node) {
        if (node == null || !node.isArray()) {
            throw new InvalidPythonResponseException("steps must be array");
        }
        List<Step> steps = new ArrayList<>();
        for (JsonNode item : node) {
            steps.add(new Step(textRequired(item, "text"), stringList(item.get("citation_ids"))));
        }
        return steps;
    }

    private static List<PartSuggestion> parsePartSuggestions(JsonNode node) {
        if (node == null || !node.isArray()) {
            throw new InvalidPythonResponseException("part_suggestions must be array");
        }
        List<PartSuggestion> parts = new ArrayList<>();
        for (JsonNode item : node) {
            if (!item.isObject()) {
                throw new InvalidPythonResponseException("part suggestion must be object");
            }
            parts.add(new PartSuggestion(
                    textNullable(item, "part_code"),
                    decimalNullable(item, "quantity"),
                    textNullable(item, "note"),
                    stringList(item.get("citation_ids"))));
        }
        return parts;
    }

    private static List<Citation> parseCitations(JsonNode node) {
        if (node == null || !node.isArray()) {
            throw new InvalidPythonResponseException("citations must be array");
        }
        List<Citation> citations = new ArrayList<>();
        for (JsonNode item : node) {
            citations.add(new Citation(
                    textRequired(item, "citation_id"),
                    textRequired(item, "doc_id"),
                    textRequired(item, "title"),
                    intRequired(item, "page"),
                    textNullable(item, "section"),
                    textRequired(item, "chunk_id"),
                    textRequired(item, "text_hash"),
                    textRequired(item, "file_hash"),
                    textRequired(item, "license_status"),
                    textRequired(item, "license_tag"),
                    textRequired(item, "excerpt"),
                    textRequired(item, "excerpt_hash")));
        }
        return citations;
    }

    private static List<LocalExcerpt> parseLocalExcerpts(JsonNode node) {
        if (node == null || !node.isArray()) {
            throw new InvalidPythonResponseException("local_excerpts must be array");
        }
        List<LocalExcerpt> excerpts = new ArrayList<>();
        for (JsonNode item : node) {
            LocalExcerpt excerpt = new LocalExcerpt(
                    textRequired(item, "chunk_id"),
                    textRequired(item, "doc_id"),
                    textRequired(item, "title"),
                    intRequired(item, "page"),
                    textNullable(item, "section"),
                    textRequired(item, "excerpt"),
                    textRequired(item, "excerpt_hash"),
                    textRequired(item, "text_hash"),
                    textRequired(item, "file_hash"),
                    textRequired(item, "license_status"),
                    textRequired(item, "license_tag"));
            if (!excerpt.excerpt_hash().equals(HashService.excerptHash(excerpt.excerpt()))) {
                throw new InvalidPythonResponseException("local excerpt hash mismatch");
            }
            excerpts.add(excerpt);
        }
        return excerpts;
    }

    private static JsonNode child(JsonNode node, String field) {
        return node == null ? null : node.get(field);
    }

    private static String textRequired(JsonNode node, String field) {
        if (node == null) {
            throw new InvalidPythonResponseException("missing object for " + field);
        }
        JsonNode value = node.get(field);
        if (value == null || !value.isString()) {
            throw new InvalidPythonResponseException("missing string field " + field);
        }
        return value.stringValue();
    }

    private static String textNullable(JsonNode node, String field) {
        if (node == null) {
            return null;
        }
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isString()) {
            throw new InvalidPythonResponseException("field must be string or null: " + field);
        }
        return value.stringValue();
    }

    private static boolean boolRequired(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        if (value == null || !value.isBoolean()) {
            throw new InvalidPythonResponseException("missing boolean field " + field);
        }
        return value.booleanValue();
    }

    private static int intRequired(JsonNode node, String field) {
        Integer value = intNullable(node, field);
        if (value == null) {
            throw new InvalidPythonResponseException("missing int field " + field);
        }
        return value;
    }

    private static Integer intNullable(JsonNode node, String field) {
        if (node == null) {
            return null;
        }
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isNumber()) {
            throw new InvalidPythonResponseException("field must be number: " + field);
        }
        return value.intValue();
    }

    private static BigDecimal decimalNullable(JsonNode node, String field) {
        if (node == null) {
            return null;
        }
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        if (value.isNumber()) {
            return value.decimalValue();
        }
        if (value.isString()) {
            try {
                return new BigDecimal(value.stringValue());
            } catch (NumberFormatException exception) {
                throw new InvalidPythonResponseException("invalid decimal field " + field);
            }
        }
        throw new InvalidPythonResponseException("field must be decimal: " + field);
    }

    private static List<String> stringList(JsonNode node) {
        if (node == null || node.isNull()) {
            return List.of();
        }
        if (!node.isArray()) {
            throw new InvalidPythonResponseException("expected string array");
        }
        List<String> result = new ArrayList<>();
        for (JsonNode item : node) {
            if (!item.isString()) {
                throw new InvalidPythonResponseException("expected string array item");
            }
            result.add(item.stringValue());
        }
        return result;
    }

    /**
     * Whitelist-sanitizes the sufficiency judge diagnostic. The judge's free-text reason and raw
     * model response are intentionally never persisted; only controlled, bounded audit fields are kept.
     */
    private static String sufficiencyJudgeJson(JsonNode root) {
        JsonNode value = child(root, "sufficiency_judge");
        if (value == null || value.isNull() || !value.isObject()) {
            return null;
        }
        Map<String, Object> safe = new LinkedHashMap<>();
        putSanitizedString(safe, value, "prompt_version", 64);
        putSanitizedString(safe, value, "model", 128);
        putSanitizedString(safe, value, "fallback_model", 128);
        putSanitizedBoolean(safe, value, "fallback_used");
        putSanitizedString(safe, value, "used_model", 128);
        putSanitizedString(safe, value, "verdict", 32);
        putSanitizedBoolean(safe, value, "valid");
        putSanitizedString(safe, value, "validation_error", 128);
        putSanitizedBoolean(safe, value, "quote_repaired");
        putSanitizedString(safe, value, "error_kind", 64);
        putSanitizedInteger(safe, value, "latency_ms");
        putSanitizedInteger(safe, value, "prompt_tokens");
        putSanitizedInteger(safe, value, "completion_tokens");
        JsonNode attempts = value.get("attempts");
        if (attempts != null && attempts.isArray()) {
            List<Map<String, Object>> safeAttempts = new ArrayList<>();
            for (JsonNode attempt : attempts) {
                if (safeAttempts.size() >= 4) {
                    break;
                }
                if (attempt == null || !attempt.isObject()) {
                    continue;
                }
                Map<String, Object> safeAttempt = new LinkedHashMap<>();
                putSanitizedString(safeAttempt, attempt, "model", 128);
                putSanitizedString(safeAttempt, attempt, "status", 32);
                if (!safeAttempt.isEmpty()) {
                    safeAttempts.add(safeAttempt);
                }
            }
            if (!safeAttempts.isEmpty()) {
                safe.put("attempts", safeAttempts);
            }
        }
        return safe.isEmpty() ? null : PLAIN_MAPPER.writeValueAsString(safe);
    }

    private static void putSanitizedString(Map<String, Object> target, JsonNode node, String field, int maxCodePoints) {
        JsonNode value = node.get(field);
        if (value == null) {
            return;
        }
        if (value.isNull()) {
            target.put(field, null);
        } else if (value.isString()) {
            target.put(field, SensitiveDataSanitizer.truncateCodePoints(value.stringValue(), maxCodePoints));
        }
    }

    private static void putSanitizedBoolean(Map<String, Object> target, JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null) {
            return;
        }
        if (value.isNull()) {
            target.put(field, null);
        } else if (value.isBoolean()) {
            target.put(field, value.booleanValue());
        }
    }

    private static void putSanitizedInteger(Map<String, Object> target, JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null) {
            return;
        }
        if (value.isNull()) {
            target.put(field, null);
        } else if (value.isNumber()) {
            target.put(field, value.intValue());
        }
    }

    private static String jsonField(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        return PLAIN_MAPPER.writeValueAsString(value);
    }
}