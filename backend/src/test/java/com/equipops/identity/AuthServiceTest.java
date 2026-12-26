package com.equipops.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import com.equipops.shared.audit.AuditEntry;
import com.equipops.shared.security.InMemorySessionRepository;
import com.equipops.shared.security.Role;
import com.equipops.shared.security.SessionIdGenerator;
import com.equipops.shared.security.SessionSecuritySettings;
import com.equipops.shared.security.SessionService;
import com.equipops.shared.web.ApiException;
import com.equipops.shared.web.TraceIdFilter;
import com.equipops.testsupport.InMemoryUserRepository;
import com.equipops.testsupport.MutableClock;
import com.equipops.testsupport.RecordingAuditRecorder;

import tools.jackson.databind.json.JsonMapper;

class AuthServiceTest {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");
    private static final String PASSWORD = "DemoPass123";
    private static final String WRONG_PASSWORD = "WrongPass123";
    private static final String IP = "10.0.0.1";

    private MutableClock clock;
    private InMemoryUserRepository users;
    private RecordingAuditRecorder audits;
    private InMemorySessionRepository sessions;
    private SessionService sessionService;
    private AuthService authService;
    private long userId;

    @BeforeEach
    void setUp() {
        clock = new MutableClock(T0, ZoneOffset.UTC);
        users = new InMemoryUserRepository();
        audits = new RecordingAuditRecorder();
        sessions = new InMemorySessionRepository();
        SessionSecuritySettings settings = new SessionSecuritySettings(
                "equipops_session", "XSRF-TOKEN", false, Duration.ofMinutes(30), Duration.ofHours(12),
                Duration.ofSeconds(60), Duration.ofDays(7), 500, Duration.ofHours(1),
                Set.of("http://localhost"));
        sessionService = new SessionService(sessions, settings, clock, event -> { });
        LoginTransactionService transactionService = new LoginTransactionService(
                users, audits, new BCryptPasswordEncoder(), sessionService, clock);
        authService = new AuthService(new LoginRateLimiter(clock), transactionService, sessionService, users);
        userId = users.addUser("operator1", "演示操作工", PASSWORD, Role.OPERATOR, "workshop_1", true);
    }

    @AfterEach
    void clearMdc() {
        MDC.remove(TraceIdFilter.TRACE_ID_MDC_KEY);
    }

    @Test
    void successClearsFailuresRefreshesLastLoginAndCreatesServerSession() {
        users.updateLoginFailure(userId, 3, null);

        LoginSuccess success = authService.login("operator1", PASSWORD, IP);
        assertAccountState(userId, 0, null);
        assertThat(users.lastLoginAt(userId)).contains(T0);
        assertThat(audits.entries()).isEmpty();
        assertThat(success.user().displayName()).isEqualTo("演示操作工");

        String raw = success.sessionId();
        assertThat(raw).matches("^[A-Za-z0-9_-]{43}$");
        assertThat(raw).doesNotContain(PASSWORD).doesNotContain("$2a$");
        String hash = SessionIdGenerator.hash(raw);
        var record = sessions.findByHash(hash).orElseThrow();
        assertThat(record.userId()).isEqualTo(userId);
        assertThat(record.createdAt()).isEqualTo(T0);
        assertThat(record.idleExpiresAt()).isEqualTo(T0.plus(Duration.ofMinutes(30)));
        assertThat(record.expiresAt()).isEqualTo(T0.plus(Duration.ofHours(12)));
        assertThat(record.revokedAt()).isNull();
        assertThat(sessions.findByHash(raw)).isEmpty();

        var principal = sessionService.authenticate(raw, false).orElseThrow();
        assertThat(principal.userId()).isEqualTo(userId);
        assertThat(principal.role()).isEqualTo("operator");
        assertThat(principal.sessionHash()).isEqualTo(hash);
    }

    @Test
    void loginReplacesPresentedOldSession() {
        LoginSuccess first = authService.login("operator1", PASSWORD, IP);
        String firstHash = SessionIdGenerator.hash(first.sessionId());

        LoginSuccess second = authService.login("operator1", PASSWORD, IP, first.sessionId());

        assertThat(sessions.findByHash(firstHash).orElseThrow().revokedAt()).isEqualTo(T0);
        assertThat(sessions.findByHash(firstHash).orElseThrow().revokeReason()).isEqualTo("replaced_by_login");
        assertThat(sessionService.authenticate(first.sessionId(), false)).isEmpty();
        assertThat(sessionService.authenticate(second.sessionId(), false)).isPresent();
    }

    @Test
    void failuresOneThroughFourReturn401AndFifthStillReturns401ButLocksForFifteenMinutes() {
        for (int attempt = 1; attempt <= 4; attempt++) {
            ApiException error = assertLoginFails("operator1", WRONG_PASSWORD);
            assertThat(error).extracting(ApiException::status, ApiException::code)
                    .containsExactly(HttpStatus.UNAUTHORIZED, "AUTH_INVALID_CREDENTIALS");
            assertAccountState(userId, attempt, null);
        }

        ApiException fifth = assertLoginFails("operator1", WRONG_PASSWORD);
        assertThat(fifth).extracting(ApiException::status, ApiException::code)
                .containsExactly(HttpStatus.UNAUTHORIZED, "AUTH_INVALID_CREDENTIALS");
        assertAccountState(userId, 5, T0.plus(Duration.ofMinutes(15)));
        assertThat(audits.entries()).hasSize(5);

        AuditEntry fifthAudit = audits.entries().get(4);
        assertThat(fifthAudit).extracting(AuditEntry::action, AuditEntry::objectType, AuditEntry::objectId)
                .containsExactly("auth.login_failed", "user", userId);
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
        assertThat(locked).extracting(ApiException::status, ApiException::code, ApiException::retryAfterSeconds)
                .containsExactly(HttpStatus.TOO_MANY_REQUESTS, "AUTH_ACCOUNT_LOCKED", 900L);
        assertAccountState(userId, 5, T0.plus(Duration.ofMinutes(15)));
        assertThat(audits.entries().getLast().after())
                .containsEntry("reason", "account_locked")
                .containsEntry("failed_login_count", 5)
                .containsEntry("locked_until", "2026-12-17T01:15:00Z");

        clock.advance(Duration.ofMinutes(1));
        ApiException stillLocked = assertLoginFails("operator1", WRONG_PASSWORD);
        assertThat(stillLocked).extracting(ApiException::code, ApiException::retryAfterSeconds)
                .containsExactly("AUTH_ACCOUNT_LOCKED", 840L);
    }

    @Test
    void lockExpiryStartsANewRoundForFailureAndSuccess() {
        failTimes(5);
        clock.advance(Duration.ofMinutes(15));

        ApiException retryAfterExpiry = assertLoginFails("operator1", WRONG_PASSWORD);
        assertThat(retryAfterExpiry).extracting(ApiException::status, ApiException::code)
                .containsExactly(HttpStatus.UNAUTHORIZED, "AUTH_INVALID_CREDENTIALS");
        assertAccountState(userId, 1, null);
        clock.advance(Duration.ofMinutes(15));
        LoginSuccess success = authService.login("operator1", PASSWORD, IP);
        assertThat(success.sessionId()).isNotBlank();
        assertAccountState(userId, 0, null);
    }

    @Test
    void lockExpiryFollowedBySuccessClearsExpiredLock() {
        failTimes(5);
        clock.advance(Duration.ofSeconds(901));

        LoginSuccess success = authService.login("operator1", PASSWORD, IP);

        assertThat(success.sessionId()).isNotBlank();
        assertAccountState(userId, 0, null);
        assertThat(users.lastLoginAt(userId)).contains(T0.plusSeconds(901));
    }

    @Test
    void unknownUserUsesTheSameGenericErrorAndAuditsNullObjectId() {
        ApiException wrongPassword = assertLoginFails("operator1", WRONG_PASSWORD);
        ApiException unknownUser = assertLoginFails("ghost_user", WRONG_PASSWORD);
        assertThat(unknownUser).extracting(ApiException::status, ApiException::code)
                .containsExactly(HttpStatus.UNAUTHORIZED, "AUTH_INVALID_CREDENTIALS");
        assertThat(unknownUser.getMessage()).isEqualTo(wrongPassword.getMessage());
        AuditEntry unknownAudit = audits.entries().getLast();
        assertThat(unknownAudit).extracting(AuditEntry::action, AuditEntry::objectType)
                .containsExactly("auth.login_failed", "user");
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
        assertAccountState(disabledId, 1, null);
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
        assertThat(rateLimited).extracting(ApiException::status, ApiException::code,
                        ApiException::retryAfterSeconds)
                .containsExactly(HttpStatus.TOO_MANY_REQUESTS, "AUTH_RATE_LIMITED", 60L);
        assertThat(audits.entries()).hasSize(auditsBeforeRateLimit);

        clock.advance(Duration.ofMinutes(1));
        ApiException lockedAgain = assertLoginFails("operator1", PASSWORD);
        assertThat(lockedAgain).extracting(ApiException::code, ApiException::retryAfterSeconds)
                .containsExactly("AUTH_ACCOUNT_LOCKED", 840L);
    }

    @Test
    void loginFailureAuditIsRedactedAndUsesTraceIdAndIp() {
        MDC.put(TraceIdFilter.TRACE_ID_MDC_KEY, "trace-auth-0001");

        assertLoginFails("operator1", WRONG_PASSWORD);

        AuditEntry audit = audits.entries().getFirst();
        assertThat(audit).extracting(AuditEntry::actorId, AuditEntry::actorRole, AuditEntry::action,
                        AuditEntry::objectType, AuditEntry::objectId, AuditEntry::traceId,
                        AuditEntry::ip, AuditEntry::createdAt)
                .containsExactly(null, null, "auth.login_failed", "user", userId,
                        "trace-auth-0001", IP, T0);
        assertThat(audit.before()).isEqualTo(Map.of());
        assertThat(audit.after().keySet())
                .containsExactlyInAnyOrder("username", "reason", "failed_login_count", "locked_until");
        JsonMapper mapper = JsonMapper.builder().build();
        String serialized = mapper.writeValueAsString(audit);
        assertThat(serialized).doesNotContain(PASSWORD, WRONG_PASSWORD, "$2a$",
                "password_hash", "token", "eyJ");
    }

    @Test
    void rejectsInvalidLoginInputBeforeTouchingAccountState() {
        for (String[] credentials : new String[][] {
                {"Operator1", PASSWORD},
                {"operator1", "short"}}) {
            assertThatThrownBy(() -> authService.login(credentials[0], credentials[1], IP))
                    .isInstanceOfSatisfying(ApiException.class, exception -> {
                        assertThat(exception.status()).isEqualTo(HttpStatus.BAD_REQUEST);
                        assertThat(exception.code()).isEqualTo("VALIDATION_ERROR");
                    });
        }
        assertThat(users.findById(userId).orElseThrow().failedLoginCount()).isZero();
        assertThat(audits.entries()).isEmpty();
    }

    @Test
    void currentUserReadsCurrentDatabaseRoleWorkshopAndEnabled() {
        LoginSuccess login = authService.login("operator1", PASSWORD, IP);
        SessionIdGenerator.SessionUserPrincipal principal =
                sessionService.authenticate(login.sessionId(), false).orElseThrow();
        CurrentUserProfile profile = authService.currentUser(principal);
        assertThat(profile).extracting(CurrentUserProfile::id, CurrentUserProfile::username,
                        CurrentUserProfile::displayName, CurrentUserProfile::role, CurrentUserProfile::workshop)
                .containsExactly(userId, "operator1", "演示操作工", "operator", "workshop_1");

        users.replaceAccount(userId, Role.SUPERVISOR, "workshop_2", true);
        CurrentUserProfile promoted = authService.currentUser(principal);
        assertThat(promoted.role()).isEqualTo("supervisor");
        assertThat(promoted.workshop()).isEqualTo("workshop_2");

        users.replaceAccount(userId, Role.SUPERVISOR, "workshop_2", false);
        assertThatThrownBy(() -> authService.currentUser(principal))
                .isInstanceOfSatisfying(ApiException.class,
                        exception -> assertThat(exception.status()).isEqualTo(HttpStatus.UNAUTHORIZED));
        assertThatThrownBy(() -> authService.currentUser(null))
                .isInstanceOfSatisfying(ApiException.class,
                        exception -> assertThat(exception.status()).isEqualTo(HttpStatus.UNAUTHORIZED));
    }

    private void assertAccountState(long id, int failedLoginCount, Instant lockedUntil) {
        UserAccount saved = users.findById(id).orElseThrow();
        assertThat(saved.failedLoginCount()).isEqualTo(failedLoginCount);
        assertThat(saved.lockedUntil()).isEqualTo(lockedUntil);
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