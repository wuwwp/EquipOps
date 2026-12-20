package com.equipops.shared.canonical;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class HardeningVectorTest {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final String LONE_HIGH = "\uD800";
    private static final String LONE_LOW = "\uDC00";
    private static final String EMOJI = "\uD83D\uDE00";

    @Test
    void javaImplementationMatchesFixedHardeningGoldenVectors() throws Exception {
        ClassPathResource resource = new ClassPathResource("canonical/hardening-vectors.jsonl");
        assertThat(resource.exists()).isTrue();
        List<String> lines = new String(resource.getInputStream().readAllBytes(), StandardCharsets.UTF_8)
                .lines()
                .filter(line -> !line.isBlank())
                .toList();
        assertThat(lines).hasSize(12);

        for (String line : lines) {
            JsonNode vector = MAPPER.readTree(line);
            String id = vector.get("id").stringValue();
            if (vector.get("expect_error").booleanValue()) {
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
    }

    @Test
    void loneSurrogatesAreRejectedWhileValidSurrogatePairsArePreserved() {
        assertThat(CanonicalJson.canonicalize("{\"s\":\"" + EMOJI + "\"}")).isEqualTo("{\"s\":\"" + EMOJI + "\"}");
        assertThat(CanonicalJson.canonicalize("{\"s\":\"\\ud83d\\ude00\"}"))
                .isEqualTo("{\"s\":\"" + EMOJI + "\"}");
        assertThat(CanonicalJson.canonicalize("{\"s\":\"?\"}")).isEqualTo("{\"s\":\"?\"}");

        for (String invalid : List.of(
                "{\"s\":\"" + LONE_HIGH + "\"}",
                "{\"s\":\"" + LONE_LOW + "\"}",
                "{\"" + LONE_HIGH + "\":1}",
                "{\"a\":[\"" + LONE_LOW + "\"]}",
                "{\"s\":\"\\ud800\"}",
                "{\"\\udc00\":1}")) {
            assertThatThrownBy(() -> CanonicalJson.canonicalize(invalid))
                    .as(invalid)
                    .isInstanceOfSatisfying(CanonicalizationException.class,
                            exception -> assertThat(exception.kind()).isEqualTo(
                                    CanonicalizationException.ErrorKind.INVALID_ENCODING));
        }

        assertThatThrownBy(() -> HashService.payloadHash("{\"s\":\"" + LONE_HIGH + "\"}"))
                .isInstanceOfSatisfying(CanonicalizationException.class,
                        exception -> assertThat(exception.kind())
                                .isEqualTo(CanonicalizationException.ErrorKind.INVALID_ENCODING));
        assertThat(HashService.payloadHash("{\"s\":\"?\"}"))
                .isNotEqualTo(HashService.payloadHash("{\"s\":\"" + EMOJI + "\"}"));
    }

    @Test
    void normalizeTextRejectsLoneSurrogatesInsteadOfReplacingWithQuestionMark() {
        assertThatThrownBy(() -> HashService.normalizeText("a" + LONE_HIGH))
                .isInstanceOfSatisfying(CanonicalizationException.class,
                        exception -> assertThat(exception.kind())
                                .isEqualTo(CanonicalizationException.ErrorKind.INVALID_ENCODING));
        assertThatThrownBy(() -> HashService.textHash(LONE_HIGH))
                .isInstanceOfSatisfying(CanonicalizationException.class,
                        exception -> assertThat(exception.kind())
                                .isEqualTo(CanonicalizationException.ErrorKind.INVALID_ENCODING));
        assertThatThrownBy(() -> HashService.responseHash("a" + LONE_HIGH))
                .isInstanceOfSatisfying(CanonicalizationException.class,
                        exception -> assertThat(exception.kind())
                                .isEqualTo(CanonicalizationException.ErrorKind.INVALID_ENCODING));
        assertThat(HashService.normalizeText(" \uFFFD? ")).isEqualTo("\uFFFD?");
        assertThat(HashService.textHash("?"))
                .isEqualTo("8a8de823d5ed3e12746a62ef169bcf372be0ca44f0a1236abc35df05d96928e1");
    }

    @Test
    void percentDecodeOnlyAcceptsAsciiHexDigits() {
        assertThat(HashService.canonicalizeQuery("a=%41&b=%6a")).isEqualTo("a=A&b=j");
        for (String query : List.of("a=%４１", "a=%G1", "a=%4１", "a=%", "a=%4")) {
            assertThatThrownBy(() -> HashService.canonicalizeQuery(query))
                    .as(query)
                    .isInstanceOfSatisfying(CanonicalizationException.class,
                            exception -> assertThat(exception.kind())
                                    .isEqualTo(CanonicalizationException.ErrorKind.INVALID_QUERY_ENCODING));
        }
    }

    private static String computeHash(JsonNode vector) {
        String hashKind = vector.get("hash_kind").stringValue();
        JsonNode input = vector.get("input");
        return switch (hashKind) {
            case "payload_hash" -> HashService.payloadHash(input.stringValue());
            case "text_hash" -> HashService.textHash(input.stringValue());
            case "request_hash" -> HashService.requestHash(
                    input.get("method").stringValue(),
                    input.get("path").stringValue(),
                    input.has("query") && !input.get("query").isNull() ? input.get("query").stringValue() : "",
                    input.has("body") && !input.get("body").isNull() ? input.get("body").stringValue() : null);
            default -> throw new IllegalArgumentException("Unsupported hash_kind: " + hashKind);
        };
    }
}
