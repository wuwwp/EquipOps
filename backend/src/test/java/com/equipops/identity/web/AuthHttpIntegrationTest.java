package com.equipops.identity.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.http.HttpHeaders;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import javax.crypto.SecretKey;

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
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.equipops.shared.audit.AuditEntry;
import com.equipops.shared.security.JwtKeyRing;
import com.equipops.shared.security.Role;
import com.equipops.testsupport.HttpTestSupport;
import com.equipops.testsupport.InMemoryUserRepository;
import com.equipops.testsupport.MutableClock;
import com.equipops.testsupport.NoOpTransactionManager;
import com.equipops.testsupport.RecordingAuditRecorder;
import com.equipops.testsupport.TestTransactionRunner;
import com.equipops.testsupport.JsonAssertions;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                        + "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration,"
                        + "com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration",
                "JWT_SECRET=test-http-jwt-secret-at-least-32-bytes-long"
        })
@Import({AuthHttpIntegrationTest.TestConfig.class, AuthHttpIntegrationTest.SupervisorOnlyController.class})
class AuthHttpIntegrationTest extends HttpTestSupport {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");
    private static final String PASSWORD = "DemoPass123";
    private static final String WRONG_PASSWORD = "WrongPass123";
    private static final String JWT_SECRET = "test-http-jwt-secret-at-least-32-bytes-long";

    @Autowired
    private MutableClock clock;

    @Autowired
    private InMemoryUserRepository users;

    @Autowired
    private RecordingAuditRecorder audits;

    @Autowired
    private JwtDecoder jwtDecoder;

    @MockitoBean
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void resetClockAndAudits() {
        clock.setInstant(T0);
        audits.clear();
    }

    @Test
    void loginSuccessReturnsContractResponseSecurityHeadersAndMeWorks() throws Exception {
        long userId = users.addUser("http_ok", "演示维修工", PASSWORD, Role.TECHNICIAN, "workshop_1", true);
        HttpResponse<String> login = postLogin(credentials("http_ok", PASSWORD), Map.of());
        assertThat(login.statusCode()).isEqualTo(200);
        assertThat(login.headers().firstValue("Content-Type")).hasValueSatisfying(
                value -> assertThat(value).startsWith("application/json"));
        assertThat(login.headers().firstValue("Set-Cookie")).isEmpty();
        assertThat(login.headers().firstValue("Content-Security-Policy")).contains("default-src 'self'");
        assertThat(login.headers().firstValue("X-Content-Type-Options")).contains("nosniff");
        assertThat(login.headers().firstValue("X-Frame-Options")).contains("DENY");
        assertThat(login.headers().firstValue("Referrer-Policy")).isPresent();

        Map<String, Object> body = json(login);
        assertThat(body.keySet()).containsExactlyInAnyOrder("access_token", "token_type", "expires_in", "user");
        JsonAssertions.assertFields(body, "token_type", "Bearer");
        assertThat(intValue(body, "expires_in")).isEqualTo(1800);
        String token = stringValue(body, "access_token");
        assertThat(token).isNotBlank();
        Map<String, Object> user = map(body.get("user"));
        assertThat(user.keySet()).containsExactlyInAnyOrder("id", "username", "display_name", "role", "workshop");
        assertThat(longValue(user, "id")).isEqualTo(userId);
        JsonAssertions.assertFields(user, "username", "http_ok", "display_name", "演示维修工",
                "role", "technician", "workshop", "workshop_1");
        Jwt jwt = jwtDecoder.decode(token);
        assertThat(jwt.getHeaders()).containsEntry("alg", "HS256");
        assertThat(jwt.getClaimAsString("role")).isEqualTo("technician");
        assertThat(jwt.getClaims()).doesNotContainKey("roles");
        assertThat(jwt.getSubject()).isEqualTo(Long.toString(userId));
        HttpResponse<String> me = get("/api/auth/me", token);
        assertThat(me.statusCode()).isEqualTo(200);
        assertThat(me.headers().firstValue("Set-Cookie")).isEmpty();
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
            HttpResponse<String> response;
            try {
                response = postLogin(invalidCase.body(), Map.of());
            } catch (Exception exception) {
                throw new AssertionError(invalidCase.scenario() + ": login request failed", exception);
            }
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
    void missingInvalidTamperedWrongIssuerAndWrongAudienceTokensReturn401Envelope() throws Exception {
        long userId = users.addUser("http_token", "令牌用户", PASSWORD, Role.OPERATOR, "workshop_1", true);
        String validToken = loginToken("http_token", PASSWORD);
        HttpResponse<String> noToken = get("/api/auth/me", null);
        assertUnauthorizedEnvelope(noToken);
        assertThat(noToken.headers().firstValue("Set-Cookie")).isEmpty();
        assertUnauthorizedEnvelope(get("/api/auth/me", "not-a-jwt"));
        String tampered = validToken.substring(0, validToken.length() - 1)
                + (validToken.endsWith("a") ? "b" : "a");
        assertUnauthorizedEnvelope(get("/api/auth/me", tampered));
        String wrongIssuer = signedToken(userId, "http_token", "operator", "workshop_1",
                "someone-else", "equipops-api", T0, T0.plusSeconds(1800));
        assertUnauthorizedEnvelope(get("/api/auth/me", wrongIssuer));
        String wrongAudience = signedToken(userId, "http_token", "operator", "workshop_1",
                "equipops", "other-api", T0, T0.plusSeconds(1800));
        assertUnauthorizedEnvelope(get("/api/auth/me", wrongAudience));
        String expired = signedToken(userId, "http_token", "operator", "workshop_1",
                "equipops", "equipops-api", T0.minusSeconds(3600), T0.minusSeconds(61));
        assertUnauthorizedEnvelope(get("/api/auth/me", expired));
        HttpResponse<String> valid = get("/api/auth/me", validToken);
        assertThat(valid.statusCode()).isEqualTo(200);
    }

    @Test
    void roleMappingReturns403ForWrongRoleAndAllowsSupervisor() throws Exception {
        users.addUser("http_operator", "操作工", PASSWORD, Role.OPERATOR, "workshop_1", true);
        users.addUser("http_supervisor", "主管", PASSWORD, Role.SUPERVISOR, null, true);
        String operatorToken = loginToken("http_operator", PASSWORD);
        String supervisorToken = loginToken("http_supervisor", PASSWORD);
        assertErrorEnvelope(get("/test/supervisor-only", operatorToken), 403, "FORBIDDEN");
        HttpResponse<String> allowed = get("/test/supervisor-only", supervisorToken);
        assertThat(allowed.statusCode()).isEqualTo(200);
        assertThat(allowed.body()).isEqualTo("{\"ok\":true}");
        HttpResponse<String> supervisorMe = get("/api/auth/me", supervisorToken);
        assertThat(supervisorMe.statusCode()).isEqualTo(200);
        Map<String, Object> supervisorBody = json(supervisorMe);
        assertThat(supervisorBody).containsKey("workshop");
        assertThat(supervisorBody).containsEntry("workshop", null);
        assertThat(supervisorBody.get("role")).isEqualTo("supervisor");
    }

    @Test
    void authenticatedUnknownPathReturns404NotFoundEnvelope() throws Exception {
        users.addUser("http_missing", "资源用户", PASSWORD, Role.STOREKEEPER, null, true);
        String token = loginToken("http_missing", PASSWORD);
        assertErrorEnvelope(get("/api/does-not-exist", token), 404, "NOT_FOUND");
    }

    @Test
    void meReturnsCurrentUserForAllFourRoles() throws Exception {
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
            String token = loginToken(username, PASSWORD);
            HttpResponse<String> me = get("/api/auth/me", token);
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
    }

    @Test
    void currentUserEntryRequiresExistenceButKeepsJwtRoleWorkshopAndIgnoresDisabledFlag() throws Exception {
        long userId = users.addUser("lifecycle_me", "生命周期用户", PASSWORD,
                Role.OPERATOR, "workshop_1", true);
        String token = token(userId, "lifecycle_me", Role.OPERATOR, "workshop_1");

        users.replaceAccount(userId, Role.OPERATOR, "workshop_1", false);
        HttpResponse<String> disabled = get("/api/auth/me", token);
        assertThat(disabled.statusCode()).isEqualTo(200);
        JsonAssertions.assertFields(json(disabled),
                "role", "operator", "workshop", "workshop_1", "display_name", "生命周期用户");

        users.replaceAccount(userId, Role.SUPERVISOR, "workshop_1", true);
        HttpResponse<String> promotedInDb = get("/api/auth/me", token);
        assertThat(promotedInDb.statusCode()).isEqualTo(200);
        assertThat(json(promotedInDb)).containsEntry("role", "operator");
        assertErrorEnvelope(get("/test/supervisor-only", token), 403, "FORBIDDEN");

        users.replaceAccount(userId, Role.OPERATOR, "workshop_2", true);
        HttpResponse<String> movedWorkshop = get("/api/auth/me", token);
        assertThat(movedWorkshop.statusCode()).isEqualTo(200);
        assertThat(json(movedWorkshop)).containsEntry("workshop", "workshop_1");

        users.removeUser(userId);
        assertUnauthorizedEnvelope(get("/api/auth/me", token));
    }

    @Test
    void directJwtEntryKeepsAuthorizingValidTokenAfterAccountDisabledChangedOrDeleted() throws Exception {
        users.addUser("lifecycle_tech", "维修工", PASSWORD, Role.TECHNICIAN, "workshop_1", true);
        long supervisorId = users.addUser("lifecycle_supervisor", "主管", PASSWORD,
                Role.SUPERVISOR, null, true);
        String token = token(supervisorId, "lifecycle_supervisor", Role.SUPERVISOR, null);

        HttpResponse<String> initial = get("/api/users?role=technician", token);
        assertThat(initial.statusCode()).isEqualTo(200);
        assertThat(mapList(json(initial).get("items")))
                .extracting(item -> item.get("display_name"))
                .contains("维修工");

        users.replaceAccount(supervisorId, Role.SUPERVISOR, null, false);
        assertThat(get("/api/users?role=technician", token).statusCode()).isEqualTo(200);

        users.replaceAccount(supervisorId, Role.OPERATOR, "workshop_9", true);
        assertThat(get("/api/users?role=technician", token).statusCode()).isEqualTo(200);

        users.removeUser(supervisorId);
        assertThat(get("/api/users?role=technician", token).statusCode()).isEqualTo(200);
        assertUnauthorizedEnvelope(get("/api/auth/me", token));
    }

    private String loginToken(String username, String password) throws Exception {
        HttpResponse<String> login = postLogin(credentials(username, password), Map.of());
        assertThat(login.statusCode()).isEqualTo(200);
        return stringValue(json(login), "access_token");
    }

    private HttpResponse<String> postLogin(String body, Map<String, String> headers) throws Exception {
        return postJson("/api/auth/login", body, headers, null);
    }

    private static String credentials(String username, String password) {
        return "{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}";
    }

    private String signedToken(long userId, String username, String role, String workshop,
                               String issuer, String audience, Instant issuedAt, Instant expiresAt) {
        SecretKey key = JwtKeyRing.secretKey(JWT_SECRET, "JWT_SECRET");
        JwtEncoder encoder = NimbusJwtEncoder.withSecretKey(key).algorithm(MacAlgorithm.HS256).build();
        JwtClaimsSet.Builder builder = JwtClaimsSet.builder()
                .issuer(issuer)
                .audience(List.of(audience))
                .subject(Long.toString(userId))
                .issuedAt(issuedAt)
                .expiresAt(expiresAt)
                .claim("username", username)
                .claim("role", role);
        if (workshop != null) {
            builder.claim("workshop", workshop);
        }
        return encoder.encode(JwtEncoderParameters.from(builder.build())).getTokenValue();
    }

    private void assertUnauthorizedEnvelope(HttpResponse<String> response) {
        assertErrorEnvelope(response, 401, "AUTH_INVALID_CREDENTIALS");
    }

    private void assertErrorEnvelope(HttpResponse<String> response, int status, String code) {
        assertErrorEnvelope(response, status, code, null);
    }

    private void assertErrorEnvelope(HttpResponse<String> response, int status, String code,
                                     String scenario) {
        Map<String, Object> body = assertError(response, status, code, scenario);
        assertSafeTraceEnvelope(response, body, scenario);
    }

    private void assertAccountState(long userId, int failedLoginCount, Instant lockedUntil) {
        var user = users.findById(userId)
                .orElseThrow(() -> new AssertionError("user " + userId + " must exist for account state"));
        assertThat(user.failedLoginCount()).as("failed_login_count").isEqualTo(failedLoginCount);
        assertThat(user.lockedUntil()).as("locked_until").isEqualTo(lockedUntil);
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
