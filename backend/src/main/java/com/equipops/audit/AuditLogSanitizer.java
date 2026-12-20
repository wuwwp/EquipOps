package com.equipops.audit;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Defensive desensitization for audit before/after payloads returned to the
 * supervisor: sensitive keys are replaced recursively and credential-shaped
 * strings (JWTs / Bearer tokens) are masked even under generic keys.
 */
public final class AuditLogSanitizer {

    public static final String REDACTED = "[REDACTED]";

    private static final Pattern JWT_PATTERN = Pattern.compile(
            "eyJ[A-Za-z0-9_-]{6,}\\.[A-Za-z0-9_-]{6,}\\.[A-Za-z0-9_-]{6,}");

    private AuditLogSanitizer() {
    }

    public static Object sanitize(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> sanitized = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = String.valueOf(entry.getKey());
                if (isSensitiveKey(key)) {
                    sanitized.put(key, REDACTED);
                } else {
                    sanitized.put(key, sanitize(entry.getValue()));
                }
            }
            return sanitized;
        }
        if (value instanceof List<?> list) {
            List<Object> sanitized = new ArrayList<>(list.size());
            for (Object item : list) {
                sanitized.add(sanitize(item));
            }
            return sanitized;
        }
        if (value instanceof String text) {
            String trimmed = text.trim();
            if (trimmed.regionMatches(true, 0, "bearer ", 0, 7) || JWT_PATTERN.matcher(text).find()) {
                return REDACTED;
            }
            return text;
        }
        return value;
    }

    static boolean isSensitiveKey(String key) {
        String compact = key.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
        return compact.contains("password")
                || compact.contains("passwd")
                || compact.contains("pwd")
                || compact.contains("secret")
                || compact.contains("token")
                || compact.contains("authorization")
                || compact.contains("credential")
                || compact.contains("apikey")
                || compact.contains("alarmkey")
                || compact.contains("privatekey")
                || compact.contains("jwt")
                || compact.contains("cookie")
                || compact.contains("prompt")
                || compact.equals("content")
                || compact.contains("attachmentcontent")
                || compact.contains("filecontent")
                || compact.contains("filebytes")
                || compact.contains("contentbase64");
    }
}
