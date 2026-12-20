package com.equipops.intake.web;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.equipops.identity.AuthService;
import com.equipops.identity.CurrentUserProfile;
import com.equipops.intake.IntakeActor;
import com.equipops.intake.IntakeResult;
import com.equipops.intake.IntakeService;
import com.equipops.shared.idempotency.CommandResult;
import com.equipops.shared.idempotency.IdempotencyConstants;
import com.equipops.shared.idempotency.IdempotencyKeys;
import com.equipops.shared.idempotency.IdempotencyRequest;
import com.equipops.shared.idempotency.IdempotencyResult;
import com.equipops.shared.idempotency.IdempotentCommandExecutor;
import com.equipops.shared.web.StrictRequestBody;

@RestController
@RequestMapping("/api")
public class ManualReportController {

    static final String ENDPOINT = "POST /api/work-orders";

    private final AuthService authService;
    private final IntakeService intakeService;
    private final IdempotentCommandExecutor idempotentCommandExecutor;

    public ManualReportController(AuthService authService,
                                  IntakeService intakeService,
                                  IdempotentCommandExecutor idempotentCommandExecutor) {
        this.authService = authService;
        this.intakeService = intakeService;
        this.idempotentCommandExecutor = idempotentCommandExecutor;
    }

    @PostMapping("/work-orders")
    @PreAuthorize("hasAnyRole('OPERATOR', 'TECHNICIAN', 'SUPERVISOR')")
    public ResponseEntity<IntakeResultResponse> createManualWorkOrder(
            @RequestHeader(name = IdempotencyConstants.HEADER_NAME, required = false) String idempotencyKey,
            @RequestBody(required = false) byte[] rawBodyBytes,
            @AuthenticationPrincipal Jwt jwt,
            HttpServletRequest httpRequest) {
        CurrentUserProfile user = authService.currentUser(jwt);
        IdempotencyKeys.requireValid(idempotencyKey);
        String rawBody = StrictRequestBody.decode(rawBodyBytes);
        intakeService.validateManualReportRequest(rawBody);
        IdempotencyRequest request = new IdempotencyRequest(
                user.id(),
                ENDPOINT,
                idempotencyKey,
                "POST",
                httpRequest.getRequestURI(),
                httpRequest.getQueryString(),
                rawBody);
        IdempotencyResult<IntakeResultResponse> result = idempotentCommandExecutor.execute(
                request,
                IntakeResultResponse.class,
                context -> {
                    IntakeResult outcome = intakeService.handleManualReport(
                            new IntakeActor(user.id(), user.role(), user.workshop()),
                            rawBody,
                            httpRequest.getRemoteAddr());
                    return new CommandResult<>(outcome.status(), IntakeResultResponse.from(outcome));
                });
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(result.status());
        result.headers().forEach(builder::header);
        return builder.body(result.body());
    }
}
