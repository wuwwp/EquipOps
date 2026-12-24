package com.equipops.agent;

import java.sql.ResultSetMetaData;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

@Repository
public class AgentRunRepository {

    private static final String INSERT_SQL = """
            insert into agent_run (
                work_order_id, requested_by, idempotency_record_id, request_hash,
                work_order_status_history_id, repair_cycle_id, permit_version,
                captured_at, telemetry_latest_at, snapshot_stale, status, error_code,
                display_reason, evidence_label, evidence_conflict, review_required,
                license_validation, input_redacted, redacted_fields, temperature,
                prompt_hash, index_version, model_name, model_version, latency_ms,
                usage_json, attempt_count, stage_timings, sufficiency_judge, trimmed_sections,
                dropped_chunk_ids, raw_response_sha256, skip_reason, model_citation_stats,
                part_suggestion_drops, response_hash, context_version, sent_chunk_ids,
                sent_chunks, citations, local_excerpts, part_suggestions, context_summary,
                output, external_sanitization, created_at
            ) values (
                :work_order_id, :requested_by, :idempotency_record_id, :request_hash,
                :work_order_status_history_id, :repair_cycle_id, :permit_version,
                :captured_at, :telemetry_latest_at, :snapshot_stale, :status, :error_code,
                :display_reason, :evidence_label, :evidence_conflict, :review_required,
                :license_validation, :input_redacted, :redacted_fields, :temperature,
                :prompt_hash, :index_version, :model_name, :model_version, :latency_ms,
                :usage_json, :attempt_count, :stage_timings, :sufficiency_judge, :trimmed_sections,
                :dropped_chunk_ids, :raw_response_sha256, :skip_reason, :model_citation_stats,
                :part_suggestion_drops, :response_hash, :context_version, :sent_chunk_ids,
                :sent_chunks, :citations, :local_excerpts, :part_suggestions, :context_summary,
                :output, :external_sanitization, :created_at
            )
            """;

    private final JdbcTemplate jdbcTemplate;
    private final NamedParameterJdbcTemplate namedTemplate;

    public AgentRunRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
        this.namedTemplate = new NamedParameterJdbcTemplate(jdbcTemplate);
    }

    public long insert(Map<String, Object> values) {
        MapSqlParameterSource params = new MapSqlParameterSource(values);
        KeyHolder keyHolder = new GeneratedKeyHolder();
        namedTemplate.update(INSERT_SQL, params, keyHolder, new String[] {"id"});
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("agent_run insert did not return a generated key");
        }
        return key.longValue();
    }

    public void updateResponseHash(long id, String responseHash) {
        jdbcTemplate.update("update agent_run set response_hash = ? where id = ?", responseHash, id);
    }

    public Optional<Map<String, Object>> findById(long id) {
        List<Map<String, Object>> rows = jdbcTemplate.query(
                "select * from agent_run where id = ?",
                (rs, rowNum) -> {
                    ResultSetMetaData meta = rs.getMetaData();
                    Map<String, Object> row = new LinkedHashMap<>();
                    for (int i = 1; i <= meta.getColumnCount(); i++) {
                        row.put(meta.getColumnLabel(i), rs.getObject(i));
                    }
                    return row;
                },
                id);
        return rows.stream().findFirst();
    }
}