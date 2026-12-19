package com.equipops.shared.idempotency;

import com.equipops.shared.canonical.HashService;

/**
 * A JSON write request in the shape needed for idempotency scoping and
 * request_hash computation. endpoint is METHOD + route template; path is the
 * actual request path including concrete resource ids and excluding query.
 */
public record IdempotencyRequest(
        long actorId,
        String endpoint,
        String idempotencyKey,
        String method,
        String path,
        String query,
        String jsonBody) {

    public String requestHash() {
        return HashService.requestHash(method, path, query, jsonBody);
    }
}
