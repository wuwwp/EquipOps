package com.equipops.shared.security;

import java.util.regex.Pattern;

import jakarta.servlet.http.HttpServletRequest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerMapping;

import com.equipops.shared.web.TraceIdFilter;

/**
 * Emits a single sanitized structured {@code authz_denied} log line per HTTP
 * request for permission denials and out-of-scope resource access. Ordinary
 * 404s, state conflicts and authentication failures (401) are not authorization
 * denials and are intentionally not logged here. Only an allowlist of fields is
 * emitted; tokens, usernames, request bodies, query strings, idempotency keys
 * and raw resource identifiers/paths are never logged.
 */
@Component
public class AuthzDenialLogger {

    public static final String REQUIRED_PERMISSION_ATTRIBUTE =
            AuthzDenialLogger.class.getName() + ".requiredPermission";
    private static final String LOGGED_ATTRIBUTE =
            AuthzDenialLogger.class.getName() + ".logged";
    private static final Pattern SAFE_FIELD = Pattern.compile("[A-Za-z0-9_:./{}\\-]{1,128}");

    private static final Logger log = LoggerFactory.getLogger(AuthzDenialLogger.class);

    public void logDenied(HttpServletRequest request, AuthzDenialReason reason, HttpStatus status) {
        if (reason != AuthzDenialReason.OUT_OF_SCOPE
                && reason != AuthzDenialReason.PERMISSION_DENIED) {
            return;
        }
        if (request == null || request.getAttribute(LOGGED_ATTRIBUTE) != null) {
            return;
        }
        request.setAttribute(LOGGED_ATTRIBUTE, Boolean.TRUE);
        ActorFields actor = actorFields();
        String permission = field(request.getAttribute(REQUIRED_PERMISSION_ATTRIBUTE));
        String routeTemplate = routeTemplate(request);
        String traceId = field(TraceIdFilter.currentTraceId());
        log.warn("event=authz_denied trace_id={} actor_id={} role={} permission={} route_template={} "
                        + "reason={} http_status={}",
                traceId, actor.id(), actor.role(), permission, routeTemplate,
                reason.name(), status.value());
    }

    private static ActorFields actorFields() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !authentication.isAuthenticated()) {
            return new ActorFields("-", "-");
        }
        Jwt jwt = null;
        if (authentication.getPrincipal() instanceof Jwt principalJwt) {
            jwt = principalJwt;
        } else if (authentication instanceof JwtAuthenticationToken jwtToken) {
            jwt = jwtToken.getToken();
        }
        if (jwt == null) {
            return new ActorFields("-", "-");
        }
        String subject = jwt.getSubject();
        String actorId = subject != null && subject.matches("[1-9][0-9]{0,18}") ? subject : "-";
        return new ActorFields(actorId, field(jwt.getClaimAsString("role")));
    }

    private static String routeTemplate(HttpServletRequest request) {
        Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        if (pattern == null) {
            return "-";
        }
        String text = pattern instanceof org.springframework.web.util.pattern.PathPattern pathPattern
                ? pathPattern.getPatternString()
                : pattern.toString();
        return field(text);
    }

    private static String field(Object value) {
        if (value == null) {
            return "-";
        }
        String text = value.toString();
        return SAFE_FIELD.matcher(text).matches() ? text : "-";
    }

    private record ActorFields(String id, String role) {
    }
}