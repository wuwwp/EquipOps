package com.equipops.identity.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.equipops.shared.audit.AuditEntry;
import com.equipops.shared.security.Role;
import com.equipops.shared.security.SessionIdGenerator;
import com.equipops.shared.security.SessionRepository;
import com.equipops.testsupport.HttpTestSupport;
import com.equipops.testsupport.InMemoryUserRepository;
import com.equipops.testsupport.JsonAssertions;
import com.equipops.testsupport.MutableClock;
import com.equipops.testsupport.NoOpTransactionManager;
import com.equipops.testsupport.RecordingAuditRecorder;
import com.equipops.testsupport.TestTransactionRunner;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                        + "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration,"
                        + "com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration"
        })
@Import({AuthHttpIntegrationTest.TestConfig.class, AuthHttpIntegrationTest.SupervisorOnlyController.class})
class AuthHttpIntegrationTest extends HttpTestSupport {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");
    private static final String PASSWORD = "DemoPass123";
    private static final String WRONG_PASSWORD = "WrongPass123";

    @Autowired
    private MutableClock clock;

    @Autowired
    private InMemoryUserRepository users;

    @Autowired
private RecordingAuditRecorder audits;

    @Autowired
    private SessionRepository sessionRepository;

    @MockitoBean
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void resetClockAndAudits() {
        clock.setInstant(T0);
        audits.clear();
    }

    @Test
    void loginSuccessSetsCookiesReturnsOnlyUserAndMeWorks() throws Exception {
        long userId = users.addUser("http_ok", "演示维修工", PASSWORD, Role.TECHNICIAN, "workshop_1", true);
        HttpResponse<String> login = postLogin(credentials("http_ok", PASSWORD), Map.of());
        assertThat(login.statusCode()).isEqualTo(200);
        assertThat(login.headers().firstValue("Cache-Control")).contains("no-store");
        assertThat(login.headers().firstValue("Content-Security-Policy")).contains("default-src 'self'");
        assertThat(login.headers().firstValue("X-Content-Type-Options")).contains("nosniff");
        assertThat(login.headers().firstValue("X-Frame-Options")).contains("DENY");
        assertThat(login.headers().firstValue("Referrer-Policy")).isPresent();

        Map<String, Object> body = json(login);
        assertThat(body.keySet()).containsExactlyInAnyOrder("user");
        Map<String, Object> user = map(body.get("user"));
        assertThat(user.keySet()).containsExactlyInAnyOrder("id", "username", "display_name", "role", "workshop");
        assertThat(longValue(user, "id")).isEqualTo(userId);
        JsonAssertions.assertFields(user, "username", "http_ok", "display_name", "演示维修工",
                "role", "technician", "workshop", "workshop_1");

        String session = sessionCookieFrom(login);
        assertThat(session).matches("^[A-Za-z0-9_-]{43}$");
        String setCookie = login.headers().allValues("Set-Cookie").stream()
                .filter(value -> value.startsWith(TEST_COOKIE_NAME + "=")).findFirst().orElseThrow();
        assertThat(setCookie).contains("HttpOnly", "SameSite=Lax", "Path=/");
        assertThat(setCookie).doesNotContain("Max-Age", "Domain", "Secure");
        assertThat(cookieValue(login, TEST_CSRF_COOKIE_NAME)).isNotBlank();
        assertThat(login.headers().allValues("Set-Cookie").stream()
                .filter(value -> value.startsWith(TEST_CSRF_COOKIE_NAME + "=")).findFirst().orElseThrow())
                .doesNotContain("HttpOnly").contains("SameSite=Lax", "Path=/");
        assertThat(jdbcTemplate).isNotNull();

        HttpResponse<String> me = get("/api/auth/me", session);
        assertThat(me.statusCode()).isEqualTo(200);
        Map<String, Object> meBody = json(me);
        assertThat(meBody.keySet()).containsExactlyInAnyOrder("id", "username", "display_name", "role", "workshop");
        JsonAssertions.assertFields(meBody, "username", "http_ok", "display_name", "演示维修工",
                "role", "technician", "workshop", "workshop_1");
    }

    @Test
    void loginFailureBoundaryLockAuditAndExpiryWorkThroughHttp() throws Exception {
        long userId = users.addUser("http_lock", "锁定用户", PASSWORD, Role.OPERATOR, "workshop_1", true);

        for (int attempt = 1; attempt <= 4; attempt++) {
            assertUnauthorizedEnvelope(postLogin(credentials("http_lock", WRONG_PASSWORD), Map.of()));
        }
        HttpResponse<String> fifth = postLogin(credentials("http_lock", WRONG_PASSWORD),
                Map.of("X-Trace-Id", "trace-lock-0001"));
        assertUnauthorizedEnvelope(fifth);
        assertThat(fifth.headers().firstValue("X-Trace-Id")).contains("trace-lock-0001");
        assertThat(json(fifth).get("trace_id")).isEqualTo("trace-lock-0001");
        assertAccountState(userId, 5, T0.plusSeconds(900));
        AuditEntry fifthAudit = audits.entries().get(4);
        assertThat(fifthAudit).extracting(AuditEntry::action, AuditEntry::objectType,
                        AuditEntry::objectId, AuditEntry::traceId)
                .containsExactly("auth.login_failed", "user", userId, "trace-lock-0001");
        assertThat(fifthAudit.after())
                .containsEntry("failed_login_count", 5)
                .containsEntry("locked_until", "2026-12-17T01:15:00Z");
        HttpResponse<String> sixth = postLogin(credentials("http_lock", PASSWORD), Map.of());
        assertThat(sixth.statusCode()).isEqualTo(429);
        assertThat(sixth.headers().firstValue("Retry-After")).contains("900");
        Map<String, Object> sixthBody = json(sixth);
        assertThat(sixthBody.get("code")).isEqualTo("AUTH_ACCOUNT_LOCKED");
        assertSafeTraceEnvelope(sixth, sixthBody);
        assertThat(audits.entries().get(5).after()).containsEntry("reason", "account_locked");

        clock.advance(Duration.ofMinutes(15));
        HttpResponse<String> afterExpiry = postLogin(credentials("http_lock", PASSWORD), Map.of());
        assertThat(afterExpiry.statusCode()).isEqualTo(200);
        assertAccountState(userId, 0, null);
        assertThat(users.lastLoginAt(userId)).contains(T0.plusSeconds(900));
    }

    @Test
    void rateLimitReturns429WithRetryAfterAndNoAuditAfterTenAttempts() throws Exception {
        users.addUser("http_rate", "限流用户", PASSWORD, Role.STOREKEEPER, null, true);
        String wrongBody = credentials("http_rate", WRONG_PASSWORD);
        for (int attempt = 1; attempt <= 5; attempt++) {
            assertUnauthorizedEnvelope(postLogin(wrongBody, Map.of()));
        }
        for (int attempt = 6; attempt <= 10; attempt++) {
            HttpResponse<String> locked = postLogin(wrongBody, Map.of());
            assertThat(locked.statusCode()).isEqualTo(429);
            assertThat(json(locked).get("code")).isEqualTo("AUTH_ACCOUNT_LOCKED");
        }
        int auditsBeforeRateLimit = audits.entries().size();
        HttpResponse<String> rateLimited = postLogin(credentials("http_rate", PASSWORD), Map.of());
        assertThat(rateLimited.statusCode()).isEqualTo(429);
        assertThat(rateLimited.headers().firstValue("Retry-After")).contains("60");
        Map<String, Object> rateLimitedBody = json(rateLimited);
        assertThat(rateLimitedBody.get("code")).isEqualTo("AUTH_RATE_LIMITED");
        assertSafeTraceEnvelope(rateLimited, rateLimitedBody);
        assertThat(audits.entries()).hasSize(auditsBeforeRateLimit);

        clock.advance(Duration.ofMinutes(1));
        HttpResponse<String> afterWindow = postLogin(credentials("http_rate", PASSWORD), Map.of());
        assertThat(afterWindow.statusCode()).isEqualTo(429);
        assertThat(afterWindow.headers().firstValue("Retry-After")).contains("840");
        assertThat(json(afterWindow).get("code")).isEqualTo("AUTH_ACCOUNT_LOCKED");
    }

    @Test
    void invalidLoginRequestsReturn400ValidationErrorEnvelope() throws Exception {
        record InvalidLoginCase(String scenario, String body) {
        }
        List<InvalidLoginCase> invalidCases = List.of(
                new InvalidLoginCase("username violates pattern", credentials("BadUser", PASSWORD)),
                new InvalidLoginCase("password too short", credentials("http_ok", "short")),
                new InvalidLoginCase("unknown json field",
                        "{\"username\":\"http_ok\",\"password\":\"" + PASSWORD + "\",\"extra\":true}"),
                new InvalidLoginCase("missing password field", "{\"username\":\"http_ok\"}"),
                new InvalidLoginCase("malformed json", "{"));
        for (InvalidLoginCase invalidCase : invalidCases) {
            HttpResponse<String> response = postLogin(invalidCase.body(), Map.of());
            assertErrorEnvelope(response, 400, "VALIDATION_ERROR", invalidCase.scenario());
        }
        assertThat(users.findByUsernameForUpdate("http_ok")).isEmpty();
    }

    @Test
    void errorEnvelopeMissingFieldsKeepScenarioAndHideMarkers() {
        String marker = "REVIEW_MARKER";
        String traceId = "trace-12345678";
        assertEnvelopeFailure("missing message field", mockResponse(400,
                "{\"code\":\"VALIDATION_ERROR\",\"details\":{},\"trace_id\":\"" + traceId
                        + "\",\"token\":\"" + marker + "\"}", traceId), marker);
        assertEnvelopeFailure("missing details field", mockResponse(400,
                "{\"code\":\"VALIDATION_ERROR\",\"message\":\"" + marker + "\",\"trace_id\":\"" + traceId + "\"}",
                traceId), marker);
        assertEnvelopeFailure("missing trace_id field", mockResponse(400,
                "{\"code\":\"VALIDATION_ERROR\",\"message\":\"" + marker + "\",\"details\":{}}",
                traceId), marker);
    }

    @Test
    void errorEnvelopeWrongTypesKeepScenarioAndHideMarkers() {
        String marker = "REVIEW_MARKER";
        String traceId = "trace-12345678";
        assertEnvelopeFailure("message wrong type", mockResponse(400,
                "{\"code\":\"VALIDATION_ERROR\",\"message\":{\"token\":\"" + marker
                        + "\"},\"details\":{},\"trace_id\":\"" + traceId + "\"}", traceId), marker);
        assertEnvelopeFailure("details wrong type", mockResponse(400,
                "{\"code\":\"VALIDATION_ERROR\",\"message\":\"ok\",\"details\":\"" + marker
                        + "\",\"trace_id\":\"" + traceId + "\"}", traceId), marker);
        assertEnvelopeFailure("trace_id wrong type", mockResponse(400,
                "{\"code\":\"VALIDATION_ERROR\",\"message\":\"ok\",\"details\":{},\"trace_id\":{\"token\":\""
                        + marker + "\"}}", traceId), marker);
    }

    @Test
    void missingTraceHeaderKeepsScenarioAndHidesMarkers() {
        String marker = "REVIEW_MARKER";
        String traceId = "trace-12345678";
        assertEnvelopeFailure("missing trace header", mockResponse(400,
                "{\"code\":\"VALIDATION_ERROR\",\"message\":\"" + marker + "\",\"details\":{},\"trace_id\":\""
                        + traceId + "\"}", null), marker);
    }

    @Test
    void invalidTraceHeaderKeepsScenarioAndHidesMarkers() {
        String marker = "REVIEW_MARKER";
        String invalidHeader = marker + "!";
        assertEnvelopeFailure("invalid trace header", mockResponse(400,
                "{\"code\":\"VALIDATION_ERROR\",\"message\":\"ok\",\"details\":{},\"trace_id\":\""
                        + invalidHeader + "\"}", invalidHeader), marker);
    }

    @Test
    void malformedErrorResponseKeepsScenarioAndSanitizesCause() {
        String marker = "REVIEW_MARKER";
        assertEnvelopeFailure("malformed response json", mockResponse(400,
                "{\"token\":" + marker + "}", "trace-12345678"), marker);
    }

    private void assertEnvelopeFailure(String scenario, HttpResponse<String> response, String marker) {
        AssertionError failure = null;
        try {
            assertErrorEnvelope(response, 400, "VALIDATION_ERROR", scenario);
        } catch (AssertionError caught) {
            failure = caught;
        }
        assertThat(failure).as("%s: expected an AssertionError", scenario).isNotNull();
        assertThat(failure.getMessage()).contains(scenario).doesNotContain(marker);
        StringWriter output = new StringWriter();
        failure.printStackTrace(new PrintWriter(output));
        assertThat(output.toString()).contains(scenario).doesNotContain(marker);
    }

    @SuppressWarnings("unchecked")
    private static HttpResponse<String> mockResponse(int status, String body, String traceHeader) {
        HttpResponse<String> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(status);
        when(response.body()).thenReturn(body);
        Map<String, List<String>> headers = traceHeader == null
                ? Map.of() : Map.of("X-Trace-Id", List.of(traceHeader));
        when(response.headers()).thenReturn(HttpHeaders.of(headers, (name, value) -> true));
        return response;
    }

    @Test
    void missingMalformedExpiredAndDisabledSessionsReturn401AndMeIssuesCsrfCookie() throws Exception {
        long userId = users.addUser("http_token", "令牌用户", PASSWORD, Role.OPERATOR, "workshop_1", true);
        String valid = loginToken("http_token", PASSWORD);

        HttpResponse<String> noSession = get("/api/auth/me", null);
        assertUnauthorizedEnvelope(noSession);
        assertThat(noSession.headers().allValues("Set-Cookie").stream()
                .anyMatch(value -> value.startsWith(TEST_CSRF_COOKIE_NAME + "="))).isTrue();
        assertThat(noSession.headers().allValues("Set-Cookie").stream()
                .anyMatch(value -> value.startsWith(TEST_COOKIE_NAME + "="))).isFalse();
        assertUnauthorizedEnvelope(get("/api/auth/me", "not-a-session"));
        String tampered = valid.substring(0, valid.length() - 1) + (valid.endsWith("a") ? "b" : "a");
        assertUnauthorizedEnvelope(get("/api/auth/me", tampered));
        assertThat(get("/api/auth/me", valid).statusCode()).isEqualTo(200);

        String expiring = tokenWithIdleTimeout(
                userId, "http_token", Role.OPERATOR, "workshop_1", Duration.ofMinutes(30));
        clock.advance(Duration.ofMinutes(31));
        assertUnauthorizedEnvelope(get("/api/auth/me", expiring));
        assertUnauthorizedEnvelope(get("/api/auth/me", valid));

        String fresh = loginToken("http_token", PASSWORD);
        assertThat(get("/api/auth/me", fresh).statusCode()).isEqualTo(200);

        users.replaceAccount(userId, Role.OPERATOR, "workshop_1", false);
        assertUnauthorizedEnvelope(get("/api/auth/me", fresh));
    }

    @Test
    void roleMappingAndLiveDatabaseRoleWorksheetUpdatesApplyOnNextRequest() throws Exception {
        long operatorId = users.addUser("http_operator", "操作工", PASSWORD, Role.OPERATOR, "workshop_1", true);
        users.addUser("http_supervisor", "主管", PASSWORD, Role.SUPERVISOR, null, true);
        String operatorSession = loginToken("http_operator", PASSWORD);
        String supervisorSession = loginToken("http_supervisor", PASSWORD);
        assertErrorEnvelope(get("/test/supervisor-only", operatorSession), 403, "FORBIDDEN");
        assertThat(get("/test/supervisor-only", supervisorSession).statusCode()).isEqualTo(200);

        users.replaceAccount(operatorId, Role.SUPERVISOR, "workshop_1", true);
        assertThat(get("/test/supervisor-only", operatorSession).statusCode()).isEqualTo(200);
        assertThat(json(get("/api/auth/me", operatorSession)))
                .containsEntry("role", "supervisor");
        users.replaceAccount(operatorId, Role.OPERATOR, "workshop_2", true);
        assertErrorEnvelope(get("/test/supervisor-only", operatorSession), 403, "FORBIDDEN");
        Map<String, Object> me = json(get("/api/auth/me", operatorSession));
        JsonAssertions.assertFields(me, "role", "operator", "workshop", "workshop_2");
    }

    @Test
    void logoutRevokesSessionAndRequiresCsrf() throws Exception {
        long userId = users.addUser("http_logout", "退出用户", PASSWORD, Role.OPERATOR, "workshop_1", true);
        String session = loginToken("http_logout", PASSWORD);

        HttpResponse<String> missingCsrf = postJson("/api/auth/logout", null, session, null,
                Map.of("X-Test-Precondition", "omit-csrf"));
        Map<String, Object> denied = assertErrorEnvelope(missingCsrf, 403, "FORBIDDEN");
        assertThat(map(denied.get("details"))).containsEntry("reason", "CSRF_INVALID");
        assertThat(get("/api/auth/me", session).statusCode()).isEqualTo(200);

        HttpResponse<String> logout = postJson("/api/auth/logout", null, session, null, Map.of());
        assertThat(logout.statusCode()).isEqualTo(204);
        assertThat(logout.headers().allValues("Set-Cookie").stream()
                .anyMatch(value -> value.startsWith(TEST_COOKIE_NAME + "=;"))).isTrue();
        assertThat(logout.headers().allValues("Set-Cookie").stream()
                .anyMatch(value -> value.startsWith(TEST_CSRF_COOKIE_NAME + "=;"))).isTrue();
        assertUnauthorizedEnvelope(get("/api/auth/me", session));

        // logout with no/expired session still 204
        HttpResponse<String> anonymousLogout = postJson("/api/auth/logout", null, null, null, Map.of());
        assertThat(anonymousLogout.statusCode()).isEqualTo(204);
        assertThat(userId).isPositive();
    }

    @Test
    void csrfHeaderIsRequiredForLoginAndAuthenticatedWrites() throws Exception {
        users.addUser("http_csrf", "CSRF用户", PASSWORD, Role.OPERATOR, "workshop_1", true);
        HttpResponse<String> loginWithoutCsrf = sendRaw("POST", "/api/auth/login",
                credentials("http_csrf", PASSWORD), "application/json", "application/json", Map.of());
        Map<String, Object> loginDenied = assertErrorEnvelope(loginWithoutCsrf, 403, "FORBIDDEN");
        assertThat(map(loginDenied.get("details"))).containsEntry("reason", "CSRF_INVALID");

        String session = loginToken("http_csrf", PASSWORD);
        HttpResponse<String> actorWriteNoCsrf = postJson("/api/work-orders", "{}", session, nextKey("csrf"),
                Map.of("X-EquipOps-Actor-Id", "1", "X-Test-Precondition", "omit-csrf"));
        Map<String, Object> writeDenied = assertErrorEnvelope(actorWriteNoCsrf, 403, "FORBIDDEN");
        assertThat(map(writeDenied.get("details"))).containsEntry("reason", "CSRF_INVALID");
    }

    @Test
    void businessWriteRequiresValidMatchingActorHeaderBeforeIdempotencyClaim() throws Exception {
        long userId = users.addUser("http_actor", "演示维修工", PASSWORD, Role.TECHNICIAN, "workshop_1", true);
        HttpResponse<String> login = loginForCookie("http_actor", PASSWORD);
        String session = sessionCookieFrom(login);
        clearInvocations(jdbcTemplate);

        HttpResponse<String> missing = postJson("/api/work-orders/1/accept", null, session,
                nextKey("actor-missing"), Map.of("X-Test-Omit-Actor", "true"));
        assertError(missing, 400, "VALIDATION_ERROR");

        HttpResponse<String> invalid = postJson("/api/work-orders/1/accept", null, session,
                nextKey("actor-invalid"), Map.of("X-EquipOps-Actor-Id", "0"));
        assertError(invalid, 400, "VALIDATION_ERROR");

        HttpResponse<String> mismatch = postJson("/api/work-orders/1/accept", null, session,
                nextKey("actor-mismatch"), Map.of("X-EquipOps-Actor-Id", Long.toString(userId + 1)));
        Map<String, Object> mismatchBody = assertError(mismatch, 403, "FORBIDDEN");
        assertThat(map(mismatchBody.get("details"))).containsEntry("reason", "ACTOR_MISMATCH");
        assertThat(mismatch.headers().allValues("Idempotent-Replay")).isEmpty();
        verifyNoInteractions(jdbcTemplate);
    }

    @Test
    void csrfQueryParameterCannotReplaceRequestHeader() throws Exception {
        long userId = users.addUser("http_csrf_param", "演示维修工", PASSWORD,
                Role.TECHNICIAN, "workshop_1", true);
        HttpResponse<String> login = loginForCookie("http_csrf_param", PASSWORD);
        String session = sessionCookieFrom(login);
        String csrf = cookieValue(login, TEST_CSRF_COOKIE_NAME);

        HttpResponse<String> response = sendRaw("POST",
                "/api/work-orders/1/accept?_csrf=" + csrf, null, null, null,
                headers("Cookie", TEST_COOKIE_NAME + "=" + session + "; "
                                + TEST_CSRF_COOKIE_NAME + "=" + csrf,
                        "X-EquipOps-Actor-Id", Long.toString(userId)));
        Map<String, Object> body = assertError(response, 403, "FORBIDDEN");
        assertThat(map(body.get("details"))).containsEntry("reason", "CSRF_INVALID");
    }

    @Test
    void passiveRequestDoesNotRenewSessionActivity() throws Exception {
        users.addUser("http_passive", "演示操作工", PASSWORD, Role.OPERATOR, "workshop_1", true);
        HttpResponse<String> login = loginForCookie("http_passive", PASSWORD);
        String session = sessionCookieFrom(login);
        String hash = SessionIdGenerator.hash(session);
        var before = sessionRepository.findByHash(hash).orElseThrow();

        clock.advance(Duration.ofSeconds(300));
        HttpResponse<String> passiveMe = get("/api/auth/me", session,
                Map.of("X-EquipOps-Passive", "1"));
        assertThat(passiveMe.statusCode()).isEqualTo(200);
        var afterPassive = sessionRepository.findByHash(hash).orElseThrow();
        assertThat(afterPassive.lastSeenAt()).isEqualTo(before.lastSeenAt());
        assertThat(afterPassive.idleExpiresAt()).isEqualTo(before.idleExpiresAt());

        HttpResponse<String> activeMe = get("/api/auth/me", session);
        assertThat(activeMe.statusCode()).isEqualTo(200);
        var afterActive = sessionRepository.findByHash(hash).orElseThrow();
        assertThat(afterActive.lastSeenAt()).isEqualTo(T0.plusSeconds(300));
        assertThat(afterActive.idleExpiresAt()).isEqualTo(T0.plusSeconds(2100));
    }

    @Test
    void loginRotatesCsrfAndRevokesOldSession() throws Exception {
        long userId = users.addUser("http_rotate", "轮换用户", PASSWORD, Role.OPERATOR, "workshop_1", true);
        String oldSession = token(userId, "http_rotate", Role.OPERATOR, "workshop_1");
        String oldCsrf = "csrf-old-value";
        HttpRequest.Builder builder = HttpRequest.newBuilder(uriFor("/api/auth/login"))
                .header("Content-Type", "application/json")
                .header("Cookie", TEST_COOKIE_NAME + "=" + oldSession + "; "
                        + TEST_CSRF_COOKIE_NAME + "=" + oldCsrf)
                .header(TEST_CSRF_HEADER_NAME, oldCsrf)
                .POST(HttpRequest.BodyPublishers.ofString(credentials("http_rotate", PASSWORD)));
        HttpResponse<String> login = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(login.statusCode()).isEqualTo(200);
        String newSession = sessionCookieFrom(login);
        String newCsrf = cookieValue(login, TEST_CSRF_COOKIE_NAME);
        assertThat(newSession).isNotNull().isNotEqualTo(oldSession);
        assertThat(newCsrf).isNotBlank().isNotEqualTo(oldCsrf);
        assertThat(get("/api/auth/me", oldSession).statusCode()).isEqualTo(401);
        assertThat(get("/api/auth/me", newSession).statusCode()).isEqualTo(200);

        // old CSRF header against rotated CSRF cookie is rejected
        HttpResponse<String> replayOldCsrf = postJson("/api/auth/logout", null, newSession, null,
                Map.of("Cookie", TEST_COOKIE_NAME + "=" + newSession + "; "
                        + TEST_CSRF_COOKIE_NAME + "=" + newCsrf,
                        TEST_CSRF_HEADER_NAME, oldCsrf, "X-Test-Precondition", "explicit"));
        assertThat(replayOldCsrf.statusCode()).isEqualTo(403);
        assertThat(map(json(replayOldCsrf).get("details"))).containsEntry("reason", "CSRF_INVALID");
    }

    @Test
    void currentUserReturnsForAllFourRolesAndUnknownAuthenticatedPathReturns404() throws Exception {
        users.addUser("me_operator", "操作工", PASSWORD, Role.OPERATOR, "workshop_1", true);
        users.addUser("me_technician", "维修工", PASSWORD, Role.TECHNICIAN, "workshop_1", true);
        users.addUser("me_supervisor", "主管", PASSWORD, Role.SUPERVISOR, null, true);
        users.addUser("me_storekeeper", "备件员", PASSWORD, Role.STOREKEEPER, null, true);
        Map<String, String[]> expected = Map.of(
                "me_operator", new String[] {"operator", "workshop_1"},
                "me_technician", new String[] {"technician", "workshop_1"},
                "me_supervisor", new String[] {"supervisor", ""},
                "me_storekeeper", new String[] {"storekeeper", ""});
        for (String username : expected.keySet()) {
            String session = loginToken(username, PASSWORD);
            HttpResponse<String> me = get("/api/auth/me", session);
            assertThat(me.statusCode()).as(username).isEqualTo(200);
            Map<String, Object> body = json(me);
            assertThat(body.keySet()).containsExactlyInAnyOrder(
                    "id", "username", "display_name", "role", "workshop");
            JsonAssertions.assertFields(body, "username", username, "role", expected.get(username)[0]);
            if (expected.get(username)[1].isEmpty()) {
                assertThat(body).containsEntry("workshop", null);
            } else {
                assertThat(body.get("workshop")).isEqualTo(expected.get(username)[1]);
            }
        }
        String session = loginToken("me_storekeeper", PASSWORD);
        assertErrorEnvelope(get("/api/does-not-exist", session), 404, "NOT_FOUND");
    }

    @Test
    void serverSessionRejectsAuthorizationBearerHeaders() throws Exception {
        users.addUser("http_bearer", "令牌用户", PASSWORD, Role.OPERATOR, "workshop_1", true);
        String session = loginToken("http_bearer", PASSWORD);
        HttpResponse<String> response = sendRaw("GET", "/api/auth/me", null, null, "application/json",
                Map.of("Authorization", "Bearer " + session));
        assertUnauthorizedEnvelope(response);
    }

    @Test
    void noJsessidCookieIsEverIssued() throws Exception {
        users.addUser("http_jsession", "会话用户", PASSWORD, Role.OPERATOR, "workshop_1", true);
        HttpResponse<String> login = postLogin(credentials("http_jsession", PASSWORD), Map.of());
        assertThat(login.headers().allValues("Set-Cookie").stream()
                .anyMatch(value -> value.contains("JSESSIONID"))).isFalse();
        String session = sessionCookieFrom(login);
        HttpResponse<String> me = get("/api/auth/me", session);
        assertThat(me.headers().allValues("Set-Cookie").stream()
                .anyMatch(value -> value.contains("JSESSIONID"))).isFalse();
    }

    private String loginToken(String username, String password) throws Exception {
        HttpResponse<String> login = loginForCookie(username, password);
        assertThat(login.statusCode()).isEqualTo(200);
        String session = sessionCookieFrom(login);
        assertThat(session).isNotBlank();
        return session;
    }

    private HttpResponse<String> postLogin(String body, Map<String, String> headers) throws Exception {
        return postJson("/api/auth/login", body, headers, null);
    }

    private static String credentials(String username, String password) {
        return "{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}";
    }

    private URI uriFor(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    private void assertAccountState(long id, int failedLoginCount, Instant lockedUntil) {
        var user = users.findById(id).orElseThrow();
        assertThat(user.failedLoginCount()).isEqualTo(failedLoginCount);
        assertThat(user.lockedUntil()).isEqualTo(lockedUntil);
    }

    private void assertUnauthorizedEnvelope(HttpResponse<String> response) {
        assertErrorEnvelope(response, 401, "AUTH_INVALID_CREDENTIALS");
    }

    private Map<String, Object> assertErrorEnvelope(HttpResponse<String> response, int status, String code) {
        return assertErrorEnvelope(response, status, code, null);
    }

    private Map<String, Object> assertErrorEnvelope(HttpResponse<String> response, int status, String code,
                                                    String scenario) {
        Map<String, Object> body = assertError(response, status, code, scenario);
        assertSafeTraceEnvelope(response, body, scenario);
        return body;
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TestConfig {

        @Bean
        @Primary
        MutableClock mutableClock() {
            return new MutableClock(T0, ZoneOffset.UTC);
        }

        @Bean
        @Primary
        InMemoryUserRepository inMemoryUserRepository() {
            return new InMemoryUserRepository();
        }

        @Bean
        @Primary
        RecordingAuditRecorder recordingAuditRecorder() {
            return new RecordingAuditRecorder();
        }

        @Bean
        PlatformTransactionManager platformTransactionManager() {
            return new NoOpTransactionManager();
        }

        @Bean
        @Primary
        TestTransactionRunner testTransactionRunner() {
            return new TestTransactionRunner();
        }
    }

    @RestController
    public static class SupervisorOnlyController {

        @GetMapping("/test/supervisor-only")
        @PreAuthorize("hasRole('SUPERVISOR')")
        public Map<String, Object> supervisorOnly() {
            return Map.of("ok", true);
        }
    }
}