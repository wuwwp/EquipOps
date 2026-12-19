package com.equipops.shared.security;

import java.time.Duration;

/**
 * Frozen phase 1 JWT claim names and token lifetime.
 */
public final class JwtClaims {

    public static final String ISSUER = "equipops";
    public static final String AUDIENCE = "equipops-api";
    public static final String ROLE = "role";
    public static final String USERNAME = "username";
    public static final String WORKSHOP = "workshop";
    public static final Duration TOKEN_TTL = Duration.ofMinutes(30);
    public static final Duration CLOCK_SKEW = Duration.ofSeconds(60);

    private JwtClaims() {
    }
}
