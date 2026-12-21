package com.equipops.permit.web;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.equipops.identity.AuthService;
import com.equipops.identity.CurrentUserProfile;
import com.equipops.permit.PermitActor;
import com.equipops.permit.PermitRepository.PermitRecord;
import com.equipops.permit.SafetyPermitService;
import com.equipops.permit.SafetyPermitService.PermitHistory;
import com.equipops.permit.SafetyPermitService.SafetyPermitActionResult;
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
public class SafetyPermitController {

    static final String CONFIRM_ENDPOINT = "POST /api/work-orders/{id}/safety-confirmations";
    static final String REVIEW_ENDPOINT = "POST /api/work-orders/{id}/safety-permits/review";

    private final SafetyPermitService safetyPermitService;
    private final AuthService authService;
    private final IdempotentCommandExecutor idempotentCommandExecutor;
    private final WorkOrderActionService workOrderActionService;

    public SafetyPermitController(SafetyPermitService safetyPermitService,
                                  AuthService authService,
                                  IdempotentCommandExecutor idempotentCommandExecutor,
                                  WorkOrderActionService workOrderActionService) {
        this.safetyPermitService = safetyPermitService;
        this.authService = authService;
        this.idempotentCommandExecutor = idempotentCommandExecutor;
        this.workOrderActionService = workOrderActionService;
    }

    @PostMapping("/{id}/safety-confirmations")
    @PreAuthorize("hasRole('TECHNICIAN')")
    public ResponseEntity<SafetyPermitActionResponse> submitSafetyConfirmation(
            @PathVariable("id") long workOrderId,
            @RequestHeader(name = IdempotencyConstants.HEADER_NAME, required = false) String idempotencyKey,
            @RequestBody(required = false) byte[] rawBodyBytes,
            @AuthenticationPrincipal Jwt jwt,
            HttpServletRequest httpRequest) {
        CurrentUserProfile user = authService.currentUser(jwt);
        PermitActor actor = new PermitActor(user.id(), user.role(), user.workshop());
        String ip = httpRequest.getRemoteAddr();
        IdempotencyKeys.requireValid(idempotencyKey);
        String rawBody = StrictRequestBody.decode(rawBodyBytes);
        safetyPermitService.validateConfirmationRequest(workOrderId, rawBody, actor);
        IdempotencyRequest request = new IdempotencyRequest(
                user.id(),
                CONFIRM_ENDPOINT,
                idempotencyKey,
                "POST",
                httpRequest.getRequestURI(),
                httpRequest.getQueryString(),
                rawBody);
        try {
            IdempotencyResult<SafetyPermitActionResponse> result = idempotentCommandExecutor.execute(
                    request,
                    SafetyPermitActionResponse.class,
                    context -> {
                        SafetyPermitActionResult outcome = safetyPermitService.submitConfirmation(
                                workOrderId, rawBody, actor, ip);
                        return new CommandResult<>(200, SafetyPermitActionResponse.from(outcome));
                    });
            return toResponse(result);
        } catch (InvalidTransitionException exception) {
            workOrderActionService.recordTransitionRejected(
                    exception, new WorkOrderActor(user.id(), user.role()), ip);
            throw exception;
        }
    }

    @PostMapping("/{id}/safety-permits/review")
    @PreAuthorize("hasRole('SUPERVISOR')")
    public ResponseEntity<SafetyPermitActionResponse> reviewSafetyPermit(
            @PathVariable("id") long workOrderId,
            @RequestHeader(name = IdempotencyConstants.HEADER_NAME, required = false) String idempotencyKey,
            @RequestBody(required = false) byte[] rawBodyBytes,
            @AuthenticationPrincipal Jwt jwt,
            HttpServletRequest httpRequest) {
        CurrentUserProfile user = authService.currentUser(jwt);
        PermitActor actor = new PermitActor(user.id(), user.role(), user.workshop());
        String ip = httpRequest.getRemoteAddr();
        IdempotencyKeys.requireValid(idempotencyKey);
        String rawBody = StrictRequestBody.decode(rawBodyBytes);
        safetyPermitService.validateReviewRequest(workOrderId, rawBody);
        IdempotencyRequest request = new IdempotencyRequest(
                user.id(),
                REVIEW_ENDPOINT,
                idempotencyKey,
                "POST",
                httpRequest.getRequestURI(),
                httpRequest.getQueryString(),
                rawBody);
        try {
            IdempotencyResult<SafetyPermitActionResponse> result = idempotentCommandExecutor.execute(
                    request,
                    SafetyPermitActionResponse.class,
                    context -> {
                        SafetyPermitActionResult outcome = safetyPermitService.review(
                                workOrderId, rawBody, actor, ip);
                        return new CommandResult<>(200, SafetyPermitActionResponse.from(outcome));
                    });
            return toResponse(result);
        } catch (InvalidTransitionException exception) {
            workOrderActionService.recordTransitionRejected(
                    exception, new WorkOrderActor(user.id(), user.role()), ip);
            throw exception;
        }
    }

    @GetMapping("/{id}/safety-permits")
    @PreAuthorize("hasAnyRole('OPERATOR', 'TECHNICIAN', 'SUPERVISOR')")
    public Object listSafetyPermits(
            @PathVariable("id") long workOrderId,
            @AuthenticationPrincipal Jwt jwt) {
        CurrentUserProfile user = authService.currentUser(jwt);
        PermitHistory history = safetyPermitService.history(
                workOrderId, new PermitActor(user.id(), user.role(), user.workshop()));
        if ("operator".equals(user.role())) {
            PermitRecord latest = history.permits().isEmpty() ? null : history.permits().getLast();
            return SafetyPermitSummaryResponse.fromLatest(history.latestVersion(), latest);
        }
        if ("technician".equals(user.role())) {
            return SafetyPermitHistoryTechnicianResponse.from(history);
        }
        return SafetyPermitHistoryFullResponse.from(history);
    }

    private static ResponseEntity<SafetyPermitActionResponse> toResponse(
            IdempotencyResult<SafetyPermitActionResponse> result) {
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(result.status());
        result.headers().forEach(builder::header);
        return builder.body(result.body());
    }
}
