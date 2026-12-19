package com.equipops.shared.idempotency;

import java.util.Map;
import java.util.regex.Pattern;

import org.springframework.http.HttpStatus;

import com.equipops.shared.web.ApiException;

/**
 * Idempotency-Key header format rule: [A-Za-z0-9_-]{8,64}.
 */
public final class IdempotencyKeys {

    private static final Pattern KEY_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{8,64}$");

    private IdempotencyKeys() {
    }

    public static boolean isValid(String key) {
        return key != null && KEY_PATTERN.matcher(key).matches();
    }

    public static String requireValid(String key) {
        if (!isValid(key)) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "IDEMPOTENCY_KEY_REQUIRED",
                    "Idempotency-Key 缺失或格式不合法",
                    Map.of(),
                    null);
        }
        return key;
    }
}
