package com.equipops.shared.security;

import java.io.IOException;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.HttpStatus;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.web.access.AccessDeniedHandler;

import tools.jackson.databind.json.JsonMapper;

/**
 * Emits the unified 403 error body when an authenticated role is not allowed.
 */
public final class RestAccessDeniedHandler implements AccessDeniedHandler {

    private final JsonMapper jsonMapper;
    private final AuthzDenialLogger authzDenialLogger;

    public RestAccessDeniedHandler(JsonMapper jsonMapper, AuthzDenialLogger authzDenialLogger) {
        this.jsonMapper = jsonMapper;
        this.authzDenialLogger = authzDenialLogger;
    }

    @Override
    public void handle(HttpServletRequest request, HttpServletResponse response,
                       AccessDeniedException accessDeniedException) throws IOException {
        authzDenialLogger.logDenied(
                request, AuthzDenialReason.PERMISSION_DENIED, HttpStatus.FORBIDDEN);
        RestErrorWriter.write(jsonMapper, response, HttpStatus.FORBIDDEN,
                "FORBIDDEN", "无权限执行该操作");
    }
}
