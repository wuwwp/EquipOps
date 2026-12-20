package com.equipops.shared.canonical;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Canonicalization and SHA-256 helpers shared by payload/request/text hashes.
 */
public final class HashService {

    private static final Pattern METHOD_PATTERN = Pattern.compile("^[A-Z]+$");

    private HashService() {
    }

    public static String payloadHash(String payloadJson) {
        return sha256Hex(CanonicalJson.encodeUtf8(CanonicalJson.canonicalize(payloadJson)));
    }

    public static String payloadHash(byte[] payloadUtf8Json) {
        return sha256Hex(CanonicalJson.encodeUtf8(CanonicalJson.canonicalize(payloadUtf8Json)));
    }

    public static String promptHash(String promptJson) {
        return sha256Hex(CanonicalJson.encodeUtf8(CanonicalJson.canonicalize(promptJson)));
    }

    public static String textHash(String text) {
        return sha256Hex(CanonicalJson.encodeUtf8(normalizeText(text)));
    }

    public static String excerptHash(String excerpt) {
        return sha256Hex(CanonicalJson.encodeUtf8(normalizeText(excerpt)));
    }

    public static String fileHash(byte[] bytes) {
        return sha256Hex(bytes);
    }

    public static String responseHash(String rawResponseBody) {
        return sha256Hex(CanonicalJson.encodeUtf8(rawResponseBody));
    }

    public static String responseHash(byte[] rawResponseBody) {
        return sha256Hex(rawResponseBody);
    }

    public static String requestHash(String method, String path, String query, String jsonBody) {
        if (method == null || !METHOD_PATTERN.matcher(method).matches()) {
            throw new CanonicalizationException(CanonicalizationException.ErrorKind.INVALID_REQUEST_PART,
                    "method must be uppercase ASCII letters");
        }
        if (path == null || !path.startsWith("/") || path.indexOf('?') >= 0 || path.indexOf('#') >= 0) {
            throw new CanonicalizationException(CanonicalizationException.ErrorKind.INVALID_REQUEST_PART,
                    "path must start with / and contain no query or fragment");
        }
        String canonicalQuery = canonicalizeQuery(query == null ? "" : query);
        String canonicalBody = jsonBody == null ? "" : CanonicalJson.canonicalize(jsonBody);
        String material = method + "\n" + path + "\n" + canonicalQuery + "\n" + canonicalBody;
        return sha256Hex(CanonicalJson.encodeUtf8(material));
    }

    public static String normalizeText(String text) {
        if (text == null) {
            throw new CanonicalizationException(CanonicalizationException.ErrorKind.INVALID_JSON,
                    "text input is null");
        }
        if (text.startsWith("﻿")) {
            throw new CanonicalizationException(CanonicalizationException.ErrorKind.BOM,
                    "text input must not start with BOM");
        }
        requireNoLoneSurrogates(text);
        String normalized = Normalizer.normalize(text, Normalizer.Form.NFKC);
        requireNoLoneSurrogates(normalized);
        StringBuilder builder = new StringBuilder();
        boolean started = false;
        boolean pendingSpace = false;
        for (int i = 0; i < normalized.length(); ) {
            int codePoint = normalized.codePointAt(i);
            i += Character.charCount(codePoint);
            if (isUnicodeWhitespace(codePoint)) {
                if (started) {
                    pendingSpace = true;
                }
            } else {
                if (pendingSpace) {
                    builder.append(' ');
                    pendingSpace = false;
                }
                builder.appendCodePoint(codePoint);
                started = true;
            }
        }
        return builder.toString();
    }

    public static String canonicalizeQuery(String query) {
        if (query == null || query.isEmpty()) {
            return "";
        }
        if (query.startsWith("?") || query.startsWith("#")) {
            throw new CanonicalizationException(CanonicalizationException.ErrorKind.INVALID_REQUEST_PART,
                    "query must not include ? or #");
        }
        List<QueryEntry> entries = new ArrayList<>();
        int start = 0;
        int index = 0;
        while (start <= query.length()) {
            int amp = query.indexOf('&', start);
            int end = amp < 0 ? query.length() : amp;
            String segment = query.substring(start, end);
            if (!segment.isEmpty()) {
                int eq = segment.indexOf('=');
                String rawKey = eq < 0 ? segment : segment.substring(0, eq);
                String rawValue = eq < 0 ? "" : segment.substring(eq + 1);
                entries.add(new QueryEntry(percentDecode(rawKey), percentDecode(rawValue), index++));
            }
            if (amp < 0) {
                break;
            }
            start = amp + 1;
        }
        entries.sort((left, right) -> {
            int compare = CanonicalJson.compareCodePoints(left.key(), right.key());
            return compare != 0 ? compare : Integer.compare(left.index(), right.index());
        });
        StringBuilder builder = new StringBuilder();
        boolean first = true;
        for (QueryEntry entry : entries) {
            if (!first) {
                builder.append('&');
            }
            builder.append(percentEncode(entry.key())).append('=').append(percentEncode(entry.value()));
            first = false;
        }
        return builder.toString();
    }

    private record QueryEntry(String key, String value, int index) {
    }

    private static void requireNoLoneSurrogates(String text) {
        for (int i = 0; i < text.length(); ) {
            int codePoint = text.codePointAt(i);
            if (codePoint >= 0xD800 && codePoint <= 0xDFFF) {
                throw new CanonicalizationException(CanonicalizationException.ErrorKind.INVALID_ENCODING,
                        "lone UTF-16 surrogate is not allowed");
            }
            i += Character.charCount(codePoint);
        }
    }

    private static int asciiHexDigit(char value) {
        if (value >= '0' && value <= '9') {
            return value - '0';
        }
        if (value >= 'a' && value <= 'f') {
            return value - 'a' + 10;
        }
        if (value >= 'A' && value <= 'F') {
            return value - 'A' + 10;
        }
        return -1;
    }

    private static String percentDecode(String raw) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        for (int i = 0; i < raw.length(); ) {
            int codePoint = raw.codePointAt(i);
            if (codePoint == '%') {
                if (i + 2 >= raw.length()) {
                    throw invalidQueryEncoding("truncated percent encoding");
                }
                int high = asciiHexDigit(raw.charAt(i + 1));
                int low = asciiHexDigit(raw.charAt(i + 2));
                if (high < 0 || low < 0) {
                    throw invalidQueryEncoding("invalid percent encoding");
                }
                bytes.write((high << 4) | low);
                i += 3;
            } else {
                if (codePoint >= 0xD800 && codePoint <= 0xDFFF) {
                    throw invalidQueryEncoding("lone UTF-16 surrogate is not allowed");
                }
                byte[] encoded = new String(Character.toChars(codePoint)).getBytes(StandardCharsets.UTF_8);
                bytes.writeBytes(encoded);
                i += Character.charCount(codePoint);
            }
        }
        try {
            return StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes.toByteArray()))
                    .toString();
        } catch (CharacterCodingException exception) {
            throw new CanonicalizationException(CanonicalizationException.ErrorKind.INVALID_QUERY_ENCODING,
                    "invalid UTF-8 in query", exception);
        }
    }

    private static CanonicalizationException invalidQueryEncoding(String message) {
        return new CanonicalizationException(CanonicalizationException.ErrorKind.INVALID_QUERY_ENCODING, message);
    }

    private static String percentEncode(String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        StringBuilder builder = new StringBuilder(bytes.length);
        for (byte b : bytes) {
            int unsigned = b & 0xFF;
            if ((unsigned >= 'A' && unsigned <= 'Z')
                    || (unsigned >= 'a' && unsigned <= 'z')
                    || (unsigned >= '0' && unsigned <= '9')
                    || unsigned == '-'
                    || unsigned == '.'
                    || unsigned == '_'
                    || unsigned == '~') {
                builder.append((char) unsigned);
            } else {
                builder.append('%');
                builder.append(Character.toUpperCase(Character.forDigit((unsigned >> 4) & 0x0F, 16)));
                builder.append(Character.toUpperCase(Character.forDigit(unsigned & 0x0F, 16)));
            }
        }
        return builder.toString();
    }

    private static boolean isUnicodeWhitespace(int codePoint) {
        return (codePoint >= 0x0009 && codePoint <= 0x000D)
                || codePoint == 0x0020
                || codePoint == 0x0085
                || codePoint == 0x00A0
                || codePoint == 0x1680
                || (codePoint >= 0x2000 && codePoint <= 0x200A)
                || codePoint == 0x2028
                || codePoint == 0x2029
                || codePoint == 0x202F
                || codePoint == 0x205F
                || codePoint == 0x3000;
    }

    public static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(bytes));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 not available", exception);
        }
    }
}
