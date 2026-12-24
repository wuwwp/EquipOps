package com.equipops.agent;

import java.math.BigDecimal;
import java.util.List;

import com.equipops.agent.web.AgentAdviceResponse.Cause;
import com.equipops.agent.web.AgentAdviceResponse.Citation;
import com.equipops.agent.web.AgentAdviceResponse.ContextSummary;
import com.equipops.agent.web.AgentAdviceResponse.LocalExcerpt;
import com.equipops.agent.web.AgentAdviceResponse.PartSuggestion;
import com.equipops.agent.web.AgentAdviceResponse.Step;

/**
 * Internal, already-sanitized structured facts captured from Python/Java. Keep
 * only controlled fields; never raw prompts, raw model responses, or raw PII.
 */
public record AgentOutcome(
        String status,
        String evidenceLabel,
        boolean evidenceConflict,
        String displayReason,
        String errorCode,
        String skipReason,
        String licenseValidation,
        boolean inputRedacted,
        List<String> redactedFields,
        ContextSummary context,
        List<Cause> causes,
        List<Step> steps,
        List<PartSuggestion> partSuggestions,
        List<Citation> citations,
        List<LocalExcerpt> localExcerpts,
        List<String> sentChunkIds,
        List<SentChunk> sentChunks,
        List<String> droppedChunkIds,
        String modelName,
        String modelVersion,
        String indexVersion,
        String promptHash,
        String rawResponseSha256,
        BigDecimal temperature,
        Integer latencyMs,
        Integer attemptCount,
        String contextVersion,
        String usageJson,
        String stageTimingsJson,
        String sufficiencyJudgeJson,
        String modelCitationStatsJson,
        List<PartDrop> partDrops,
        String trimmedSectionsJson) {

    public boolean reviewRequired() {
        return !("succeeded".equals(status) && "OK".equals(displayReason));
    }

    public boolean hasAiContent() {
        return !causes.isEmpty() || !steps.isEmpty() || !partSuggestions.isEmpty();
    }

    public boolean shouldPersistOutput() {
        return !"failed".equals(status);
    }

    public record Snapshot(
            long workOrderId,
            long statusHistoryId,
            Long repairCycleId,
            Integer permitVersion,
            String capturedAt,
            String telemetryLatestAt) {
    }

    public record PartDrop(int index, String reason) {
    }

    public record SentChunk(
            String chunk_id,
            String doc_id,
            String title,
            int page,
            String section,
            String file_hash,
            String text_hash,
            String license_status,
            String license_tag,
            List<String> applicable_equipment_types) {
    }
}