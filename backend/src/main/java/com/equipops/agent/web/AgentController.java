package com.equipops.agent.web;

import java.util.Map;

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
import org.springframework.web.bind.annotation.RestController;

import com.equipops.agent.AgentAdviceService;
import com.equipops.identity.AuthService;
import com.equipops.identity.CurrentUserProfile;
import com.equipops.shared.idempotency.IdempotencyConstants;
import com.equipops.shared.idempotency.IdempotencyKeys;
import com.equipops.shared.idempotency.IdempotencyResult;
import com.equipops.shared.web.IdempotentResponses;
import com.equipops.shared.web.StrictRequestBody;

@RestController
public class AgentController {

    private final AgentAdviceService agentAdviceService;
    private final AuthService authService;

    public AgentController(AgentAdviceService agentAdviceService, AuthService authService) {
        this.agentAdviceService = agentAdviceService;
        this.authService = authService;
    }

    @PostMapping("/api/work-orders/{id}/advice")
    @PreAuthorize("hasAuthority('advice:create')")
    public ResponseEntity<AgentAdviceResponse> advise(
            @PathVariable("id") long workOrderId,
            @RequestHeader(name = IdempotencyConstants.HEADER_NAME, required = false) String idempotencyKey,
            @RequestBody(required = false) byte[] rawBodyBytes,
            @AuthenticationPrincipal SessionUserPrincipal principal,
            HttpServletRequest httpRequest) {
        CurrentUserProfile user = authService.currentUser(principal);
        IdempotencyKeys.requireValid(idempotencyKey);
        String rawBody = StrictRequestBody.decode(rawBodyBytes);
        String query = agentAdviceService.validateAdviceBody(rawBody);
        IdempotencyResult<AgentAdviceResponse> result = agentAdviceService.advise(
                workOrderId, user, idempotencyKey, rawBody, query,
                httpRequest.getRequestURI(), httpRequest.getQueryString(), httpRequest.getRemoteAddr());
        return IdempotentResponses.toResponse(result);
    }

    @GetMapping("/api/agent-runs/{id}")
    @PreAuthorize("hasAuthority('agent_run:read')")
    public Map<String, Object> getRun(
            @PathVariable("id") long runId,
            @AuthenticationPrincipal SessionUserPrincipal principal) {
        CurrentUserProfile user = authService.currentUser(principal);
        return agentAdviceService.getRun(runId, user);
    }
}