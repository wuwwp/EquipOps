package com.equipops.identity;

import java.util.regex.Pattern;

import org.springframework.stereotype.Service;

import com.equipops.shared.security.SessionIdGenerator.SessionUserPrincipal;
import com.equipops.shared.security.SessionService;
import com.equipops.shared.web.ApiException;

@Service
public class AuthService {

    private static final Pattern USERNAME_PATTERN = Pattern.compile("^[a-z0-9_]{3,32}$");
    private static final int MIN_PASSWORD_LENGTH = 8;

    private final LoginRateLimiter rateLimiter;
    private final LoginTransactionService loginTransactionService;
    private final SessionService sessionService;
    private final UserRepository userRepository;

    public AuthService(LoginRateLimiter rateLimiter,
                       LoginTransactionService loginTransactionService,
                       SessionService sessionService,
                       UserRepository userRepository) {
        this.rateLimiter = rateLimiter;
        this.loginTransactionService = loginTransactionService;
        this.sessionService = sessionService;
        this.userRepository = userRepository;
    }

    public LoginSuccess login(String username, String password, String ip) {
        return login(username, password, ip, null);
    }

    public LoginSuccess login(String username, String password, String ip, String oldRawSessionId) {
        validateLoginRequest(username, password);
        LoginRateLimiter.RateLimitResult rateLimit = rateLimiter.tryAcquire(username, ip);
        if (!rateLimit.allowed()) {
            throw ApiException.tooManyRequests(
                    "AUTH_RATE_LIMITED", "登录尝试过于频繁，请稍后重试", rateLimit.retryAfterSeconds());
        }

        LoginOutcome outcome = loginTransactionService.attempt(username, password, ip, oldRawSessionId);
        return switch (outcome.status()) {
            case SUCCESS -> new LoginSuccess(outcome.sessionId(), outcome.user());
            case INVALID_CREDENTIALS -> throw ApiException.unauthorized("用户名或密码错误");
            case ACCOUNT_LOCKED -> throw ApiException.tooManyRequests(
                    "AUTH_ACCOUNT_LOCKED", "账号已锁定，请稍后重试", outcome.retryAfterSeconds());
        };
    }

    public void logout(String rawSessionId) {
        sessionService.logout(rawSessionId);
    }

    /**
     * Returns the profile from current database state, never from stale
     * request claims, so role/workshop/display changes apply immediately.
     */
    public CurrentUserProfile currentUser(SessionUserPrincipal principal) {
        if (principal == null) {
            throw ApiException.unauthorized("未登录或登录已失效");
        }
        UserAccount user = userRepository.findById(principal.userId())
                .filter(UserAccount::enabled)
                .orElseThrow(() -> ApiException.unauthorized("未登录或登录已失效"));
        return new CurrentUserProfile(
                user.id(),
                user.username(),
                user.displayName(),
                user.role().code(),
                user.workshop());
    }

    private static void validateLoginRequest(String username, String password) {
        if (username == null || !USERNAME_PATTERN.matcher(username).matches()) {
            throw ApiException.badRequest("登录请求参数不合法");
        }
        if (password == null || password.length() < MIN_PASSWORD_LENGTH) {
            throw ApiException.badRequest("登录请求参数不合法");
        }
    }
}