package com.equipops.shared.web;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.InvalidMediaTypeException;
import org.springframework.http.MediaType;
import org.springframework.http.server.PathContainer;
import org.springframework.http.server.RequestPath;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ServletRequestPathUtils;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

import tools.jackson.databind.json.JsonMapper;

/**
 * Pre-negotiates media types for every application-relative /api/** request
 * before Spring MVC handlers and idempotency claim/execution run:
 * incompatible Accept -> 406, non-JSON Content-Type on JSON-body endpoints ->
 * 415, always with the unified JSON error envelope. Route matching uses the
 * same MVC RequestPath + PathPattern semantics (context path stripped, path
 * segments decoded individually), so non-root context paths and valid
 * percent-encoded segments are classified exactly like MVC routes.
 *
 * The five no-body endpoints are checked against the raw request stream here,
 * before MVC parameter binding or multipart parsing: a known positive
 * Content-Length is rejected immediately; unknown length/chunked requests are
 * read to determine whether any raw byte exists. Confirmed empty bodies are
 * wrapped so downstream handlers and idempotency hashing see a truly empty
 * body.
 */
@Component
@Order(-90) // after springSecurityFilterChain (-100) so 401/403 win; before MVC and idempotency
public class ApiMediaTypeFilter extends OncePerRequestFilter {

    private static final PathPatternParser PATH_PATTERN_PARSER = PathPatternParser.defaultInstance;
    private static final PathPattern API_SCOPE = PATH_PATTERN_PARSER.parse("/api/**");
    private static final int MAX_MEDIA_RANGES = 50;

    private static final List<Route> JSON_BODY_ROUTES = List.of(
            route("POST", "/api/auth/login"),
            route("POST", "/api/work-orders"),
            route("POST", "/api/work-orders/{id}/dispatch"),
            route("POST", "/api/work-orders/{id}/safety-confirmations"),
            route("POST", "/api/work-orders/{id}/safety-permits/review"),
            route("POST", "/api/work-orders/{id}/start"),
            route("POST", "/api/work-orders/{id}/pause"),
            route("POST", "/api/work-orders/{id}/continue-repair"),
            route("PUT", "/api/work-orders/{id}/repair-record"),
            route("POST", "/api/work-orders/{id}/advice"),
            route("POST", "/api/work-orders/{id}/acceptance"),
            route("POST", "/api/work-orders/{id}/cancel"),
            route("POST", "/api/work-orders/{id}/reservations"),
            route("POST", "/api/integrations/alarms"),
            route("POST", "/api/integrations/alarms/recovery"),
            route("POST", "/api/equipment/{id}/simulated-alarms"),
            route("POST", "/api/source-events/{event_row_id}/dedup-review"),
            route("POST", "/api/spare-parts/{id}/receive"),
            route("POST", "/api/reservations/{id}/issue"),
            route("POST", "/api/reservations/{id}/return"));

    private static final List<Route> NO_BODY_ROUTES = List.of(
            route("POST", "/api/auth/logout"),
            route("POST", "/api/work-orders/{id}/accept"),
            route("POST", "/api/work-orders/{id}/submit-acceptance"),
            route("POST", "/api/work-orders/{id}/close"),
            route("POST", "/api/reservations/{id}/release"));

    private static final Pattern QVALUE_PATTERN = Pattern.compile(
            "^(?:0(?:\\.[0-9]{0,3})?|1(?:\\.0{0,3})?)$");

    private final JsonMapper jsonMapper;

    public ApiMediaTypeFilter(JsonMapper jsonMapper) {
        this.jsonMapper = jsonMapper;
    }

    public static List<String> registeredJsonBodyRoutes() {
        return JSON_BODY_ROUTES.stream()
                .map(route -> route.method() + " " + route.pattern().getPatternString())
                .toList();
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !isApiRequest(request);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        RequestPath requestPath = ServletRequestPathUtils.parse(request);
        PathContainer path = requestPath.pathWithinApplication();
        if (!acceptsJson(request)) {
            writeError(response, HttpStatus.NOT_ACCEPTABLE, "NOT_ACCEPTABLE", "不支持的响应媒体类型");
            return;
        }
        if (isRouteMatch(path, request.getMethod(), NO_BODY_ROUTES)) {
            if (hasNonEmptyRawBody(request)) {
                writeError(response, HttpStatus.BAD_REQUEST, "VALIDATION_ERROR", "该接口不接受请求体");
                return;
            }
            filterChain.doFilter(
                    new EmptyBodyRequestWrapper(new JsonAcceptRequestWrapper(request)), response);
            return;
        }
        if (!contentTypeAllowed(request, path)) {
            writeError(response, HttpStatus.UNSUPPORTED_MEDIA_TYPE, "UNSUPPORTED_MEDIA_TYPE",
                    "不支持的请求媒体类型");
            return;
        }
        // The contract guarantees JSON responses for every /api/** request that
        // passes negotiation; pin the downstream Accept header to application/json
        // so MVC never fails with 406 after a business transaction commits.
        filterChain.doFilter(new JsonAcceptRequestWrapper(request), response);
    }

    private static boolean isApiRequest(HttpServletRequest request) {
        try {
            RequestPath requestPath = ServletRequestPathUtils.parse(request);
            return API_SCOPE.matches(requestPath.pathWithinApplication());
        } catch (RuntimeException exception) {
            return false;
        }
    }

    private static boolean acceptsJson(HttpServletRequest request) {
        Enumeration<String> headerValues = request.getHeaders(HttpHeaders.ACCEPT);
        if (headerValues == null) {
            return true;
        }
        List<MediaType> mediaTypes = new ArrayList<>();
        while (headerValues.hasMoreElements()) {
            String headerValue = headerValues.nextElement();
            if (headerValue == null) {
                continue;
            }
            // Validate the raw RFC 9110 syntax before Spring normalizes the
            // header: Spring accepts quoted q values and quoted-pair escapes,
            // whereas Accept weights must be bare qvalue tokens.
            if (!isValidRawAcceptHeader(headerValue)) {
                return false;
            }
            List<MediaType> parsed;
            try {
                // Parse each header value on its own, matching Spring MVC's
                // HeaderContentNegotiationStrategy; never join raw header values
                // with commas because that can turn two invalid quoted values
                // into one valid-looking range.
                parsed = MediaType.parseMediaTypes(headerValue);
            } catch (InvalidMediaTypeException exception) {
                return false;
            }
            mediaTypes.addAll(parsed);
        }
        if (mediaTypes.isEmpty()) {
            return true;
        }
        // Spring MVC sorts acceptable ranges with MimeTypeUtils.sortBySpecificity,
        // which rejects lists larger than 50 elements with 406.
        if (mediaTypes.size() > MAX_MEDIA_RANGES) {
            return false;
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
            if (!matchesPlainJsonRepresentation(mediaType)) {
                continue;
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

    /**
     * Strict RFC 9110 Accept list syntax check on the raw header value. Empty
     * list elements and OWS around separators are accepted, media parameters
     * may be tokens or quoted-strings, and q must be a single unquoted qvalue
     * token; bare "*" and wildcard forms other than a single type wildcard or
     * the all-wildcard range are rejected.
     */
    private static boolean isValidRawAcceptHeader(String value) {
        int index = 0;
        int length = value.length();
        while (index < length) {
            index = skipOws(value, index);
            if (index >= length) {
                break;
            }
            if (value.charAt(index) == ',') {
                index++;
                continue;
            }
            index = parseRawMediaRange(value, index);
            if (index < 0) {
                return false;
            }
            index = skipOws(value, index);
            if (index < length) {
                if (value.charAt(index) != ',') {
                    return false;
                }
                index++;
            }
        }
        return true;
    }

    private static int parseRawMediaRange(String value, int start) {
        int index = start;
        int typeEnd = parseTokenEnd(value, index);
        if (typeEnd < 0) {
            return -1;
        }
        String type = value.substring(index, typeEnd);
        if (type.indexOf('*') >= 0 && !"*".equals(type)) {
            return -1;
        }
        index = typeEnd;
        if (index >= value.length() || value.charAt(index) != '/') {
            return -1;
        }
        index++;
        int subtypeEnd = parseTokenEnd(value, index);
        if (subtypeEnd < 0) {
            return -1;
        }
        String subtype = value.substring(index, subtypeEnd);
        if ("*".equals(type)) {
            if (!"*".equals(subtype)) {
                return -1;
            }
        } else if (subtype.indexOf('*') >= 0 && !"*".equals(subtype)) {
            return -1;
        }
        index = subtypeEnd;
        boolean seenQ = false;
        while (true) {
            int afterOws = skipOws(value, index);
            if (afterOws >= value.length() || value.charAt(afterOws) == ',') {
                return afterOws;
            }
            if (value.charAt(afterOws) != ';') {
                return -1;
            }
            index = skipOws(value, afterOws + 1);
            if (index >= value.length() || value.charAt(index) == ',') {
                return index;
            }
            if (value.charAt(index) == ';') {
                continue;
            }
            int nameEnd = parseTokenEnd(value, index);
            if (nameEnd < 0) {
                return -1;
            }
            String name = value.substring(index, nameEnd);
            index = nameEnd;
            if (index >= value.length() || value.charAt(index) != '=') {
                return -1;
            }
            index++;
            if (index >= value.length()) {
                return -1;
            }
            boolean quoted = value.charAt(index) == '"';
            String parameterValue = null;
            if (quoted) {
                index = parseQuotedStringEnd(value, index);
                if (index < 0) {
                    return -1;
                }
            } else {
                int valueEnd = parseTokenEnd(value, index);
                if (valueEnd < 0) {
                    return -1;
                }
                parameterValue = value.substring(index, valueEnd);
                index = valueEnd;
            }
            if ("q".equalsIgnoreCase(name)) {
                if (quoted || seenQ || parameterValue == null
                        || !QVALUE_PATTERN.matcher(parameterValue).matches()) {
                    return -1;
                }
                seenQ = true;
            }
        }
    }

    private static int parseTokenEnd(String value, int start) {
        int index = start;
        while (index < value.length() && isTokenChar(value.charAt(index))) {
            index++;
        }
        return index == start ? -1 : index;
    }

    private static boolean isTokenChar(char current) {
        if ((current >= 'a' && current <= 'z') || (current >= 'A' && current <= 'Z')
                || (current >= '0' && current <= '9')) {
            return true;
        }
        return "!#$%&'*+-.^_`|~".indexOf(current) >= 0;
    }

    private static int parseQuotedStringEnd(String value, int start) {
        int index = start + 1;
        while (index < value.length()) {
            char current = value.charAt(index);
            if (current == '\\') {
                index++;
                if (index >= value.length() || !isQuotedStringChar(value.charAt(index))) {
                    return -1;
                }
                index++;
            } else if (current == '"') {
                return index + 1;
            } else if (isQuotedStringChar(current)) {
                index++;
            } else {
                return -1;
            }
        }
        return -1;
    }

    private static boolean isQuotedStringChar(char current) {
        return current == '\t' || current == ' '
                || (current >= 0x21 && current <= 0x7E)
                || (current >= 0x80 && current <= 0xFF);
    }

    private static int skipOws(String value, int start) {
        int index = start;
        while (index < value.length()
                && (value.charAt(index) == ' ' || value.charAt(index) == '\t')) {
            index++;
        }
        return index;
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
                if (rawQ != null) {
                    return null;
                }
                rawQ = parameter.getValue();
            }
        }
        if (rawQ == null) {
            return 1.0;
        }
        String value = unquote(rawQ).trim();
        if (!QVALUE_PATTERN.matcher(value).matches()) {
            return null;
        }
        return Double.parseDouble(value);
    }

    /**
     * A range with media parameters other than q (for example
     * application/json;profile=exp) cannot match the plain application/json
     * representation produced by this API, so it must not override the quality
     * of a plain application/json range (including an exact q=0).
     */
    private static boolean matchesPlainJsonRepresentation(MediaType mediaType) {
        for (String parameterName : mediaType.getParameters().keySet()) {
            if (!"q".equalsIgnoreCase(parameterName)) {
                return false;
            }
        }
        return true;
    }

    private static String unquote(String value) {
        if (value.length() >= 2 && value.startsWith("\"") && value.endsWith("\"")) {
            String inner = value.substring(1, value.length() - 1);
            if (inner.indexOf('\\') == -1) {
                return inner;
            }
            StringBuilder builder = new StringBuilder(inner.length());
            for (int index = 0; index < inner.length(); index++) {
                char current = inner.charAt(index);
                if (current == '\\' && index + 1 < inner.length()) {
                    index++;
                    current = inner.charAt(index);
                }
                builder.append(current);
            }
            return builder.toString();
        }
        return value;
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

    private static boolean contentTypeAllowed(HttpServletRequest request, PathContainer path) {
        boolean hasBody = request.getContentLengthLong() > 0
                || (request.getHeader(HttpHeaders.TRANSFER_ENCODING) != null
                        && !request.getHeader(HttpHeaders.TRANSFER_ENCODING).isBlank());
        String contentType = request.getHeader(HttpHeaders.CONTENT_TYPE);
        boolean contentTypePresent = contentType != null && !contentType.isBlank();
        boolean jsonBodyEndpoint = isRouteMatch(path, request.getMethod(), JSON_BODY_ROUTES);
        if (hasBody || (jsonBodyEndpoint && contentTypePresent)) {
            return contentTypePresent && isJsonContentType(contentType);
        }
        return true;
    }

    private static boolean isRouteMatch(PathContainer path, String method, List<Route> routes) {
        if (method == null) {
            return false;
        }
        for (Route route : routes) {
            if (route.method().equalsIgnoreCase(method) && route.pattern().matches(path)) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasNonEmptyRawBody(HttpServletRequest request) throws IOException {
        long contentLength = request.getContentLengthLong();
        if (contentLength > 0) {
            return true;
        }
        if (contentLength == 0) {
            return false;
        }
        return request.getInputStream().read() != -1;
    }

    private static Route route(String method, String pattern) {
        return new Route(method, PATH_PATTERN_PARSER.parse(pattern));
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

    private record Route(String method, PathPattern pattern) {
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

    private static final class EmptyBodyRequestWrapper extends HttpServletRequestWrapper {

        private EmptyBodyRequestWrapper(HttpServletRequest request) {
            super(request);
        }

        @Override
        public ServletInputStream getInputStream() {
            return new EmptyServletInputStream();
        }

        @Override
        public BufferedReader getReader() {
            return new BufferedReader(new StringReader(""));
        }

        @Override
        public int getContentLength() {
            return 0;
        }

        @Override
        public long getContentLengthLong() {
            return 0L;
        }

        @Override
        public String getContentType() {
            return null;
        }

        @Override
        public String getHeader(String name) {
            if (HttpHeaders.CONTENT_LENGTH.equalsIgnoreCase(name)) {
                return "0";
            }
            if (HttpHeaders.TRANSFER_ENCODING.equalsIgnoreCase(name)
                    || HttpHeaders.CONTENT_TYPE.equalsIgnoreCase(name)) {
                return null;
            }
            return super.getHeader(name);
        }

        @Override
        public Enumeration<String> getHeaders(String name) {
            if (HttpHeaders.CONTENT_LENGTH.equalsIgnoreCase(name)) {
                return Collections.enumeration(List.of("0"));
            }
            if (HttpHeaders.TRANSFER_ENCODING.equalsIgnoreCase(name)
                    || HttpHeaders.CONTENT_TYPE.equalsIgnoreCase(name)) {
                return Collections.emptyEnumeration();
            }
            return super.getHeaders(name);
        }
    }

    private static final class EmptyServletInputStream extends ServletInputStream {

        private final ByteArrayInputStream delegate = new ByteArrayInputStream(new byte[0]);

        @Override
        public int read() {
            return delegate.read();
        }

        @Override
        public int read(byte[] bytes, int offset, int length) {
            return delegate.read(bytes, offset, length);
        }

        @Override
        public boolean isFinished() {
            return true;
        }

        @Override
        public boolean isReady() {
            return true;
        }

        @Override
        public void setReadListener(ReadListener readListener) {
            try {
                readListener.onAllDataRead();
            } catch (IOException exception) {
                readListener.onError(exception);
            }
        }
    }
}
