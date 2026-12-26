package com.equipops.shared.web;

import java.util.Map;

import org.springframework.http.HttpStatus;

import com.equipops.shared.security.AuthzDenialReason;

/**
 * Expected API error mapped to the unified error response envelope.
 * The internal denial reason is never included in response details.
 */
public class ApiException extends RuntimeException {

    private final HttpStatus status;
    private final String code;
    private final Map<String, Object> details;
    private final Long retryAfterSeconds;
    private final AuthzDenialReason denialReason;

    public ApiException(HttpStatus status, String code, String message,
                        Map<String, Object> details, Long retryAfterSeconds) {
        this(status, code, message, details, retryAfterSeconds, defaultReason(status, code));
    }

    private ApiException(HttpStatus status, String code, String message,
                         Map<String, Object> details, Long retryAfterSeconds,
                         AuthzDenialReason denialReason) {
        super(message);
        this.status = status;
        this.code = code;
        this.details = details == null ? Map.of() : details;
        this.retryAfterSeconds = retryAfterSeconds;
        this.denialReason = denialReason;
    }

    public String getCode() {
        return code;
    }

    public static ApiException badRequest(String message) {
        return new ApiException(HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", message, Map.of(), null);
    }

    public static ApiException unauthorized(String message) {
        return new ApiException(HttpStatus.UNAUTHORIZED, "AUTH_INVALID_CREDENTIALS", message, Map.of(), null);
    }

    public static ApiException tooManyRequests(String code, String message, long retryAfterSeconds) {
        return new ApiException(HttpStatus.TOO_MANY_REQUESTS, code, message, Map.of(), retryAfterSeconds);
    }

    public static ApiException forbidden(String message) {
        return new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", message, Map.of(), null);
    }

    /**
     * Controlled 403 that carries a machine-readable reason but is not an
     * authorization denial (no authz_denied log).
     */
    public static ApiException forbiddenWithReason(String reason, String message) {
        return new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", message,
                Map.of("reason", reason), null, null);
    }

    public static ApiException notFound(String message) {
        return new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", message, Map.of(), null);
    }

    /** Same external 404 envelope/message as notFound, tagged internally as out-of-scope. */
    public static ApiException outOfScope(String message) {
        return new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", message, Map.of(), null,
                AuthzDenialReason.OUT_OF_SCOPE);
    }

    public HttpStatus status() {
        return status;
    }

    public String code() {
        return code;
    }

    public Map<String, Object> details() {
        return details;
    }

    public Long retryAfterSeconds() {
        return retryAfterSeconds;
    }

    public AuthzDenialReason denialReason() {
        return denialReason;
    }

    private static AuthzDenialReason defaultReason(HttpStatus status, String code) {
        if (status == HttpStatus.FORBIDDEN) {
            return AuthzDenialReason.PERMISSION_DENIED;
        }
        if (status == HttpStatus.NOT_FOUND) {
            return AuthzDenialReason.NOT_FOUND;
        }
        if (status == HttpStatus.CONFLICT && "INVALID_TRANSITION".equals(code)) {
            return AuthzDenialReason.STATE_CONFLICT;
        }
        return null;
    }
}
