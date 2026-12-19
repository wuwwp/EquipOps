package com.equipops.shared.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;

import com.equipops.shared.canonical.CanonicalizationException;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class IdempotencyRequestTest {

    private static final Path VECTORS_PATH = Path.of("..", "tests", "fixtures", "hash", "vectors.jsonl");
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    @Test
    void requestHashMatchesEveryGoldenRequestVectorIncludingQueryAndChineseBody() throws Exception {
        int successfulVectors = 0;
        int rejectedVectors = 0;
        for (String line : Files.readAllLines(VECTORS_PATH, StandardCharsets.UTF_8)) {
            if (line.isBlank()) {
                continue;
            }
            JsonNode vector = MAPPER.readTree(line);
            if (!"request_hash".equals(vector.get("hash_kind").stringValue())) {
                continue;
            }
            JsonNode input = vector.get("input");
            String query = input.has("query") && !input.get("query").isNull()
                    ? input.get("query").stringValue()
                    : null;
            String body = input.has("body") && !input.get("body").isNull()
                    ? input.get("body").stringValue()
                    : null;
            IdempotencyRequest request = new IdempotencyRequest(
                    1L,
                    "POST /api/test",
                    "key-0001",
                    input.get("method").stringValue(),
                    input.get("path").stringValue(),
                    query,
                    body);

            if (vector.get("expect_error").booleanValue()) {
                String expectedError = vector.get("error_kind").stringValue();
                assertThatThrownBy(request::requestHash)
                        .as("vector %s", vector.get("id").stringValue())
                        .isInstanceOfSatisfying(CanonicalizationException.class,
                                exception -> assertThat(exception.kind().name()).isEqualTo(expectedError));
                rejectedVectors++;
            } else {
                assertThat(request.requestHash())
                        .as("vector %s", vector.get("id").stringValue())
                        .isEqualTo(vector.get("expected_sha256").stringValue());
                successfulVectors++;
            }
        }
        assertThat(successfulVectors).isGreaterThanOrEqualTo(5);
        assertThat(rejectedVectors).isGreaterThanOrEqualTo(1);
    }

    @Test
    void keyFormatRequiresEightToSixtyFourUrlSafeCharacters() {
        assertThat(IdempotencyKeys.isValid(null)).isFalse();
        assertThat(IdempotencyKeys.isValid("")).isFalse();
        assertThat(IdempotencyKeys.isValid("1234567")).isFalse();
        assertThat(IdempotencyKeys.isValid("bad key!")).isFalse();
        assertThat(IdempotencyKeys.isValid("中文key12345")).isFalse();
        assertThat(IdempotencyKeys.isValid("a".repeat(65))).isFalse();
        assertThat(IdempotencyKeys.isValid("a".repeat(8))).isTrue();
        assertThat(IdempotencyKeys.isValid("A-z_0".repeat(12) + "abcd")).isTrue();
        assertThat(IdempotencyKeys.isValid("a".repeat(64))).isTrue();
    }
}
