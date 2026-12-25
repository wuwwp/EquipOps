package com.equipops.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongSupplier;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import com.equipops.agent.web.AgentAdviceResponse;
import com.equipops.agent.web.AgentAdviceResponse.Cause;
import com.equipops.agent.web.AgentAdviceResponse.Step;
import com.equipops.identity.CurrentUserProfile;
import com.equipops.shared.audit.AuditRecorder;
import com.equipops.shared.config.EquipOpsProperties;
import com.equipops.shared.idempotency.IdempotencyClaimResult;
import com.equipops.shared.idempotency.IdempotencyRecord;
import com.equipops.shared.idempotency.IdempotencyRequest;
import com.equipops.shared.idempotency.IdempotencyResult;
import com.equipops.shared.idempotency.IdempotencyStore;
import com.equipops.shared.idempotency.IdempotencyTransactionRunner;
import com.equipops.shared.web.ApiException;
import com.equipops.workorder.query.WorkOrderQueryRepository;
import com.equipops.workorder.query.WorkOrderQueryRepository.WorkOrderRow;

import tools.jackson.databind.json.JsonMapper;

class AgentAdviceServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-25T02:00:00Z");
    private static final long WORK_ORDER_ID = 11L;
    private static final long RUN_ID = 501L;
    private static final long REQUESTER_ID = 7L;
    private static final String KEY = "key-1234";

    private final JsonMapper jsonMapper = JsonMapper.builder().build();
    private WorkOrderQueryRepository workOrderQueryRepository;
    private AgentSnapshotRepository snapshotRepository;
    private PythonAgentClient pythonClient;
    private IdempotencyStore idempotencyStore;
    private AgentRunRepository agentRunRepository;
    private AgentAdviceService service;
    private CurrentUserProfile technician;
    private String requestHash;

    @BeforeEach
    void setUp() {
        workOrderQueryRepository = mock(WorkOrderQueryRepository.class);
        snapshotRepository = mock(AgentSnapshotRepository.class);
        pythonClient = mock(PythonAgentClient.class);
        idempotencyStore = mock(IdempotencyStore.class);
        agentRunRepository = mock(AgentRunRepository.class);
        service = new AgentAdviceService(
                workOrderQueryRepository,
                mock(AgentContextBuilder.class),
                snapshotRepository,
                mock(AgentOutputValidator.class),
                pythonClient,
                idempotencyStore,
                mock(IdempotencyTransactionRunner.class),
                agentRunRepository,
                mock(AuditRecorder.class),
                new AgentAdviceProperties("http://localhost:8000", 90_000L, 10_000L, 120, "ai-context-v1"),
                new EquipOpsProperties(null, null, new EquipOpsProperties.Agent("internal-token", null), null, null),
                jsonMapper,
                Clock.fixed(NOW, ZoneOffset.UTC),
                (LongSupplier) () -> 0L);
        technician = new CurrentUserProfile(REQUESTER_ID, "tech1", "维修工", "technician", "workshop_1");
        requestHash = new IdempotencyRequest(
                REQUESTER_ID, AgentAdviceService.ENDPOINT, KEY, "POST",
                "/api/work-orders/11/advice", null, null).requestHash();
    }

    @Test
    void fullViewReadsCausesAndStepsFromOutputJsonForRequester() {
        when(agentRunRepository.findById(RUN_ID)).thenReturn(Optional.of(runRow(REQUESTER_ID, false,
                "{\"causes\":[{\"text\":\"原因A\",\"citation_ids\":[\"C1\"]}],"
                        + "\"steps\":[{\"text\":\"步骤A\",\"citation_ids\":[\"C1\"]}]}")));
        when(workOrderQueryRepository.findWorkOrderById(WORK_ORDER_ID))
                .thenReturn(Optional.of(workOrder("in_progress", REQUESTER_ID)));
        when(snapshotRepository.readCurrent(WORK_ORDER_ID)).thenReturn(currentSnapshot());

        Map<String, Object> result = service.getRun(RUN_ID, technician);

        assertThat(result).containsEntry("view", "full");
        assertThat(result.get("causes")).isEqualTo(List.of(new Cause("原因A", List.of("C1"))));
        assertThat(result.get("steps")).isEqualTo(List.of(new Step("步骤A", List.of("C1"))));
    }

    @Test
    void nonRequesterTechnicianOnlyGetsSummaryEvenWhenCurrentlyAssigned() {
        when(agentRunRepository.findById(RUN_ID)).thenReturn(Optional.of(runRow(REQUESTER_ID + 1, false,
                "{\"causes\":[{\"text\":\"原因A\",\"citation_ids\":[\"C1\"]}],\"steps\":[]}")));
        when(workOrderQueryRepository.findWorkOrderById(WORK_ORDER_ID))
                .thenReturn(Optional.of(workOrder("in_progress", REQUESTER_ID)));
        when(snapshotRepository.readCurrent(WORK_ORDER_ID)).thenReturn(currentSnapshot());

        Map<String, Object> result = service.getRun(RUN_ID, technician);

        assertThat(result).containsEntry("view", "summary");
        assertThat(result).doesNotContainKeys("causes", "steps");
    }

    @Test
    void requesterWithStaleSnapshotOnlyGetsSummary() {
        when(agentRunRepository.findById(RUN_ID)).thenReturn(Optional.of(runRow(REQUESTER_ID, true,
                "{\"causes\":[{\"text\":\"原因A\",\"citation_ids\":[\"C1\"]}],\"steps\":[]}")));
        when(workOrderQueryRepository.findWorkOrderById(WORK_ORDER_ID))
                .thenReturn(Optional.of(workOrder("in_progress", REQUESTER_ID)));
        when(snapshotRepository.readCurrent(WORK_ORDER_ID)).thenReturn(currentSnapshot());

        Map<String, Object> result = service.getRun(RUN_ID, technician);

        assertThat(result).containsEntry("view", "summary");
        assertThat(result).doesNotContainKeys("causes", "steps");
    }

    @Test
    void getRunRejectsUnsupportedRoleAndNonPositiveId() {
        CurrentUserProfile operator = new CurrentUserProfile(9L, "op1", "操作工", "operator", "workshop_1");
        ApiException forbidden = catchThrowableOfType(
                () -> service.getRun(RUN_ID, operator), ApiException.class);
        assertThat(forbidden.status()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(forbidden.code()).isEqualTo("FORBIDDEN");

        ApiException badRequest = catchThrowableOfType(
                () -> service.getRun(0L, technician), ApiException.class);
        assertThat(badRequest.status()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(badRequest.code()).isEqualTo("VALIDATION_ERROR");
        verifyNoInteractions(agentRunRepository);
    }

    @Test
    void replayWithMatchingOriginalRunAndCurrentSnapshotReturnsCachedResponse() throws Exception {
        stubReplay(runRow(REQUESTER_ID, false, "{}"), currentSnapshot());

        IdempotencyResult<AgentAdviceResponse> result = callAdvise();

        assertThat(result.status()).isEqualTo(200);
        assertThat(result.replayed()).isTrue();
        assertThat(result.body().agent_run_id()).isEqualTo(RUN_ID);
        verifyNoInteractions(pythonClient);
    }

    @Test
    void replayRejectsStaleOrUnboundOriginalRunWithoutCallingPython() throws Exception {
        ApiException stale = catchThrowableOfType(
                () -> {
                    stubReplay(runRow(REQUESTER_ID, true, "{}"), currentSnapshot());
                    callAdvise();
                }, ApiException.class);
        assertThat(stale.status()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(stale.code()).isEqualTo("INVALID_TRANSITION");
        verifyNoInteractions(pythonClient);

        ApiException wrongRequester = catchThrowableOfType(
                () -> {
                    stubReplay(runRow(REQUESTER_ID + 1, false, "{}"), currentSnapshot());
                    callAdvise();
                }, ApiException.class);
        assertThat(wrongRequester.code()).isEqualTo("INVALID_TRANSITION");

        ApiException missingRun = catchThrowableOfType(
                () -> {
                    stubReplay(null, currentSnapshot());
                    callAdvise();
                }, ApiException.class);
        assertThat(missingRun.code()).isEqualTo("INVALID_TRANSITION");

        ApiException changedSnapshot = catchThrowableOfType(
                () -> {
                    stubReplay(runRow(REQUESTER_ID, false, "{}"),
                            new AgentSnapshotRepository.SnapshotState(
                                    WORK_ORDER_ID, "in_progress", REQUESTER_ID,
                                    101L, "in_progress", 5L, 2));
                    callAdvise();
                }, ApiException.class);
        assertThat(changedSnapshot.code()).isEqualTo("INVALID_TRANSITION");
        verifyNoInteractions(pythonClient);
    }

    @Test
    void adviseRejectsNonTechnicianBeforeClaim() throws Exception {
        CurrentUserProfile supervisor = new CurrentUserProfile(1L, "sup1", "主管", "supervisor", "workshop_1");

        ApiException exception = catchThrowableOfType(
                () -> service.advise(WORK_ORDER_ID, supervisor, KEY, null, null,
                        "/api/work-orders/11/advice", null, "127.0.0.1"),
                ApiException.class);

        assertThat(exception.status()).isEqualTo(HttpStatus.FORBIDDEN);
        verifyNoInteractions(idempotencyStore, agentRunRepository, pythonClient);
    }

    @Test
    void adviseRejectsOtherTechnicianAndReporterNotAssignedBeforeClaim() throws Exception {
        CurrentUserProfile otherTechnician = new CurrentUserProfile(
                REQUESTER_ID + 1, "tech2", "维修工", "technician", "workshop_1");

        when(workOrderQueryRepository.findWorkOrderById(WORK_ORDER_ID))
                .thenReturn(Optional.of(workOrder("in_progress", REQUESTER_ID, REQUESTER_ID)));
        ApiException hidden = catchThrowableOfType(
                () -> service.advise(WORK_ORDER_ID, otherTechnician, KEY, null, null,
                        "/api/work-orders/11/advice", null, "127.0.0.1"),
                ApiException.class);
        assertThat(hidden.status()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(hidden.code()).isEqualTo("NOT_FOUND");
        verifyNoInteractions(idempotencyStore, agentRunRepository, pythonClient);

        when(workOrderQueryRepository.findWorkOrderById(WORK_ORDER_ID))
                .thenReturn(Optional.of(workOrder("in_progress", REQUESTER_ID, REQUESTER_ID + 1)));
        ApiException reporterNotAssigned = catchThrowableOfType(
                () -> service.advise(WORK_ORDER_ID, otherTechnician, KEY, null, null,
                        "/api/work-orders/11/advice", null, "127.0.0.1"),
                ApiException.class);
        assertThat(reporterNotAssigned.status()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(reporterNotAssigned.code()).isEqualTo("INVALID_TRANSITION");
        verifyNoInteractions(idempotencyStore, agentRunRepository, pythonClient);
    }

    private void stubReplay(Map<String, Object> originalRun, AgentSnapshotRepository.SnapshotState state)
            throws Exception {
        when(workOrderQueryRepository.findWorkOrderById(WORK_ORDER_ID))
                .thenReturn(Optional.of(workOrder("in_progress", REQUESTER_ID)));
        IdempotencyRecord record = new IdempotencyRecord(
                77L, REQUESTER_ID, AgentAdviceService.ENDPOINT, KEY, requestHash,
                "completed", null, null, 200, cachedResponse(), RUN_ID, NOW, NOW, NOW.plusSeconds(86_400));
        when(idempotencyStore.claim(any())).thenReturn(IdempotencyClaimResult.replay(record));
        if (originalRun == null) {
            when(agentRunRepository.findById(RUN_ID)).thenReturn(Optional.empty());
        } else {
            when(agentRunRepository.findById(RUN_ID)).thenReturn(Optional.of(originalRun));
        }
        when(snapshotRepository.readCurrent(WORK_ORDER_ID)).thenReturn(state);
    }

    private IdempotencyResult<AgentAdviceResponse> callAdvise() {
        return service.advise(WORK_ORDER_ID, technician, KEY, null, null,
                "/api/work-orders/11/advice", null, "127.0.0.1");
    }

    private String cachedResponse() throws Exception {
        AgentAdviceResponse response = new AgentAdviceResponse(
                RUN_ID, "succeeded", "sufficient", false, "OK", false, List.of(), null, false,
                List.of(new Cause("原因A", List.of("C1"))), List.of(new Step("步骤A", List.of("C1"))),
                List.of(), List.of(), List.of(), false);
        return jsonMapper.writeValueAsString(response);
    }

    private static Map<String, Object> runRow(long requestedBy, boolean stale, String outputJson) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", RUN_ID);
        row.put("work_order_id", WORK_ORDER_ID);
        row.put("requested_by", requestedBy);
        row.put("idempotency_record_id", 77L);
        row.put("request_hash", new IdempotencyRequest(
                REQUESTER_ID, AgentAdviceService.ENDPOINT, KEY, "POST",
                "/api/work-orders/11/advice", null, null).requestHash());
        row.put("work_order_status_history_id", 100L);
        row.put("repair_cycle_id", 5L);
        row.put("permit_version", 2);
        row.put("snapshot_stale", stale ? 1 : 0);
        row.put("status", "succeeded");
        row.put("evidence_label", "sufficient");
        row.put("display_reason", "OK");
        row.put("review_required", 0);
        row.put("created_at", NOW);
        row.put("output", outputJson);
        return row;
    }

    private static AgentSnapshotRepository.SnapshotState currentSnapshot() {
        return new AgentSnapshotRepository.SnapshotState(
                WORK_ORDER_ID, "in_progress", REQUESTER_ID,
                100L, "in_progress", 5L, 2);
    }

    private static WorkOrderRow workOrder(String status, Long assignedTo) {
        return workOrder(status, assignedTo, REQUESTER_ID);
    }

    private static WorkOrderRow workOrder(String status, Long assignedTo, Long reporterId) {
        return new WorkOrderRow(
                WORK_ORDER_ID, "WO-20261225-0001", 10L, "CP-01", "1号空压机", "workshop_1",
                "air_compressor", status, "overheat", "过热", "high", "标题", "描述", false,
                reporterId, assignedTo,
                null, null, null, null, null, null, null, null, null, null, null,
                NOW, NOW);
    }
}