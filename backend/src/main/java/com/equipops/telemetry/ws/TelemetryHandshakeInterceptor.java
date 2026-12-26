package com.equipops.telemetry.ws;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import jakarta.servlet.http.HttpServletRequest;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.http.server.ServletServerHttpRequest;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;
import org.springframework.web.util.UriComponentsBuilder;

import com.equipops.shared.security.RolePermissions;
import com.equipops.shared.security.Permission;
import com.equipops.shared.security.SessionCookieService;
import com.equipops.shared.security.SessionIdGenerator.SessionUserPrincipal;
import com.equipops.shared.security.SessionSecuritySettings;
import com.equipops.shared.security.SessionService;

/**
 * Cookie/Origin/permission native WebSocket handshake authentication.
 * Legacy ?token= is rejected with 400 even when a valid cookie is present.
 */
@Component
public class TelemetryHandshakeInterceptor implements HandshakeInterceptor {

    public static final String ATTR_SESSION_HASH = "telemetry_session_hash";
    public static final String ATTR_USER_ID = "telemetry_user_id";
    public static final String ATTR_USERNAME = "telemetry_username";
    public static final String ATTR_ROLE = "telemetry_role";

    private static final Logger log = LoggerFactory.getLogger(TelemetryHandshakeInterceptor.class);

    private final SessionService sessionService;
    private final SessionCookieService cookieService;
    private final SessionSecuritySettings settings;

    public TelemetryHandshakeInterceptor(SessionService sessionService,
                                         SessionCookieService cookieService,
                                         SessionSecuritySettings settings) {
        this.sessionService = sessionService;
        this.cookieService = cookieService;
        this.settings = settings;
    }

    @Override
    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                   WebSocketHandler wsHandler, Map<String, Object> attributes) {
        if (hasLegacyTokenParameter(request)) {
            response.setStatusCode(HttpStatus.BAD_REQUEST);
            return false;
        }
        if (!(request instanceof ServletServerHttpRequest servletRequest)) {
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            return false;
        }
        HttpServletRequest httpRequest = servletRequest.getServletRequest();
        String rawSessionId = cookieService.readSessionId(httpRequest);
        if (rawSessionId == null) {
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            return false;
        }
        if (!isAllowedOrigin(request)) {
            response.setStatusCode(HttpStatus.FORBIDDEN);
            return false;
        }
        try {
            Optional<SessionUserPrincipal> principal = sessionService.authenticate(rawSessionId, true);
            if (principal.isEmpty()) {
                response.setStatusCode(HttpStatus.UNAUTHORIZED);
                return false;
            }
            SessionUserPrincipal user = principal.get();
            var role = com.equipops.shared.security.Role.fromClaim(user.role()).orElse(null);
            if (role == null || !RolePermissions.grants(role, Permission.TELEMETRY_READ)) {
                response.setStatusCode(HttpStatus.FORBIDDEN);
                return false;
            }
            attributes.put(ATTR_SESSION_HASH, user.sessionHash());
            attributes.put(ATTR_USER_ID, user.userId());
            attributes.put(ATTR_USERNAME, user.username());
            attributes.put(ATTR_ROLE, user.role());
            return true;
        } catch (RuntimeException exception) {
            log.error("WebSocket handshake session check failed", exception);
            response.setStatusCode(HttpStatus.INTERNAL_SERVER_ERROR);
            return false;
        }
    }

    @Override
    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                               WebSocketHandler wsHandler, Exception exception) {
        // no-op
    }

    private static boolean hasLegacyTokenParameter(ServerHttpRequest request) {
        try {
            return UriComponentsBuilder.fromUri(request.getURI()).build()
                    .getQueryParams().containsKey("token");
        } catch (RuntimeException exception) {
            return true;
        }
    }

    private boolean isAllowedOrigin(ServerHttpRequest request) {
        List<String> origins = request.getHeaders().get(HttpHeaders.ORIGIN);
        if (origins == null || origins.size() != 1) {
            return false;
        }
        String origin = origins.get(0);
        if (origin == null || origin.isBlank() || "null".equalsIgnoreCase(origin.trim())) {
            return false;
        }
        String normalized = origin.trim();
        if (settings.allowedOrigins().contains(normalized)) {
            return true;
        }
        return settings.allowedOrigins().stream().anyMatch(allowed -> {
            if (!allowed.contains("*")) {
                return false;
            }
            String regex = java.util.regex.Pattern.quote(allowed).replace("*", "\\E.*\\Q");
            return normalized.matches(regex);
        });
    }
}