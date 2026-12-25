package com.equipops.agent;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.LongSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.equipops.agent.AgentOutcome.PartDrop;
import com.equipops.agent.AgentOutcome.SentChunk;
import com.equipops.agent.web.AgentAdviceResponse;
import com.equipops.agent.web.AgentAdviceResponse.Cause;
import com.equipops.agent.web.AgentAdviceResponse.Citation;
import com.equipops.agent.web.AgentAdviceResponse.ContextSummary;
import com.equipops.agent.web.AgentAdviceResponse.LocalExcerpt;
import com.equipops.agent.web.AgentAdviceResponse.PartSuggestion;
import com.equipops.agent.web.AgentAdviceResponse.Step;
import com.equipops.identity.CurrentUserProfile;
import com.equipops.shared.audit.AuditEntry;
import com.equipops.shared.audit.AuditRecorder;
import com.equipops.shared.canonical.CanonicalizationException;
import com.equipops.shared.canonical.HashService;
import com.equipops.shared.config.EquipOpsProperties;
import com.equipops.shared.idempotency.IdempotencyClaimRequest;
import com.equipops.shared.idempotency.IdempotencyClaimResult;
import com.equipops.shared.idempotency.IdempotencyConstants;
import com.equipops.shared.idempotency.IdempotencyKeys;
import com.equipops.shared.idempotency.IdempotencyRecord;
import com.equipops.shared.idempotency.IdempotencyRequest;
import com.equipops.shared.idempotency.IdempotencyResult;
import com.equipops.shared.idempotency.IdempotencyStore;
import com.equipops.shared.idempotency.IdempotencyTransactionRunner;
import com.equipops.shared.idempotency.IdempotentCommandExecutor;
import com.equipops.shared.idempotency.TransactionLockRetry;
import com.equipops.shared.security.Role;
import com.equipops.shared.security.WorkOrderAccessPolicy;
import com.equipops.shared.security.WorkOrderScope;
import com.equipops.shared.web.ApiException;
import com.equipops.shared.web.StrictJson;
import com.equipops.shared.web.TraceIdFilter;
import com.equipops.workorder.query.WorkOrderQueryRepository;
import com.equipops.workorder.query.WorkOrderQueryRepository.WorkOrderRow;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Service
public class AgentAdviceService {

    static final String ENDPOINT = "POST /api/work-orders/{id}/advice";
    private static final Logger log = LoggerFactory.getLogger(AgentAdviceService.class);
    private static final JsonMapper PLAIN_MAPPER = JsonMapper.builder().build();
    private static final int MAX_QUERY_CP = 500;

    private final WorkOrderQueryRepository workOrderQueryRepository;
    private final AgentContextBuilder contextBuilder;
    private final AgentSnapshotRepository snapshotRepository;
    private final AgentOutputValidator outputValidator;
    private final PythonAgentClient pythonClient;
    private final IdempotencyStore idempotencyStore;
    private final IdempotencyTransactionRunner transactionRunner;
    private final AgentRunRepository agentRunRepository;
    private final AuditRecorder auditRecorder;
    private final AgentAdviceProperties adviceProperties;
    private final EquipOpsProperties properties;
    private final JsonMapper jsonMapper;
    private final Clock clock;
    private final LongSupplier nanoTime;

    @Autowired
    public AgentAdviceService(WorkOrderQueryRepository workOrderQueryRepository,
                              AgentContextBuilder contextBuilder,
                              AgentSnapshotRepository snapshotRepository,
                              AgentOutputValidator outputValidator,
                              PythonAgentClient pythonClient,
                              IdempotencyStore idempotencyStore,
                              IdempotencyTransactionRunner transactionRunner,
                              AgentRunRepository agentRunRepository,
                              AuditRecorder auditRecorder,
                              AgentAdviceProperties adviceProperties,
                              EquipOpsProperties properties,
                              JsonMapper jsonMapper,
                              Clock clock) {
        this(workOrderQueryRepository, contextBuilder, snapshotRepository, outputValidator, pythonClient,
                idempotencyStore, transactionRunner, agentRunRepository, auditRecorder, adviceProperties,
                properties, jsonMapper, clock, System::nanoTime);
    }

    AgentAdviceService(WorkOrderQueryRepository workOrderQueryRepository,
                       AgentContextBuilder contextBuilder,
                       AgentSnapshotRepository snapshotRepository,
                       AgentOutputValidator outputValidator,
                       PythonAgentClient pythonClient,
                       IdempotencyStore idempotencyStore,
                       IdempotencyTransactionRunner transactionRunner,
                       AgentRunRepository agentRunRepository,
                       AuditRecorder auditRecorder,
                       AgentAdviceProperties adviceProperties,
                       EquipOpsProperties properties,
                       JsonMapper jsonMapper,
                       Clock clock,
                       LongSupplier nanoTime) {
        this.workOrderQueryRepository = workOrderQueryRepository;
        this.contextBuilder = contextBuilder;
        this.snapshotRepository = snapshotRepository;
        this.outputValidator = outputValidator;
        this.pythonClient = pythonClient;
        this.idempotencyStore = idempotencyStore;
        this.transactionRunner = transactionRunner;
        this.agentRunRepository = agentRunRepository;
        this.auditRecorder = auditRecorder;
        this.adviceProperties = adviceProperties;
        this.properties = properties;
        this.jsonMapper = jsonMapper;
        this.clock = clock;
        this.nanoTime = nanoTime;
    }

    public String validateAdviceBody(String rawBody) {
        if (rawBody == null || rawBody.isEmpty()) {
            return null;
        }
        var request = StrictJson.bind(rawBody, AgentAdviceRequestHolder.class);
        String query = request.query();
        if (query != null && query.codePointCount(0, query.length()) > MAX_QUERY_CP) {
            throw ApiException.badRequest("query 不能超过 500 字");
        }
        return query == null || query.isBlank() ? null : query;
    }

    /** Separate top-level holder keeps StrictJson binding explicit and testable. */
    public record AgentAdviceRequestHolder(@com.equipops.shared.web.StrictField(nullable = true) String query) {
    }

    public IdempotencyResult<AgentAdviceResponse> advise(long workOrderId,
                                                        CurrentUserProfile actor,
                                                        String idempotencyKey,
                                                        String rawBody,
                                                        String explicitQuery,
                                                        String path,
                                                        String queryString,
                                                        String ip) {
        if (!"technician".equals(actor.role())) {
            throw ApiException.forbidden("仅维修工可发起 AI 建议");
        }
        long actorId = actor.id();
        if (workOrderId < 1) {
            throw ApiException.badRequest("工单 ID 不合法");
        }
        IdempotencyKeys.requireValid(idempotencyKey);
        IdempotencyRequest idempotencyRequest = new IdempotencyRequest(
                actorId, ENDPOINT, idempotencyKey, "POST", path, queryString,
                rawBody == null || rawBody.isEmpty() ? null : rawBody);
        String requestHash;
        try {
            requestHash = idempotencyRequest.requestHash();
        } catch (CanonicalizationException exception) {
            throw ApiException.badRequest("请求参数不合法");
        }

        WorkOrderRow row = workOrderQueryRepository.findWorkOrderById(workOrderId)
                .orElseThrow(AgentErrors::notFound);
        WorkOrderScope viewScope = WorkOrderAccessPolicy.scopeFor(
                Role.TECHNICIAN, actorId, actor.workshop());
        if (!canViewWorkOrder(row, viewScope)) {
            throw AgentErrors.outOfScope();
        }
        // Entry condition: current assignee, in_progress. A paused/completed/transferred
        // work order returns 409 before any idempotency replay, even for an old key.
        if (!WorkOrderAccessPolicy.isAssignedTo(actorId, row.assignedTo())
                || !"in_progress".equals(row.status())) {
            throw AgentErrors.invalidTransition();
        }

        long startNanos = nanoTime.getAsLong();
        long finishReserveNanos = adviceProperties.finishReserveMs() * 1_000_000L;
        long deadlineNanos = startNanos + adviceProperties.totalBudgetMs() * 1_000_000L;
        Instant claimNow = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        String ownerToken = IdempotentCommandExecutor.newOwnerToken();
        IdempotencyClaimResult claim = claimWithLockRetry(new IdempotencyClaimRequest(
                actorId, ENDPOINT, idempotencyKey, requestHash, ownerToken,
                claimNow,
                claimNow.plus(IdempotencyConstants.LEASE_DURATION),
                claimNow.plus(IdempotencyConstants.RETENTION_DURATION)));

        switch (claim.status()) {
            case CONFLICT -> throw AgentErrors.conflict("IDEMPOTENCY_KEY_CONFLICT", "相同 Idempotency-Key 的请求内容不一致");
            case IN_PROGRESS -> throw AgentErrors.conflict("IDEMPOTENCY_IN_PROGRESS", "相同 Idempotency-Key 的请求正在处理中");
            case REPLAY -> {
                return replayCompleted(claim.record(), workOrderId, actorId, requestHash);
            }
            default -> {
            }
        }

        IdempotencyRecord owned = claim.record();
        boolean placeholderLive = true;
        try {
            AgentContextBuilder.BuiltContext built;
            try {
                built = contextBuilder.build(row, actorId, explicitQuery);
            } catch (ApiException exception) {
                throw exception;
            }
            AgentOutcome outcome;
            long remainingForPythonMs = (deadlineNanos - nanoTime.getAsLong()) / 1_000_000L
                    - adviceProperties.finishReserveMs();
            if (remainingForPythonMs <= 500L) {
                outcome = unavailableOutcome("DEADLINE_EXCEEDED", built, null);
            } else {
                String requestJson = pythonRequestJson(built, remainingForPythonMs);
                long httpTimeoutMs = Math.min(adviceProperties.httpMaxSeconds() * 1000L,
                        Math.max(1000L, remainingForPythonMs + 2000L));
                try {
                    PythonAgentClient.PythonResponse pythonResponse =
                            pythonClient.advise(requestJson, properties.agent().internalToken(), httpTimeoutMs);
                    try {
                        outcome = outputValidator.validate(new AgentOutputValidator.ValidationInput(
                                pythonResponse.body(),
                                built.summary(),
                                built.equipmentType(),
                                built.redactedFields(),
                                built.requestParts(),
                                adviceProperties.contextVersion(),
                                jsonOrNull(built.trimmedSections())));
                    } catch (AgentOutputValidator.InvalidPythonResponseException exception) {
                        log.warn("Python agent returned invalid response [work_order_id={} reason={}]",
                                workOrderId, exception.getMessage());
                        outcome = unavailableOutcome("PYTHON_INVALID_RESPONSE", built, null);
                    }
                } catch (PythonAgentClient.PythonAgentException exception) {
                    log.warn("Python agent call failed [work_order_id={} kind={} status={}]",
                            workOrderId, exception.kind(), exception.httpStatus());
                    outcome = unavailableOutcome(exception.kind() == PythonAgentClient.PythonAgentException.Kind.TIMEOUT
                            ? "PYTHON_TIMEOUT" : "PYTHON_UNAVAILABLE", built, null);
                } catch (RuntimeException exception) {
                    log.warn("Python agent call failed unexpectedly [work_order_id={} type={}]",
                            workOrderId, exception.getClass().getSimpleName());
                    outcome = unavailableOutcome("PYTHON_UNAVAILABLE", built, null);
                }
            }
            int latencyMs = (int) Math.min(Integer.MAX_VALUE,
                    Math.max(0L, (nanoTime.getAsLong() - startNanos) / 1_000_000L));
            String trimmedSectionsJson = jsonOrNull(built.trimmedSections());
            String sanitizationJson = jsonOrNull(built.sanitizationSummary());

            final AgentContextBuilder.BuiltContext finalBuilt = built;
            final AgentOutcome finalOutcome = outcome;
            TransactionLockRetry.Attempt<CompletedRun> attempt = TransactionLockRetry.inReadCommitted(
                    transactionRunner,
                    () -> persistFinal(workOrderId, actorId, idempotencyKey, requestHash, owned,
                            ownerToken, idempotencyRequest, finalBuilt, finalOutcome, latencyMs, ip),
                    "ai advice finalize work_order_id=" + workOrderId);
            if (attempt.exhausted()) {
                CleanupOutcome cleanup = cleanupOwnedRecord(actorId, idempotencyKey, ownerToken);
                placeholderLive = false;
                if (cleanup == CleanupOutcome.OWNER_LOST) {
                    throw AgentErrors.ownerLost();
                }
                log.error("AI advice finalize lock retries exhausted [work_order_id={} attempts={} cleanup={}]",
                        workOrderId, attempt.attempts(), cleanup);
                throw TransactionLockRetry.concurrentConflict();
            }
            return attempt.value().result();
        } catch (OwnerLostSignal signal) {
            placeholderLive = false;
            throw AgentErrors.ownerLost();
        } catch (RuntimeException exception) {
            if (exception instanceof ApiException api && "IDEMPOTENCY_OWNER_LOST".equals(api.code())) {
                placeholderLive = false;
                throw exception;
            }
            if (placeholderLive) {
                CleanupOutcome cleanup = cleanupOwnedRecord(actorId, idempotencyKey, ownerToken);
                if (cleanup == CleanupOutcome.OWNER_LOST) {
                    throw AgentErrors.ownerLost();
                }
                if (cleanup == CleanupOutcome.FAILED) {
                    log.error("AI advice idempotency cleanup failed [work_order_id={} actor_id={}]",
                            workOrderId, actorId);
                }
            }
            throw exception;
        }
    }

    private CompletedRun persistFinal(long workOrderId, long actorId, String idempotencyKey,
                                     String requestHash, IdempotencyRecord owned, String ownerToken,
                                     IdempotencyRequest idempotencyRequest,
                                     AgentContextBuilder.BuiltContext built, AgentOutcome outcome,
                                     int latencyMs, String ip) {
        Optional<AgentSnapshotRepository.SnapshotState> locked = snapshotRepository.lockAndRead(workOrderId);
        if (locked.isEmpty()) {
            throw AgentErrors.notFound();
        }
        AgentSnapshotRepository.SnapshotState current = locked.get();
        IdempotencyRecord fresh = idempotencyStore.findByScope(actorId, ENDPOINT, idempotencyKey)
                .orElseThrow(OwnerLostSignal::new);
        if (!fresh.isProcessing() || !Objects.equals(fresh.ownerToken(), ownerToken)
                || !requestHash.equals(fresh.requestHash())) {
            throw new OwnerLostSignal();
        }
        AgentOutcome.Snapshot snapshot = built.snapshot();
        boolean stale = !current.matches(snapshot)
                || !"in_progress".equals(current.status())
                || !WorkOrderAccessPolicy.isAssignedTo(actorId, current.assignedTo())
                || !"in_progress".equals(current.statusHistoryToStatus());

        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        String responseDisplayReason = stale ? "STALE_SNAPSHOT" : outcome.displayReason();
        boolean reviewRequired = stale || outcome.reviewRequired();
        String storedOutputJson = outcome.shouldPersistOutput() ? outputJson(outcome) : null;

        Map<String, Object> values = new LinkedHashMap<>();
        values.put("work_order_id", workOrderId);
        values.put("requested_by", actorId);
        values.put("idempotency_record_id", owned.id());
        values.put("request_hash", requestHash);
        values.put("work_order_status_history_id", snapshot.statusHistoryId());
        values.put("repair_cycle_id", snapshot.repairCycleId());
        values.put("permit_version", snapshot.permitVersion());
        values.put("captured_at", Timestamp.from(Instant.parse(snapshot.capturedAt())));
        values.put("telemetry_latest_at", snapshot.telemetryLatestAt() == null ? null
                : Timestamp.from(Instant.parse(snapshot.telemetryLatestAt())));
        values.put("snapshot_stale", stale ? 1 : 0);
        values.put("status", outcome.status());
        values.put("error_code", outcome.errorCode());
        values.put("display_reason", responseDisplayReason);
        values.put("evidence_label", outcome.evidenceLabel());
        values.put("evidence_conflict", outcome.evidenceConflict() ? 1 : 0);
        values.put("review_required", reviewRequired ? 1 : 0);
        values.put("license_validation", outcome.licenseValidation());
        values.put("input_redacted", outcome.inputRedacted() ? 1 : 0);
        values.put("redacted_fields", json(outcome.redactedFields()));
        values.put("temperature", outcome.temperature() == null ? BigDecimal.ZERO : outcome.temperature());
        values.put("prompt_hash", outcome.promptHash());
        values.put("index_version", outcome.indexVersion());
        values.put("model_name", outcome.modelName());
        values.put("model_version", outcome.modelVersion());
        values.put("latency_ms", latencyMs);
        values.put("usage_json", outcome.usageJson());
        values.put("attempt_count", outcome.attemptCount() == null ? 0 : outcome.attemptCount());
        values.put("stage_timings", outcome.stageTimingsJson());
        values.put("sufficiency_judge", outcome.sufficiencyJudgeJson());
        values.put("trimmed_sections", jsonOrNull(built.trimmedSections()));
        values.put("dropped_chunk_ids", json(outcome.droppedChunkIds() == null ? List.of() : outcome.droppedChunkIds()));
        values.put("raw_response_sha256", outcome.rawResponseSha256());
        values.put("skip_reason", outcome.skipReason());
        values.put("model_citation_stats", outcome.modelCitationStatsJson());
        values.put("part_suggestion_drops", json(outcome.partDrops() == null ? List.of() : outcome.partDrops()));
        values.put("response_hash", null);
        values.put("context_version", adviceProperties.contextVersion());
        values.put("sent_chunk_ids", json(outcome.sentChunkIds() == null ? List.of() : outcome.sentChunkIds()));
        values.put("sent_chunks", json(outcome.sentChunks() == null ? List.of() : outcome.sentChunks()));
        values.put("citations", json(outcome.citations() == null ? List.of() : outcome.citations()));
        values.put("local_excerpts", json(outcome.localExcerpts() == null ? List.of() : outcome.localExcerpts()));
        values.put("part_suggestions", json(outcome.partSuggestions() == null ? List.of() : outcome.partSuggestions()));
        values.put("context_summary", outcome.context() == null ? null : json(outcome.context()));
        values.put("output", storedOutputJson);
        values.put("external_sanitization", json(built.sanitizationSummary()));
        values.put("created_at", Timestamp.from(now));

        long runId = agentRunRepository.insert(values);
        AgentAdviceResponse response = buildResponse(runId, outcome, stale);
        String responseBody = jsonMapper.writeValueAsString(response);
        String responseHash = HashService.responseHash(responseBody);
        agentRunRepository.updateResponseHash(runId, responseHash);

        Map<String, Object> auditAfter = new LinkedHashMap<>();
        auditAfter.put("work_order_id", workOrderId);
        auditAfter.put("status", outcome.status());
        auditAfter.put("display_reason", responseDisplayReason);
        auditAfter.put("error_code", outcome.errorCode());
        auditAfter.put("skip_reason", outcome.skipReason());
        auditAfter.put("snapshot_stale", stale);
        auditAfter.put("review_required", reviewRequired);
        auditAfter.put("license_validation", outcome.licenseValidation());
        auditAfter.put("model", outcome.modelName());
        auditAfter.put("index_version", outcome.indexVersion());
        auditAfter.put("prompt_hash", outcome.promptHash());
        auditAfter.put("attempt_count", outcome.attemptCount());
        auditAfter.put("latency_ms", latencyMs);
        auditAfter.put("response_hash", responseHash);
        auditAfter.put("part_suggestion_drops", outcome.partDrops());
        auditAfter.put("model_citation_stats", outcome.modelCitationStatsJson());
        auditAfter.put("external_sanitization", built.sanitizationSummary());
        auditRecorder.record(new AuditEntry(
                actorId, "technician", "agent.advice_generated", "agent_run", runId,
                null, auditAfter, TraceIdFilter.currentTraceId(), ip, now));

        boolean completed = idempotencyStore.complete(actorId, ENDPOINT, idempotencyKey, ownerToken,
                200, responseBody, now);
        if (!completed) {
            throw new OwnerLostSignal();
        }
        return new CompletedRun(new IdempotencyResult<>(200, response, false));
    }

    public Map<String, Object> getRun(long runId, CurrentUserProfile user) {
        if (runId < 1) {
            throw ApiException.badRequest("AgentRun ID 不合法");
        }
        Role role = Role.fromClaim(user.role()).orElse(null);
        if (role != Role.SUPERVISOR && role != Role.TECHNICIAN) {
            throw ApiException.forbidden("无权限查看 AI 运行记录");
        }
        Map<String, Object> row = agentRunRepository.findById(runId).orElseThrow(AgentErrors::notFound);
        long workOrderId = asLong(row.get("work_order_id"));
        boolean auditView = role == Role.SUPERVISOR;
        String view;
        if (auditView) {
            view = "audit";
        } else {
            WorkOrderRow workOrder = workOrderQueryRepository.findWorkOrderById(workOrderId)
                    .orElseThrow(AgentErrors::notFound);
            WorkOrderScope viewScope = WorkOrderAccessPolicy.scopeFor(
                    Role.TECHNICIAN, user.id(), user.workshop());
            if (!canViewWorkOrder(workOrder, viewScope)) {
                throw AgentErrors.outOfScope();
            }
            boolean currentFull = Objects.equals(asNullableLong(row.get("requested_by")), user.id())
                    && !asBool(row.get("snapshot_stale"))
                    && "in_progress".equals(workOrder.status())
                    && WorkOrderAccessPolicy.isAssignedTo(user.id(), workOrder.assignedTo())
                    && snapshotStillCurrent(row, workOrderId, user.id());
            view = currentFull ? "full" : "summary";
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("agent_run_id", runId);
        result.put("work_order_id", workOrderId);
        result.put("view", view);
        result.put("status", asString(row.get("status")));
        result.put("evidence_label", asString(row.get("evidence_label")));
        result.put("display_reason", asString(row.get("display_reason")));
        result.put("snapshot_stale", asBool(row.get("snapshot_stale")));
        result.put("review_required", asBool(row.get("review_required")));
        result.put("created_at", formatTimestamp(row.get("created_at")));
        result.put("model", modelInfo(row));
        result.put("index_version", asString(row.get("index_version")));

        if ("summary".equals(view)) {
            return result;
        }

        result.put("evidence_conflict", asBool(row.get("evidence_conflict")));
        result.put("input_redacted", asBool(row.get("input_redacted")));
        result.put("redacted_fields", parseJson(asString(row.get("redacted_fields")), new TypeReference<List<String>>() { }));
        result.put("context_summary", parseJson(asString(row.get("context_summary")), ContextSummary.class));
        String outputJson = asString(row.get("output"));
        result.put("causes", parseOutputList(outputJson, "causes", new TypeReference<List<Cause>>() { }));
        result.put("steps", parseOutputList(outputJson, "steps", new TypeReference<List<Step>>() { }));
        result.put("part_suggestions", parseJson(asString(row.get("part_suggestions")), new TypeReference<List<PartSuggestion>>() { }));
        result.put("citations", parseJson(asString(row.get("citations")), new TypeReference<List<Citation>>() { }));
        result.put("local_excerpts", parseJson(asString(row.get("local_excerpts")), new TypeReference<List<LocalExcerpt>>() { }));

        if (auditView) {
            result.put("requested_by", row.get("requested_by"));
            result.put("error_code", asString(row.get("error_code")));
            result.put("skip_reason", asString(row.get("skip_reason")));
            result.put("license_validation", asString(row.get("license_validation")));
            result.put("prompt_hash", asString(row.get("prompt_hash")));
            result.put("raw_response_sha256", asString(row.get("raw_response_sha256")));
            result.put("response_hash", asString(row.get("response_hash")));
            result.put("request_hash", asString(row.get("request_hash")));
            result.put("latency_ms", row.get("latency_ms"));
            result.put("attempt_count", row.get("attempt_count"));
            result.put("usage", parseJson(asString(row.get("usage_json")), Object.class));
            result.put("stage_timings", parseJson(asString(row.get("stage_timings")), Object.class));
            result.put("sufficiency_judge", parseJson(asString(row.get("sufficiency_judge")), Object.class));
            result.put("model_citation_stats", parseJson(asString(row.get("model_citation_stats")), Object.class));
            result.put("part_suggestion_drops", parseJson(asString(row.get("part_suggestion_drops")), Object.class));
            result.put("dropped_chunk_ids", parseJson(asString(row.get("dropped_chunk_ids")), Object.class));
            result.put("sent_chunk_ids", parseJson(asString(row.get("sent_chunk_ids")), Object.class));
            result.put("sent_chunks", parseJson(asString(row.get("sent_chunks")), Object.class));
            result.put("captured_at", formatTimestamp(row.get("captured_at")));
            result.put("telemetry_latest_at", formatTimestamp(row.get("telemetry_latest_at")));
            result.put("repair_cycle_id", row.get("repair_cycle_id"));
            result.put("work_order_status_history_id", row.get("work_order_status_history_id"));
            result.put("permit_version", row.get("permit_version"));
            result.put("trimmed_sections", parseJson(asString(row.get("trimmed_sections")), Object.class));
            result.put("external_sanitization", parseJson(asString(row.get("external_sanitization")), Object.class));
        }
        return result;
    }

    private IdempotencyResult<AgentAdviceResponse> replayCompleted(IdempotencyRecord record,
                                                                    long workOrderId,
                                                                    long actorId,
                                                                    String requestHash) {
        AgentAdviceResponse cached;
        try {
            String body = record.responseBody();
            if (body == null || body.isBlank()) {
                throw new IllegalArgumentException("empty cached response");
            }
            cached = jsonMapper.readValue(body, AgentAdviceResponse.class);
        } catch (RuntimeException exception) {
            log.warn("AI advice replay rejected [work_order_id={} actor_id={} record_id={} reason=unreadable_response]",
                    workOrderId, actorId, record.id());
            throw AgentErrors.invalidTransition();
        }
        if (cached == null || cached.agent_run_id() < 1) {
            log.warn("AI advice replay rejected [work_order_id={} actor_id={} record_id={} reason=invalid_run_id]",
                    workOrderId, actorId, record.id());
            throw AgentErrors.invalidTransition();
        }
        Map<String, Object> run = agentRunRepository.findById(cached.agent_run_id()).orElse(null);
        boolean bound = run != null
                && Objects.equals(asNullableLong(run.get("work_order_id")), workOrderId)
                && Objects.equals(asNullableLong(run.get("requested_by")), actorId)
                && Objects.equals(asString(run.get("request_hash")), requestHash)
                && Objects.equals(asNullableLong(run.get("idempotency_record_id")), record.id())
                && !asBool(run.get("snapshot_stale"))
                && snapshotStillCurrent(run, workOrderId, actorId);
        if (!bound) {
            log.warn("AI advice replay rejected [work_order_id={} actor_id={} record_id={} run_id={} reason=stale_or_unbound]",
                    workOrderId, actorId, record.id(), cached.agent_run_id());
            throw AgentErrors.invalidTransition();
        }
        int status = record.responseStatus() == null ? 200 : record.responseStatus();
        return new IdempotencyResult<>(status, cached, true);
    }

    private boolean snapshotStillCurrent(Map<String, Object> row, long workOrderId, long actorId) {
        AgentSnapshotRepository.SnapshotState current = snapshotRepository.readCurrent(workOrderId);
        if (current == null || !"in_progress".equals(current.status())
                || !WorkOrderAccessPolicy.isAssignedTo(actorId, current.assignedTo())
                || !"in_progress".equals(current.statusHistoryToStatus())) {
            return false;
        }
        Object historyId = row.get("work_order_status_history_id");
        Object cycleId = row.get("repair_cycle_id");
        Object permitVersion = row.get("permit_version");
        if (historyId == null) {
            return false;
        }
        return asLong(historyId) == (current.statusHistoryId() == null ? Long.MIN_VALUE : current.statusHistoryId())
                && Objects.equals(cycleId == null ? null : asLong(cycleId), current.repairCycleId())
                && Objects.equals(permitVersion == null ? null : ((Number) permitVersion).intValue(), current.permitVersion());
    }

    private AgentAdviceResponse buildResponse(long runId, AgentOutcome outcome, boolean stale) {
        List<String> redacted = outcome.redactedFields() == null ? List.of() : outcome.redactedFields();
        if (stale) {
            return new AgentAdviceResponse(runId, outcome.status(), outcome.evidenceLabel(),
                    outcome.evidenceConflict(), "STALE_SNAPSHOT", outcome.inputRedacted(), redacted,
                    null, true, List.of(), List.of(), List.of(), List.of(), List.of(), true);
        }
        return new AgentAdviceResponse(runId, outcome.status(), outcome.evidenceLabel(),
                outcome.evidenceConflict(), outcome.displayReason(), outcome.inputRedacted(), redacted,
                outcome.context(),
                false,
                outcome.causes() == null ? List.of() : outcome.causes(),
                outcome.steps() == null ? List.of() : outcome.steps(),
                outcome.partSuggestions() == null ? List.of() : outcome.partSuggestions(),
                outcome.citations() == null ? List.of() : outcome.citations(),
                outcome.localExcerpts() == null ? List.of() : outcome.localExcerpts(),
                outcome.reviewRequired());
    }

    private String pythonRequestJson(AgentContextBuilder.BuiltContext built, long budgetMs) {
        Map<String, Object> request = new LinkedHashMap<>(built.pythonRequest());
        request.put("budget_ms", budgetMs);
        request.put("context_version", adviceProperties.contextVersion());
        return json(request);
    }

    private AgentOutcome unavailableOutcome(String skipReason, AgentContextBuilder.BuiltContext built, Integer latencyMs) {
        return new AgentOutcome("failed", "manual_review_required", false, "SERVICE_UNAVAILABLE",
                null, skipReason, null, false,
                built.redactedFields() == null ? List.of() : built.redactedFields(),
                null, List.of(), List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), List.of(),
                null, null, null, null, null, BigDecimal.ZERO, latencyMs, 0,
                adviceProperties.contextVersion(), null, null, null, null,
                List.of(), jsonOrNull(built.trimmedSections()));
    }

    private String outputJson(AgentOutcome outcome) {
        Map<String, Object> output = new LinkedHashMap<>();
        output.put("causes", outcome.causes() == null ? List.of() : outcome.causes());
        output.put("steps", outcome.steps() == null ? List.of() : outcome.steps());
        output.put("part_suggestions", outcome.partSuggestions() == null ? List.of() : outcome.partSuggestions());
        output.put("citations", outcome.citations() == null ? List.of() : outcome.citations());
        output.put("local_excerpts", outcome.localExcerpts() == null ? List.of() : outcome.localExcerpts());
        output.put("context_summary", outcome.context());
        return json(output);
    }

    private IdempotencyClaimResult claimWithLockRetry(IdempotencyClaimRequest claimRequest) {
        int retries = 0;
        while (true) {
            try {
                return idempotencyStore.claim(claimRequest);
            } catch (RuntimeException exception) {
                if (!TransactionLockRetry.isRetryableLockFailure(exception)) {
                    throw exception;
                }
                if (retries < TransactionLockRetry.MAX_LOCK_RETRIES) {
                    retries++;
                    log.warn("Retrying AI advice idempotency claim after lock failure [attempt={}/{}]",
                            retries, TransactionLockRetry.MAX_LOCK_RETRIES);
                    continue;
                }
                throw TransactionLockRetry.concurrentConflict();
            }
        }
    }

    private CleanupOutcome cleanupOwnedRecord(long actorId, String idempotencyKey, String ownerToken) {
        int retries = 0;
        while (true) {
            try {
                boolean deleted = idempotencyStore.deleteProcessing(actorId, ENDPOINT, idempotencyKey, ownerToken);
                return deleted ? CleanupOutcome.DELETED : CleanupOutcome.OWNER_LOST;
            } catch (RuntimeException exception) {
                if (TransactionLockRetry.isRetryableLockFailure(exception)
                        && retries < TransactionLockRetry.MAX_LOCK_RETRIES) {
                    retries++;
                    log.warn("Retrying AI advice idempotency cleanup after lock failure [attempt={}/{}]",
                            retries, TransactionLockRetry.MAX_LOCK_RETRIES);
                    continue;
                }
                log.error("AI advice idempotency cleanup failed [actor_id={} type={}]",
                        actorId, exception.getClass().getSimpleName());
                return CleanupOutcome.FAILED;
            }
        }
    }

    private static boolean canViewWorkOrder(WorkOrderRow row, WorkOrderScope scope) {
        return WorkOrderAccessPolicy.canView(
                scope, row.workshop(), row.reporterId(), row.assignedTo(), false);
    }

    private static Map<String, Object> modelInfo(Map<String, Object> row) {
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("name", asString(row.get("model_name")));
        model.put("version", asString(row.get("model_version")));
        return model;
    }

    private String json(Object value) {
        try {
            return PLAIN_MAPPER.writeValueAsString(value);
        } catch (RuntimeException exception) {
            throw new IllegalStateException("Unable to serialize AI JSON payload", exception);
        }
    }

    private String jsonOrNull(Object value) {
        return value == null ? null : json(value);
    }

    private static <T> T parseJson(String json, Class<T> type) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return PLAIN_MAPPER.readValue(json, type);
        } catch (RuntimeException exception) {
            throw new IllegalStateException("Unable to parse stored AI JSON", exception);
        }
    }

    private static <T> List<T> parseJson(String json, TypeReference<List<T>> type) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            return PLAIN_MAPPER.readValue(json, type);
        } catch (RuntimeException exception) {
            throw new IllegalStateException("Unable to parse stored AI JSON list", exception);
        }
    }

    private static String asString(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof byte[] bytes) {
            return new String(bytes, StandardCharsets.UTF_8);
        }
        return value.toString();
    }

    private static <T> List<T> parseOutputList(String outputJson, String field, TypeReference<List<T>> type) {
        if (outputJson == null || outputJson.isBlank()) {
            return List.of();
        }
        try {
            JsonNode root = PLAIN_MAPPER.readTree(outputJson);
            JsonNode value = root == null ? null : root.get(field);
            if (value == null || value.isNull()) {
                return List.of();
            }
            return PLAIN_MAPPER.readValue(value.toString(), type);
        } catch (RuntimeException exception) {
            throw new IllegalStateException("Unable to parse stored AI output JSON", exception);
        }
    }

    private static long asLong(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        return Long.parseLong(value.toString());
    }

    private static Long asNullableLong(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            return number.longValue();
        }
        try {
            return Long.parseLong(value.toString());
        } catch (NumberFormatException exception) {
            return null;
        }
    }

    private static boolean asBool(Object value) {
        if (value instanceof Boolean bool) {
            return bool;
        }
        if (value instanceof Number number) {
            return number.intValue() != 0;
        }
        return value != null && ("1".equals(value.toString()) || "true".equalsIgnoreCase(value.toString()));
    }

    private static String formatTimestamp(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Timestamp timestamp) {
            return timestamp.toInstant().toString();
        }
        if (value instanceof Instant instant) {
            return instant.toString();
        }
        if (value instanceof java.time.LocalDateTime localDateTime) {
            return localDateTime.toInstant(ZoneOffset.UTC).toString();
        }
        return value.toString();
    }

    private record CompletedRun(IdempotencyResult<AgentAdviceResponse> result) {
    }

    private static final class OwnerLostSignal extends RuntimeException {
        private OwnerLostSignal() {
            super(null, null, false, false);
        }
    }

    private enum CleanupOutcome {
        DELETED,
        OWNER_LOST,
        FAILED
    }
}