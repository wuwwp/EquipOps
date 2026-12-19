package com.equipops.shared.security;

import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;

/**
 * Issues the phase 1 HS256 access token with the frozen claim set.
 */
public class JwtTokenService {

    private final JwtEncoder encoder;
    private final Clock clock;

    public JwtTokenService(JwtEncoder encoder, Clock clock) {
        this.encoder = encoder;
        this.clock = clock;
    }

    public IssuedToken issue(long userId, String username, String roleCode, String workshop) {
        if (Role.fromClaim(roleCode).isEmpty()) {
            throw new IllegalArgumentException("Unsupported role claim");
        }
        Instant issuedAt = clock.instant().truncatedTo(ChronoUnit.SECONDS);
        Instant expiresAt = issuedAt.plus(JwtClaims.TOKEN_TTL);
        JwtClaimsSet.Builder claimsBuilder = JwtClaimsSet.builder()
                .issuer(JwtClaims.ISSUER)
                .audience(List.of(JwtClaims.AUDIENCE))
                .subject(Long.toString(userId))
                .issuedAt(issuedAt)
                .expiresAt(expiresAt)
                .claim(JwtClaims.USERNAME, username)
                .claim(JwtClaims.ROLE, roleCode);
        if (workshop != null) {
            claimsBuilder.claim(JwtClaims.WORKSHOP, workshop);
        }
        JwtClaimsSet claims = claimsBuilder.build();
        Jwt jwt = encoder.encode(JwtEncoderParameters.from(claims));
        return new IssuedToken(jwt.getTokenValue(), issuedAt, expiresAt);
    }

    public record IssuedToken(String value, Instant issuedAt, Instant expiresAt) {
    }
}
