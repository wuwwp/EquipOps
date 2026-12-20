package com.equipops.repair.web;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.equipops.identity.AuthService;
import com.equipops.identity.CurrentUserProfile;
import com.equipops.repair.AcceptanceActor;
import com.equipops.repair.WorkOrderAcceptanceService;
import com.equipops.repair.WorkOrderAcceptanceService.AcceptanceResult;
import com.equipops.repair.WorkOrderAcceptanceService.CloseResult;
import com.equipops.repair.WorkOrderAcceptanceService.SubmitAcceptanceResult;
import com.equipops.shared.idempotency.CommandResult;
import com.equipops.shared.idempotency.IdempotencyConstants;
import com.equipops.shared.idempotency.IdempotencyKeys;
import com.equipops.shared.idempotency.IdempotencyRequest;
import com.equipops.shared.idempotency.IdempotencyResult;
import com.equipops.shared.idempotency.IdempotentCommandExecutor;
import com.equipops.shared.web.StrictRequestBody;
import com.equipops.workorder.InvalidTransitionException;
import com.equipops.workorder.WorkOrderActionService;
import com.equipops.workorder.WorkOrderActor;

@RestController
@RequestMapping("/api/work-orders")
public class WorkOrderAcceptanceController {

    static final String SUBMIT_ACCEPTANCE_ENDPOINT = "POST /api/work-orders/{id}/submit-acceptance";
    static final String ACCEPTANCE_ENDPOINT = "POST /api/work-orders/{id}/acceptance";
    static final String CLOSE_ENDPOINT = "POST /api/work-orders/{id}/close";

    private final WorkOrderAcceptanceService workOrderAcceptanceService;
    private final AuthService authService;
    private final IdempotentCommandExecutor idempotentCommandExecutor;
    private final WorkOrderActionService workOrderActionService;

    public WorkOrderAcceptanceController(WorkOrderAcceptanceService workOrderAcceptanceService,
                                         AuthService authService,
                                         IdempotentCommandExecutor idempotentCommandExecutor,
                                         WorkOrderActionService workOrderActionService) {
        this.workOrderAcceptanceService = workOrderAcceptanceService;
        this.authService = authService;
        this.idempotentCommandExecutor = idempotentCommandExecutor;
        this.workOrderActionService = workOrderActionService;
    }

    @PostMapping("/{id}/submit-acceptance")
    @PreAuthorize("hasRole('TECHNICIAN')")
    public ResponseEntity<SubmitAcceptanceResponse> submitAcceptance(
            @PathVariable("id") long workOrderId,
            @RequestHeader(name = IdempotencyConstants.HEADER_NAME, required = false) String idempotencyKey,
            @RequestBody(required = false) byte[] rawBodyBytes,
            @AuthenticationPrincipal Jwt jwt,
            HttpServletRequest httpRequest) {
        CurrentUserProfile user = authService.currentUser(jwt);
        WorkOrderActor actor = new WorkOrderActor(user.id(), user.role());
        String ip = httpRequest.getRemoteAddr();
        IdempotencyKeys.requireValid(idempotencyKey);
        String rawBody = StrictRequestBody.decode(rawBodyBytes);
        workOrderAcceptanceService.validateSubmitAcceptanceRequest(workOrderId, rawBody);
        IdempotencyRequest request = new IdempotencyRequest(
                user.id(), SUBMIT_ACCEPTANCE_ENDPOINT, idempotencyKey, "POST",
                httpRequest.getRequestURI(), httpRequest.getQueryString(), null);
        try {
            IdempotencyResult<SubmitAcceptanceResponse> result = idempotentCommandExecutor.execute(
                    request,
                    SubmitAcceptanceResponse.class,
                    context -> {
                        SubmitAcceptanceResult outcome =
                                workOrderAcceptanceService.submitAcceptance(workOrderId, rawBody, actor, ip);
                        return new CommandResult<>(200, SubmitAcceptanceResponse.from(outcome));
                    });
            return toResponse(result);
        } catch (InvalidTransitionException exception) {
            workOrderActionService.recordTransitionRejected(exception, actor, ip);
            throw exception;
        }
    }

    @PostMapping("/{id}/acceptance")
    @PreAuthorize("hasRole('OPERATOR')")
    public ResponseEntity<AcceptanceResponse> recordAcceptance(
            @PathVariable("id") long workOrderId,
            @RequestHeader(name = IdempotencyConstants.HEADER_NAME, required = false) String idempotencyKey,
            @RequestBody(required = false) byte[] rawBodyBytes,
            @AuthenticationPrincipal Jwt jwt,
            HttpServletRequest httpRequest) {
        CurrentUserProfile user = authService.currentUser(jwt);
        AcceptanceActor actor = new AcceptanceActor(user.id(), user.role(), user.workshop());
        WorkOrderActor transitionActor = new WorkOrderActor(user.id(), user.role());
        String ip = httpRequest.getRemoteAddr();
        IdempotencyKeys.requireValid(idempotencyKey);
        String rawBody = StrictRequestBody.decode(rawBodyBytes);
        workOrderAcceptanceService.validateAcceptanceRequest(workOrderId, rawBody);
        IdempotencyRequest request = new IdempotencyRequest(
                user.id(), ACCEPTANCE_ENDPOINT, idempotencyKey, "POST",
                httpRequest.getRequestURI(), httpRequest.getQueryString(), rawBody);
        try {
            IdempotencyResult<AcceptanceResponse> result = idempotentCommandExecutor.execute(
                    request,
                    AcceptanceResponse.class,
                    context -> {
                        AcceptanceResult outcome =
                                workOrderAcceptanceService.recordAcceptance(workOrderId, rawBody, actor, ip);
                        return new CommandResult<>(200, AcceptanceResponse.from(outcome));
                    });
            return toResponse(result);
        } catch (InvalidTransitionException exception) {
            workOrderActionService.recordTransitionRejected(exception, transitionActor, ip);
            throw exception;
        }
    }

    @PostMapping("/{id}/close")
    @PreAuthorize("hasRole('SUPERVISOR')")
    public ResponseEntity<CloseWorkOrderResponse> close(
            @PathVariable("id") long workOrderId,
            @RequestHeader(name = IdempotencyConstants.HEADER_NAME, required = false) String idempotencyKey,
            @RequestBody(required = false) byte[] rawBodyBytes,
            @AuthenticationPrincipal Jwt jwt,
            HttpServletRequest httpRequest) {
        CurrentUserProfile user = authService.currentUser(jwt);
        WorkOrderActor actor = new WorkOrderActor(user.id(), user.role());
        String ip = httpRequest.getRemoteAddr();
        IdempotencyKeys.requireValid(idempotencyKey);
        String rawBody = StrictRequestBody.decode(rawBodyBytes);
        workOrderAcceptanceService.validateCloseRequest(workOrderId, rawBody);
        IdempotencyRequest request = new IdempotencyRequest(
                user.id(), CLOSE_ENDPOINT, idempotencyKey, "POST",
                httpRequest.getRequestURI(), httpRequest.getQueryString(), null);
        try {
            IdempotencyResult<CloseWorkOrderResponse> result = idempotentCommandExecutor.execute(
                    request,
                    CloseWorkOrderResponse.class,
                    context -> {
                        CloseResult outcome =
                                workOrderAcceptanceService.close(workOrderId, rawBody, actor, ip);
                        return new CommandResult<>(200, CloseWorkOrderResponse.from(outcome));
                    });
            return toResponse(result);
        } catch (InvalidTransitionException exception) {
            workOrderActionService.recordTransitionRejected(exception, actor, ip);
            throw exception;
        }
    }

    private static <T> ResponseEntity<T> toResponse(IdempotencyResult<T> result) {
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(result.status());
        result.headers().forEach(builder::header);
        return builder.body(result.body());
    }
}
