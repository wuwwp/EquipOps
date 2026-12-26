package com.equipops.testsupport;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;

import com.equipops.identity.UserAccount;
import com.equipops.shared.security.InMemorySessionRepository;
import com.equipops.shared.security.Role;
import com.equipops.shared.security.SessionIdGenerator;
import com.equipops.shared.security.SessionRepository;
import com.equipops.shared.security.SessionRepository.SessionCreation;
import com.equipops.shared.security.SessionSecuritySettings;
import com.equipops.shared.security.SessionService;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Shared HTTP plumbing for integration tests: request builders, JSON access,
 * server-side session minting and common response assertions. Subclasses own
 * their Spring wiring and set up domain state themselves.
 */
public abstract class HttpTestSupport {

    protected static final String TEST_COOKIE_NAME = "equipops_session";
    protected static final String TEST_CSRF_COOKIE_NAME = "XSRF-TOKEN";
    protected static final String TEST_CSRF_HEADER_NAME = "X-XSRF-TOKEN";
    protected static final String TEST_ACTOR_HEADER_NAME = "X-EquipOps-Actor-Id";

    @LocalServerPort
    protected int port;

    protected final HttpClient httpClient = HttpClient.newHttpClient();
    protected final AtomicInteger keySequence = new AtomicInteger();

    @Autowired
    protected JsonMapper jsonMapper;

    @Autowired
    protected SessionRepository sessionRepository;

    @Autowired
    protected SessionService sessionService;

    private final Map<String, Long> actorIdsBySession = new ConcurrentHashMap<>();

    protected String nextKey(String prefix) {
        return prefix + "-" + String.format("%04d", keySequence.incrementAndGet());
    }

    protected String token(long userId, String username, Role role, String workshop) {
        return token(userId, username, role, workshop, true);
    }

    protected String tokenWithIdleTimeout(long userId, String username, Role role, String workshop,
                                          java.time.Duration idleTimeout) {
        return createSessionToken(userId, username, role, workshop, true, idleTimeout);
    }

    protected String disabledToken(long userId, String username, Role role, String workshop) {
        return token(userId, username, role, workshop, false);
    }

    private String token(long userId, String username, Role role, String workshop, boolean enabled) {
        return createSessionToken(userId, username, role, workshop, enabled,
                java.time.Duration.ofSeconds(43200));
    }

    private String createSessionToken(long userId, String username, Role role, String workshop,
                                      boolean enabled, java.time.Duration idleTimeout) {
        String raw = SessionIdGenerator.generate();
        String hash = SessionIdGenerator.hash(raw);
        Instant now = sessionService.now();
        UserAccount account = new UserAccount(userId, username, "unused-test-hash", username,
                role, workshop, enabled, 0, null);
        sessionRepository.create(new SessionCreation(hash, userId, now,
                now.plus(idleTimeout), now.plusSeconds(172800)));
        if (sessionRepository instanceof InMemorySessionRepository inMemory) {
            inMemory.saveSnapshot(hash, account);
        }
        actorIdsBySession.put(raw, userId);
        return raw;
    }

    protected HttpResponse<String> get(String path, String sessionId) throws Exception {
        return get(path, sessionId, Map.of());
    }

    protected HttpResponse<String> get(String path, String sessionId, Map<String, String> headers)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri(path)).GET();
        applyHeaders(builder, "GET", path, sessionId, null, headers);
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    protected HttpResponse<String> postJson(String path, String body, String sessionId,
                                            String idempotencyKey) throws Exception {
        return postJson(path, body, sessionId, idempotencyKey, Map.of());
    }

    protected HttpResponse<String> postJson(String path, String body, String sessionId,
                                            String idempotencyKey, Map<String, String> headers)
            throws Exception {
        return sendJson("POST", path, body, sessionId, idempotencyKey, headers);
    }

    protected HttpResponse<String> postJson(String path, String body, Map<String, String> headers,
                                            String sessionId) throws Exception {
        return postJson(path, body, sessionId, null, headers);
    }

    protected HttpResponse<String> postBytes(String path, byte[] body, String sessionId,
                                             String idempotencyKey, Map<String, String> headers)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri(path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        applyHeaders(builder, "POST", path, sessionId, idempotencyKey, headers);
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    protected HttpResponse<String> putJson(String path, String body, String sessionId,
                                           String idempotencyKey, Map<String, String> headers)
            throws Exception {
        return sendJson("PUT", path, body, sessionId, idempotencyKey, headers);
    }

    private HttpResponse<String> sendJson(String method, String path, String body, String sessionId,
                                          String idempotencyKey, Map<String, String> headers)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri(path));
        if (body == null) {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            builder.header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(body));
        }
        applyHeaders(builder, method, path, sessionId, idempotencyKey, headers);
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    protected HttpResponse<String> postMultipart(String path, String sessionId, String idempotencyKey)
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
        applyHeaders(builder, "POST", path, sessionId, idempotencyKey, Map.of());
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

    protected Map<String, String> authHeaders(Map<String, String> base, String sessionId) {
        Map<String, String> merged = new LinkedHashMap<>(base);
        if (sessionId == null) {
            return merged;
        }
        String csrf = "csrf-test-" + java.util.UUID.randomUUID();
        merged.put("Cookie", TEST_COOKIE_NAME + "=" + sessionId + "; "
                + TEST_CSRF_COOKIE_NAME + "=" + csrf);
        merged.put(TEST_CSRF_HEADER_NAME, csrf);
        Long actorId = actorIdsBySession.get(sessionId);
        if (actorId != null) {
            merged.put(TEST_ACTOR_HEADER_NAME, Long.toString(actorId));
        }
        return merged;
    }

    /** Logs in through the real endpoint and returns the raw session cookie value. */
    protected HttpResponse<String> loginForCookie(String username, String password, String... extraHeaders)
            throws Exception {
        String csrf = "csrf-login-" + java.util.UUID.randomUUID();
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Cookie", TEST_CSRF_COOKIE_NAME + "=" + csrf);
        headers.put(TEST_CSRF_HEADER_NAME, csrf);
        if (extraHeaders.length > 0) {
            for (int i = 0; i < extraHeaders.length; i += 2) {
                headers.put(extraHeaders[i], extraHeaders[i + 1]);
            }
        }
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri("/api/auth/login"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}"));
        headers.forEach(builder::header);
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    protected static String sessionCookieFrom(HttpResponse<String> loginResponse) {
        return cookieValue(loginResponse, TEST_COOKIE_NAME);
    }

    protected static String cookieValue(HttpResponse<String> response, String cookieName) {
        for (String setCookie : response.headers().allValues("Set-Cookie")) {
            String first = setCookie.split(";", 2)[0];
            int equals = first.indexOf('=');
            if (equals > 0 && first.substring(0, equals).trim().equals(cookieName)) {
                return first.substring(equals + 1).trim();
            }
        }
        return null;
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    protected void applyHeaders(HttpRequest.Builder builder, String method, String path,
                              String sessionId, String idempotencyKey, Map<String, String> headers) {
        if (idempotencyKey != null && !headers.containsKey("Idempotency-Key")) {
            builder.header("Idempotency-Key", idempotencyKey);
        }
        String lowerMethod = method == null ? "" : method.toUpperCase();
        boolean stateChanging = lowerMethod.equals("POST") || lowerMethod.equals("PUT")
                || lowerMethod.equals("PATCH") || lowerMethod.equals("DELETE");
        boolean machineAlarm = path.equals("/api/integrations/alarms")
                || path.equals("/api/integrations/alarms/recovery");
        boolean authPath = path.equals("/api/auth/login") || path.equals("/api/auth/logout");

        String csrf = headers.get(TEST_CSRF_HEADER_NAME);
        if (csrf == null) {
            csrf = headers.get("X-CSRF-TOKEN");
        }
        boolean hasExplicitCookie = headers.containsKey("Cookie");
        List<String> cookieParts = new ArrayList<>();
        if (hasExplicitCookie) {
            cookieParts.add(headers.get("Cookie"));
        }
        if (sessionId != null && !containsCookie(headers.get("Cookie"), TEST_COOKIE_NAME)) {
            cookieParts.add(TEST_COOKIE_NAME + "=" + sessionId);
        }
        if (stateChanging && !machineAlarm) {
            if (csrf == null) {
                csrf = "csrf-test-" + java.util.UUID.randomUUID();
            }
            if (!containsCookie(headers.get("Cookie"), TEST_CSRF_COOKIE_NAME)) {
                cookieParts.add(TEST_CSRF_COOKIE_NAME + "=" + csrf);
            }
            if (!headers.containsKey(TEST_CSRF_HEADER_NAME) && !headers.containsKey("X-CSRF-TOKEN")
                    && !"omit-csrf".equals(headers.get("X-Test-Precondition"))) {
                builder.header(TEST_CSRF_HEADER_NAME, csrf);
            }
        }
        if (!cookieParts.isEmpty()) {
            builder.header("Cookie", String.join("; ", cookieParts));
        }
        if (sessionId != null && !authPath && stateChanging && !machineAlarm
                && !headers.containsKey(TEST_ACTOR_HEADER_NAME)
                && !headers.containsKey("X-Test-Omit-Actor")) {
            Long actorId = actorIdsBySession.get(sessionId);
            if (actorId != null) {
                builder.header(TEST_ACTOR_HEADER_NAME, Long.toString(actorId));
            }
        }
        boolean skipCookieHeader = headers.containsKey("Cookie");
        boolean skipCsrf = headers.containsKey(TEST_CSRF_HEADER_NAME)
                || headers.containsKey("X-CSRF-TOKEN")
                || headers.containsKey("X-Test-Omit-Csrf")
                || "omit-csrf".equals(headers.get("X-Test-Precondition"));
        headers.forEach((name, value) -> {
            if ("Cookie".equals(name) || "X-CSRF-TOKEN".equals(name) || "X-Test-Precondition".equals(name)
                    || "X-Test-Omit-Actor".equals(name) || "X-Test-Omit-Csrf".equals(name)) {
                return;
            }
            builder.header(name, value);
        });
    }

    private static boolean containsCookie(String cookieHeader, String name) {
        if (cookieHeader == null) {
            return false;
        }
        for (String part : cookieHeader.split(";")) {
            String trimmed = part.trim();
            if (trimmed.startsWith(name + "=")) {
                return true;
            }
        }
        return false;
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
