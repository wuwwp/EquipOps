package com.equipops.shared.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.Principal;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.regex.Pattern;

/**
 * Opaque session identifier generation and hashing. Raw ids are 32 random
 * bytes encoded as 43-char base64url without padding; only the lowercase hex
 * SHA-256 hash is persisted or indexed.
 */
public final class SessionIdGenerator {

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Pattern RAW_ID = Pattern.compile("^[A-Za-z0-9_-]{43}$");
    private static final Pattern HASH = Pattern.compile("^[0-9a-f]{64}$");

    private SessionIdGenerator() {
    }

    public static String generate() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    public static boolean isValidRawId(String rawId) {
        return rawId != null && RAW_ID.matcher(rawId).matches();
    }

    public static boolean isValidHash(String hash) {
        return hash != null && HASH.matcher(hash).matches();
    }

    public static String hash(String rawId) {
        if (!isValidRawId(rawId)) {
            throw new IllegalArgumentException("Invalid raw session id");
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(rawId.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 unavailable", exception);
        }
    }

    /**
     * Authenticated request principal reconstructed from the current database
     * session and user rows. It intentionally carries no credential material.
     */
    public record SessionUserPrincipal(
            long userId,
            String username,
            String displayName,
            String role,
            String workshop,
            String sessionHash) implements Principal {

        @Override
        public String getName() {
            return Long.toString(userId);
        }

        public boolean hasRole(Role expected) {
            return role != null && role.equals(expected.code());
        }
    }

    /** Implementation of Principal exposed to Spring Security consumers. */
    public static SessionUserPrincipal principal(long userId, String username, String displayName,
                                                 Role role, String workshop, String sessionHash) {
        return new SessionUserPrincipal(
                userId, username, displayName, role.code(), workshop, sessionHash);
    }
}