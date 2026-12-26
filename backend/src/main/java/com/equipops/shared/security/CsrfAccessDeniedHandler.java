package com.equipops.shared.security;

import java.io.IOException;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.AuthenticationTrustResolver;
import org.springframework.security.authentication.AuthenticationTrustResolverImpl;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.access.AccessDeniedHandler;

import com.equipops.shared.security.RestAuthenticationEntryPoint;

import tools.jackson.databind.json.JsonMapper;

/**
 * CSRF rejections never enter RestAccessDeniedHandler and never produce
 * authz_denied logs. Anonymous requests to protected paths get 401 before
 * CSRF; login/logout and authenticated writes get 403 CSRF_INVALID.
 */
public final class CsrfAccessDeniedHandler implements AccessDeniedHandler {

    private final RestAuthenticationEntryPoint entryPoint;
    private final JsonMapper jsonMapper;
    private final AuthenticationTrustResolver trustResolver = new AuthenticationTrustResolverImpl();

    public CsrfAccessDeniedHandler(RestAuthenticationEntryPoint entryPoint, JsonMapper jsonMapper) {
        this.entryPoint = entryPoint;
        this.jsonMapper = jsonMapper;
    }

    @Override
    public void handle(HttpServletRequest request, HttpServletResponse response,
                       AccessDeniedException accessDeniedException) throws IOException {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        String path = SecurityRequestMatchers.applicationPath(request);
        boolean anonymous = authentication == null
                || !authentication.isAuthenticated()
                || trustResolver.isAnonymous(authentication);
        if (anonymous && !SecurityRequestMatchers.isAuthLifecycle(request.getMethod(), path)) {
            try {
                entryPoint.commence(request, response,
                        new org.springframework.security.authentication.InsufficientAuthenticationException(
                                "Authentication required"));
            } catch (IOException | jakarta.servlet.ServletException exception) {
                throw new IllegalStateException(exception);
            }
            return;
        }
        RestErrorWriter.write(jsonMapper, response, HttpStatus.FORBIDDEN, "FORBIDDEN", "无权限执行该操作",
                Map.of("reason", "CSRF_INVALID"));
    }
}