package com.equipops.identity;

import java.util.regex.Pattern;

import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;

import com.equipops.shared.security.JwtClaims;
import com.equipops.shared.web.ApiException;

@Service
public class AuthService {

    private static final Pattern USERNAME_PATTERN = Pattern.compile("^[a-z0-9_]{3,32}$");
    private static final int MIN_PASSWORD_LENGTH = 8;

    private final LoginRateLimiter rateLimiter;
    private final LoginTransactionService loginTransactionService;
    private final UserRepository userRepository;

    public AuthService(LoginRateLimiter rateLimiter,
                       LoginTransactionService loginTransactionService,
                       UserRepository userRepository) {
        this.rateLimiter = rateLimiter;
        this.loginTransactionService = loginTransactionService;
        this.userRepository = userRepository;
    }

    public LoginSuccess login(String username, String password, String ip) {
        validateLoginRequest(username, password);
        LoginRateLimiter.RateLimitResult rateLimit = rateLimiter.tryAcquire(username, ip);
        if (!rateLimit.allowed()) {
            throw ApiException.tooManyRequests(
                    "AUTH_RATE_LIMITED", "登录尝试过于频繁，请稍后重试", rateLimit.retryAfterSeconds());
        }

        LoginOutcome outcome = loginTransactionService.attempt(username, password, ip);
        return switch (outcome.status()) {
            case SUCCESS -> new LoginSuccess(outcome.token(), outcome.user());
            case INVALID_CREDENTIALS -> throw ApiException.unauthorized("用户名或密码错误");
            case ACCOUNT_LOCKED -> throw ApiException.tooManyRequests(
                    "AUTH_ACCOUNT_LOCKED", "账号已锁定，请稍后重试", outcome.retryAfterSeconds());
        };
    }

    public CurrentUserProfile currentUser(Jwt jwt) {
        if (jwt == null || jwt.getSubject() == null) {
            throw ApiException.unauthorized("未登录或登录已失效");
        }
        long userId;
        try {
            userId = Long.parseLong(jwt.getSubject());
        } catch (NumberFormatException exception) {
            throw ApiException.unauthorized("未登录或登录已失效");
        }
        UserAccount user = userRepository.findById(userId)
                .orElseThrow(() -> ApiException.unauthorized("未登录或登录已失效"));
        String username = jwt.getClaimAsString(JwtClaims.USERNAME);
        String role = jwt.getClaimAsString(JwtClaims.ROLE);
        String workshop = jwt.getClaimAsString(JwtClaims.WORKSHOP);
        return new CurrentUserProfile(user.id(), username, user.displayName(), role, workshop);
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
