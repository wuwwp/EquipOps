package com.equipops.shared.security;

import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.Set;

import org.springframework.core.env.Environment;

import com.equipops.shared.config.EquipOpsProperties;

/**
 * Validated cookie/session/WebSocket deployment settings. Production defaults
 * fail closed: __Host- cookies must be Secure, no wildcard Origin is allowed,
 * and insecure cookies are only accepted under an explicit demo/dev profile.
 */
public record SessionSecuritySettings(
        String cookieName,
        String csrfCookieName,
        boolean secure,
        Duration idleTimeout,
        Duration absoluteTimeout,
        Duration touchThrottle,
        Duration cleanupRetention,
        int cleanupBatchSize,
        Duration cleanupInterval,
        Set<String> allowedOrigins) {

    public static final String CSRF_HEADER_NAME = "X-XSRF-TOKEN";
    public static final String PASSIVE_HEADER_NAME = "X-EquipOps-Passive";
    public static final String ACTOR_HEADER_NAME = "X-EquipOps-Actor-Id";
    public static final String PROD_COOKIE_NAME = "__Host-equipops_session";
    public static final String PROD_CSRF_COOKIE_NAME = "__Host-XSRF-TOKEN";
    public static final String DEMO_COOKIE_NAME = "equipops_session";
    public static final String DEMO_CSRF_COOKIE_NAME = "XSRF-TOKEN";

    public static SessionSecuritySettings from(EquipOpsProperties properties, Environment environment) {
        EquipOpsProperties.Auth auth = properties.auth();
        EquipOpsProperties.Session rawSession = auth == null ? null : auth.session();
        EquipOpsProperties.WebSocket rawWs = auth == null ? null : auth.websocket();
        boolean demoProfile = Arrays.stream(environment.getActiveProfiles())
                .anyMatch(profile -> profile.equalsIgnoreCase("demo") || profile.equalsIgnoreCase("dev"));

        String cookieName = textOrDefault(rawSession == null ? null : rawSession.cookieName(),
                demoProfile ? DEMO_COOKIE_NAME : PROD_COOKIE_NAME);
        String csrfCookieName = textOrDefault(rawSession == null ? null : rawSession.csrfCookieName(),
                demoProfile ? DEMO_CSRF_COOKIE_NAME : PROD_CSRF_COOKIE_NAME);
        boolean secure = rawSession == null || rawSession.secure();
        Duration idle = durationOrDefault(rawSession == null ? null : rawSession.idleTimeout(), Duration.ofMinutes(30));
        Duration absolute = durationOrDefault(rawSession == null ? null : rawSession.absoluteTimeout(),
                Duration.ofHours(12));
        Duration throttle = durationOrDefault(rawSession == null ? null : rawSession.touchThrottle(),
                Duration.ofSeconds(60));
        Duration retention = durationOrDefault(rawSession == null ? null : rawSession.cleanupRetention(),
                Duration.ofDays(7));
        int batchSize = rawSession == null || rawSession.cleanupBatchSize() <= 0
                ? 500 : rawSession.cleanupBatchSize();
        Duration cleanupInterval = durationOrDefault(rawSession == null ? null : rawSession.cleanupInterval(),
                Duration.ofHours(1));
        Set<String> origins = parseOrigins(rawWs == null ? null : rawWs.allowedOrigins());

        validate(cookieName, csrfCookieName, secure, idle, absolute, throttle, retention, batchSize,
                cleanupInterval, origins, demoProfile);
        return new SessionSecuritySettings(cookieName, csrfCookieName, secure, idle, absolute, throttle,
                retention, batchSize, cleanupInterval, origins);
    }

    private static void validate(String cookieName, String csrfCookieName, boolean secure,
                                 Duration idle, Duration absolute, Duration throttle, Duration retention,
                                 int batchSize, Duration cleanupInterval, Set<String> origins,
                                 boolean demoProfile) {
        if (idle.isZero() || idle.isNegative() || absolute.compareTo(idle) < 0) {
            throw new IllegalStateException("Session idle/absolute timeout configuration is invalid");
        }
        if (throttle.isNegative() || retention.isNegative() || cleanupInterval.isZero()
                || cleanupInterval.isNegative() || batchSize <= 0) {
            throw new IllegalStateException("Session cleanup configuration is invalid");
        }
        for (String name : new String[] {cookieName, csrfCookieName}) {
            if (name.isBlank() || !name.matches("[A-Za-z0-9_.-]+")) {
                throw new IllegalStateException("Session cookie name is invalid: " + name);
            }
        }
        if (cookieName.equals(csrfCookieName)) {
            throw new IllegalStateException("Session and CSRF cookie names must differ");
        }
        if (cookieName.startsWith("__Host-") || csrfCookieName.startsWith("__Host-")) {
            if (!secure) {
                throw new IllegalStateException("__Host- cookies require Secure=true");
            }
        }
        if (!demoProfile) {
            if (!secure) {
                throw new IllegalStateException("Session cookies must be Secure outside demo/dev profiles");
            }
            if (!cookieName.startsWith("__Host-") || !csrfCookieName.startsWith("__Host-")) {
                throw new IllegalStateException("Production cookie names must use the __Host- prefix");
            }
            if (origins.isEmpty()) {
                throw new IllegalStateException("Production WebSocket allowed origins must be configured");
            }
            if (origins.stream().anyMatch(origin -> origin.contains("*"))) {
                throw new IllegalStateException("Wildcard WebSocket origins are not allowed in production");
            }
        }
        for (String origin : origins) {
            if (origin.contains("*") && !demoProfile) {
                throw new IllegalStateException("Wildcard WebSocket origins are not allowed in production");
            }
            if (!origin.startsWith("http://") && !origin.startsWith("https://")) {
                throw new IllegalStateException("WebSocket origin must be scheme://host[:port]: " + origin);
            }
        }
    }

    private static String textOrDefault(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private static Duration durationOrDefault(Duration value, Duration fallback) {
        return value == null ? fallback : value;
    }

    private static Set<String> parseOrigins(String raw) {
        if (raw == null || raw.isBlank()) {
            return Set.of();
        }
        Set<String> origins = new LinkedHashSet<>();
        for (String part : raw.split(",")) {
            String trimmed = part.trim();
            if (trimmed.endsWith("/")) {
                trimmed = trimmed.substring(0, trimmed.length() - 1);
            }
            if (!trimmed.isEmpty()) {
                origins.add(trimmed);
            }
        }
        return Set.copyOf(origins);
    }
}