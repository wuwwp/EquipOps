package com.equipops.shared.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import javax.crypto.SecretKey;

import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.FactorGrantedAuthority;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;

import com.equipops.shared.config.EquipOpsProperties;
import com.equipops.shared.security.JwtTokenService.IssuedToken;

import com.nimbusds.jwt.SignedJWT;

class JwtSecurityTest {

    private static final Instant T0 = Instant.parse("2026-12-17T01:00:00Z");
    private static final String CURRENT_SECRET = "current-jwt-secret-at-least-32-bytes-long";
    private static final String PREVIOUS_SECRET = "previous-jwt-secret-at-least-32-bytes-long";
    private static final String OTHER_SECRET = "other-jwt-secret-at-least-32-bytes-long-xx";

    private final Clock clock = Clock.fixed(T0, ZoneOffset.UTC);

    @Test
    void issuedTokenIsHs256WithTheFrozenSingularRoleClaims() throws Exception {
        JwtSecurityConfig config = new JwtSecurityConfig();
        JwtKeyRing ring = ring(CURRENT_SECRET, null);
        JwtTokenService service = service(config, ring, clock);

        IssuedToken issued = service.issue(42L, "operator1", "operator", "workshop_1");

        assertThat(issued.issuedAt()).isEqualTo(T0);
        assertThat(issued.expiresAt()).isEqualTo(T0.plusSeconds(1800));
        SignedJWT signed = SignedJWT.parse(issued.value());
        assertThat(signed.getHeader().getAlgorithm().getName()).isEqualTo("HS256");
        assertThat(signed.getJWTClaimsSet().getClaims()).doesNotContainKey("roles");
        assertThat(signed.getJWTClaimsSet().getClaims()).doesNotContainKey("display_name");

        Jwt jwt = decoder(config, ring, clock).decode(issued.value());
        assertThat(jwt.getHeaders()).containsEntry("alg", "HS256");
        assertThat(jwt.getClaimAsString("iss")).isEqualTo("equipops");
        assertThat(jwt.getAudience()).containsExactly("equipops-api");
        assertThat(jwt.getSubject()).isEqualTo("42");
        assertThat(jwt.getClaimAsString("username")).isEqualTo("operator1");
        assertThat(jwt.getClaimAsString("role")).isEqualTo("operator");
        assertThat(jwt.getClaimAsString("workshop")).isEqualTo("workshop_1");
        assertThat(jwt.getIssuedAt()).isEqualTo(T0);
        assertThat(jwt.getExpiresAt()).isEqualTo(T0.plusSeconds(1800));
        assertThat(jwt.getClaims()).doesNotContainKey("roles");
    }

    @Test
    void allFourRolesAreAcceptedAndMappedToUppercaseRoleAndPermissionAuthorities() {
        JwtSecurityConfig config = new JwtSecurityConfig();
        JwtKeyRing ring = ring(CURRENT_SECRET, null);
        JwtTokenService service = service(config, ring, clock);
        JwtDecoder decoder = decoder(config, ring, clock);
        JwtAuthenticationConverter converter = config.jwtAuthenticationConverter();

        for (Role role : Role.values()) {
            Jwt decoded = decoder.decode(service.issue(7L, "user_" + role.code(), role.code(), null).value());
            AbstractAuthenticationToken authentication = converter.convert(decoded);
            assertThat(authentication.getName()).isEqualTo("7");
            Set<String> expectedAuthorities = new HashSet<>();
            expectedAuthorities.add("ROLE_" + role.name());
            RolePermissions.permissions(role).forEach(permission -> expectedAuthorities.add(permission.code()));
            assertThat(authentication.getAuthorities().stream()
                    .filter(FactorGrantedAuthority.class::isInstance)
                    .map(GrantedAuthority::getAuthority)
                    .toList())
                    .as("Spring Security adds its bearer factor marker")
                    .containsExactly("FACTOR_BEARER");
            List<String> actualAuthorities = authentication.getAuthorities().stream()
                    .filter(authority -> !(authority instanceof FactorGrantedAuthority))
                    .map(GrantedAuthority::getAuthority)
                    .toList();
            assertThat(actualAuthorities)
                    .as("authorities for %s must include only ROLE_ and approved permissions", role)
                    .containsExactlyInAnyOrderElementsOf(expectedAuthorities);
        }
    }

    @Test
    void decoderRejectsExpiredTamperedWrongKeyWrongIssuerAndWrongAudienceTokens() {
        JwtSecurityConfig config = new JwtSecurityConfig();
        JwtKeyRing ring = ring(CURRENT_SECRET, null);
        JwtDecoder decoder = decoder(config, ring, clock);
        SecretKey key = ring.current();

        String valid = encode(key, validClaims(T0).build()).getTokenValue();
        assertThat(decoder.decode(valid).getSubject()).isEqualTo("7");

        String tampered = valid.substring(0, valid.length() - 1)
                + (valid.endsWith("a") ? "b" : "a");
        assertRejected(decoder, tampered);

        String otherKeyToken = encode(JwtKeyRing.secretKey(OTHER_SECRET, "OTHER"), validClaims(T0).build()).getTokenValue();
        assertRejected(decoder, otherKeyToken);

        String wrongIssuer = encode(key, validClaims(T0).issuer("someone-else").build()).getTokenValue();
        assertRejected(decoder, wrongIssuer);

        String wrongAudience = encode(key, validClaims(T0).audience(List.of("other-api")).build()).getTokenValue();
        assertRejected(decoder, wrongAudience);

        String audienceArrayWithRequired = encode(key,
                validClaims(T0).audience(List.of("other-api", "equipops-api")).build()).getTokenValue();
        assertThat(decoder.decode(audienceArrayWithRequired).getSubject()).isEqualTo("7");

        String expiredBeyondSkew = encode(key,
                validClaims(T0.minusSeconds(3600)).expiresAt(T0.minusSeconds(61)).build()).getTokenValue();
        assertRejected(decoder, expiredBeyondSkew);

        String expiredWithinSkew = encode(key,
                validClaims(T0.minusSeconds(3600)).expiresAt(T0.minusSeconds(30)).build()).getTokenValue();
        assertThat(decoder.decode(expiredWithinSkew).getSubject()).isEqualTo("7");
    }

    @Test
    void decoderRejectsMissingOrUnknownRolesAndInvalidRequiredClaims() {
        JwtSecurityConfig config = new JwtSecurityConfig();
        JwtKeyRing ring = ring(CURRENT_SECRET, null);
        JwtDecoder decoder = decoder(config, ring, clock);
        SecretKey key = ring.current();

        JwtClaimsSet.Builder withoutRole = baseClaims()
                .claim("username", "operator1")
                .claim("workshop", "workshop_1");
        assertRejected(decoder, key, withoutRole.build());

        JwtClaimsSet.Builder onlyPluralRoles = baseClaims()
                .claim("username", "operator1")
                .claim("roles", List.of("operator"))
                .claim("workshop", "workshop_1");
        assertRejected(decoder, key, onlyPluralRoles.build());

        assertRejected(decoder, key, validClaims(T0).claim("role", "admin").build());
        assertRejected(decoder, key, validClaims(T0).claim("role", List.of("operator")).build());
        assertRejected(decoder, key, validClaims(T0).subject("not-a-number").build());

        JwtClaimsSet.Builder withoutUsername = baseClaims()
                .claim("role", "operator")
                .claim("workshop", "workshop_1");
        assertRejected(decoder, key, withoutUsername.build());

        assertRejected(decoder, key, validClaims(T0).claim("workshop", List.of("workshop_1")).build());

        JwtClaimsSet.Builder withoutExpiry = JwtClaimsSet.builder()
                .issuer("equipops")
                .audience(List.of("equipops-api"))
                .subject("7")
                .issuedAt(T0)
                .claim("username", "operator1")
                .claim("role", "operator")
                .claim("workshop", "workshop_1");
        assertRejected(decoder, key, withoutExpiry.build());
    }

    @Test
    void rotationAcceptsOldTokenWhilePreviousSecretConfiguredAndRejectsAfterRemoval() {
        JwtSecurityConfig config = new JwtSecurityConfig();
        JwtTokenService oldSigner = service(config, ring(PREVIOUS_SECRET, null), clock);
        JwtTokenService newSigner = service(config, ring(CURRENT_SECRET, PREVIOUS_SECRET), clock);

        String oldToken = oldSigner.issue(8L, "operator1", "operator", "workshop_1").value();
        JwtDecoder duringRotation = decoder(config, ring(CURRENT_SECRET, PREVIOUS_SECRET), clock);
        assertThat(duringRotation.decode(oldToken).getSubject()).isEqualTo("8");

        String newToken = newSigner.issue(8L, "operator1", "operator", "workshop_1").value();
        assertThat(duringRotation.decode(newToken).getSubject()).isEqualTo("8");

        JwtDecoder afterRotation = decoder(config, ring(CURRENT_SECRET, null), clock);
        assertRejected(afterRotation, oldToken);
        assertThat(afterRotation.decode(newToken).getSubject()).isEqualTo("8");
    }

    @Test
    void secretValidationFailsFastForMissingOrShortSecrets() {
        assertThatThrownBy(() -> JwtKeyRing.from(null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("JWT_SECRET");
        assertThatThrownBy(() -> JwtKeyRing.from(new EquipOpsProperties.Auth("", null)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("JWT_SECRET");
        assertThatThrownBy(() -> JwtKeyRing.from(new EquipOpsProperties.Auth("short-secret", null)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("at least 32 bytes");
        assertThatThrownBy(() -> JwtKeyRing.from(new EquipOpsProperties.Auth(CURRENT_SECRET, "short")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("JWT_SECRET_PREVIOUS");

        JwtKeyRing valid = JwtKeyRing.from(new EquipOpsProperties.Auth(CURRENT_SECRET, "  "));
        assertThat(valid.verificationKeys()).hasSize(1);
        assertThat(valid.verificationKeys().getFirst().getEncoded()).hasSizeGreaterThanOrEqualTo(32);
    }

    private static JwtKeyRing ring(String current, String previous) {
        return JwtKeyRing.from(new EquipOpsProperties.Auth(current, previous));
    }

    private static JwtTokenService service(JwtSecurityConfig config, JwtKeyRing ring, Clock clock) {
        return config.jwtTokenService(config.jwtEncoder(ring), clock);
    }

    private static JwtDecoder decoder(JwtSecurityConfig config, JwtKeyRing ring, Clock clock) {
        return config.jwtDecoder(ring, clock);
    }

    private static Jwt encode(SecretKey key, JwtClaimsSet claims) {
        JwtEncoder encoder = NimbusJwtEncoder.withSecretKey(key).algorithm(MacAlgorithm.HS256).build();
        return encoder.encode(JwtEncoderParameters.from(claims));
    }

    private static JwtClaimsSet.Builder baseClaims() {
        return JwtClaimsSet.builder()
                .issuer("equipops")
                .audience(List.of("equipops-api"))
                .subject("7")
                .issuedAt(T0)
                .expiresAt(T0.plusSeconds(1800));
    }

    private static JwtClaimsSet.Builder validClaims(Instant issuedAt) {
        return baseClaims()
                .issuedAt(issuedAt)
                .expiresAt(T0.plusSeconds(1800))
                .claim("username", "operator1")
                .claim("role", "operator")
                .claim("workshop", "workshop_1");
    }

    private static void assertRejected(JwtDecoder decoder, String token) {
        assertThatThrownBy(() -> decoder.decode(token)).isInstanceOf(JwtException.class);
    }

    private static void assertRejected(JwtDecoder decoder, SecretKey key, JwtClaimsSet claims) {
        assertRejected(decoder, encode(key, claims).getTokenValue());
    }
}
