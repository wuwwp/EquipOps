package com.equipops.shared.security;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;

import com.equipops.shared.config.EquipOpsProperties;

/**
 * Validated HS256 signing key ring. Secrets are UTF-8 text read from
 * JWT_SECRET / JWT_SECRET_PREVIOUS and must each be at least 32 bytes.
 */
public record JwtKeyRing(SecretKey current, SecretKey previous) {

    private static final int MIN_SECRET_BYTES = 32;
    private static final String HMAC_ALGORITHM = "HmacSHA256";

    public static JwtKeyRing from(EquipOpsProperties.Auth auth) {
        if (auth == null) {
            throw new IllegalStateException("JWT_SECRET must be set");
        }
        SecretKey current = secretKey(auth.jwtSecret(), "JWT_SECRET");
        SecretKey previous = null;
        if (auth.jwtSecretPrevious() != null && !auth.jwtSecretPrevious().isBlank()) {
            previous = secretKey(auth.jwtSecretPrevious(), "JWT_SECRET_PREVIOUS");
        }
        return new JwtKeyRing(current, previous);
    }

    public static SecretKey secretKey(String rawSecret, String propertyName) {
        if (rawSecret == null || rawSecret.isBlank()) {
            throw new IllegalStateException(propertyName + " must be set");
        }
        byte[] bytes = rawSecret.getBytes(StandardCharsets.UTF_8);
        if (bytes.length < MIN_SECRET_BYTES) {
            throw new IllegalStateException(propertyName + " must be at least 32 bytes");
        }
        return new SecretKeySpec(bytes, HMAC_ALGORITHM);
    }

    public List<SecretKey> verificationKeys() {
        List<SecretKey> keys = new ArrayList<>();
        keys.add(current);
        if (previous != null && !Arrays.equals(current.getEncoded(), previous.getEncoded())) {
            keys.add(previous);
        }
        return List.copyOf(keys);
    }
}
