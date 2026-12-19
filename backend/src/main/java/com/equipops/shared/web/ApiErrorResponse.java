package com.equipops.shared.web;

import java.util.Map;

/**
 * Unified error response skeleton. The trace_id field is populated from the
 * request-scoped MDC set by TraceIdFilter.
 */
public record ApiErrorResponse(String code, String message, Map<String, Object> details, String trace_id) {

    public static ApiErrorResponse of(String code, String message, Map<String, Object> details) {
        return new ApiErrorResponse(code, message, details == null ? Map.of() : details, TraceIdFilter.currentTraceId());
    }
}
