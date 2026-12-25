package com.equipops.shared.security;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * Captures the handler's single declared permission code before method
 * security runs so denial logs can identify the permission without exposing
 * the request path or any resource identifier.
 */
@Component
public class RequiredPermissionInterceptor implements HandlerInterceptor {

    private static final Pattern AUTHORITY = Pattern.compile("hasAuthority\\('([a-z0-9_:]+)'\\)");

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (handler instanceof HandlerMethod handlerMethod) {
            PreAuthorize annotation = AnnotatedElementUtils.findMergedAnnotation(
                    handlerMethod.getMethod(), PreAuthorize.class);
            if (annotation != null) {
                Matcher matcher = AUTHORITY.matcher(annotation.value());
                if (matcher.matches()) {
                    request.setAttribute(
                            AuthzDenialLogger.REQUIRED_PERMISSION_ATTRIBUTE, matcher.group(1));
                }
            }
        }
        return true;
    }
}