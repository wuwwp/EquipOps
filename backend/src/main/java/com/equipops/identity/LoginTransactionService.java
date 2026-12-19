package com.equipops.identity;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.equipops.shared.audit.AuditEntry;
import com.equipops.shared.audit.AuditRecorder;
import com.equipops.shared.security.JwtTokenService;
import com.equipops.shared.security.JwtTokenService.IssuedToken;
import com.equipops.shared.web.TraceIdFilter;

/**
 * Login state transition and audit in one transaction. Failure outcomes are
 * returned instead of thrown so that the failed-count update and audit row
 * commit before the controller emits 401/429.
 */
@Service
public class LoginTransactionService {

    private static final int LOCK_THRESHOLD = 5;
    private static final Duration LOCK_DURATION = Duration.ofMinutes(15);
    private static final String ACTION_LOGIN_FAILED = "auth.login_failed";
    private static final String OBJECT_TYPE_USER = "user";
    private static final String REASON_INVALID_CREDENTIALS = "invalid_credentials";
    private static final String REASON_ACCOUNT_LOCKED = "account_locked";
    // Valid BCrypt hash used only to equalize timing when the username does not exist.
    private static final String DUMMY_BCRYPT_HASH =
            "$2a$10$N9qo8uLOickgx2ZMRZoMyeIjZAgcfl7p92ldGxad68LJZdL17lhWy";

    private final UserRepository userRepository;
    private final AuditRecorder auditRecorder;
    private final PasswordEncoder passwordEncoder;
    private final JwtTokenService jwtTokenService;
    private final Clock clock;

    public LoginTransactionService(UserRepository userRepository,
                                   AuditRecorder auditRecorder,
                                   PasswordEncoder passwordEncoder,
                                   JwtTokenService jwtTokenService,
                                   Clock clock) {
        this.userRepository = userRepository;
        this.auditRecorder = auditRecorder;
        this.passwordEncoder = passwordEncoder;
        this.jwtTokenService = jwtTokenService;
        this.clock = clock;
    }

    @Transactional
    public LoginOutcome attempt(String username, String rawPassword, String ip) {
        Instant now = clock.instant().truncatedTo(ChronoUnit.MILLIS);
        String traceId = TraceIdFilter.currentTraceId();
        Optional<UserAccount> found = userRepository.findByUsernameForUpdate(username);
        if (found.isEmpty()) {
            passwordEncoder.matches(rawPassword, DUMMY_BCRYPT_HASH);
            recordLoginFailure(null, username, REASON_INVALID_CREDENTIALS, null, null, traceId, ip, now);
            return LoginOutcome.invalidCredentials();
        }

        UserAccount user = found.get();
        if (user.isLockedAt(now)) {
            long retryAfter = retryAfterSeconds(now, user.lockedUntil());
            recordLoginFailure(user.id(), username, REASON_ACCOUNT_LOCKED,
                    user.failedLoginCount(), user.lockedUntil(), traceId, ip, now);
            return LoginOutcome.accountLocked(retryAfter);
        }

        int baseFailures = user.lockedUntil() != null ? 0 : user.failedLoginCount();
        boolean passwordMatches = passwordEncoder.matches(rawPassword, user.passwordHash());
        if (!passwordMatches || !user.enabled()) {
            int newCount = baseFailures + 1;
            Instant newLockedUntil = newCount >= LOCK_THRESHOLD ? now.plus(LOCK_DURATION) : null;
            userRepository.updateLoginFailure(user.id(), newCount, newLockedUntil);
            recordLoginFailure(user.id(), username, REASON_INVALID_CREDENTIALS,
                    newCount, newLockedUntil, traceId, ip, now);
            return LoginOutcome.invalidCredentials();
        }

        userRepository.updateLoginSuccess(user.id(), now);
        IssuedToken token = jwtTokenService.issue(
                user.id(), user.username(), user.role().code(), user.workshop());
        return LoginOutcome.success(token, user);
    }

    private void recordLoginFailure(Long userId, String username, String reason,
                                    Integer failedLoginCount, Instant lockedUntil,
                                    String traceId, String ip, Instant now) {
        Map<String, Object> after = new LinkedHashMap<>();
        after.put("username", username);
        after.put("reason", reason);
        after.put("failed_login_count", failedLoginCount);
        after.put("locked_until", lockedUntil == null ? null : lockedUntil.toString());
        auditRecorder.record(new AuditEntry(
                null,
                null,
                ACTION_LOGIN_FAILED,
                OBJECT_TYPE_USER,
                userId,
                Map.of(),
                after,
                traceId,
                ip,
                now));
    }

    private static long retryAfterSeconds(Instant now, Instant lockedUntil) {
        long remainingMillis = Math.max(1, Duration.between(now, lockedUntil).toMillis());
        return (remainingMillis + 999) / 1000;
    }
}
