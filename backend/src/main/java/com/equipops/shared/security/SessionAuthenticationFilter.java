package com.equipops.shared.security;

import java.io.IOException;
import java.util.Optional;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import com.equipops.shared.security.SessionIdGenerator.SessionUserPrincipal;

import tools.jackson.databind.json.JsonMapper;

/**
 * Resolves the session cookie into a Spring Security authentication. Invalid
 * cookies leave the request anonymous without clearing cookies; database
 * failures fail closed with the existing 500 envelope because MVC advice
 * cannot observe filter-chain exceptions.
 */
public class SessionAuthenticationFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(SessionAuthenticationFilter.class);

    private final SessionService sessionService;
    private final SessionCookieService cookieService;
    private final JsonMapper jsonMapper;

    public SessionAuthenticationFilter(SessionService sessionService, SessionCookieService cookieService,
                                       JsonMapper jsonMapper) {
        this.sessionService = sessionService;
        this.cookieService = cookieService;
        this.jsonMapper = jsonMapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String path = SecurityRequestMatchers.applicationPath(request);
        if (SecurityRequestMatchers.isSessionExempt(request.getMethod(), path)) {
            chain.doFilter(request, response);
            return;
        }
        String raw = cookieService.readSessionId(request);
        if (raw != null) {
            boolean passive = "1".equals(request.getHeader(SessionSecuritySettings.PASSIVE_HEADER_NAME));
            try {
                Optional<SessionUserPrincipal> principal = sessionService.authenticate(raw, passive);
                if (principal.isPresent()) {
                    SessionUserPrincipal user = principal.get();
                    Role role = Role.fromClaim(user.role())
                            .orElseThrow(() -> new IllegalStateException("Unsupported session role"));
                    SecurityContextHolder.getContext().setAuthentication(
                            SessionAuthenticationToken.authenticated(user, role));
                } else {
                    SecurityContextHolder.clearContext();
                }
            } catch (RuntimeException exception) {
                SecurityContextHolder.clearContext();
                log.error("Session authentication failed due to internal error", exception);
                RestErrorWriter.write(jsonMapper, response, HttpStatus.INTERNAL_SERVER_ERROR,
                        "INTERNAL_ERROR", "服务器内部错误");
                return;
            }
        }
        chain.doFilter(request, response);
    }
}