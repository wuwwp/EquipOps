package com.equipops.intake.web;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import com.equipops.shared.security.SessionIdGenerator.SessionUserPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.equipops.identity.AuthService;
import com.equipops.identity.CurrentUserProfile;
import com.equipops.intake.IntakeActor;
import com.equipops.intake.SourceEventService;
import com.equipops.intake.SourceEventService.ReviewResult;
import com.equipops.shared.idempotency.CommandResult;
import com.equipops.shared.idempotency.IdempotencyConstants;
import com.equipops.shared.idempotency.IdempotencyKeys;
import com.equipops.shared.idempotency.IdempotencyRequest;
import com.equipops.shared.idempotency.IdempotencyResult;
import com.equipops.shared.idempotency.IdempotentCommandExecutor;
import com.equipops.shared.web.IdempotentResponses;
import com.equipops.shared.web.StrictRequestBody;

@RestController
@RequestMapping("/api")
public class SourceEventController {

    static final String REVIEW_ENDPOINT = "POST /api/source-events/{event_row_id}/dedup-review";

    private final SourceEventService sourceEventService;
    private final AuthService authService;
    private final IdempotentCommandExecutor idempotentCommandExecutor;

    public SourceEventController(SourceEventService sourceEventService,
                                 AuthService authService,
                                 IdempotentCommandExecutor idempotentCommandExecutor) {
        this.sourceEventService = sourceEventService;
        this.authService = authService;
        this.idempotentCommandExecutor = idempotentCommandExecutor;
    }

    @GetMapping("/source-events")
    @PreAuthorize("hasAuthority('source_event:read')")
    public SourceEventListResponse listSourceEvents(
            @RequestParam(name = "dedup_review_status", required = false) String dedupReviewStatus,
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "size", defaultValue = "20") int size) {
        return SourceEventListResponse.from(sourceEventService.list(dedupReviewStatus, page, size));
    }

    @PostMapping("/source-events/{event_row_id}/dedup-review")
    @PreAuthorize("hasAuthority('source_event:dedup_review')")
    public ResponseEntity<SourceEventReviewResponse> reviewDedupSourceEvent(
            @PathVariable("event_row_id") long eventRowId,
            @RequestHeader(name = IdempotencyConstants.HEADER_NAME, required = false) String idempotencyKey,
            @RequestBody(required = false) byte[] rawBodyBytes,
            @AuthenticationPrincipal SessionUserPrincipal principal,
            HttpServletRequest httpRequest) {
        CurrentUserProfile user = authService.currentUser(principal);
        IdempotencyKeys.requireValid(idempotencyKey);
        String rawBody = StrictRequestBody.decode(rawBodyBytes);
        sourceEventService.validateReviewRequest(eventRowId, rawBody);
        IdempotencyRequest request = new IdempotencyRequest(
                user.id(),
                REVIEW_ENDPOINT,
                idempotencyKey,
                "POST",
                httpRequest.getRequestURI(),
                httpRequest.getQueryString(),
                rawBody);
        IdempotencyResult<SourceEventReviewResponse> result = idempotentCommandExecutor.execute(
                request,
                SourceEventReviewResponse.class,
                context -> {
                    ReviewResult outcome = sourceEventService.review(
                            eventRowId,
                            rawBody,
                            new IntakeActor(user.id(), user.role(), user.workshop()),
                            httpRequest.getRemoteAddr());
                    return new CommandResult<>(200, SourceEventReviewResponse.from(outcome));
                });
        return IdempotentResponses.toResponse(result);
    }
}
