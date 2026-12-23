package com.equipops.agent;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.stereotype.Component;

/**
 * Deterministic external-context PII redaction (rule version ai-redact-v1).
 * Java runs this before any external model request; Python repeats conservative
 * redaction as defense in depth.
 */
@Component
public final class SensitiveDataSanitizer {

    public static final String RULE_VERSION = "ai-redact-v1";
    private static final String REPLACEMENT = "[已脱敏]";

    private record Rule(String method, Pattern pattern) {
    }

    private static final List<Rule> RULES = List.of(
            new Rule("email", Pattern.compile("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")),
            new Rule("phone_mobile", Pattern.compile("(?<![0-9A-Za-z])(?:\\+?86[- ]?)?1[3-9]\\d{9}(?![0-9A-Za-z])")),
            new Rule("phone_landline", Pattern.compile("(?<![0-9A-Za-z])0\\d{2,3}[- ]?\\d{7,8}(?![0-9A-Za-z])")),
            new Rule("id_card", Pattern.compile("(?<![0-9A-Za-z])\\d{17}[\\dXx](?![0-9A-Za-z])")),
            new Rule("internal_path", Pattern.compile(
                    "[A-Za-z]:\\\\[^\\s，。;；,;]+|/(?:home|root|etc|var|opt|srv|mnt|data|usr)/[^\\s，。;；,;]+")),
            new Rule("pii_label", Pattern.compile(
                    "(?:姓名|联系人|报修人)\\s*[:：]?\\s*[^\\s，。;；,;]{1,24}"
                            + "|(?:电话|手机号?|座机|邮箱|账号|工号|身份证号?|地址)\\s*[:：是为]?\\s*[^\\s，。;；,;]{1,40}")));

    public record Result(String value, boolean redacted, List<String> methods) {
    }

    public Result sanitize(String field, String rawValue, int maxCodePoints) {
        if (rawValue == null) {
            return new Result(null, false, List.of());
        }
        String normalized = Normalizer.normalize(rawValue, Normalizer.Form.NFKC).replaceAll("\\s+", " ").trim();
        String value = normalized;
        Set<String> methods = new LinkedHashSet<>();
        for (Rule rule : RULES) {
            Matcher matcher = rule.pattern().matcher(value);
            if (matcher.find()) {
                methods.add(rule.method());
                value = matcher.replaceAll(Matcher.quoteReplacement(REPLACEMENT));
            }
        }
        value = value.replaceAll("(\\[已脱敏\\])(?:\\s*\\[已脱敏\\])+", REPLACEMENT);
        if (maxCodePoints > 0) {
            value = truncateCodePoints(value, maxCodePoints);
        }
        return new Result(value, !methods.isEmpty(), new ArrayList<>(methods));
    }

    public static String truncateCodePoints(String value, int maxCodePoints) {
        if (value == null || value.isEmpty() || maxCodePoints <= 0) {
            return value;
        }
        int count = value.codePointCount(0, value.length());
        if (count <= maxCodePoints) {
            return value;
        }
        int end = value.offsetByCodePoints(0, maxCodePoints);
        return value.substring(0, end);
    }

    public static int codePointLength(String value) {
        return value == null ? 0 : value.codePointCount(0, value.length());
    }
}