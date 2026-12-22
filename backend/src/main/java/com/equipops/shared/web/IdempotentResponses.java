package com.equipops.shared.web;

import org.springframework.http.ResponseEntity;

import com.equipops.shared.idempotency.IdempotencyResult;

/**
 * Builds the HTTP response for an idempotent command result: status, replay
 * headers and body. Controllers keep their own routing, validation and audit
 * behaviour.
 */
public final class IdempotentResponses {

    private IdempotentResponses() {
    }

    public static <T> ResponseEntity<T> toResponse(IdempotencyResult<T> result) {
        ResponseEntity.BodyBuilder builder = ResponseEntity.status(result.status());
        result.headers().forEach(builder::header);
        return builder.body(result.body());
    }
}
