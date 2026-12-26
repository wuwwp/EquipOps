package com.equipops.repair.web;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import com.equipops.shared.security.SessionIdGenerator.SessionUserPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.equipops.identity.AuthService;
import com.equipops.identity.CurrentUserProfile;
import com.equipops.repair.StartRejectedException;
import com.equipops.repair.WorkOrderProgressService;
import com.equipops.repair.WorkOrderProgressService.ContinueResult;
import com.equipops.repair.WorkOrderProgressService.PauseResult;
import com.equipops.repair.WorkOrderProgressService.RepairRecordResult;
import com.equipops.repair.WorkOrderProgressService.StartResult;
import com.equipops.shared.idempotency.CommandResult;
import com.equipops.shared.idempotency.IdempotencyConstants;
import com.equipops.shared.idempotency.IdempotencyKeys;
import com.equipops.shared.idempotency.IdempotencyRequest;
import com.equipops.shared.idempotency.IdempotencyResult;
import com.equipops.shared.idempotency.IdempotentCommandExecutor;
import com.equipops.shared.web.IdempotentResponses;
import com.equipops.shared.web.StrictRequestBody;
import com.equipops.workorder.InvalidTransitionException;
import com.equipops.workorder.WorkOrderActionService;
import com.equipops.workorder.WorkOrderActor;

@RestController
@RequestMapping("/api/work-orders")
public class WorkOrderProgressController {

    static final String START_ENDPOINT = "POST /api/work-orders/{id}/start";
    static final String PAUSE_ENDPOINT = "POST /api/work-orders/{id}/pause";
    static final String CONTINUE_REPAIR_ENDPOINT = "POST /api/work-orders/{id}/continue-repair";
    static final String REPAIR_RECORD_ENDPOINT = "PUT /api/work-orders/{id}/repair-record";

    private final WorkOrderProgressService workOrderProgressService;
    private final AuthService authService;
    private final IdempotentCommandExecutor idempotentCommandExecutor;
    private final WorkOrderActionService workOrderActionService;

    public WorkOrderProgressController(WorkOrderProgressService workOrderProgressService,
                                       AuthService authService,
                                       IdempotentCommandExecutor idempotentCommandExecutor,
                                       WorkOrderActionService workOrderActionService) {
        this.workOrderProgressService = workOrderProgressService;
        this.authService = authService;
        this.idempotentCommandExecutor = idempotentCommandExecutor;
        this.workOrderActionService = workOrderActionService;
    }

    @PostMapping("/{id}/start")
    @PreAuthorize("hasAuthority('repair:start')")
    public ResponseEntity<StartWorkOrderResponse> startWorkOrder(
            @PathVariable("id") long workOrderId,
            @RequestHeader(name = IdempotencyConstants.HEADER_NAME, required = false) String idempotencyKey,
            @RequestBody(required = false) byte[] rawBodyBytes,
            @AuthenticationPrincipal SessionUserPrincipal principal,
            HttpServletRequest httpRequest) {
        CurrentUserProfile user = authService.currentUser(principal);
        WorkOrderActor actor = new WorkOrderActor(user.id(), user.role());
        String ip = httpRequest.getRemoteAddr();
        IdempotencyKeys.requireValid(idempotencyKey);
        String rawBody = StrictRequestBody.decode(rawBodyBytes);
        workOrderProgressService.validateStartRequest(workOrderId, rawBody);
        IdempotencyRequest request = new IdempotencyRequest(
                user.id(), START_ENDPOINT, idempotencyKey, "POST",
                httpRequest.getRequestURI(), httpRequest.getQueryString(), rawBody);
        try {
            IdempotencyResult<StartWorkOrderResponse> result = idempotentCommandExecutor.execute(
                    request,
                    StartWorkOrderResponse.class,
                    context -> {
                        StartResult outcome = workOrderProgressService.start(workOrderId, rawBody, actor, ip);
                        return new CommandResult<>(200, StartWorkOrderResponse.from(outcome));
                    });
            return IdempotentResponses.toResponse(result);
        } catch (StartRejectedException exception) {
            workOrderProgressService.recordStartRejected(exception, actor, ip);
            throw exception;
        } catch (InvalidTransitionException exception) {
            workOrderActionService.recordTransitionRejected(exception, actor, ip);
            throw exception;
        }
    }

    @PostMapping("/{id}/pause")
    @PreAuthorize("hasAuthority('repair:pause')")
    public ResponseEntity<PauseWorkOrderResponse> pauseWorkOrder(
            @PathVariable("id") long workOrderId,
            @RequestHeader(name = IdempotencyConstants.HEADER_NAME, required = false) String idempotencyKey,
            @RequestBody(required = false) byte[] rawBodyBytes,
            @AuthenticationPrincipal SessionUserPrincipal principal,
            HttpServletRequest httpRequest) {
        CurrentUserProfile user = authService.currentUser(principal);
        WorkOrderActor actor = new WorkOrderActor(user.id(), user.role());
        String ip = httpRequest.getRemoteAddr();
        IdempotencyKeys.requireValid(idempotencyKey);
        String rawBody = StrictRequestBody.decode(rawBodyBytes);
        workOrderProgressService.validatePauseRequest(workOrderId, rawBody);
        IdempotencyRequest request = new IdempotencyRequest(
                user.id(), PAUSE_ENDPOINT, idempotencyKey, "POST",
                httpRequest.getRequestURI(), httpRequest.getQueryString(), rawBody);
        try {
            IdempotencyResult<PauseWorkOrderResponse> result = idempotentCommandExecutor.execute(
                    request,
                    PauseWorkOrderResponse.class,
                    context -> {
                        PauseResult outcome = workOrderProgressService.pause(workOrderId, rawBody, actor, ip);
                        return new CommandResult<>(200, PauseWorkOrderResponse.from(outcome));
                    });
            return IdempotentResponses.toResponse(result);
        } catch (InvalidTransitionException exception) {
            workOrderActionService.recordTransitionRejected(exception, actor, ip);
            throw exception;
        }
    }

    @PostMapping("/{id}/continue-repair")
    @PreAuthorize("hasAuthority('repair:continue')")
    public ResponseEntity<ContinueRepairResponse> continueRepair(
            @PathVariable("id") long workOrderId,
            @RequestHeader(name = IdempotencyConstants.HEADER_NAME, required = false) String idempotencyKey,
            @RequestBody(required = false) byte[] rawBodyBytes,
            @AuthenticationPrincipal SessionUserPrincipal principal,
            HttpServletRequest httpRequest) {
        CurrentUserProfile user = authService.currentUser(principal);
        WorkOrderActor actor = new WorkOrderActor(user.id(), user.role());
        String ip = httpRequest.getRemoteAddr();
        IdempotencyKeys.requireValid(idempotencyKey);
        String rawBody = StrictRequestBody.decode(rawBodyBytes);
        workOrderProgressService.validateContinueRepairRequest(workOrderId, rawBody);
        IdempotencyRequest request = new IdempotencyRequest(
                user.id(), CONTINUE_REPAIR_ENDPOINT, idempotencyKey, "POST",
                httpRequest.getRequestURI(), httpRequest.getQueryString(), rawBody);
        try {
            IdempotencyResult<ContinueRepairResponse> result = idempotentCommandExecutor.execute(
                    request,
                    ContinueRepairResponse.class,
                    context -> {
                        ContinueResult outcome = workOrderProgressService.continueRepair(
                                workOrderId, rawBody, actor, ip);
                        return new CommandResult<>(200, ContinueRepairResponse.from(outcome));
                    });
            return IdempotentResponses.toResponse(result);
        } catch (InvalidTransitionException exception) {
            workOrderActionService.recordTransitionRejected(exception, actor, ip);
            throw exception;
        }
    }

    @PutMapping("/{id}/repair-record")
    @PreAuthorize("hasAuthority('repair:record:write')")
    public ResponseEntity<SaveRepairRecordResponse> saveRepairRecord(
            @PathVariable("id") long workOrderId,
            @RequestHeader(name = IdempotencyConstants.HEADER_NAME, required = false) String idempotencyKey,
            @RequestBody(required = false) byte[] rawBodyBytes,
            @AuthenticationPrincipal SessionUserPrincipal principal,
            HttpServletRequest httpRequest) {
        CurrentUserProfile user = authService.currentUser(principal);
        WorkOrderActor actor = new WorkOrderActor(user.id(), user.role());
        String ip = httpRequest.getRemoteAddr();
        IdempotencyKeys.requireValid(idempotencyKey);
        String rawBody = StrictRequestBody.decode(rawBodyBytes);
        workOrderProgressService.validateRepairRecordRequest(workOrderId, rawBody);
        IdempotencyRequest request = new IdempotencyRequest(
                user.id(), REPAIR_RECORD_ENDPOINT, idempotencyKey, "PUT",
                httpRequest.getRequestURI(), httpRequest.getQueryString(), rawBody);
        try {
            IdempotencyResult<SaveRepairRecordResponse> result = idempotentCommandExecutor.execute(
                    request,
                    SaveRepairRecordResponse.class,
                    context -> {
                        RepairRecordResult outcome = workOrderProgressService.saveRepairRecord(
                                workOrderId, rawBody, actor, ip);
                        return new CommandResult<>(200, SaveRepairRecordResponse.from(outcome));
                    });
            return IdempotentResponses.toResponse(result);
        } catch (InvalidTransitionException exception) {
            workOrderActionService.recordTransitionRejected(exception, actor, ip);
            throw exception;
        }
    }
}
