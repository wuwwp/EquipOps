package com.equipops.shared.security;

import java.io.IOException;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Ensures a CSRF cookie is present before the authorization/entry-point
 * response is committed for normal API traffic. It runs after CsrfFilter and
 * skips machine alarm endpoints, actuator probes and WebSocket handshakes.
 */
public class CsrfCookieInitializationFilter extends OncePerRequestFilter {

    private final SessionCookieService cookieService;

    public CsrfCookieInitializationFilter(SessionCookieService cookieService) {
        this.cookieService = cookieService;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String path = SecurityRequestMatchers.applicationPath(request);
        return SecurityRequestMatchers.isCsrfCookieExempt(request.getMethod(), path);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        cookieService.ensureCsrfCookie(request, response);
        chain.doFilter(request, response);
    }
}