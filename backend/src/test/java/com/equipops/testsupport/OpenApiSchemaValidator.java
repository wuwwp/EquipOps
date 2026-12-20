package com.equipops.testsupport;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.yaml.snakeyaml.Yaml;

import tools.jackson.databind.json.JsonMapper;

/**
 * Minimal OpenAPI 3.1 schema validator for response contract tests. Supports
 * the keywords used by the response schemas in openapi/equipops-v1.yaml:
 * $ref, allOf, anyOf, oneOf, type, required, properties,
 * additionalProperties, items, enum, pattern and numeric/length bounds.
 */
public final class OpenApiSchemaValidator {

    private static final Path CONTRACT_PATH = Path.of("..", "openapi", "equipops-v1.yaml");
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private OpenApiSchemaValidator() {
    }

    @SuppressWarnings("unchecked")
    public static void validate(String schemaName, String jsonBody) {
        Map<String, Object> document;
        try {
            document = new Yaml().load(Files.readString(CONTRACT_PATH, StandardCharsets.UTF_8));
        } catch (Exception exception) {
            throw new IllegalStateException("Failed to read OpenAPI contract: " + CONTRACT_PATH, exception);
        }
        Object body = MAPPER.readValue(jsonBody, Object.class);
        Map<String, Object> components = (Map<String, Object>) document.get("components");
        Map<String, Object> schemas = (Map<String, Object>) components.get("schemas");
        Object schema = schemas.get(schemaName);
        if (schema == null) {
            throw new IllegalArgumentException("Unknown schema: " + schemaName);
        }
        List<String> errors = new ArrayList<>();
        validate(document, body, schema, "$", errors);
        if (!errors.isEmpty()) {
            throw new AssertionError("Response does not satisfy OpenAPI schema " + schemaName
                    + ": " + String.join("; ", errors));
        }
    }

    @SuppressWarnings("unchecked")
    private static void validate(Map<String, Object> document, Object value, Object rawSchema,
                                 String path, List<String> errors) {
        if (!(rawSchema instanceof Map<?, ?>)) {
            return;
        }
        Map<String, Object> schema = (Map<String, Object>) rawSchema;
        Object ref = schema.get("$ref");
        if (ref instanceof String refText) {
            Object resolved = resolveRef(document, refText);
            if (resolved == null) {
                errors.add(path + ": unresolved $ref " + refText);
                return;
            }
            validate(document, value, resolved, path, errors);
            return;
        }
        if (schema.get("allOf") instanceof List<?> parts) {
            boolean valid = true;
            for (Object part : parts) {
                List<String> partErrors = new ArrayList<>();
                validate(document, value, part, path, partErrors);
                if (!partErrors.isEmpty()) {
                    valid = false;
                    errors.addAll(partErrors);
                }
            }
            if (!valid) {
                return;
            }
        }
        if (schema.get("anyOf") instanceof List<?> branches) {
            boolean matched = false;
            for (Object branch : branches) {
                List<String> branchErrors = new ArrayList<>();
                validate(document, value, branch, path, branchErrors);
                if (branchErrors.isEmpty()) {
                    matched = true;
                    break;
                }
            }
            if (!matched) {
                errors.add(path + ": does not match any anyOf branch");
                return;
            }
        }
        if (schema.get("oneOf") instanceof List<?> branches) {
            int matched = 0;
            for (Object branch : branches) {
                List<String> branchErrors = new ArrayList<>();
                validate(document, value, branch, path, branchErrors);
                if (branchErrors.isEmpty()) {
                    matched++;
                }
            }
            if (matched != 1) {
                errors.add(path + ": matched " + matched + " oneOf branches");
                return;
            }
        }
        if (schema.containsKey("type") && !matchesType(value, schema.get("type"))) {
            errors.add(path + ": expected type " + schema.get("type") + " but was " + describe(value));
            return;
        }
        if (schema.containsKey("enum") && schema.get("enum") instanceof List<?> values
                && values.stream().noneMatch(candidate -> jsonEquals(candidate, value))) {
            errors.add(path + ": value " + value + " not in enum " + values);
        }
        if (schema.containsKey("const") && !jsonEquals(schema.get("const"), value)) {
            errors.add(path + ": value " + value + " != const " + schema.get("const"));
        }
        if (value instanceof Map<?, ?> object) {
            validateObject(document, object, schema, path, errors);
        } else if (value instanceof List<?> array && schema.get("items") != null) {
            for (int index = 0; index < array.size(); index++) {
                validate(document, array.get(index), schema.get("items"), path + "[" + index + "]", errors);
            }
        } else if (value instanceof String text) {
            if (schema.get("pattern") instanceof String pattern && !Pattern.compile(pattern).matcher(text).matches()) {
                errors.add(path + ": string does not match pattern " + pattern);
            }
            if (schema.get("minLength") instanceof Number minimum && text.length() < minimum.intValue()) {
                errors.add(path + ": shorter than minLength " + minimum);
            }
            if (schema.get("maxLength") instanceof Number maximum && text.length() > maximum.intValue()) {
                errors.add(path + ": longer than maxLength " + maximum);
            }
        } else if (value instanceof Number number) {
            BigDecimal numeric = new BigDecimal(number.toString());
            if (schema.get("minimum") instanceof Number minimum
                    && numeric.compareTo(new BigDecimal(minimum.toString())) < 0) {
                errors.add(path + ": " + value + " below minimum " + minimum);
            }
            if (schema.get("maximum") instanceof Number maximum
                    && numeric.compareTo(new BigDecimal(maximum.toString())) > 0) {
                errors.add(path + ": " + value + " above maximum " + maximum);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static void validateObject(Map<String, Object> document, Map<?, ?> object,
                                       Map<String, Object> schema, String path, List<String> errors) {
        if (schema.get("required") instanceof List<?> required) {
            for (Object field : required) {
                if (!object.containsKey(field)) {
                    errors.add(path + ": missing required property " + field);
                }
            }
        }
        Map<String, Object> properties = schema.get("properties") instanceof Map<?, ?> rawProperties
                ? (Map<String, Object>) rawProperties : Map.of();
        for (Map.Entry<?, ?> entry : object.entrySet()) {
            String key = String.valueOf(entry.getKey());
            if (properties.containsKey(key)) {
                validate(document, entry.getValue(), properties.get(key), path + "." + key, errors);
            } else if (Boolean.FALSE.equals(schema.get("additionalProperties"))) {
                errors.add(path + ": unexpected property " + key);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static Object resolveRef(Map<String, Object> document, String refText) {
        if (!refText.startsWith("#/")) {
            return null;
        }
        Object current = document;
        for (String segment : refText.substring(2).split("/")) {
            if (!(current instanceof Map<?, ?> map)) {
                return null;
            }
            current = ((Map<String, Object>) map).get(segment);
            if (current == null) {
                return null;
            }
        }
        return current;
    }

    private static boolean matchesType(Object value, Object typeSpec) {
        if (typeSpec instanceof List<?> types) {
            return types.stream().anyMatch(type -> matchesType(value, type));
        }
        return switch (String.valueOf(typeSpec)) {
            case "object" -> value instanceof Map<?, ?>;
            case "array" -> value instanceof List<?>;
            case "string" -> value instanceof String;
            case "boolean" -> value instanceof Boolean;
            case "null" -> value == null;
            case "number" -> value instanceof Number;
            case "integer" -> value instanceof Byte || value instanceof Short
                    || value instanceof Integer || value instanceof Long
                    || value instanceof java.math.BigInteger;
            default -> true;
        };
    }

    private static boolean jsonEquals(Object left, Object right) {
        if (left instanceof Number leftNumber && right instanceof Number rightNumber) {
            return new BigDecimal(leftNumber.toString()).compareTo(new BigDecimal(rightNumber.toString())) == 0;
        }
        return java.util.Objects.equals(left, right);
    }

    private static String describe(Object value) {
        return value == null ? "null" : value.getClass().getSimpleName();
    }
}
