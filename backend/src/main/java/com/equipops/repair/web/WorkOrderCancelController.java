package com.equipops.repair.web;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import com.equipops.shared.security.SessionIdGenerator.SessionUserPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.equipops.identity.AuthService;
import com.equipops.identity.CurrentUserProfile;
import com.equipops.repair.WorkOrderCancelService;
import com.equipops.repair.WorkOrderCancelService.CancelResult;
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
public class WorkOrderCancelController {

    static final String CANCEL_ENDPOINT = "POST /api/work-orders/{id}/cancel";

    private final WorkOrderCancelService workOrderCancelService;
    private final AuthService authService;
    private final IdempotentCommandExecutor idempotentCommandExecutor;
    private final WorkOrderActionService workOrderActionService;

    public WorkOrderCancelController(WorkOrderCancelService workOrderCancelService,
                                     AuthService authService,
                                     IdempotentCommandExecutor idempotentCommandExecutor,
                                     WorkOrderActionService workOrderActionService) {
        this.workOrderCancelService = workOrderCancelService;
        this.authService = authService;
        this.idempotentCommandExecutor = idempotentCommandExecutor;
        this.workOrderActionService = workOrderActionService;
    }

    @PostMapping("/{id}/cancel")
    @PreAuthorize("hasAuthority('work_order:cancel')")
    public ResponseEntity<CancelWorkOrderResponse> cancel(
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
        workOrderCancelService.validateCancelRequest(workOrderId, rawBody);
        IdempotencyRequest request = new IdempotencyRequest(
                user.id(), CANCEL_ENDPOINT, idempotencyKey, "POST",
                httpRequest.getRequestURI(), httpRequest.getQueryString(), rawBody);
        try {
            IdempotencyResult<CancelWorkOrderResponse> result = idempotentCommandExecutor.execute(
                    request,
                    CancelWorkOrderResponse.class,
                    context -> {
                        CancelResult outcome =
                                workOrderCancelService.cancel(workOrderId, rawBody, actor, ip);
                        return new CommandResult<>(200, CancelWorkOrderResponse.from(outcome));
                    });
            return IdempotentResponses.toResponse(result);
        } catch (InvalidTransitionException exception) {
            workOrderActionService.recordTransitionRejected(exception, actor, ip);
            throw exception;
        }
    }
}
