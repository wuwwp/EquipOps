package com.equipops.shared.web;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import tools.jackson.databind.json.JsonMapper;

/**
 * Pre-negotiates media types for every /api/** request before Spring MVC
 * handlers and idempotency claim/execution run: incompatible Accept -> 406,
 * non-JSON Content-Type on JSON-body endpoints -> 415, always with the unified
 * JSON error envelope.
 */
@Component
@Order(-90) // after Spring Security (-100) so 401/403 win; before MVC and idempotency
public class ApiMediaTypeFilter extends OncePerRequestFilter {

    private static final List<Pattern> JSON_BODY_ENDPOINTS = List.of(
            Pattern.compile("^/api/auth/login$"),
            Pattern.compile("^/api/work-orders$"),
            Pattern.compile("^/api/work-orders/[^/]+/(dispatch|safety-confirmations|safety-permits/review|start|pause|continue-repair|repair-record|acceptance|cancel|reservations)$"),
            Pattern.compile("^/api/integrations/alarms$"),
            Pattern.compile("^/api/equipment/[^/]+/simulated-alarms$"),
            Pattern.compile("^/api/source-events/[^/]+/dedup-review$"),
            Pattern.compile("^/api/spare-parts/[^/]+/receive$"),
            Pattern.compile("^/api/reservations/[^/]+/(issue|return)$"));

    private final JsonMapper jsonMapper;

    public ApiMediaTypeFilter(JsonMapper jsonMapper) {
        this.jsonMapper = jsonMapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !request.getRequestURI().startsWith("/api/");
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        if (!acceptsJson(request.getHeader(HttpHeaders.ACCEPT))) {
            writeError(response, HttpStatus.NOT_ACCEPTABLE, "NOT_ACCEPTABLE", "不支持的响应媒体类型");
            return;
        }
        if (!contentTypeAllowed(request)) {
            writeError(response, HttpStatus.UNSUPPORTED_MEDIA_TYPE, "UNSUPPORTED_MEDIA_TYPE",
                    "不支持的请求媒体类型");
            return;
        }
        filterChain.doFilter(request, response);
    }

    private static boolean acceptsJson(String acceptHeader) {
        if (acceptHeader == null || acceptHeader.isBlank()) {
            return true;
        }
        List<MediaType> mediaTypes;
        try {
            mediaTypes = MediaType.parseMediaTypes(acceptHeader);
        } catch (InvalidMediaTypeException exception) {
            return false;
        }
        for (MediaType mediaType : mediaTypes) {
            if (mediaType.getQualityValue() <= 0) {
                continue;
            }
            if (matchesJson(mediaType)) {
                return true;
            }
        }
        return false;
    }

    private static boolean matchesJson(MediaType mediaType) {
        if (mediaType.isWildcardType()) {
            return mediaType.isWildcardSubtype() || "json".equalsIgnoreCase(mediaType.getSubtype());
        }
        if (!"application".equalsIgnoreCase(mediaType.getType())) {
            return false;
        }
        String subtype = mediaType.getSubtype();
        return "*".equals(subtype) || "json".equalsIgnoreCase(subtype);
    }

    private static boolean contentTypeAllowed(HttpServletRequest request) {
        boolean hasBody = request.getContentLengthLong() > 0
                || (request.getHeader(HttpHeaders.TRANSFER_ENCODING) != null
                        && !request.getHeader(HttpHeaders.TRANSFER_ENCODING).isBlank());
        String contentType = request.getHeader(HttpHeaders.CONTENT_TYPE);
        boolean contentTypePresent = contentType != null && !contentType.isBlank();
        boolean jsonBodyEndpoint = isJsonBodyEndpoint(request);
        if (hasBody || (jsonBodyEndpoint && contentTypePresent)) {
            return contentTypePresent && isJsonContentType(contentType);
        }
        return true;
    }

    private static boolean isJsonBodyEndpoint(HttpServletRequest request) {
        String method = request.getMethod();
        if (!"POST".equals(method) && !"PUT".equals(method)) {
            return false;
        }
        String uri = request.getRequestURI();
        for (Pattern pattern : JSON_BODY_ENDPOINTS) {
            if (pattern.matcher(uri).matches()) {
                return true;
            }
        }
        return false;
    }

    private static boolean isJsonContentType(String contentType) {
        try {
            MediaType parsed = MediaType.parseMediaType(contentType);
            if (!"application".equalsIgnoreCase(parsed.getType())) {
                return false;
            }
            String subtype = parsed.getSubtype();
            return "json".equalsIgnoreCase(subtype) || subtype.toLowerCase().endsWith("+json");
        } catch (InvalidMediaTypeException exception) {
            return false;
        }
    }

    private void writeError(HttpServletResponse response, HttpStatus status, String code, String message)
            throws IOException {
        byte[] bytes = jsonMapper.writeValueAsBytes(
                ApiErrorResponse.of(code, message, Map.of()));
        response.setStatus(status.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentLength(bytes.length);
        response.getOutputStream().write(bytes);
    }
}
