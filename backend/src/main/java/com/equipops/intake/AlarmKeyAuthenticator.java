package com.equipops.intake;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;

import org.springframework.stereotype.Component;

import com.equipops.shared.config.EquipOpsProperties;

/**
 * Constant-time X-Alarm-Key verification with ALARM_API_KEY rotation support.
 * Empty configured keys are ignored so the alarm endpoint remains closed by
 * default when no key is configured.
 */
@Component
public class AlarmKeyAuthenticator {

    private final List<byte[]> keyDigests;

    public AlarmKeyAuthenticator(EquipOpsProperties properties) {
        List<byte[]> digests = new ArrayList<>();
        if (properties != null && properties.alarm() != null) {
            addIfPresent(digests, properties.alarm().apiKey());
            addIfPresent(digests, properties.alarm().apiKeyPrevious());
        }
        this.keyDigests = List.copyOf(digests);
    }

    public boolean matches(String providedKey) {
        if (providedKey == null || providedKey.isEmpty() || keyDigests.isEmpty()) {
            return false;
        }
        byte[] candidateDigest = sha256(providedKey);
        boolean matched = false;
        for (byte[] keyDigest : keyDigests) {
            matched |= MessageDigest.isEqual(candidateDigest, keyDigest);
        }
        return matched;
    }

    private static void addIfPresent(List<byte[]> digests, String key) {
        if (key == null || key.isBlank()) {
            return;
        }
        byte[] digest = sha256(key);
        for (byte[] existing : digests) {
            if (MessageDigest.isEqual(existing, digest)) {
                return;
            }
        }
        digests.add(digest);
    }

    private static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 not available", exception);
        }
    }
}
