package com.equipops.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Map;

import javax.crypto.SecretKey;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

import com.equipops.shared.audit.AuditEntry;
import com.equipops.shared.security.JwtKeyRing;
import com.equipops.shared.security.JwtTokenService;
import com.equipops.shared.security.Role;
import com.equipops.shared.web.ApiException;
import com.equipops.shared.web.TraceIdFilter;
import com.equipops.testsupport.InMemoryUserRepository;
import com.equipops.testsupport.MutableClock;
import com.equipops.testsupport.RecordingAuditRecorder;

import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;

import tools.jackson.databind.json.JsonMapper;

class AuthServiceTest {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");
    private static final String JWT_SECRET = "test-only-jwt-secret-at-least-32-bytes";
    private static final String PASSWORD = "DemoPass123";
    private static final String WRONG_PASSWORD = "WrongPass123";
    private static final String IP = "10.0.0.1";

    private MutableClock clock;
    private InMemoryUserRepository users;
    private RecordingAuditRecorder audits;
    private AuthService authService;
    private long userId;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(T0, ZoneOffset.UTC);
        users = new InMemoryUserRepository();
        audits = new RecordingAuditRecorder();
        SecretKey key = JwtKeyRing.secretKey(JWT_SECRET, "JWT_SECRET");
        JwtEncoder encoder = NimbusJwtEncoder.withSecretKey(key).algorithm(MacAlgorithm.HS256).build();
        JwtTokenService tokens = new JwtTokenService(encoder, clock);
        LoginTransactionService transactionService = new LoginTransactionService(
                users, audits, new BCryptPasswordEncoder(), tokens, clock);
        authService = new AuthService(new LoginRateLimiter(clock), transactionService, users);
        userId = users.addUser("operator1", "演示操作工", PASSWORD, Role.OPERATOR, "workshop_1", true);
    }

    @AfterEach
    void clearMdc() {
        MDC.remove(TraceIdFilter.TRACE_ID_MDC_KEY);
    }

    @Test
    void successClearsFailuresRefreshesLastLoginAndIssuesFrozenClaims() throws Exception {
        users.updateLoginFailure(userId, 3, null);

        LoginSuccess success = authService.login("operator1", PASSWORD, IP);

        UserAccount saved = users.findById(userId).orElseThrow();
        assertThat(saved.failedLoginCount()).isZero();
        assertThat(saved.lockedUntil()).isNull();
        assertThat(users.lastLoginAt(userId)).contains(T0);
        assertThat(audits.entries()).isEmpty();
        assertThat(success.user().displayName()).isEqualTo("演示操作工");

        SignedJWT signed = SignedJWT.parse(success.token().value());
        assertThat(signed.getHeader().getAlgorithm().getName()).isEqualTo("HS256");
        JWTClaimsSet claims = signed.getJWTClaimsSet();
        assertThat(claims.getIssuer()).isEqualTo("equipops");
        assertThat(claims.getAudience()).containsExactly("equipops-api");
        assertThat(claims.getSubject()).isEqualTo(Long.toString(userId));
        assertThat(claims.getStringClaim("username")).isEqualTo("operator1");
        assertThat(claims.getStringClaim("role")).isEqualTo("operator");
        assertThat(claims.getStringClaim("workshop")).isEqualTo("workshop_1");
        assertThat(claims.getIssueTime().toInstant().truncatedTo(ChronoUnit.SECONDS)).isEqualTo(T0);
        assertThat(claims.getExpirationTime().toInstant().truncatedTo(ChronoUnit.SECONDS))
                .isEqualTo(T0.plusSeconds(1800));
        assertThat(claims.getClaims()).doesNotContainKey("roles");
        assertThat(success.token().value()).doesNotContain(PASSWORD);
        assertThat(success.token().value()).doesNotContain("$2a$");
    }

    @Test
    void failuresOneThroughFourReturn401AndFifthStillReturns401ButLocksForFifteenMinutes() {
        for (int attempt = 1; attempt <= 4; attempt++) {
            ApiException error = assertLoginFails("operator1", WRONG_PASSWORD);
            assertThat(error.status()).isEqualTo(HttpStatus.UNAUTHORIZED);
            assertThat(error.code()).isEqualTo("AUTH_INVALID_CREDENTIALS");
            UserAccount saved = users.findById(userId).orElseThrow();
            assertThat(saved.failedLoginCount()).isEqualTo(attempt);
            assertThat(saved.lockedUntil()).isNull();
        }

        ApiException fifth = assertLoginFails("operator1", WRONG_PASSWORD);
        assertThat(fifth.status()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(fifth.code()).isEqualTo("AUTH_INVALID_CREDENTIALS");

        UserAccount saved = users.findById(userId).orElseThrow();
        assertThat(saved.failedLoginCount()).isEqualTo(5);
        assertThat(saved.lockedUntil()).isEqualTo(T0.plus(Duration.ofMinutes(15)));
        assertThat(audits.entries()).hasSize(5);

        AuditEntry fifthAudit = audits.entries().get(4);
        assertThat(fifthAudit.action()).isEqualTo("auth.login_failed");
        assertThat(fifthAudit.objectType()).isEqualTo("user");
        assertThat(fifthAudit.objectId()).isEqualTo(userId);
        assertThat(fifthAudit.before()).isEmpty();
        assertThat(fifthAudit.after())
                .containsEntry("username", "operator1")
                .containsEntry("reason", "invalid_credentials")
                .containsEntry("failed_login_count", 5)
                .containsEntry("locked_until", "2026-12-17T01:15:00Z")
                .hasSize(4);
    }

    @Test
    void sixthRequestDuringLockReturns429WithRetryAfterForAnyPassword() {
        failTimes(5);

        ApiException locked = assertLoginFails("operator1", PASSWORD);
        assertThat(locked.status()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(locked.code()).isEqualTo("AUTH_ACCOUNT_LOCKED");
        assertThat(locked.retryAfterSeconds()).isEqualTo(900);

        UserAccount saved = users.findById(userId).orElseThrow();
        assertThat(saved.failedLoginCount()).isEqualTo(5);
        assertThat(saved.lockedUntil()).isEqualTo(T0.plus(Duration.ofMinutes(15)));

        AuditEntry lockedAudit = audits.entries().get(audits.entries().size() - 1);
        assertThat(lockedAudit.after())
                .containsEntry("reason", "account_locked")
                .containsEntry("failed_login_count", 5)
                .containsEntry("locked_until", "2026-12-17T01:15:00Z");

        clock.advance(Duration.ofMinutes(1));
        ApiException stillLocked = assertLoginFails("operator1", WRONG_PASSWORD);
        assertThat(stillLocked.code()).isEqualTo("AUTH_ACCOUNT_LOCKED");
        assertThat(stillLocked.retryAfterSeconds()).isEqualTo(840);
    }

    @Test
    void lockExpiryStartsANewRoundForFailureAndSuccess() {
        failTimes(5);
        clock.advance(Duration.ofMinutes(15));

        ApiException retryAfterExpiry = assertLoginFails("operator1", WRONG_PASSWORD);
        assertThat(retryAfterExpiry.status()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(retryAfterExpiry.code()).isEqualTo("AUTH_INVALID_CREDENTIALS");
        UserAccount afterFailure = users.findById(userId).orElseThrow();
        assertThat(afterFailure.failedLoginCount()).isEqualTo(1);
        assertThat(afterFailure.lockedUntil()).isNull();

        clock.advance(Duration.ofMinutes(15));
        LoginSuccess success = authService.login("operator1", PASSWORD, IP);
        assertThat(success.token().value()).isNotBlank();
        UserAccount afterSuccess = users.findById(userId).orElseThrow();
        assertThat(afterSuccess.failedLoginCount()).isZero();
        assertThat(afterSuccess.lockedUntil()).isNull();
    }

    @Test
    void lockExpiryFollowedBySuccessClearsExpiredLock() {
        failTimes(5);
        clock.advance(Duration.ofSeconds(901));

        LoginSuccess success = authService.login("operator1", PASSWORD, IP);

        assertThat(success.token().value()).isNotBlank();
        UserAccount saved = users.findById(userId).orElseThrow();
        assertThat(saved.failedLoginCount()).isZero();
        assertThat(saved.lockedUntil()).isNull();
        assertThat(users.lastLoginAt(userId)).contains(T0.plusSeconds(901));
    }

    @Test
    void unknownUserUsesTheSameGenericErrorAndAuditsNullObjectId() {
        ApiException wrongPassword = assertLoginFails("operator1", WRONG_PASSWORD);
        ApiException unknownUser = assertLoginFails("ghost_user", WRONG_PASSWORD);

        assertThat(unknownUser.status()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(unknownUser.code()).isEqualTo("AUTH_INVALID_CREDENTIALS");
        assertThat(unknownUser.getMessage()).isEqualTo(wrongPassword.getMessage());

        AuditEntry unknownAudit = audits.entries().get(audits.entries().size() - 1);
        assertThat(unknownAudit.action()).isEqualTo("auth.login_failed");
        assertThat(unknownAudit.objectType()).isEqualTo("user");
        assertThat(unknownAudit.objectId()).isNull();
        assertThat(unknownAudit.after())
                .containsEntry("username", "ghost_user")
                .containsEntry("reason", "invalid_credentials")
                .containsEntry("failed_login_count", null)
                .containsEntry("locked_until", null);
    }

    @Test
    void disabledUserCannotLoginAndIsCountedAsInvalidCredentials() {
        long disabledId = users.addUser(
                "disabled1", "禁用账号", PASSWORD, Role.TECHNICIAN, "workshop_1", false);

        ApiException error = assertLoginFails("disabled1", PASSWORD);
        assertThat(error.code()).isEqualTo("AUTH_INVALID_CREDENTIALS");

        UserAccount saved = users.findById(disabledId).orElseThrow();
        assertThat(saved.failedLoginCount()).isEqualTo(1);
        assertThat(saved.lockedUntil()).isNull();
        assertThat(users.lastLoginAt(disabledId)).isEmpty();
    }

    @Test
    void rateLimiterRunsBeforeTheEleventhAttemptAndReturnsRetryAfter() {
        failTimes(5);
        for (int attempt = 6; attempt <= 10; attempt++) {
            assertThat(assertLoginFails("operator1", PASSWORD).code()).isEqualTo("AUTH_ACCOUNT_LOCKED");
        }
        int auditsBeforeRateLimit = audits.entries().size();

        ApiException rateLimited = assertLoginFails("operator1", PASSWORD);
        assertThat(rateLimited.status()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
        assertThat(rateLimited.code()).isEqualTo("AUTH_RATE_LIMITED");
        assertThat(rateLimited.retryAfterSeconds()).isEqualTo(60);
        assertThat(audits.entries()).hasSize(auditsBeforeRateLimit);

        clock.advance(Duration.ofMinutes(1));
        ApiException lockedAgain = assertLoginFails("operator1", PASSWORD);
        assertThat(lockedAgain.code()).isEqualTo("AUTH_ACCOUNT_LOCKED");
        assertThat(lockedAgain.retryAfterSeconds()).isEqualTo(840);
    }

    @Test
    void loginFailureAuditIsRedactedAndUsesTraceIdAndIp() {
        MDC.put(TraceIdFilter.TRACE_ID_MDC_KEY, "trace-auth-0001");

        assertLoginFails("operator1", WRONG_PASSWORD);

        AuditEntry audit = audits.entries().getFirst();
        assertThat(audit.actorId()).isNull();
        assertThat(audit.actorRole()).isNull();
        assertThat(audit.action()).isEqualTo("auth.login_failed");
        assertThat(audit.objectType()).isEqualTo("user");
        assertThat(audit.objectId()).isEqualTo(userId);
        assertThat(audit.before()).isEqualTo(Map.of());
        assertThat(audit.after().keySet())
                .containsExactlyInAnyOrder("username", "reason", "failed_login_count", "locked_until");
        assertThat(audit.traceId()).isEqualTo("trace-auth-0001");
        assertThat(audit.ip()).isEqualTo(IP);
        assertThat(audit.createdAt()).isEqualTo(T0);

        JsonMapper mapper = JsonMapper.builder().build();
        String serialized = mapper.writeValueAsString(audit);
        assertThat(serialized)
                .doesNotContain(PASSWORD)
                .doesNotContain(WRONG_PASSWORD)
                .doesNotContain("$2a$")
                .doesNotContain("password_hash")
                .doesNotContain(JWT_SECRET)
                .doesNotContain("eyJ");
    }

    @Test
    void rejectsInvalidLoginInputBeforeTouchingAccountState() {
        assertThatThrownBy(() -> authService.login("Operator1", PASSWORD, IP))
                .isInstanceOfSatisfying(ApiException.class, exception -> {
                    assertThat(exception.status()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(exception.code()).isEqualTo("VALIDATION_ERROR");
                });

        assertThatThrownBy(() -> authService.login("operator1", "short", IP))
                .isInstanceOfSatisfying(ApiException.class, exception -> {
                    assertThat(exception.status()).isEqualTo(HttpStatus.BAD_REQUEST);
                    assertThat(exception.code()).isEqualTo("VALIDATION_ERROR");
                });
        assertThat(users.findById(userId).orElseThrow().failedLoginCount()).isZero();
        assertThat(audits.entries()).isEmpty();
    }

    @Test
    void currentUserUsesTokenClaimsAndLooksUpDisplayNameFromRepository() {
        LoginSuccess login = authService.login("operator1", PASSWORD, IP);
        Jwt jwt = Jwt.withTokenValue(login.token().value())
                .header("alg", "HS256")
                .subject(Long.toString(userId))
                .issuedAt(T0)
                .expiresAt(T0.plusSeconds(1800))
                .claim("username", "operator1")
                .claim("role", "operator")
                .claim("workshop", "workshop_1")
                .build();

        CurrentUserProfile profile = authService.currentUser(jwt);

        assertThat(profile.id()).isEqualTo(userId);
        assertThat(profile.username()).isEqualTo("operator1");
        assertThat(profile.displayName()).isEqualTo("演示操作工");
        assertThat(profile.role()).isEqualTo("operator");
        assertThat(profile.workshop()).isEqualTo("workshop_1");

        Jwt missingUser = Jwt.withTokenValue("token")
                .header("alg", "HS256")
                .subject("999999")
                .issuedAt(T0)
                .expiresAt(T0.plusSeconds(1800))
                .claim("username", "ghost")
                .claim("role", "operator")
                .build();
        assertThatThrownBy(() -> authService.currentUser(missingUser))
                .isInstanceOfSatisfying(ApiException.class,
                        exception -> assertThat(exception.status()).isEqualTo(HttpStatus.UNAUTHORIZED));
    }

    private ApiException assertLoginFails(String username, String password) {
        try {
            authService.login(username, password, IP);
        } catch (ApiException exception) {
            return exception;
        }
        throw new AssertionError("Expected ApiException for login attempt");
    }

    private void failTimes(int times) {
        for (int attempt = 1; attempt <= times; attempt++) {
            assertLoginFails("operator1", WRONG_PASSWORD);
        }
    }
}
