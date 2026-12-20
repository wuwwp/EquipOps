package com.equipops.workorder.web;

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
import com.equipops.shared.idempotency.CommandResult;
import com.equipops.shared.idempotency.IdempotencyConstants;
import com.equipops.shared.idempotency.IdempotencyKeys;
import com.equipops.shared.idempotency.IdempotencyRequest;
import com.equipops.shared.idempotency.IdempotencyResult;
import com.equipops.shared.idempotency.IdempotentCommandExecutor;
import com.equipops.shared.web.StrictRequestBody;
import com.equipops.workorder.InvalidTransitionException;
import com.equipops.workorder.WorkOrderActionService;
import com.equipops.workorder.WorkOrderActionResult;
import com.equipops.workorder.WorkOrderActor;

@RestController
@RequestMapping("/api/work-orders")
public class WorkOrderActionController {

    static final String DISPATCH_ENDPOINT = "POST /api/work-orders/{id}/dispatch";
    static final String ACCEPT_ENDPOINT = "POST /api/work-orders/{id}/accept";

    private final WorkOrderActionService workOrderActionService;
    private final AuthService authService;
    private final IdempotentCommandExecutor idempotentCommandExecutor;

    public WorkOrderActionController(WorkOrderActionService workOrderActionService,
                                     AuthService authService,
                                     IdempotentCommandExecutor idempotentCommandExecutor) {
        this.workOrderActionService = workOrderActionService;
        this.authService = authService;
        this.idempotentCommandExecutor = idempotentCommandExecutor;
    }

    @PostMapping("/{id}/dispatch")
    @PreAuthorize("hasRole('SUPERVISOR')")
    public ResponseEntity<WorkOrderActionResponse> dispatch(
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
        workOrderActionService.validateDispatchRequest(workOrderId, rawBody);
        IdempotencyRequest request = new IdempotencyRequest(
                user.id(),
                DISPATCH_ENDPOINT,
                idempotencyKey,
                "POST",
                httpRequest.getRequestURI(),
                httpRequest.getQueryString(),
                rawBody);
        try {
            IdempotencyResult<WorkOrderActionResponse> result = idempotentCommandExecutor.execute(
                    request,
                    WorkOrderActionResponse.class,
                    context -> {
                        WorkOrderActionResult outcome = workOrderActionService.dispatch(
                                workOrderId, rawBody, actor, ip);
                        return new CommandResult<>(200, WorkOrderActionResponse.from(outcome));
                    });
            ResponseEntity.BodyBuilder builder = ResponseEntity.status(result.status());
            result.headers().forEach(builder::header);
            return builder.body(result.body());
        } catch (InvalidTransitionException exception) {
            workOrderActionService.recordTransitionRejected(exception, actor, ip);
            throw exception;
        }
    }

    @PostMapping("/{id}/accept")
    @PreAuthorize("hasRole('TECHNICIAN')")
    public ResponseEntity<WorkOrderActionResponse> accept(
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
        workOrderActionService.validateAcceptRequest(workOrderId);
        String bodyForHash = rawBody == null || rawBody.isBlank() ? null : rawBody;
        IdempotencyRequest request = new IdempotencyRequest(
                user.id(),
                ACCEPT_ENDPOINT,
                idempotencyKey,
                "POST",
                httpRequest.getRequestURI(),
                httpRequest.getQueryString(),
                bodyForHash);
        try {
            IdempotencyResult<WorkOrderActionResponse> result = idempotentCommandExecutor.execute(
                    request,
                    WorkOrderActionResponse.class,
                    context -> {
                        WorkOrderActionResult outcome = workOrderActionService.accept(workOrderId, actor, ip);
                        return new CommandResult<>(200, WorkOrderActionResponse.from(outcome));
                    });
            ResponseEntity.BodyBuilder builder = ResponseEntity.status(result.status());
            result.headers().forEach(builder::header);
            return builder.body(result.body());
        } catch (InvalidTransitionException exception) {
            workOrderActionService.recordTransitionRejected(exception, actor, ip);
            throw exception;
        }
    }
}
