package com.equipops.testsupport;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;

import com.equipops.shared.security.JwtTokenService;
import com.equipops.shared.security.Role;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Shared HTTP plumbing for integration tests: request builders, JSON access,
 * bearer token minting and common response assertions. Subclasses own their
 * Spring wiring and set up domain state themselves.
 */
public abstract class HttpTestSupport {

    @LocalServerPort
    protected int port;

    protected final HttpClient httpClient = HttpClient.newHttpClient();
    protected final AtomicInteger keySequence = new AtomicInteger();

    @Autowired
    protected JwtTokenService jwtTokenService;

    @Autowired
    protected JsonMapper jsonMapper;

    protected String nextKey(String prefix) {
        return prefix + "-" + String.format("%04d", keySequence.incrementAndGet());
    }

    protected String token(long userId, String username, Role role, String workshop) {
        return jwtTokenService.issue(userId, username, role.code(), workshop).value();
    }

    protected HttpResponse<String> get(String path, String bearerToken) throws Exception {
        return get(path, bearerToken, Map.of());
    }

    protected HttpResponse<String> get(String path, String bearerToken, Map<String, String> headers)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri(path)).GET();
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        headers.forEach(builder::header);
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    protected HttpResponse<String> postJson(String path, String body, String bearerToken,
                                            String idempotencyKey) throws Exception {
        return postJson(path, body, bearerToken, idempotencyKey, Map.of());
    }

    protected HttpResponse<String> postJson(String path, String body, String bearerToken,
                                            String idempotencyKey, Map<String, String> headers)
            throws Exception {
        return sendJson("POST", path, body, bearerToken, idempotencyKey, headers);
    }

    protected HttpResponse<String> postJson(String path, String body, Map<String, String> headers,
                                            String bearerToken) throws Exception {
        return postJson(path, body, bearerToken, null, headers);
    }

    protected HttpResponse<String> postBytes(String path, byte[] body, String bearerToken,
                                             String idempotencyKey, Map<String, String> headers)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri(path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        applyHeaders(builder, bearerToken, idempotencyKey, headers);
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    protected HttpResponse<String> putJson(String path, String body, String bearerToken,
                                           String idempotencyKey, Map<String, String> headers)
            throws Exception {
        return sendJson("PUT", path, body, bearerToken, idempotencyKey, headers);
    }

    private HttpResponse<String> sendJson(String method, String path, String body, String bearerToken,
                                          String idempotencyKey, Map<String, String> headers)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri(path));
        if (body == null) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(body));
        }
        applyHeaders(builder, bearerToken, idempotencyKey, headers);
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    protected HttpResponse<String> postMultipart(String path, String bearerToken, String idempotencyKey)
            throws Exception {
        String boundary = "----EquipOpsBoundary";
        String body = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"a.jpg\"\r\n"
                + "Content-Type: image/jpeg\r\n\r\n"
                + "fake-image-bytes\r\n"
                + "--" + boundary + "--\r\n";
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri(path))
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        applyHeaders(builder, bearerToken, idempotencyKey, Map.of());
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    protected HttpResponse<String> postAlarm(String alarmKey, String body, Map<String, String> headers)
            throws Exception {
        return postAlarmBytes(alarmKey, body == null ? null : body.getBytes(StandardCharsets.UTF_8), headers);
    }

    protected HttpResponse<String> postAlarmBytes(String alarmKey, byte[] body, Map<String, String> headers)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri("/api/integrations/alarms"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        if (alarmKey != null && !headers.containsKey("X-Alarm-Key")) {
            builder.header("X-Alarm-Key", alarmKey);
        }
        headers.forEach(builder::header);
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    protected HttpResponse<String> sendRaw(String method, String path, String body,
                                           String contentType, String accept, Map<String, String> headers)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri(path));
        if (contentType != null) {
            builder.header("Content-Type", contentType);
        }
        if (accept != null) {
            builder.header("Accept", accept);
        }
        headers.forEach(builder::header);
        builder.method(method, body == null
                ? HttpRequest.BodyPublishers.noBody()
                : HttpRequest.BodyPublishers.ofString(body));
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    private static void applyHeaders(HttpRequest.Builder builder, String bearerToken,
                                     String idempotencyKey, Map<String, String> headers) {
        if (idempotencyKey != null) {
            builder.header("Idempotency-Key", idempotencyKey);
        }
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        headers.forEach(builder::header);
    }

    protected Map<String, Object> assertError(HttpResponse<String> response, int status, String code) {
        return assertError(response, status, code, null);
    }

    protected Map<String, Object> assertError(HttpResponse<String> response, int status, String code,
                                              String scenario) {
        String description = scenario == null ? "error response" : scenario;
        assertThat(response.statusCode()).as("%s: HTTP status", description).isEqualTo(status);
        Map<String, Object> body = json(response, description);
        assertErrorFieldEquals(response, body, "code", code, scenario);
        return body;
    }

    protected void assertErrorFieldPresent(HttpResponse<String> response, Map<String, Object> body,
                                           String field, String scenario) {
        boolean present = body.containsKey(field);
        assertThat(present)
                .as("%s: HTTP %d field '%s' must be present", description(scenario), response.statusCode(), field)
                .isTrue();
    }

    protected void assertErrorFieldType(HttpResponse<String> response, Map<String, Object> body,
                                        String field, Class<?> expectedType, String scenario) {
        assertErrorFieldPresent(response, body, field, scenario);
        Object value = body.get(field);
        boolean matches = expectedType.isInstance(value);
        String actualType = value == null ? "null" : value.getClass().getSimpleName();
        assertThat(matches)
                .as("%s: HTTP %d field '%s' must be %s but was %s", description(scenario),
                        response.statusCode(), field, expectedType.getSimpleName(), actualType)
                .isTrue();
    }

    protected void assertErrorFieldEquals(HttpResponse<String> response, Map<String, Object> body,
                                          String field, Object expected, String scenario) {
        assertErrorFieldType(response, body, field, expected.getClass(), scenario);
        boolean matches = expected.equals(body.get(field));
        assertThat(matches)
                .as("%s: HTTP %d field '%s' did not match the expected value", description(scenario),
                        response.statusCode(), field)
                .isTrue();
    }

    protected void assertErrorStringFieldNonBlank(HttpResponse<String> response, Map<String, Object> body,
                                                  String field, String scenario) {
        assertErrorFieldType(response, body, field, String.class, scenario);
        boolean nonBlank = !((String) body.get(field)).isBlank();
        assertThat(nonBlank)
                .as("%s: HTTP %d field '%s' must not be blank", description(scenario),
                        response.statusCode(), field)
                .isTrue();
    }

    protected void assertSafeTraceEnvelope(HttpResponse<String> response, Map<String, Object> body) {
        assertSafeTraceEnvelope(response, body, null);
    }

    protected void assertSafeTraceEnvelope(HttpResponse<String> response, Map<String, Object> body,
                                           String scenario) {
        var traceHeader = response.headers().firstValue("X-Trace-Id");
        boolean headerPresent = traceHeader.isPresent();
        assertThat(headerPresent)
                .as("%s: HTTP %d response header 'X-Trace-Id' must be present", description(scenario),
                        response.statusCode())
                .isTrue();
        String traceId = traceHeader.get();
        boolean validFormat = traceId.matches("[A-Za-z0-9_-]{8,64}");
        assertThat(validFormat)
                .as("%s: HTTP %d response header 'X-Trace-Id' has an invalid format", description(scenario),
                        response.statusCode())
                .isTrue();
        assertErrorFieldEquals(response, body, "trace_id", traceId, scenario);
        assertErrorFieldType(response, body, "details", Map.class, scenario);
        assertErrorStringFieldNonBlank(response, body, "message", scenario);
    }

    private static String description(String scenario) {
        return scenario == null ? "error response" : scenario;
    }

    protected List<HttpResponse<String>> runConcurrently(int count,
            IntFunction<Callable<HttpResponse<String>>> taskFactory) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(count);
        try {
            CountDownLatch ready = new CountDownLatch(count);
            CountDownLatch start = new CountDownLatch(1);
            List<Future<HttpResponse<String>>> futures = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                Callable<HttpResponse<String>> action = taskFactory.apply(i);
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await(5, TimeUnit.SECONDS);
                    return action.call();
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<HttpResponse<String>> responses = new ArrayList<>();
            for (Future<HttpResponse<String>> future : futures) {
                responses.add(future.get(30, TimeUnit.SECONDS));
            }
            return responses;
        } finally {
            pool.shutdownNow();
        }
    }

    protected Map<String, Object> json(HttpResponse<String> response) {
        return json(response, null);
    }

    @SuppressWarnings("unchecked")
    protected Map<String, Object> json(HttpResponse<String> response, String scenario) {
        try {
            return jsonMapper.readValue(response.body(), Map.class);
        } catch (RuntimeException exception) {
            String description = scenario == null ? "JSON response" : scenario + ": JSON response";
            String location = parseLocation(exception);
            String causeType = exception.getClass().getName();
            String reason = causeType + (location.isEmpty() ? "" : " at " + location);
            RuntimeException sanitizedCause = new RuntimeException("Sanitized JSON parse failure: " + reason);
            sanitizedCause.setStackTrace(exception.getStackTrace());
            throw new AssertionError(description + ": HTTP " + response.statusCode()
                    + " response JSON could not be parsed (" + reason + ")", sanitizedCause);
        }
    }

    private static String parseLocation(Throwable exception) {
        Throwable current = exception;
        while (current != null) {
            if (current instanceof JacksonException jackson) {
                var location = jackson.getLocation();
                if (location != null && location.getLineNr() > 0) {
                    return "line " + location.getLineNr() + ", column " + location.getColumnNr();
                }
            }
            current = current.getCause() == current ? null : current.getCause();
        }
        return "";
    }

    @SuppressWarnings("unchecked")
    protected Map<String, Object> map(Object value) {
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    protected List<Map<String, Object>> mapList(Object value) {
        return (List<Map<String, Object>>) value;
    }

    protected static Map<String, String> headers(String... pairs) {
        Map<String, String> result = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            result.put(pairs[i], pairs[i + 1]);
        }
        return result;
    }

    protected static long longValue(Map<String, Object> map, String key) {
        return JsonAssertions.longValue(map, key);
    }

    protected static int intValue(Map<String, Object> map, String key) {
        return JsonAssertions.intValue(map, key);
    }

    protected static String stringValue(Map<String, Object> map, String key) {
        assertThat(map).as("JSON object must contain field '%s'", key).containsKey(key);
        Object value = map.get(key);
        assertThat(value).as("field %s must be a String", key).isInstanceOf(String.class);
        return (String) value;
    }
}
