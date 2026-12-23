package com.equipops.agent.web;

import java.math.BigDecimal;
import java.util.List;

public record AgentAdviceResponse(
        long agent_run_id,
        String status,
        String evidence_label,
        boolean evidence_conflict,
        String display_reason,
        boolean input_redacted,
        List<String> redacted_fields,
        ContextSummary context_summary,
        boolean snapshot_stale,
        List<Cause> causes,
        List<Step> steps,
        List<PartSuggestion> part_suggestions,
        List<Citation> citations,
        List<LocalExcerpt> local_excerpts,
        boolean review_required) {

    public record ContextSummary(
            WorkOrderContext work_order,
            TelemetrySummary telemetry,
            List<SimilarWorkOrder> similar_work_orders) {
    }

    public record WorkOrderContext(
            long id,
            String status,
            Long repair_cycle_id,
            Long status_history_id,
            Integer permit_version,
            String captured_at) {
    }

    public record TelemetrySummary(
            boolean available,
            boolean simulated,
            boolean online,
            boolean stale,
            String latest_at,
            List<Metric> metrics,
            String note) {
    }

    public record Metric(String code, String name, String value, String unit) {
    }

    public record SimilarWorkOrder(
            String source_work_order_no,
            String completed_at,
            String cause,
            String measures,
            String test_result) {
    }

    public record Cause(String text, List<String> citation_ids) {
    }

    public record Step(String text, List<String> citation_ids) {
    }

    public record PartSuggestion(String part_code, BigDecimal quantity, String note, List<String> citation_ids) {
    }

    public record Citation(
            String citation_id,
            String doc_id,
            String title,
            int page,
            String section,
            String chunk_id,
            String text_hash,
            String file_hash,
            String license_status,
            String license_tag,
            String excerpt,
            String excerpt_hash) {
    }

    public record LocalExcerpt(
            String chunk_id,
            String doc_id,
            String title,
            int page,
            String section,
            String excerpt,
            String excerpt_hash,
            String text_hash,
            String file_hash,
            String license_status,
            String license_tag) {
    }
}