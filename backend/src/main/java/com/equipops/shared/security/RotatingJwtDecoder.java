package com.equipops.shared.security;

import java.util.List;

import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtException;

/**
 * Tries each Nimbus decoder in order. All keys use the same token
 * validators, so a token is accepted only if one key verifies it and every
 * claim validation passes.
 */
public final class RotatingJwtDecoder implements JwtDecoder {

    private final List<JwtDecoder> decoders;

    public RotatingJwtDecoder(List<JwtDecoder> decoders) {
        if (decoders == null || decoders.isEmpty()) {
            throw new IllegalArgumentException("At least one JWT decoder is required");
        }
        this.decoders = List.copyOf(decoders);
    }

    @Override
    public Jwt decode(String token) throws JwtException {
        if (token == null || token.isBlank()) {
            throw new BadJwtException("JWT must not be blank");
        }
        JwtException lastFailure = null;
        for (JwtDecoder decoder : decoders) {
            try {
                return decoder.decode(token);
            } catch (JwtException exception) {
                lastFailure = exception;
            }
        }
        throw lastFailure == null ? new BadJwtException("JWT validation failed") : lastFailure;
    }
}
