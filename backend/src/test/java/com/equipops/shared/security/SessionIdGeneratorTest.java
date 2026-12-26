package com.equipops.shared.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

import org.junit.jupiter.api.Test;

import com.equipops.shared.security.SessionIdGenerator.SessionUserPrincipal;

class SessionIdGeneratorTest {

    @Test
    void generates43CharBase64UrlIdsWithFullEntropyAndNoPadding() {
        String first = SessionIdGenerator.generate();
        String second = SessionIdGenerator.generate();

        assertThat(first).matches("^[A-Za-z0-9_-]{43}$").isNotEqualTo(second);
        assertThat(SessionIdGenerator.isValidRawId(first)).isTrue();
        assertThat(SessionIdGenerator.isValidRawId(null)).isFalse();
        assertThat(SessionIdGenerator.isValidRawId("short")).isFalse();
        assertThat(SessionIdGenerator.isValidRawId(first + "=")).isFalse();
        assertThat(SessionIdGenerator.isValidRawId("+" + first.substring(1))).isFalse();
    }

    @Test
    void hashesWithLowercaseSha256HexAndRejectsMalformedRawIds() throws Exception {
        String raw = SessionIdGenerator.generate();
        String expected = HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.US_ASCII)));

        assertThat(SessionIdGenerator.hash(raw)).isEqualTo(expected).hasSize(64);
        assertThat(SessionIdGenerator.isValidHash(expected)).isTrue();
        assertThat(SessionIdGenerator.isValidHash(expected.toUpperCase())).isFalse();
        assertThat(SessionIdGenerator.isValidHash("abc")).isFalse();
        assertThatThrownBy(() -> SessionIdGenerator.hash("not-valid"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void principalCarriesIdentityAndSessionHashButNoCredentialMaterial() {
        SessionUserPrincipal principal = SessionIdGenerator.principal(
                7L, "operator1", "演示操作工", Role.OPERATOR, "workshop_1", "a".repeat(64));

        assertThat(principal.getName()).isEqualTo("7");
        assertThat(principal.userId()).isEqualTo(7L);
        assertThat(principal.username()).isEqualTo("operator1");
        assertThat(principal.displayName()).isEqualTo("演示操作工");
        assertThat(principal.role()).isEqualTo("operator");
        assertThat(principal.workshop()).isEqualTo("workshop_1");
        assertThat(principal.sessionHash()).isEqualTo("a".repeat(64));
        assertThat(principal.hasRole(Role.OPERATOR)).isTrue();
        assertThat(principal.hasRole(Role.SUPERVISOR)).isFalse();
    }
}