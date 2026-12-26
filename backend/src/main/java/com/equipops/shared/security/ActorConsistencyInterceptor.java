package com.equipops.shared.security;

import java.util.regex.Pattern;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.HandlerMapping;

import com.equipops.shared.security.SessionIdGenerator.SessionUserPrincipal;
import com.equipops.shared.web.ApiException;

/**
 * Executes before controllers and idempotency claim/replay: every business
 * write must carry the actor id the page captured, and it must equal the
 * authenticated session user. This prevents cross-tab account switches from
 * submitting a write as a different identity.
 */
@Component
public class ActorConsistencyInterceptor implements HandlerInterceptor {

    private static final Pattern POSITIVE_ID = Pattern.compile("^[1-9][0-9]{0,18}$");

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        if (!(handler instanceof HandlerMethod)) {
            return true;
        }
        Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        if (pattern == null) {
            return true;
        }
        String routePattern = pattern instanceof org.springframework.web.util.pattern.PathPattern pathPattern
                ? pathPattern.getPatternString()
                : pattern.toString();
        if (!SecurityRequestMatchers.isBusinessWriteRoute(request.getMethod(), routePattern)) {
            return true;
        }
        String rawActor = request.getHeader(SessionSecuritySettings.ACTOR_HEADER_NAME);
        if (rawActor == null || !POSITIVE_ID.matcher(rawActor).matches()) {
            throw ApiException.badRequest("请求参数不合法");
        }
        long expectedActorId;
        try {
            expectedActorId = Long.parseLong(rawActor);
        } catch (NumberFormatException exception) {
            throw ApiException.badRequest("请求参数不合法");
        }
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !(authentication.getPrincipal() instanceof SessionUserPrincipal principal)) {
            throw ApiException.unauthorized("未登录或登录已失效");
        }
        if (principal.userId() != expectedActorId) {
            throw ApiException.forbiddenWithReason("ACTOR_MISMATCH", "当前登录身份已变化，请重试");
        }
        return true;
    }
}