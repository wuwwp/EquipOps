package com.equipops.identity.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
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
import org.springframework.boot.test.web.server.LocalServerPort;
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
import com.equipops.testsupport.InMemoryUserRepository;
import com.equipops.testsupport.MutableClock;
import com.equipops.testsupport.NoOpTransactionManager;
import com.equipops.testsupport.RecordingAuditRecorder;
import com.equipops.testsupport.TestTransactionRunner;

import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.autoconfigure.exclude=org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration,"
                        + "org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration,"
                        + "com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration",
                "JWT_SECRET=test-http-jwt-secret-at-least-32-bytes-long"
        })
@Import({AuthHttpIntegrationTest.TestConfig.class, AuthHttpIntegrationTest.SupervisorOnlyController.class})
class AuthHttpIntegrationTest {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");
    private static final String PASSWORD = "DemoPass123";
    private static final String WRONG_PASSWORD = "WrongPass123";
    private static final String JWT_SECRET = "test-http-jwt-secret-at-least-32-bytes-long";

    @LocalServerPort
    private int port;

    private final HttpClient httpClient = HttpClient.newHttpClient();

    @Autowired
    private MutableClock clock;

    @Autowired
    private InMemoryUserRepository users;

    @Autowired
    private RecordingAuditRecorder audits;

    @Autowired
    private JsonMapper jsonMapper;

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

        HttpResponse<String> login = postJson("/api/auth/login",
                "{\"username\":\"http_ok\",\"password\":\"" + PASSWORD + "\"}", Map.of());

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
        assertThat(body.get("token_type")).isEqualTo("Bearer");
        assertThat(((Number) body.get("expires_in")).intValue()).isEqualTo(1800);
        String token = (String) body.get("access_token");
        assertThat(token).isNotBlank();

        @SuppressWarnings("unchecked")
        Map<String, Object> user = (Map<String, Object>) body.get("user");
        assertThat(user.keySet()).containsExactlyInAnyOrder("id", "username", "display_name", "role", "workshop");
        assertThat(((Number) user.get("id")).longValue()).isEqualTo(userId);
        assertThat(user.get("username")).isEqualTo("http_ok");
        assertThat(user.get("display_name")).isEqualTo("演示维修工");
        assertThat(user.get("role")).isEqualTo("technician");
        assertThat(user.get("workshop")).isEqualTo("workshop_1");

        Jwt jwt = jwtDecoder.decode(token);
        assertThat(jwt.getHeaders()).containsEntry("alg", "HS256");
        assertThat(jwt.getClaimAsString("role")).isEqualTo("technician");
        assertThat(jwt.getClaims()).doesNotContainKey("roles");
        assertThat(jwt.getSubject()).isEqualTo(Long.toString(userId));

        HttpResponse<String> me = get("/api/auth/me", token, Map.of());
        assertThat(me.statusCode()).isEqualTo(200);
        assertThat(me.headers().firstValue("Set-Cookie")).isEmpty();
        Map<String, Object> meBody = json(me);
        assertThat(meBody.keySet()).containsExactlyInAnyOrder("id", "username", "display_name", "role", "workshop");
        assertThat(meBody.get("username")).isEqualTo("http_ok");
        assertThat(meBody.get("display_name")).isEqualTo("演示维修工");
        assertThat(meBody.get("role")).isEqualTo("technician");
        assertThat(meBody.get("workshop")).isEqualTo("workshop_1");
    }

    @Test
    void loginFailureBoundaryLockAuditAndExpiryWorkThroughHttp() throws Exception {
        long userId = users.addUser("http_lock", "锁定用户", PASSWORD, Role.OPERATOR, "workshop_1", true);

        for (int attempt = 1; attempt <= 4; attempt++) {
            HttpResponse<String> response = postJson("/api/auth/login",
                    "{\"username\":\"http_lock\",\"password\":\"" + WRONG_PASSWORD + "\"}", Map.of());
            assertUnauthorizedEnvelope(response);
        }

        HttpResponse<String> fifth = postJson("/api/auth/login",
                "{\"username\":\"http_lock\",\"password\":\"" + WRONG_PASSWORD + "\"}",
                Map.of("X-Trace-Id", "trace-lock-0001"));
        assertUnauthorizedEnvelope(fifth);
        assertThat(fifth.headers().firstValue("X-Trace-Id")).contains("trace-lock-0001");
        assertThat(json(fifth).get("trace_id")).isEqualTo("trace-lock-0001");

        assertThat(users.findById(userId).orElseThrow().failedLoginCount()).isEqualTo(5);
        assertThat(users.findById(userId).orElseThrow().lockedUntil()).isEqualTo(T0.plusSeconds(900));
        AuditEntry fifthAudit = audits.entries().get(4);
        assertThat(fifthAudit.action()).isEqualTo("auth.login_failed");
        assertThat(fifthAudit.objectType()).isEqualTo("user");
        assertThat(fifthAudit.objectId()).isEqualTo(userId);
        assertThat(fifthAudit.traceId()).isEqualTo("trace-lock-0001");
        assertThat(fifthAudit.after())
                .containsEntry("failed_login_count", 5)
                .containsEntry("locked_until", "2026-12-17T01:15:00Z");

        HttpResponse<String> sixth = postJson("/api/auth/login",
                "{\"username\":\"http_lock\",\"password\":\"" + PASSWORD + "\"}", Map.of());
        assertThat(sixth.statusCode()).isEqualTo(429);
        assertThat(sixth.headers().firstValue("Retry-After")).contains("900");
        Map<String, Object> sixthBody = json(sixth);
        assertThat(sixthBody.get("code")).isEqualTo("AUTH_ACCOUNT_LOCKED");
        assertTraceEnvelope(sixth, sixthBody);
        assertThat(audits.entries().get(5).after()).containsEntry("reason", "account_locked");

        clock.advance(Duration.ofMinutes(15));
        HttpResponse<String> afterExpiry = postJson("/api/auth/login",
                "{\"username\":\"http_lock\",\"password\":\"" + PASSWORD + "\"}", Map.of());
        assertThat(afterExpiry.statusCode()).isEqualTo(200);
        assertThat(users.findById(userId).orElseThrow().failedLoginCount()).isZero();
        assertThat(users.findById(userId).orElseThrow().lockedUntil()).isNull();
        assertThat(users.lastLoginAt(userId)).contains(T0.plusSeconds(900));
    }

    @Test
    void rateLimitReturns429WithRetryAfterAndNoAuditAfterTenAttempts() throws Exception {
        users.addUser("http_rate", "限流用户", PASSWORD, Role.STOREKEEPER, null, true);
        String wrongBody = "{\"username\":\"http_rate\",\"password\":\"" + WRONG_PASSWORD + "\"}";

        for (int attempt = 1; attempt <= 5; attempt++) {
            assertUnauthorizedEnvelope(postJson("/api/auth/login", wrongBody, Map.of()));
        }
        for (int attempt = 6; attempt <= 10; attempt++) {
            HttpResponse<String> locked = postJson("/api/auth/login", wrongBody, Map.of());
            assertThat(locked.statusCode()).isEqualTo(429);
            assertThat(json(locked).get("code")).isEqualTo("AUTH_ACCOUNT_LOCKED");
        }
        int auditsBeforeRateLimit = audits.entries().size();

        HttpResponse<String> rateLimited = postJson("/api/auth/login",
                "{\"username\":\"http_rate\",\"password\":\"" + PASSWORD + "\"}", Map.of());
        assertThat(rateLimited.statusCode()).isEqualTo(429);
        assertThat(rateLimited.headers().firstValue("Retry-After")).contains("60");
        Map<String, Object> rateLimitedBody = json(rateLimited);
        assertThat(rateLimitedBody.get("code")).isEqualTo("AUTH_RATE_LIMITED");
        assertTraceEnvelope(rateLimited, rateLimitedBody);
        assertThat(audits.entries()).hasSize(auditsBeforeRateLimit);

        clock.advance(Duration.ofMinutes(1));
        HttpResponse<String> afterWindow = postJson("/api/auth/login",
                "{\"username\":\"http_rate\",\"password\":\"" + PASSWORD + "\"}", Map.of());
        assertThat(afterWindow.statusCode()).isEqualTo(429);
        assertThat(afterWindow.headers().firstValue("Retry-After")).contains("840");
        assertThat(json(afterWindow).get("code")).isEqualTo("AUTH_ACCOUNT_LOCKED");
    }

    @Test
    void invalidLoginRequestsReturn400ValidationErrorEnvelope() throws Exception {
        List<String> invalidBodies = List.of(
                "{\"username\":\"BadUser\",\"password\":\"" + PASSWORD + "\"}",
                "{\"username\":\"http_ok\",\"password\":\"short\"}",
                "{\"username\":\"http_ok\",\"password\":\"" + PASSWORD + "\",\"extra\":true}",
                "{\"username\":\"http_ok\"}",
                "{");

        for (String invalidBody : invalidBodies) {
            HttpResponse<String> response = postJson("/api/auth/login", invalidBody, Map.of());
            assertThat(response.statusCode()).as(invalidBody).isEqualTo(400);
            Map<String, Object> body = json(response);
            assertThat(body.get("code")).isEqualTo("VALIDATION_ERROR");
            assertThat(body).containsKeys("message", "details", "trace_id");
            assertTraceEnvelope(response, body);
        }
        assertThat(users.findByUsernameForUpdate("http_ok")).isEmpty();
    }

    @Test
    void missingInvalidTamperedWrongIssuerAndWrongAudienceTokensReturn401Envelope() throws Exception {
        long userId = users.addUser("http_token", "令牌用户", PASSWORD, Role.OPERATOR, "workshop_1", true);
        String validToken = loginToken("http_token", PASSWORD);

        HttpResponse<String> noToken = get("/api/auth/me", null, Map.of());
        assertUnauthorizedEnvelope(noToken);
        assertThat(noToken.headers().firstValue("Set-Cookie")).isEmpty();

        HttpResponse<String> invalidToken = get("/api/auth/me", "not-a-jwt", Map.of());
        assertUnauthorizedEnvelope(invalidToken);

        String tampered = validToken.substring(0, validToken.length() - 1)
                + (validToken.endsWith("a") ? "b" : "a");
        assertUnauthorizedEnvelope(get("/api/auth/me", tampered, Map.of()));

        String wrongIssuer = signedToken(userId, "http_token", "operator", "workshop_1",
                "someone-else", "equipops-api", T0, T0.plusSeconds(1800));
        assertUnauthorizedEnvelope(get("/api/auth/me", wrongIssuer, Map.of()));

        String wrongAudience = signedToken(userId, "http_token", "operator", "workshop_1",
                "equipops", "other-api", T0, T0.plusSeconds(1800));
        assertUnauthorizedEnvelope(get("/api/auth/me", wrongAudience, Map.of()));

        String expired = signedToken(userId, "http_token", "operator", "workshop_1",
                "equipops", "equipops-api", T0.minusSeconds(3600), T0.minusSeconds(61));
        assertUnauthorizedEnvelope(get("/api/auth/me", expired, Map.of()));

        HttpResponse<String> valid = get("/api/auth/me", validToken, Map.of());
        assertThat(valid.statusCode()).isEqualTo(200);
    }

    @Test
    void roleMappingReturns403ForWrongRoleAndAllowsSupervisor() throws Exception {
        users.addUser("http_operator", "操作工", PASSWORD, Role.OPERATOR, "workshop_1", true);
        users.addUser("http_supervisor", "主管", PASSWORD, Role.SUPERVISOR, null, true);
        String operatorToken = loginToken("http_operator", PASSWORD);
        String supervisorToken = loginToken("http_supervisor", PASSWORD);

        HttpResponse<String> forbidden = get("/test/supervisor-only", operatorToken, Map.of());
        assertThat(forbidden.statusCode()).isEqualTo(403);
        Map<String, Object> forbiddenBody = json(forbidden);
        assertThat(forbiddenBody.get("code")).isEqualTo("FORBIDDEN");
        assertThat(forbiddenBody).containsKeys("message", "details", "trace_id");
        assertTraceEnvelope(forbidden, forbiddenBody);

        HttpResponse<String> allowed = get("/test/supervisor-only", supervisorToken, Map.of());
        assertThat(allowed.statusCode()).isEqualTo(200);
        assertThat(allowed.body()).isEqualTo("{\"ok\":true}");

        HttpResponse<String> supervisorMe = get("/api/auth/me", supervisorToken, Map.of());
        assertThat(supervisorMe.statusCode()).isEqualTo(200);
        Map<String, Object> supervisorBody = json(supervisorMe);
        assertThat(supervisorBody).containsKey("workshop");
        assertThat(supervisorBody.get("workshop")).isNull();
        assertThat(supervisorBody.get("role")).isEqualTo("supervisor");
    }

    @Test
    void authenticatedUnknownPathReturns404NotFoundEnvelope() throws Exception {
        users.addUser("http_missing", "资源用户", PASSWORD, Role.STOREKEEPER, null, true);
        String token = loginToken("http_missing", PASSWORD);

        HttpResponse<String> response = get("/api/does-not-exist", token, Map.of());

        assertThat(response.statusCode()).isEqualTo(404);
        Map<String, Object> body = json(response);
        assertThat(body.get("code")).isEqualTo("NOT_FOUND");
        assertThat(body).containsKeys("message", "details", "trace_id");
        assertTraceEnvelope(response, body);
    }

    @Test
    void meReturnsCurrentUserForAllFourRoles() throws Exception {
        users.addUser("me_operator", "操作工", PASSWORD, Role.OPERATOR, "workshop_1", true);
        users.addUser("me_technician", "维修工", PASSWORD, Role.TECHNICIAN, "workshop_1", true);
        users.addUser("me_supervisor", "主管", PASSWORD, Role.SUPERVISOR, null, true);
        users.addUser("me_storekeeper", "备件员", PASSWORD, Role.STOREKEEPER, null, true);
        Map<String, String> expectedWorkshop = Map.of(
                "me_operator", "workshop_1",
                "me_technician", "workshop_1",
                "me_supervisor", "",
                "me_storekeeper", "");
        Map<String, String> expectedRole = Map.of(
                "me_operator", "operator",
                "me_technician", "technician",
                "me_supervisor", "supervisor",
                "me_storekeeper", "storekeeper");
        for (String username : expectedRole.keySet()) {
            String token = loginToken(username, PASSWORD);
            HttpResponse<String> me = get("/api/auth/me", token, Map.of());
            assertThat(me.statusCode()).as(username).isEqualTo(200);
            Map<String, Object> body = json(me);
            assertThat(body.keySet()).containsExactlyInAnyOrder(
                    "id", "username", "display_name", "role", "workshop");
            assertThat(body.get("username")).isEqualTo(username);
            assertThat(body.get("role")).isEqualTo(expectedRole.get(username));
            if (expectedWorkshop.get(username).isEmpty()) {
                assertThat(body.get("workshop")).isNull();
            } else {
                assertThat(body.get("workshop")).isEqualTo(expectedWorkshop.get(username));
            }
        }
    }

    private String loginToken(String username, String password) throws Exception {
        HttpResponse<String> login = postJson("/api/auth/login",
                "{\"username\":\"" + username + "\",\"password\":\"" + password + "\"}", Map.of());
        assertThat(login.statusCode()).isEqualTo(200);
        return (String) json(login).get("access_token");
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

    private HttpResponse<String> postJson(String path, String body, Map<String, String> headers) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        headers.forEach(builder::header);
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String path, String bearerToken, Map<String, String> headers) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET();
        if (bearerToken != null) {
            builder.header("Authorization", "Bearer " + bearerToken);
        }
        headers.forEach(builder::header);
        return httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> json(HttpResponse<String> response) {
        return jsonMapper.readValue(response.body(), Map.class);
    }

    private void assertUnauthorizedEnvelope(HttpResponse<String> response) {
        assertThat(response.statusCode()).isEqualTo(401);
        Map<String, Object> body = json(response);
        assertThat(body.get("code")).isEqualTo("AUTH_INVALID_CREDENTIALS");
        assertThat(body).containsKeys("message", "details", "trace_id");
        assertTraceEnvelope(response, body);
    }

    private void assertTraceEnvelope(HttpResponse<String> response, Map<String, Object> body) {
        String traceId = response.headers().firstValue("X-Trace-Id").orElseThrow();
        assertThat(traceId).matches("[A-Za-z0-9_-]{8,64}");
        assertThat(body.get("trace_id")).isEqualTo(traceId);
        assertThat(body.get("details")).isInstanceOf(Map.class);
        assertThat((String) body.get("message")).isNotBlank();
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
