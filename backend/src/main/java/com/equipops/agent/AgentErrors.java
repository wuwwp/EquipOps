package com.equipops.agent;

import java.util.Map;

import org.springframework.http.HttpStatus;

import com.equipops.shared.web.ApiException;

final class AgentErrors {

    private AgentErrors() {
    }

    static ApiException invalidTransition() {
        return new ApiException(HttpStatus.CONFLICT, "INVALID_TRANSITION",
                "当前工单状态不允许执行该操作", Map.of(), null);
    }

    static ApiException conflict(String code, String message) {
        return new ApiException(HttpStatus.CONFLICT, code, message, Map.of(), null);
    }

    static ApiException ownerLost() {
        return conflict("IDEMPOTENCY_OWNER_LOST", "幂等记录所有权已失效");
    }

    static ApiException notFound() {
        return ApiException.notFound("资源不存在");
    }

    static ApiException outOfScope() {
        return ApiException.outOfScope("资源不存在");
    }
}