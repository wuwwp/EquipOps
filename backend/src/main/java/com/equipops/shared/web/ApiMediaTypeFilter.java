package com.equipops.shared.web;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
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
 * JSON error envelope. The four no-body endpoints leave Content-Type checking
 * to the strict raw-body guard so any non-empty bytes return 400.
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

    private static final List<Pattern> NO_BODY_ENDPOINTS = List.of(
            Pattern.compile("^/api/work-orders/[^/]+/(accept|submit-acceptance|close)$"),
            Pattern.compile("^/api/reservations/[^/]+/release$"));

    private static final Pattern QVALUE_PATTERN = Pattern.compile(
            "^(?:0(?:\\.\\d{0,3})?|1(?:\\.0{0,3})?)$");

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
        if (!acceptsJson(request)) {
            writeError(response, HttpStatus.NOT_ACCEPTABLE, "NOT_ACCEPTABLE", "不支持的响应媒体类型");
            return;
        }
        if (!contentTypeAllowed(request)) {
            writeError(response, HttpStatus.UNSUPPORTED_MEDIA_TYPE, "UNSUPPORTED_MEDIA_TYPE",
                    "不支持的请求媒体类型");
            return;
        }
        // The contract guarantees JSON responses for every /api/** request that
        // passes negotiation; pin the downstream Accept header to application/json
        // so MVC never fails with 406 after a business transaction commits.
        filterChain.doFilter(new JsonAcceptRequestWrapper(request), response);
    }

    private static boolean acceptsJson(HttpServletRequest request) {
        Enumeration<String> headerValues = request.getHeaders(HttpHeaders.ACCEPT);
        List<String> values = new ArrayList<>();
        if (headerValues != null) {
            while (headerValues.hasMoreElements()) {
                String value = headerValues.nextElement();
                if (value != null && !value.isBlank()) {
                    values.add(value);
                }
            }
        }
        if (values.isEmpty()) {
            return true;
        }
        List<MediaType> mediaTypes;
        try {
            mediaTypes = MediaType.parseMediaTypes(String.join(",", values));
        } catch (InvalidMediaTypeException exception) {
            return false;
        }
        if (mediaTypes.isEmpty()) {
            return true;
        }
        int bestSpecificity = -1;
        double bestQuality = 0.0;
        boolean matched = false;
        for (MediaType mediaType : mediaTypes) {
            if (!isValidMediaRange(mediaType)) {
                return false;
            }
            Double quality = qualityOf(mediaType);
            if (quality == null) {
                return false;
            }
            int specificity = jsonRangeSpecificity(mediaType);
            if (specificity < 0) {
                continue;
            }
            if (specificity > bestSpecificity) {
                bestSpecificity = specificity;
                bestQuality = quality;
                matched = true;
            } else if (specificity == bestSpecificity) {
                bestQuality = Math.max(bestQuality, quality);
            }
        }
        return matched && bestQuality > 0.0;
    }

    private static boolean isValidMediaRange(MediaType mediaType) {
        String type = mediaType.getType();
        String subtype = mediaType.getSubtype();
        if (type == null || type.isBlank() || subtype == null || subtype.isBlank()) {
            return false;
        }
        if ("*".equals(type)) {
            return "*".equals(subtype);
        }
        if (subtype.contains("*")) {
            return "*".equals(subtype);
        }
        return true;
    }

    private static Double qualityOf(MediaType mediaType) {
        String rawQ = null;
        for (Map.Entry<String, String> parameter : mediaType.getParameters().entrySet()) {
            if ("q".equalsIgnoreCase(parameter.getKey())) {
                rawQ = parameter.getValue();
            }
        }
        if (rawQ == null) {
            return 1.0;
        }
        String value = rawQ.trim();
        if (!QVALUE_PATTERN.matcher(value).matches()) {
            return null;
        }
        return Double.parseDouble(value);
    }

    private static int jsonRangeSpecificity(MediaType mediaType) {
        String type = mediaType.getType();
        String subtype = mediaType.getSubtype();
        if ("*".equals(type) && "*".equals(subtype)) {
            return 0;
        }
        if ("application".equalsIgnoreCase(type) && "*".equals(subtype)) {
            return 1;
        }
        if ("application".equalsIgnoreCase(type) && "json".equalsIgnoreCase(subtype)) {
            return 2;
        }
        return -1;
    }

    private static boolean contentTypeAllowed(HttpServletRequest request) {
        if (isNoBodyEndpoint(request)) {
            return true;
        }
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

    private static boolean isNoBodyEndpoint(HttpServletRequest request) {
        String method = request.getMethod();
        if (!"POST".equals(method) && !"PUT".equals(method)) {
            return false;
        }
        String uri = request.getRequestURI();
        for (Pattern pattern : NO_BODY_ENDPOINTS) {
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

    private static final class JsonAcceptRequestWrapper extends HttpServletRequestWrapper {

        private JsonAcceptRequestWrapper(HttpServletRequest request) {
            super(request);
        }

        @Override
        public String getHeader(String name) {
            if (HttpHeaders.ACCEPT.equalsIgnoreCase(name)) {
                return MediaType.APPLICATION_JSON_VALUE;
            }
            return super.getHeader(name);
        }

        @Override
        public Enumeration<String> getHeaders(String name) {
            if (HttpHeaders.ACCEPT.equalsIgnoreCase(name)) {
                return Collections.enumeration(List.of(MediaType.APPLICATION_JSON_VALUE));
            }
            return super.getHeaders(name);
        }
    }
}
