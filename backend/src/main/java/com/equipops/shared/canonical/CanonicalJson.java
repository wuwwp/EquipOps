package com.equipops.shared.canonical;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.json.JsonFactory;

/**
 * Strict canonical JSON renderer as frozen in docs/contracts/canonicalization.md.
 */
public final class CanonicalJson {

    private static final JsonFactory JSON_FACTORY = JsonFactory.builder().build();
    private static final Pattern DECIMAL_PATTERN = Pattern.compile("^(0|[1-9][0-9]*)(\\.[0-9]+)?$");
    private static final int MAX_INTEGER_DIGITS = 12;
    private static final int MAX_FRACTION_DIGITS = 2;

    private CanonicalJson() {
    }

    public static String canonicalize(String json) {
        if (json == null) {
            throw new CanonicalizationException(CanonicalizationException.ErrorKind.INVALID_JSON, "JSON input is null");
        }
        if (json.startsWith("﻿")) {
            throw new CanonicalizationException(CanonicalizationException.ErrorKind.BOM,
                    "JSON input must not start with BOM");
        }
        try (JsonParser parser = JSON_FACTORY.createParser(json)) {
            JsonToken first = parser.nextToken();
            if (first == null) {
                throw new CanonicalizationException(CanonicalizationException.ErrorKind.INVALID_JSON,
                        "empty JSON input");
            }
            String rendered = renderValue(parser, first);
            if (parser.nextToken() != null) {
                throw new CanonicalizationException(CanonicalizationException.ErrorKind.INVALID_JSON,
                        "trailing content after JSON value");
            }
            return rendered;
        } catch (CanonicalizationException exception) {
            throw exception;
        } catch (JacksonException exception) {
            if (isLoneSurrogateFailure(exception)) {
                throw new CanonicalizationException(CanonicalizationException.ErrorKind.INVALID_ENCODING,
                        "lone UTF-16 surrogate is not allowed", exception);
            }
            throw new CanonicalizationException(CanonicalizationException.ErrorKind.INVALID_JSON,
                    "invalid JSON: " + exception.getMessage(), exception);
        }
    }

    private static boolean isLoneSurrogateFailure(JacksonException exception) {
        String message = exception.getMessage();
        return message != null && message.toLowerCase(Locale.ROOT).contains("surrogate");
    }

    public static String canonicalize(byte[] utf8Json) {
        if (utf8Json == null) {
            throw new CanonicalizationException(CanonicalizationException.ErrorKind.INVALID_JSON, "JSON input is null");
        }
        if (utf8Json.length >= 3
                && (utf8Json[0] & 0xFF) == 0xEF
                && (utf8Json[1] & 0xFF) == 0xBB
                && (utf8Json[2] & 0xFF) == 0xBF) {
            throw new CanonicalizationException(CanonicalizationException.ErrorKind.BOM,
                    "JSON input must not start with UTF-8 BOM");
        }
        return canonicalize(decodeUtf8(utf8Json));
    }

    /**
     * Decodes raw request bytes as strict UTF-8; malformed or unmappable byte
     * sequences are rejected instead of being replaced with U+FFFD.
     */
    public static String decodeUtf8(byte[] utf8Bytes) {
        if (utf8Bytes == null) {
            throw new CanonicalizationException(CanonicalizationException.ErrorKind.INVALID_JSON,
                    "UTF-8 input is null");
        }
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(utf8Bytes))
                    .toString();
        } catch (CharacterCodingException exception) {
            throw new CanonicalizationException(CanonicalizationException.ErrorKind.INVALID_ENCODING,
                    "input is not valid UTF-8", exception);
        }
    }

    /**
     * Encodes text as UTF-8 with REPORT error action so unpaired UTF-16
     * surrogates are rejected instead of being silently replaced with '?'.
     */
    public static byte[] encodeUtf8(String text) {
        if (text == null) {
            throw new CanonicalizationException(CanonicalizationException.ErrorKind.INVALID_ENCODING,
                    "UTF-8 text input is null");
        }
        try {
            ByteBuffer encoded = StandardCharsets.UTF_8.newEncoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .encode(CharBuffer.wrap(text));
            byte[] bytes = new byte[encoded.remaining()];
            encoded.get(bytes);
            return bytes;
        } catch (CharacterCodingException exception) {
            throw new CanonicalizationException(CanonicalizationException.ErrorKind.INVALID_ENCODING,
                    "text cannot be encoded as UTF-8", exception);
        }
    }

    private static String renderValue(JsonParser parser, JsonToken token) throws JacksonException {
        return switch (token) {
            case START_OBJECT -> renderObject(parser);
            case START_ARRAY -> renderArray(parser);
            case VALUE_STRING -> canonicalString(parser.getString());
            case VALUE_NUMBER_INT, VALUE_NUMBER_FLOAT -> canonicalNumber(parser.getString());
            case VALUE_TRUE -> "true";
            case VALUE_FALSE -> "false";
            case VALUE_NULL -> "null";
            default -> throw new CanonicalizationException(CanonicalizationException.ErrorKind.INVALID_JSON,
                    "unexpected JSON token: " + token);
        };
    }

    private static String renderObject(JsonParser parser) throws JacksonException {
        Map<String, String> fields = new TreeMap<>(CanonicalJson::compareCodePoints);
        Set<String> seen = new HashSet<>();
        while (true) {
            JsonToken next = parser.nextToken();
            if (next == JsonToken.END_OBJECT) {
                break;
            }
            if (next != JsonToken.PROPERTY_NAME) {
                throw new CanonicalizationException(CanonicalizationException.ErrorKind.INVALID_JSON,
                        "expected object field name");
            }
            String name = parser.currentName();
            if (!seen.add(name)) {
                throw new CanonicalizationException(CanonicalizationException.ErrorKind.DUPLICATE_KEY,
                        "duplicate object key: " + name);
            }
            JsonToken valueToken = parser.nextToken();
            if (valueToken == null) {
                throw new CanonicalizationException(CanonicalizationException.ErrorKind.INVALID_JSON,
                        "missing value for object key: " + name);
            }
            fields.put(name, renderValue(parser, valueToken));
        }
        StringBuilder builder = new StringBuilder();
        builder.append('{');
        boolean first = true;
        for (Map.Entry<String, String> field : fields.entrySet()) {
            if (!first) {
                builder.append(',');
            }
            builder.append(canonicalString(field.getKey())).append(':').append(field.getValue());
            first = false;
        }
        builder.append('}');
        return builder.toString();
    }

    private static String renderArray(JsonParser parser) throws JacksonException {
        List<String> items = new ArrayList<>();
        while (true) {
            JsonToken next = parser.nextToken();
            if (next == JsonToken.END_ARRAY) {
                break;
            }
            if (next == null) {
                throw new CanonicalizationException(CanonicalizationException.ErrorKind.INVALID_JSON,
                        "unterminated JSON array");
            }
            items.add(renderValue(parser, next));
        }
        return "[" + String.join(",", items) + "]";
    }

    static String canonicalString(String value) {
        StringBuilder builder = new StringBuilder(value.length() + 2);
        builder.append('"');
        for (int i = 0; i < value.length(); ) {
            int codePoint = value.codePointAt(i);
            i += Character.charCount(codePoint);
            if (codePoint >= 0xD800 && codePoint <= 0xDFFF) {
                throw new CanonicalizationException(CanonicalizationException.ErrorKind.INVALID_ENCODING,
                        "lone UTF-16 surrogate is not allowed");
            }
            switch (codePoint) {
                case '"' -> builder.append("\\\"");
                case '\\' -> builder.append("\\\\");
                case '\b' -> builder.append("\\b");
                case '\f' -> builder.append("\\f");
                case '\n' -> builder.append("\\n");
                case '\r' -> builder.append("\\r");
                case '\t' -> builder.append("\\t");
                default -> {
                    if (codePoint < 0x20) {
                        builder.append("\\u");
                        String hex = Integer.toHexString(codePoint);
                        for (int pad = hex.length(); pad < 4; pad++) {
                            builder.append('0');
                        }
                        builder.append(hex);
                    } else {
                        builder.appendCodePoint(codePoint);
                    }
                }
            }
        }
        return builder.append('"').toString();
    }

    static String canonicalNumber(String raw) {
        if (raw.indexOf('e') >= 0 || raw.indexOf('E') >= 0) {
            throw new CanonicalizationException(CanonicalizationException.ErrorKind.EXPONENT_NOT_ALLOWED,
                    "exponent is not allowed: " + raw);
        }
        boolean negative = raw.startsWith("-");
        String unsigned = negative ? raw.substring(1) : raw;
        int dot = unsigned.indexOf('.');
        String integerPart = dot < 0 ? unsigned : unsigned.substring(0, dot);
        String fractionPart = dot < 0 ? "" : unsigned.substring(dot + 1);
        if (!DECIMAL_PATTERN.matcher(unsigned).matches()) {
            throw new CanonicalizationException(CanonicalizationException.ErrorKind.INVALID_JSON,
                    "invalid JSON number: " + raw);
        }
        int end = fractionPart.length();
        while (end > 0 && fractionPart.charAt(end - 1) == '0') {
            end--;
        }
        fractionPart = fractionPart.substring(0, end);
        boolean allZero = integerPart.chars().allMatch(c -> c == '0')
                && (fractionPart.isEmpty() || fractionPart.chars().allMatch(c -> c == '0'));
        if (allZero) {
            negative = false;
        }
        if (integerPart.length() > MAX_INTEGER_DIGITS || fractionPart.length() > MAX_FRACTION_DIGITS) {
            throw new CanonicalizationException(CanonicalizationException.ErrorKind.DECIMAL_PRECISION_EXCEEDED,
                    "decimal precision exceeded: " + raw);
        }
        StringBuilder builder = new StringBuilder();
        if (negative) {
            builder.append('-');
        }
        builder.append(integerPart);
        if (!fractionPart.isEmpty()) {
            builder.append('.').append(fractionPart);
        }
        return builder.toString();
    }

    static int compareCodePoints(String left, String right) {
        int i = 0;
        int j = 0;
        while (i < left.length() && j < right.length()) {
            int cpLeft = left.codePointAt(i);
            int cpRight = right.codePointAt(j);
            if (cpLeft != cpRight) {
                return Integer.compare(cpLeft, cpRight);
            }
            i += Character.charCount(cpLeft);
            j += Character.charCount(cpRight);
        }
        return Integer.compare(left.length() - i, right.length() - j);
    }
}
