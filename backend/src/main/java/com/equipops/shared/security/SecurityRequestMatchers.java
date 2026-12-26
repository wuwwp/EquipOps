package com.equipops.shared.security;

import java.util.Set;

import jakarta.servlet.http.HttpServletRequest;

/** Exact, centralized route classification used by filters and interceptors. */
public final class SecurityRequestMatchers {

    public static final String LOGIN_PATH = "/api/auth/login";
    public static final String LOGOUT_PATH = "/api/auth/logout";
    public static final String ME_PATH = "/api/auth/me";
    public static final String ALARM_PATH = "/api/integrations/alarms";
    public static final String ALARM_RECOVERY_PATH = "/api/integrations/alarms/recovery";
    public static final String HEALTH_PATH = "/actuator/health";
    public static final String PROMETHEUS_PATH = "/actuator/prometheus";

    /** 21 business write routes that require X-XSRF-TOKEN and X-EquipOps-Actor-Id. */
    public static final Set<String> BUSINESS_WRITE_ROUTES = Set.of(
            "POST /api/work-orders",
            "POST /api/work-orders/{id}/dispatch",
            "POST /api/work-orders/{id}/safety-confirmations",
            "POST /api/work-orders/{id}/safety-permits/review",
            "POST /api/work-orders/{id}/start",
            "POST /api/work-orders/{id}/pause",
            "POST /api/work-orders/{id}/continue-repair",
            "PUT /api/work-orders/{id}/repair-record",
            "POST /api/work-orders/{id}/advice",
            "POST /api/work-orders/{id}/accept",
            "POST /api/work-orders/{id}/acceptance",
            "POST /api/work-orders/{id}/submit-acceptance",
            "POST /api/work-orders/{id}/close",
            "POST /api/work-orders/{id}/cancel",
            "POST /api/work-orders/{id}/reservations",
            "POST /api/reservations/{id}/release",
            "POST /api/reservations/{id}/issue",
            "POST /api/reservations/{id}/return",
            "POST /api/equipment/{id}/simulated-alarms",
            "POST /api/source-events/{event_row_id}/dedup-review",
            "POST /api/spare-parts/{id}/receive");

    private SecurityRequestMatchers() {
    }

    public static String applicationPath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String context = request.getContextPath();
        if (context != null && !context.isEmpty() && uri.startsWith(context)) {
            return uri.substring(context.length());
        }
        return uri;
    }

    public static boolean isLogin(String method, String path) {
        return "POST".equalsIgnoreCase(method) && LOGIN_PATH.equals(path);
    }

    public static boolean isLogout(String method, String path) {
        return "POST".equalsIgnoreCase(method) && LOGOUT_PATH.equals(path);
    }

    public static boolean isAuthLifecycle(String method, String path) {
        return isLogin(method, path) || isLogout(method, path);
    }

    public static boolean isMachineAlarm(String method, String path) {
        return "POST".equalsIgnoreCase(method)
                && (ALARM_PATH.equals(path) || ALARM_RECOVERY_PATH.equals(path));
    }

    public static boolean isActuatorExempt(String method, String path) {
        return "GET".equalsIgnoreCase(method)
                && (HEALTH_PATH.equals(path) || PROMETHEUS_PATH.equals(path));
    }

    /** No session lookup and no CSRF token/cookie generation for these requests. */
    public static boolean isSessionExempt(String method, String path) {
        return isMachineAlarm(method, path) || isActuatorExempt(method, path);
    }

    /** No CSRF cookie/token initialization for these requests. */
    public static boolean isCsrfCookieExempt(String method, String path) {
        return isSessionExempt(method, path) || path.startsWith("/ws/");
    }

    /** State-changing methods need CSRF except the two machine alarm writes. */
    public static boolean requiresCsrf(String method, String path) {
        String normalized = method == null ? "" : method.toUpperCase();
        if (!normalized.equals("POST") && !normalized.equals("PUT")
                && !normalized.equals("PATCH") && !normalized.equals("DELETE")) {
            return false;
        }
        return !isMachineAlarm(normalized, path);
    }

    public static boolean isBusinessWriteRoute(String method, String routePattern) {
        return routePattern != null && BUSINESS_WRITE_ROUTES.contains(
                method.toUpperCase() + " " + routePattern);
    }
}