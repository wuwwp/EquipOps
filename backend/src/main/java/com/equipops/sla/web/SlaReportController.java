package com.equipops.sla.web;

import java.time.Instant;
import java.util.Set;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import com.equipops.shared.security.SessionIdGenerator.SessionUserPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.equipops.identity.AuthService;
import com.equipops.identity.CurrentUserProfile;
import com.equipops.sla.SlaReportResponse;
import com.equipops.sla.SlaService;
import com.equipops.shared.web.StrictQueryParams;

@RestController
@RequestMapping("/api/reports")
public class SlaReportController {

    private static final Set<String> QUERY_PARAMS = Set.of("from", "to");

    private final SlaService slaService;
    private final AuthService authService;

    public SlaReportController(SlaService slaService, AuthService authService) {
        this.slaService = slaService;
        this.authService = authService;
    }

    @GetMapping("/sla")
    @PreAuthorize("hasAuthority('report:sla:read')")
    public SlaReportResponse getSlaReport(@AuthenticationPrincipal SessionUserPrincipal principal,
                                          HttpServletRequest request) {
        CurrentUserProfile user = authService.currentUser(principal);
        if (user == null) {
            throw new IllegalStateException("current user missing");
        }
        StrictQueryParams params = StrictQueryParams.parse(request, QUERY_PARAMS);
        Instant from = params.instantValue("from");
        Instant to = params.instantValue("to");
        return slaService.report(from, to);
    }
}