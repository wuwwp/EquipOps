package com.equipops.shared.canonical;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class HashVectorTest {

    private static final Path VECTORS_PATH = Path.of("..", "tests", "fixtures", "hash", "vectors.jsonl");
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    @Test
    void javaImplementationMatchesEveryGoldenVector() throws Exception {
        List<String> lines = Files.readAllLines(VECTORS_PATH, StandardCharsets.UTF_8).stream()
                .filter(line -> !line.isBlank())
                .toList();
        assertThat(lines).hasSizeGreaterThanOrEqualTo(20);

        Set<String> kinds = new HashSet<>();
        for (String line : lines) {
            JsonNode vector = MAPPER.readTree(line);
            String id = vector.get("id").stringValue();
            String hashKind = vector.get("hash_kind").stringValue();
            boolean expectError = vector.get("expect_error").booleanValue();
            kinds.add(hashKind);

            if (expectError) {
                String expectedError = vector.get("error_kind").stringValue();
                assertThatThrownBy(() -> computeHash(vector))
                        .as("vector %s should be rejected", id)
                        .isInstanceOfSatisfying(CanonicalizationException.class,
                                exception -> assertThat(exception.kind().name()).isEqualTo(expectedError));
            } else {
                String expected = vector.get("expected_sha256").stringValue();
                assertThat(computeHash(vector)).as("vector %s", id).isEqualTo(expected);
            }
        }
        assertThat(kinds).containsExactlyInAnyOrder(
                "payload_hash", "request_hash", "text_hash", "file_hash",
                "excerpt_hash", "prompt_hash", "response_hash");
    }

    @Test
    void canonicalJsonRejectsBomBytesAndInvalidUtf8() {
        byte[] bom = new byte[] {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF, '{', '}'};
        assertThatThrownBy(() -> CanonicalJson.canonicalize(bom))
                .isInstanceOfSatisfying(CanonicalizationException.class,
                        exception -> assertThat(exception.kind()).isEqualTo(CanonicalizationException.ErrorKind.BOM));

        byte[] invalidUtf8 = new byte[] {(byte) 0xC3, 0x28};
        assertThatThrownBy(() -> CanonicalJson.canonicalize(invalidUtf8))
                .isInstanceOfSatisfying(CanonicalizationException.class,
                        exception -> assertThat(exception.kind())
                                .isEqualTo(CanonicalizationException.ErrorKind.INVALID_ENCODING));
    }

    @Test
    void canonicalJsonNormalizesKnownCases() {
        assertThat(CanonicalJson.canonicalize("{\"b\": 2, \"a\": 1}")).isEqualTo("{\"a\":1,\"b\":2}");
        assertThat(CanonicalJson.canonicalize("{\"a\":1.0,\"b\":1.50,\"c\":-0.0}"))
                .isEqualTo("{\"a\":1,\"b\":1.5,\"c\":0}");
        assertThat(HashService.normalizeText("  ＡＢＣ　１２３\t\n  ")).isEqualTo("ABC 123");
        assertThat(HashService.canonicalizeQuery("tag=b&tag=a&q=a%20b&flag"))
                .isEqualTo("flag=&q=a%20b&tag=b&tag=a");
    }

    private static String computeHash(JsonNode vector) {
        String hashKind = vector.get("hash_kind").stringValue();
        JsonNode input = vector.get("input");
        return switch (hashKind) {
            case "payload_hash" -> HashService.payloadHash(input.stringValue());
            case "prompt_hash" -> HashService.promptHash(input.stringValue());
            case "text_hash" -> HashService.textHash(input.stringValue());
            case "excerpt_hash" -> HashService.excerptHash(input.stringValue());
            case "response_hash" -> HashService.responseHash(input.stringValue());
            case "file_hash" -> HashService.fileHash(HexFormat.of().parseHex(input.stringValue()));
            case "request_hash" -> HashService.requestHash(
                    input.get("method").stringValue(),
                    input.get("path").stringValue(),
                    input.has("query") && !input.get("query").isNull() ? input.get("query").stringValue() : "",
                    input.has("body") && !input.get("body").isNull() ? input.get("body").stringValue() : null);
            default -> throw new IllegalArgumentException("Unsupported hash_kind: " + hashKind);
        };
    }
}
